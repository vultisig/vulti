//! Public-key sealing (ECIES over P-256 with ChaCha20-Poly1305).
//!
//! Anyone holding a public key can seal; opening needs either the private
//! scalar or the Diffie-Hellman point `secret * ephemeral`, which is what the
//! threshold unlock produces without ever assembling the secret.
//!
//! Layout: `ephemeral (33 bytes, compressed) || ciphertext+tag`.

use crate::error::{Error, Result};
use crate::group::{dec, enc, pk};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hkdf::Hkdf;
use p256::elliptic_curve::Field;
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRngCore;
use sha2::Sha256;
use zeroize::Zeroize;

const INFO: &[u8] = b"vulti/seal/v1";
const EPH_LEN: usize = 33;

fn cipher(shared: &PublicKey, ephemeral: &PublicKey, recipient: &PublicKey) -> ChaCha20Poly1305 {
    let mut ikm = [0u8; 99];
    ikm[..33].copy_from_slice(&enc(shared));
    ikm[33..66].copy_from_slice(&enc(ephemeral));
    ikm[66..].copy_from_slice(&enc(recipient));
    let mut key = [0u8; 32];
    Hkdf::<Sha256>::new(None, &ikm)
        .expand(INFO, &mut key)
        .expect("32 bytes is a valid length");
    let c = ChaCha20Poly1305::new((&key).into());
    ikm.zeroize();
    key.zeroize();
    c
}

/// Seal `plaintext` to `recipient`. `aad` is authenticated but not encrypted.
pub fn seal(
    recipient: &PublicKey,
    plaintext: &[u8],
    aad: &[u8],
    rng: &mut impl CryptoRngCore,
) -> Result<Vec<u8>> {
    let mut r = Scalar::random(&mut *rng);
    let ephemeral = pk(ProjectivePoint::GENERATOR * r)?;
    let shared = pk(recipient.to_projective() * r)?;
    r.zeroize();
    // The key is single-use (fresh ephemeral per seal), so a fixed nonce is safe.
    let ct = cipher(&shared, &ephemeral, recipient)
        .encrypt(
            &Nonce::default(),
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|_| Error::Malformed)?;
    let mut out = enc(&ephemeral).to_vec();
    out.extend_from_slice(&ct);
    Ok(out)
}

/// The ephemeral point of a sealed blob. Devices multiply this by their share
/// during a threshold unlock.
pub fn ephemeral_of(sealed: &[u8]) -> Result<PublicKey> {
    dec(sealed.get(..EPH_LEN).ok_or(Error::Malformed)?)
}

/// Open with the Diffie-Hellman point `secret * ephemeral`.
pub fn open_with_shared(
    shared: &PublicKey,
    recipient: &PublicKey,
    sealed: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>> {
    let ephemeral = ephemeral_of(sealed)?;
    cipher(shared, &ephemeral, recipient)
        .decrypt(
            &Nonce::default(),
            Payload {
                msg: &sealed[EPH_LEN..],
                aad,
            },
        )
        .map_err(|_| Error::Decrypt)
}

/// Open with only the x-coordinate of the Diffie-Hellman point, which is
/// all a hardware key-agreement key gives back. The point is one of the two
/// with that x; the wrong one fails authentication.
pub fn open_with_x(
    x: &[u8; 32],
    recipient: &PublicKey,
    sealed: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>> {
    for sign in [2u8, 3u8] {
        let mut point = [0u8; EPH_LEN];
        point[0] = sign;
        point[1..].copy_from_slice(x);
        let opened =
            dec(&point).and_then(|shared| open_with_shared(&shared, recipient, sealed, aad));
        point.zeroize();
        if opened.is_ok() {
            return opened;
        }
    }
    Err(Error::Decrypt)
}

/// Open with the private scalar.
pub fn open_with_secret(secret: &Scalar, sealed: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
    let ephemeral = ephemeral_of(sealed)?;
    let recipient = pk(ProjectivePoint::GENERATOR * secret)?;
    let shared = pk(ephemeral.to_projective() * secret)?;
    open_with_shared(&shared, &recipient, sealed, aad)
}
