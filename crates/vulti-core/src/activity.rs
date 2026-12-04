//! Activity: what happened with a vault ("Unlocked with Test Phone",
//! "Get for westpac.com.au", "Get refused"), so the owner can spot a stolen
//! or misused device. Only an unlocked vault can read any of it.
//!
//! Two stores, both of a fixed size, so neither says how much happened:
//!
//! * **The box** ([`ActivityBox`]): one file per device, beside the main
//!   vault's files, for what happens while the device is locked (Get, a
//!   refused Get, locked Add and Edit, AutoFill). A locked device has no
//!   vault key, so each event is sealed to the main vault's public entry
//!   key, exactly like a locked save. The box always holds [`BOX_CELLS`]
//!   cells of the same size; a new event pushes the oldest out. Unlocking
//!   reads the box but never changes it, so a real and a decoy unlock leave
//!   it the same. Each cell has a second half sealed to the decoy vault's
//!   entry key: it repeats the event when the decoy vault may show it (a
//!   refused Get, a Get that found nothing, a Get for a login the decoy
//!   holds) and is filler otherwise, so the decoy shows the Gets made on
//!   it without learning the sites of the real vault's.
//! * **Activity records** in the vault log: one authenticated record per
//!   device (id [`RECORD_PREFIX`] + device id), each padded to one size and
//!   holding the newest events that fit. Records sync like any entry, so
//!   every device shows every device's events. Only an unlocked session can
//!   write one. At every real unlock the real vault writes the decoy vault
//!   the same number of records of the same size ([`keep_decoy`]), with
//!   only what the decoy may show, and takes in what happened inside the
//!   decoy, which the owner then sees as "In the decoy vault: ...".
//!
//! Nothing here records which name was typed, or whether it was right.

use crate::error::{Error, Result};
use crate::group::{dec, enc, pk};
use crate::quick::{normalize_host, site_name};
use crate::seal;
use crate::seal3::{self, HybridPublic, HybridSecret};
use crate::sync::VaultLog;
use crate::vault::{Entry, UnlockedVault, VaultPublic};
use hmac::{Hmac, Mac};
use p256::elliptic_curve::Field;
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRng;
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet, VecDeque};

/// What happened. Kinds are plain strings so a newer app can add one; an
/// unknown kind is shown by its name and never copied into the decoy.
pub mod kind {
    /// An unlock (`name`: the device it was unlocked with).
    pub const UNLOCK: &str = "unlock";
    /// A locked Get that found something (`site`: what was looked up).
    pub const GET: &str = "get";
    /// A locked Get that found nothing. The site is not kept: it may be a
    /// typing mistake, and the decoy shows this event too.
    pub const GET_NONE: &str = "get_none";
    /// A Get refused by the rate limit, before any user check.
    pub const GET_REFUSED: &str = "get_refused";
    /// AutoFill or a browser asked for a site's logins and got some.
    pub const FILL: &str = "fill";
    /// A locked Add (`site`).
    pub const ADD: &str = "add";
    /// A locked Edit (`site`).
    pub const EDIT: &str = "edit";
    /// A device took part in Add device (`name`: the new device).
    pub const DEVICE_ADDED: &str = "device_added";
    /// Sharing with a new member began (`name`).
    pub const SHARED: &str = "shared";
    /// A member was removed (`name`).
    pub const UNSHARED: &str = "unshared";
    /// A member's saves were taken in (`name`, `count`).
    pub const SAVES_TAKEN: &str = "saves_taken";
    /// What the decoy shows changed (`count`: how many logins it shows now).
    pub const DECOY: &str = "decoy";
    /// The vault was renamed.
    pub const RENAMED: &str = "renamed";
    /// A member asked for a login's one-time code and this device sent it
    /// (`site`, `name`: the member).
    pub const CODE_GIVEN: &str = "code_given";
    /// A locked passkey sign-in: the site's passkeys were looked up after a
    /// user check (`site`: the relying party).
    pub const PASSKEY: &str = "passkey";
    /// A locked Show code: this device joined its piece of a login's
    /// one-time code with another device's (`site`).
    pub const CODE_SHOWN: &str = "code_shown";
    /// A locked Show CVV, the same for a card (`site`: the card's title).
    pub const CVV_SHOWN: &str = "cvv_shown";
}

