//! The threshold vault key: DKG, two-device unlock and resharing.

mod common;

use common::{login, reshare, shares, CTX, MEMBERS};
use vulti_core::rng::OsRng;
use std::collections::BTreeMap;
use vulti_core::sharing::{dkg_deal, dkg_finalize, reshare_deal, reshare_finalize, KeyShare};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, VaultPublic};
use vulti_core::{Error, Scalar};

fn entry(host: &str) -> Entry {
    Entry {
        notes: "recovery: 1234".into(),
        ..login("e1", host, "alice", "correct horse", 1_800_000_000)
    }
}

fn unlock_with(vault: &VaultPublic, a: &KeyShare, b: &KeyShare) -> vulti_core::Result<Entry> {
    let ch = vault.unlock_challenge()?;
    let partials = [
        partial_unlock(a, &ch, &mut OsRng)?,
        partial_unlock(b, &ch, &mut OsRng)?,
    ];
    let sealed = vault.seal_entry(&entry("bank.com"), &mut OsRng)?;
    vault.unlock(&a.public, &partials)?.open_entry(&sealed)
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
    let shares = shares();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    for (a, b) in [(0, 1), (0, 2), (1, 2), (2, 0)] {
        assert_eq!(
            unlock_with(&vault, &shares[a], &shares[b]).unwrap(),
            entry("bank.com")
        );
    }
}

#[test]
fn one_device_cannot_unlock() {
    let shares = shares();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let one = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(&shares[0].public, std::slice::from_ref(&one)),
        Err(Error::NotEnoughDevices { need: 2, have: 1 })
    ));
    // Submitting the same device twice doesn't count as two.
    assert!(matches!(
        vault.unlock(&shares[0].public, &[one.clone(), one]),
        Err(Error::BadDeviceId)
    ));
}

#[test]
fn a_locked_device_can_add_but_not_read() {
    let shares = shares();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    // Sealing uses only public material.
    let sealed = vault
        .seal_entry(&entry("shop.example"), &mut OsRng)
        .unwrap();
    assert!(!sealed.windows(5).any(|w| w == b"alice"));
    let ch = vault.unlock_challenge().unwrap();
    let partials = [
        partial_unlock(&shares[1], &ch, &mut OsRng).unwrap(),
        partial_unlock(&shares[2], &ch, &mut OsRng).unwrap(),
    ];
    let open = vault.unlock(&shares[1].public, &partials).unwrap();
    assert_eq!(open.open_entry(&sealed).unwrap().host, "shop.example");
}

#[test]
fn forged_partial_is_rejected() {
    let shares = shares();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let good = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    // Device 2 answers for a different challenge (e.g. a replayed response).
    let other = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let bad = partial_unlock(&shares[1], &other.unlock_challenge().unwrap(), &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(&shares[0].public, &[good, bad]),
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
    let old = shares();
    let vault = VaultPublic::create(&old[0].public.group_public, &mut OsRng).unwrap();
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
    let ch = vault.unlock_challenge().unwrap();
    let stale = partial_unlock(&old[2], &ch, &mut OsRng).unwrap();
    let fresh = partial_unlock(&new[0], &ch, &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(&new[0].public, &[fresh.clone(), stale.clone()]),
        Err(Error::EpochMismatch)
    ));
    // Even if it lies about its epoch, its proof no longer verifies.
    let mut lying = stale;
    lying.epoch = 1;
    assert!(matches!(
        vault.unlock(&new[0].public, &[fresh, lying]),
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
    let shares = shares();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let json = serde_json::to_string(&shares[0]).unwrap();
    let restored: KeyShare = serde_json::from_str(&json).unwrap();
    let vault_json = serde_json::to_string(&vault).unwrap();
    let vault: VaultPublic = serde_json::from_str(&vault_json).unwrap();
    assert_eq!(
        unlock_with(&vault, &restored, &shares[1]).unwrap(),
        entry("bank.com")
    );
}
