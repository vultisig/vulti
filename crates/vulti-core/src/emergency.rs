//! Emergency keys for recovery (docs/SPEC.md 6.18, 6.21, 6.27).
//!
//! * Three devices can export an optional fourth share. Two-device setup
//!   includes an emergency share (id 4) from the start. In either case,
//!   one current device and the emergency key can open the vault.
//! * One-device setup uses a QR code (id 4) and a picture key (id 5).
//!   Either works with the device. Both and the QR passphrase are needed
//!   to restore from a backup without the device.
//! * A picture carries the key to a sealed share stored on the devices.
//!   The one-device QR also includes that sealed share.
//! * Resharing changes the epoch. Old shares do not combine with new
//!   ones. The vault secret and previously matching pairs are unchanged.
//! * **At rest.** The QR holds the share's scalars and epoch, encrypted under
//!   a key stretched from a passphrase the user picks
//!   (PBKDF2-HMAC-SHA256, 2^20 iterations, random salt; ChaCha20-Poly1305).
//!   It never holds the vault's name, so it cannot be used to test names.
//!
//! Text: `"VULTIK1:"` then upper-case hex of
//! `version (1) || log2 iterations (1) || salt (16) || nonce (12) ||
//! ciphertext of body || tag (16)`. The version is 5. The body is the epoch
//! (4, big-endian), the share of the P-384 threshold key `x` (48), the
//! member's share of `k` (32) (docs/PQ-HYBRID.md 5.3) and its share of the
//! signing root (32, docs/SPEC.md 6.31; zeros in a vault with none): 162
//! bytes, 332 characters in QR alphanumeric mode. Version 6, a one-device
//! vault's code, adds the picture key's sealed share after the body.
//! Versions 3 and 4 are the same without the share of the signing root;
//! they are read, never written.

use crate::error::{Error, Result};
use crate::group::{DeviceId, Ed25519, VaultCurve};
use crate::sharing::{KeyShare, PublicShares};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hmac::{Hmac, Mac};
use p256::elliptic_curve::group::Group;
use p256::elliptic_curve::{Field, PrimeField};
use p256::Scalar;
use rand_core::CryptoRng;
use sha2::block_api::compress256;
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
const LOG2_ITERATIONS: u8 = 20;
const AAD: &[u8] = b"vulti/emergency/v1";
const SALT: usize = 16;
const NONCE: usize = 12;
/// An emergency key. (Versions 1 and 2 were of P-256 vaults; 3 and 4 had
/// no share of the signing root, and are still read.)
const VERSION: u8 = 5;
/// Its body: the epoch (4), the share of `x` (P-384, 48), of `k` (32) and
/// of the signing root (Ed25519, 32; zeros when the vault has none).
const BODY: usize = OLD_BODY + 32;
const LEN: usize = 2 + SALT + NONCE + BODY + 16;
/// A one-device vault's code: the body, then the picture key's sealed
/// share (5), so the code and the picture restore with no device.
const VERSION_WITH_SPARE: u8 = 6;
/// Versions 3 and 4: the body without a share of the signing root.
const OLD_VERSION: u8 = 3;
const OLD_VERSION_WITH_SPARE: u8 = 4;
const OLD_BODY: usize = 4 + 48 + 32;
const OLD_LEN: usize = 2 + SALT + NONCE + OLD_BODY + 16;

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
    compress256(&mut state, &[block]);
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
    compress256(&mut s, &[block]);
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
    // The inner and outer states give the key for any salt, as the
    // passphrase does.
    crate::seal3::off_the_stack(|| pbkdf2(passphrase, salt, log2_iterations))
}

