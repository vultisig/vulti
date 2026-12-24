//! The activity log against damaged records, hostile boxes and clocks gone
//! wrong.

mod common;

use common::setup;
use vulti_core::activity::{self, events_of, kind, read_record, record_entry, ActivityBox, Event};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

const NOW: u64 = 1_800_000_000;

fn ev(k: &str, name: &str, at: u64) -> Event {
    Event::new(k, "", name, 0, at, &mut OsRng)
}

fn write(u: &UnlockedVault, v: &VaultPublic, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&u.seal_entry(v, e, &mut OsRng).unwrap()));
}

/// Adds `events` on device 1 and gives what the vault then shows.
fn add(u: &UnlockedVault, v: &VaultPublic, log: &mut VaultLog, events: Vec<Event>) -> Vec<Event> {
    activity::add(u, v, log, 1, events, NOW, &mut OsRng).unwrap();
    events_of(&u.reconcile(v, log, NOW, &mut OsRng).unwrap().entries)
}

/// This device's record, and the decoy's, dated by a clock at the end of its
/// range: nothing panics, and the date does not start again at 0.
#[test]
fn a_record_dated_at_the_end_of_time_stops_nothing() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let old = record_entry(1, &[ev(kind::UNLOCK, "Mac", 5)], u64::MAX);
    write(&u, &v, &mut log, &old);
    let entries = u.reconcile(&v, &mut log, NOW, &mut OsRng).unwrap().entries;
    let new = vec![ev(kind::UNLOCK, "Phone", NOW)];
    let wrote = activity::add_to(&u, &v, &mut log, &entries, 1, new, NOW, &mut OsRng)
        .unwrap()
        .unwrap();
    assert_eq!(wrote.updated_at, u64::MAX);
}

/// A box is sealed to a public key, so one device, stolen or not, can fill
/// its own with events dated years ahead. They used to be the newest for
/// ever: no event of any device after them was kept.
#[test]
fn events_dated_ahead_do_not_push_out_the_real_ones() {
    let (v, u) = setup();
    let mut hostile = ActivityBox::new(&mut OsRng);
    for i in 0..activity::BOX_CELLS as u64 {
        let e = Event::new(kind::GET, "x.example", "", 0, u64::MAX - i, &mut OsRng);
        hostile.record(&v, &e, &[], &mut OsRng).unwrap();
    }
    let mut log = VaultLog::default();
    add(&u, &v, &mut log, hostile.open(&u, 3));
    let shown = add(
        &u,
        &v,
        &mut log,
        vec![ev(kind::UNLOCK, "Stolen phone", NOW)],
    );
    assert_eq!(shown[0].name, "Stolen phone", "first, and kept");
    // As many real ones as fit, and the oldest go first, as ever.
    let real = (0..100).map(|i| ev(kind::UNLOCK, "Mac", NOW - 200 + i));
    let shown = add(&u, &v, &mut log, real.collect());
    assert!(shown.iter().take(20).all(|e| e.at <= NOW));
    let entries = u.reconcile(&v, &mut log, NOW, &mut OsRng).unwrap().entries;
    let (_, kept) = entries.iter().find_map(read_record).unwrap();
    assert!(kept.iter().all(|e| e.at <= NOW));
}

/// A device whose clock is a little ahead, or that thinks it is 1970, still
/// keeps events, newest first.
#[test]
fn a_clock_that_is_off_loses_no_events() {
    let ahead = [
        ev(kind::UNLOCK, "b", NOW + 3_600),
        ev(kind::UNLOCK, "a", NOW),
    ];
    let names = |e: &Entry| -> Vec<String> {
        let (_, kept) = read_record(e).unwrap();
        kept.into_iter().map(|e| e.name).collect()
    };
    assert_eq!(names(&record_entry(1, &ahead, NOW)), ["b", "a"]);
    assert_eq!(names(&record_entry(1, &ahead, 60)), ["b", "a"]);
}
