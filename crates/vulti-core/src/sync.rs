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
use crate::sites::{released_site, site_of_login};
use crate::vault::{
    clean_label, with_note_line, Entry, PastPassword, RetireSig, UnlockedVault, VaultPublic,
    PASSWORD_HISTORY,
};
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use zeroize::{Zeroize, Zeroizing};

/// What a record is sealed under (`crate::vault`).
const ENTRY_AAD: &[u8] = b"vulti/entry/v1";

fn record_id(sealed: &[u8]) -> String {
    hex::encode(Sha256::digest(sealed))
}

const BATCH_DST: &[u8] = b"vulti/retire-batch/v3";
/// With more batches than this (and the full ones it needs), the next
/// reconcile signs every retired record again in as few as hold them, and
/// the others go ([`VaultLog::retire_all`]): a batch's signatures are
/// 3.4 KB, a record's id in it 32 bytes, and a log keeps its retirements for
/// good.
pub const MERGE_BATCHES: usize = 32;
/// The most records one batch lists. A batch goes whole with any retirement
/// in it, and a frame of the link holds 1 MiB: this many are 36 KB packed,
/// 75 KB as JSON.
pub const BATCH_IDS: usize = 1024;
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
    /// Whether [`VaultLog::mend`] has looked at it since it was read.
    #[serde(skip)]
    mended: Mended,
}

/// Says nothing about what a log holds, so two logs that differ only in it
/// are equal.
#[derive(Clone, Copy, Debug, Default)]
struct Mended(bool);

impl PartialEq for Mended {
    fn eq(&self, _: &Self) -> bool {
        true
    }
}

impl Eq for Mended {}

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
        // Those of one batch together, so that few parts carry it.
        let mut retired: Vec<(String, String)> = self.retired.into_iter().collect();
        retired.sort_by(|a, b| (&a.1, &a.0).cmp(&(&b.1, &b.0)));
        // What the part holds, and its biggest batch that does not fit a
        // part on its own: a merged batch names every retired record and
        // may be bigger than `max`. That one does not count against the room
        // its retirements have, or each of them would start a part with the
        // whole batch again (2,600 retirements under a 250 KB batch went as
        // 2,600 parts of 250 KB each). A batch that fits counts as usual.
        let (mut size, mut big) = (FRAME, 0);
        let oversized = |m: usize| if FRAME + m > max { m } else { 0 };
        let batches = self.batches;
        let json = |b: &Batch| serde_json::to_string(b).map_or(0, |j| j.len());
        for (id, sig) in retired {
            let n = id.len() + sig.len() + 6;
            let named = sig
                .strip_prefix(IN_BATCH)
                .and_then(|b| batches.get_key_value(b));
            // Each part carries the batches its retirements name, so any
            // part applies on its own.
            let carry = |part: &Delta| named.filter(|(b, _)| !part.batches.contains_key(*b));
            let need = |part: &Delta| carry(part).map_or(0, |(b, batch)| json(batch) + b.len() + 6);
            let fits = |size: usize, big: usize, part: &Delta| {
                let b = need(part);
                size + n + b - big.max(oversized(b)) <= max
            };
            if !fits(size, big, parts.last().expect("never empty")) && size > FRAME {
                parts.push(Delta::default());
                (size, big) = (FRAME, 0);
            }
            let part = parts.last_mut().expect("never empty");
            if let Some((b, batch)) = carry(part) {
                let m = json(batch) + b.len() + 6;
                part.batches.insert(b.clone(), batch.clone());
                size += m;
                big = big.max(oversized(m));
            }
            size += n;
            part.retired.insert(id, sig);
        }
        for record in self.records {
            let n = record.len() + 3;
            if size + n - big > max && size > FRAME {
                parts.push(Delta::default());
                (size, big) = (FRAME, 0);
            }
            size += n;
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

// ---------------------------------------------------------------- sketch
//
// What a device holds, small (docs/APP-PROTOCOL.md "Sketches"). A summary
// lists every record id, 32 bytes each packed: 236 KB for a vault of 4,500
// logins, sent by both sides at the start of every connection, so a link
// that drops before that never syncs. A sketch is a Golomb-coded set of
// short salted hashes of the ids, about 14 bits a record (8 KB for that
// vault). The other side sends every record whose hash is not in it: that
// device lacks it for sure. A record it lacks whose hash happens to be in
// the set (1 in 4,096) is missed this time; the fingerprints, which are of
// the whole log, then still differ, and the next sketch, with another salt,
// finds it.

/// First byte of a sketch.
pub const SKETCH: u8 = 0xb3;
/// Bits of each hash below the Golomb quotient: 1 in 2^12 of the records the
/// other side lacks looks held.
const SKETCH_BITS: u32 = 12;
const SKETCH_DST: &[u8] = b"vulti/sketch/v1";
const FINGERPRINT_DST: &[u8] = b"vulti/log-fingerprint/v1";

/// What a device holds, as [`VaultLog::sketch`] makes it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Sketch {
    salt: [u8; 16],
    fingerprint: [u8; 32],
    /// The items' hashes, one for each, each below `n << SKETCH_BITS`,
    /// sorted (two items may share one).
    hashes: Vec<u64>,
    /// Items hashed (records and retirements): the count of hashes, and so
    /// the range of a hash.
    n: u32,
}

fn sketch_hash(salt: &[u8; 16], tag: u8, id: &str, n: u32) -> u64 {
    let d = Sha256::new()
        .chain_update(SKETCH_DST)
        .chain_update(salt)
        .chain_update([tag])
        .chain_update(id.as_bytes())
        .finalize();
    let h = u64::from_be_bytes(d[..8].try_into().expect("8 bytes"));
    let range = (n as u64) << SKETCH_BITS;
    ((h as u128 * range as u128) >> 64) as u64
}

/// The tags of a sketch's items: a record, and a retirement.
const HELD: u8 = b'r';
const GONE: u8 = b't';

impl Sketch {
    /// The fingerprint of the log it was made from ([`VaultLog::fingerprint`]).
    pub fn fingerprint(&self) -> [u8; 32] {
        self.fingerprint
    }

    /// Whether the log it was made from may hold this item (it surely does
    /// not when false).
    fn may_hold(&self, tag: u8, id: &str) -> bool {
        self.n > 0
            && self
                .hashes
                .binary_search(&sketch_hash(&self.salt, tag, id, self.n))
                .is_ok()
    }

    /// `SKETCH`, the salt (16 bytes), the fingerprint (32), the count of
    /// items (4, big-endian), then a hash for each item, Golomb-Rice coded
    /// in order: each gap from the one before (the first from 0; two items
    /// may share a hash, a gap of 0) as its quotient by 2^12 in
    /// unary (that many 1 bits, then a 0) and its last 12 bits, most
    /// significant bit first, and 0 bits to the end of the last byte.
    pub fn pack(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(53 + self.hashes.len() * 2);
        out.push(SKETCH);
        out.extend_from_slice(&self.salt);
        out.extend_from_slice(&self.fingerprint);
        out.extend_from_slice(&(self.hashes.len() as u32).to_be_bytes());
        let (mut acc, mut used) = (0u8, 0u32);
        let mut bit = |b: bool, out: &mut Vec<u8>| {
            acc = (acc << 1) | b as u8;
            used += 1;
            if used == 8 {
                out.push(acc);
                (acc, used) = (0, 0);
            }
        };
        let mut last = 0u64;
        let mut bits = 0u64;
        for &h in &self.hashes {
            let gap = h - last;
            last = h;
            for _ in 0..(gap >> SKETCH_BITS) {
                bit(true, &mut out);
            }
            bit(false, &mut out);
            for i in (0..SKETCH_BITS).rev() {
                bit((gap >> i) & 1 == 1, &mut out);
            }
            bits += (gap >> SKETCH_BITS) + 1 + SKETCH_BITS as u64;
        }
        for _ in 0..(8 - bits % 8) % 8 {
            bit(false, &mut out);
        }
        out
    }

