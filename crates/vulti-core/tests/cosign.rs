//! Co-signers (docs/SPEC.md 6.35): enrollment with no key change, unlock
//! with a co-signer's partial, and its pieces of one-time codes.

mod common;

use common::{create, dkg_k, login, reshare, save, try_unlock};
use vulti_core::cosign::{enroll_finish, enroll_part, next_id, with_cosigner, without_cosigner};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{KeyShare, PublicShares};
use vulti_core::sync::VaultLog;
use vulti_core::totp::{parse_otpauth, Totp};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{UnlockedVault, VaultPublic};
use vulti_core::Error;

/// Co-signer `id` enrolled by `a` and `b`, which agreed `seed`.
fn enroll(a: &KeyShare, b: &KeyShare, id: u8, seed: [u8; 32]) -> vulti_core::Result<KeyShare> {
    let participants = [a.id, b.id];
    let parts = [
        enroll_part(a, &participants, id, &seed)?,
        enroll_part(b, &participants, id, &seed)?,
    ];
    enroll_finish(id, &a.public, &parts)
}

/// The asking device `asker` (with public shares `public`) opens the vault
/// with the helper's partial; the helper sends nothing more and gets
/// nothing back.
fn unlock_with(
    vault: &VaultPublic,
    public: &PublicShares,
    asker: &KeyShare,
    helper: &KeyShare,
) -> vulti_core::Result<UnlockedVault> {
    let r = vault.challenge()?;
    let partials = [
        partial_unlock(asker, &r, &mut OsRng)?,
        partial_unlock(helper, &r, &mut OsRng)?,
    ];
    vault.unlock(
        public,
        &partials,
        &[
            (asker.id, asker.pq.unwrap()),
            (helper.id, helper.pq.unwrap()),
        ],
    )
}

fn password(vault: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog) -> String {
    let r = u.reconcile(vault, log, 99, &mut OsRng).unwrap();
    r.entries[0].password.clone()
}

#[test]
fn a_cosigner_helps_any_device_unlock_and_nothing_else_changes() {
    let (s, k) = dkg_k(&[1, 2, 3]);
    let (vault, creator) = create(&s, &k);
    let mut log = VaultLog::default();
    save(
        &vault,
        &creator,
        &mut log,
        &login("a", "bank.com", "al", "pw1", 10),
    );

    let id = next_id(&s[0].public).unwrap();
    assert_eq!(id, 6);
    let watch = enroll(&s[0], &s[1], id, [7; 32]).unwrap();
    assert_eq!(watch.id, 6);
    assert_eq!(watch.public.epoch, s[0].public.epoch);

    // Device 3 took no part: it learns of the co-signer and opens with it.
    let public3 = with_cosigner(&s[2].public, 6).unwrap();
    assert_eq!(public3.cosigners, watch.public.cosigners);
    let u = unlock_with(&vault, &public3, &s[2], &watch).unwrap();
    assert_eq!(password(&vault, &u, &mut log), "pw1");
    // So do the two that enrolled it.
    let public1 = with_cosigner(&s[0].public, 6).unwrap();
    assert!(unlock_with(&vault, &public1, &s[0], &watch).is_ok());

    // The members and their shares are untouched: they still pair.
    assert!(try_unlock(&vault, &s[1], &s[2]).is_ok());
    assert_eq!(
        public1
            .verification_shares
            .keys()
            .copied()
            .collect::<Vec<_>>(),
        vec![1, 2, 3]
    );

    // A device that does not know the co-signer refuses its partial, and
    // so does one that removed it.
    assert_eq!(
        unlock_with(&vault, &s[2].public, &s[2], &watch).err(),
        Some(Error::BadPartial(6))
    );
    let removed = without_cosigner(&public3, 6);
    assert_eq!(
        unlock_with(&vault, &removed, &s[2], &watch).err(),
        Some(Error::BadPartial(6))
    );
}

