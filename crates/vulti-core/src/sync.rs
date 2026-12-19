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
//! * **Unlocked (two devices)**: can write *authenticated* records (see
//!   [`UnlockedVault::seal_entry`]), which are the only records that can edit
//!   or delete an entry. [`UnlockedVault::reconcile`] decrypts everything,
//!   keeps the newest authenticated version of each entry and *retires* the
//!   superseded records.
//!
//! A record written while locked is only a **proposal**. If its site and
//! username are new it becomes a new entry at the next unlock. If it would
//! change an existing entry it is held as a [`PendingSave`] until the user,
//! in an unlocked session, accepts or rejects it. So one device on its own,
//! even a compromised one, can add logins but cannot change or delete what
//! is already in the vault.
//!
//! A retirement is the record's hash signed with a key only an unlocked
//! session has. Every device checks that signature before dropping a record,
//! so a single device cannot make the others discard records either.
//!
//! Wire protocol, run in both directions over a [`crate::pairing::Session`]:
//! send [`VaultLog::summary`], receive the peer's [`VaultLog::delta_for`]
//! it, [`VaultLog::apply`] the result.

use crate::error::{Error, Result};
use crate::quick::normalize_host;
use crate::vault::{Entry, RetireSig, UnlockedVault, VaultPublic};
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};

fn record_id(sealed: &[u8]) -> String {
    hex::encode(Sha256::digest(sealed))
}

const BATCH_DST: &[u8] = b"vulti/retire-batch/v3";
/// With more batches than this, the next reconcile signs one batch for
/// every retired record and the others go ([`VaultLog::retire_all`]): a
/// batch's signatures are 3.4 KB, a record's id in it 32 bytes, and a log
/// keeps its retirements for good.
pub const MERGE_BATCHES: usize = 32;
/// A retirement's value: this prefix and its batch's id.
const IN_BATCH: &str = "b:";

/// Retirements (docs/PQ-HYBRID.md 5.2): an ML-DSA-65 signature
/// is 3.3 KB, so a reconcile signs one batch of record ids with both
/// halves of the retire key instead of one signature per record. A record
/// is retired when a valid batch lists it.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Batch {
    /// The record ids, sorted.
    pub ids: Vec<String>,
    /// ECDSA P-384 (DER, hex).
    pub ec: String,
    /// ML-DSA-65 (hex).
    pub pq: String,
}

impl Batch {
    fn message(ids: &[String]) -> Vec<u8> {
        let mut m = BATCH_DST.to_vec();
        m.extend_from_slice(&(ids.len() as u32).to_be_bytes());
        for id in ids {
            m.extend_from_slice(&(id.len() as u32).to_be_bytes());
            m.extend_from_slice(id.as_bytes());
        }
        m
    }

    /// Its id: the hash of what it signs.
    fn id(&self) -> String {
        hex::encode(Sha256::digest(Self::message(&self.ids)))
    }

    fn verify(&self, vault: &VaultPublic) -> Result<()> {
        use p384::ecdsa::signature::Verifier as _;
        let v = vault;
        let message = Self::message(&self.ids);
        let ec = hex::decode(&self.ec).map_err(|_| Error::Malformed)?;
        let ec = p384::ecdsa::Signature::from_der(&ec).map_err(|_| Error::Malformed)?;
        p384::ecdsa::VerifyingKey::from(&v.retire_ec)
            .verify(&message, &ec)
            .map_err(|_| Error::BadRetirement)?;
        let pq = hex::decode(&self.pq).map_err(|_| Error::Malformed)?;
        v.retire_pq()?
            .verify_in(crate::vault3::RETIRE_CONTEXT, &message, &pq)
    }
}

/// One device's copy of the vault. Contains only ciphertext, hashes and
/// signatures, so it is safe to store unencrypted and to send to any paired
/// device. Serialises to JSON.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct VaultLog {
    /// record id (hex SHA-256 of the ciphertext) → ciphertext (hex).
    records: BTreeMap<String, String>,
    /// record id → `b:` and the id of the batch that retired it.
    retired: BTreeMap<String, String>,
    /// batch id → batch.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    batches: BTreeMap<String, Batch>,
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
    /// The batches the retirements name.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub batches: BTreeMap<String, Batch>,
}

impl Delta {
    /// The same delta as several, each at most about `max` bytes as JSON,
    /// for a link whose frames are limited: every part is a delta of its
    /// own, applied on its own, so they can arrive one by one. Retirements
    /// come first. A record bigger than `max` gets a part to itself. Always
    /// at least one part, empty when there is nothing to send.
    pub fn split(self, max: usize) -> Vec<Delta> {
        // `{"records":[],"retired":{}}` and a little room.
        const FRAME: usize = 64;
        let mut parts = vec![Delta::default()];
        let mut size = FRAME;
        let room = |parts: &mut Vec<Delta>, size: &mut usize, n: usize| {
            if *size + n > max && *size > FRAME {
                parts.push(Delta::default());
                *size = FRAME;
            }
            *size += n;
        };
        let batches = self.batches;
        for (id, sig) in self.retired {
            room(&mut parts, &mut size, id.len() + sig.len() + 6);
            // Each part carries the batches its retirements name.
            let batch = sig
                .strip_prefix(IN_BATCH)
                .and_then(|b| batches.get_key_value(b))
                .filter(|(b, _)| !parts.last().expect("never empty").batches.contains_key(*b));
            if let Some((b, batch)) = batch {
                let n = serde_json::to_string(batch).map_or(0, |j| j.len()) + b.len() + 6;
                room(&mut parts, &mut size, n);
                let part = parts.last_mut().expect("never empty");
                // A new part was started: the batch goes with the retirement.
                part.batches.insert(b.clone(), batch.clone());
            }
            parts
                .last_mut()
                .expect("never empty")
                .retired
                .insert(id, sig);
        }
        for record in self.records {
            room(&mut parts, &mut size, record.len() + 3);
            parts.last_mut().expect("never empty").records.push(record);
        }
        parts
    }
}