fn pbkdf2(passphrase: &[u8], salt: &[u8], log2_iterations: u8) -> [u8; 32] {
    let mut key = [0u8; 64];
    if passphrase.len() > 64 {
        key[..32].copy_from_slice(&<Sha256 as sha2::Digest>::digest(passphrase));
    } else {
        key[..passphrase.len()].copy_from_slice(passphrase);
    }
    let inner = keyed_state(&key, 0x36);
    let outer = keyed_state(&key, 0x5c);
    let mut first = <Hmac<Sha256> as hmac::KeyInit>::new_from_slice(passphrase)
        .expect("any key length is valid");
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
    // Its full size at once: a buffer that grows leaves the shares behind.
    let spare = spare.unwrap_or_default();
    let mut body = Vec::with_capacity(plain.len() + spare.len());
    body.extend_from_slice(plain);
    body.extend_from_slice(spare);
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

/// The QR text for `share`, which must be an emergency share (id 4 or 5):
/// its share of `x` and its share of `k`.
pub fn seal_emergency_key(
    share: &KeyShare,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    if !is_key_id(share.id) {
        return Err(Error::BadDeviceId);
    }
    let mut body = body_of(share)?;
    let out = seal_body(VERSION, &body, None, passphrase, rng);
    body.zeroize();
    out
}

/// What the decoy vault shows for Export emergency key: the same text, of
/// the same length and under the same passphrase, holding random scalars
/// that are a share of nothing.
pub fn decoy_emergency_key(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let mut body = decoy_body(epoch, rng);
    let out = seal_body(VERSION, &body, None, passphrase, rng);
    body.zeroize();
    out
}

/// The epoch and random scalars, valid as a real key's are.
fn decoy_body(epoch: u32, rng: &mut impl CryptoRng) -> [u8; BODY] {
    let mut body = [0u8; BODY];
    body[..4].copy_from_slice(&epoch.to_be_bytes());
    body[4..52].copy_from_slice(&p384::Scalar::random(&mut *rng).to_repr());
    body[52..84].copy_from_slice(&Scalar::random(&mut *rng).to_repr());
    body[84..].copy_from_slice(&curve25519_dalek::Scalar::random(&mut *rng).to_bytes());
    body
}

fn body_of(share: &KeyShare) -> Result<[u8; BODY]> {
    let k = share.pq.ok_or(Error::Malformed)?;
    let mut body = [0u8; BODY];
    body[..4].copy_from_slice(&share.public.epoch.to_be_bytes());
    body[4..52].copy_from_slice(&share.secret.to_repr());
    body[52..84].copy_from_slice(&k.to_repr());
    if let Some(root) = &share.sign {
        body[84..].copy_from_slice(&root.secret.to_bytes());
    }
    Ok(body)
}

/// The code of a one-device vault (docs/SPEC.md 6.18, "The one-device
/// code"): share 4 with its share of `k` and, beside it, share 5 sealed
/// under the picture's key (`spare`, from [`HiddenKey::seal`]), all under
/// `passphrase`. The code, its passphrase and the picture restore the
/// vault with no device.
pub fn seal_emergency_code(
    share: &KeyShare,
    spare: &[u8],
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    if share.id != EMERGENCY_ID || spare.len() != SEALED_LEN || spare[0] != SEALED_FORMAT {
        return Err(Error::BadDeviceId);
    }
    let mut body = body_of(share)?;
    let out = seal_body(VERSION_WITH_SPARE, &body, Some(spare), passphrase, rng);
    body.zeroize();
    out
}

/// [`decoy_emergency_key`] for a one-device vault: as long as
/// [`seal_emergency_code`]'s text, its sealed share random.
pub fn decoy_emergency_code(
    epoch: u32,
    passphrase: &str,
    rng: &mut impl CryptoRng,
) -> Result<String> {
    let mut body = decoy_body(epoch, rng);
    let spare = HiddenKey::decoy_sealed(rng);
    let out = seal_body(VERSION_WITH_SPARE, &body, Some(&spare), passphrase, rng);
    body.zeroize();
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
        Some(&OLD_VERSION) => bytes.len() == OLD_LEN,
        Some(&OLD_VERSION_WITH_SPARE) => bytes.len() == OLD_LEN + OLD_SEALED_LEN,
        _ => false,
    };
    if !size_ok || !(10..=24).contains(&bytes[1]) {
        return Err(Error::Malformed);
    }
    Ok(bytes)
}

/// An emergency key opened with its passphrase: the epoch and scalars of a
/// share, not yet tied to a vault.
pub struct OpenedKey {
    pub epoch: u32,
    secret: Secret,
    /// From a one-device vault's code: share 5, sealed under the picture's
    /// key ([`HiddenKey::open`]).
    pub spare: Option<Vec<u8>>,
}

/// An emergency key's share: of the vault's `x`, with its share of `k` and,
/// in a vault that has one, of the signing root.
struct Secret {
    x: p384::Scalar,
    k: Scalar,
    sign: Option<curve25519_dalek::Scalar>,
}

