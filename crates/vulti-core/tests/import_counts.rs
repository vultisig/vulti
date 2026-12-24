//! Imports and "changes from your other devices" counts across devices.
//!
//! Guards net-vault-bugs b2-05 (import into an empty vault said "already in
//! Vulti: 23"), b3-06/b5-22 (a 1500-login import), and b7-22 ("iPhone says
//! 135 changes, Android 68": late changes counted from the wrong time, or
//! twice). Which rows are new is planned by `password_import.rs` (its own
//! tests); here is what the core does with the saves an import makes.

mod common;

use common::{locked_save, login, save, setup, sync};
use std::collections::BTreeSet;
use vulti_core::device::changed_since;
use vulti_core::quick::normalize_host;
use vulti_core::rng::OsRng;
use vulti_core::sync::{accepted_save_id, VaultLog};
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

/// A password manager's export: 1500 rows, the same site under several
/// usernames and spellings (`www.`, a subdomain, capitals), and some rows
/// repeated word for word.
fn export(n: usize, at: u64) -> Vec<Entry> {
    (0..n)
        .map(|i| {
            let j = if i % 50 == 49 { i - 1 } else { i }; // a repeated row
            let site = format!("site{}.com", j / 3);
            let host = match j % 4 {
                0 => format!("www.{site}"),
                1 => format!("login.{site}"),
                2 => site.to_ascii_uppercase(),
                _ => site,
            };
            let mut e = login(
                &format!("row{i}"),
                &host,
                &format!("user{}", j % 3),
                &format!("pw{j}"),
                at,
            );
            if j % 5 == 0 {
                e.notes = format!("note {j}");
            }
            e
        })
        .collect()
}

fn key(e: &Entry) -> (String, String) {
    (normalize_host(&e.host).unwrap(), e.username.clone())
}

fn logins(entries: &[Entry]) -> BTreeSet<(String, String, String)> {
    entries
        .iter()
        .map(|e| {
            (
                normalize_host(&e.host).unwrap(),
                e.username.clone(),
                e.password.clone(),
            )
        })
        .collect()
}

fn import(vault: &VaultPublic, log: &mut VaultLog, rows: &[Entry]) {
    for e in rows {
        locked_save(vault, log, e);
    }
}

#[test]
fn an_import_into_an_empty_vault_is_all_new_and_twice_adds_nothing() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    let rows = export(1500, 100);
    let distinct: BTreeSet<_> = rows.iter().map(key).collect();
    assert!(distinct.len() < rows.len(), "the file repeats some rows");

    import(&vault, &mut log, &rows);
    let got = unlocked
        .reconcile(&vault, &mut log, 200, &mut OsRng)
        .unwrap();
    // Nothing is "already in Vulti" in an empty vault: no save waits for
    // review as a change to an existing login, none is dropped.
    assert_eq!(got.pending.len(), 0, "{:?}", got.pending.first());
    assert_eq!(got.dropped, 0);
    assert_eq!(got.accepted, distinct.len());
    assert_eq!(got.entries.len(), distinct.len());
    assert_eq!(logins(&got.entries), logins(&rows));
    let with_notes = got.entries.iter().filter(|e| !e.notes.is_empty()).count();
    assert_eq!(
        with_notes,
        rows.iter()
            .filter(|e| !e.notes.is_empty())
            .map(key)
            .collect::<BTreeSet<_>>()
            .len()
    );

    // The same file again: nothing new, nothing to review, nothing changed.
    let before = got.entries;
    import(&vault, &mut log, &export(1500, 300));
    let again = unlocked
        .reconcile(&vault, &mut log, 400, &mut OsRng)
        .unwrap();
    assert_eq!(
        (again.accepted, again.pending.len(), again.dropped),
        (0, 0, 0)
    );
    assert_eq!(again.entries, before);
}