// ---------------------------------------------------------------- packed
//
// A summary and a delta as bytes for the wire (docs/APP-PROTOCOL.md "Packed
// summaries and deltas"). As JSON every id, record and signature is hex:
// twice its size. Packed, each is its bytes. Packing loses nothing:
// `unpack(pack(x)) == x`, and what cannot be packed without loss (an id
// that is not 32 bytes of lowercase hex, a retirement that names no batch)
// is not packed at all, and goes as JSON.

/// First byte of a packed summary. JSON starts with `{`.
pub const PACKED_SUMMARY: u8 = 0xb1;
/// First byte of a packed delta.
pub const PACKED_DELTA: u8 = 0xb2;

/// `hex`'s bytes, if it is lowercase hex (so encoding them gives it back).
fn unhex(hex: &str) -> Option<Vec<u8>> {
    if hex.bytes().any(|b| b.is_ascii_uppercase()) {
        return None;
    }
    hex::decode(hex).ok()
}

/// A record or batch id: 32 bytes as 64 characters of lowercase hex.
fn id32(id: &str) -> Option<[u8; 32]> {
    unhex(id)?.try_into().ok()
}

fn put_len(out: &mut Vec<u8>, n: usize) -> Option<()> {
    out.extend_from_slice(&u32::try_from(n).ok()?.to_be_bytes());
    Some(())
}

fn put_bytes(out: &mut Vec<u8>, hex: &str) -> Option<()> {
    let bytes = unhex(hex)?;
    put_len(out, bytes.len())?;
    out.extend_from_slice(&bytes);
    Some(())
}

/// Reads packed bytes; every read is checked against what is left.
struct Packed<'a>(&'a [u8]);

impl<'a> Packed<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        if n > self.0.len() {
            return Err(Error::Malformed);
        }
        let (head, rest) = self.0.split_at(n);
        self.0 = rest;
        Ok(head)
    }

    fn len(&mut self) -> Result<usize> {
        let b: [u8; 4] = self.take(4)?.try_into().map_err(|_| Error::Malformed)?;
        Ok(u32::from_be_bytes(b) as usize)
    }

    fn id(&mut self) -> Result<String> {
        Ok(hex::encode(self.take(32)?))
    }

    fn bytes(&mut self) -> Result<String> {
        let n = self.len()?;
        Ok(hex::encode(self.take(n)?))
    }

    fn end(&self) -> Result<()> {
        if self.0.is_empty() {
            Ok(())
        } else {
            Err(Error::Malformed)
        }
    }
}

impl Summary {
    /// `PACKED_SUMMARY`, the count of records (4 bytes, big-endian) and
    /// their ids (32 bytes each, in order), then the same for the retired.
    /// `None`: an id is not 32 bytes of lowercase hex.
    pub fn pack(&self) -> Option<Vec<u8>> {
        let mut out = Vec::with_capacity(9 + 32 * (self.records.len() + self.retired.len()));
        out.push(PACKED_SUMMARY);
        for ids in [&self.records, &self.retired] {
            put_len(&mut out, ids.len())?;
            for id in ids {
                out.extend_from_slice(&id32(id)?);
            }
        }
        Some(out)
    }

    pub fn unpack(packed: &[u8]) -> Result<Self> {
        let mut p = Packed(packed);
        if p.take(1)? != [PACKED_SUMMARY] {
            return Err(Error::Malformed);
        }
        let mut sets = [BTreeSet::new(), BTreeSet::new()];
        for set in &mut sets {
            for _ in 0..p.len()? {
                set.insert(p.id()?);
            }
        }
        p.end()?;
        let [records, retired] = sets;
        Ok(Summary { records, retired })
    }
}

impl Delta {
    /// `PACKED_DELTA`, then three lists, each a count (4 bytes, big-endian)
    /// and its items: the records (a length, 4 bytes, and the record); the
    /// retirements (the record's id and its batch's id, 32 bytes each); the
    /// batches (its id, the count of its ids and the ids, then its two
    /// signatures, each a length and the bytes). `None`: something in it
    /// is not what that can hold.
    pub fn pack(&self) -> Option<Vec<u8>> {
        let mut out = Vec::with_capacity(
            13 + self.records.iter().map(|r| 4 + r.len() / 2).sum::<usize>()
                + 64 * self.retired.len(),
        );
        out.push(PACKED_DELTA);
        put_len(&mut out, self.records.len())?;
        for record in &self.records {
            put_bytes(&mut out, record)?;
        }
        put_len(&mut out, self.retired.len())?;
        for (id, value) in &self.retired {
            out.extend_from_slice(&id32(id)?);
            out.extend_from_slice(&id32(value.strip_prefix(IN_BATCH)?)?);
        }
        put_len(&mut out, self.batches.len())?;
        for (b, batch) in &self.batches {
            out.extend_from_slice(&id32(b)?);
            put_len(&mut out, batch.ids.len())?;
            for id in &batch.ids {
                out.extend_from_slice(&id32(id)?);
            }
            put_bytes(&mut out, &batch.ec)?;
            put_bytes(&mut out, &batch.pq)?;
        }
        Some(out)
    }

