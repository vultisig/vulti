//! The emergency key: a fourth key share, kept offline as a QR code, so that
//! a person who loses two of their three devices can still open the vault
//! with the one they have left (docs/SPEC.md 6.18).
//!
//! * **What it is.** The share for id [`EMERGENCY_ID`] (4) of the vault's
//!   threshold key. It is made by a reshare of all three devices to the
//!   members 1, 2, 3 and 4 ([`EXPORT_MEMBERS`]), so the threshold stays two:
//!   the emergency share plus any one device's share open the vault; the
//!   emergency share alone is one share and opens nothing.
//! * **Revocation.** Every reshare deals a new polynomial and moves the
//!   epoch on. A new export therefore replaces every share, and the old
//!   emergency share no longer combines with any device's share (wrong
//!   epoch, and it does not match the new verification share for id 4).
//!   Add device reshares to 1, 2 and 3 (a one-device vault's: to 1, 2 and
//!   a new 4), so it revokes the key too.
//! * **At rest.** The QR holds the share's scalar and epoch, encrypted under
//!   a key stretched from a passphrase the user picks
//!   (PBKDF2-HMAC-SHA256, 2^20 iterations, random salt; ChaCha20-Poly1305).
//!   It never holds the vault's name, so it cannot be used to test names.
//!
//! Text: `"VULTIK1:"` then upper-case hex of
//! `version (1) || log2 iterations (1) || salt (16) || nonce (12) ||
//! ciphertext of (epoch (4, big-endian) || scalar (32)) || tag (16)`,
//! 82 bytes, so 172 characters in QR alphanumeric mode.

use crate::error::{Error, Result};
use crate::group::DeviceId;
use crate::sharing::{KeyShare, PublicShares};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hmac::{Hmac, Mac};
use p256::elliptic_curve::{Field, PrimeField};
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRngCore;
use sha2::Sha256;
use zeroize::Zeroize;

/// The x-coordinate of the emergency share.
pub const EMERGENCY_ID: DeviceId = 4;
/// The x-coordinate of a one-device vault's second key (docs/SPEC.md
/// 6.27): a key in every way 4 is. The apps draw it as the picture key.
pub const SPARE_ID: DeviceId = 5;
/// Every id an emergency key can have.
pub const KEY_IDS: [DeviceId; 2] = [EMERGENCY_ID, SPARE_ID];
/// The members of a one-device vault: the device and its two keys.
pub const ONE_DEVICE_MEMBERS: [DeviceId; 3] = [1, EMERGENCY_ID, SPARE_ID];

/// Whether `id` is an emergency key's (4, or 5 in a one-device vault).
pub fn is_key_id(id: DeviceId) -> bool {
    KEY_IDS.contains(&id)
}
/// The members of a three-device export: the three devices and the emergency key.
pub const EXPORT_MEMBERS: [DeviceId; 4] = [1, 2, 3, EMERGENCY_ID];

/// The members an export deals to: the devices taking part (every device
/// of the vault) and the emergency key, in order. A two-device vault
/// exports to its two ids and 4 (docs/SPEC.md 6.21).
pub fn export_members(participants: &[DeviceId]) -> Vec<DeviceId> {
    let mut m: Vec<DeviceId> = participants
        .iter()
        .copied()
        .filter(|&d| d != EMERGENCY_ID)
        .collect();
    m.push(EMERGENCY_ID);
    m.sort_unstable();
    m.dedup();
    m
}

/// The shortest passphrase accepted, in characters after trimming.
pub const MIN_PASSPHRASE: usize = 8;

const PREFIX: &str = "VULTIK1:";
const VERSION: u8 = 1;
const LOG2_ITERATIONS: u8 = 20;
const AAD: &[u8] = b"vulti/emergency/v1";
const SALT: usize = 16;
const NONCE: usize = 12;
/// The share's epoch (4 bytes, big-endian) and scalar (32): what both the
/// QR and the picture hold.
const BODY: usize = 4 + 32;
const LEN: usize = 2 + SALT + NONCE + BODY + 16;

/// Trimmed passphrase, or an error if it is too short.
fn passphrase_bytes(passphrase: &str) -> Result<&[u8]> {
    let p = passphrase.trim();
    if p.chars().count() < MIN_PASSPHRASE {
        return Err(Error::BadPassphrase);
    }
    Ok(p.as_bytes())
}

const SHA256_IV: [u32; 8] = [
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
];

/// The SHA-256 state after one 64-byte block of `key ^ pad`.
fn keyed_state(key: &[u8; 64], pad: u8) -> [u32; 8] {
    let mut block = [0u8; 64];
    block.iter_mut().zip(key).for_each(|(b, k)| *b = k ^ pad);
    let mut state = SHA256_IV;
    sha2::compress256(&mut state, &[block.into()]);
    block.zeroize();
    state
}

