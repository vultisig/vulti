//! Activity: the locked box and the activity records (`vulti_core::activity`).

mod common;

use common::{shares, unlock};
use vulti_core::activity::{
    self, events_of, kind, logins_of, read_record, record_entry, ActivityBox, Event, BOX_CELLS,
    BOX_SIZE, MAX_SHOWN,
};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

/// A real vault, its decoy, and the decoy opened by two devices (as with a
/// wrong name), not through the real vault.
struct Vaults {
    real: VaultPublic,
    real_u: UnlockedVault,
    decoy: VaultPublic,
    decoy_u: UnlockedVault,
}

fn vaults() -> Vaults {
    let s = shares();
    let group = &s[0].public.group_public;
    let (real, real_u) = VaultPublic::create_unlocked(group, &mut OsRng).unwrap();
    let decoy = real_u.create_decoy(group, &mut OsRng).unwrap();
    let decoy_u = unlock(&decoy, &s[0], &s[1]);
    Vaults {
        real,
        real_u,
        decoy,
        decoy_u,
    }
}

fn login(id: &str, host: &str, user: &str, pw: &str) -> Entry {
    common::login(id, host, user, pw, 1)
}

fn ev(k: &str, site: &str, name: &str, at: u64) -> Event {
    Event::new(k, site, name, 0, at, &mut OsRng)
}

fn l(site: &str, u: &str, p: &str) -> (String, String, String) {
    (site.into(), u.into(), p.into())
}

fn kinds(events: &[Event]) -> Vec<String> {
    events
        .iter()
        .map(|e| format!("{} {}", e.kind, e.site))
        .collect()
}

#[test]
fn locked_events_are_readable_only_by_an_unlocked_vault() {
    let v = vaults();
    let mut b = ActivityBox::new(&mut OsRng);
    assert_eq!(b.to_bytes().len(), BOX_SIZE);
    let empty = b.to_bytes();

    // Recorded with public keys only, as a locked device does.
    b.record(
        &v.real,
        &ev(kind::GET, "westpac.com.au", "", 100),
        &[l("westpac.com.au", "me", "pw")],
        &mut OsRng,
    )
    .unwrap();
    b.record(
        &v.real,
        &ev(kind::GET_REFUSED, "", "", 101),
        &[],
        &mut OsRng,
    )
    .unwrap();
    b.record(
        &v.real,
        &ev(kind::ADD, "new.example", "", 102),
        &[],
        &mut OsRng,
    )
    .unwrap();
    let bytes = b.to_bytes();
    assert_eq!(bytes.len(), BOX_SIZE, "the box never changes size");
    assert_ne!(bytes, empty);
    let text = String::from_utf8_lossy(&bytes);
    assert!(
        !text.contains("westpac") && !text.contains("get"),
        "nothing readable in the file"
    );

    // The real vault reads all three, with this device's id.
    let b = ActivityBox::from_bytes(&bytes).unwrap();
    let got = activity::newest(b.open(&v.real_u, 2));
    assert_eq!(
        kinds(&got),
        ["add new.example", "get_refused ", "get westpac.com.au"]
    );
    assert!(got.iter().all(|e| e.device == 2));

    // Until a real unlock has told the box the decoy's key, the decoy
    // vault reads nothing; afterwards it reads a refusal like the real one.
    assert!(b.open(&v.decoy_u, 2).is_empty());
    let mut b = b;
    assert!(b.set_decoy(&v.real_u, &v.decoy, &[]).unwrap());
    b.record(
        &v.real,
        &ev(kind::GET_REFUSED, "", "", 103),
        &[],
        &mut OsRng,
    )
    .unwrap();
    b.record(
        &v.real,
        &ev(kind::ADD, "other.example", "", 104),
        &[],
        &mut OsRng,
    )
    .unwrap();
    assert_eq!(kinds(&b.open(&v.decoy_u, 2)), ["get_refused "]);
    assert_eq!(b.open(&v.real_u, 2).len(), 5);

    // Another vault reads nothing.
    let s = shares();
    let (_, other) = VaultPublic::create_unlocked(&s[0].public.group_public, &mut OsRng).unwrap();
    assert!(b.open(&other, 2).is_empty());
}

