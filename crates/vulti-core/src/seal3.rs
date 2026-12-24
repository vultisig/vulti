//! Hybrid public-key sealing: P-384 ECDH + ML-KEM-768, then ChaCha20-Poly1305
//! (`docs/PQ-HYBRID.md` 5.1). Opening needs both halves, so a break of
//! either one alone opens nothing.
//!
//! Layout: `0x03 || R (49, compressed P-384) || ML-KEM ciphertext (1088) ||
//! ciphertext+tag`.
//!
//! It seals the vault's records ([`crate::vault`]), a backup's header
//! ([`crate::backup`]) and the activity box ([`crate::activity`]).
//! [`crate::seal`] (P-256) stays for what is sealed to a device's hardware
//! key.

use crate::error::{Error, Result};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hkdf::Hkdf;
use libcrux_ml_kem::mlkem768::{self, MlKem768Ciphertext, MlKem768PublicKey};
use p256::elliptic_curve::Generate as _;
use p384::elliptic_curve::sec1::ToSec1Point;
use p384::{NonZeroScalar, PublicKey};
use rand_core::CryptoRng;
use sha2::{Digest, Sha256};
use zeroize::Zeroize;

const VERSION: u8 = 0x03;
const INFO: &[u8] = b"vulti/seal/v3";
/// Compressed P-384 point.
pub const EC_LEN: usize = 49;
/// ML-KEM-768 encapsulation key.
pub const EK_LEN: usize = 1184;
/// ML-KEM-768 ciphertext.
pub const CT_LEN: usize = 1088;
/// Bytes a seal adds to its plaintext.
pub const OVERHEAD: usize = 1 + EC_LEN + CT_LEN + 16;

/// How much stack [`off_the_stack`] overwrites: more than ML-KEM and the
/// curves use (measured: 64 KiB leaves nothing, on arm64).
const STACK: usize = 96 * 1024;

/// Runs `f`, then overwrites the stack it used. Scalars and libcrux's
/// expanded keys are plain values: each call and move leaves a copy in a
/// frame that no `zeroize` of a variable reaches, and there it stays until
/// something else happens to write over it, with the vault long locked.
pub(crate) fn off_the_stack<T>(f: impl FnOnce() -> T) -> T {
    #[inline(never)]
    fn run<T>(f: impl FnOnce() -> T) -> T {
        f()
    }
    #[inline(never)]
    fn overwrite() {
        let mut below = [0u8; STACK];
        std::hint::black_box(&mut below);
    }
    let out = run(f);
    overwrite();
    out
}

/// A hybrid public key: anyone holding it can seal.
#[derive(Clone, PartialEq, Eq)]
pub struct HybridPublic {
    pub ec: PublicKey,
    pub kem: [u8; EK_LEN],
}

impl std::fmt::Debug for HybridPublic {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "HybridPublic({})", hex::encode(&self.to_bytes()[..8]))
    }
}

impl HybridPublic {
    /// `ec (49) || kem (1184)`.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = ec_bytes(&self.ec).to_vec();
        out.extend_from_slice(&self.kem);
        out
    }

    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        if bytes.len() != EC_LEN + EK_LEN {
            return Err(Error::Malformed);
        }
        let ec = PublicKey::from_sec1_bytes(&bytes[..EC_LEN]).map_err(|_| Error::BadPoint)?;
        let kem: [u8; EK_LEN] = bytes[EC_LEN..].try_into().map_err(|_| Error::Malformed)?;
        // FIPS 203 7.2: the encapsulation key must pass the modulus check.
        if !mlkem768::validate_public_key(&MlKem768PublicKey::from(kem)) {
            return Err(Error::Malformed);
        }
        Ok(Self { ec, kem })
    }
}

/// The matching secret: a P-384 scalar and the 64-byte ML-KEM key-generation
/// seed `d || z`. The ML-KEM key pair is regenerated from the seed on use.
#[derive(Clone)]
pub struct HybridSecret {
    ec: [u8; 48],
    kem_seed: [u8; 64],
}

impl Drop for HybridSecret {
    fn drop(&mut self) {
        self.ec.zeroize();
        self.kem_seed.zeroize();
    }
}

impl HybridSecret {
    pub fn random(rng: &mut impl CryptoRng) -> Self {
        let mut kem_seed = [0u8; 64];
        rng.fill_bytes(&mut kem_seed);
        let secret = Self {
            ec: NonZeroScalar::generate_from_rng(&mut *rng)
                .to_bytes()
                .into(),
            kem_seed,
        };
        kem_seed.zeroize();
        secret
    }

    /// Deterministic, for keys derived from a vault secret (5.2). `ec` must
    /// be a non-zero scalar below the group order.
    pub fn from_parts(ec: [u8; 48], kem_seed: [u8; 64]) -> Result<Self> {
        scalar(&ec)?;
        Ok(Self { ec, kem_seed })
    }

    pub fn public(&self) -> HybridPublic {
        off_the_stack(|| {
            let s = scalar(&self.ec).expect("checked on construction");
            let ec = PublicKey::from_secret_scalar(&s);
            let pair = mlkem768::generate_key_pair(self.kem_seed);
            HybridPublic {
                ec,
                kem: *pair.pk(),
            }
        })
    }
}