/// Cells in the box: the locked events a device keeps until its next
/// unlocks have read them; older ones are pushed out.
pub const BOX_CELLS: usize = 128;
const PLAIN: usize = 256;
/// A half cell of a version 1 box: ECIES over P-256.
const HALF1: usize = 33 + PLAIN + 16;
/// A half cell of a version 3 box: the hybrid seal (docs/PQ-HYBRID.md 5.1).
const HALF3: usize = seal3::OVERHEAD + PLAIN;
const MARKS: usize = 64;
const SALT: usize = 16;
const MAGIC1: &[u8; 4] = b"VAB1";
const MAGIC3: &[u8; 4] = b"VAB3";
/// A version 3 decoy key: P-384 and ML-KEM-768.
const KEY3: usize = seal3::EC_LEN + seal3::EK_LEN;
/// The size of every box, whatever it holds and whichever version: a
/// version 1 box (`VAB1`, kept until the owner's vault is migrated) is
/// padded with zeros to the size of a version 3 one.
pub const BOX_SIZE: usize = 4 + KEY3 + SALT + MARKS * 32 + BOX_CELLS * 2 * HALF3;
const AAD: &[u8] = b"vulti/activity/v1";
/// Entry ids of activity records: this prefix and the device id.
pub const RECORD_PREFIX: &str = "vulti-activity-";
/// Every activity record's body is padded to this size (measured as it is
/// sealed), so its ciphertext is the same length whatever it holds. About
/// 35 events fit.
const RECORD_SIZE: usize = 3072;
/// At most this many events are kept or shown.
pub const MAX_SHOWN: usize = 100;
/// Longest site or name kept, in bytes.
const MAX_TEXT: usize = 96;

/// One thing that happened.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Event {
    /// Random, 16 hex characters. The same event read from several places
    /// is shown once.
    pub id: String,
    /// Unix seconds, from the clock of the device it happened on.
    pub at: u64,
    /// The device it happened on (1 to 3); 0 until known.
    pub device: u8,
    /// One of [`kind`].
    pub kind: String,
    pub site: String,
    pub name: String,
    pub count: u32,
    /// Only in the real vault: this happened inside its decoy vault.
    pub in_decoy: bool,
}

/// How an event is stored: a JSON array, which is shorter than an object.
type Row = (String, u64, u8, String, String, String, u32, u8);

fn clip(s: &str, max: usize) -> String {
    let mut out = String::new();
    for c in s.chars().filter(|c| !c.is_control()) {
        if out.len() + c.len_utf8() > max {
            break;
        }
        out.push(c);
    }
    out
}

impl Event {
    /// A new event with a random id. `device` is filled in when it is
    /// recorded in a vault.
    pub fn new(
        kind: &str,
        site: &str,
        name: &str,
        count: u32,
        at: u64,
        rng: &mut impl CryptoRng,
    ) -> Self {
        let mut id = [0u8; 8];
        rng.fill_bytes(&mut id);
        Self {
            id: hex::encode(id),
            at,
            device: 0,
            kind: clip(kind, 32),
            site: clip(site, MAX_TEXT),
            name: clip(name, MAX_TEXT),
            count,
            in_decoy: false,
        }
    }

    fn row(&self) -> Row {
        (
            self.id.clone(),
            self.at,
            self.device,
            self.kind.clone(),
            self.site.clone(),
            self.name.clone(),
            self.count,
            self.in_decoy as u8,
        )
    }

    fn from_row(r: Row) -> Self {
        Self {
            id: r.0,
            at: r.1,
            device: r.2,
            kind: r.3,
            site: r.4,
            name: r.5,
            count: r.6,
            in_decoy: r.7 != 0,
        }
    }