#[test]
fn the_box_keeps_the_newest_cells_only() {
    let v = vaults();
    let mut b = ActivityBox::new(&mut OsRng);
    for i in 0..(BOX_CELLS as u64 + 40) {
        b.record(
            &v.real,
            &ev(kind::GET_NONE, "", "", 1000 + i),
            &[],
            &mut OsRng,
        )
        .unwrap();
        assert_eq!(b.to_bytes().len(), BOX_SIZE);
    }
    let got = b.open(&v.real_u, 1);
    assert_eq!(got.len(), BOX_CELLS);
    assert_eq!(
        got.iter().map(|e| e.at).min(),
        Some(1040),
        "the oldest were pushed out"
    );
}

#[test]
fn the_decoy_sees_gets_for_its_own_logins_only() {
    let v = vaults();
    let mut b = ActivityBox::new(&mut OsRng);
    let shown = [login("d1", "gmail.com", "me", "decoy-pw")];
    assert!(b
        .set_decoy(&v.real_u, &v.decoy, &logins_of(&shown))
        .unwrap());
    assert!(
        !b.set_decoy(&v.real_u, &v.decoy, &logins_of(&shown))
            .unwrap(),
        "same logins: no change"
    );
    // The decoy's own session cannot set it.
    assert!(b.set_decoy(&v.decoy_u, &v.decoy, &[]).is_err());

    b.record(
        &v.real,
        &ev(kind::GET, "gmail.com", "", 1),
        &[l("gmail.com", "me", "decoy-pw")],
        &mut OsRng,
    )
    .unwrap();
    b.record(
        &v.real,
        &ev(kind::GET, "bank.com", "", 2),
        &[l("bank.com", "me", "secret")],
        &mut OsRng,
    )
    .unwrap();
    // The same site and user with another password is not the decoy's login.
    b.record(
        &v.real,
        &ev(kind::FILL, "gmail.com", "", 3),
        &[l("gmail.com", "me", "real-pw")],
        &mut OsRng,
    )
    .unwrap();
    b.record(&v.real, &ev(kind::GET_NONE, "", "", 4), &[], &mut OsRng)
        .unwrap();

    let real = b.open(&v.real_u, 1);
    assert_eq!(real.len(), 4);
    let decoy = activity::newest(b.open(&v.decoy_u, 1));
    assert_eq!(kinds(&decoy), ["get_none ", "get gmail.com"]);
    // The same event in both has the same id.
    assert!(real.iter().any(|e| e.id == decoy[1].id));
}

#[test]
fn every_activity_record_seals_to_the_same_length() {
    let v = vaults();
    let mut sizes = std::collections::BTreeSet::new();
    let many: Vec<Event> = (0..300)
        .map(|i| ev(kind::GET, "a-rather-long-site-name.example.co.uk", "", i))
        .collect();
    for events in [
        vec![],
        vec![ev(kind::UNLOCK, "", "Test Phone", 5)],
        many.clone(),
    ] {
        let e = record_entry(1, &events, 10);
        sizes.insert(v.real_u.seal_entry(&v.real, &e, &mut OsRng).unwrap().len());
        sizes.insert(
            v.decoy_u
                .seal_entry(&v.decoy, &record_entry(3, &events, 99999), &mut OsRng)
                .unwrap()
                .len(),
        );
    }
    assert_eq!(sizes.len(), 1, "{sizes:?}");
    // The newest that fit are kept.
    let (_, kept) = read_record(&record_entry(1, &many, 10)).unwrap();
    assert!(kept.len() > 20 && kept.len() < many.len());
    assert_eq!(kept[0].at, 299);
    assert!(kept.windows(2).all(|w| w[0].at >= w[1].at));
}