    pub fn unpack(packed: &[u8]) -> Result<Self> {
        let mut p = Packed(packed);
        if p.take(1)? != [PACKED_DELTA] {
            return Err(Error::Malformed);
        }
        let mut delta = Delta::default();
        for _ in 0..p.len()? {
            delta.records.push(p.bytes()?);
        }
        for _ in 0..p.len()? {
            let id = p.id()?;
            delta.retired.insert(id, format!("{IN_BATCH}{}", p.id()?));
        }
        for _ in 0..p.len()? {
            let b = p.id()?;
            let mut ids = Vec::new();
            for _ in 0..p.len()? {
                ids.push(p.id()?);
            }
            let (ec, pq) = (p.bytes()?, p.bytes()?);
            delta.batches.insert(b, Batch { ids, ec, pq });
        }
        p.end()?;
        Ok(delta)
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Applied {
    pub records_added: usize,
    pub records_retired: usize,
}

/// A login saved by a single locked device that would change an existing
/// entry. Nothing happens to the vault until it is resolved.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PendingSave {
    /// Identifies this proposal for [`UnlockedVault::resolve`].
    pub record: String,
    pub host: String,
    pub username: String,
    pub password: String,
    /// The proposed notes. Only an edit (`edit_of`) changes notes.
    pub notes: String,
    /// Set when this is a locked Edit: the login's username before it, so
    /// an Update also sets the username and notes. `None` for a locked Add,
    /// whose Update changes only the password.
    pub edit_of: Option<String>,
    /// The second factor an edit names (an agent's, SPEC.md 6.28); an
    /// Update sets it. `None`: the login keeps its own.
    pub second_factor: Option<crate::vault::SecondFactor>,
    /// A locked Edit that left the password as it was: an Update keeps the
    /// login's password, whatever `password` (the editing device's copy) is.
    pub keeps_password: bool,
    /// What an Update changes ([`edit_changes`]): for a locked Add only
    /// the password.
    pub changes: Changes,
    /// The line it adds under the notes (`changes.note_line`).
    pub note_line: String,
    /// When the saving device says it was saved (not trusted for ordering).
    pub saved_at: u64,
    /// Ids of the existing entries for the same site and username.
    pub matches: Vec<String>,
    /// A member's Retire of the login (an agent's, SPEC.md 6.28): Update
    /// retires the matched entry and changes nothing else.
    pub retire: bool,
    /// A member's Edit of a shared secure note (SPEC.md 6.11): the note as
    /// proposed (its title; its text is `notes`). `edit_of` is then the
    /// note's entry id, `matches` that one note, and `host` and `username`
    /// are empty.
    pub item: Option<crate::item::Item>,
}

/// What to do with a [`PendingSave`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Resolution {
    /// Set the password of this existing entry to the saved one; for an
    /// edit, its username and notes too.
    Update { entry_id: String },
    /// Keep it as a separate new entry.
    AddAsNew,
    /// Discard it.
    Reject,
}

/// Result of a reconcile.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Reconciled {
    /// Every live entry, newest version, sorted by host then username.
    pub entries: Vec<Entry>,
    /// Locked saves waiting for the user to accept or reject.
    pub pending: Vec<PendingSave>,
    /// Locked saves for a new site and username that became entries now.
    pub accepted: usize,
    /// Records dropped: undecryptable, forged, or locked saves that are not
    /// a valid login (for example an attempted delete).
    pub dropped: usize,
    /// Blob ids of the files of live entries: what this device should hold.
    pub blobs: Vec<String>,
    /// Blob ids of deleted files that no live entry uses: safe to remove
    /// from this device.
    pub gone_blobs: Vec<String>,
}

impl VaultLog {
    /// Number of live records (entry versions and deletion markers).
    pub fn len(&self) -> usize {
        self.records.len()
    }

    pub fn is_empty(&self) -> bool {
        self.records.is_empty()
    }