/// Finish a hash whose first 64 bytes are already in `state` with a 32-byte
/// tail: one block, `tail || 0x80 || zeros || 768 bits`.
fn finish(state: &[u32; 8], tail: &[u8; 32]) -> [u8; 32] {
    let mut block = [0u8; 64];
    block[..32].copy_from_slice(tail);
    block[32] = 0x80;
    block[56..].copy_from_slice(&(96u64 * 8).to_be_bytes());
    let mut s = *state;
    sha2::compress256(&mut s, &[block.into()]);
    let mut out = [0u8; 32];
    out.as_chunks_mut::<4>()
        .0
        .iter_mut()
        .zip(s)
        .for_each(|(o, w)| *o = w.to_be_bytes());
    out
}

/// PBKDF2-HMAC-SHA256 with one 32-byte output block (RFC 8018). The loop
/// runs on precomputed inner and outer states, two compressions per
/// iteration, so it costs the same in a debug build as in a release one.
fn stretch(passphrase: &[u8], salt: &[u8], log2_iterations: u8) -> [u8; 32] {
    let mut key = [0u8; 64];
    if passphrase.len() > 64 {
        key[..32].copy_from_slice(&<Sha256 as sha2::Digest>::digest(passphrase));
    } else {
        key[..passphrase.len()].copy_from_slice(passphrase);
    }
    let inner = keyed_state(&key, 0x36);
    let outer = keyed_state(&key, 0x5c);
    let mut first =
        <Hmac<Sha256> as Mac>::new_from_slice(passphrase).expect("any key length is valid");
    first.update(salt);
    first.update(&1u32.to_be_bytes());
    let mut u: [u8; 32] = first.finalize().into_bytes().into();
    let mut out = u;
    for _ in 1..(1u32 << log2_iterations) {
        u = finish(&outer, &finish(&inner, &u));
        out.iter_mut().zip(u.iter()).for_each(|(o, x)| *o ^= x);
    }
    u.zeroize();
    key.zeroize();
    out
}

fn seal_scalar(
    epoch: u32,
    secret: &Scalar,
    passphrase: &str,
    rng: &mut impl CryptoRngCore,
) -> Result<String> {
    let pass = passphrase_bytes(passphrase)?;
    let mut header = vec![VERSION, LOG2_ITERATIONS];
    let mut salt = [0u8; SALT];
    let mut nonce = [0u8; NONCE];
    rng.fill_bytes(&mut salt);
    rng.fill_bytes(&mut nonce);
    let mut key = stretch(pass, &salt, LOG2_ITERATIONS);
    let mut body = body_of(epoch, secret);
    header.extend_from_slice(&salt);
    header.extend_from_slice(&nonce);
    let aad = [AAD, &header[..2]].concat();
    let ct = ChaCha20Poly1305::new((&key).into())
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: &body,
                aad: &aad,
            },
        )
        .map_err(|_| Error::Malformed);
    key.zeroize();
    body.zeroize();
    header.extend(ct?);
    Ok(format!("{PREFIX}{}", hex::encode_upper(header)))
}

/// The QR text for `share`, which must be an emergency share (id 4 or 5).
pub fn seal_emergency_key(
    share: &KeyShare,
    passphrase: &str,
    rng: &mut impl CryptoRngCore,
) -> Result<String> {
    if !is_key_id(share.id) {
        return Err(Error::BadDeviceId);
    }
    seal_scalar(share.public.epoch, &share.secret, passphrase, rng)
}

/// What the decoy vault shows for Export emergency key: the same text, of
/// the same length and under the same passphrase, holding a random scalar
/// that is a share of nothing.
pub fn decoy_emergency_key(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRngCore,
) -> Result<String> {
    let mut s = Scalar::random(&mut *rng);
    let out = seal_scalar(epoch, &s, passphrase, rng);
    s.zeroize();
    out
}

/// Whether scanned text is an emergency key (says nothing about whether it
/// opens anything).
pub fn is_emergency_key(text: &str) -> bool {
    parse(text).is_ok()
}

fn parse(text: &str) -> Result<Vec<u8>> {
    let hex_part = text.trim().strip_prefix(PREFIX).ok_or(Error::Malformed)?;
    let bytes = hex::decode(hex_part).map_err(|_| Error::Malformed)?;
    if bytes.len() != LEN || bytes[0] != VERSION || !(10..=24).contains(&bytes[1]) {
        return Err(Error::Malformed);
    }
    Ok(bytes)
}

