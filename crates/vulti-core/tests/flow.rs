//! The threshold vault key: DKG, two-device unlock and resharing.

mod common;

use common::{create, dkg_k, login, reshare, shares, CTX, MEMBERS};
use p384::Scalar;
use std::collections::BTreeMap;
use vulti_core::rng::OsRng;
use vulti_core::sharing::{dkg_deal, dkg_finalize, reshare_deal, reshare_finalize, KeyShare};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, VaultPublic};
use vulti_core::Error;

fn entry(host: &str) -> Entry {
    Entry {
        notes: "recovery: 1234".into(),
        ..login("e1", host, "alice", "correct horse", 1_800_000_000)
    }
}

/// The shares of `k` that go with `shares`' partials.
fn ks(shares: &[&KeyShare]) -> Vec<(u8, p256::Scalar)> {
    shares.iter().map(|s| (s.id, s.pq.unwrap())).collect()
}

fn unlock_with(vault: &VaultPublic, a: &KeyShare, b: &KeyShare) -> vulti_core::Result<Entry> {
    let sealed = vault.seal_entry(&entry("bank.com"), &mut OsRng)?;
    common::try_unlock(vault, a, b)?.open_entry(&sealed)
}

/// Three shares and their vault.
fn vault() -> (Vec<KeyShare>, VaultPublic) {
    let (shares, k) = dkg_k(&MEMBERS);
    let vault = create(&shares, &k).0;
    (shares, vault)
}

#[test]
fn dkg_agrees_on_one_vault_key() {
    let shares = shares();
    assert_eq!(shares[0].public.group_public, shares[1].public.group_public);
    assert_eq!(shares[1].public.group_public, shares[2].public.group_public);
    assert_eq!(
        shares[0].public.verification_shares,
        shares[2].public.verification_shares
    );
}

#[test]
fn any_two_devices_unlock_everything() {
    let (shares, vault) = vault();
    for (a, b) in [(0, 1), (0, 2), (1, 2), (2, 0)] {
        assert_eq!(
            unlock_with(&vault, &shares[a], &shares[b]).unwrap(),
            entry("bank.com")
        );
    }
}

#[test]
fn one_device_cannot_unlock() {
    let (shares, vault) = vault();
    let ch = vault.challenge().unwrap();
    let one = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(
            &shares[0].public,
            std::slice::from_ref(&one),
            &ks(&[&shares[0]])
        ),
        Err(Error::NotEnoughDevices { need: 2, have: 1 })
    ));
    // Submitting the same device twice doesn't count as two.
    assert!(matches!(
        vault.unlock(
            &shares[0].public,
            &[one.clone(), one],
            &ks(&[&shares[0], &shares[0]])
        ),
        Err(Error::BadDeviceId)
    ));
}

#[test]
fn a_locked_device_can_add_but_not_read() {
    let (shares, vault) = vault();
    // Sealing uses only public material.
    let sealed = vault
        .seal_entry(&entry("shop.example"), &mut OsRng)
        .unwrap();
    assert!(!sealed.windows(5).any(|w| w == b"alice"));
    let open = common::unlock(&vault, &shares[1], &shares[2]);
    assert_eq!(open.open_entry(&sealed).unwrap().host, "shop.example");
}

#[test]
fn forged_partial_is_rejected() {
    let (shares, vault) = vault();
    let ch = vault.challenge().unwrap();
    let good = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    // Device 2 answers for a different challenge (e.g. a replayed response).
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
    let other = create(&shares, &k).0;
    let bad = partial_unlock(&shares[1], &other.challenge().unwrap(), &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(
            &shares[0].public,
            &[good, bad],
            &ks(&[&shares[0], &shares[1]])
        ),
        Err(Error::BadPartial(2))
    ));
}