    /// How much of the vault this copy has seen: every record it holds plus
    /// every record it knows was retired. Only ever grows (a retirement
    /// moves a record, and every change adds one), and two copies that
    /// hold the same records give the same number. A share package carries
    /// it, so a member keeps the newest content whichever device sent it.
    pub fn version(&self) -> u64 {
        (self.records.len() + self.retired.len()) as u64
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
            batches: self
                .retired
                .iter()
                .filter(|(id, _)| !theirs.retired.contains(*id))
                .filter_map(|(_, sig)| sig.strip_prefix(IN_BATCH))
                .filter_map(|b| self.batches.get_key_value(b))
                .map(|(b, batch)| (b.clone(), batch.clone()))
                .collect(),
        }
    }

    /// Merge what another device sent. Retirements are only honoured if they
    /// carry a valid signature from an unlocked session of this vault; one
    /// bad signature rejects the whole delta and changes nothing.
    pub fn apply(&mut self, vault: &VaultPublic, delta: &Delta) -> Result<Applied> {
        let mut checked = BTreeSet::new();
        for (b, batch) in &delta.batches {
            if *b != batch.id() {
                return Err(Error::BadRetirement);
            }
            if !self.batches.contains_key(b) {
                batch.verify(vault)?;
            }
            checked.insert(b.clone());
        }
        for (id, value) in &delta.retired {
            let b = value.strip_prefix(IN_BATCH).ok_or(Error::BadRetirement)?;
            let batch = delta
                .batches
                .get(b)
                .or_else(|| self.batches.get(b))
                .ok_or(Error::BadRetirement)?;
            if !checked.contains(b) && !self.batches.contains_key(b) {
                return Err(Error::BadRetirement);
            }
            if batch.ids.binary_search(id).is_err() {
                return Err(Error::BadRetirement);
            }
        }
        for (b, batch) in &delta.batches {
            self.batches
                .entry(b.clone())
                .or_insert_with(|| batch.clone());
        }
        // A batch that also lists records retired here under a smaller one
        // (the sender merged its batches): they go under it, so the smaller
        // ones can go. The bigger batch wins, then the greater id, so two
        // devices settle on the same one.
        let mut moved = false;
        for (b, batch) in &delta.batches {
            for id in &batch.ids {
                let Some(now) = self.retired.get(id).and_then(|v| v.strip_prefix(IN_BATCH)) else {
                    continue;
                };
                if now == b {
                    continue;
                }
                let smaller = match self.batches.get(now) {
                    Some(held) => (held.ids.len(), now) < (batch.ids.len(), b.as_str()),
                    None => true,
                };
                if smaller {
                    self.retired.insert(id.clone(), format!("{IN_BATCH}{b}"));
                    moved = true;
                }
            }
        }
        let blobs = delta
            .records
            .iter()
            .map(|b| hex::decode(b).map_err(|_| Error::Malformed))
            .collect::<Result<Vec<_>>>()?;

        let mut applied = Applied::default();
        for (id, sig) in &delta.retired {
            if self.retired.insert(id.clone(), sig.clone()).is_none()
                && self.records.remove(id).is_some()
            {
                applied.records_retired += 1;
            }
        }
        for blob in &blobs {
            let id = record_id(blob);
            if !self.records.contains_key(&id) && self.add(blob) {
                applied.records_added += 1;
            }
        }
        if moved {
            self.drop_unnamed_batches();
        }
        Ok(applied)
    }

    /// The batches no retirement names go.
    fn drop_unnamed_batches(&mut self) {
        let named: BTreeSet<&str> = self
            .retired
            .values()
            .filter_map(|v| v.strip_prefix(IN_BATCH))
            .collect();
        let unnamed: Vec<String> = self
            .batches
            .keys()
            .filter(|b| !named.contains(b.as_str()))
            .cloned()
            .collect();
        for b in unnamed {
            self.batches.remove(&b);
        }
    }

    /// How many signed batches the retirements are held under.
    pub fn batch_count(&self) -> usize {
        self.batches.len()
    }

    /// The retired records whose batch is held, lists them and is signed by
    /// the vault's retire key: what a merged batch may sign again. The log
    /// is a file anyone on the device can write, so a retirement is signed
    /// again only when the signature it came with holds.
    fn proven_retired(&self, vault: &VaultPublic) -> Vec<String> {
        let mut good: BTreeMap<&str, bool> = BTreeMap::new();
        self.retired
            .iter()
            .filter(|(id, value)| {
                let Some(b) = value.strip_prefix(IN_BATCH) else {
                    return false;
                };
                let Some(batch) = self.batches.get(b) else {
                    return false;
                };
                batch.ids.binary_search(id).is_ok()
                    && *good
                        .entry(b)
                        .or_insert_with(|| batch.id() == b && batch.verify(vault).is_ok())
            })
            .map(|(id, _)| id.clone())
            .collect()
    }

    /// Two-way merge of two local logs. Convenience for tests and for
    /// devices that can see each other's files directly.
    pub fn merge_from(&mut self, vault: &VaultPublic, other: &VaultLog) -> Result<Applied> {
        self.apply(vault, &other.delta_for(&self.summary()))
    }

    /// Retire `ids` with the retire key of `unlocked`: one batch for them
    /// all. With more than [`MERGE_BATCHES`] batches held, that one batch
    /// is for every retired record, `ids` or none with them, and the
    /// batches it replaces go: the log of a vault in use for years is then
    /// its records and one signature, not a signature for every save.
    /// Another device takes the merged batch like any other, with the
    /// first retirement under it that is new to it ([`Self::apply`]), or
    /// makes the same one at its own next reconcile (a batch's id is the
    /// hash of the ids it lists).
    fn retire_all(
        &mut self,
        vault: &VaultPublic,
        unlocked: &UnlockedVault,
        ids: &[String],
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        let merge = self.batches.len() > MERGE_BATCHES;
        if ids.is_empty() && !merge {
            return Ok(());
        }
        let mut sorted: Vec<String> = ids.to_vec();
        if merge {
            sorted.extend(self.proven_retired(vault));
        }
        sorted.sort();
        sorted.dedup();
        let RetireSig(ec, pq) = unlocked.sign_retirement(&Batch::message(&sorted), rng)?;
        let batch = Batch {
            ids: sorted,
            ec: hex::encode(ec.to_der().as_bytes()),
            pq: hex::encode(pq.as_slice()),
        };
        let b = batch.id();
        for id in &batch.ids {
            self.records.remove(id);
            self.retired.insert(id.clone(), format!("{IN_BATCH}{b}"));
        }
        self.batches.insert(b, batch);
        if merge {
            self.drop_unnamed_batches();
        }
        Ok(())
    }
}

/// An entry whose versions [`UnlockedVault::reconcile_merging`] merges.
pub struct Merge<'a> {
    pub id: &'a str,
    /// (the newest version, the other versions in the log) -> the merged
    /// entry, or `None` when the newest already is the merge.
    pub merge: &'a dyn Fn(&Entry, &[Entry]) -> Option<Entry>,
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

/// Site + username, the identity of a login as a user sees it. `None` for
/// entries that are not for a website (pure notes), and for a passkey's own
/// entry: a locked save of a password is never a change to it.
fn login_key(entry: &Entry) -> Option<(String, String)> {
    if entry.passkey.is_some() {
        return None;
    }
    normalize_host(&entry.host)
        .ok()
        .map(|host| (host, entry.username.clone()))
}

/// What a locked device may write: see [`UnlockedVault::scan`].
fn proposable(e: &Entry) -> bool {
    if e.deleted {
        return false;
    }
    // A new card, ID, Wi-Fi network, secure note or SSH key: like a file, it
    // stands alone (no site, no username) and is always added as a new
    // entry. Nothing of a login with it. The one edit is a member's Edit of
    // a shared secure note, which names the note's id (`note_edit`).
    if let Some(item) = &e.item {
        return (e.edit_of.is_none() || item.kind == crate::item::NOTE)
            && e.passkey.is_none()
            && e.file.is_none()
            && e.host.is_empty()
            && e.username.is_empty()
            && e.password.is_empty();
    }
    match &e.passkey {
        Some(_) => e.password.is_empty() && e.edit_of.is_none(),
        None => !e.password.is_empty() || e.file.is_some(),
    }
}

