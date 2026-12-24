//! The keys of a vault (docs/PQ-HYBRID.md 5.2, 5.3).
//!
//! ```text
//! m (32 random bytes), wrapped under x·R (P-384 threshold) AND k (Shamir)
//!   ├─ entry key  = P-384 e (hash of m) + ML-KEM-768 (seed from m): records
//!   │               are sealed to it with the hybrid seal (crate::seal3)
//!   ├─ retire key = ECDSA P-384 + ML-DSA-65, both from m: signs batches
//!   ├─ author     = HKDF(m): the HMAC on authenticated records
//!   ├─ codes      = HKDF(m): the code pieces' coefficients (SPEC.md 6.23)
//!   └─ decoy m    = HKDF(m): the decoy vault's m, derived the same way
//! ```
//!
//! Breaking P-384 alone opens nothing: every record also needs ML-KEM, and
//! `m` also needs `k`. Breaking ML-KEM or ML-DSA alone opens nothing either.

use crate::error::{Error, Result};
use crate::group::VaultCurve;
use crate::pq_identity::{PqIdentity, PqPublic};
use crate::seal3::{self, HybridPublic, HybridSecret};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hkdf::Hkdf;
use p256::elliptic_curve::Generate as _;
use p256::elliptic_curve::PrimeField;
use p384::elliptic_curve::sec1::ToSec1Point;
use p384::{NistP384, NonZeroScalar, PublicKey};
use rand_core::CryptoRng;
use sha2::Sha256;
use zeroize::Zeroize;

/// The vault secret.
pub const M_LEN: usize = 32;
const WRAP: &[u8] = b"vulti/vault-key/v3";
const WRAP_VERSION: u8 = 0x03;
/// FIPS 204 context of the retire key's ML-DSA signatures.
pub(crate) const RETIRE_CONTEXT: &[u8] = b"vulti/retire/v3";

fn hkdf(m: &[u8; M_LEN], label: &[u8], out: &mut [u8]) {
    Hkdf::<Sha256>::new(None, m)
        .expand(label, out)
        .expect("a valid length");
}

fn hkdf32(m: &[u8; M_LEN], label: &[u8]) -> [u8; 32] {
    let mut out = [0u8; 32];
    hkdf(m, label, &mut out);
    out
}

fn p384_scalar(m: &[u8; M_LEN], dst: &[u8]) -> Result<NonZeroScalar> {
    let s = <NistP384 as VaultCurve>::hash_to_scalar(dst, &[m]);
    Option::from(NonZeroScalar::new(s)).ok_or(Error::Malformed)
}

/// Everything derived from `m`. Held only by an unlocked session.
pub(crate) struct Keys {
    pub m: [u8; M_LEN],
    pub entry: HybridSecret,
    pub retire_ec: p384::ecdsa::SigningKey,
    pub retire_pq: PqIdentity,
    pub author: [u8; 32],
    pub codes: [u8; 32],
    /// The Shamir key `k`, when this session knows it: the dealer, or a
    /// device that unlocked (it interpolates `k` from two shares). Lets an
    /// unlocked session make the decoy vault.
    pub k: Option<p256::Scalar>,
}

impl Drop for Keys {
    fn drop(&mut self) {
        self.m.zeroize();
        if let Some(k) = self.k.as_mut() {
            k.zeroize();
        }
        self.author.zeroize();
        self.codes.zeroize();
    }
}

impl Keys {
    pub fn from_m(m: [u8; M_LEN]) -> Result<Self> {
        let mut e = p384_scalar(&m, b"vulti/entry-key/v3")?.to_bytes();
        let mut kem_seed = [0u8; 64];
        hkdf(&m, b"vulti/entry-kem/v3", &mut kem_seed);
        let entry = HybridSecret::from_parts(e.into(), kem_seed);
        e.zeroize();
        kem_seed.zeroize();
        let retire_ec = p384::ecdsa::SigningKey::from(p384_scalar(&m, b"vulti/retire-ec/v3")?);
        let retire_pq = PqIdentity::from_seed(hkdf32(&m, b"vulti/retire-pq/v3"));
        Ok(Self {
            entry: entry?,
            retire_ec,
            retire_pq,
            author: hkdf32(&m, b"vulti/author-key/v3"),
            codes: hkdf32(&m, b"vulti/code-piece-key/v3"),
            k: None,
            m,
        })
    }