/// The same file imported on two devices before they sync, each read by
/// its own unlocked session: one entry per login once they meet.
#[test]
fn the_same_import_on_two_devices_gives_one_entry_per_login() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    import(&vault, &mut mac, &export(300, 100));
    import(&vault, &mut phone, &export(300, 150));
    unlocked
        .reconcile(&vault, &mut mac, 200, &mut OsRng)
        .unwrap();
    unlocked
        .reconcile(&vault, &mut phone, 250, &mut OsRng)
        .unwrap();
    sync(&vault, &mut mac, &mut phone);
    let a = unlocked
        .reconcile(&vault, &mut mac, 300, &mut OsRng)
        .unwrap();
    sync(&vault, &mut mac, &mut phone);
    let b = unlocked
        .reconcile(&vault, &mut phone, 300, &mut OsRng)
        .unwrap();
    assert_eq!(a.entries, b.entries);
    let keys: Vec<_> = a.entries.iter().map(key).collect();
    let distinct: BTreeSet<_> = keys.iter().cloned().collect();
    assert_eq!(keys.len(), distinct.len(), "no login twice");
    assert!(a.pending.is_empty());
}

/// The apps save an import made while unlocked as new entries with ids of
/// their own, having left out what their own vault already holds. Two
/// devices that import the same file before they sync each find nothing
/// to leave out, and the vault ends with every login twice.
#[test]
fn the_same_unlocked_import_on_two_devices_gives_one_entry_per_login() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    for (log, tag, at) in [(&mut mac, "m", 100), (&mut phone, "p", 150)] {
        for (i, e) in export(30, at).into_iter().enumerate() {
            save(
                &vault,
                &unlocked,
                log,
                &Entry {
                    id: format!("{tag}{i}"),
                    ..e
                },
            );
        }
    }
    sync(&vault, &mut mac, &mut phone);
    let got = unlocked
        .reconcile(&vault, &mut mac, 300, &mut OsRng)
        .unwrap();
    let keys: Vec<_> = got.entries.iter().map(key).collect();
    let distinct: BTreeSet<_> = keys.iter().cloned().collect();
    assert_eq!(keys.len(), distinct.len(), "no login twice");
}

/// Mac and iPhone are unlocked; the Pixel is locked and last saw the vault
/// at `SEEN`. What each unlocked device counts for the Pixel must not
/// depend on the order changes reached it or when it read them.
const SEEN: u64 = 1_000;

struct World {
    vault: VaultPublic,
    unlocked: UnlockedVault,
    mac: VaultLog,
    phone: VaultLog,
    pixel: VaultLog,
    /// The ids the Pixel's own locked saves get: its changes, not news.
    mine: Vec<String>,
}

fn world() -> World {
    let (vault, unlocked) = setup();
    let mut w = World {
        vault,
        unlocked,
        mac: VaultLog::default(),
        phone: VaultLog::default(),
        pixel: VaultLog::default(),
        mine: Vec::new(),
    };
    // Before the Pixel last saw the vault.
    for i in 1..=5 {
        let mut e = login(
            &format!("e{i}"),
            &format!("old{i}.com"),
            "me",
            "pw",
            100 * i,
        );
        e.notes = format!("n{i}");
        save(&w.vault, &w.unlocked, &mut w.mac, &e);
    }
    w.unlocked
        .reconcile(&w.vault, &mut w.mac, 600, &mut OsRng)
        .unwrap();
    sync(&w.vault, &mut w.mac, &mut w.phone);
    sync(&w.vault, &mut w.mac, &mut w.pixel);
    w
}

fn count(w: &World, log: &mut VaultLog, now: u64) -> u32 {
    let got = w
        .unlocked
        .reconcile(&w.vault, log, now, &mut OsRng)
        .unwrap();
    changed_since(&got.entries, SEEN, &w.mine)
}