    /// The row's text, without the time or the device: "Get for bank.com".
    pub fn line(&self) -> String {
        let named = |with: &str, without: &str| {
            if self.name.is_empty() {
                without.to_owned()
            } else {
                format!("{with}{}", self.name)
            }
        };
        let what = match self.kind.as_str() {
            kind::UNLOCK => named("Unlocked with ", "Unlocked"),
            kind::GET => format!("Get for {}", self.site),
            kind::GET_NONE => "Get found nothing".to_owned(),
            kind::GET_REFUSED => "Get refused (too many tries)".to_owned(),
            kind::FILL => format!("AutoFill for {}", self.site),
            kind::ADD => format!("Locked Add for {}", self.site),
            kind::EDIT => format!("Locked Edit for {}", self.site),
            kind::DEVICE_ADDED => named("Device added: ", "Device added"),
            kind::SHARED => named("Shared with ", "Shared"),
            kind::UNSHARED => named("Stopped sharing with ", "Stopped sharing"),
            kind::SAVES_TAKEN => {
                if self.name.is_empty() {
                    format!("Member's saves taken in ({})", self.count)
                } else {
                    format!("{}'s saves taken in ({})", self.name, self.count)
                }
            }
            kind::DECOY => match self.count {
                1 => "Decoy now shows 1 login".to_owned(),
                n => format!("Decoy now shows {n} logins"),
            },
            kind::RENAMED => "Vault renamed".to_owned(),
            kind::CODE_GIVEN => {
                if self.name.is_empty() {
                    format!("2FA code for {} sent to a member", self.site)
                } else {
                    format!("2FA code for {} sent to {}", self.site, self.name)
                }
            }
            kind::PASSKEY => format!("Passkey sign-in for {}", self.site),
            kind::CODE_SHOWN => format!("2FA code shown for {}", self.site),
            kind::CVV_SHOWN => format!("CVV shown for {}", self.site),
            other => other.replace('_', " "),
        };
        if self.in_decoy {
            format!("In the decoy vault: {what}")
        } else {
            what
        }
    }
}

/// Newest first, each event once, at most [`MAX_SHOWN`]. An event is the
/// same by id, or by everything else: the decoy may hold a locked event
/// both as it read it from the box and as the real vault's copy, whose id
/// differs.
pub fn newest(events: impl IntoIterator<Item = Event>) -> Vec<Event> {
    let mut ids = BTreeSet::new();
    let mut same = BTreeSet::new();
    let mut out: Vec<Event> = events
        .into_iter()
        .filter(|e| {
            let what = (
                e.at,
                e.device,
                e.kind.clone(),
                e.site.clone(),
                e.name.clone(),
                e.count,
                e.in_decoy,
            );
            ids.insert(e.id.clone()) && same.insert(what)
        })
        .collect();
    out.sort_by(|a, b| b.at.cmp(&a.at).then_with(|| a.id.cmp(&b.id)));
    out.truncate(MAX_SHOWN);
    out
}

// ------------------------------------------------------------------ the box

fn random_point(rng: &mut impl CryptoRng) -> PublicKey {
    loop {
        if let Ok(p) = pk(ProjectivePoint::GENERATOR * Scalar::random(&mut *rng)) {
            return p;
        }
    }
}

fn pad(plain: &[u8]) -> [u8; PLAIN] {
    let mut out = [0u8; PLAIN];
    out[..4].copy_from_slice(&(plain.len() as u32).to_be_bytes());
    out[4..4 + plain.len()].copy_from_slice(plain);
    out
}

fn unpad(p: &[u8]) -> Option<&[u8]> {
    let len = u32::from_be_bytes(p.get(..4)?.try_into().ok()?) as usize;
    p.get(4..4usize.checked_add(len)?)
}

/// The key a box seals a half cell to.
#[derive(Clone)]
enum Key {
    V1(PublicKey),
    V3(Box<HybridPublic>),
}

impl Key {
    fn random(v3: bool, rng: &mut impl CryptoRng) -> Self {
        if v3 {
            Self::V3(Box::new(HybridSecret::random(rng).public()))
        } else {
            Self::V1(random_point(rng))
        }
    }

    fn of(vault: &VaultPublic) -> Result<Self> {
        Ok(match vault {
            VaultPublic::V1(v) => Self::V1(v.entry_public),
            VaultPublic::V3(v) => Self::V3(Box::new(v.entry()?)),
        })
    }

