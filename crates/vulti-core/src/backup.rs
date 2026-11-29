//! Encrypted backups: the whole vault in one file.
//!
//! A backup reuses what is already sealed to the vault. It adds no new
//! cryptography:
//!
//! * the vault log (every record sealed to the entry key, every retirement
//!   signed by the retire key) and the public vault material go into a
//!   **header**, which is sealed to the entry key and tagged with the author
//!   key exactly like an authenticated record, under its own AAD;
//! * the blobs of the vault's files follow the header as they are stored:
//!   each is already encrypted under a key that only its (sealed) entry
//!   holds.
//!
//! So nothing in the file can be read without the entry key, which takes a
//! full (two-device) unlock of the same vault. One device and the file get
//! no further than one device alone. Only an unlocked session of the vault
//! can write a header that opens, so a file from another vault, or one that
//! was altered, is refused whole.
//!
//! Layout (all integers big-endian):
//!
//! ```text
//! "VULTIBAK" (8) | version u32 (4) | header length u32 (4)   = the preamble
//! sealed header (header length bytes)
//! blob 1 | blob 2 | ...                                        as listed in the header
//! ```
//!
//! The header is JSON: `created_at`, `vault` ([`VaultPublic`]), `log`
//! ([`VaultLog`]), `with_files`, and `blobs`, the id and size of each blob
//! that follows, in order. A reader can therefore stream the blobs and
//! check each against its id.
//!
//! **Restoring** merges the backup's log into the current one with
//! [`VaultLog::merge_from`], which is the sync path: retirements must carry
//! this vault's retire signature, a record the current log has retired is
//! not brought back, and the next reconcile keeps the newest authenticated
//! version of every entry. A backup therefore never overwrites a newer
//! edit, and never undoes a delete made after it. It works after devices
//! were replaced (a reshare keeps the entry key) but only into the same
//! vault: a new vault has a new entry key and cannot open the old records.
//!
//! What the file shows without the key: that it is a Vulti backup, its
//! version, the size of its header (about the size of the log), and the
//! number and sizes of the blobs only to someone who can split them, which
//! needs the header. Its total size is visible to anyone.

use crate::blob::{is_blob_id, MAX_BLOB};
use crate::error::{Error, Result};
use crate::sync::{Applied, VaultLog};
use crate::vault::{UnlockedVault, VaultPublic};
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

/// The first bytes of every backup.
const MAGIC: &[u8; 8] = b"VULTIBAK";
/// The format written by this version.
const VERSION: u32 = 1;
/// Magic, version and header length.
pub const PREAMBLE_LEN: usize = 16;
/// Largest header a reader accepts. The header holds the vault log.
const MAX_HEADER: usize = 256 * 1024 * 1024;
const AAD: &[u8] = b"vulti/backup/v1";

/// One blob in the file, in the order they follow the header.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct BackupBlob {
    pub id: String,
    pub size: u64,
}

#[derive(Serialize, Deserialize)]
struct Header {
    created_at: u64,
    vault: VaultPublic,
    log: VaultLog,
    with_files: bool,
    blobs: Vec<BackupBlob>,
}

/// An opened backup header.
#[derive(Clone, Debug)]
pub struct Backup {
    /// When the backup was made (Unix seconds, the writing device's clock).
    pub created_at: u64,
    /// The vault log at that time.
    pub log: VaultLog,
    /// False when files were left out when it was made.
    pub with_files: bool,
    /// The blobs that follow the header, in order.
    pub blobs: Vec<BackupBlob>,
}

impl Backup {
    /// Bytes of blob data that follow the header.
    pub fn blob_bytes(&self) -> u64 {
        self.blobs.iter().map(|b| b.size).sum()
    }
}

/// The header's AAD: its purpose and the format version, so a header
/// cannot be moved under another version's preamble.
fn aad() -> Vec<u8> {
    [AAD, MAGIC.as_slice(), &VERSION.to_be_bytes()].concat()
}

fn preamble(header_len: usize) -> Result<[u8; PREAMBLE_LEN]> {
    let len = u32::try_from(header_len).map_err(|_| Error::Malformed)?;
    let mut p = [0u8; PREAMBLE_LEN];
    p[..8].copy_from_slice(MAGIC);
    p[8..12].copy_from_slice(&VERSION.to_be_bytes());
    p[12..].copy_from_slice(&len.to_be_bytes());
    Ok(p)
}

/// The length of the sealed header, read from the first [`PREAMBLE_LEN`]
/// bytes of a file. Refuses anything that is not a Vulti backup of a
/// version this code reads.
pub fn header_len(preamble: &[u8]) -> Result<usize> {
    if preamble.len() < PREAMBLE_LEN || &preamble[..8] != MAGIC {
        return Err(Error::NotBackup);
    }
    let version = u32::from_be_bytes(preamble[8..12].try_into().expect("4 bytes"));
    if version != VERSION {
        return Err(Error::BackupVersion);
    }
    let len = u32::from_be_bytes(preamble[12..16].try_into().expect("4 bytes")) as usize;
    // A sealed header is at least an ephemeral key, a tag and some JSON.
    if !(64..=MAX_HEADER).contains(&len) {
        return Err(Error::NotBackup);
    }
    Ok(len)
}