#[test]
fn the_parts_must_agree_and_come_from_members() {
    let (s, _) = dkg_k(&[1, 2, 3]);
    let participants = [1, 2];
    // Different seeds: the masks do not cancel, and the share is refused.
    let parts = [
        enroll_part(&s[0], &participants, 6, &[1; 32]).unwrap(),
        enroll_part(&s[1], &participants, 6, &[2; 32]).unwrap(),
    ];
    assert_eq!(
        enroll_finish(6, &s[0].public, &parts).err(),
        Some(Error::BadShare(6))
    );
    // Not a co-signer id, a member's id, one participant, or not a member.
    assert_eq!(
        enroll_part(&s[0], &participants, 4, &[1; 32]).err(),
        Some(Error::BadDeviceId)
    );
    assert_eq!(
        enroll_part(&s[0], &participants, 3, &[1; 32]).err(),
        Some(Error::BadDeviceId)
    );
    assert_eq!(
        enroll_part(&s[0], &[1], 6, &[1; 32]).err(),
        Some(Error::BadThreshold)
    );
    assert_eq!(
        enroll_part(&s[0], &[2, 3], 6, &[1; 32]).err(),
        Some(Error::BadDeviceId)
    );
    // An id already taken by a co-signer.
    let watch = enroll(&s[0], &s[1], 6, [3; 32]).unwrap();
    assert_eq!(
        enroll(&watch, &s[1], 6, [3; 32]).err(),
        Some(Error::BadDeviceId)
    );
    assert_eq!(next_id(&watch.public).unwrap(), 7);
}

#[test]
fn a_two_device_vault_keeps_its_emergency_key() {
    let (s, k) = dkg_k(&[1, 2, 4]);
    let (vault, creator) = create(&s, &k);
    let mut log = VaultLog::default();
    save(
        &vault,
        &creator,
        &mut log,
        &login("a", "bank.com", "al", "pw1", 10),
    );
    let phone = enroll(&s[0], &s[1], 6, [9; 32]).unwrap();
    // The key still opens with a device: enrollment changed no share.
    assert!(try_unlock(&vault, &s[0], &s[2]).is_ok());
    let public2 = with_cosigner(&s[1].public, 6).unwrap();
    let u = unlock_with(&vault, &public2, &s[1], &phone).unwrap();
    assert_eq!(password(&vault, &u, &mut log), "pw1");
}

#[test]
fn a_one_device_vault_enrolls_with_its_key() {
    // Device 1 holds its share and opens its key (4) locally: it runs
    // both parts.
    let (s, k) = dkg_k(&[1, 4, 5]);
    let (vault, _) = create(&s, &k);
    let watch = enroll(&s[0], &s[1], 6, [5; 32]).unwrap();
    let public = with_cosigner(&s[0].public, 6).unwrap();
    assert!(unlock_with(&vault, &public, &s[0], &watch).is_ok());
}

#[test]
fn a_key_change_leaves_a_cosigner_out() {
    let (s, k) = dkg_k(&[1, 2, 3]);
    let (vault, _) = create(&s, &k);
    let watch = enroll(&s[0], &s[1], 6, [1; 32]).unwrap();
    let new = reshare(&[&s[0], &s[1]], &[1, 2, 3]);
    assert!(new[&3].public.cosigners.is_empty());
    let public = with_cosigner(&new[&3].public, 6).unwrap();
    assert_eq!(
        unlock_with(&vault, &public, &new[&3], &watch).err(),
        Some(Error::EpochMismatch)
    );
    // Enrolled again, at the new epoch, it helps again.
    let again = enroll(&new[&1], &new[&2], 6, [2; 32]).unwrap();
    assert!(unlock_with(&vault, &public, &new[&3], &again).is_ok());
}

#[test]
fn two_cosigners_are_two_shares() {
    // What the spec warns of: two co-signers together, with a copy of
    // the wrapped vault secret, open the vault.
    let (s, k) = dkg_k(&[1, 2, 3]);
    let (vault, _) = create(&s, &k);
    let watch = enroll(&s[0], &s[1], 6, [1; 32]).unwrap();
    let phone = enroll(&s[0], &s[1], 7, [2; 32]).unwrap();
    let public = with_cosigner(&with_cosigner(&s[0].public, 6).unwrap(), 7).unwrap();
    assert!(unlock_with(&vault, &public, &watch, &phone).is_ok());
}

