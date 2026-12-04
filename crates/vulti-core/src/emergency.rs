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
//! 82 bytes, so 172 characters in QR alphanumeric mode. A version 3 vault's
//! key (docs/PQ-HYBRID.md 5.3) is version 3: its body is the epoch, the
//! P-384 scalar (48) and the member's share of `k` (32), 130 bytes, 268
//! characters.

use crate::error::{Error, Result};
use crate::group::{DeviceId, VaultCurve};
use crate::sharing::{KeyShare, PublicShares};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hmac::{Hmac, Mac};
use p256::elliptic_curve::group::Group;
use p256::elliptic_curve::{Field, PrimeField};
use p256::{ProjectivePoint, PublicKey, Scalar};
use p384::NistP384;
use rand_core::CryptoRng;
use sha2::Sha256;
use zeroize::Zeroize;

/// The x-coordinate of the emergency share.
pub const EMERGENCY_ID: DeviceId = 4;
/// The x-coordinate of a one-device vault's second key (docs/SPEC.md
/// 6.27): a key in every way 4 is. The apps draw it as the picture key.
pub const SPARE_ID: DeviceId = 5;
/// Every id an emergency key can have.
pub const KEY_IDS: [DeviceId; 2] = [EMERGENCY_ID, SPARE_ID];
/// The members of a one-device vault: the device and its code and key.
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
/// A one-device vault's code: the body also holds the picture key's
/// sealed share (5), so the code and the picture restore with no device.
const VERSION_WITH_SPARE: u8 = 2;
const LOG2_ITERATIONS: u8 = 20;
const AAD: &[u8] = b"vulti/emergency/v1";
const SALT: usize = 16;
const NONCE: usize = 12;
/// The share's epoch (4 bytes, big-endian) and scalar (32): what both the
/// QR and the picture hold.
const BODY: usize = 4 + 32;
const LEN: usize = 2 + SALT + NONCE + BODY + 16;
/// A version 3 vault's key.
const VERSION3: u8 = 3;
/// Its body: the epoch (4), the share of `x` (P-384, 48) and of `k` (32).
const BODY3: usize = 4 + 48 + 32;
const LEN3: usize = 2 + SALT + NONCE + BODY3 + 16;
/// A version 3 one-device vault's code: the version 3 body, then the
/// picture key's sealed share (format 3).
const VERSION3_WITH_SPARE: u8 = 4;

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
    spare: Option<&[u8]>,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let version = if spare.is_some() {
        VERSION_WITH_SPARE
    } else {
        VERSION
    };
    seal_body(version, &body_of(epoch, secret), spare, passphrase, rng)
}

fn seal_body(
    version: u8,
    plain: &[u8],
    spare: Option<&[u8]>,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let pass = passphrase_bytes(passphrase)?;
    let mut header = vec![version, LOG2_ITERATIONS];
    let mut salt = [0u8; SALT];
    let mut nonce = [0u8; NONCE];
    rng.fill_bytes(&mut salt);
    rng.fill_bytes(&mut nonce);
    let mut key = stretch(pass, &salt, LOG2_ITERATIONS);
    let mut body = plain.to_vec();
    body.extend_from_slice(spare.unwrap_or_default());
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
    rng: &mut impl CryptoRng,
) -> Result<String> {
    if !is_key_id(share.id) {
        return Err(Error::BadDeviceId);
    }
    seal_scalar(share.public.epoch, &share.secret, None, passphrase, rng)
}

/// [`seal_emergency_key`] in a version 3 vault: the share of `x` and the
/// key's share of `k`.
pub fn seal_emergency_key_v3(
    share: &KeyShare<NistP384>,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    if !is_key_id(share.id) {
        return Err(Error::BadDeviceId);
    }
    let mut body = body3_of(share)?;
    let out = seal_body(VERSION3, &body, None, passphrase, rng);
    body.zeroize();
    out
}