/// An emergency key opened with its passphrase: the epoch and scalar of a
/// share, not yet tied to a vault.
pub struct OpenedKey {
    pub epoch: u32,
    secret: Scalar,
}

impl Drop for OpenedKey {
    fn drop(&mut self) {
        self.secret.zeroize();
    }
}

/// Decrypt the QR text. Fails with [`Error::Malformed`] for text that is
/// not an emergency key and [`Error::Decrypt`] for a wrong passphrase.
pub fn open_emergency_key(text: &str, passphrase: &str) -> Result<OpenedKey> {
    let bytes = parse(text)?;
    let pass = passphrase.trim().as_bytes();
    let (header, rest) = bytes.split_at(2);
    let (salt, rest) = rest.split_at(SALT);
    let (nonce, ct) = rest.split_at(NONCE);
    let mut key = stretch(pass, salt, header[1]);
    let aad = [AAD, header].concat();
    let body = ChaCha20Poly1305::new((&key).into())
        .decrypt(Nonce::from_slice(nonce), Payload { msg: ct, aad: &aad })
        .map_err(|_| Error::Decrypt);
    key.zeroize();
    let mut body = body?;
    let epoch = u32::from_be_bytes(body[..4].try_into().expect("4 bytes"));
    let repr: [u8; 32] = body[4..].try_into().map_err(|_| Error::Malformed)?;
    body.zeroize();
    let secret = Option::<Scalar>::from(Scalar::from_repr(repr.into())).ok_or(Error::Malformed)?;
    Ok(OpenedKey { epoch, secret })
}

impl OpenedKey {
    /// The emergency share of the vault that `own` (a device's share)
    /// belongs to. Fails with [`Error::EpochMismatch`] when the key was
    /// replaced (by a later export or by Add device) or belongs to another
    /// vault: its epoch must be the device's and its public point must be
    /// the device's verification share for a key id (4, or 5 in a
    /// one-device vault). The key carries no id; the match gives it.
    pub fn share_for(&self, own: &KeyShare) -> Result<KeyShare> {
        if self.epoch != own.public.epoch {
            return Err(Error::EpochMismatch);
        }
        let point = ProjectivePoint::GENERATOR * self.secret;
        let id = KEY_IDS
            .into_iter()
            .find(|id| {
                own.public
                    .verification_shares
                    .get(id)
                    .is_some_and(|v| v.to_projective() == point)
            })
            .ok_or(Error::EpochMismatch)?;
        Ok(KeyShare {
            id,
            secret: self.secret,
            public: own.public.clone(),
        })
    }
}

/// Restore on a new device (docs/SPEC.md 6.27): the two keys of a
/// one-device vault, with nothing else of the vault but its threshold key
/// `group_public` (from a version 2 backup), become its shares 4 and 5.
/// The keys carry no id: of the two orders, (4, 5) and (5, 4), the one
/// whose Lagrange combination of the keys' points is `group_public` is
/// right; the device's verification share (1) is interpolated the same way,
/// as points. The vault secret is never computed. Two keys of different
/// epochs: [`Error::NotAPair`]; keys that are not this vault's (no order
/// matches): [`Error::OtherVault`].
pub fn restore_pair(
    a: &OpenedKey,
    b: &OpenedKey,
    group_public: &PublicKey,
) -> Result<(KeyShare, KeyShare)> {
    if a.epoch != b.epoch {
        return Err(Error::NotAPair);
    }
    let (pa, pb) = (
        ProjectivePoint::GENERATOR * a.secret,
        ProjectivePoint::GENERATOR * b.secret,
    );
    for (ia, ib) in [(EMERGENCY_ID, SPARE_ID), (SPARE_ID, EMERGENCY_ID)] {
        let at = |x: u64| -> Result<ProjectivePoint> {
            Ok(pa * lagrange_at(x, ia, ib)? + pb * lagrange_at(x, ib, ia)?)
        };
        if at(0)? != group_public.to_projective() {
            continue;
        }
        let point = |p: ProjectivePoint| crate::group::pk(p);
        let public = PublicShares {
            epoch: a.epoch,
            threshold: 2,
            group_public: *group_public,
            verification_shares: [(1, point(at(1)?)?), (ia, point(pa)?), (ib, point(pb)?)]
                .into_iter()
                .collect(),
        };
        let share = |id, secret| KeyShare {
            id,
            secret,
            public: public.clone(),
        };
        let (ka, kb) = (share(ia, a.secret), share(ib, b.secret));
        return Ok(if ia == EMERGENCY_ID {
            (ka, kb)
        } else {
            (kb, ka)
        });
    }
    Err(Error::OtherVault)
}

