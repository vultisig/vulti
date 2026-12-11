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
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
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
    /// 0 (and absent) for a file sealed in one piece by [`seal_file`]. For a
    /// file sealed in chunks ([`ChunkSealer`]) the chunk length, always
    /// [`CHUNK`]: then `blob` is a [`chunk_list_id`] and the file is opened
    /// chunk by chunk with [`open_chunk`].
    #[serde(default, skip_serializing_if = "is_zero")]
    pub chunk: u32,
}

fn is_zero(n: &u32) -> bool {
    *n == 0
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
    hex::decode_to_slice(&file.key, &mut key).map_err(|_| Error::Malformed)?;
    let (nonce, body) = blob.split_at(NONCE_LEN);
    let opened = XChaCha20Poly1305::new((&key).into()).decrypt(
        XNonce::from_slice(nonce),
        Payload {
            msg: body,
            aad: FILE_AAD,
        },
    );
    key.zeroize();
    let plain = opened.map_err(|_| Error::Decrypt)?;
    if plain.len() as u64 != file.size {
        return Err(Error::Decrypt);
    }
    Ok(plain)
}

// ---- Files sealed in chunks ------------------------------------------------
//
// A file of any size up to [`MAX_CHUNKED_FILE`], sealed and opened one chunk
// at a time, so it is never whole in memory and any part of it can be
// fetched, checked and read without the rest.
//
// * The file is cut into chunks of [`CHUNK`] bytes; the last may be shorter,
//   and an empty file is one empty chunk. Chunk `i` is sealed under the
//   file's key with a nonce made of `i` and whether it is the last, so a
//   chunk opens only at its own place and a file cut short does not open.
//   The key is random and seals this one file, so the nonces never repeat.
// * The **chunk list** is the SHA-256 of every sealed chunk, in order. The
//   blob id is the hash of the file's length and the list. A device that
//   cannot read the file checks the list against the id it asked for, and
//   then each chunk against the list, alone.
// * Stored or sent whole, the sealed chunks follow each other: chunk `i`
//   starts at [`chunk_offset`]. Leakage is as for one piece: the count of
//   blobs and their sizes (the file's length plus 16 bytes a chunk).

const CHUNK_AAD: &[u8] = b"vulti/file/v2";
const LIST_LABEL: &[u8] = b"vulti/blob/v2";
/// Bytes of the file in each chunk but the last.
pub const CHUNK: usize = 262_144;
/// Largest file sealed in chunks. Its chunk list (32 bytes a chunk) still
/// fits one protocol frame.
pub const MAX_CHUNKED_FILE: u64 = 4 * 1024 * 1024 * 1024;
const HASH_LEN: usize = 32;

/// How many chunks a file of `size` bytes has: at least one.
pub fn chunk_count(size: u64) -> u64 {
    size.div_ceil(CHUNK as u64).max(1)
}

/// The length of sealed chunk `index` of a file of `size` bytes; `None`
/// when the file has no such chunk or is over [`MAX_CHUNKED_FILE`].
pub fn sealed_chunk_len(size: u64, index: u64) -> Option<usize> {
    let count = chunk_count(size);
    if size > MAX_CHUNKED_FILE || index >= count {
        return None;
    }
    let plain = if index + 1 < count {
        CHUNK
    } else {
        (size - index * CHUNK as u64) as usize
    };
    Some(plain + AEAD_TAG)
}

/// Where sealed chunk `index` starts when the sealed chunks follow each
/// other in one file.
pub fn chunk_offset(index: u64) -> u64 {
    index * (CHUNK + AEAD_TAG) as u64
}

/// The id of a file sealed in chunks: the hash of its length and its chunk
/// list. A well-formed blob id ([`is_blob_id`]).
pub fn chunk_list_id(size: u64, list: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(LIST_LABEL);
    h.update(size.to_be_bytes());
    h.update(list);
    hex::encode(h.finalize())
}

/// True when `list` is the chunk list of the `size`-byte file that `id`
/// names. Check a list from another device with this before using it.
pub fn check_chunk_list(id: &str, size: u64, list: &[u8]) -> bool {
    size <= MAX_CHUNKED_FILE
        && list.len() as u64 == chunk_count(size) * HASH_LEN as u64
        && chunk_list_id(size, list) == id
}