    pub fn random(rng: &mut impl CryptoRng) -> Result<Self> {
        let mut m = [0u8; M_LEN];
        rng.fill_bytes(&mut m);
        let keys = Self::from_m(m);
        m.zeroize();
        keys
    }

    /// The decoy vault's keys: one-way, they say nothing about these.
    pub fn decoy(&self) -> Result<Self> {
        let mut d = Self::from_m(hkdf32(&self.m, b"vulti/decoy/v3"))?;
        d.k = self.k;
        Ok(d)
    }

    pub fn with_k(mut self, k: &p256::Scalar) -> Self {
        self.k = Some(*k);
        self
    }

    pub fn public(&self) -> PublicParts {
        PublicParts {
            entry: self.entry.public(),
            retire_ec: PublicKey::from(self.retire_ec.verifying_key()),
            retire_pq: self.retire_pq.public(),
        }
    }
}

/// The public keys derived from `m`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct PublicParts {
    pub entry: HybridPublic,
    pub retire_ec: PublicKey,
    pub retire_pq: PqPublic,
}

fn ec(p: &PublicKey) -> [u8; seal3::EC_LEN] {
    let mut out = [0u8; seal3::EC_LEN];
    out.copy_from_slice(p.to_sec1_point(true).as_bytes());
    out
}

fn wrap_cipher(
    x_r: &PublicKey,
    k: &p256::Scalar,
    r: &PublicKey,
    group: &PublicKey,
) -> ChaCha20Poly1305 {
    let mut ikm = [ec(x_r).as_slice(), k.to_repr().as_slice()].concat();
    let info = [WRAP, &ec(r), &ec(group)].concat();
    let mut key = [0u8; 32];
    Hkdf::<Sha256>::new(None, &ikm)
        .expand(&info, &mut key)
        .expect("a valid length");
    let c = ChaCha20Poly1305::new((&key).into());
    ikm.zeroize();
    key.zeroize();
    c
}

/// `wrapped_m = 0x03 || R (49) || ChaCha20-Poly1305(KDF(x·R || k || R || P), m)`.
/// The dealer knows `k` and computes `x·R` as `r·P`.
pub(crate) fn wrap(
    m: &[u8; M_LEN],
    group: &PublicKey,
    k: &p256::Scalar,
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    let r = NonZeroScalar::generate_from_rng(&mut *rng);
    let big_r = PublicKey::from_secret_scalar(&r);
    let x_r = PublicKey::from_affine((group.to_projective() * *r).to_affine())
        .map_err(|_| Error::BadPoint)?;
    // R is fresh for every wrap, so a fixed nonce is safe.
    let body = wrap_cipher(&x_r, k, &big_r, group)
        .encrypt(&Nonce::default(), Payload { msg: m, aad: WRAP })
        .map_err(|_| Error::Malformed)?;
    Ok([[WRAP_VERSION].as_slice(), &ec(&big_r), &body].concat())
}

/// The point each device multiplies by its share of `x` to unlock.
pub(crate) fn challenge(wrapped: &[u8]) -> Result<PublicKey> {
    if wrapped.len() != 1 + seal3::EC_LEN + M_LEN + 16 || wrapped[0] != WRAP_VERSION {
        return Err(Error::Malformed);
    }
    PublicKey::from_sec1_bytes(&wrapped[1..1 + seal3::EC_LEN]).map_err(|_| Error::BadPoint)
}

/// `m`, from `x·R` (combined partials) and `k` (interpolated shares).
pub(crate) fn unwrap(
    wrapped: &[u8],
    x_r: &PublicKey,
    k: &p256::Scalar,
    group: &PublicKey,
) -> Result<[u8; M_LEN]> {
    let r = challenge(wrapped)?;
    let mut m = wrap_cipher(x_r, k, &r, group)
        .decrypt(
            &Nonce::default(),
            Payload {
                msg: &wrapped[1 + seal3::EC_LEN..],
                aad: WRAP,
            },
        )
        .map_err(|_| Error::Decrypt)?;
    let out: [u8; M_LEN] = m.as_slice().try_into().map_err(|_| Error::Malformed)?;
    m.zeroize();
    Ok(out)
}
