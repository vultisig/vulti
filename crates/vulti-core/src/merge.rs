//! Field-by-field merge of an entry's versions (SPEC.md 6.34).
//!
//! Two devices that edit one login before they sync each write a whole
//! version of it. Newest-wins on the whole entry kept one and lost the
//! other's edit: the notes from one device, the password from the other.
//! Each version now says when each of its fields last changed
//! ([`Entry::stamps`]), and [`UnlockedVault::reconcile`] merges the
//! versions of an entry field by field, the newer change of each winning.
//! A password that loses goes into the login's history, so none is lost.
//!
//! A version from a build without stamps counts every field as changed at
//! its `updated_at`: against it the merge is the old newest-wins.
//!
//! What a merge drops of the versions' secrets it wipes; the entry it gives
//! back, and the versions, are the caller's to wipe.
//!
//! [`UnlockedVault::reconcile`]: crate::vault::UnlockedVault::reconcile

use crate::blob::FileRef;
use crate::item::Item;
use crate::passkey::Passkey;
use crate::totp::Totp;
use crate::vault::{Entry, PastPassword, SecondFactor, PASSWORD_HISTORY};
use std::cmp::Ordering;
use std::collections::BTreeMap;
use zeroize::Zeroize;

/// The fields that merge on their own, by the names [`Entry::stamps`] uses.
/// The password's history goes with the password; the dates, the id and
/// the deletion marker are the entry's own.
pub const FIELDS: &[&str] = &[
    "host",
    "username",
    "password",
    "notes",
    "quick",
    "totp",
    "passkey",
    "item",
    "file",
    "login_url",
    "retired_at",
    "second_factor",
    "label",
    "alt_hosts",
];

fn same(a: &Entry, b: &Entry, field: &str) -> bool {
    match field {
        "host" => a.host == b.host,
        "username" => a.username == b.username,
        "password" => a.password == b.password,
        "notes" => a.notes == b.notes,
        "quick" => a.quick == b.quick,
        "totp" => a.totp == b.totp,
        "passkey" => a.passkey == b.passkey,
        "item" => a.item == b.item,
        "file" => a.file == b.file,
        "login_url" => a.login_url == b.login_url,
        "retired_at" => a.retired_at == b.retired_at,
        "second_factor" => a.second_factor == b.second_factor,
        "label" => a.label == b.label,
        "alt_hosts" => a.alt_hosts == b.alt_hosts,
        _ => true,
    }
}

/// `to` made `with`, and what it was wiped.
fn replace(to: &mut String, with: String) {
    to.zeroize();
    *to = with;
}

/// `field` of `to` as `from` has it; what was there is wiped.
fn take(to: &mut Entry, from: &Entry, field: &str) {
    match field {
        "host" => to.host = from.host.clone(),
        "username" => to.username = from.username.clone(),
        "password" => replace(&mut to.password, from.password.clone()),
        "notes" => replace(&mut to.notes, from.notes.clone()),
        "quick" => to.quick = from.quick,
        "totp" => {
            if let Some(t) = &mut to.totp {
                t.secret.zeroize();
            }
            to.totp = from.totp.clone();
        }
        "passkey" => to.passkey = from.passkey.clone(),
        "item" => {
            if let Some(i) = &mut to.item {
                i.fields.values_mut().for_each(Zeroize::zeroize);
            }
            to.item = from.item.clone();
        }
        "file" => {
            if let Some(f) = &mut to.file {
                f.key.zeroize();
            }
            to.file = from.file.clone();
        }
        "login_url" => to.login_url = from.login_url.clone(),
        "retired_at" => to.retired_at = from.retired_at,
        "second_factor" => to.second_factor = from.second_factor.clone(),
        "label" => to.label = from.label.clone(),
        "alt_hosts" => to.alt_hosts = from.alt_hosts.clone(),
        _ => {}
    }
}

/// When `field` of version `e` last changed: as its stamp says, else at
/// the version's own `updated_at`. A version from an older build has no
/// stamps, so every field changed then; a new entry, or a field changed by
/// the version itself, needs none (records stay small: an import of 1,500
/// logins carries no stamps at all). A stamp past the version's own date is
/// damage, and counts as that date.
pub fn stamp(e: &Entry, field: &str) -> u64 {
    let at = e.stamps.get(field).copied().unwrap_or(e.updated_at);
    at.min(e.updated_at)
}

/// `e` with only the stamps that say something: older than its
/// `updated_at`. Every version is sealed so.
pub fn compact(mut e: Entry) -> Entry {
    let at = e.updated_at;
    e.stamps.retain(|_, s| *s < at);
    e
}

/// `entry` as it is sealed: each field that differs from `previous` (the
/// version it was made from) changed at its `updated_at`, the rest when
/// `previous` says. A new entry changed everything at once; a deletion
/// marker keeps no stamps (it beats what is older, whole).
pub fn stamped(entry: &Entry, previous: Option<&Entry>) -> Entry {
    let mut out = entry.clone();
    // An activity record is one device's own, written by it alone, and
    // padded to one length: it needs no stamps, and must not grow by them.
    if entry.deleted || crate::activity::is_record(&entry.id) {
        out.stamps.clear();
        return out;
    }
    let previous = previous.filter(|p| !p.deleted);
    out.stamps = FIELDS
        .iter()
        .map(|f| {
            let at = match previous {
                Some(p) if same(entry, p, f) => stamp(p, f).min(entry.updated_at),
                _ => entry.updated_at,
            };
            (f.to_string(), at)
        })
        .collect();
    out
}