/// True when `sealed` is chunk `index` of the `size`-byte file with this
/// (checked) chunk list. Needs no key.
pub fn check_chunk(list: &[u8], size: u64, index: u64, sealed: &[u8]) -> bool {
    let Some(len) = sealed_chunk_len(size, index) else {
        return false;
    };
    let at = index as usize * HASH_LEN;
    sealed.len() == len
        && list
            .get(at..at + HASH_LEN)
            .is_some_and(|want| want == Sha256::digest(sealed).as_slice())
}

fn chunk_nonce(index: u64, last: bool) -> [u8; NONCE_LEN] {
    let mut n = [0u8; NONCE_LEN];
    n[NONCE_LEN - 9] = last as u8;
    n[NONCE_LEN - 8..].copy_from_slice(&index.to_be_bytes());
    n
}

/// What [`ChunkSealer::finish`] gives for the entry's [`FileRef`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SealedChunks {
    /// The chunk list. Keep it with the sealed chunks.
    pub list: Vec<u8>,
    /// Goes into `FileRef.blob`.
    pub blob_id: String,
    /// Goes into `FileRef.key`.
    pub key: String,
    /// The file's length. Goes into `FileRef.size`.
    pub size: u64,
}

/// Seals a file chunk by chunk under a fresh random key.
pub struct ChunkSealer {
    key: [u8; 32],
    next: u64,
    size: u64,
    list: Vec<u8>,
    done: bool,
}

impl ChunkSealer {
    pub fn new(rng: &mut impl CryptoRng) -> Self {
        let mut key = [0u8; 32];
        rng.fill_bytes(&mut key);
        Self {
            key,
            next: 0,
            size: 0,
            list: Vec::new(),
            done: false,
        }
    }

    /// Seal the next chunk. Every chunk but the last is exactly [`CHUNK`]
    /// bytes; the last is 1 to [`CHUNK`] bytes, or empty for an empty file.
    pub fn seal(&mut self, plain: &[u8], last: bool) -> Result<Vec<u8>> {
        let fits = if last {
            plain.len() <= CHUNK && (!plain.is_empty() || self.next == 0)
        } else {
            plain.len() == CHUNK
        };
        if self.done || !fits {
            return Err(Error::Malformed);
        }
        if self.size + plain.len() as u64 > MAX_CHUNKED_FILE {
            return Err(Error::FileTooLarge);
        }
        let sealed = XChaCha20Poly1305::new((&self.key).into())
            .encrypt(
                XNonce::from_slice(&chunk_nonce(self.next, last)),
                Payload {
                    msg: plain,
                    aad: CHUNK_AAD,
                },
            )
            .map_err(|_| Error::Malformed)?;
        self.list.extend_from_slice(&Sha256::digest(&sealed));
        self.next += 1;
        self.size += plain.len() as u64;
        self.done = last;
        Ok(sealed)
    }

    /// After the last chunk: the list, id and key.
    pub fn finish(mut self) -> Result<SealedChunks> {
        if !self.done {
            return Err(Error::Malformed);
        }
        let list = std::mem::take(&mut self.list);
        Ok(SealedChunks {
            blob_id: chunk_list_id(self.size, &list),
            list,
            key: hex::encode(self.key),
            size: self.size,
        })
    }
}

impl Drop for ChunkSealer {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

/// Decrypt sealed chunk `index` of a file sealed in chunks. Fails for a
/// chunk of another file or another place, a changed one, or one that is
/// not the length the entry's size gives it.
pub fn open_chunk(file: &FileRef, index: u64, sealed: &[u8]) -> Result<Vec<u8>> {
    if file.chunk as usize != CHUNK || sealed_chunk_len(file.size, index) != Some(sealed.len()) {
        return Err(Error::Decrypt);
    }
    let mut key = [0u8; 32];
    hex::decode_to_slice(&file.key, &mut key).map_err(|_| Error::Malformed)?;
    let opened = XChaCha20Poly1305::new((&key).into()).decrypt(
        XNonce::from_slice(&chunk_nonce(index, index + 1 == chunk_count(file.size))),
        Payload {
            msg: sealed,
            aad: CHUNK_AAD,
        },
    );
    key.zeroize();
    opened.map_err(|_| Error::Decrypt)
}