    pub fn unpack(packed: &[u8]) -> Result<Self> {
        let mut p = Packed(packed);
        if p.take(1)? != [SKETCH] {
            return Err(Error::Malformed);
        }
        let salt: [u8; 16] = p.take(16)?.try_into().map_err(|_| Error::Malformed)?;
        let fingerprint: [u8; 32] = p.take(32)?.try_into().map_err(|_| Error::Malformed)?;
        let n = p.len()? as u32;
        let data = p.0;
        // Every hash takes at least 13 bits: a count beyond that is malformed.
        if (n as u64) * (SKETCH_BITS as u64 + 1) > data.len() as u64 * 8 {
            return Err(Error::Malformed);
        }
        let range = (n as u64) << SKETCH_BITS;
        let mut at = 0usize;
        let mut bit = || -> Result<bool> {
            let byte = *data.get(at / 8).ok_or(Error::Malformed)?;
            let b = (byte >> (7 - at % 8)) & 1 == 1;
            at += 1;
            Ok(b)
        };
        let mut hashes = Vec::with_capacity(n as usize);
        let mut last = 0u64;
        for _ in 0..n {
            let mut q = 0u64;
            while bit()? {
                q += 1;
                if q > range >> SKETCH_BITS {
                    return Err(Error::Malformed);
                }
            }
            let mut r = 0u64;
            for _ in 0..SKETCH_BITS {
                r = (r << 1) | bit()? as u64;
            }
            let h = last + (q << SKETCH_BITS | r);
            // Sorted, in range.
            if h >= range {
                return Err(Error::Malformed);
            }
            hashes.push(h);
            last = h;
        }
        // Only the padding of the last byte may follow, as 0 bits.
        if data.len() != at.div_ceil(8)
            || (!at.is_multiple_of(8) && data[at / 8] & (0xff >> (at % 8)) != 0)
        {
            return Err(Error::Malformed);
        }
        Ok(Sketch {
            salt,
            fingerprint,
            hashes,
            n,
        })
    }
}

impl VaultLog {
    /// The whole log in 32 bytes: two copies that hold the same records and
    /// retirements give the same one, any difference another.
    pub fn fingerprint(&self) -> [u8; 32] {
        let mut h = Sha256::new().chain_update(FINGERPRINT_DST);
        for id in self.records.keys() {
            h.update([HELD]);
            h.update(id.as_bytes());
        }
        for id in self.retired.keys() {
            h.update([GONE]);
            h.update(id.as_bytes());
        }
        h.finalize().into()
    }

    /// What this copy holds, in about 14 bits a record, under `salt`
    /// (random, a new one for each sketch).
    pub fn sketch(&self, salt: [u8; 16]) -> Sketch {
        let n = (self.records.len() + self.retired.len()) as u32;
        let mut hashes: Vec<u64> = self
            .records
            .keys()
            .map(|id| sketch_hash(&salt, HELD, id, n))
            .chain(
                self.retired
                    .keys()
                    .map(|id| sketch_hash(&salt, GONE, id, n)),
            )
            .collect();
        // Two items may hash the same: both stay, so the count is the range's.
        hashes.sort_unstable();
        Sketch {
            salt,
            fingerprint: self.fingerprint(),
            hashes,
            n,
        }
    }

