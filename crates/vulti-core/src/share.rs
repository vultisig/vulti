//! Sharing chosen logins with other people.
//!
//! The vault's owner marks entries as shared and names the people (members)
//! who get them. Each member's device holds its own hardware key-agreement
//! key, the same kind the quick tier uses. An unlocked device of the owner
//! seals the shared logins to that key ([`seal_to_device`]); only the
//! member's device, after a user approval, can open the result
//! ([`open_with_device`]). The member then builds its own quick store from
//! them and can look logins up one site at a time. A member never holds a
//! key share: it cannot unlock, list or read anything that was not sent.
//!
//! To add a login, a member seals it to the vault's entry key like any
//! locked device ([`crate::vault::VaultPublic::seal_entry`]). It reaches
//! the owner as a proposal and follows the rules in [`crate::sync`].

use crate::error::Result;
use crate::quick::DeviceKey;
use crate::seal;
use p256::PublicKey;
use rand_core::CryptoRngCore;
use zeroize::Zeroize;

const SHARE_AAD: &[u8] = b"vulti/share/v1";

/// Seal `plaintext` to a member's device key.
pub fn seal_to_device(
    recipient: &PublicKey,
    plaintext: &[u8],
    rng: &mut impl CryptoRngCore,
) -> Result<Vec<u8>> {
    seal::seal(recipient, plaintext, SHARE_AAD, rng)
}

/// Open what was sealed to this device's key. One hardware-key operation
/// (one user approval). `own_public` is that key's public half.
pub fn open_with_device(
    device: &dyn DeviceKey,
    own_public: &PublicKey,
    sealed: &[u8],
) -> Result<Vec<u8>> {
    open_with_key(device, own_public, sealed, SHARE_AAD)
}

/// Open what was sealed to a hardware key-agreement key under `aad`: one
/// hardware-key operation. Device packages ([`crate::device`]) open this way
/// too, under their own label.
pub(crate) fn open_with_key(
    device: &dyn DeviceKey,
    own_public: &PublicKey,
    sealed: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>> {
    let ephemeral = seal::ephemeral_of(sealed)?;
    let mut x = device.ecdh(&ephemeral)?;
    let opened = seal::open_with_x(&x, own_public, sealed, aad);
    x.zeroize();
    opened
}

/// A fingerprint of a list of byte strings: lowercase hex SHA-256 over each
/// one with its length in front, so no two different lists give the same
/// input. The apps use it to tell whether a member holds the current
/// shared logins.
pub fn digest(parts: &[Vec<u8>]) -> String {
    use sha2::{Digest, Sha256};
    let mut h = Sha256::new();
    h.update(b"vulti/shared-digest/v1");
    for p in parts {
        h.update((p.len() as u64).to_be_bytes());
        h.update(p);
    }
    hex::encode(h.finalize())
}
