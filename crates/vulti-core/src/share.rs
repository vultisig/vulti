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

use crate::error::{Error, Result};
use crate::quick::DeviceKey;
use crate::seal;
use p256::PublicKey;
use rand_core::CryptoRng;
use zeroize::Zeroize;

const SHARE_AAD: &[u8] = b"vulti/share/v1";

/// Seal `plaintext` to a member's device key.
pub fn seal_to_device(
    recipient: &PublicKey,
    plaintext: &[u8],
    rng: &mut impl CryptoRng,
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

/// What a locked device keeps beside a save that has not joined the vault
/// yet, so it can list its unsynced changes: the save itself is sealed to
/// the vault key and cannot be read while locked. Sealed to the device's
/// own quick key: writing needs the public half only, reading is one
/// hardware-key operation. Never holds a password.
#[derive(Clone, PartialEq, Eq)]
pub struct UnsyncedNote {
    pub site: String,
    pub username: String,
    /// "add", "edit", "passkey" or "file" (a file saved while locked:
    /// `site` is its label, `username` its file name). Any other kind still
    /// opens, so a later kind reads on an earlier version, which lists it
    /// as a generic saved change.
    pub kind: String,
    /// Unix seconds when it was saved.
    pub at: u64,
    /// The name of the device it happened on, as that device gives it;
    /// empty when not said (a note from before this, or a device's own
    /// note, which needs none).
    pub by: String,
}

/// Its kind and time: whose login it is, and on what device, is sealed for a
/// reason.
impl std::fmt::Debug for UnsyncedNote {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("UnsyncedNote")
            .field("kind", &self.kind)
            .field("at", &self.at)
            .finish_non_exhaustive()
    }
}

const UNSYNCED_TAG: &str = "vulti/unsynced";
/// Sealed notes are padded to a multiple of this, so a note's length does
/// not give away the length of the site's name.
const UNSYNCED_PAD: usize = 256;

#[derive(serde::Serialize, serde::Deserialize)]
struct UnsyncedPlain {
    /// Says what this is, so it is never taken for a share package.
    t: String,
    v: u8,
    site: String,
    username: String,
    kind: String,
    at: u64,
    /// Left out when empty, so a note without it is as an earlier version sealed it.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    by: String,
}

impl Drop for UnsyncedPlain {
    fn drop(&mut self) {
        self.site.zeroize();
        self.username.zeroize();
        self.by.zeroize();
    }
}

impl UnsyncedNote {
    /// Seal to this device's own key (`recipient`: its public half).
    pub fn seal(&self, recipient: &PublicKey, rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        let plain = UnsyncedPlain {
            t: UNSYNCED_TAG.into(),
            v: 1,
            site: self.site.clone(),
            username: self.username.clone(),
            kind: self.kind.clone(),
            at: self.at,
            by: self.by.clone(),
        };
        // Room for the longest it can be (a letter is six at most, `\u0001`),
        // so that it never moves and leaves a copy.
        let texts = plain.site.len() + plain.username.len() + plain.kind.len() + plain.by.len();
        let mut bytes = Vec::with_capacity(6 * texts + 2 * UNSYNCED_PAD);
        let written = serde_json::to_writer(&mut bytes, &plain);
        // JSON ignores trailing spaces.
        bytes.resize(bytes.len().div_ceil(UNSYNCED_PAD) * UNSYNCED_PAD, b' ');
        let sealed = match written {
            Ok(()) => seal_to_device(recipient, &bytes, rng),
            Err(_) => Err(Error::Malformed),
        };
        bytes.zeroize();
        sealed
    }

    /// Open a note sealed to this device's key: one hardware-key operation.
    pub fn open(
        device: &dyn DeviceKey,
        own_public: &PublicKey,
        sealed: &[u8],
    ) -> Result<UnsyncedNote> {
        let mut bytes = open_with_device(device, own_public, sealed)?;
        let read = serde_json::from_slice::<UnsyncedPlain>(&bytes);
        bytes.zeroize();
        let mut plain = read.map_err(|_| Error::Malformed)?;
        if plain.t != UNSYNCED_TAG || plain.v != 1 {
            return Err(Error::Malformed);
        }
        Ok(UnsyncedNote {
            site: std::mem::take(&mut plain.site),
            username: std::mem::take(&mut plain.username),
            kind: std::mem::take(&mut plain.kind),
            at: plain.at,
            by: std::mem::take(&mut plain.by),
        })
    }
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