    fn bytes(&self) -> Vec<u8> {
        match self {
            Self::V1(p) => enc(p).to_vec(),
            Self::V3(h) => h.to_bytes(),
        }
    }

    fn parse(v3: bool, b: &[u8]) -> Option<Self> {
        if v3 {
            HybridPublic::from_bytes(b)
                .ok()
                .map(|h| Self::V3(Box::new(h)))
        } else {
            dec(b).ok().map(Self::V1)
        }
    }
}

fn half(to: &Key, plain: &[u8], rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
    match to {
        Key::V1(p) => {
            let out = seal::seal(p, &pad(plain), AAD, rng)?;
            debug_assert_eq!(out.len(), HALF1);
            Ok(out)
        }
        Key::V3(h) => {
            let out = seal3::seal(h, &pad(plain), AAD, rng)?;
            debug_assert_eq!(out.len(), HALF3);
            Ok(out)
        }
    }
}

/// The event as a box stores it: its row, with site and name shortened
/// until it fits.
fn box_plain(e: &Event) -> Vec<u8> {
    let mut e = e.clone();
    loop {
        let json = serde_json::to_vec(&e.row()).expect("a row always serialises");
        if json.len() <= PLAIN - 4 {
            return json;
        }
        e.site = clip(&e.site, e.site.len() / 2);
        e.name = clip(&e.name, e.name.len() / 2);
    }
}

fn site_key(site: &str) -> String {
    normalize_host(site).unwrap_or_else(|_| site.trim().to_lowercase())
}

fn mark(salt: &[u8], site: &str, username: &str, password: &str) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"vulti/activity/mark/v1");
    for part in [
        salt,
        site_key(site).as_bytes(),
        username.as_bytes(),
        password.as_bytes(),
    ] {
        h.update((part.len() as u32).to_be_bytes());
        h.update(part);
    }
    h.finalize().into()
}

/// A login as the box sees it: (site, username, password).
pub type Login = (String, String, String);

/// The locked events of one device (see the module comment).
pub struct ActivityBox {
    /// Version 3: cells sealed with the hybrid seal, for a version 3 vault.
    v3: bool,
    /// The decoy vault's entry key, or a random key until one is known.
    decoy: Vec<u8>,
    salt: [u8; SALT],
    /// Which logins the decoy vault holds: one mark per (site, username,
    /// password), the rest filler that only the real vault can tell apart.
    marks: Vec<[u8; 32]>,
    cells: VecDeque<Vec<u8>>,
}

impl ActivityBox {
    /// A box of filler only, for a version 3 vault.
    pub fn new(rng: &mut impl CryptoRng) -> Self {
        Self::of_version(true, rng)
    }

    /// A box of filler only, of version 3 or 1.
    fn of_version(v3: bool, rng: &mut impl CryptoRng) -> Self {
        let mut salt = [0u8; SALT];
        rng.fill_bytes(&mut salt);
        let marks = (0..MARKS)
            .map(|_| {
                let mut m = [0u8; 32];
                rng.fill_bytes(&mut m);
                m
            })
            .collect();
        // Filler is sealed to a key nobody holds; one such key serves every
        // cell (a seal does not show which key it was made for).
        let filler = Key::random(v3, rng);
        let cells = (0..BOX_CELLS)
            .map(|_| {
                let mut c = half(&filler, b"", rng).expect("sealing filler cannot fail");
                c.extend(half(&filler, b"", rng).expect("sealing filler cannot fail"));
                c
            })
            .collect();
        Self {
            v3,
            decoy: Key::random(v3, rng).bytes(),
            salt,
            marks,
            cells,
        }
    }