    /// What the device whose sketch this is surely lacks: as
    /// [`VaultLog::delta_for`], each record and retirement it does not seem
    /// to hold (a record it retired it does not lack).
    pub fn delta_for_sketch(&self, theirs: &Sketch) -> Delta {
        self.delta_where(
            |id| theirs.may_hold(HELD, id) || theirs.may_hold(GONE, id),
            |id| theirs.may_hold(GONE, id),
        )
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Applied {
    pub records_added: usize,
    pub records_retired: usize,
}

/// A login saved by a single locked device that would change an existing
/// entry. Nothing happens to the vault until it is resolved.
#[derive(Clone, PartialEq, Eq)]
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
    /// An agent's rotation's new password ([`Entry::agent_change`]): the
    /// site may still have the old one.
    pub agent_change: bool,
}

/// Never what it would set: a password, notes or an item.
impl std::fmt::Debug for PendingSave {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PendingSave")
            .field("record", &self.record)
            .field("changes", &self.changes)
            .field("saved_at", &self.saved_at)
            .field("matches", &self.matches)
            .field("retire", &self.retire)
            .field("agent_change", &self.agent_change)
            .finish_non_exhaustive()
    }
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
#[derive(Clone, Default, PartialEq, Eq)]
pub struct Reconciled {
    /// Every live entry, newest version, sorted by host then username.
    pub entries: Vec<Entry>,
    /// When each deleted entry was deleted (its marker's `updated_at`), by
    /// entry id: a deletion is a change a device can be missing too.
    pub deleted: BTreeMap<String, u64>,
    /// Locked saves waiting for the user to accept or reject.
    pub pending: Vec<PendingSave>,
    /// Locked saves for a new site and username that became entries now.
    pub accepted: usize,
    /// Records dropped: undecryptable, forged, or locked saves that are not
    /// a valid login (for example an attempted delete). Not one an unlocked
    /// session wrote that this version cannot read: it stays in the log.
    pub dropped: usize,
    /// Blob ids of the files of live entries: what this device should hold.
    pub blobs: Vec<String>,
    /// Blob ids of deleted files that no live entry uses: safe to remove
    /// from this device.
    pub gone_blobs: Vec<String>,
}

/// The ids of the entries, nothing that is in them.
impl std::fmt::Debug for Reconciled {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let ids: Vec<&str> = self.entries.iter().map(|e| e.id.as_str()).collect();
        f.debug_struct("Reconciled")
            .field("entries", &ids)
            .field("pending", &self.pending)
            .field("accepted", &self.accepted)
            .field("dropped", &self.dropped)
            .field("blobs", &self.blobs)
            .field("gone_blobs", &self.gone_blobs)
            .finish_non_exhaustive()
    }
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
        self.delta_where(
            |id| theirs.records.contains(id) || theirs.retired.contains(id),
            |id| theirs.retired.contains(id),
        )
    }

    /// The records the other device does not have (`has_record`: holds or
    /// retired it) and the retirements it does not have, with their batches.
    fn delta_where(
        &self,
        has_record: impl Fn(&str) -> bool,
        has_retired: impl Fn(&str) -> bool,
    ) -> Delta {
        let retired: BTreeMap<String, String> = self
            .retired
            .iter()
            .filter(|(id, _)| !has_retired(id))
            .map(|(id, sig)| (id.clone(), sig.clone()))
            .collect();
        // Each batch once: one can be named by every retirement there is.
        let named: BTreeSet<&str> = retired
            .values()
            .filter_map(|sig| sig.strip_prefix(IN_BATCH))
            .collect();
        Delta {
            batches: named
                .into_iter()
                .filter_map(|b| self.batches.get_key_value(b))
                .map(|(b, batch)| (b.clone(), batch.clone()))
                .collect(),
            records: self
                .records
                .iter()
                .filter(|(id, _)| !has_record(id))
                .map(|(_, blob)| blob.clone())
                .collect(),
            retired,
        }
    }

    /// Merge what another device sent. Retirements are only honoured if they
    /// carry a valid signature from an unlocked session of this vault; one
    /// bad signature or record rejects the whole delta and changes nothing.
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
        let blobs = delta
            .records
            .iter()
            .map(|b| hex::decode(b).map_err(|_| Error::Malformed))
            .collect::<Result<Vec<_>>>()?;
        // Nothing fails from here on.
        for (b, batch) in &delta.batches {
            self.batches
                .entry(b.clone())
                .or_insert_with(|| batch.clone());
        }
        // A batch that also lists records retired here under a smaller one
        // (the sender merged its batches): they go under it, so the smaller
        // ones can go. The bigger batch wins, then the greater id, so two
        // devices settle on the same one; but one over the most a batch
        // should list (an older app makes them) only over none or another.
        for (b, batch) in &delta.batches {
            for id in &batch.ids {
                let Some(now) = self.retired.get(id).and_then(|v| v.strip_prefix(IN_BATCH)) else {
                    continue;
                };
                if now == b {
                    continue;
                }
                let smaller = match self.batches.get(now) {
                    Some(held) if batch.ids.len() > BATCH_IDS && held.ids.len() <= BATCH_IDS => {
                        false
                    }
                    Some(held) => (held.ids.len(), now) < (batch.ids.len(), b.as_str()),
                    None => true,
                };
                if smaller {
                    self.retired.insert(id.clone(), format!("{IN_BATCH}{b}"));
                }
            }
        }
        let mut applied = Applied::default();
        for (id, sig) in &delta.retired {
            // One known here stays under the batch it has: what should move
            // to a bigger one did, above.
            let held = self.retired.get(id).and_then(|v| v.strip_prefix(IN_BATCH));
            if !held.is_some_and(|b| self.batches.contains_key(b)) {
                self.retired.insert(id.clone(), sig.clone());
            }
            if self.records.remove(id).is_some() {
                applied.records_retired += 1;
            }
        }
        for blob in &blobs {
            let id = record_id(blob);
            if !self.records.contains_key(&id) && self.add(blob) {
                applied.records_added += 1;
            }
        }
        if !delta.batches.is_empty() {
            self.drop_unnamed_batches();
        }
        Ok(applied)
    }

    /// Put right what cannot be so in a log no one damaged. The log is read
    /// from a file, and what is wrong in it must not reach the other devices:
    /// a reconcile signs away every record that does not open, by its name.
    /// Once for each time a log is read: everything added later is checked
    /// as it comes.
    ///
    /// A record is named by its hash. One that does not match its name goes
    /// from that name, which another device then sends again whole, and is
    /// filed under its own.
    ///
    /// A retirement whose signed batch is not here, does not list it or does
    /// not verify is no retirement: another device refuses it, and all that
    /// comes with it. It goes, and if the record was retired after all, that
    /// comes back with its proof.
    fn mend(&mut self, vault: &VaultPublic) {
        if std::mem::replace(&mut self.mended.0, true) {
            return;
        }
        let misnamed: Vec<String> = self
            .records
            .iter()
            .filter(|(id, blob)| hex::decode(blob).map_or(true, |b| record_id(&b) != **id))
            .map(|(id, _)| id.clone())
            .collect();
        for id in misnamed {
            let blob = self.records.remove(&id).and_then(|b| hex::decode(b).ok());
            if let Some(blob) = blob {
                self.add(&blob);
            }
        }
        let proven: BTreeSet<String> = self.proven_retired(vault).into_iter().collect();
        if proven.len() < self.retired.len() {
            self.retired.retain(|id, _| proven.contains(id));
        }
        self.records.retain(|id, _| !proven.contains(id));
        self.drop_unnamed_batches();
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
    /// all, or one for each [`BATCH_IDS`] of them, in the order of the ids.
    /// With more than [`MERGE_BATCHES`] batches held beyond the full ones,
    /// they are for every retired record, `ids` or none with them, and the
    /// batches they replace go: the log of a vault in use for years is then
    /// its records and a few signatures, not one for every save.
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
        let merge = self.batches.len() > MERGE_BATCHES + self.retired.len() / BATCH_IDS;
        if ids.is_empty() && !merge {
            return Ok(());
        }
        let mut sorted: Vec<String> = ids.to_vec();
        if merge {
            sorted.extend(self.proven_retired(vault));
        }
        sorted.sort();
        sorted.dedup();
        for ids in sorted.chunks(BATCH_IDS) {
            let RetireSig(ec, pq) = unlocked.sign_retirement(&Batch::message(ids), rng)?;
            let batch = Batch {
                ids: ids.to_vec(),
                ec: hex::encode(ec.to_der().as_bytes()),
                pq: hex::encode(pq.as_slice()),
            };
            let b = batch.id();
            for id in ids {
                self.records.remove(id);
                self.retired.insert(id.clone(), format!("{IN_BATCH}{b}"));
            }
            self.batches.insert(b, batch);
        }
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

/// Wiped when dropped: a version that lost, a save that was taken in. What
/// goes on (into the vault, or to the user) is taken out first.
impl Drop for Version {
    fn drop(&mut self) {
        wipe(&mut self.entry);
    }
}

/// Entries that are read here and go no further, wiped when dropped.
#[derive(Default)]
struct Passing(Vec<Entry>);

impl Drop for Passing {
    fn drop(&mut self) {
        self.0.iter_mut().for_each(wipe);
    }
}

/// Empties what is secret in `e`, over its bytes.
fn wipe(e: &mut Entry) {
    e.password.zeroize();
    e.notes.zeroize();
    e.note_line.zeroize();
    for p in &mut e.password_history {
        p.password.zeroize();
    }
    if let Some(t) = &mut e.totp {
        t.secret.zeroize();
    }
    if let Some(i) = &mut e.item {
        i.fields.values_mut().for_each(Zeroize::zeroize);
    }
    if let Some(f) = &mut e.file {
        f.key.zeroize();
    }
    // A passkey wipes its key itself.
    e.passkey = None;
}

impl Version {
    /// Newest wins; the record id breaks ties so every device agrees.
    fn rank(&self) -> (u64, &str) {
        (self.entry.updated_at, &self.record)
    }
}

/// The date of a version written `now` over one dated `than`: always later,
/// or the last there is. A clock gone wrong, or a damaged record, can date
/// one near the end of the range, and no device's clock can say which it
/// was, so the order of versions never depends on what time a device thinks
/// it is: only "later than what it replaces" does.
fn later(now: u64, than: u64) -> u64 {
    now.max(than.saturating_add(1))
}

/// The deletion marker of `e`: its id, its dates and, of a file, which blob
/// every device is to drop. It stays in the log for ever, so it holds
/// nothing else of what was deleted.
fn marker(e: &Entry) -> Entry {
    let file = e.file.as_ref().map(|f| crate::blob::FileRef {
        blob: f.blob.clone(),
        label: String::new(),
        name: String::new(),
        mime: String::new(),
        size: 0,
        key: String::new(),
        folder: String::new(),
    });
    Entry {
        id: e.id.clone(),
        created_at: e.created_at,
        updated_at: e.updated_at,
        deleted: true,
        file,
        ..Entry::default()
    }
}

/// Site + username, the identity of a login as a user sees it. `None` for
/// entries that are not for a website (pure notes), and for a passkey's own
/// entry: a locked save of a password is never a change to it.
fn login_key(entry: &Entry) -> Option<(String, String)> {
    if entry.passkey.is_some() {
        return None;
    }
    site_of_login(&entry.host).map(|host| (host, entry.username.clone()))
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
    let label = !clean_label(&e.label).unwrap_or_default().is_empty();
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
    site_of_login(&entry.host).map(|host| (host, username))
}

/// The site a locked Edit names, if it is one as a released version reads
/// it, whole (`okta.com`, not `acme.okta.com`): the Edit can then be for a
/// login on another host of it ([`UnlockedVault::reconcile`]). The Edit that
/// a fold makes has the copy's host as it is stored, `okta.com..` too.
pub fn names_released_site(edit: &Entry) -> Option<String> {
    if edit.edit_of.is_none() || edit.item.is_some() {
        return None;
    }
    let site = released_site(&edit.host)?;
    (site == edit.host || site_of_login(&edit.host).as_ref() == Some(&site)).then_some(site)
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
/// locked device cannot write history ([`accepted_together`] adds what other
/// saves for it held), and its login page is kept only when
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
        // Alternate sites are set unlocked only: a locked save names none.
        alt_hosts: Vec::new(),
        agent_change: false,
        // Cleaned, as one an Edit sets is (SPEC.md 6.29).
        label: clean_label(&proposal.label).unwrap_or_default(),
        // A locked device's piece of a code (from its quick store) is not
        // the code: a new login gets none.
        totp: proposal.totp.clone().filter(|t| t.piece == 0),
        ..proposal.clone()
    }
}

