//! The signing root (docs/SPEC.md 6.31): a second threshold key, on
//! Ed25519, whose keys two devices sign with together. Every signature here
//! is checked by `ed25519-dalek`, which knows nothing of how it was made.

mod common;

use curve25519_dalek::edwards::CompressedEdwardsY;
use curve25519_dalek::{EdwardsPoint, Scalar};
use ed25519_dalek::{Signature, VerifyingKey};
use sha2::{Digest, Sha512};
use std::collections::BTreeMap;
use vulti_core::emergency::{open_emergency_key, seal_emergency_key, HiddenKey, EMERGENCY_ID};
use vulti_core::error::Error;
use vulti_core::frost::{aggregate, commit, cosign, public_key, sign_share, RootShare};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{
    dkg_deal_on, dkg_finalize_from, reshare_deal, reshare_finalize, DealerSecret, Dealing,
};
use vulti_core::ssh::{ed25519_blob, Signable};
use vulti_core::Ed25519;

const CTX: &[u8] = b"frost-test";
const KEY: [u8; 16] = [7u8; 16];

/// A root made by `dealers` for `members`, by id.
fn root(dealers: &[u8], members: &[u8]) -> BTreeMap<u8, RootShare> {
    let dealt: Vec<(DealerSecret<Ed25519>, Dealing<Ed25519>)> = dealers
        .iter()
        .map(|&d| dkg_deal_on::<Ed25519>(d, 2, CTX, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(dealers)
                .map(|((s, _), &d)| (d, s.share_for(me).unwrap()))
                .collect();
            let share =
                dkg_finalize_from(me, 2, dealers, members, CTX, &dealings, &shares).unwrap();
            (me, share)
        })
        .collect()
}

fn reshare(dealers: &[&RootShare], members: &[u8]) -> BTreeMap<u8, RootShare> {
    let participants: Vec<u8> = dealers.iter().map(|s| s.id).collect();
    let dealt: Vec<_> = dealers
        .iter()
        .map(|s| reshare_deal(s, &participants, 2, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(&participants)
                .map(|((s, _), &d)| (d, s.share_for(me).unwrap()))
                .collect();
            let share = reshare_finalize(
                me,
                &dealers[0].public,
                &participants,
                2,
                members,
                &dealings,
                &shares,
            )
            .unwrap();
            (me, share)
        })
        .collect()
}

fn put(out: &mut Vec<u8>, s: &[u8]) {
    out.extend_from_slice(&(s.len() as u32).to_be_bytes());
    out.extend_from_slice(s);
}

/// The data of a sign-in as `git` with the Ed25519 key `key`.
fn login(key: &[u8; 32]) -> Vec<u8> {
    let mut d = Vec::new();
    put(&mut d, &[3u8; 32]);
    d.push(50);
    put(&mut d, b"git");
    put(&mut d, b"ssh-connection");
    put(&mut d, b"publickey");
    d.push(1);
    put(&mut d, b"ssh-ed25519");
    put(&mut d, &ed25519_blob(key));
    d
}

/// The data of a git commit's signature.
fn commit_signature() -> Vec<u8> {
    let mut d = b"SSHSIG".to_vec();
    put(&mut d, b"git");
    put(&mut d, b"");
    put(&mut d, b"sha512");
    put(&mut d, &Sha512::digest(b"tree 1234\n"));
    d
}

/// A signature by `asker` and `other`, as two devices make one: the asker
/// commits and asks, the other co-signs, the asker finishes.
fn sign(
    asker: &RootShare,
    other: &RootShare,
    key_id: &[u8],
    data: &[u8],
) -> vulti_core::Result<[u8; 64]> {
    let key = ed25519_blob(&public_key(&asker.public, key_id)?);
    let message = Signable::parse(data, &key)?;
    let (nonces, mine) = commit(asker, key_id)?;
    // What crosses to the other device: the bytes, the key id, the asker's
    // id and commitment. It parses the bytes itself.
    let theirs = {
        let key = ed25519_blob(&public_key(&other.public, key_id)?);
        let message = Signable::parse(data, &key)?;
        cosign(other, key_id, &message, asker.id, &mine)?
    };
    let commitments = BTreeMap::from([(asker.id, mine), (other.id, theirs.commitment)]);
    let own = sign_share(asker, key_id, &message, &commitments, nonces)?;
    let shares = BTreeMap::from([(asker.id, own), (other.id, theirs.share)]);
    aggregate(&asker.public, key_id, &message, &commitments, &shares)
}

fn verifies(key: &[u8; 32], data: &[u8], signature: &[u8; 64]) -> bool {
    VerifyingKey::from_bytes(key)
        .unwrap()
        .verify_strict(data, &Signature::from_bytes(signature))
        .is_ok()
}