/// [`decoy_emergency_key`] in a version 3 vault: as long as
/// [`seal_emergency_key_v3`]'s text.
pub fn decoy_emergency_key_v3(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let mut body = [0u8; BODY3];
    rng.fill_bytes(&mut body);
    body[..4].copy_from_slice(&epoch.to_be_bytes());
    // Valid scalars, as a real key's are.
    body[4..52].copy_from_slice(&p384::Scalar::random(&mut *rng).to_repr());
    body[52..].copy_from_slice(&Scalar::random(&mut *rng).to_repr());
    let out = seal_body(VERSION3, &body, None, passphrase, rng);
    body.zeroize();
    out
}

fn body3_of(share: &KeyShare<NistP384>) -> Result<[u8; BODY3]> {
    let k = share.pq.ok_or(Error::Malformed)?;
    let mut body = [0u8; BODY3];
    body[..4].copy_from_slice(&share.public.epoch.to_be_bytes());
    body[4..52].copy_from_slice(&share.secret.to_repr());
    body[52..].copy_from_slice(&k.to_repr());
    Ok(body)
}

/// The code of a one-device vault (docs/SPEC.md 6.18, "The one-device
/// code"): share 4 and, beside it, share 5 sealed under the picture's key
/// (`spare`, from [`HiddenKey::seal`]), all under `passphrase`. The code,
/// its passphrase and the picture restore the vault with no device.
pub fn seal_emergency_code(
    share: &KeyShare,
    spare: &[u8],
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    if share.id != EMERGENCY_ID || spare.len() != SEALED_LEN || spare[0] != SEALED_FORMAT {
        return Err(Error::BadDeviceId);
    }
    seal_scalar(
        share.public.epoch,
        &share.secret,
        Some(spare),
        passphrase,
        rng,
    )
}

/// [`seal_emergency_code`] in a version 3 vault: the code carries share 4
/// with its share of `k`, and share 5 as [`HiddenKey::seal_v3`] sealed it.
pub fn seal_emergency_code_v3(
    share: &KeyShare<NistP384>,
    spare: &[u8],
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    if share.id != EMERGENCY_ID || spare.len() != SEALED_LEN3 || spare[0] != SEALED_FORMAT3 {
        return Err(Error::BadDeviceId);
    }
    let mut body = body3_of(share)?;
    let out = seal_body(VERSION3_WITH_SPARE, &body, Some(spare), passphrase, rng);
    body.zeroize();
    out
}

/// [`decoy_emergency_code`] in a version 3 vault: as long as
/// [`seal_emergency_code_v3`]'s text.
pub fn decoy_emergency_code_v3(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let mut body = [0u8; BODY3];
    body[..4].copy_from_slice(&epoch.to_be_bytes());
    body[4..52].copy_from_slice(&p384::Scalar::random(&mut *rng).to_repr());
    body[52..].copy_from_slice(&Scalar::random(&mut *rng).to_repr());
    let spare = HiddenKey::decoy_sealed(true, rng);
    let out = seal_body(VERSION3_WITH_SPARE, &body, Some(&spare), passphrase, rng);
    body.zeroize();
    out
}

/// What the decoy vault shows for Export emergency key: the same text, of
/// the same length and under the same passphrase, holding a random scalar
/// that is a share of nothing.
pub fn decoy_emergency_key(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let mut s = Scalar::random(&mut *rng);
    let out = seal_scalar(epoch, &s, None, passphrase, rng);
    s.zeroize();
    out
}

/// [`decoy_emergency_key`] for a one-device vault: the same length as
/// [`seal_emergency_code`], its sealed share random.
pub fn decoy_emergency_code(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let mut s = Scalar::random(&mut *rng);
    let mut spare = vec![0u8; SEALED_LEN];
    rng.fill_bytes(&mut spare);
    spare[0] = SEALED_FORMAT;
    let out = seal_scalar(epoch, &s, Some(&spare), passphrase, rng);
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
    let size_ok = match bytes.first() {
        Some(&VERSION) => bytes.len() == LEN,
        Some(&VERSION_WITH_SPARE) => bytes.len() == LEN + SEALED_LEN,
        Some(&VERSION3) => bytes.len() == LEN3,
        Some(&VERSION3_WITH_SPARE) => bytes.len() == LEN3 + SEALED_LEN3,
        _ => false,
    };
    if !size_ok || !(10..=24).contains(&bytes[1]) {
        return Err(Error::Malformed);
    }
    Ok(bytes)
}