/// The changes, made on their own devices. Returns the locked saves that
/// still have to travel: (the device holding them, its log).
fn changes(w: &mut World) -> (VaultLog, VaultLog) {
    let v = &w.vault;
    let u = &w.unlocked;
    // Mac edits e1 twice (one change, on two lines of the log), and
    // deletes e2 (no live entry: not counted).
    let e1 = login("e1", "old1.com", "me", "pw-a", 1_100);
    save(
        v,
        u,
        &mut w.mac,
        &Entry {
            notes: "n1".into(),
            ..e1.clone()
        },
    );
    save(
        v,
        u,
        &mut w.mac,
        &Entry {
            notes: "n1".into(),
            password: "pw-b".into(),
            updated_at: 1_200,
            ..e1
        },
    );
    save(
        v,
        u,
        &mut w.mac,
        &Entry {
            deleted: true,
            ..login("e2", "", "", "", 1_300)
        },
    );
    // iPhone adds a login.
    save(
        v,
        u,
        &mut w.phone,
        &login("e6", "new.com", "me", "pw", 1_150),
    );
    // The Pixel's own locked save: its change, never news to it.
    let mine = login("p1", "pixel.com", "me", "pw", 1_250);
    let sealed = v.seal_entry(&mine, &mut OsRng).unwrap();
    w.mine.push(accepted_save_id(&mine, &sealed));
    assert!(w.pixel.add(&sealed));
    // A watch, locked, saves a new login after the Pixel locked (news),
    // and one before (not news, however late it arrives).
    let mut watch = VaultLog::default();
    locked_save(v, &mut watch, &login("w1", "watch.com", "me", "pw", 1_260));
    let mut late = VaultLog::default();
    locked_save(v, &mut late, &login("w0", "early.com", "me", "pw", 900));
    (watch, late)
}

#[test]
fn every_device_counts_the_same_changes_once_whatever_the_order() {
    // e1 (edited twice), e6, the watch's login.
    const NEWS: u32 = 3;

    // World A: everything meets in one order, read early.
    let mut a = world();
    let (mut watch, mut late) = changes(&mut a);
    sync(&a.vault, &mut a.mac, &mut watch);
    sync(&a.vault, &mut a.mac, &mut a.pixel);
    sync(&a.vault, &mut a.mac, &mut a.phone);
    let mac_early = count(&a, &mut a.mac.clone(), 1_400);
    sync(&a.vault, &mut a.phone, &mut late);
    sync(&a.vault, &mut a.mac, &mut a.phone);
    let (mut mac, mut phone) = (a.mac.clone(), a.phone.clone());
    let at_mac = count(&a, &mut mac, 1_500);
    let at_phone = count(&a, &mut phone, 9_000);
    assert_eq!(
        mac_early, NEWS,
        "the late save from before {SEEN} is not news"
    );
    assert_eq!((at_mac, at_phone), (NEWS, NEWS));

    // World B: the reverse order, partial deliveries, read much later.
    let mut b = world();
    let (mut watch, mut late) = changes(&mut b);
    // The phone hears the late save first and reads it long after.
    sync(&b.vault, &mut b.phone, &mut late);
    let phone_first = count(&b, &mut b.phone.clone(), 50_000);
    // The Pixel's link to the phone drops part way.
    let parts = b.pixel.delta_for(&b.phone.summary()).split(1);
    b.phone.apply(&b.vault, &parts[0]).unwrap();
    sync(&b.vault, &mut b.phone, &mut watch);
    sync(&b.vault, &mut b.phone, &mut b.mac);
    sync(&b.vault, &mut b.phone, &mut b.pixel);
    sync(&b.vault, &mut b.phone, &mut b.mac);
    let mut phone = b.phone.clone();
    let mut mac = b.mac.clone();
    let at_phone = count(&b, &mut phone, 60_000);
    let at_mac = count(&b, &mut mac, 2_000);
    assert_eq!(
        phone_first, 1,
        "only the phone's own new login so far: {phone_first}"
    );
    assert_eq!((at_mac, at_phone), (NEWS, NEWS));

    // Both worlds end with the same vault, dated the same.
    let read = |w: &World, log: &mut VaultLog| -> Vec<(String, u64)> {
        w.unlocked
            .reconcile(&w.vault, log, 99_999, &mut OsRng)
            .unwrap()
            .entries
            .into_iter()
            .map(|e| (format!("{}/{}", e.host, e.password), e.updated_at))
            .collect()
    };
    let mut am = a.mac.clone();
    assert_eq!(read(&a, &mut am), read(&b, &mut mac));
}