fn scalar(bytes: &[u8; 48]) -> Result<NonZeroScalar> {
    Option::from(NonZeroScalar::from_repr((*bytes).into())).ok_or(Error::Malformed)
}

fn ec_bytes(p: &PublicKey) -> [u8; EC_LEN] {
    let mut out = [0u8; EC_LEN];
    out.copy_from_slice(p.to_sec1_point(true).as_bytes());
    out
}

/// The KEM combiner: both shared secrets, and everything that binds them
/// to this seal and this recipient (as X-Wing does).
fn cipher(
    z: &[u8; EC_LEN],
    ss: &[u8; 32],
    eph: &[u8; EC_LEN],
    ct: &[u8],
    recipient: &HybridPublic,
) -> ChaCha20Poly1305 {
    let mut ikm = [0u8; EC_LEN + 32];
    ikm[..EC_LEN].copy_from_slice(z);
    ikm[EC_LEN..].copy_from_slice(ss);
    let mut info = Vec::with_capacity(INFO.len() + EC_LEN * 2 + CT_LEN + 32);
    info.extend_from_slice(INFO);
    info.extend_from_slice(eph);
    info.extend_from_slice(ct);
    info.extend_from_slice(&ec_bytes(&recipient.ec));
    info.extend_from_slice(&Sha256::digest(recipient.kem));
    let mut key = [0u8; 32];
    Hkdf::<Sha256>::new(None, &ikm)
        .expand(&info, &mut key)
        .expect("32 bytes is a valid length");
    let c = ChaCha20Poly1305::new((&key).into());
    ikm.zeroize();
    key.zeroize();
    c
}

/// Seal `plaintext` to `recipient`. `aad` is authenticated but not encrypted.
pub fn seal(
    recipient: &HybridPublic,
    plaintext: &[u8],
    aad: &[u8],
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    off_the_stack(|| seal_one(recipient, plaintext, aad, rng))
}

fn seal_one(
    recipient: &HybridPublic,
    plaintext: &[u8],
    aad: &[u8],
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    let mut r = NonZeroScalar::generate_from_rng(&mut *rng);
    let eph = ec_bytes(&PublicKey::from_secret_scalar(&r));
    let mut z = ec_bytes(
        &PublicKey::from_affine((recipient.ec.to_projective() * *r).to_affine())
            .map_err(|_| Error::BadPoint)?,
    );
    r.zeroize();
    let mut m = [0u8; 32];
    rng.fill_bytes(&mut m);
    let (ct, mut ss) = mlkem768::encapsulate(&MlKem768PublicKey::from(recipient.kem), m);
    m.zeroize();
    // The key is single-use (fresh ephemeral and encapsulation per seal), so
    // a fixed nonce is safe.
    let sealed = cipher(&z, &ss, &eph, ct.as_slice(), recipient)
        .encrypt(
            &Nonce::default(),
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|_| Error::Malformed);
    z.zeroize();
    ss.zeroize();
    let mut out = Vec::with_capacity(OVERHEAD + plaintext.len());
    out.push(VERSION);
    out.extend_from_slice(&eph);
    out.extend_from_slice(ct.as_slice());
    out.extend_from_slice(&sealed?);
    Ok(out)
}

/// Open with the recipient's secret.
pub fn open(secret: &HybridSecret, sealed: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
    off_the_stack(|| open_one(secret, sealed, aad))
}

fn open_one(secret: &HybridSecret, sealed: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
    if sealed.len() < OVERHEAD || sealed[0] != VERSION {
        return Err(Error::Malformed);
    }
    let eph: [u8; EC_LEN] = sealed[1..1 + EC_LEN].try_into().expect("length checked");
    let ct: [u8; CT_LEN] = sealed[1 + EC_LEN..1 + EC_LEN + CT_LEN]
        .try_into()
        .expect("length checked");
    let eph_point = PublicKey::from_sec1_bytes(&eph).map_err(|_| Error::BadPoint)?;
    let s = scalar(&secret.ec)?;
    let mut z = ec_bytes(
        &PublicKey::from_affine((eph_point.to_projective() * *s).to_affine())
            .map_err(|_| Error::BadPoint)?,
    );
    // libcrux does not zeroize the expanded key pair on drop: see
    // [`off_the_stack`].
    let pair = mlkem768::generate_key_pair(secret.kem_seed);
    // Decapsulation never fails: a bad ciphertext gives a pseudorandom
    // secret (implicit rejection) and the AEAD below rejects it.
    let mut ss = mlkem768::decapsulate(pair.private_key(), &MlKem768Ciphertext::from(ct));
    let recipient = HybridPublic {
        ec: PublicKey::from_secret_scalar(&s),
        kem: *pair.pk(),
    };
    let opened = cipher(&z, &ss, &eph, &ct, &recipient)
        .decrypt(
            &Nonce::default(),
            Payload {
                msg: &sealed[1 + EC_LEN + CT_LEN..],
                aad,
            },
        )
        .map_err(|_| Error::Decrypt);
    z.zeroize();
    ss.zeroize();
    opened
}