/// An emergency key opened with its passphrase: the epoch and scalar of a
/// share, not yet tied to a vault.
pub struct OpenedKey {
    pub epoch: u32,
    secret: Secret,
    /// From a one-device vault's code: share 5, sealed under the picture's
    /// key ([`HiddenKey::open`]).
    pub spare: Option<Vec<u8>>,
}

/// An emergency key's share: of a version 1 vault's key, or of a version
/// 3 vault's `x` with its share of `k`.
enum Secret {
    V1(Scalar),
    V3 { x: p384::Scalar, k: Scalar },
}

impl Drop for Secret {
    fn drop(&mut self) {
        match self {
            Self::V1(s) => s.zeroize(),
            Self::V3 { x, k } => {
                x.zeroize();
                k.zeroize();
            }
        }
    }
}

impl Secret {
    /// A version 1 vault's; [`Error::EpochMismatch`] (another vault's key)
    /// otherwise.
    fn v1(&self) -> Result<&Scalar> {
        match self {
            Self::V1(s) => Ok(s),
            Self::V3 { .. } => Err(Error::EpochMismatch),
        }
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
    let split = match header[0] {
        VERSION3 | VERSION3_WITH_SPARE => BODY3,
        _ => BODY,
    };
    let spare = (body.len() > split).then(|| body[split..].to_vec());
    let opened = opened_of(&body[..split], spare);
    body.zeroize();
    opened
}

/// A body of either length: [`BODY`] (version 1) or [`BODY3`].
fn opened_of(body: &[u8], spare: Option<Vec<u8>>) -> Result<OpenedKey> {
    let epoch = u32::from_be_bytes(body[..4].try_into().map_err(|_| Error::Malformed)?);
    let p256_at = |at: usize| -> Result<Scalar> {
        let mut repr: [u8; 32] = body[at..at + 32].try_into().map_err(|_| Error::Malformed)?;
        let s = Option::<Scalar>::from(Scalar::from_repr(repr.into()));
        repr.zeroize();
        s.ok_or(Error::Malformed)
    };
    let secret = match body.len() {
        BODY => Secret::V1(p256_at(4)?),
        BODY3 => {
            let mut repr: [u8; 48] = body[4..52].try_into().map_err(|_| Error::Malformed)?;
            let x = Option::<p384::Scalar>::from(p384::Scalar::from_repr(repr.into()));
            repr.zeroize();
            Secret::V3 {
                x: x.ok_or(Error::Malformed)?,
                k: p256_at(52)?,
            }
        }
        _ => return Err(Error::Malformed),
    };
    Ok(OpenedKey {
        epoch,
        secret,
        spare,
    })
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
        let secret = *self.secret.v1()?;
        let point = ProjectivePoint::GENERATOR * secret;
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
            secret,
            public: own.public.clone(),
            sealed_key: None,
            pq: None,
        })
    }

    /// [`Self::share_for`] in a version 3 vault: the share of `x`, checked
    /// the same way, with its share of `k` (which nothing can check: a
    /// wrong one fails the unlock).
    pub fn share_for_v3(&self, own: &KeyShare<NistP384>) -> Result<KeyShare<NistP384>> {
        let Secret::V3 { x, k } = &self.secret else {
            return Err(Error::EpochMismatch);
        };
        if self.epoch != own.public.epoch {
            return Err(Error::EpochMismatch);
        }
        let point = p384::ProjectivePoint::GENERATOR * x;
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
            secret: *x,
            public: own.public.clone(),
            sealed_key: None,
            pq: Some(*k),
        })
    }
}

