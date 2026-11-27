//! The vault log: how entries are stored and synced.
//!
//! A vault is a set of sealed records. Each record is one version of one
//! entry, encrypted to the vault's entry key, and is named by the hash of its
//! ciphertext. That gives two modes with very different powers:
//!
//! * **Locked (single device)**: can add records and exchange them with
//!   other devices. It cannot read them, so it cannot tell which entry a
//!   record belongs to, and it cannot remove anything. Sync is a plain set
//!   union and always converges.
//! * **Unlocked (two devices)**: [`UnlockedVault::reconcile`] decrypts
//!   everything, keeps the newest version of each entry, folds in logins that
//!   were added while locked, and *retires* the superseded records.
//!
//! A retirement is the record's hash signed with a key only an unlocked
//! session has. Every device checks that signature before dropping a record,
//! so one compromised or buggy device on its own can add junk but cannot
//! delete or overwrite the vault on the others.
//!
//! Wire protocol, run in both directions over a [`crate::pairing::Session`]:
//! send [`VaultLog::summary`], receive the peer's [`VaultLog::delta_for`]
//! it, [`VaultLog::apply`] the result.

use crate::error::{Error, Result};
use crate::quick::normalize_host;
use crate::vault::{Entry, UnlockedVault, VaultPublic};
use p256::ecdsa::signature::{Signer, Verifier};
use p256::ecdsa::{Signature, VerifyingKey};
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};

const RETIRE_DST: &[u8] = b"vulti/retire/v1";

fn record_id(sealed: &[u8]) -> String {
    hex::encode(Sha256::digest(sealed))
}

fn retire_message(id: &str) -> Vec<u8> {
    [RETIRE_DST, id.as_bytes()].concat()
}

/// One device's copy of the vault. Contains only ciphertext, hashes and
/// signatures, so it is safe to store unencrypted and to send to any paired
/// device. Serialises to JSON.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct VaultLog {
    /// record id (hex SHA-256 of the ciphertext) → ciphertext (hex).
    records: BTreeMap<String, String>,
    /// record id → retirement signature (hex).
    retired: BTreeMap<String, String>,
}

/// What a device has, without the contents.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct Summary {
    pub records: BTreeSet<String>,
    pub retired: BTreeSet<String>,
}

/// What the other device is missing.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct Delta {
    pub records: Vec<String>,
    pub retired: BTreeMap<String, String>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Applied {
    pub records_added: usize,
    pub records_retired: usize,
}

/// Result of a reconcile.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Reconciled {
    /// Every live entry, newest version, sorted by host then username.
    pub entries: Vec<Entry>,
    /// Records that could not be decrypted (junk or corruption). They have
    /// been retired.
    pub unreadable: usize,
    /// Logins added while locked that were folded into an existing entry
    /// for the same site and username.
    pub merged: usize,
}

impl VaultLog {
    /// Number of live records (entry versions and deletion markers).
    pub fn len(&self) -> usize {
        self.records.len()
    }

    pub fn is_empty(&self) -> bool {
        self.records.is_empty()
    }

    /// Add a sealed record, e.g. from [`VaultPublic::seal_entry`]. Works
    /// while locked. Returns `false` if the record was already retired.
    pub fn add(&mut self, sealed: &[u8]) -> bool {
        let id = record_id(sealed);
        if self.retired.contains_key(&id) {
            return false;
        }
        self.records.insert(id, hex::encode(sealed));
        true
    }

    pub fn summary(&self) -> Summary {
        Summary {
            records: self.records.keys().cloned().collect(),
            retired: self.retired.keys().cloned().collect(),
        }
    }

    /// Everything we have that the device with `theirs` lacks.
    pub fn delta_for(&self, theirs: &Summary) -> Delta {
        Delta {
            records: self
                .records
                .iter()
                .filter(|(id, _)| !theirs.records.contains(*id) && !theirs.retired.contains(*id))
                .map(|(_, blob)| blob.clone())
                .collect(),
            retired: self
                .retired
                .iter()
                .filter(|(id, _)| !theirs.retired.contains(*id))
                .map(|(id, sig)| (id.clone(), sig.clone()))
                .collect(),
        }
    }

    /// Merge what another device sent. Retirements are only honoured if they
    /// carry a valid signature from an unlocked session of this vault; one
    /// bad signature rejects the whole delta and changes nothing.
    pub fn apply(&mut self, vault: &VaultPublic, delta: &Delta) -> Result<Applied> {
        let verifier = VerifyingKey::from(&vault.retire_public);
        for (id, sig) in &delta.retired {
            let sig = hex::decode(sig).map_err(|_| Error::Malformed)?;
            let sig = Signature::from_slice(&sig).map_err(|_| Error::Malformed)?;
            verifier.verify(&retire_message(id), &sig).map_err(|_| Error::BadRetirement)?;
        }
        let blobs = delta
            .records
            .iter()
            .map(|b| hex::decode(b).map_err(|_| Error::Malformed))
            .collect::<Result<Vec<_>>>()?;

        let mut applied = Applied::default();
        for (id, sig) in &delta.retired {
            if self.retired.insert(id.clone(), sig.clone()).is_none() && self.records.remove(id).is_some() {
                applied.records_retired += 1;
            }
        }
        for blob in &blobs {
            let id = record_id(blob);
            if !self.records.contains_key(&id) && self.add(blob) {
                applied.records_added += 1;
            }
        }
        Ok(applied)
    }