    pub fn from_bytes(b: &[u8]) -> Result<Self> {
        if b.len() != BOX_SIZE {
            return Err(Error::Malformed);
        }
        let v3 = match &b[..4] {
            m if m == MAGIC3 => true,
            m if m == MAGIC1 => false,
            _ => return Err(Error::Malformed),
        };
        let (key, half) = if v3 { (KEY3, HALF3) } else { (33, HALF1) };
        let mut at = 4;
        let mut take = |n: usize| {
            let s = &b[at..at + n];
            at += n;
            s
        };
        let decoy = take(key).to_vec();
        let salt = take(SALT).try_into().expect("16 bytes");
        let marks = (0..MARKS)
            .map(|_| take(32).try_into().expect("32 bytes"))
            .collect();
        let cells = (0..BOX_CELLS).map(|_| take(2 * half).to_vec()).collect();
        Ok(Self {
            v3,
            decoy,
            salt,
            marks,
            cells,
        })
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(BOX_SIZE);
        out.extend_from_slice(if self.v3 { MAGIC3 } else { MAGIC1 });
        out.extend_from_slice(&self.decoy);
        out.extend_from_slice(&self.salt);
        self.marks.iter().for_each(|m| out.extend_from_slice(m));
        self.cells.iter().for_each(|c| out.extend_from_slice(c));
        out.resize(BOX_SIZE, 0);
        out
    }

    /// Record a locked event for the main vault `vault`. `logins`: what a
    /// Get or AutoFill found, which decides whether the decoy vault may see
    /// it. Needs no key and no approval: sealing uses public keys only.
    pub fn record(
        &mut self,
        vault: &VaultPublic,
        event: &Event,
        logins: &[Login],
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        // A box of the other version (a new box before the owner's vault
        // is migrated, or an old one after) starts again as this vault's.
        if self.v3 != vault.is_v3() {
            *self = Self::of_version(vault.is_v3(), rng);
        }
        let plain = box_plain(event);
        let to_decoy = match event.kind.as_str() {
            kind::GET_NONE | kind::GET_REFUSED => true,
            kind::GET | kind::FILL => logins
                .iter()
                .any(|(s, u, p)| self.marks.contains(&mark(&self.salt, s, u, p))),
            _ => false,
        };
        let decoy = Key::parse(self.v3, &self.decoy).unwrap_or_else(|| Key::random(self.v3, rng));
        let mut cell = half(&Key::of(vault)?, &plain, rng)?;
        cell.extend(half(&decoy, if to_decoy { &plain } else { b"" }, rng)?);
        self.cells.push_back(cell);
        while self.cells.len() > BOX_CELLS {
            self.cells.pop_front();
        }
        Ok(())
    }

    /// Run by the real vault's unlocked session: the decoy vault's key and
    /// which logins it holds (its live logins, as (site, username,
    /// password)). Returns false when the box already says exactly that, so
    /// the caller writes the file only when it changed.
    pub fn set_decoy(
        &mut self,
        real: &UnlockedVault,
        decoy: &VaultPublic,
        logins: &[Login],
    ) -> Result<bool> {
        drop(real.open_decoy(decoy)?);
        // A box of the other version starts again, as in `record`.
        if self.v3 != decoy.is_v3() {
            *self = Self::of_version(decoy.is_v3(), &mut crate::rng::OsRng);
        }
        let mut marks: BTreeSet<[u8; 32]> = logins
            .iter()
            .filter(|(_, _, p)| !p.is_empty())
            .map(|(s, u, p)| mark(&self.salt, s, u, p))
            .take(MARKS)
            .collect();
        // Filler only the real vault can compute, so this is the same
        // every time for the same logins and the file need not change.
        let seed = real.derived_key(b"vulti/activity/fill/v1");
        let mut i = 0u32;
        while marks.len() < MARKS {
            let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(&seed).expect("any key length");
            mac.update(&self.salt);
            mac.update(&i.to_be_bytes());
            marks.insert(mac.finalize().into_bytes().into());
            i += 1;
        }
        let marks: Vec<[u8; 32]> = marks.into_iter().collect();
        let key = Key::of(decoy)?.bytes();
        if key == self.decoy && marks == self.marks {
            return Ok(false);
        }
        self.decoy = key;
        self.marks = marks;
        Ok(true)
    }