#[test]
fn a_cosigners_code_piece_joins_a_devices_and_names_nothing() {
    let (s, k) = dkg_k(&[1, 2, 3]);
    let (_vault, u) = create(&s, &k);
    let mut e = login("a", "bank.com", "al", "pw1", 10);
    e.totp =
        Some(parse_otpauth("otpauth://totp/Bank:al?secret=JBSWY3DPEHPK3PXP&issuer=Bank").unwrap());
    let whole = e.totp.clone().unwrap();
    let mut alone = login("b", "mail.com", "al", "pw2", 10);
    alone.totp = Some(Totp {
        alone: true,
        ..whole.clone()
    });

    let pieces = u.cosigner_pieces(&[e.clone(), alone], 6).unwrap();
    assert_eq!(pieces.len(), 1, "a code kept on one device gives none");
    let (entry_id, piece) = &pieces[0];
    assert_eq!(entry_id, "a");
    assert_eq!(piece.piece, 6);
    assert!(piece.issuer.is_empty() && piece.account.is_empty());

    let mine = u.code_pieces(&[e], 1).unwrap()[0].totp.clone().unwrap();
    let joined = Totp::join(&mine, piece).unwrap();
    assert_eq!(
        joined.code_at(1_700_000_000).unwrap(),
        whole.code_at(1_700_000_000).unwrap()
    );
    assert_eq!(
        u.cosigner_pieces(&[], 3).err(),
        Some(Error::BadDeviceId),
        "a member id is not a co-signer's"
    );
}

#[test]
fn after_a_key_change_sealed_parts_bring_a_cosigner_back() {
    use vulti_core::cosign::{open_part, seal_part};
    use vulti_core::quick::SoftwareDeviceKey;
    let (s, k) = dkg_k(&[1, 2, 3]);
    let (vault, _) = create(&s, &k);
    let watch_key = SoftwareDeviceKey::generate(&mut OsRng);
    let watch_pub = watch_key.public_key().unwrap();
    let _old = enroll(&s[0], &s[1], 6, [1; 32]).unwrap();

    // Add device: 1 and 2 reshare; each seals its part for co-signer 6.
    let new = reshare(&[&s[0], &s[1]], &[1, 2, 3]);
    let seed = [4; 32];
    let sealed: Vec<Vec<u8>> = [&new[&1], &new[&2]]
        .iter()
        .map(|sh| {
            let part = enroll_part(sh, &[1, 2], 6, &seed).unwrap();
            seal_part(&part, &watch_pub, &mut OsRng).unwrap()
        })
        .collect();
    // Device 3 carries both to the co-signer; it cannot open them.
    let other = SoftwareDeviceKey::generate(&mut OsRng);
    assert!(open_part(&other, &other.public_key().unwrap(), &sealed[0]).is_err());
    let parts: Vec<_> = sealed
        .iter()
        .map(|x| open_part(&watch_key, &watch_pub, x).unwrap())
        .collect();
    let back = enroll_finish(6, &new[&1].public, &parts).unwrap();
    let public = with_cosigner(&new[&3].public, 6).unwrap();
    assert!(unlock_with(&vault, &public, &new[&3], &back).is_ok());
}

#[test]
fn a_member_proves_it_holds_its_share_and_a_cosigner_cannot() {
    use vulti_core::cosign::{prove_holds, verify_holds};
    let (s, _) = dkg_k(&[1, 2, 3]);
    let watch = enroll(&s[0], &s[1], 6, [1; 32]).unwrap();
    let ctx = b"nonce and new pin";
    let proof = prove_holds(&s[2], ctx, &mut OsRng).unwrap();
    assert!(verify_holds(&watch.public, &proof, ctx).is_ok());
    assert_eq!(
        verify_holds(&watch.public, &proof, b"another nonce").err(),
        Some(Error::BadPartial(3))
    );
    // A share of another vault proves nothing here.
    let (other, _) = dkg_k(&[1, 2, 3]);
    let wrong = prove_holds(&other[2], ctx, &mut OsRng).unwrap();
    assert!(verify_holds(&watch.public, &wrong, ctx).is_err());
    // A co-signer is no member: it has nothing to prove with.
    assert_eq!(
        prove_holds(&watch, ctx, &mut OsRng).err(),
        Some(Error::BadDeviceId)
    );
}