    /// Two-way merge of two local logs. Convenience for tests and for
    /// devices that can see each other's files directly.
    pub fn merge_from(&mut self, vault: &VaultPublic, other: &VaultLog) -> Result<Applied> {
        self.apply(vault, &other.delta_for(&self.summary()))
    }

    fn retire(&mut self, unlocked: &UnlockedVault, id: &str) {
        let sig: Signature = unlocked.retire.sign(&retire_message(id));
        self.records.remove(id);
        self.retired.insert(id.to_owned(), hex::encode(sig.to_bytes()));
    }
}

struct Version {
    record: String,
    entry: Entry,
}

impl Version {
    /// Newest wins; the record id breaks ties so every device agrees.
    fn rank(&self) -> (u64, &str) {
        (self.entry.updated_at, &self.record)
    }
}

impl UnlockedVault {
    /// Read the whole vault and tidy the log. Run after every full unlock,
    /// after syncing, and after every save or delete.
    ///
    /// * Keeps the newest version of each entry and retires older ones.
    /// * A login added while locked gets a fresh entry id, because the
    ///   locked device could not see that the site already had an entry.
    ///   Live entries for the same site and username are folded into the
    ///   oldest one: the newest password wins; its id, host and notes stay.
    /// * Deletion markers are kept, so a delete still beats an older edit
    ///   that arrives later from a device that was offline.
    ///
    /// To save or edit: seal the entry with a new `updated_at`, `add` it,
    /// reconcile. To delete: same, with `deleted = true`.
    pub fn reconcile(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        rng: &mut impl CryptoRngCore,
    ) -> Result<Reconciled> {
        let mut out = Reconciled::default();

        // 1. Decrypt everything; group versions by entry id.
        let mut by_entry: BTreeMap<String, Vec<Version>> = BTreeMap::new();
        let mut drop_ids: Vec<String> = Vec::new();
        for (record, blob) in &log.records {
            let opened = hex::decode(blob).map_err(|_| Error::Malformed).and_then(|b| self.open_entry(&b));
            match opened {
                Ok(entry) => by_entry
                    .entry(entry.id.clone())
                    .or_default()
                    .push(Version { record: record.clone(), entry }),
                Err(_) => {
                    out.unreadable += 1;
                    drop_ids.push(record.clone());
                }
            }
        }

        // 2. Newest version of each entry wins.
        let mut winners: Vec<Version> = Vec::new();
        for (_, mut versions) in by_entry {
            versions.sort_by(|a, b| a.rank().cmp(&b.rank()));
            let newest = versions.pop().expect("group is never empty");
            drop_ids.extend(versions.into_iter().map(|v| v.record));
            winners.push(newest);
        }

        // 3. Fold live entries for the same site + username into one.
        let mut by_login: BTreeMap<(String, String), Vec<Version>> = BTreeMap::new();
        let mut live: Vec<Entry> = Vec::new();
        for v in winners {
            if v.entry.deleted {
                continue; // marker stays in the log, not in the result
            }
            match normalize_host(&v.entry.host) {
                Ok(host) => by_login.entry((host, v.entry.username.clone())).or_default().push(v),
                Err(_) => live.push(v.entry), // notes and other non-site entries
            }
        }
        for (_, mut group) in by_login {
            if group.len() == 1 {
                live.push(group.pop().unwrap().entry);
                continue;
            }
            group.sort_by(|a, b| a.rank().cmp(&b.rank()));
            let newest = group.last().unwrap().entry.clone();
            // The oldest entry is the one the user already had: keep its
            // identity and its host (a browser save may carry a subdomain).
            let oldest = &group.first().unwrap().entry;
            let merged = Entry {
                id: oldest.id.clone(),
                host: oldest.host.clone(),
                notes: group
                    .iter()
                    .rev()
                    .map(|v| &v.entry.notes)
                    .find(|n| !n.is_empty())
                    .cloned()
                    .unwrap_or_default(),
                quick: group.iter().any(|v| v.entry.quick),
                ..newest
            };
            out.merged += group.len() - 1;
            drop_ids.extend(group.into_iter().map(|v| v.record));
            log.add(&vault.seal_entry(&merged, rng)?);
            live.push(merged);
        }

        for id in drop_ids {
            log.retire(self, &id);
        }
        live.sort_by(|a, b| (&a.host, &a.username, &a.id).cmp(&(&b.host, &b.username, &b.id)));
        out.entries = live;
        Ok(out)
    }
}