#[test]
fn any_two_devices_sign_and_plain_ed25519_verifies() {
    let shares = root(&[1, 2, 3], &[1, 2, 3]);
    let key = public_key(&shares[&1].public, &KEY).unwrap();
    assert!(shares
        .values()
        .all(|s| public_key(&s.public, &KEY).unwrap() == key));
    for data in [login(&key), commit_signature()] {
        for (a, b) in [(1, 2), (2, 1), (1, 3), (3, 2)] {
            let signature = sign(&shares[&a], &shares[&b], &KEY, &data).unwrap();
            assert!(verifies(&key, &data, &signature), "devices {a} and {b}");
        }
    }
}

#[test]
fn a_key_is_the_root_moved_by_a_hash_of_its_id() {
    let shares = root(&[1, 2, 3], &[1, 2, 3]);
    let public = &shares[&1].public;
    let root_bytes = serde_json::to_value(public.group_public).unwrap();
    let root_bytes = hex::decode(root_bytes.as_str().unwrap()).unwrap();
    // H("vulti/ssh-key/v1", R, key id), every part length-prefixed.
    let mut h = Sha512::new();
    for part in [&b"vulti/ssh-key/v1"[..], &root_bytes, &KEY] {
        h.update((part.len() as u32).to_be_bytes());
        h.update(part);
    }
    let t = Scalar::from_bytes_mod_order_wide(&h.finalize().into());
    let r = CompressedEdwardsY(root_bytes.clone().try_into().unwrap())
        .decompress()
        .unwrap();
    let want = (r + EdwardsPoint::mul_base(&t)).compress().to_bytes();
    assert_eq!(public_key(public, &KEY).unwrap(), want);

    // Another id is another key, and neither signs for the other.
    let other_id = [8u8; 16];
    let other = public_key(public, &other_id).unwrap();
    assert_ne!(other, want);
    let data = commit_signature();
    let signature = sign(&shares[&1], &shares[&2], &KEY, &data).unwrap();
    assert!(verifies(&want, &data, &signature));
    assert!(!verifies(&other, &data, &signature));
    assert_eq!(
        public_key(public, &[1u8; 15]).unwrap_err(),
        Error::Malformed
    );
}

#[test]
fn a_sign_in_for_another_key_is_refused_by_either_device() {
    let shares = root(&[1, 2, 3], &[1, 2, 3]);
    let other_id = [8u8; 16];
    let other = public_key(&shares[&1].public, &other_id).unwrap();
    // The bytes name key `other`; the request says to use key `KEY`.
    let data = login(&other);
    let message = Signable::parse(&data, &ed25519_blob(&other)).unwrap();
    let (_, mine) = commit(&shares[&1], &KEY).unwrap();
    assert_eq!(
        cosign(&shares[&2], &KEY, &message, 1, &mine).err(),
        Some(Error::NotSignable)
    );
    assert_eq!(
        sign(&shares[&1], &shares[&2], &KEY, &data).unwrap_err(),
        Error::NotSignable
    );
    // And bytes that are no SSH request at all are never signable.
    assert_eq!(
        sign(&shares[&1], &shares[&2], &KEY, b"pay mallory").unwrap_err(),
        Error::NotSignable
    );
}

#[test]
fn a_wrong_share_fails_and_a_device_cannot_co_sign_with_itself() {
    let shares = root(&[1, 2, 3], &[1, 2, 3]);
    let key = public_key(&shares[&1].public, &KEY).unwrap();
    let data = commit_signature();
    let message = Signable::parse(&data, &ed25519_blob(&key)).unwrap();
    let (nonces, mine) = commit(&shares[&1], &KEY).unwrap();
    let mut theirs = cosign(&shares[&2], &KEY, &message, 1, &mine).unwrap();
    theirs.share[0] ^= 1;
    let commitments = BTreeMap::from([(1, mine.clone()), (2, theirs.commitment.clone())]);
    let own = sign_share(&shares[&1], &KEY, &message, &commitments, nonces).unwrap();
    let signed = BTreeMap::from([(1, own), (2, theirs.share)]);
    assert_eq!(
        aggregate(&shares[&1].public, &KEY, &message, &commitments, &signed).unwrap_err(),
        Error::SignFailed
    );
    assert_eq!(
        cosign(&shares[&1], &KEY, &message, 1, &mine).err(),
        Some(Error::BadDeviceId)
    );
    // One commitment is not a signing set.
    let (nonces, mine) = commit(&shares[&1], &KEY).unwrap();
    let alone = BTreeMap::from([(1, mine)]);
    assert!(matches!(
        sign_share(&shares[&1], &KEY, &message, &alone, nonces),
        Err(Error::NotEnoughDevices { need: 2, have: 1 })
    ));
    // Nonces made for one key do not sign with another.
    let (nonces, mine) = commit(&shares[&1], &KEY).unwrap();
    let both = BTreeMap::from([(1, mine), (2, theirs.commitment)]);
    assert_eq!(
        sign_share(&shares[&1], &[8u8; 16], &message, &both, nonces).unwrap_err(),
        Error::SignFailed
    );
}

