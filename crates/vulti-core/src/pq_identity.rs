//! The post-quantum half of a device's identity key: ML-DSA-65 (FIPS 204),
//! beside the P-256 ECDSA key the hardware holds (`docs/PQ-HYBRID.md` 4).
//! A handshake from a device whose pin has this half is valid only if both
//! signatures verify.
//!
//! The key lives in software: the platform keeps the 32-byte seed wrapped
//! next to its identity key, and the key pair is regenerated from it to sign.

use crate::error::{Error, Result};
use libcrux_ml_dsa::ml_dsa_65::{self, MLDSA65Signature, MLDSA65VerificationKey};
use rand_core::CryptoRngCore;
use zeroize::Zeroize;

/// FIPS 204 key-generation seed ξ.
pub const SEED_LEN: usize = 32;
/// ML-DSA-65 public key.
pub const PUBLIC_LEN: usize = 1952;
/// ML-DSA-65 signature.
pub const SIG_LEN: usize = 3309;
/// FIPS 204 context string: a signature made here is never valid anywhere
/// else that uses the same key.
const CONTEXT: &[u8] = b"vulti/id/v3";

/// A device's ML-DSA-65 signing key, held as its seed.
#[derive(Clone)]
pub struct PqIdentity {
    seed: [u8; SEED_LEN],
}

impl Drop for PqIdentity {
    fn drop(&mut self) {
        self.seed.zeroize();
    }
}

impl PqIdentity {
    pub fn generate(rng: &mut impl CryptoRngCore) -> Self {
        let mut seed = [0u8; SEED_LEN];
        rng.fill_bytes(&mut seed);
        Self { seed }
    }

    pub fn from_seed(seed: [u8; SEED_LEN]) -> Self {
        Self { seed }
    }

    pub fn from_slice(seed: &[u8]) -> Result<Self> {
        Ok(Self::from_seed(
            seed.try_into().map_err(|_| Error::Malformed)?,
        ))
    }

    /// The seed, for the platform to keep wrapped.
    pub fn seed(&self) -> &[u8; SEED_LEN] {
        &self.seed
    }

    pub fn public(&self) -> PqPublic {
        let pair = ml_dsa_65::generate_key_pair(self.seed);
        PqPublic(*pair.verification_key.as_ref())
    }

    /// A hedged signature: fresh randomness, so a fault or a repeated
    /// message gives nothing away.
    pub fn sign(&self, message: &[u8], rng: &mut impl CryptoRngCore) -> Result<[u8; SIG_LEN]> {
        self.sign_in(CONTEXT, message, rng)
    }

    /// [`Self::sign`] under another FIPS 204 context (a vault's retire key,
    /// `vulti/retire/v3`), so the signature is valid nowhere else.
    pub fn sign_in(
        &self,
        context: &[u8],
        message: &[u8],
        rng: &mut impl CryptoRngCore,
    ) -> Result<[u8; SIG_LEN]> {
        // libcrux does not wipe the expanded signing key on drop; the seed
        // in `self` is wiped.
        let pair = ml_dsa_65::generate_key_pair(self.seed);
        let mut r = [0u8; 32];
        rng.fill_bytes(&mut r);
        let sig = ml_dsa_65::sign(&pair.signing_key, message, context, r)
            .map_err(|_| Error::DeviceKey("ML-DSA signing failed".into()));
        r.zeroize();
        Ok(*sig?.as_ref())
    }
}

/// An ML-DSA-65 public key.
#[derive(Clone, PartialEq, Eq)]
pub struct PqPublic(pub [u8; PUBLIC_LEN]);

impl std::fmt::Debug for PqPublic {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "PqPublic({})", hex::encode(&self.0[..8]))
    }
}

impl PqPublic {
    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        Ok(Self(bytes.try_into().map_err(|_| Error::Malformed)?))
    }

    pub fn verify(&self, message: &[u8], signature: &[u8]) -> Result<()> {
        self.verify_in(CONTEXT, message, signature)
            .map_err(|_| Error::HandshakeFailed)
    }

    /// [`Self::verify`] under another context; [`Error::BadRetirement`]
    /// when it fails.
    pub fn verify_in(&self, context: &[u8], message: &[u8], signature: &[u8]) -> Result<()> {
        let sig: [u8; SIG_LEN] = signature.try_into().map_err(|_| Error::BadRetirement)?;
        ml_dsa_65::verify(
            &MLDSA65VerificationKey::new(self.0),
            message,
            context,
            &MLDSA65Signature::new(sig),
        )
        .map_err(|_| Error::BadRetirement)
    }
}