/// A new login from the locked saves for it, the oldest first: the newest
/// one, with what an older one set that no later one did, and the other
/// passwords in its history. Locked, each device knows only its own copy,
/// so the newest save alone can lack what another holds (a 2FA code, a
/// password it did not change), and it says itself when it was made.
fn accepted_together(id: String, saves: &[Version], now: u64) -> Entry {
    let newest = saves.last().expect("a save");
    let at = newest.entry.updated_at.min(now);
    let mut one = accepted_as(id, at, at, &newest.entry);
    let last = |sets: &dyn Fn(&Entry, bool, Changes) -> bool| {
        let sets = |v: &Version| sets(&v.entry, v.entry.edit_of.is_none(), edit_changes(&v.entry));
        saves.iter().rposition(sets)
    };
    let passwords: Vec<&Version> = saves
        .iter()
        .rev()
        .filter(|v| edit_changes(&v.entry).password && !v.entry.password.is_empty())
        .collect();
    if let Some(v) = passwords.first() {
        one.password = v.entry.password.clone();
    }
    for v in &passwords {
        let known = |p: &PastPassword| p.password == v.entry.password;
        if v.entry.password != one.password && !one.password_history.iter().any(known) {
            one.password_history.push(PastPassword {
                password: v.entry.password.clone(),
                replaced_at: v.entry.updated_at.min(now),
            });
        }
    }
    one.password_history.truncate(PASSWORD_HISTORY);
    if let Some(i) = last(&|_, _, c| c.username) {
        one.username = saves[i].entry.username.clone();
    }
    let notes = last(&|e, add, c| c.notes || (add && !e.notes.is_empty()));
    if let Some(i) = notes {
        one.notes = saves[i].entry.notes.clone();
    }
    for v in &saves[notes.map_or(0, |i| i + 1)..] {
        let line = v.entry.note_line.trim();
        if edit_changes(&v.entry).note_line && !one.notes.lines().any(|l| l.trim() == line) {
            one.notes = with_note_line(&one.notes, line);
        }
    }
    let whole = |e: &Entry| e.totp.as_ref().is_some_and(|t| t.piece == 0);
    if let Some(i) = last(&|e, add, c| whole(e) && (add || c.totp)) {
        one.totp = saves[i].entry.totp.clone();
    }
    if let Some(i) = last(&|e, add, c| e.second_factor.is_some() && (add || c.second_factor)) {
        one.second_factor = saves[i].entry.second_factor.clone();
    }
    if let Some(i) = last(&|e, add, c| !e.label.is_empty() && (add || c.label)) {
        one.label = clean_label(&saves[i].entry.label).unwrap_or_default();
    }
    if one.login_url.is_none() {
        let pages = saves.iter().rev();
        one.login_url = pages
            .filter_map(|v| crate::login_page::of_proposal(&v.entry))
            .next();
    }
    one
}

/// The id of the locked Edit that the early copy `copy` leaves when its
/// version dated `at` is folded into its login.
fn fold_edit_id(copy: &str, at: u64) -> String {
    accepted_id(&format!("fold:{copy}:{at}"))
}

/// The site and username `entry` is a login for, as released versions read
/// them.
fn released_key(entry: &Entry) -> Option<(String, String)> {
    (entry.passkey.is_none())
        .then(|| released_site(&entry.host))?
        .map(|site| (site, entry.username.clone()))
}

/// Whether released versions take `entry` for the early copy of a login: they
/// delete it as soon as any other login for its site and username is there,
/// whatever its dates and password.
fn released_copy(entry: &Entry) -> bool {
    released_key(entry).is_some_and(|k| accepted_login_id(&k) == entry.id)
}

/// Which of several entries for one login stays when they become one: the
/// least. Two devices that each see two entries must delete the same one: if
/// one deletes the first for the second and the other the second for the
/// first, both are gone everywhere once they sync. So this is the order of
/// the released versions, and cannot change: their early copy never stays
/// ([`released_copy`]), and of the others the one added first does.
fn stays(entry: &Entry) -> (bool, u64, &str) {
    (released_copy(entry), entry.created_at, &entry.id)
}

/// What `one`, made of `logins` ([`crate::merge::combine`]), lacks and one
/// of them has: the newest that has it. They were added apart, so a login
/// without a 2FA code has not removed the other's; it never knew of it.
fn filled_in(mut one: Entry, logins: &[Entry]) -> Entry {
    let mut newest: Vec<&Entry> = logins.iter().collect();
    newest.sort_by(|a, b| (b.updated_at, &b.id).cmp(&(a.updated_at, &a.id)));
    for e in newest {
        if one.totp.is_none() {
            one.totp = e.totp.clone();
        }
        if one.second_factor.is_none() {
            one.second_factor = e.second_factor.clone();
        }
        if one.login_url.is_none() {
            one.login_url = e.login_url.clone();
        }
        if one.label.is_empty() {
            one.label = e.label.clone();
        }
    }
    one
}

/// `login` with the earlier passwords of `copy` it does not know, as far as
/// there is room: its own never make place for them. `None` if there are
/// none, or no later version can be.
fn with_past_of(login: &Entry, copy: &Entry) -> Option<Entry> {
    let mut one = login.clone();
    for p in &copy.password_history {
        let known = p.password == login.password
            || p.password == copy.password
            || one
                .password_history
                .iter()
                .any(|q| q.password == p.password);
        if !known && one.password_history.len() < PASSWORD_HISTORY {
            one.password_history.push(p.clone());
        }
    }
    if one.password_history.len() == login.password_history.len() || login.updated_at == u64::MAX {
        return None;
    }
    one.password_history
        .sort_by_key(|p| std::cmp::Reverse(p.replaced_at));
    one.updated_at += 1;
    Some(one)
}