#[test]
fn records_sync_and_every_device_sees_every_event() {
    let v = vaults();
    let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
    assert!(activity::add(
        &v.real_u,
        &v.real,
        &mut a,
        1,
        vec![ev(kind::UNLOCK, "", "Test Phone", 10)],
        10,
        &mut OsRng
    )
    .unwrap());
    assert!(activity::add(
        &v.real_u,
        &v.real,
        &mut b,
        2,
        vec![ev(kind::UNLOCK, "", "Mac", 10)],
        10,
        &mut OsRng
    )
    .unwrap());
    a.merge_from(&v.real, &b).unwrap();
    b.merge_from(&v.real, &a).unwrap();
    let ea = events_of(
        &v.real_u
            .reconcile(&v.real, &mut a, 11, &mut OsRng)
            .unwrap()
            .entries,
    );
    let eb = events_of(
        &v.real_u
            .reconcile(&v.real, &mut b, 11, &mut OsRng)
            .unwrap()
            .entries,
    );
    assert_eq!(ea.len(), 2);
    assert_eq!(ea, eb);
    let mut devices: Vec<u8> = ea.iter().map(|e| e.device).collect();
    devices.sort();
    assert_eq!(devices, [1, 2]);

    // The same event again writes nothing.
    let again = ea.clone();
    assert!(!activity::add(&v.real_u, &v.real, &mut a, 1, again, 12, &mut OsRng).unwrap());

    // A later write replaces the device's record: still one per device.
    assert!(activity::add(
        &v.real_u,
        &v.real,
        &mut a,
        1,
        vec![ev(kind::DEVICE_ADDED, "", "Backup", 20)],
        20,
        &mut OsRng
    )
    .unwrap());
    let entries = v
        .real_u
        .reconcile(&v.real, &mut a, 21, &mut OsRng)
        .unwrap()
        .entries;
    assert_eq!(
        entries
            .iter()
            .filter(|e| e.id.starts_with(activity::RECORD_PREFIX))
            .count(),
        2
    );
    assert_eq!(events_of(&entries)[0].line(), "Device added: Backup");

    // A locked device cannot write one: a proposal never becomes a record.
    let forged = record_entry(3, &[ev(kind::UNLOCK, "", "Nobody", 30)], 30);
    a.add(&v.real.seal_entry(&forged, &mut OsRng).unwrap());
    let entries = v
        .real_u
        .reconcile(&v.real, &mut a, 31, &mut OsRng)
        .unwrap()
        .entries;
    assert!(events_of(&entries).iter().all(|e| e.name != "Nobody"));
}

#[test]
fn the_shown_list_is_bounded() {
    let v = vaults();
    let mut log = VaultLog::default();
    for round in 0..5u64 {
        let batch: Vec<Event> = (0..50)
            .map(|i| ev(kind::GET_NONE, "", "", round * 100 + i))
            .collect();
        activity::add(
            &v.real_u,
            &v.real,
            &mut log,
            1,
            batch,
            1000 + round,
            &mut OsRng,
        )
        .unwrap();
    }
    let entries = v
        .real_u
        .reconcile(&v.real, &mut log, 2000, &mut OsRng)
        .unwrap()
        .entries;
    let shown = events_of(&entries);
    assert!(shown.len() <= MAX_SHOWN && shown.len() > 20);
    assert_eq!(shown[0].at, 449, "the newest survive");
    assert_eq!(
        entries
            .iter()
            .filter(|e| e.id.starts_with(activity::RECORD_PREFIX))
            .count(),
        1
    );
}