/// The fields a held save sets on Update; the login keeps the rest.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Changes {
    pub password: bool,
    pub username: bool,
    pub notes: bool,
    /// A line added under the notes (`Entry::note_line`), not all of them.
    pub note_line: bool,
    /// A one-time code it carries (whole, not a quick store's piece).
    pub totp: bool,
    pub second_factor: bool,
    pub label: bool,
    /// A secure note's title (a member's note Edit).
    pub title: bool,
}

impl Changes {
    /// The names of the fields set, as in `Entry::changes`.
    pub fn names(&self) -> Vec<String> {
        [
            (self.password, "password"),
            (self.username, "username"),
            (self.notes, "notes"),
            (self.note_line, "note_line"),
            (self.totp, "totp"),
            (self.second_factor, "second_factor"),
            (self.label, "label"),
            (self.title, "title"),
        ]
        .into_iter()
        .filter(|(on, _)| *on)
        .map(|(_, n)| n.to_string())
        .collect()
    }
}

/// What locked save `e` changes: a locked Add only the password; an Edit
/// the fields it names (`changes`). An Edit from before `changes` names
/// none and sets the whole login as sent: the password (unless
/// `keeps_password`), username and notes, and a second factor or label it
/// carries. Only an agent's edit carries those two, and an agent sends no
/// notes, so such an edit keeps the login's notes.
pub fn edit_changes(e: &Entry) -> Changes {
    if e.edit_of.is_none() {
        return Changes {
            password: true,
            ..Changes::default()
        };
    }
    if !e.changes.is_empty() {
        let has = |f: &str| e.changes.iter().any(|c| c == f);
        return Changes {
            password: has("password"),
            username: has("username"),
            notes: has("notes"),
            note_line: has("note_line") && !has("notes"),
            // A code it carries whole: a quick store's piece is not the code.
            totp: has("totp") && e.totp.as_ref().is_some_and(|t| t.piece == 0),
            second_factor: has("second_factor"),
            label: has("label"),
            title: has("title") && e.item.is_some(),
        };
    }
    // A note Edit always names what it changes.
    if e.item.is_some() {
        return Changes::default();
    }
    let label = !crate::vault::clean_label(&e.label)
        .unwrap_or_default()
        .is_empty();
    let factor = e.second_factor.is_some();
    Changes {
        password: !e.keeps_password,
        username: true,
        notes: !(label || factor),
        note_line: false,
        totp: false,
        second_factor: factor,
        label,
        title: false,
    }
}

/// The note a member's note Edit is for: its entry id (`edit_of`).
pub fn note_edit(e: &Entry) -> Option<&str> {
    e.item
        .as_ref()
        .filter(|i| i.kind == crate::item::NOTE)
        .and(e.edit_of.as_deref())
}

/// A member's Retire of a shared login: a locked edit (`edit_of`) that
/// carries `retired_at`. Only ever a pending save for the owner.
fn is_retire(e: &Entry) -> bool {
    e.edit_of.is_some() && e.retired_at != 0
}

/// The login a proposal is for: an edit names the username it had. A new
/// passkey is for no existing login: like a file, it stands alone and is
/// always added as a new entry.
pub fn proposal_key(entry: &Entry) -> Option<(String, String)> {
    if entry.passkey.is_some() {
        return None;
    }
    let username = entry
        .edit_of
        .clone()
        .unwrap_or_else(|| entry.username.clone());
    normalize_host(&entry.host)
        .ok()
        .map(|host| (host, username))
}

/// The entry id given to a locked save when it is accepted. Derived from the
/// proposal's record id, so two devices accepting the same proposal create
/// the same entry, and so a locked device cannot choose an id that collides
/// with an existing entry.
fn accepted_id(record: &str) -> String {
    let d = Sha256::new()
        .chain_update(b"vulti/accepted/v1")
        .chain_update(record.as_bytes())
        .finalize();
    hex::encode(&d[..16])
}

/// The entry id of a new login accepted from a locked save: derived from
/// the login it is for (its site and username, [`proposal_key`]), not from
/// the save. Two devices that each take in a different locked save for the
/// same new login (one an Add, another its "add 2FA code" Edit) then write
/// versions of one entry, and the newer save wins, instead of each adding
/// its own copy.
fn accepted_login_id(key: &(String, String)) -> String {
    let d = Sha256::new()
        .chain_update(b"vulti/accepted-login/v1")
        .chain_update(key.0.as_bytes())
        .chain_update([0u8])
        .chain_update(key.1.as_bytes())
        .finalize();
    hex::encode(&d[..16])
}

/// The login a locked save is for, when it becomes a new login by its site
/// and username ([`accepted_login_id`]): not a passkey, an item, a file or a
/// note Edit, which stand alone.
fn new_login_key(proposal: &Entry) -> Option<(String, String)> {
    if proposal.item.is_some() || proposal.file.is_some() || note_edit(proposal).is_some() {
        return None;
    }
    proposal_key(proposal)
}

/// The entry a locked save becomes when it is accepted as a new login. A
/// locked device cannot write history, and its login page is kept only when
/// it is on the login's own site.
fn accepted(record: &str, proposal: &Entry, now: u64) -> Entry {
    accepted_as(accepted_id(record), now, now, proposal)
}