fn check_blobs(blobs: &[BackupBlob]) -> Result<()> {
    let mut seen = BTreeSet::new();
    for b in blobs {
        if !is_blob_id(&b.id) || b.size == 0 || b.size > MAX_BLOB as u64 || !seen.insert(&b.id) {
            return Err(Error::Malformed);
        }
    }
    Ok(())
}

impl UnlockedVault {
    /// The start of a backup of `vault`: the preamble and the sealed
    /// header. Write it, then each blob in `blobs`, in that order and
    /// unchanged, to make the file. `blobs` are the blobs this device holds
    /// of the vault's live files (`Reconciled::blobs`), or none when the
    /// user leaves files out (`with_files = false`). Refuses a vault that is
    /// not this session's.
    pub fn backup_header(
        &self,
        vault: &VaultPublic,
        log: &VaultLog,
        blobs: &[BackupBlob],
        with_files: bool,
        now: u64,
        rng: &mut impl CryptoRngCore,
    ) -> Result<Vec<u8>> {
        if !self.owns(vault) {
            return Err(Error::OtherVault);
        }
        check_blobs(blobs)?;
        let header = Header {
            created_at: now,
            vault: vault.clone(),
            log: log.clone(),
            with_files,
            blobs: blobs.to_vec(),
        };
        let body = serde_json::to_string(&header).map_err(|_| Error::Malformed)?;
        let sealed = self.seal_authored(vault, body, &aad(), rng)?;
        let pre = preamble(sealed.len())?;
        let mut out = pre.to_vec();
        out.extend_from_slice(&sealed);
        Ok(out)
    }

    /// Open the start of a backup: the preamble and the sealed header
    /// (`PREAMBLE_LEN + header_len(..)` bytes). Fails with
    /// [`Error::OtherVault`] unless an unlocked session of `vault` wrote it
    /// and nothing in it was changed.
    pub fn open_backup(&self, vault: &VaultPublic, head: &[u8]) -> Result<Backup> {
        let len = header_len(head)?;
        if head.len() != PREAMBLE_LEN + len {
            return Err(Error::NotBackup);
        }
        if !self.owns(vault) {
            return Err(Error::OtherVault);
        }
        let sealed = &head[PREAMBLE_LEN..];
        let body = self
            .open_authored(sealed, &aad())
            .map_err(|_| Error::OtherVault)?;
        let header: Header = serde_json::from_str(&body).map_err(|_| Error::Malformed)?;
        // Sealed to this vault's entry key and tagged by its author key, so
        // it is this vault's; the material inside must say so too.
        if header.vault.entry_public != vault.entry_public
            || header.vault.retire_public != vault.retire_public
        {
            return Err(Error::OtherVault);
        }
        check_blobs(&header.blobs)?;
        Ok(Backup {
            created_at: header.created_at,
            log: header.log,
            with_files: header.with_files,
            blobs: header.blobs,
        })
    }

    /// Merge an opened backup into `log` through the sync path. Reconcile
    /// afterwards, as after any sync.
    pub fn restore_backup(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        backup: &Backup,
    ) -> Result<Applied> {
        if !self.owns(vault) {
            return Err(Error::OtherVault);
        }
        log.merge_from(vault, &backup.log)
    }
}

/// A whole backup file held in memory: the header and the blobs, split.
/// For tests and small backups; the apps stream the blobs instead.
pub fn split(file: &[u8]) -> Result<(&[u8], &[u8])> {
    let len = header_len(file)?;
    if file.len() < PREAMBLE_LEN + len {
        return Err(Error::NotBackup);
    }
    Ok(file.split_at(PREAMBLE_LEN + len))
}

/// The blobs after the header, each checked against its id. Fails if the
/// file is cut short, has bytes left over, or a blob does not match.
pub fn read_blobs<'a>(backup: &Backup, rest: &'a [u8]) -> Result<Vec<(String, &'a [u8])>> {
    let mut out = Vec::new();
    let mut at = 0usize;
    for b in &backup.blobs {
        let end = at.checked_add(b.size as usize).ok_or(Error::Malformed)?;
        let blob = rest.get(at..end).ok_or(Error::NotBackup)?;
        if crate::blob::blob_id(blob) != b.id {
            return Err(Error::Decrypt);
        }
        out.push((b.id.clone(), blob));
        at = end;
    }
    if at != rest.len() {
        return Err(Error::NotBackup);
    }
    Ok(out)
}