    /// Every event in the box that `unlocked` can read: the real vault reads
    /// the first half of each cell, its decoy vault the second. `device`:
    /// this device's id, which the box itself does not store.
    pub fn open(&self, unlocked: &UnlockedVault, device: u8) -> Vec<Event> {
        let mut out = Vec::new();
        let half = if self.v3 { HALF3 } else { HALF1 };
        for cell in &self.cells {
            for h in [&cell[..half], &cell[half..]] {
                let Ok(p) = unlocked.open_sealed(h, AAD) else {
                    continue;
                };
                if let Some(Ok(row)) = unpad(&p)
                    .filter(|b| !b.is_empty())
                    .map(serde_json::from_slice::<Row>)
                {
                    let mut e = Event::from_row(row);
                    e.device = device;
                    e.in_decoy = false;
                    out.push(e);
                }
                break;
            }
        }
        out
    }
}

// ------------------------------------------------------------- the records

fn record_id(device: u8) -> String {
    format!("{RECORD_PREFIX}{device}")
}

/// The device an activity record is for, or None for any other entry.
pub fn record_device(id: &str) -> Option<u8> {
    id.strip_prefix(RECORD_PREFIX)?.parse().ok()
}

fn bare_entry(id: &str, notes: String, at: u64) -> Entry {
    Entry {
        id: id.to_owned(),
        notes,
        created_at: at,
        updated_at: at,
        ..Entry::default()
    }
}

/// The length that decides the sealed record's size: the entry's JSON as
/// it appears, escaped again, inside the sealed record.
fn measured(e: &Entry) -> usize {
    let body = serde_json::to_string(e).expect("an entry always serialises");
    serde_json::to_string(&body)
        .expect("a string always serialises")
        .len()
}

/// The activity record of `device`: the newest of `events` that fit, padded
/// so that every activity record seals to the same length. Save it like
/// any edited entry (authenticated, `updated_at` newer than the last).
pub fn record_entry(device: u8, events: &[Event], updated_at: u64) -> Entry {
    let list = newest(events.iter().cloned());
    let mut n = list.len();
    loop {
        let rows: Vec<Row> = list[..n].iter().map(Event::row).collect();
        let notes = serde_json::to_string(&rows).expect("rows always serialise");
        let mut e = bare_entry(&record_id(device), notes, updated_at);
        let m = measured(&e);
        if m <= RECORD_SIZE {
            e.notes.push_str(&" ".repeat(RECORD_SIZE - m));
            debug_assert_eq!(measured(&e), RECORD_SIZE);
            return e;
        }
        n -= 1;
    }
}

/// The events of an activity record, or None if `e` is not one.
pub fn read_record(e: &Entry) -> Option<(u8, Vec<Event>)> {
    let device = record_device(&e.id)?;
    let rows: Vec<Row> = serde_json::from_str(e.notes.trim_end()).ok()?;
    Some((device, rows.into_iter().map(Event::from_row).collect()))
}

/// Activity records among reconciled entries: device -> (events, updated_at).
fn records(entries: &[Entry]) -> BTreeMap<u8, (Vec<Event>, u64)> {
    entries
        .iter()
        .filter_map(|e| read_record(e).map(|(d, ev)| (d, (ev, e.updated_at))))
        .collect()
}

/// Every event of a vault from its reconciled entries, newest first.
pub fn events_of(entries: &[Entry]) -> Vec<Event> {
    newest(records(entries).into_values().flat_map(|(e, _)| e))
}

fn rows_of(e: &Entry) -> Vec<Row> {
    read_record(e)
        .map(|(_, ev)| ev.iter().map(Event::row).collect())
        .unwrap_or_default()
}

/// Adds `events` to this device's activity record. Writes (and returns
/// true) only when one of them is new and the record changes. Reconcile
/// afterwards, as after any save.
pub fn add(
    unlocked: &UnlockedVault,
    vault: &VaultPublic,
    log: &mut VaultLog,
    device: u8,
    events: Vec<Event>,
    now: u64,
    rng: &mut impl CryptoRng,
) -> Result<bool> {
    let entries = unlocked.reconcile(vault, log, now, rng)?.entries;
    Ok(add_to(unlocked, vault, log, &entries, device, events, now, rng)?.is_some())
}