/// [`accepted`] with its id and times given.
fn accepted_as(id: String, created_at: u64, updated_at: u64, proposal: &Entry) -> Entry {
    Entry {
        id,
        created_at,
        updated_at,
        edit_of: None,
        keeps_password: false,
        changes: Vec::new(),
        note_line: String::new(),
        password_history: Vec::new(),
        login_url: crate::login_page::of_proposal(proposal),
        // A locked device's piece of a code (from its quick store) is not
        // the code: a new login gets none.
        totp: proposal.totp.clone().filter(|t| t.piece == 0),
        ..proposal.clone()
    }
}

/// The id the entry will have if this locked save (a sealed proposal) is
/// accepted as a new entry by [`UnlockedVault::reconcile`] or kept with
/// [`Resolution::AddAsNew`]; for a new login, see [`accepted_save_id`].
pub fn accepted_entry_id(sealed: &[u8]) -> String {
    accepted_id(&record_id(sealed))
}

/// The id a locked save `entry` (sealed as `sealed`) will have when it is
/// accepted as a new entry by [`UnlockedVault::reconcile`]: a new login's is
/// its login's ([`accepted_login_id`]), anything else's its record's
/// ([`accepted_entry_id`]). (A login whose id an entry for another login
/// already has, after a rename, gets its record's instead.)
pub fn accepted_save_id(entry: &Entry, sealed: &[u8]) -> String {
    match new_login_key(entry) {
        Some(key) => accepted_login_id(&key),
        None => accepted_entry_id(sealed),
    }
}

struct Scan {
    /// Newest authenticated version of each entry id.
    winners: BTreeMap<String, Version>,
    /// Valid proposals from locked devices.
    proposals: Vec<Version>,
    /// Records to retire.
    drop: Vec<String>,
    invalid: usize,
    /// The versions of the entry `scan` was asked to keep that did not win.
    rivals: Vec<Entry>,
}

impl UnlockedVault {
    /// `keep`: the id of an entry whose losing versions are returned in
    /// `rivals` (they are still retired).
    fn scan(&self, log: &VaultLog, keep: Option<&str>) -> Scan {
        let mut scan = Scan {
            winners: BTreeMap::new(),
            proposals: Vec::new(),
            drop: Vec::new(),
            invalid: 0,
            rivals: Vec::new(),
        };
        let mut live = std::collections::HashSet::with_capacity(log.records.len());
        for (record, blob) in &log.records {
            if let Ok(id) = <[u8; 32]>::try_from(hex::decode(record).unwrap_or_default()) {
                live.insert(id);
            }
            let opened = hex::decode(blob)
                .map_err(|_| Error::Malformed)
                .and_then(|b| self.open_record_cached(&b));
            let v = match opened {
                Ok((entry, true)) => Version {
                    record: record.clone(),
                    entry,
                },
                // A locked device may only propose a login, a file, a new
                // passkey (with no password: it cannot carry a password
                // change) or a new typed item. Anything else it writes (a
                // delete marker, an empty password with nothing else, an
                // item edit) is dropped.
                Ok((entry, false)) if proposable(&entry) => {
                    scan.proposals.push(Version {
                        record: record.clone(),
                        entry,
                    });
                    continue;
                }
                _ => {
                    scan.invalid += 1;
                    scan.drop.push(record.clone());
                    continue;
                }
            };
            let kept = keep == Some(v.entry.id.as_str());
            match scan.winners.get(&v.entry.id) {
                Some(current) if current.rank() >= v.rank() => {
                    scan.drop.push(v.record);
                    if kept {
                        scan.rivals.push(v.entry);
                    }
                }
                _ => {
                    if let Some(old) = scan.winners.insert(v.entry.id.clone(), v) {
                        scan.drop.push(old.record);
                        if kept {
                            scan.rivals.push(old.entry);
                        }
                    }
                }
            }
        }
        self.trim_opened(&live);
        scan
    }

    fn write(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        entry: &Entry,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        log.add(&self.seal_entry(vault, entry, rng)?);
        Ok(())
    }

    /// Read the whole vault and tidy the log. Run after every full unlock,
    /// after syncing, and after every save, delete or [`Self::resolve`].
    ///
    /// * Authenticated records: the newest version of each entry wins, older
    ///   ones are retired. Deletion markers are kept, so a delete still
    ///   beats an older edit arriving later from a device that was offline.
    /// * Locked saves for a site and username not yet in the vault become
    ///   new entries, stamped with `now`.
    /// * A file saved while locked always becomes a new entry: it has no
    ///   site, so it cannot match an existing one.
    /// * So does a passkey created while locked: it is a new credential, and
    ///   it carries no password, so it can never change an existing login.
    /// * Locked saves that match an existing entry are returned as
    ///   [`PendingSave`]s and left in the log, unless the entry already has
    ///   that password, in which case they are dropped.
    ///
    /// `now` is the current Unix time in seconds on this device.
    ///
    /// To save or edit while unlocked: [`Self::seal_entry`] with a new
    /// `updated_at`, `add` it to the log, reconcile. To delete: the same
    /// with `deleted = true`.
    pub fn reconcile(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        now: u64,
        rng: &mut impl CryptoRng,
    ) -> Result<Reconciled> {
        self.reconcile_merging(vault, log, now, rng, None)
    }