#[test]
fn a_reshare_keeps_every_key_and_kills_the_lost_share() {
    let old = root(&[1, 2, 3], &[1, 2, 3]);
    let key = public_key(&old[&1].public, &KEY).unwrap();
    // Device 3 is lost; 1 and 2 reshare, and a new device takes its id.
    let new = reshare(&[&old[&1], &old[&2]], &[1, 2, 3]);
    assert_eq!(public_key(&new[&3].public, &KEY).unwrap(), key);
    assert_eq!(new[&1].public.epoch, old[&1].public.epoch + 1);
    let data = login(&key);
    let signature = sign(&new[&3], &new[&1], &KEY, &data).unwrap();
    assert!(verifies(&key, &data, &signature));
    // The lost device's share makes nothing with a new one.
    assert_eq!(
        sign(&old[&3], &new[&1], &KEY, &data).unwrap_err(),
        Error::SignFailed
    );
    assert_eq!(
        sign(&new[&1], &old[&3], &KEY, &data).unwrap_err(),
        Error::SignFailed
    );
}

#[test]
fn two_devices_make_a_root_for_every_member() {
    // As a reshare does it in a vault that had none: 1 and 2 deal, for
    // themselves, the device that is away and the emergency key.
    let shares = root(&[1, 2], &[1, 2, 3, 4]);
    let key = public_key(&shares[&1].public, &KEY).unwrap();
    let data = commit_signature();
    let signature = sign(&shares[&3], &shares[&4], &KEY, &data).unwrap();
    assert!(verifies(&key, &data, &signature));
    // One dealer is not enough.
    let (secret, dealing) = dkg_deal_on::<Ed25519>(1, 2, CTX, &mut OsRng).unwrap();
    let mine = BTreeMap::from([(1, secret.share_for(1).unwrap())]);
    assert!(matches!(
        dkg_finalize_from(1, 2, &[1], &[1, 2, 3], CTX, &[dealing], &mine),
        Err(Error::NotEnoughDevices { need: 2, have: 1 })
    ));
}

#[test]
fn the_emergency_key_carries_its_share_of_the_root() {
    // A vault of three devices exports its key: shares of x, k and the
    // root for 1, 2, 3 and 4.
    let devices = common::dkg(&common::MEMBERS);
    let exported = common::reshare(&devices.iter().collect::<Vec<_>>(), &[1, 2, 3, 4]);
    let roots = root(&[1, 2, 3], &[1, 2, 3, 4]);
    let with_root = |id: u8| exported[&id].clone().with_sign(Some(roots[&id].clone()));
    let (device, key) = (with_root(1), with_root(EMERGENCY_ID));
    let public = public_key(&roots[&1].public, &KEY).unwrap();
    let data = commit_signature();

    // As a QR code.
    let qr = seal_emergency_key(&key, "correct horse", &mut OsRng).unwrap();
    assert_eq!(qr.len(), 8 + 2 * (2 + 16 + 12 + 116 + 16));
    let opened = open_emergency_key(&qr, "correct horse").unwrap();
    let restored = opened.share_for(&device).unwrap();
    let signature = sign(
        device.sign.as_deref().unwrap(),
        restored.sign.as_deref().unwrap(),
        &KEY,
        &data,
    )
    .unwrap();
    assert!(verifies(&public, &data, &signature));

    // Under a picture key.
    let hidden = HiddenKey::random(&mut OsRng);
    let sealed = hidden.seal(&key, &mut OsRng).unwrap();
    assert_eq!(sealed.len(), 145);
    let restored = hidden.open(&sealed).unwrap().share_for(&device).unwrap();
    assert!(restored.sign.is_some());

    // A key whose root share is of another root is not this vault's.
    let other_roots = root(&[1, 2, 3], &[1, 2, 3, 4]);
    let stranger = exported[&EMERGENCY_ID]
        .clone()
        .with_sign(Some(other_roots[&EMERGENCY_ID].clone()));
    let qr = seal_emergency_key(&stranger, "correct horse", &mut OsRng).unwrap();
    assert_eq!(
        open_emergency_key(&qr, "correct horse")
            .unwrap()
            .share_for(&device)
            .err(),
        Some(Error::EpochMismatch)
    );

    // A vault with no root: the key has none, and still opens.
    let plain = &exported[&EMERGENCY_ID];
    let qr = seal_emergency_key(plain, "correct horse", &mut OsRng).unwrap();
    let restored = open_emergency_key(&qr, "correct horse")
        .unwrap()
        .share_for(&exported[&1])
        .unwrap();
    assert!(restored.sign.is_none());
}