/// How much later than its newest version a merge is dated.
///
/// Apps up to 26.6 date theirs one second later, and can settle a tie or a
/// past password otherwise. Of two versions with one date the record id
/// decides, by chance, and what the other held is gone. Two seconds later
/// this merge wins over theirs of the same versions, always.
const LATER: u64 = 2;

/// The date of a merge whose newest version is dated `newest`:
/// [`LATER`], or the last there is for one dated by a clock gone wrong.
pub fn after(newest: u64) -> u64 {
    newest.saturating_add(LATER)
}

fn longer(a: &str, b: &str) -> Ordering {
    a.len().cmp(&b.len()).then_with(|| a.cmp(b))
}

fn code(t: &Totp) -> impl Ord + '_ {
    let how = (t.digits, t.period, t.algorithm as u8);
    let kind = (t.piece, t.alone, t.fixed);
    (&t.secret, &t.issuer, &t.account, how, kind)
}

fn passkey(p: &Passkey) -> impl Ord + '_ {
    let ids = (&p.rp_id, &p.credential_id, &p.user_handle);
    let names = (&p.user_name, &p.user_display_name);
    (ids, names, &p.private_key, p.created_at)
}

fn item(i: &Item) -> impl Ord + '_ {
    (&i.kind, &i.title, &i.fields, &i.folder)
}

fn file(f: &FileRef) -> impl Ord + '_ {
    let names = (&f.label, &f.name, &f.mime);
    (names, f.size, &f.blob, &f.key, &f.folder)
}

fn factor(s: &SecondFactor) -> impl Ord + '_ {
    (&s.method, &s.detail)
}

/// The order of two values of `field` that changed in the same second: the
/// greater one stays. It is told by the values alone, never by the versions
/// they are in: a merge is a version too, and what is merged first must not
/// decide. Longer text is greater, so notes put together from two stay
/// together; something is greater than nothing; `quick` is greater off, so
/// that no tie copies a login into a device's quick tier.
fn order(a: &Entry, b: &Entry, field: &str) -> Ordering {
    match field {
        "host" => longer(&a.host, &b.host),
        "username" => longer(&a.username, &b.username),
        "password" => longer(&a.password, &b.password),
        "notes" => longer(&a.notes, &b.notes),
        "quick" => b.quick.cmp(&a.quick),
        "totp" => a.totp.as_ref().map(code).cmp(&b.totp.as_ref().map(code)),
        "passkey" => {
            let (a, b) = (a.passkey.as_ref(), b.passkey.as_ref());
            a.map(passkey).cmp(&b.map(passkey))
        }
        "item" => a.item.as_ref().map(item).cmp(&b.item.as_ref().map(item)),
        "file" => a.file.as_ref().map(file).cmp(&b.file.as_ref().map(file)),
        "login_url" => a.login_url.cmp(&b.login_url),
        "retired_at" => a.retired_at.cmp(&b.retired_at),
        "second_factor" => {
            let (a, b) = (a.second_factor.as_ref(), b.second_factor.as_ref());
            a.map(factor).cmp(&b.map(factor))
        }
        "label" => longer(&a.label, &b.label),
        "alt_hosts" => {
            let n = a.alt_hosts.len().cmp(&b.alt_hosts.len());
            n.then_with(|| a.alt_hosts.cmp(&b.alt_hosts))
        }
        _ => Ordering::Equal,
    }
}

/// The version that changed `field` last.
fn newest_change<'a>(versions: &[&'a Entry], field: &str) -> &'a Entry {
    versions
        .iter()
        .max_by(|a, b| {
            stamp(a, field)
                .cmp(&stamp(b, field))
                .then_with(|| order(a, b, field))
        })
        .expect("there is a version")
}

/// `to` with each field as the version that changed it last has it, the
/// change times and the password history with them, and nothing of a locked
/// save's own.
fn take_newest(to: &mut Entry, versions: &[&Entry]) {
    let mut stamps = BTreeMap::new();
    for f in FIELDS {
        let best = newest_change(versions, f);
        if !same(to, best, f) {
            take(to, best, f);
        }
        stamps.insert(f.to_string(), stamp(best, f));
    }
    to.stamps = stamps;
    let history = past_passwords(&to.password, versions)
        .into_iter()
        .map(|(password, replaced_at)| PastPassword {
            password: password.to_owned(),
            replaced_at,
        })
        .collect();
    for p in &mut to.password_history {
        p.password.zeroize();
    }
    to.password_history = history;
    // A saved login has none of these.
    to.edit_of = None;
    to.keeps_password = false;
    to.changes.clear();
    to.note_line.zeroize();
    to.agent_change = false;
}

