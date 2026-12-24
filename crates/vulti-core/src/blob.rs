//! Files in the vault.
//!
//! A file is encrypted once, under its own random key, into a **blob**. The
//! blob is named by the hash of its ciphertext (the **blob id**), stored
//! outside the vault log, and copied between devices by id. The vault entry
//! for the file carries a [`FileRef`]: the blob id and the key. So:
//!
//! * a blob is opaque to anything that cannot read the entry, which takes an
//!   unlocked (two-device) session, or, for a file the owner chose to share,
//!   the share package of a member (SPEC.md 6.11);
//! * any device can check a blob it was sent against the id it asked for,
//!   without being able to read it;
//! * a blob file says nothing about which vault it belongs to.
//!
//! Leakage, by design: the number of blobs and their sizes (a blob is the
//! file's length plus 40 bytes; nothing is padded).

use crate::error::{Error, Result};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::Zeroize;

const FILE_AAD: &[u8] = b"vulti/file/v1";
const NONCE_LEN: usize = 24;
const AEAD_TAG: usize = 16;
/// Largest file the vault takes, in bytes. A file is encrypted and held in
/// memory in one piece.
pub const MAX_FILE: usize = 16 * 1024 * 1024;
/// Largest blob: the largest file plus the nonce and the tag.
pub const MAX_BLOB: usize = MAX_FILE + NONCE_LEN + AEAD_TAG;

/// What a vault entry says about its file.
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileRef {
    /// What the user calls it. Shown in the list.
    pub label: String,
    /// The file's own name, with its extension.
    pub name: String,
    /// Media type as the platform reported it; may be empty.
    pub mime: String,
    /// Length of the file in bytes.
    pub size: u64,
    /// Blob id: lowercase hex SHA-256 of the blob.
    pub blob: String,
    /// The blob's key, 32 bytes as hex.
    pub key: String,
    /// The folder the file sits in, as a path of names joined by "/"
    /// ("Taxes/2025"); empty for the top level. Only arranges the file
    /// explorer: see [`folder_path`]. Absent on older records, which sit at
    /// the top level; a version without the field shows every file there.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub folder: String,
}

/// All but the key, which opens the file for whoever has the blob.
impl std::fmt::Debug for FileRef {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FileRef")
            .field("label", &self.label)
            .field("name", &self.name)
            .field("mime", &self.mime)
            .field("size", &self.size)
            .field("blob", &self.blob)
            .field("folder", &self.folder)
            .finish_non_exhaustive()
    }
}

/// `folder` made into a clean path: each name trimmed, empty names and
/// "." / ".." dropped, joined by "/". So "  Taxes / /2025/" is "Taxes/2025".
pub fn folder_path(folder: &str) -> String {
    folder
        .split('/')
        .map(str::trim)
        .filter(|n| !n.is_empty() && *n != "." && *n != "..")
        .collect::<Vec<_>>()
        .join("/")
}

/// The id a blob is stored and asked for under.
pub fn blob_id(blob: &[u8]) -> String {
    hex::encode(Sha256::digest(blob))
}

/// True for a well-formed blob id. Check ids that come from another device
/// before using one as a file name.
pub fn is_blob_id(id: &str) -> bool {
    id.len() == 64
        && id
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Encrypt a file. Returns the blob to store and the blob id and key to put
/// in the entry's [`FileRef`].
pub fn seal_file(plaintext: &[u8], rng: &mut impl CryptoRng) -> Result<(Vec<u8>, String, String)> {
    if plaintext.len() > MAX_FILE {
        return Err(Error::FileTooLarge);
    }
    let mut key = [0u8; 32];
    let mut nonce = [0u8; NONCE_LEN];
    rng.fill_bytes(&mut key);
    rng.fill_bytes(&mut nonce);
    let sealed = XChaCha20Poly1305::new((&key).into()).encrypt(
        XNonce::from_slice(&nonce),
        Payload {
            msg: plaintext,
            aad: FILE_AAD,
        },
    );
    let key_hex = hex::encode(key);
    key.zeroize();
    let mut blob = nonce.to_vec();
    blob.extend(sealed.map_err(|_| Error::Malformed)?);
    let id = blob_id(&blob);
    Ok((blob, id, key_hex))
}

/// Decrypt the blob an entry points at. Fails if the blob is not the one the
/// entry names, was changed, or does not have the length the entry states.
pub fn open_file(file: &FileRef, blob: &[u8]) -> Result<Vec<u8>> {
    if blob.len() < NONCE_LEN + AEAD_TAG || blob.len() > MAX_BLOB || blob_id(blob) != file.blob {
        return Err(Error::Decrypt);
    }
    let mut key = [0u8; 32];
    if hex::decode_to_slice(&file.key, &mut key).is_err() {
        key.zeroize();
        return Err(Error::Malformed);
    }
    // Known before anything is decrypted: a blob is its file and 40 bytes.
    if file.size != (blob.len() - NONCE_LEN - AEAD_TAG) as u64 {
        key.zeroize();
        return Err(Error::Decrypt);
    }
    let (nonce, body) = blob.split_at(NONCE_LEN);
    let opened = XChaCha20Poly1305::new((&key).into()).decrypt(
        XNonce::from_slice(nonce),
        Payload {
            msg: body,
            aad: FILE_AAD,
        },
    );
    key.zeroize();
    opened.map_err(|_| Error::Decrypt)
}