#[test]
fn the_decoy_gets_records_of_the_same_size_and_only_what_it_may_show() {
    let v = vaults();
    let (mut real_log, mut decoy_log) = (VaultLog::default(), VaultLog::default());
    let wanted = [login("d1", "gmail.com", "me", "pw")];
    let real_events = vec![
        ev(kind::UNLOCK, "", "Test Phone", 10),
        ev(kind::GET, "gmail.com", "", 11),
        ev(kind::GET, "bank.com", "", 12),
        ev(kind::ADD, "new.example", "", 13),
        ev(kind::SHARED, "", "Sam", 14),
        ev(kind::GET_REFUSED, "", "", 15),
        ev(kind::DECOY, "", "", 16),
    ];
    activity::add(
        &v.real_u,
        &v.real,
        &mut real_log,
        1,
        real_events,
        20,
        &mut OsRng,
    )
    .unwrap();
    activity::add(
        &v.real_u,
        &v.real,
        &mut real_log,
        2,
        vec![ev(kind::UNLOCK, "", "Mac", 10)],
        20,
        &mut OsRng,
    )
    .unwrap();

    // Someone opens the decoy with two devices. It also read a refused Get
    // from a box: that is the real vault's to read, not a decoy event.
    let opened = vec![
        ev(kind::UNLOCK, "", "Test Phone", 30),
        ev(kind::GET_REFUSED, "", "", 29),
    ];
    activity::add(
        &v.decoy_u,
        &v.decoy,
        &mut decoy_log,
        3,
        opened,
        30,
        &mut OsRng,
    )
    .unwrap();

    let got = activity::keep_decoy(
        &v.real_u,
        &v.real,
        &mut real_log,
        &v.decoy,
        &mut decoy_log,
        1,
        &wanted,
        40,
        &mut OsRng,
    )
    .unwrap();
    assert!(got.decoy_changed && got.real_changed);

    // The decoy: its own unlock, and copies of what it may show.
    let d_entries = v
        .decoy_u
        .reconcile(&v.decoy, &mut decoy_log, 41, &mut OsRng)
        .unwrap()
        .entries;
    let shown = events_of(&d_entries);
    let mut lines: Vec<String> = shown.iter().map(Event::line).collect();
    lines.sort();
    assert_eq!(
        lines,
        [
            "Get for gmail.com",
            "Get refused (too many tries)",
            "Get refused (too many tries)",
            "Unlocked with Mac",
            "Unlocked with Test Phone",
            "Unlocked with Test Phone"
        ]
    );
    assert!(shown.iter().all(|e| !e.in_decoy));

    // As many activity records as the real vault, sealed to the same length.
    let r_entries = v
        .real_u
        .reconcile(&v.real, &mut real_log, 41, &mut OsRng)
        .unwrap()
        .entries;
    let count = |es: &[Entry]| {
        es.iter()
            .filter(|e| e.id.starts_with(activity::RECORD_PREFIX))
            .count()
    };
    assert_eq!(count(&r_entries), 2);
    assert_eq!(
        count(&d_entries),
        3,
        "devices 1 and 2 from the real vault, 3 from the decoy"
    );

    // The owner sees what happened in the decoy.
    let real_shown = events_of(&r_entries);
    let from_decoy: Vec<&Event> = real_shown.iter().filter(|e| e.in_decoy).collect();
    assert_eq!(from_decoy.len(), 1);
    assert_eq!(
        from_decoy[0].line(),
        "In the decoy vault: Unlocked with Test Phone"
    );
    assert_eq!(from_decoy[0].device, 3);

    // Running it again changes nothing.
    let again = activity::keep_decoy(
        &v.real_u,
        &v.real,
        &mut real_log,
        &v.decoy,
        &mut decoy_log,
        1,
        &wanted,
        50,
        &mut OsRng,
    )
    .unwrap();
    assert_eq!(again, activity::DecoyActivity::default());

    // A record from device 3 in the real vault gives the decoy one too: the
    // two always hold the same number.
    activity::add(
        &v.real_u,
        &v.real,
        &mut real_log,
        3,
        vec![ev(kind::UNLOCK, "", "Mac", 60)],
        60,
        &mut OsRng,
    )
    .unwrap();
    activity::keep_decoy(
        &v.real_u,
        &v.real,
        &mut real_log,
        &v.decoy,
        &mut decoy_log,
        1,
        &wanted,
        61,
        &mut OsRng,
    )
    .unwrap();
    let r_entries = v
        .real_u
        .reconcile(&v.real, &mut real_log, 62, &mut OsRng)
        .unwrap()
        .entries;
    let d_entries = v
        .decoy_u
        .reconcile(&v.decoy, &mut decoy_log, 62, &mut OsRng)
        .unwrap()
        .entries;
    assert_eq!(count(&r_entries), count(&d_entries));
    // The decoy's copy of a real event does not come back as a decoy event.
    assert_eq!(
        events_of(&r_entries).iter().filter(|e| e.in_decoy).count(),
        1
    );
}

#[test]
fn rows_read_as_text() {
    let e = Event::new(kind::SAVES_TAKEN, "", "Sam", 3, 1, &mut OsRng);
    assert_eq!(e.line(), "Sam's saves taken in (3)");
    assert_eq!(
        Event::new(kind::GET, "westpac.com.au", "", 0, 1, &mut OsRng).line(),
        "Get for westpac.com.au"
    );
    for (kind, line) in [
        (kind::PASSKEY, "Passkey sign-in for westpac.com.au"),
        (kind::CODE_SHOWN, "2FA code shown for westpac.com.au"),
        (kind::CVV_SHOWN, "CVV shown for westpac.com.au"),
    ] {
        assert_eq!(Event::new(kind, "westpac.com.au", "", 0, 1, &mut OsRng).line(), line);
    }
    assert_eq!(
        Event::new("future_thing", "", "", 0, 1, &mut OsRng).line(),
        "future thing"
    );
    assert_eq!(
        Event::new(kind::DECOY, "", "", 1, 1, &mut OsRng).line(),
        "Decoy now shows 1 login"
    );
}