/// [`add`] without its reconcile: `entries` are the vault's entries from
/// its last reconcile (only the activity records among them are used).
/// Reading a vault opens every record, so a caller that has just
/// reconciled passes what it got. Returns the record it wrote, if any.
#[allow(clippy::too_many_arguments)]
pub fn add_to(
    unlocked: &UnlockedVault,
    vault: &VaultPublic,
    log: &mut VaultLog,
    entries: &[Entry],
    device: u8,
    events: Vec<Event>,
    now: u64,
    rng: &mut impl CryptoRng,
) -> Result<Option<Entry>> {
    let all = records(entries);
    let known: BTreeSet<String> = all
        .values()
        .flat_map(|(e, _)| e.iter().map(|e| e.id.clone()))
        .collect();
    let fresh: Vec<Event> = events
        .into_iter()
        .filter(|e| !known.contains(&e.id))
        .map(|mut e| {
            if e.device == 0 {
                e.device = device;
            }
            e
        })
        .collect();
    if fresh.is_empty() {
        return Ok(None);
    }
    let own = all.get(&device);
    let at = now.max(own.map_or(0, |(_, at)| at + 1));
    let merged: Vec<Event> = all
        .values()
        .flat_map(|(e, _)| e.iter().cloned())
        .chain(fresh)
        .collect();
    let entry = record_entry(device, &merged, at);
    let old_rows: Vec<Row> = own
        .map(|(e, _)| e.iter().map(Event::row).collect())
        .unwrap_or_default();
    if rows_of(&entry) == old_rows {
        return Ok(None);
    }
    log.add(&unlocked.seal_entry(vault, &entry, rng)?);
    Ok(Some(entry))
}

fn copy_tag(key: &[u8; 32], label: &[u8], data: &[u8]) -> [u8; 4] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("any key length");
    mac.update(label);
    mac.update(data);
    mac.finalize().into_bytes()[..4]
        .try_into()
        .expect("4 bytes")
}

/// The id of the decoy's copy of a real event. To the decoy it is 8 random
/// bytes like any id; the real vault recognises its copies by the tag.
fn copy_id(key: &[u8; 32], id: &str) -> String {
    let a = copy_tag(key, b"a", id.as_bytes());
    let b = copy_tag(key, b"b", &a);
    hex::encode([a, b].concat())
}

fn is_copy(key: &[u8; 32], id: &str) -> bool {
    match hex::decode(id) {
        Ok(b) if b.len() == 8 => copy_tag(key, b"b", &b[..4]) == b[4..],
        _ => false,
    }
}

/// Kinds a device records in its box while locked.
fn from_box(k: &str) -> bool {
    matches!(
        k,
        kind::GET
            | kind::GET_NONE
            | kind::GET_REFUSED
            | kind::FILL
            | kind::ADD
            | kind::EDIT
            | kind::DEVICE_ADDED
    )
}

/// Whether the decoy vault may show a real event: nothing it would not
/// have seen itself, and no site it does not hold.
fn shows_in_decoy(e: &Event, hosts: &BTreeSet<String>, names: &BTreeSet<String>) -> bool {
    match e.kind.as_str() {
        kind::UNLOCK | kind::DEVICE_ADDED | kind::GET_NONE | kind::GET_REFUSED | kind::RENAMED => {
            true
        }
        kind::GET | kind::FILL => {
            hosts.contains(&site_key(&e.site)) || names.contains(&e.site.trim().to_lowercase())
        }
        _ => false,
    }
}

/// What [`keep_decoy`] changed: save each log that did.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct DecoyActivity {
    pub decoy_changed: bool,
    pub real_changed: bool,
}

/// Run by the real vault's unlocked session whenever it keeps its decoy
/// vault up to date (after `mirror`). `wanted`: the entries the decoy
/// shows.
///
/// * Events that happened inside the decoy vault come into this device's
///   real record, marked `in_decoy`.
/// * The decoy vault gets one activity record for every device that has
///   one in either vault, all the same size as the real ones, holding its
///   own events and copies of the real events it may show
///   (`shows_in_decoy`).
#[allow(clippy::too_many_arguments)]
pub fn keep_decoy(
    real: &UnlockedVault,
    vault: &VaultPublic,
    log: &mut VaultLog,
    decoy: &VaultPublic,
    decoy_log: &mut VaultLog,
    device: u8,
    wanted: &[Entry],
    now: u64,
    rng: &mut impl CryptoRng,
) -> Result<DecoyActivity> {
    let entries = real.reconcile(vault, log, now, rng)?.entries;
    Ok(keep_decoy_with(
        real, vault, log, &entries, decoy, decoy_log, device, wanted, now, rng,
    )?
    .0)
}