    /// [`Self::reconcile`], with one entry whose versions are merged
    /// instead of the newest winning: a record several devices write at
    /// once, each without having seen the other's version.
    ///
    /// When the log holds more than one version of the entry `merge.id`,
    /// `merge.merge(newest, others)` is called. If it returns an entry, that
    /// is written as a new version (`updated_at = max(now, newest + 1)`)
    /// and wins; `None` keeps the newest as it is. The function must give
    /// the same answer whatever order the versions arrive in, and `None`
    /// once the newest already holds everything the others do, so that two
    /// devices merging the same versions settle after one write each.
    pub fn reconcile_merging(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        now: u64,
        rng: &mut impl CryptoRng,
        merge: Option<&Merge>,
    ) -> Result<Reconciled> {
        let Scan {
            mut winners,
            proposals,
            mut drop,
            invalid,
            rivals,
        } = self.scan(log, merge.map(|m| m.id));
        if let (Some(m), false) = (merge, rivals.is_empty()) {
            if let Some(newest) = winners.get_mut(m.id) {
                if let Some(merged) = (m.merge)(&newest.entry, &rivals) {
                    let entry = Entry {
                        id: m.id.to_owned(),
                        updated_at: now.max(newest.entry.updated_at + 1),
                        ..merged
                    };
                    let sealed = self.seal_entry(vault, &entry, rng)?;
                    log.add(&sealed);
                    drop.push(std::mem::replace(&mut newest.record, record_id(&sealed)));
                    newest.entry = entry;
                }
            }
        }
        let mut out = Reconciled {
            dropped: invalid,
            ..Default::default()
        };
        let (dead, mut live): (Vec<Entry>, Vec<Entry>) = winners
            .into_values()
            .map(|v| v.entry)
            .partition(|e| e.deleted);

        // Group proposals by the login they are for. Proposals that are not
        // for a website can't match anything and each stand alone.
        let mut groups: BTreeMap<(String, String), Vec<Version>> = BTreeMap::new();
        for (i, p) in proposals.into_iter().enumerate() {
            // A note Edit is for the note it names; "\u{1}" is in no host.
            let key = match note_edit(&p.entry) {
                Some(id) => ("\u{1}note".to_owned(), id.to_owned()),
                None => {
                    proposal_key(&p.entry).unwrap_or_else(|| (format!("\u{0}{i}"), String::new()))
                }
            };
            groups.entry(key).or_default().push(p);
        }
        let mut relabel: Vec<(String, String)> = Vec::new();
        for (key, mut group) in groups {
            let matches: Vec<&Entry> = if key.0 == "\u{1}note" {
                live.iter()
                    .filter(|e| {
                        e.id == key.1
                            && e.item.as_ref().is_some_and(|i| i.kind == crate::item::NOTE)
                    })
                    .collect()
            } else {
                live.iter()
                    .filter(|e| login_key(e).as_ref() == Some(&key))
                    .collect()
            };
            if matches.is_empty() {
                // A Retire of a login that is not there has nothing to do.
                let (retires, rest): (Vec<Version>, Vec<Version>) =
                    group.into_iter().partition(|v| is_retire(&v.entry));
                drop.extend(retires.into_iter().map(|v| v.record));
                group = rest;
                if group.is_empty() {
                    continue;
                }
                // New login: accept the newest proposal, drop the rest.
                group.sort_by(|a, b| a.rank().cmp(&b.rank()));
                let chosen = group.last().expect("group is never empty");
                // An edit whose login is gone is kept as a new login.
                let entry = match new_login_key(&chosen.entry) {
                    // A new login: one entry for its site and username, whichever
                    // device takes it in. Dated by the save (never later than
                    // now), so the versions two devices write agree and the
                    // newer save wins. Over a deleted one it is newer than the
                    // deletion; an entry for another login with that id (one
                    // renamed since) is left alone: the save's own id then.
                    Some(k) => {
                        let id = accepted_login_id(&k);
                        if live.iter().any(|e| e.id == id) {
                            accepted(&chosen.record, &chosen.entry, now)
                        } else {
                            let at = chosen.entry.updated_at.min(now);
                            let at = match dead.iter().find(|e| e.id == id) {
                                Some(d) if d.updated_at >= at => now.max(d.updated_at + 1),
                                _ => at,
                            };
                            let born = match chosen.entry.created_at {
                                0 => at,
                                c => c.min(at),
                            };
                            accepted_as(id, born, at, &chosen.entry)
                        }
                    }
                    None => accepted(&chosen.record, &chosen.entry, now),
                };
                self.write(vault, log, &entry, rng)?;
                out.accepted += 1;
                drop.extend(group.into_iter().map(|v| v.record));
                live.push(entry);
                continue;
            }
            let ids: Vec<String> = matches.iter().map(|e| e.id.clone()).collect();
            for p in group {
                // Nothing to change: already the stored password (and, for an
                // edit, username, notes and any second factor it names).
                // A Retire: nothing to do when the login is already retired.
                let retire = is_retire(&p.entry);
                let c = edit_changes(&p.entry);
                // The label it sets, cleaned as one typed here ("" clears it).
                let label = crate::vault::clean_label(&p.entry.label).unwrap_or_default();
                // Whether keeping it would change login `e` (the label aside).
                let title = |e: &Entry| e.item.as_ref().map(|i| i.title.clone());
                let changes = |e: &Entry| {
                    (c.title && title(e) != title(&p.entry))
                        || (c.password && e.password != p.entry.password)
                        || (c.username && e.username != p.entry.username)
                        || (c.notes && e.notes != p.entry.notes)
                        || (c.note_line
                            && crate::vault::with_note_line(&e.notes, &p.entry.note_line)
                                != e.notes)
                        || (c.second_factor && e.second_factor != p.entry.second_factor)
                        || (c.totp && e.totp != p.entry.totp)
                };
                // A label (SPEC.md 6.29) from a locked Edit that changes
                // nothing else is applied at once: it is not a secret and
                // changes nothing the login does, so an agent can label a
                // vault without a review per login.
                if !retire && c.label {
                    if let Some(e) = matches.iter().find(|e| !changes(e)) {
                        if e.label != label {
                            relabel.push((e.id.clone(), label.clone()));
                        }
                        drop.push(p.record);
                        continue;
                    }
                }
                let same = |e: &&Entry| {
                    if retire {
                        return e.retired_at != 0;
                    }
                    !changes(e)
                };
                if matches.iter().any(same) {
                    drop.push(p.record);
                } else {
                    let is_note = note_edit(&p.entry).is_some();
                    out.pending.push(PendingSave {
                        record: p.record,
                        host: p.entry.host,
                        username: p.entry.username,
                        password: p.entry.password,
                        notes: p.entry.notes,
                        second_factor: p.entry.second_factor.filter(|_| c.second_factor),
                        keeps_password: p.entry.edit_of.is_some() && !c.password,
                        changes: c,
                        note_line: if c.note_line {
                            p.entry.note_line
                        } else {
                            String::new()
                        },
                        edit_of: p.entry.edit_of,
                        saved_at: p.entry.updated_at,
                        matches: ids.clone(),
                        retire,
                        item: if is_note { p.entry.item } else { None },
                    });
                }
            }
        }

        for (id, label) in relabel {
            if let Some(e) = live.iter_mut().find(|e| e.id == id) {
                let entry = Entry {
                    label,
                    updated_at: now.max(e.updated_at + 1),
                    ..e.clone()
                };
                self.write(vault, log, &entry, rng)?;
                *e = entry;
            }
        }
        let drop: Vec<String> = drop.into_iter().collect();
        log.retire_all(vault, self, &drop, rng)?;
        live.sort_by(|a, b| (&a.host, &a.username, &a.id).cmp(&(&b.host, &b.username, &b.id)));
        out.pending.sort_by(|a, b| {
            (&a.host, &a.username, a.saved_at, &a.record).cmp(&(
                &b.host,
                &b.username,
                b.saved_at,
                &b.record,
            ))
        });
        let blobs: BTreeSet<String> = live
            .iter()
            .filter_map(|e| e.file.as_ref())
            .map(|f| f.blob.clone())
            .collect();
        out.gone_blobs = dead
            .iter()
            .filter_map(|e| e.file.as_ref())
            .map(|f| f.blob.clone())
            .filter(|b| !blobs.contains(b))
            .collect::<BTreeSet<_>>()
            .into_iter()
            .collect();
        out.blobs = blobs.into_iter().collect();
        out.entries = live;
        Ok(out)
    }

