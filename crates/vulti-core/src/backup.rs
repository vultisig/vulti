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
//! "VULTIBAK" (8) | version u32 (4) | head length u32 (4)     = the preamble
//! head (head length bytes)
//! blob 1 | blob 2 | ...                                        as listed in the header
//! ```
//!
//! Version 1's head is the sealed header. Version 2's (written since
//! one-device vaults, docs/SPEC.md 6.27) is `public length u32 | public |
//! sealed header`, where `public` is the vault's public part in the clear,
//! JSON [`BackupPublic`]: its threshold key and its entry key sealed to it.
//! With two shares of the vault they open the entry key, and so the header,
//! on a device that never held the vault (restore on a new device). The
//! header's AAD covers the public part. Readers take 1 and 2.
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
use crate::vault::{GroupPublic, UnlockedVault, VaultPublic};
use p256::PublicKey;
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

/// The first bytes of every backup.
const MAGIC: &[u8; 8] = b"VULTIBAK";
/// The format written by this version.
const VERSION: u32 = 2;
/// Magic, version and header length.
pub const PREAMBLE_LEN: usize = 16;
/// Largest header a reader accepts. The header holds the vault log.
const MAX_HEADER: usize = 256 * 1024 * 1024;
const AAD: &[u8] = b"vulti/backup/v1";

/// A version 2 backup's public part (`{p, sealed_e}`): the vault's
/// threshold key and its entry key sealed to it, as in the vault blob.
/// Public material: it opens nothing alone.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct BackupPublicV1 {
    pub p: PublicKey,
    #[serde(with = "hex_bytes")]
    pub sealed_e: Vec<u8>,
}

/// A version 3 vault's public part: its P-384 threshold key and the
/// wrapped vault secret `m` (docs/PQ-HYBRID.md 5.3). Opening `m` takes two
/// shares of the threshold key, each with its `k_j`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct BackupPublicV3 {
    pub p3: p384::PublicKey,
    #[serde(with = "hex_bytes")]
    pub wrapped_m: Vec<u8>,
}

/// A backup's public part, of either vault version. Untagged, so a
/// version 1 vault's is written and read exactly as before.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum BackupPublic {
    V3(BackupPublicV3),
    V1(BackupPublicV1),
}

impl BackupPublic {
    /// The public part of `vault` under the threshold key `group`.
    pub fn of(vault: &VaultPublic, group: &GroupPublic) -> Result<Self> {
        Ok(match (vault, group) {
            (VaultPublic::V1(v), GroupPublic::V1(p)) => Self::V1(BackupPublicV1 {
                p: *p,
                sealed_e: v.wrapped_entry_secret.clone(),
            }),
            (VaultPublic::V3(v), GroupPublic::V3(p)) => Self::V3(BackupPublicV3 {
                p3: *p,
                wrapped_m: v.wrapped()?,
            }),
            _ => return Err(Error::OtherVault),
        })
    }
}

mod hex_bytes {
    use serde::{Deserialize, Deserializer, Serializer};
    pub fn serialize<S: Serializer>(b: &[u8], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&hex::encode(b))
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<u8>, D::Error> {
        hex::decode(String::deserialize(d)?).map_err(serde::de::Error::custom)
    }
}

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
/// cannot be moved under another version's preamble; in version 2 also the
/// public part, so it cannot be swapped.
fn aad(version: u32, public: &[u8]) -> Vec<u8> {
    [AAD, MAGIC.as_slice(), &version.to_be_bytes(), public].concat()
}

/// Largest public part a reader accepts: a point and a sealed scalar, as JSON.
const MAX_PUBLIC: usize = 4096;

fn version_of(preamble: &[u8]) -> Result<u32> {
    if preamble.len() < PREAMBLE_LEN || &preamble[..8] != MAGIC {
        return Err(Error::NotBackup);
    }
    match u32::from_be_bytes(preamble[8..12].try_into().expect("4 bytes")) {
        v @ (1 | 2) => Ok(v),
        _ => Err(Error::BackupVersion),
    }
}

/// The length of the head (version 1: the sealed header; version 2: the
/// public part and the sealed header), read from the first
/// [`PREAMBLE_LEN`] bytes of a file. Refuses anything that is not a Vulti
/// backup of a version this code reads.
pub fn header_len(preamble: &[u8]) -> Result<usize> {
    version_of(preamble)?;
    let len = u32::from_be_bytes(preamble[12..16].try_into().expect("4 bytes")) as usize;
    // A sealed header is at least an ephemeral key, a tag and some JSON.
    if !(64..=MAX_HEADER + 4 + MAX_PUBLIC).contains(&len) {
        return Err(Error::NotBackup);
    }
    Ok(len)
}