/// Restore on a new device (docs/SPEC.md 6.27): the code and the key of a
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
    pair_shares(
        a.epoch,
        (*a.secret.v1()?, None),
        (*b.secret.v1()?, None),
        group_public,
    )
}

/// [`restore_pair`] in a version 3 vault (`group_public` from its backup's
/// public part): shares 4 and 5 of the P-384 key, each with its share of
/// `k`. Nothing checks the shares of `k` here: a wrong one fails
/// [`crate::vault::VaultPublic::restore_v3`]. A version 1 key with a
/// version 3 backup, or the reverse, is another vault's:
/// [`Error::OtherVault`].
pub fn restore_pair_v3(
    a: &OpenedKey,
    b: &OpenedKey,
    group_public: &p384::PublicKey,
) -> Result<(KeyShare<NistP384>, KeyShare<NistP384>)> {
    let (Secret::V3 { x: xa, k: ka }, Secret::V3 { x: xb, k: kb }) = (&a.secret, &b.secret) else {
        return Err(Error::OtherVault);
    };
    if a.epoch != b.epoch {
        return Err(Error::NotAPair);
    }
    pair_shares(a.epoch, (*xa, Some(*ka)), (*xb, Some(*kb)), group_public)
}

/// Shares 4 and 5 from two keys' secrets (each with its share of `k`, in a
/// version 3 vault), whichever is which.
fn pair_shares<C: VaultCurve>(
    epoch: u32,
    a: (C::Scalar, Option<Scalar>),
    b: (C::Scalar, Option<Scalar>),
    group_public: &C::Public,
) -> Result<(KeyShare<C>, KeyShare<C>)> {
    let (pa, pb) = (C::Point::generator() * a.0, C::Point::generator() * b.0);
    for (ia, ib) in [(EMERGENCY_ID, SPARE_ID), (SPARE_ID, EMERGENCY_ID)] {
        let at = |x: u64| -> Result<C::Point> {
            Ok(pa * lagrange_at::<C>(x, ia, ib)? + pb * lagrange_at::<C>(x, ib, ia)?)
        };
        if at(0)? != C::point(group_public) {
            continue;
        }
        let public = PublicShares {
            epoch,
            threshold: 2,
            group_public: *group_public,
            verification_shares: [
                (1, C::public(at(1)?)?),
                (ia, C::public(pa)?),
                (ib, C::public(pb)?),
            ]
            .into_iter()
            .collect(),
        };
        let share = |id, (secret, pq): (C::Scalar, Option<Scalar>)| KeyShare {
            id,
            secret,
            public: public.clone(),
            sealed_key: None,
            pq,
        };
        let (ka, kb) = (share(ia, a), share(ib, b));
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
fn lagrange_at<C: VaultCurve>(x: u64, i: DeviceId, j: DeviceId) -> Result<C::Scalar> {
    let (x, i, j) = (
        C::Scalar::from(x),
        C::Scalar::from(i as u64),
        C::Scalar::from(j as u64),
    );
    let inv = Option::<C::Scalar>::from((i - j).invert()).ok_or(Error::BadDeviceId)?;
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
    pub fn decoy(epoch: u32, rng: &mut impl CryptoRng) -> Self {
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
    Some(OpenedKey {
        epoch,
        secret: Secret::V1(secret),
        spare: None,
    })
}

// --------------------------------------------------------- the hidden picture

/// The label of a share sealed under a hidden picture key: HKDF info and
/// the start of the AEAD's associated data.
const SEALED_LABEL: &[u8] = b"vulti/emergency/key/v2";
/// The sealed body's format: 1 is `epoch (4) || scalar (32)` (P-256).
const SEALED_FORMAT: u8 = 1;
/// `format (1) || nonce (12) || ciphertext (36) || tag (16)`: 65 bytes.
const SEALED_LEN: usize = 1 + NONCE + BODY + 16;
/// Format 3: a version 3 vault's share, [`BODY3`] (113 bytes sealed).
const SEALED_FORMAT3: u8 = 3;
const SEALED_LEN3: usize = 1 + NONCE + BODY3 + 16;

/// The emergency key as a hidden picture (docs/SPEC.md 6.18, "The hidden
/// picture key"): 128 random bits hidden in a picture the user picks. It
/// holds no share: it opens a share sealed under it ([`HiddenKey::seal`])
/// that the devices keep with their own shares, or that a one-device
/// vault's code carries. So the picture alone opens nothing, and the
/// devices alone hold only ciphertext.
pub struct HiddenKey([u8; crate::picture::hidden::KEY]);

impl Drop for HiddenKey {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

/// How many pictures the gallery offers for a hidden key.
pub const GALLERY: usize = crate::picture::hidden::gallery::GALLERY;

/// Gallery picture `index` (below [`GALLERY`]), `w x h` RGBA: the same
/// picture at any size.
pub fn gallery_picture(index: usize, w: usize, h: usize) -> Vec<u8> {
    crate::picture::hidden::gallery::gallery(index % GALLERY, w, h)
}

/// The style of gallery picture `index`, for its label.
pub fn gallery_style(index: usize) -> &'static str {
    crate::picture::hidden::gallery::style_of(index % GALLERY).name()
}

/// In constant time.
impl PartialEq for HiddenKey {
    fn eq(&self, other: &Self) -> bool {
        self.0
            .iter()
            .zip(other.0.iter())
            .fold(0u8, |d, (a, b)| d | (a ^ b))
            == 0
    }
}

impl HiddenKey {
    /// A new key. A decoy vault's export makes one the same way; it seals
    /// nothing anyone keeps.
    pub fn random(rng: &mut impl CryptoRng) -> Self {
        let mut k = [0u8; crate::picture::hidden::KEY];
        rng.fill_bytes(&mut k);
        HiddenKey(k)
    }

    /// The key as bytes, for a two-device setup's host to hand to the
    /// other device with share 4, so either can make the picture. Secret.
    pub fn to_bytes(&self) -> Vec<u8> {
        self.0.to_vec()
    }

    /// The key from [`HiddenKey::to_bytes`]. `None` if it is not one.
    pub fn from_bytes(bytes: &[u8]) -> Option<Self> {
        Some(HiddenKey(bytes.try_into().ok()?))
    }

    fn aead(&self) -> ChaCha20Poly1305 {
        let mut key = [0u8; 32];
        hkdf::Hkdf::<Sha256>::new(None, &self.0)
            .expand(SEALED_LABEL, &mut key)
            .expect("32 bytes");
        let c = ChaCha20Poly1305::new((&key).into());
        key.zeroize();
        c
    }

    fn aad(id: DeviceId, format: u8) -> Vec<u8> {
        [SEALED_LABEL, &[id, format]].concat()
    }

    /// `share` (an emergency share, id 4 or 5) sealed under this key, for
    /// the devices to keep with their own shares (`KeyShare::sealed_key`)
    /// or for a one-device code ([`seal_emergency_code`]).
    pub fn seal(&self, share: &KeyShare, rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        if !is_key_id(share.id) {
            return Err(Error::BadDeviceId);
        }
        let mut nonce = [0u8; NONCE];
        rng.fill_bytes(&mut nonce);
        let mut body = body_of(share.public.epoch, &share.secret);
        let out = self.seal_body(share.id, SEALED_FORMAT, &body, rng);
        body.zeroize();
        out
    }

    /// What the decoy vault sends and keeps where an export of a real
    /// vault has a sealed share: random bytes of the same length and
    /// format (`v3`: the vault is version 3).
    pub fn decoy_sealed(v3: bool, rng: &mut impl CryptoRng) -> Vec<u8> {
        let (format, len) = if v3 {
            (SEALED_FORMAT3, SEALED_LEN3)
        } else {
            (SEALED_FORMAT, SEALED_LEN)
        };
        let mut out = vec![0u8; len];
        rng.fill_bytes(&mut out);
        out[0] = format;
        out
    }

    /// [`Self::seal`] in a version 3 vault.
    pub fn seal_v3(&self, share: &KeyShare<NistP384>, rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        if !is_key_id(share.id) {
            return Err(Error::BadDeviceId);
        }
        let mut body = body3_of(share)?;
        let out = self.seal_body(share.id, SEALED_FORMAT3, &body, rng);
        body.zeroize();
        out
    }

    fn seal_body(
        &self,
        id: DeviceId,
        format: u8,
        body: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        let mut nonce = [0u8; NONCE];
        rng.fill_bytes(&mut nonce);
        let ct = self
            .aead()
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: body,
                    aad: &Self::aad(id, format),
                },
            )
            .map_err(|_| Error::Malformed)?;
        Ok([&[format][..], &nonce, &ct].concat())
    }

    /// The share sealed in `sealed`. [`Error::Decrypt`] when this is not
    /// its key (another picture, or an export since).
    pub fn open(&self, sealed: &[u8]) -> Result<OpenedKey> {
        let format = match (sealed.first(), sealed.len()) {
            (Some(&SEALED_FORMAT), SEALED_LEN) => SEALED_FORMAT,
            (Some(&SEALED_FORMAT3), SEALED_LEN3) => SEALED_FORMAT3,
            _ => return Err(Error::Malformed),
        };
        let (nonce, ct) = sealed[1..].split_at(NONCE);
        let aead = self.aead();
        for id in KEY_IDS {
            let aad = Self::aad(id, format);
            if let Ok(mut body) =
                aead.decrypt(Nonce::from_slice(nonce), Payload { msg: ct, aad: &aad })
            {
                let opened = opened_of(&body, None);
                body.zeroize();
                return opened;
            }
        }
        Err(Error::Decrypt)
    }

    /// The emergency share of the vault `own` belongs to: the share `own`
    /// keeps sealed under this key, checked as [`OpenedKey::share_for`]
    /// checks. [`Error::EpochMismatch`] when `own` keeps none or this key
    /// does not open it (another picture, or an export since).
    pub fn share_for(&self, own: &KeyShare) -> Result<KeyShare> {
        let sealed = own.sealed_key.as_deref().ok_or(Error::EpochMismatch)?;
        self.open(sealed)
            .map_err(|_| Error::EpochMismatch)?
            .share_for(own)
    }

    /// [`Self::share_for`] in a version 3 vault.
    pub fn share_for_v3(&self, own: &KeyShare<NistP384>) -> Result<KeyShare<NistP384>> {
        let sealed = own.sealed_key.as_deref().ok_or(Error::EpochMismatch)?;
        self.open(sealed)
            .map_err(|_| Error::EpochMismatch)?
            .share_for_v3(own)
    }

    /// The other key of a one-device vault's code, `code` (opened with its
    /// passphrase): share 5, which the code keeps sealed under this key.
    /// [`Error::NotAPair`] when the code carries none or this key does not
    /// open it.
    pub fn spare_from(&self, code: &OpenedKey) -> Result<OpenedKey> {
        let sealed = code.spare.as_deref().ok_or(Error::NotAPair)?;
        self.open(sealed).map_err(|_| Error::NotAPair)
    }

    /// The key hidden in `rgba` (`w x h`), if any. Slow (about a second on
    /// a Mac): run it off the main thread.
    pub fn find(rgba: &[u8], w: usize, h: usize) -> Option<Self> {
        crate::picture::hidden::find(rgba, w, h).map(HiddenKey)
    }

    /// This key hidden in `rgba` (any size), scaled to 2048 px on its long
    /// side and checked against prints, screenshots and JPEG. `None` when
    /// the picture cannot carry it at any strength: offer the gallery.
    /// Slow (seconds to a minute): run it off the main thread.
    pub fn hide(&self, rgba: &[u8], w: usize, h: usize) -> Option<crate::picture::hidden::Hidden> {
        crate::picture::hidden::hide(rgba, w, h, &self.0)
    }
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
