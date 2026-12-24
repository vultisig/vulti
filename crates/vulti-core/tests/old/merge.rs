//! merge.rs as it was at 336499a, the merge released apps have: what the
//! mixed-fleet tests (merge.rs) run beside the current one. Never edited.
//!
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
//! [`UnlockedVault::reconcile`]: vulti_core::vault::UnlockedVault::reconcile

use std::collections::BTreeMap;
use vulti_core::vault::{Entry, PastPassword, PASSWORD_HISTORY};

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

fn take(to: &mut Entry, from: &Entry, field: &str) {
    match field {
        "host" => to.host = from.host.clone(),
        "username" => to.username = from.username.clone(),
        "password" => to.password = from.password.clone(),
        "notes" => to.notes = from.notes.clone(),
        "quick" => to.quick = from.quick,
        "totp" => to.totp = from.totp.clone(),
        "passkey" => to.passkey = from.passkey.clone(),
        "item" => to.item = from.item.clone(),
        "file" => to.file = from.file.clone(),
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
/// logins carries no stamps at all).
pub fn stamp(e: &Entry, field: &str) -> u64 {
    e.stamps.get(field).copied().unwrap_or(e.updated_at)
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
    if entry.deleted || vulti_core::activity::record_device(&entry.id).is_some() {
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

/// A total order on versions, the same on every device, for a field whose
/// stamps tie: the newer version, then its content.
fn tiebreak(e: &Entry) -> (u64, String) {
    (e.updated_at, serde_json::to_string(e).unwrap_or_default())
}

/// The passwords `versions` held that `merged` does not, newest first, in
/// its history: none is lost to a merge.
fn merged_history(merged: &Entry, versions: &[&Entry]) -> Vec<PastPassword> {
    let mut all: Vec<PastPassword> = Vec::new();
    for v in versions {
        all.extend(v.password_history.iter().cloned());
        if !v.password.is_empty() && v.password != merged.password {
            all.push(PastPassword {
                password: v.password.clone(),
                replaced_at: stamp(merged, "password"),
            });
        }
    }
    all.sort_by(|a, b| {
        b.replaced_at
            .cmp(&a.replaced_at)
            .then_with(|| a.password.cmp(&b.password))
    });
    let mut seen = std::collections::BTreeSet::new();
    all.retain(|p| {
        !p.password.is_empty() && p.password != merged.password && seen.insert(p.password.clone())
    });
    all.truncate(PASSWORD_HISTORY);
    if merged.file.is_some() {
        all.clear();
    }
    all
}

/// The merge of `newest` (the version that wins by date) with the other
/// versions of the entry, field by field: `None` when every field of
/// `newest` already is the newest change of it. A deleted `newest` wins whole; deleted others are older than
/// it and lose. Every device merging the same versions gets the same
/// entry, whatever order they arrived in.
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
    let mut merged = newest.clone();
    let mut stamps = BTreeMap::new();
    for f in FIELDS {
        let best = versions
            .iter()
            .max_by(|a, b| {
                stamp(a, f)
                    .cmp(&stamp(b, f))
                    .then_with(|| tiebreak(a).cmp(&tiebreak(b)))
            })
            .expect("versions is never empty");
        take(&mut merged, best, f);
        stamps.insert(f.to_string(), stamp(best, f));
    }
    merged.stamps = stamps;
    merged.created_at = versions
        .iter()
        .map(|v| v.created_at)
        .filter(|&c| c != 0)
        .min()
        .unwrap_or(0);
    merged.password_history = merged_history(&merged, &versions);
    // Written only when a field of `newest` is not the newest change of
    // it: one version made from another (a later edit on the same device,
    // a login taken in and then edited) is not merged again.
    let unchanged = FIELDS.iter().all(|f| same(&merged, newest, f));
    (!unchanged).then_some(merged)
}

/// Notes `a` and `b` as one: both kept, unless one already holds the other.
fn both_notes(a: &str, b: &str) -> String {
    if a.contains(b) {
        a.to_owned()
    } else if b.contains(a) {
        b.to_owned()
    } else {
        format!("{a}\n\n{b}")
    }
}

/// One login from `logins`, entries for the same site, username and
/// password added apart (the same file imported on two devices before they
/// synced). The first (the oldest, the one kept) takes, field by field, the
/// newest change of any; notes that differ are kept, both. Every device
/// gets the same entry.
pub fn combine(logins: &[Entry]) -> Entry {
    let mut sorted: Vec<&Entry> = logins.iter().collect();
    sorted.sort_by(|a, b| (a.created_at, &a.id).cmp(&(b.created_at, &b.id)));
    let keep = sorted[0];
    let mut merged = keep.clone();
    let mut stamps = BTreeMap::new();
    for f in FIELDS {
        let best = sorted
            .iter()
            .max_by(|a, b| {
                stamp(a, f)
                    .cmp(&stamp(b, f))
                    .then_with(|| tiebreak(a).cmp(&tiebreak(b)))
            })
            .expect("logins is never empty");
        take(&mut merged, best, f);
        stamps.insert(f.to_string(), stamp(best, f));
    }
    let mut notes = String::new();
    for e in &sorted {
        if !e.notes.is_empty() {
            notes = if notes.is_empty() {
                e.notes.clone()
            } else {
                both_notes(&notes, &e.notes)
            };
        }
    }
    merged.notes = notes;
    merged.alt_hosts = vulti_core::vault::clean_alt_hosts(
        &merged.host,
        &sorted
            .iter()
            .flat_map(|e| e.alt_hosts.iter().cloned())
            .collect::<Vec<_>>(),
    );
    merged.id = keep.id.clone();
    merged.created_at = keep.created_at;
    merged.stamps = stamps;
    merged.password_history = merged_history(&merged, &sorted);
    merged
}