#[test]
fn bad_share_is_caught_during_dkg() {
    let dealt: Vec<_> = MEMBERS
        .iter()
        .map(|&m| dkg_deal(m, 2, CTX, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let mut shares: BTreeMap<u8, Scalar> = dealt
        .iter()
        .zip(MEMBERS)
        .map(|((s, _), d)| (d, s.share_for(1).unwrap()))
        .collect();
    *shares.get_mut(&3).unwrap() += Scalar::ONE;
    assert!(matches!(
        dkg_finalize(1, 2, &MEMBERS, CTX, &dealings, &shares),
        Err(Error::BadShare(3))
    ));
    // A dealing replayed under another session's context fails its proof.
    let shares: BTreeMap<u8, Scalar> = dealt
        .iter()
        .zip(MEMBERS)
        .map(|((s, _), d)| (d, s.share_for(1).unwrap()))
        .collect();
    assert!(matches!(
        dkg_finalize(1, 2, &MEMBERS, b"other-session", &dealings, &shares),
        Err(Error::BadDealing(_))
    ));
}

/// Device 3 is lost. Devices 1 and 2 reshare; a replacement takes id 3.
fn reshare_after_losing_3(old: &[KeyShare]) -> Vec<KeyShare> {
    reshare(&[&old[0], &old[1]], &MEMBERS)
        .into_values()
        .collect()
}

#[test]
fn reshare_keeps_the_vault_and_kills_the_lost_share() {
    let (old, vault) = vault();
    let new = reshare_after_losing_3(&old);

    // Same vault key, no re-encryption, and every new pair works.
    assert_eq!(new[0].public.group_public, old[0].public.group_public);
    assert_eq!(new[2].public.epoch, 1);
    for (a, b) in [(0, 1), (0, 2), (1, 2)] {
        assert_eq!(
            unlock_with(&vault, &new[a], &new[b]).unwrap(),
            entry("bank.com")
        );
    }

    // The lost device's old share cannot pair with a new share.
    let ch = vault.challenge().unwrap();
    let stale = partial_unlock(&old[2], &ch, &mut OsRng).unwrap();
    let fresh = partial_unlock(&new[0], &ch, &mut OsRng).unwrap();
    let both = ks(&[&new[0], &old[2]]);
    assert!(matches!(
        vault.unlock(&new[0].public, &[fresh.clone(), stale.clone()], &both),
        Err(Error::EpochMismatch)
    ));
    // Even if it lies about its epoch, its proof no longer verifies.
    let mut lying = stale;
    lying.epoch = 1;
    assert!(matches!(
        vault.unlock(&new[0].public, &[fresh, lying], &both),
        Err(Error::BadPartial(3))
    ));
}

#[test]
fn reshare_rejects_a_dealer_using_the_wrong_secret() {
    let old = shares();
    let participants = [1u8, 2];
    let (s1, d1) = reshare_deal(&old[0], &participants, 2, &mut OsRng).unwrap();
    // Device 2 deals a fresh random secret instead of its real share.
    let (s2, mut d2) = dkg_deal(2, 2, CTX, &mut OsRng).unwrap();
    d2.proof = None;
    let shares: BTreeMap<u8, Scalar> =
        [(1, s1.share_for(3).unwrap()), (2, s2.share_for(3).unwrap())].into();
    assert!(matches!(
        reshare_finalize(
            3,
            &old[0].public,
            &participants,
            2,
            &MEMBERS,
            &[d1, d2],
            &shares
        ),
        Err(Error::BadDealing(2))
    ));
}

#[test]
fn key_share_round_trips_through_storage() {
    let (shares, vault) = vault();
    let json = serde_json::to_string(&shares[0]).unwrap();
    let restored: KeyShare = serde_json::from_str(&json).unwrap();
    let vault_json = serde_json::to_string(&vault).unwrap();
    let vault: VaultPublic = serde_json::from_str(&vault_json).unwrap();
    assert_eq!(
        unlock_with(&vault, &restored, &shares[1]).unwrap(),
        entry("bank.com")
    );
}

#[test]
fn a_reshare_from_the_last_epoch_is_refused_not_wrapped() {
    // The old public shares come from the host; one claiming the last
    // epoch must not make a key share at epoch 0, as at setup.
    let old = shares();
    let dealt = [&old[0], &old[1]].map(|s| reshare_deal(s, &[1, 2], 2, &mut OsRng).unwrap());
    let dealings = dealt.each_ref().map(|(_, d)| d.clone());
    let mine: BTreeMap<u8, Scalar> = dealt
        .iter()
        .map(|(s, d)| (d.dealer, s.share_for(3).unwrap()))
        .collect();
    let mut public = old[0].public.clone();
    public.epoch = u32::MAX;
    let got = reshare_finalize(3, &public, &[1, 2], 2, &MEMBERS, &dealings, &mine);
    assert!(matches!(got, Err(Error::EpochMismatch)));
    public.epoch = u32::MAX - 1;
    let got = reshare_finalize(3, &public, &[1, 2], 2, &MEMBERS, &dealings, &mine).unwrap();
    assert_eq!(got.public.epoch, u32::MAX);
}
