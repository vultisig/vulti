//! The activity log against damaged records, hostile boxes and clocks gone
//! wrong.

mod common;

use common::setup;
use vulti_core::activity::{self, events_of, kind, record_entry, Event};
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