/// `e` as the merge reads it: what [`merge_versions`] gives for versions
/// that say no more than `e`. Two versions with one normal form are the
/// same to every merge.
pub fn normal(e: &Entry) -> Entry {
    if e.deleted {
        return e.clone();
    }
    let mut out = e.clone();
    take_newest(&mut out, &[e]);
    compact(out)
}

/// Whether `id` is a record the app keeps for itself in the vault (a
/// device's uses, its last sync): written anew each time, `created_at`
/// too, so only its fields count.
pub(crate) fn is_app_record(id: &str) -> bool {
    id.starts_with("vulti-")
}

/// The passwords `versions` held that `password` is not, newest first: none
/// is lost to a merge. One that was some version's own is dated when it was
/// set there: no device saw it stop being the password. One in several
/// histories has the latest of its dates.
fn past_passwords<'a>(password: &str, versions: &[&'a Entry]) -> Vec<(&'a str, u64)> {
    let mut all: BTreeMap<&str, u64> = BTreeMap::new();
    for v in versions {
        let set = stamp(v, "password");
        let past = v.password_history.iter();
        // What a version replaced it replaced by the time it set its own.
        let past = past.map(|p| (p.password.as_str(), p.replaced_at.min(set)));
        for (p, at) in past.chain([(v.password.as_str(), set)]) {
            let held = all.entry(p).or_default();
            *held = at.max(*held);
        }
    }
    all.remove("");
    all.remove(password);
    let mut all: Vec<(&str, u64)> = all.into_iter().collect();
    // Newest first; the order of the passwords themselves where dates tie.
    all.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(b.0)));
    // One more while the login has no password: were one of these in use
    // again elsewhere, it would leave a place, and the password to fill it
    // would be gone or not by what merged first.
    all.truncate(PASSWORD_HISTORY + usize::from(password.is_empty()));
    all
}

/// The merge of `newest` (the version that wins by date) with the other
/// versions of the entry, field by field, to be dated [`after`] it:
/// `None` when `newest` already holds all of it. A deleted `newest` wins
/// whole; deleted others are older than it and lose. Every device merging
/// the same versions gets the same entry, whatever order they arrived in
/// and whichever were merged before (deletions apart: SPEC.md 6.34).
pub fn merge_versions(newest: &Entry, others: &[Entry]) -> Option<Entry> {
    if newest.deleted {
        return None;
    }
    let versions: Vec<&Entry> = std::iter::once(newest)
        .chain(others.iter().filter(|o| !o.deleted && o.id == newest.id))
        .collect();
    if versions.len() < 2 {
        return None;
    }
    let created_at = versions
        .iter()
        .map(|v| v.created_at)
        .filter(|&c| c != 0)
        .min()
        .unwrap_or(0);
    // Written only when `newest` lacks something: one version made from
    // another (a later edit on the same device, a login taken in and then
    // edited) is not merged again.
    let values_only = is_app_record(&newest.id);
    let has_all = FIELDS.iter().all(|f| {
        let best = newest_change(&versions, f);
        same(best, newest, f) && (values_only || stamp(best, f) == stamp(newest, f))
    });
    let password = &newest.password;
    if has_all
        && (values_only
            || (created_at == newest.created_at
                && past_passwords(password, &versions) == past_passwords(password, &[newest])))
    {
        return None;
    }
    let mut merged = newest.clone();
    take_newest(&mut merged, &versions);
    merged.created_at = created_at;
    Some(merged)
}

/// Notes `a` and `b` as one: both kept, unless one already holds the other.
fn both_notes(a: &str, b: &str) -> String {
    if a.contains(b) {
        a.to_owned()
    } else if b.contains(a) {
        b.to_owned()
    } else {
        // As long as it gets, so that it never moves and leaves a copy.
        let mut both = String::with_capacity(a.len() + 2 + b.len());
        both.push_str(a);
        both.push_str("\n\n");
        both.push_str(b);
        both
    }
}

/// One login from `logins`, entries for the same site, username and
/// password added apart (the same file imported on two devices before they
/// synced). The first (the oldest, the one kept) takes, field by field, the
/// newest change of any; notes that differ are kept, both. Every device
/// gets the same entry. `None` when there are no logins.
pub fn combine(logins: &[Entry]) -> Option<Entry> {
    let mut sorted: Vec<&Entry> = logins.iter().collect();
    sorted.sort_by(|a, b| (a.created_at, &a.id).cmp(&(b.created_at, &b.id)));
    let keep = *sorted.first()?;
    let mut merged = keep.clone();
    take_newest(&mut merged, &sorted);
    let mut notes = String::new();
    for e in sorted.iter().filter(|e| !e.notes.is_empty()) {
        // Empty notes are in any others.
        let both = both_notes(&notes, &e.notes);
        replace(&mut notes, both);
    }
    replace(&mut merged.notes, notes);
    merged.alt_hosts = crate::vault::clean_alt_hosts(
        &merged.host,
        &sorted
            .iter()
            .flat_map(|e| e.alt_hosts.iter().cloned())
            .collect::<Vec<_>>(),
    );
    merged.id = keep.id.clone();
    merged.created_at = keep.created_at;
    Some(merged)
}