impl Drop for Secret {
    fn drop(&mut self) {
        self.x.zeroize();
        self.k.zeroize();
        if let Some(s) = self.sign.as_mut() {
            s.zeroize();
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
    let len = if header[0] == VERSION || header[0] == VERSION_WITH_SPARE {
        BODY
    } else {
        OLD_BODY
    };
    let spare = (body.len() > len).then(|| body[len..].to_vec());
    let opened = opened_of(&body[..len], spare);
    body.zeroize();
    opened
}

/// A [`BODY`]: the epoch and the shares of `x`, of `k` and of the signing
/// root; or an older one, without the last.
fn opened_of(body: &[u8], spare: Option<Vec<u8>>) -> Result<OpenedKey> {
    if body.len() != BODY && body.len() != OLD_BODY {
        return Err(Error::Malformed);
    }
    let epoch = u32::from_be_bytes(body[..4].try_into().map_err(|_| Error::Malformed)?);
    let mut repr: [u8; 48] = body[4..52].try_into().map_err(|_| Error::Malformed)?;
    let x = Option::<p384::Scalar>::from(p384::Scalar::from_repr(repr.into()));
    repr.zeroize();
    let mut repr: [u8; 32] = body[52..84].try_into().map_err(|_| Error::Malformed)?;
    let k = Option::<Scalar>::from(Scalar::from_repr(repr.into()));
    repr.zeroize();
    let sign = match body.get(84..) {
        Some(tail) if tail.iter().any(|b| *b != 0) => {
            let mut repr: [u8; 32] = tail.try_into().map_err(|_| Error::Malformed)?;
            let s = Option::<curve25519_dalek::Scalar>::from(
                curve25519_dalek::Scalar::from_canonical_bytes(repr),
            );
            repr.zeroize();
            Some(s.ok_or(Error::Malformed)?)
        }
        _ => None,
    };
    let secret = Secret {
        x: x.ok_or(Error::Malformed)?,
        k: k.ok_or(Error::Malformed)?,
        sign,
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
    /// one-device vault). The key carries no id; the match gives it. Its
    /// share of `k` nothing can check: a wrong one fails the unlock.
    pub fn share_for(&self, own: &KeyShare) -> Result<KeyShare> {
        let Secret { x, k, sign } = &self.secret;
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
        // Its share of the signing root, when the vault has one: checked
        // against the device's verification share for the same id.
        let root = match (sign, own.sign.as_deref()) {
            (Some(s), Some(root)) => {
                let point = curve25519_dalek::EdwardsPoint::mul_base(s);
                let matches = root
                    .public
                    .verification_shares
                    .get(&id)
                    .is_some_and(|v| <Ed25519 as VaultCurve>::point(v) == point);
                if !matches {
                    return Err(Error::EpochMismatch);
                }
                Some(KeyShare {
                    id,
                    secret: *s,
                    public: root.public.clone(),
                    sealed_key: None,
                    pq: None,
                    sign: None,
                })
            }
            _ => None,
        };
        Ok(KeyShare {
            id,
            secret: *x,
            public: own.public.clone(),
            sealed_key: None,
            pq: Some(*k),
            sign: None,
        }
        .with_sign(root))
    }
}

/// Restore on a new device (docs/SPEC.md 6.27): the code and the key of a
/// one-device vault, with nothing else of the vault but its threshold key
/// `group_public` (from its backup's public part), become its shares 4 and
/// 5, each with its share of `k`. The keys carry no id: of the two orders,
/// (4, 5) and (5, 4), the one whose Lagrange combination of the keys'
/// points is `group_public` is right; the device's verification share (1)
/// is interpolated the same way, as points. This step only restores
/// shares. Nothing checks the shares of `k` here: a wrong one fails
/// [`crate::vault::VaultPublic::restore`]. The restored shares have no
/// share of the signing root (nothing here says what its public key was):
/// the next reshare makes a new root, and SSH keys made under the old one
/// are gone. Two keys of different epochs:
/// [`Error::NotAPair`]; keys that are not this vault's (no order matches):
/// [`Error::OtherVault`].
pub fn restore_pair(
    a: &OpenedKey,
    b: &OpenedKey,
    group_public: &p384::PublicKey,
) -> Result<(KeyShare, KeyShare)> {
    let (Secret { x: xa, k: ka, .. }, Secret { x: xb, k: kb, .. }) = (&a.secret, &b.secret);
    if a.epoch != b.epoch {
        return Err(Error::NotAPair);
    }
    pair_shares(a.epoch, (*xa, Some(*ka)), (*xb, Some(*kb)), group_public)
}

/// Shares 4 and 5 from two keys' secrets (each with its share of `k`),
/// whichever is which.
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
            cosigners: Default::default(),
        };
        let share = |id, (secret, pq): (C::Scalar, Option<Scalar>)| KeyShare {
            id,
            secret,
            public: public.clone(),
            sealed_key: None,
            pq,
            sign: None,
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

// --------------------------------------------------------- the hidden picture

/// The label of a share sealed under a hidden picture key: HKDF info and
/// the start of the AEAD's associated data.
const SEALED_LABEL: &[u8] = b"vulti/emergency/key/v2";
/// The sealed body's format: 4 is a [`BODY`]. (Format 1 was a P-256
/// vault's; 3 had no share of the signing root, and is still opened.)
const SEALED_FORMAT: u8 = 4;
/// `format (1) || nonce (12) || ciphertext (116) || tag (16)`: 145 bytes.
const SEALED_LEN: usize = 1 + NONCE + BODY + 16;
const OLD_SEALED_FORMAT: u8 = 3;
/// Format 3: 113 bytes.
const OLD_SEALED_LEN: usize = 1 + NONCE + OLD_BODY + 16;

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
    crate::picture::hidden::gallery::name_of(index % GALLERY)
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
        let mut body = body_of(share)?;
        let out = self.seal_body(share.id, &body, rng);
        body.zeroize();
        out
    }

    /// What the decoy vault sends and keeps where an export of a real
    /// vault has a sealed share: random bytes of the same length and
    /// format.
    pub fn decoy_sealed(rng: &mut impl CryptoRng) -> Vec<u8> {
        let mut out = vec![0u8; SEALED_LEN];
        rng.fill_bytes(&mut out);
        out[0] = SEALED_FORMAT;
        out
    }

    fn seal_body(&self, id: DeviceId, body: &[u8], rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        let mut nonce = [0u8; NONCE];
        rng.fill_bytes(&mut nonce);
        let ct = self
            .aead()
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: body,
                    aad: &Self::aad(id, SEALED_FORMAT),
                },
            )
            .map_err(|_| Error::Malformed)?;
        Ok([&[SEALED_FORMAT][..], &nonce, &ct].concat())
    }

    /// The share sealed in `sealed`. [`Error::Decrypt`] when this is not
    /// its key (another picture, or an export since).
    pub fn open(&self, sealed: &[u8]) -> Result<OpenedKey> {
        let format = match (sealed.first(), sealed.len()) {
            (Some(&SEALED_FORMAT), SEALED_LEN) => SEALED_FORMAT,
            (Some(&OLD_SEALED_FORMAT), OLD_SEALED_LEN) => OLD_SEALED_FORMAT,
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
            let mac = || <Hmac<Sha256> as hmac::KeyInit>::new_from_slice(p).unwrap();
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

    /// The compression function itself: what it makes of blocks that follow
    /// one another, as words of the state, in the order and byte order the
    /// loop counts on.
    #[test]
    fn compression_is_pinned() {
        let key: [u8; 64] = std::array::from_fn(|i| (i * 5 + 1) as u8);
        let words = |s: &[u32; 8]| s.map(|w| format!("{w:08x}")).join(" ");
        let (inner, outer) = (keyed_state(&key, 0x36), keyed_state(&key, 0x5c));
        assert_eq!(
            words(&inner),
            "460ed8d3 7b8a14cf ff390680 781afb93 15a8568e 4a7fedc1 b7e7b823 7b2e6f21"
        );
        assert_eq!(
            words(&outer),
            "ed1a686b 2b221250 9bb67a36 54a34f14 765aeece b4d4c56b 11ec2f97 4858c5b6"
        );
        // SHA-256 of a message of 64 + 32 bytes, by its two blocks.
        let tail: [u8; 32] = std::array::from_fn(|i| 255 - i as u8);
        let message = [&key.map(|b| b ^ 0x36)[..], &tail].concat();
        let hash = finish(&inner, &tail);
        assert_eq!(
            hash,
            <[u8; 32]>::from(<Sha256 as sha2::Digest>::digest(message))
        );
        assert_eq!(
            hex::encode(hash),
            "d965193fc45c813864b4b6f09d3db54708a0fe88baf20a301f53989f198d32d7"
        );
        // A chain of 200 more, each from the one before.
        let last = (0..100).fold(hash, |u, _| finish(&outer, &finish(&inner, &u)));
        assert_eq!(
            hex::encode(last),
            "9d22aabf8ca77d65e248188e387a3d69e7b829cb672d44d1a91acb6a25a58e58"
        );
        // The whole of PBKDF2, for a key below, at and above a block.
        for (n, want) in [
            (
                8,
                "e4335f9b37ae31fd24c67e65534a65b046bede324e6e7674e2fb535e689f834c",
            ),
            (
                64,
                "f8bac480a300f522b46ab9599f338cc10e7b651f431b6924594c80b6ae0ff3c0",
            ),
            (
                65,
                "faf626595c717b67f5235c78e160ce4ea7f99e6f42259567ad23432044f0327a",
            ),
        ] {
            assert_eq!(hex::encode(stretch(&[b'k'; 80][..n], b"salt", 10)), want);
        }
    }
}