/// [`keep_decoy`] without reconciling the real vault: `entries` are its
/// entries from its last reconcile. Also returns the record written into
/// the real log, if any.
#[allow(clippy::too_many_arguments)]
pub fn keep_decoy_with(
    real: &UnlockedVault,
    vault: &VaultPublic,
    log: &mut VaultLog,
    entries: &[Entry],
    decoy: &VaultPublic,
    decoy_log: &mut VaultLog,
    device: u8,
    wanted: &[Entry],
    now: u64,
    rng: &mut impl CryptoRng,
) -> Result<(DecoyActivity, Option<Entry>)> {
    let key = real.derived_key(b"vulti/activity/copy/v1");
    let r = records(entries);
    let r_all: Vec<Event> = r.values().flat_map(|(e, _)| e.iter().cloned()).collect();
    let r_ids: BTreeSet<&str> = r_all.iter().map(|e| e.id.as_str()).collect();

    let ds = real.open_decoy(decoy)?;
    let d = records(&ds.reconcile(decoy, decoy_log, now, rng)?.entries);
    let d_all: Vec<Event> = d.values().flat_map(|(e, _)| e.iter().cloned()).collect();
    let d_ids: BTreeSet<&str> = d_all.iter().map(|e| e.id.as_str()).collect();

    let natives: Vec<Event> = d_all
        .iter()
        .filter(|e| !is_copy(&key, &e.id))
        .cloned()
        .collect();
    // Only what happened in the decoy while it was open. A locked event the
    // decoy read from a box is the real vault's too: that device's real
    // unlock reads it from the same box, unmarked.
    let back: Vec<Event> = natives
        .iter()
        .filter(|e| !r_ids.contains(e.id.as_str()) && !from_box(&e.kind))
        .cloned()
        .map(|mut e| {
            e.in_decoy = true;
            e
        })
        .collect();

    let live: Vec<&Entry> = wanted
        .iter()
        .filter(|e| !e.deleted && e.file.is_none())
        .collect();
    let hosts: BTreeSet<String> = live
        .iter()
        .filter_map(|e| normalize_host(&e.host).ok())
        .collect();
    let names: BTreeSet<String> = hosts.iter().filter_map(|h| site_name(h)).collect();
    let copies = r_all
        .iter()
        .filter(|e| {
            !e.in_decoy && !d_ids.contains(e.id.as_str()) && shows_in_decoy(e, &hosts, &names)
        })
        .map(|e| Event {
            id: copy_id(&key, &e.id),
            ..e.clone()
        });
    let desired: Vec<Event> = natives.iter().cloned().chain(copies).collect();

    let mut out = DecoyActivity::default();
    let devices: BTreeSet<u8> = r.keys().chain(d.keys()).copied().collect();
    for k in devices {
        let old = d.get(&k);
        let entry = record_entry(k, &desired, now.max(old.map_or(0, |(_, at)| at + 1)));
        let old_rows: Vec<Row> = old
            .map(|(e, _)| e.iter().map(Event::row).collect())
            .unwrap_or_default();
        if rows_of(&entry) != old_rows {
            decoy_log.add(&ds.seal_entry(decoy, &entry, rng)?);
            out.decoy_changed = true;
        }
    }
    if out.decoy_changed {
        ds.reconcile(decoy, decoy_log, now, rng)?;
    }
    let mut written = None;
    if !back.is_empty() {
        written = add_to(real, vault, log, entries, device, back, now, rng)?;
        out.real_changed = written.is_some();
    }
    Ok((out, written))
}

/// The logins of `entries` as [`ActivityBox::set_decoy`] wants them.
pub fn logins_of(entries: &[Entry]) -> Vec<Login> {
    entries
        .iter()
        .filter(|e| !e.deleted && e.file.is_none() && !e.password.is_empty())
        .map(|e| (e.host.clone(), e.username.clone(), e.password.clone()))
        .collect()
}