/// The parts of a head: version, the public part's bytes (empty in
/// version 1) and the sealed header.
fn parts(head: &[u8]) -> Result<(u32, &[u8], &[u8])> {
    let len = header_len(head)?;
    let version = version_of(head)?;
    if head.len() != PREAMBLE_LEN + len {
        return Err(Error::NotBackup);
    }
    let rest = &head[PREAMBLE_LEN..];
    if version == 1 {
        return Ok((1, &[], rest));
    }
    let n = u32::from_be_bytes(
        rest.get(..4)
            .ok_or(Error::NotBackup)?
            .try_into()
            .expect("4 bytes"),
    ) as usize;
    if n > MAX_PUBLIC || rest.len() < 4 + n + 64 {
        return Err(Error::NotBackup);
    }
    Ok((2, &rest[4..4 + n], &rest[4 + n..]))
}

/// A backup's public part, for restore on a new device: from the head
/// (`PREAMBLE_LEN + header_len(..)` bytes). A version 1 backup has none:
/// [`Error::OldBackup`].
pub fn backup_public(head: &[u8]) -> Result<BackupPublic> {
    let (version, public, _) = parts(head)?;
    if version == 1 {
        return Err(Error::OldBackup);
    }
    serde_json::from_slice(public).map_err(|_| Error::NotBackup)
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
    #[allow(clippy::too_many_arguments)]
    pub fn backup_header(
        &self,
        vault: &VaultPublic,
        group_public: &GroupPublic,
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
        let public = serde_json::to_vec(&BackupPublic::of(vault, group_public)?)
            .map_err(|_| Error::Malformed)?;
        let sealed = self.seal_authored(vault, body, &aad(VERSION, &public), rng)?;
        let public_len = u32::try_from(public.len()).map_err(|_| Error::Malformed)?;
        let head_len =
            u32::try_from(4 + public.len() + sealed.len()).map_err(|_| Error::Malformed)?;
        let mut out = Vec::with_capacity(PREAMBLE_LEN + head_len as usize);
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&VERSION.to_be_bytes());
        out.extend_from_slice(&head_len.to_be_bytes());
        out.extend_from_slice(&public_len.to_be_bytes());
        out.extend_from_slice(&public);
        out.extend_from_slice(&sealed);
        Ok(out)
    }

    /// Open the start of a backup: the preamble and the sealed header
    /// (`PREAMBLE_LEN + header_len(..)` bytes). Fails with
    /// [`Error::OtherVault`] unless an unlocked session of `vault` wrote it
    /// and nothing in it was changed.
    pub fn open_backup(&self, vault: &VaultPublic, head: &[u8]) -> Result<Backup> {
        let (version, public, sealed) = parts(head)?;
        if !self.owns(vault) {
            return Err(Error::OtherVault);
        }
        let body = self
            .open_authored(sealed, &aad(version, public))
            .map_err(|_| Error::OtherVault)?;
        let header: Header = serde_json::from_str(&body).map_err(|_| Error::Malformed)?;
        // Sealed to this vault's entry key and tagged by its author key, so
        // it is this vault's; the material inside must say so too.
        if !header.vault.same_keys(vault) {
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

#[cfg(test)]
mod tests {
    use super::*;
    use p256::elliptic_curve::Field;
    use p256::{ProjectivePoint, Scalar};
    use rand_core::OsRng;

    /// A version 1 file (before the public part) still opens and restores;
    /// only a restore on a new device needs version 2.
    #[test]
    fn a_version_1_backup_still_opens() {
        let p = crate::group::pk(ProjectivePoint::GENERATOR * Scalar::random(&mut OsRng)).unwrap();
        let (vault, u) = VaultPublic::create_unlocked(&p, &mut OsRng).unwrap();
        let log = VaultLog::default();
        let header = Header {
            created_at: 7,
            vault: vault.clone(),
            log: log.clone(),
            with_files: true,
            blobs: vec![],
        };
        let body = serde_json::to_string(&header).unwrap();
        let sealed = u
            .seal_authored(&vault, body, &aad(1, &[]), &mut OsRng)
            .unwrap();
        let mut head = MAGIC.to_vec();
        head.extend_from_slice(&1u32.to_be_bytes());
        head.extend_from_slice(&(sealed.len() as u32).to_be_bytes());
        head.extend_from_slice(&sealed);
        assert_eq!(u.open_backup(&vault, &head).unwrap().created_at, 7);
        assert_eq!(backup_public(&head).unwrap_err(), Error::OldBackup);
        // Version 2 of the same vault opens too, and carries its public part.
        let v2 = u
            .backup_header(&vault, &GroupPublic::V1(p), &log, &[], true, 8, &mut OsRng)
            .unwrap();
        assert_eq!(u.open_backup(&vault, &v2).unwrap().created_at, 8);
        assert_eq!(
            backup_public(&v2).unwrap(),
            BackupPublic::V1(BackupPublicV1 {
                p,
                sealed_e: vault.v1().unwrap().wrapped_entry_secret.clone()
            })
        );
    }
}