/// Whether `logins` have no more than one 2FA code between them.
fn one_code<'a>(logins: impl Iterator<Item = &'a Entry>) -> bool {
    let codes: BTreeSet<&str> = logins
        .filter_map(|e| e.totp.as_ref())
        .map(|t| t.secret.as_str())
        .collect();
    codes.len() <= 1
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
    /// The versions of each entry that did not win (they are still retired),
    /// by entry id: merged field by field with the winner.
    rivals: BTreeMap<String, Passing>,
}

impl UnlockedVault {
    /// Read every record: the winners, the proposals, what to retire, and
    /// each entry's losing versions (`rivals`).
    fn scan(&self, log: &VaultLog) -> Scan {
        let mut scan = Scan {
            winners: BTreeMap::new(),
            proposals: Vec::new(),
            drop: Vec::new(),
            invalid: 0,
            rivals: BTreeMap::new(),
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
                // An unlocked session wrote it, and this version cannot read
                // it: a later one can. Not shown, and not this one's to drop.
                Err(_) if hex::decode(blob).is_ok_and(|b| self.wrote(&b)) => continue,
                _ => {
                    scan.invalid += 1;
                    scan.drop.push(record.clone());
                    continue;
                }
            };
            match scan.winners.get(&v.entry.id) {
                Some(current) if current.rank() >= v.rank() => {
                    let mut v = v;
                    scan.drop.push(std::mem::take(&mut v.record));
                    let rivals = scan.rivals.entry(v.entry.id.clone()).or_default();
                    rivals.0.push(std::mem::take(&mut v.entry));
                }
                _ => {
                    if let Some(mut old) = scan.winners.insert(v.entry.id.clone(), v) {
                        scan.drop.push(std::mem::take(&mut old.record));
                        let rivals = scan.rivals.entry(old.entry.id.clone()).or_default();
                        rivals.0.push(std::mem::take(&mut old.entry));
                    }
                }
            }
        }
        self.trim_opened(&live);
        scan
    }

    /// Whether an unlocked session of this vault wrote the record `sealed`,
    /// whatever is in it.
    fn wrote(&self, sealed: &[u8]) -> bool {
        self.open_authored(sealed, ENTRY_AAD).is_ok()
    }

    /// Seal and add `entry`: what was written, with its change times.
    fn write(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        entry: &Entry,
        rng: &mut impl CryptoRng,
    ) -> Result<Entry> {
        let stamped = self.stamped(entry);
        self.write_exact(vault, log, &stamped, rng)?;
        Ok(stamped)
    }

    /// [`Self::write`] with the change times as given; the record's id. The
    /// session has read it then: the next save of the entry is stamped
    /// against it, not against one of the versions it was merged from.
    fn write_exact(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        entry: &Entry,
        rng: &mut impl CryptoRng,
    ) -> Result<String> {
        let sealed = self.seal_exact(vault, entry, rng)?;
        log.add(&sealed);
        // Opened now instead of at the next read of the log, as any record.
        wipe(&mut self.open_record_cached(&sealed)?.0);
        Ok(record_id(&sealed))
    }

    /// A login taken in from a locked save before the login that save was
    /// for had reached this device ("how did I end up with two entries?"):
    /// a locked Edit, or a locked Add, came first (a sync cut part way, or
    /// passed on by a device that had only the save), found no login, and
    /// became one of its own ([`accepted_login_id`]); then the login itself
    /// came, under its own id. Two entries for one site and username, one of
    /// them that early copy: the copy goes, and what it holds that the login
    /// does not becomes a locked edit of the login, which waits for the user
    /// as it would have had it come in order. A login never changes here
    /// without the user's say.
    ///
    /// The login was there before the save that was meant for it. One made
    /// later is another login, which the user may have chosen to keep beside
    /// the first ([`Resolution::AddAsNew`]): both stay.
    fn fold_early_logins(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        live: &mut Vec<Entry>,
        deleted: &mut BTreeMap<String, u64>,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        let mut by_key: BTreeMap<(String, String), Vec<usize>> = BTreeMap::new();
        for (i, e) in live.iter().enumerate() {
            if e.item.is_some() || e.file.is_some() {
                continue;
            }
            if let Some(k) = login_key(e) {
                by_key.entry(k).or_default().push(i);
            }
        }
        let mut gone: Vec<usize> = Vec::new();
        for (key, ids) in by_key {
            if ids.len() < 2 {
                continue;
            }
            // The copy a released version sees, if there is one; else this
            // version's own.
            let early_id = accepted_login_id(&key);
            let released = ids.iter().find(|&&i| released_copy(&live[i]));
            let own = || ids.iter().find(|&&i| live[i].id == early_id);
            let Some(&early) = released.or_else(own) else {
                continue;
            };
            // The login it was for: the newest of the others (then the lowest id).
            // Only one a released version takes for the same login: it would
            // take the Edit made of the copy in as a new login again.
            let site = released_site(&live[early].host);
            let others = ids.iter().filter(|&&i| i != early);
            let Some(&login) = others
                .filter(|&&i| released_site(&live[i].host) == site)
                .max_by(|&&a, &&b| {
                    (live[a].updated_at, std::cmp::Reverse(&live[a].id))
                        .cmp(&(live[b].updated_at, std::cmp::Reverse(&live[b].id)))
                })
            else {
                continue;
            };
            let (copy, to) = (&live[early], &live[login]);
            if to.created_at > copy.created_at || stays(to) > stays(copy) {
                continue;
            }
            if copy.updated_at == u64::MAX {
                // Nothing can be later than it, not its deletion either.
                continue;
            }
            // Only what it holds: what is empty was never set, as far as it
            // says, and a label would be cleared with no review.
            let mut changes: Vec<String> = Vec::new();
            if copy.password != to.password && !copy.password.is_empty() {
                changes.push("password".into());
            }
            if copy.notes != to.notes && !copy.notes.is_empty() {
                changes.push("notes".into());
            }
            if copy.totp != to.totp && copy.totp.as_ref().is_some_and(|t| t.piece == 0) {
                changes.push("totp".into());
            }
            if copy.second_factor != to.second_factor && copy.second_factor.is_some() {
                changes.push("second_factor".into());
            }
            if copy.label != to.label && !copy.label.is_empty() {
                changes.push("label".into());
            }
            if !changes.is_empty() {
                let edit = Entry {
                    id: fold_edit_id(&copy.id, copy.updated_at),
                    edit_of: Some(to.username.clone()),
                    keeps_password: !changes.iter().any(|c| c == "password"),
                    changes,
                    password_history: Vec::new(),
                    ..copy.clone()
                };
                log.add(&vault.seal_entry(&edit, rng)?);
            }
            // Dated by the copy, not by when it is read: a change to
            // the copy made on another device meanwhile is newer than its
            // deletion, and folds in turn instead of being lost.
            let tombstone = Entry {
                updated_at: copy.updated_at + 1,
                ..marker(copy)
            };
            // Its earlier passwords go to the login, where there is room:
            // the change that waits for review names only the last.
            if let Some(entry) = with_past_of(to, copy) {
                self.write_exact(vault, log, &entry, rng)?;
                live[login] = entry;
            }
            self.write(vault, log, &tombstone, rng)?;
            deleted.insert(tombstone.id, tombstone.updated_at);
            gone.push(early);
        }
        gone.sort_unstable();
        for i in gone.into_iter().rev() {
            live.remove(i);
        }
        Ok(())
    }

    /// The locked Edits that name a site as a released version reads it
    /// (`okta.com` for the login on `acme.okta.com`), taken out of `groups`
    /// and put under the login that version means: with none on the site
    /// itself, the newest it would match. Taken in as a new login on
    /// `okta.com` instead, that version would fold it back into an Edit at
    /// its next unlock, this one would take it in again, and so on for good.
    fn edits_of_released_sites(
        &self,
        groups: &mut BTreeMap<(String, String), Vec<Version>>,
        by_login: &BTreeMap<(String, String), Vec<usize>>,
        live: &[Entry],
    ) -> Vec<((String, String), Vec<Version>)> {
        /// By site as a released version reads it, and username.
        type ByReleased<'a, T> = BTreeMap<(String, &'a str), T>;
        type Login = (String, String);
        let mut by_released: Option<ByReleased<&Login>> = None;
        let mut out = Vec::new();
        for (key, group) in groups.iter_mut() {
            let names_site = |v: &Version| names_released_site(&v.entry).is_some();
            if by_login.contains_key(key) || !group.iter().any(names_site) {
                continue;
            }
            let logins = by_released.get_or_insert_with(|| {
                let mut newest: ByReleased<(&Entry, &Login)> = BTreeMap::new();
                for (k, at) in by_login {
                    for e in at.iter().map(|&i| &live[i]) {
                        let Some(site) = released_site(&e.host) else {
                            continue;
                        };
                        let to = newest.entry((site, &e.username)).or_insert((e, k));
                        if (e.updated_at, &e.id) > (to.0.updated_at, &to.0.id) {
                            *to = (e, k);
                        }
                    }
                }
                newest.into_iter().map(|(s, (_, k))| (s, k)).collect()
            });
            let (edits, rest) = std::mem::take(group).into_iter().partition(names_site);
            *group = rest;
            for v in edits {
                let site = names_released_site(&v.entry).unwrap_or_default();
                match logins.get(&(site, key.1.as_str())) {
                    Some(login) => out.push(((*login).clone(), vec![v])),
                    None => group.push(v),
                }
            }
        }
        groups.retain(|_, g| !g.is_empty());
        out
    }

    /// Read the whole vault and tidy the log. Run after every full unlock,
    /// after syncing, and after every save, delete or [`Self::resolve`].
    ///
    /// * Authenticated records: the newest version of each entry wins, older
    ///   ones are retired. Deletion markers are kept, so a delete still
    ///   beats an older edit arriving later from a device that was offline;
    ///   one that holds anything of what was deleted is written again
    ///   without it, dated one second later.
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
        self.reconcile_with(vault, log, now, rng, merge, false)
    }

    /// [`Self::reconcile`] for a vault whose entries are copies of
    /// another's (the decoy vault, as the real one writes it): the newest
    /// copy of an entry wins whole. Merged like edits, a password that the
    /// real vault replaced would go into the copy's history. The app's own
    /// records merge as ever.
    pub fn reconcile_copies(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        now: u64,
        rng: &mut impl CryptoRng,
    ) -> Result<Reconciled> {
        self.reconcile_with(vault, log, now, rng, None, true)
    }

    fn reconcile_with(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        now: u64,
        rng: &mut impl CryptoRng,
        merge: Option<&Merge>,
        copies: bool,
    ) -> Result<Reconciled> {
        log.mend(vault);
        let Scan {
            mut winners,
            proposals,
            mut drop,
            invalid,
            rivals,
        } = self.scan(log);
        let custom = merge.and_then(|m| rivals.get(m.id).map(|r| (m, r)));
        if let Some((m, rivals)) = custom {
            if let Some(newest) = winners.get_mut(m.id) {
                if let Some(merged) = (m.merge)(&newest.entry, &rivals.0) {
                    let entry = Entry {
                        id: m.id.to_owned(),
                        updated_at: later(now, newest.entry.updated_at),
                        ..merged
                    };
                    let stamped = Zeroizing::new(self.stamped(&entry));
                    let record = self.write_exact(vault, log, &stamped, rng)?;
                    drop.push(std::mem::replace(&mut newest.record, record));
                    newest.entry = entry;
                }
            }
        }
        // Versions of one entry written apart merge field by field
        // (crate::merge): an edit on one device and another's edit of
        // another field both stay.
        for (id, others) in &rivals {
            if merge.is_some_and(|m| m.id == id) || (copies && !crate::merge::is_app_record(id)) {
                continue;
            }
            let Some(newest) = winners.get_mut(id) else {
                continue;
            };
            // What is older than a deletion went with it, whatever is newer
            // than both.
            let deleted = others.0.iter().filter(|e| e.deleted);
            let deleted = deleted.map(|e| e.updated_at).max();
            let after = others.0.iter();
            let after = after.filter(|e| deleted.is_none_or(|at| e.updated_at > at));
            let after = Passing(after.cloned().collect());
            if let Some(merged) = crate::merge::merge_versions(&newest.entry, &after.0) {
                // Dated by the versions, not by when it is read: every
                // device that merges them writes the same entry.
                let entry = Entry {
                    updated_at: crate::merge::after(newest.entry.updated_at),
                    ..merged
                };
                let record = self.write_exact(vault, log, &entry, rng)?;
                drop.push(std::mem::replace(&mut newest.record, record));
                wipe(&mut newest.entry);
                newest.entry = entry;
            }
        }
        // A marker that holds more than a marker needs (the apps' own keep
        // a login's code and passkey) is written again without it. (One
        // dated at the end of time cannot be.)
        for v in winners.values_mut() {
            if !v.entry.deleted || v.entry.updated_at == u64::MAX {
                continue;
            }
            let mut bare = marker(&v.entry);
            if bare != v.entry {
                bare.updated_at += 1;
                let record = self.write_exact(vault, log, &bare, rng)?;
                drop.push(std::mem::replace(&mut v.record, record));
                wipe(&mut v.entry);
                v.entry = bare;
            }
        }
        let mut out = Reconciled {
            dropped: invalid,
            ..Default::default()
        };
        let (dead, mut live): (Vec<Entry>, Vec<Entry>) = winners
            .into_values()
            .map(|mut v| std::mem::take(&mut v.entry))
            .partition(|e| e.deleted);
        out.deleted = dead.iter().map(|e| (e.id.clone(), e.updated_at)).collect();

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
        // When the logins whose deletion is read here for the first time were
        // deleted: the marker does not say which login it was, the version
        // it beat does.
        let mut deletions: BTreeMap<(String, String), Vec<&Entry>> = BTreeMap::new();
        for e in &dead {
            let beaten = || rivals.get(&e.id).into_iter().flat_map(|r| &r.0);
            // A guess: a deletion one second after the version it beat is a
            // fold's or a join's, and the login went on as another entry.
            // The marker does not say so. The guess is wrong whenever the
            // user deletes on a device whose clock is behind the login's
            // last change, by however much: the apps date a deletion
            // max(now, updated_at + 1). Then a change that waited for the
            // login is taken for one of a login that went on, and the
            // deleted login comes back on every device with the password
            // that waited. Released versions do that whatever the clock
            // says. A field on the marker naming the entry it was joined
            // into would end the guess (test `known_limitation_...`).
            let last = beaten().filter(|b| !b.deleted).map(|b| b.updated_at).max();
            if last.is_some_and(|at| e.updated_at == later(0, at)) {
                continue;
            }
            for beaten in beaten() {
                if let Some(k) = login_key(beaten).filter(|_| !beaten.deleted) {
                    deletions.entry(k).or_default().push(e);
                }
            }
        }
        // Unless a released version, which reads the logins of a shared host
        // as one site's, may have deleted it for another of them (it folds
        // or joins the two): then nobody deleted it, and the Edit can be all
        // that is left of its password.
        let one_site: BTreeSet<(String, String)> = live.iter().filter_map(released_key).collect();
        deletions.retain(|(host, user), _| {
            released_site(host).is_none_or(|s| !one_site.contains(&(s, user.clone())))
        });
        // The live entries by login and by id, kept with `live` as saves are
        // taken in: a locked device can leave any number of saves.
        let mut by_login: BTreeMap<(String, String), Vec<usize>> = BTreeMap::new();
        for (i, e) in live.iter().enumerate() {
            if let Some(k) = login_key(e) {
                by_login.entry(k).or_default().push(i);
            }
        }
        let mut by_id: BTreeMap<String, usize> = live
            .iter()
            .enumerate()
            .map(|(i, e)| (e.id.clone(), i))
            .collect();
        let deleted: BTreeMap<&str, u64> =
            dead.iter().map(|e| (e.id.as_str(), e.updated_at)).collect();
        let released = self.edits_of_released_sites(&mut groups, &by_login, &live);
        let mut relabel: Vec<(String, String)> = Vec::new();
        for (key, mut group) in released.into_iter().chain(groups) {
            let matches: Vec<&Entry> = if key.0 == "\u{1}note" {
                by_id
                    .get(&key.1)
                    .map(|&i| &live[i])
                    .filter(|e| e.item.as_ref().is_some_and(|i| i.kind == crate::item::NOTE))
                    .into_iter()
                    .collect()
            } else {
                let at = by_login.get(&key).into_iter().flatten();
                at.map(|&i| &live[i]).collect()
            };
            if matches.is_empty() {
                // A Retire of a login that is not there has nothing to do,
                // nor an agent's new password for it: never a login of its own.
                // Nor has an Edit no newer than the deletion of its login: a
                // locked change is no stronger than an unlocked one.
                // But one that a fold made of an early copy is not for the
                // copy, whose deletion is the fold's own: only that of the
                // login itself takes it along.
                let went = |v: &Version| {
                    let e = &v.entry;
                    let of_login = |d: &&&Entry| e.id != fold_edit_id(&d.id, e.updated_at);
                    let gone = match key.0.as_str() {
                        "\u{1}note" => deleted.get(key.1.as_str()).copied(),
                        _ => deletions.get(&key).and_then(|all| {
                            let all = all.iter().filter(of_login);
                            all.map(|d| d.updated_at).max()
                        }),
                    };
                    e.edit_of.is_some() && gone.is_some_and(|at| e.updated_at <= at)
                };
                let (retires, rest): (Vec<Version>, Vec<Version>) = group
                    .into_iter()
                    .partition(|v| is_retire(&v.entry) || v.entry.agent_change || went(v));
                drop.extend(retires.iter().map(|v| v.record.clone()));
                group = rest;
                if group.is_empty() {
                    continue;
                }
                // New login: the newest proposal, with what the others have
                // that it lacks. A save is as new as it says, but never
                // newer than now: a device that dates its own ahead does
                // not decide so.
                group.sort_by(|a, b| {
                    let (x, y) = (a.entry.updated_at.min(now), b.entry.updated_at.min(now));
                    (x, &a.record).cmp(&(y, &b.record))
                });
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
                        let deleted = deleted.get(id.as_str()).copied();
                        if by_id.contains_key(&id) || deleted == Some(u64::MAX) {
                            // (Nor can it be newer than a deletion dated at
                            // the end of time.)
                            Entry {
                                created_at: now,
                                updated_at: now,
                                ..accepted_together(accepted_id(&chosen.record), &group, now)
                            }
                        } else {
                            let at = chosen.entry.updated_at.min(now);
                            let at = match deleted {
                                Some(d) if d >= at => later(now, d),
                                _ => at,
                            };
                            let born = match chosen.entry.created_at {
                                0 => at,
                                c => c.min(at),
                            };
                            Entry {
                                created_at: born,
                                updated_at: at,
                                ..accepted_together(id, &group, now)
                            }
                        }
                    }
                    None => accepted(&chosen.record, &chosen.entry, now),
                };
                let entry = self.write(vault, log, &entry, rng)?;
                out.accepted += 1;
                drop.extend(group.iter().map(|v| v.record.clone()));
                if let Some(k) = login_key(&entry) {
                    by_login.entry(k).or_default().push(live.len());
                }
                by_id.insert(entry.id.clone(), live.len());
                live.push(entry);
                continue;
            }
            let ids: Vec<String> = matches.iter().map(|e| e.id.clone()).collect();
            // The same save sealed more than once is one save: of those that
            // say the same, times too, the greatest record id stays, so that
            // every device drops the same ones.
            group.sort_by(|a, b| b.record.cmp(&a.record));
            let mut seen: BTreeSet<String> = BTreeSet::new();
            for mut p in group {
                let mut same = serde_json::to_string(&p.entry).map_err(|_| Error::Malformed)?;
                let what = hex::encode(Sha256::digest(&same));
                same.zeroize();
                if !seen.insert(what) {
                    drop.push(p.record.clone());
                    continue;
                }
                // Nothing to change: already the stored password (and, for an
                // edit, username, notes and any second factor it names).
                // A Retire: nothing to do when the login is already retired.
                let retire = is_retire(&p.entry);
                let c = edit_changes(&p.entry);
                // The label it sets, cleaned as one typed here ("" clears it).
                let label = clean_label(&p.entry.label).unwrap_or_default();
                // Whether keeping it would change login `e` (the label aside).
                let title = |e: &Entry| e.item.as_ref().map(|i| i.title.clone());
                let changes = |e: &Entry| {
                    (c.title && title(e) != title(&p.entry))
                        || (c.password && e.password != p.entry.password)
                        || (c.username && e.username != p.entry.username)
                        || (c.notes && e.notes != p.entry.notes)
                        || (c.note_line && with_note_line(&e.notes, &p.entry.note_line) != e.notes)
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
                        drop.push(p.record.clone());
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
                    drop.push(p.record.clone());
                } else {
                    let is_note = note_edit(&p.entry).is_some();
                    let e = &mut p.entry;
                    let mut note_line = std::mem::take(&mut e.note_line);
                    if !c.note_line {
                        note_line.zeroize();
                    }
                    out.pending.push(PendingSave {
                        host: std::mem::take(&mut e.host),
                        username: std::mem::take(&mut e.username),
                        password: std::mem::take(&mut e.password),
                        notes: std::mem::take(&mut e.notes),
                        second_factor: e.second_factor.take().filter(|_| c.second_factor),
                        keeps_password: e.edit_of.is_some() && !c.password,
                        changes: c,
                        note_line,
                        edit_of: e.edit_of.take(),
                        saved_at: e.updated_at,
                        matches: ids.clone(),
                        retire,
                        item: if is_note { e.item.take() } else { None },
                        agent_change: e.agent_change,
                        record: std::mem::take(&mut p.record),
                    });
                }
            }
        }

        for (id, label) in relabel {
            // (One dated at the end of time takes no newer version.)
            let e = by_id.get(&id).map(|&i| &mut live[i]);
            if let Some(e) = e.filter(|e| e.updated_at < u64::MAX) {
                let entry = Entry {
                    label,
                    updated_at: later(now, e.updated_at),
                    ..e.clone()
                };
                *e = self.write(vault, log, &entry, rng)?;
            }
        }
        self.fold_early_logins(vault, log, &mut live, &mut out.deleted, rng)?;

        // The same login added apart on two devices (an import on each
        // before they synced): one entry, the oldest, with the newest change
        // of each field and both notes. Only with the same password: two
        // entries for one site and username with different passwords may be
        // the user's own choice ("Keep both", Resolution::AddAsNew). Nor
        // with two different 2FA codes: one would be lost for good, and it
        // may be the one the site takes.
        let mut same_login: BTreeMap<(String, String, String), Vec<usize>> = BTreeMap::new();
        for (i, e) in live.iter().enumerate() {
            if e.item.is_some() || e.file.is_some() || e.retired_at != 0 || e.password.is_empty() {
                continue;
            }
            if let Some((host, user)) = login_key(e) {
                same_login
                    .entry((host, user, e.password.clone()))
                    .or_default()
                    .push(i);
            }
        }
        let mut gone = BTreeSet::new();
        let mut kept: Vec<Entry> = Vec::new();
        for (_, at) in same_login
            .into_iter()
            .filter(|(_, at)| at.len() > 1 && one_code(at.iter().map(|&i| &live[i])))
        {
            let logins: Vec<Entry> = at.iter().map(|&i| live[i].clone()).collect();
            let newest = logins.iter().map(|e| e.updated_at).max().unwrap_or(0);
            let Some(one) = crate::merge::combine(&logins) else {
                continue;
            };
            let one = Entry {
                updated_at: crate::merge::after(newest),
                ..one
            };
            // Always the one a released version would keep ([`stays`]).
            let keep = logins.iter().min_by(|a, b| stays(a).cmp(&stays(b)));
            let keep = keep.expect("more than one");
            let one = Entry {
                id: keep.id.clone(),
                created_at: keep.created_at,
                ..filled_in(one, &logins)
            };
            self.write_exact(vault, log, &one, rng)?;
            // Each deletion is dated by what it deletes, not by the newest of
            // them all: a change made to that login on another device
            // meanwhile is newer, and stays.
            for e in logins.iter().filter(|e| e.id != one.id) {
                self.write(
                    vault,
                    log,
                    &Entry {
                        id: e.id.clone(),
                        created_at: e.created_at,
                        updated_at: later(0, e.updated_at),
                        deleted: true,
                        ..Entry::default()
                    },
                    rng,
                )?;
                out.deleted.insert(e.id.clone(), later(0, e.updated_at));
                gone.insert(e.id.clone());
            }
            gone.insert(one.id.clone());
            kept.push(one);
        }
        live.retain(|e| !gone.contains(&e.id));
        live.extend(kept);
        // A waiting save names only entries that are still there.
        let there: BTreeSet<&str> = live.iter().map(|e| e.id.as_str()).collect();
        for p in &mut out.pending {
            p.matches.retain(|id| there.contains(id.as_str()));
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
        // The change times are the merge's own: a save is stamped against
        // the version this session read (`UnlockedVault::seal_entry`).
        for e in &mut live {
            e.stamps.clear();
        }
        // One that a locked save brought back in this call is live again.
        for e in &live {
            out.deleted.remove(&e.id);
        }
        out.entries = live;
        Ok(out)
    }

    /// Accept or reject a [`PendingSave`]. Call [`Self::reconcile`] again
    /// afterwards to get the updated entries. An Update of an entry dated at
    /// the end of the clock's range fails and leaves the save held: nothing
    /// can be newer than that entry, so the change would be lost.
    pub fn resolve(
        &self,
        vault: &VaultPublic,
        log: &mut VaultLog,
        record: &str,
        resolution: Resolution,
        now: u64,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        log.mend(vault);
        let scan = self.scan(log);
        let proposal = scan
            .proposals
            .iter()
            .find(|p| p.record == record)
            .ok_or(Error::NoSuchRecord)?;
        if let Resolution::Update { entry_id } = &resolution {
            let current = scan.winners.get(entry_id);
            if current.is_some_and(|v| v.entry.updated_at == u64::MAX) {
                return Err(Error::Malformed);
            }
        }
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
                        updated_at: later(now, current.updated_at),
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
                        with_note_line(&current.notes, &proposal.entry.note_line)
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
                        clean_label(&proposal.entry.label).unwrap_or_else(|| current.label.clone())
                    } else {
                        current.label.clone()
                    },
                    // A note Edit's title; the note keeps its folder.
                    item: match (&current.item, &proposal.entry.item) {
                        (Some(cur), Some(new)) if c.title => {
                            let mut item = cur.clone();
                            item.title = new.title.clone();
                            Some(item)
                        }
                        _ => current.item.clone(),
                    },
                    updated_at: later(now, current.updated_at),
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rng::OsRng;

    /// A vault, and a session that has it open.
    fn vault() -> (VaultPublic, UnlockedVault) {
        let secret = p384::SecretKey::from_slice(&[7u8; 48]).unwrap();
        let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
        VaultPublic::create(&secret.public_key(), &k, &mut OsRng).unwrap()
    }

    /// A login as a later version may write it, in a way this one cannot
    /// read, stays: the device that can read it must not lose it. One that
    /// no unlocked session wrote is junk, as before.
    #[test]
    fn a_record_of_a_later_version_is_left_alone() {
        let (v, u) = vault();
        let mut log = VaultLog::default();
        let body = r#"{"id":"a","host":"bank.com","password":{"v":2,"text":"pw"}}"#;
        let later = u
            .seal_authored(&v, body.to_owned(), ENTRY_AAD, &mut OsRng)
            .unwrap();
        log.add(&later);
        log.add(b"junk");
        let got = u.reconcile(&v, &mut log, 100, &mut OsRng).unwrap();
        assert_eq!((got.entries.len(), got.dropped), (0, 1));
        let left: Vec<&String> = log.records.keys().collect();
        assert_eq!(left, [&record_id(&later)]);
    }

    /// Every field that holds a secret is emptied over its bytes.
    #[test]
    fn a_wiped_entry_holds_no_secret() {
        let json = r#"{"id":"a","host":"h","username":"u","password":"s1","notes":"s2",
            "quick":false,"updated_at":1,"note_line":"s3",
            "password_history":[{"password":"s4","replaced_at":1}],
            "totp":{"secret":"s5","issuer":"","account":"","digits":6,"period":30},
            "item":{"kind":"card","title":"t","fields":{"number":"s6"}},
            "passkey":{"rp_id":"r","credential_id":"01","user_handle":"02",
                "user_name":"n","private_key":"0708"},
            "file":{"label":"l","name":"n","mime":"m","size":1,"blob":"b","key":"s7"}}"#;
        let mut e: Entry = serde_json::from_str(json).unwrap();
        wipe(&mut e);
        let left = serde_json::to_string(&e).unwrap();
        for n in 1..8 {
            assert!(!left.contains(&format!("\"s{n}\"")), "s{n}");
        }
        assert!(!left.contains("0708"));
    }
}