    /// Accept or reject a [`PendingSave`]. Call [`Self::reconcile`] again
    /// afterwards to get the updated entries.
    pub fn resolve(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        record: &str,
        resolution: Resolution,
        now: u64,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        let scan = self.scan(log, None);
        let proposal = scan
            .proposals
            .iter()
            .find(|p| p.record == record)
            .ok_or(Error::NoSuchRecord)?;
        match resolution {
            Resolution::Reject => {}
            // A Retire is not a login of its own: kept as new, it adds nothing.
            Resolution::AddAsNew if is_retire(&proposal.entry) => {}
            Resolution::AddAsNew => {
                self.write(vault, log, &accepted(record, &proposal.entry, now), rng)?;
            }
            Resolution::Update { entry_id } if is_retire(&proposal.entry) => {
                let current = scan
                    .winners
                    .get(&entry_id)
                    .map(|v| &v.entry)
                    .filter(|e| !e.deleted)
                    .ok_or(Error::NoSuchRecord)?;
                // Retired, as the user's Retire does (SPEC.md 6.28): nothing else changes.
                if current.retired_at == 0 {
                    let entry = Entry {
                        retired_at: now,
                        updated_at: now.max(current.updated_at + 1),
                        ..current.clone()
                    };
                    self.write(vault, log, &entry, rng)?;
                }
            }
            Resolution::Update { entry_id } => {
                let current = scan
                    .winners
                    .get(&entry_id)
                    .map(|v| &v.entry)
                    .filter(|e| !e.deleted)
                    .ok_or(Error::NoSuchRecord)?;
                // It sets only what it changes (`edit_changes`): for a locked
                // Add the password, for an Edit the fields it names. The entry
                // keeps the rest, and its id, host, code, login page and
                // quick-tier setting.
                let c = edit_changes(&proposal.entry);
                let mut entry = Entry {
                    password: if c.password {
                        proposal.entry.password.clone()
                    } else {
                        current.password.clone()
                    },
                    username: if c.username {
                        proposal.entry.username.clone()
                    } else {
                        current.username.clone()
                    },
                    notes: if c.notes {
                        proposal.entry.notes.clone()
                    } else if c.note_line {
                        crate::vault::with_note_line(&current.notes, &proposal.entry.note_line)
                    } else {
                        current.notes.clone()
                    },
                    // A code it sets goes in whole, as a new login's does.
                    totp: if c.totp {
                        proposal.entry.totp.clone()
                    } else {
                        current.totp.clone()
                    },
                    second_factor: if c.second_factor {
                        proposal.entry.second_factor.clone()
                    } else {
                        current.second_factor.clone()
                    },
                    // A label it sets goes in cleaned (SPEC.md 6.29).
                    label: if c.label {
                        crate::vault::clean_label(&proposal.entry.label)
                            .unwrap_or_else(|| current.label.clone())
                    } else {
                        current.label.clone()
                    },
                    // A note Edit's title; the note keeps its folder.
                    item: match (&current.item, &proposal.entry.item) {
                        (Some(cur), Some(new)) if c.title => Some(crate::item::Item {
                            title: new.title.clone(),
                            ..cur.clone()
                        }),
                        _ => current.item.clone(),
                    },
                    updated_at: now.max(current.updated_at + 1),
                    ..current.clone()
                };
                // The replaced password goes into the history.
                entry.carry_password_history(current, now);
                self.write(vault, log, &entry, rng)?;
            }
        }
        log.retire_all(vault, self, &[record.to_owned()], rng)?;
        Ok(())
    }
}