/// The Lagrange coefficient at `x` of the share with id `i`, over the ids
/// `i` and `j`: `(x - j) / (i - j)`.
fn lagrange_at(x: u64, i: DeviceId, j: DeviceId) -> Result<Scalar> {
    let (x, i, j) = (
        Scalar::from(x),
        Scalar::from(i as u64),
        Scalar::from(j as u64),
    );
    let inv = Option::<Scalar>::from((i - j).invert()).ok_or(Error::BadDeviceId)?;
    Ok((x - j) * inv)
}

// ---------------------------------------------------------------- the picture

/// The emergency key as a picture (`crate::picture`): the share's epoch
/// and scalar, with no passphrase. The picture alone and any one device
/// open the vault; its only protection is that nobody knows it is a key.
pub struct PictureKey {
    body: [u8; BODY],
}

impl Drop for PictureKey {
    fn drop(&mut self) {
        self.body.zeroize();
    }
}

fn body_of(epoch: u32, secret: &Scalar) -> [u8; BODY] {
    let mut body = [0u8; BODY];
    body[..4].copy_from_slice(&epoch.to_be_bytes());
    body[4..].copy_from_slice(&secret.to_repr());
    body
}

impl PictureKey {
    /// The picture form of `share`, which must be an emergency share.
    pub fn from_share(share: &KeyShare) -> Result<Self> {
        if !is_key_id(share.id) {
            return Err(Error::BadDeviceId);
        }
        Ok(PictureKey {
            body: body_of(share.public.epoch, &share.secret),
        })
    }

    /// What the decoy vault draws: a share of nothing, the same size.
    pub fn decoy(epoch: u32, rng: &mut impl CryptoRngCore) -> Self {
        let mut s = Scalar::random(&mut *rng);
        let k = PictureKey {
            body: body_of(epoch, &s),
        };
        s.zeroize();
        k
    }

    /// The key as bytes, for the host of an export to hand it to the
    /// devices that took part, so they show it too. A decoy's bytes look
    /// the same. Secret.
    pub fn to_bytes(&self) -> Vec<u8> {
        self.body.to_vec()
    }

    /// The key from [`PictureKey::to_bytes`]. `None` if it is not one.
    pub fn from_bytes(bytes: &[u8]) -> Option<Self> {
        let body: [u8; BODY] = bytes.try_into().ok()?;
        Some(PictureKey { body })
    }

    /// A `size` x `size` RGBA picture of the key, its style, palette and
    /// decoration picked from `seed`: every call with a new seed draws a
    /// different picture of the same key.
    pub fn render(&self, seed: u64, size: u32) -> Vec<u8> {
        crate::picture::render(&self.body, seed, size)
    }
}

/// The emergency key drawn in an RGBA image, if it holds one. Says nothing
/// about which vault it belongs to, if any ([`OpenedKey::share_for`]).
pub fn open_picture(rgba: &[u8], width: usize, height: usize) -> Option<OpenedKey> {
    let mut body = crate::picture::read(rgba, width, height)?;
    let epoch = u32::from_be_bytes(body[..4].try_into().expect("4 bytes"));
    let repr: [u8; 32] = body[4..].try_into().expect("32 bytes");
    body.zeroize();
    let secret = Option::<Scalar>::from(Scalar::from_repr(repr.into()))?;
    Some(OpenedKey { epoch, secret })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The fast loop is ordinary PBKDF2: compare with HMAC, iteration by
    /// iteration, and with the RFC 7914 test vector.
    #[test]
    fn stretch_is_pbkdf2_hmac_sha256() {
        fn slow(p: &[u8], salt: &[u8], n: u32) -> [u8; 32] {
            let mac = || <Hmac<Sha256> as Mac>::new_from_slice(p).unwrap();
            let mut m = mac();
            m.update(salt);
            m.update(&1u32.to_be_bytes());
            let mut u: [u8; 32] = m.finalize().into_bytes().into();
            let mut out = u;
            for _ in 1..n {
                let mut m = mac();
                m.update(&u);
                u = m.finalize().into_bytes().into();
                out.iter_mut().zip(u.iter()).for_each(|(o, x)| *o ^= x);
            }
            out
        }
        let long = [7u8; 100];
        for p in [&b"passwd"[..], b"", &long[..], &[1u8; 64][..]] {
            assert_eq!(stretch(p, b"salt", 4), slow(p, b"salt", 16));
        }
        // RFC 7914 section 11: PBKDF2-HMAC-SHA256("passwd", "salt", 1).
        assert_eq!(
            hex::encode(stretch(b"passwd", b"salt", 0)),
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"
        );
    }
}
