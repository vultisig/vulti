//! The vault log against damage, hostile devices and clocks gone wrong: what
//! one device, one damaged file or one old message can do to the others.

mod common;

use common::{locked_save, login, save, setup};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Merge, Reconciled, Resolution, VaultLog};
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

const NOW: u64 = 1_800_000_000;

fn read(v: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog, now: u64) -> Reconciled {
    u.reconcile(v, log, now, &mut OsRng).unwrap()
}

/// Every record of `log`, opened.
fn records(u: &UnlockedVault, log: &VaultLog) -> Vec<Entry> {
    log.delta_for(&Default::default())
        .records
        .iter()
        .map(|r| u.open_entry(&hex::decode(r).unwrap()).unwrap())
        .collect()
}

/// The deletion markers in `log`.
fn markers(u: &UnlockedVault, log: &VaultLog) -> Vec<Entry> {
    let mut all = records(u, log);
    all.retain(|e| e.deleted);
    all
}

fn code(secret: &str) -> Option<vulti_core::totp::Totp> {
    let uri = format!("otpauth://totp/x?secret={secret}");
    Some(vulti_core::totp::parse_otpauth(&uri).unwrap())
}

/// A locked Edit of `e` that names `changes`.
fn edit(e: &Entry, changes: &[&str], at: u64) -> Entry {
    Entry {
        edit_of: Some(e.username.clone()),
        changes: changes.iter().map(|c| c.to_string()).collect(),
        keeps_password: !changes.contains(&"password"),
        updated_at: at,
        ..e.clone()
    }
}

/// A login dated by a clock at the end of its range: nothing panics, wraps or
/// is lost, and a held save that cannot be newer than it stays held.
#[test]
fn a_login_dated_at_the_end_of_time_stops_nothing() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let end = login("a", "bank.com", "al", "pw", u64::MAX);
    save(&v, &u, &mut log, &end);
    let mut new = end.clone();
    new.password = "newer".into();
    locked_save(&v, &mut log, &edit(&new, &["password"], NOW));
    let got = read(&v, &u, &mut log, NOW);
    let record = got.pending[0].record.clone();
    let update = Resolution::Update {
        entry_id: "a".into(),
    };
    assert!(u
        .resolve(&v, &mut log, &record, update, NOW, &mut OsRng)
        .is_err());
    let got = read(&v, &u, &mut log, NOW);
    assert_eq!((got.entries.len(), got.pending.len()), (1, 1));
    assert_eq!(got.entries[0].password, "pw");

    // Its label, set at once by a locked Edit.
    let mut labelled = end.clone();
    labelled.label = "work".into();
    locked_save(&v, &mut log, &edit(&labelled, &["label"], NOW));
    assert_eq!(read(&v, &u, &mut log, NOW).entries.len(), 1);

    // A record several devices write, merged by the app's own function.
    for name in ["x", "y"] {
        save(&v, &u, &mut log, &login("own", "", name, "", u64::MAX));
    }
    let merge = Merge {
        id: "own",
        merge: &|newest, _| {
            let both = "x+y".to_owned();
            (newest.username != both).then(|| Entry {
                username: both,
                ..newest.clone()
            })
        },
    };
    u.reconcile_merging(&v, &mut log, NOW, &mut OsRng, Some(&merge))
        .unwrap();
}

/// A save for a login that was deleted at the end of time cannot be newer
/// than the deletion: it becomes a login of its own instead of being lost.
#[test]
fn a_locked_save_over_a_deletion_at_the_end_of_time_is_kept() {
    let (v, u) = setup();
    for _ in 0..8 {
        let mut log = VaultLog::default();
        locked_save(&v, &mut log, &login("x", "bank.com", "al", "one", 10));
        let id = read(&v, &u, &mut log, NOW).entries[0].id.clone();
        let marker = Entry {
            id,
            deleted: true,
            updated_at: u64::MAX,
            ..Entry::default()
        };
        save(&v, &u, &mut log, &marker);
        locked_save(&v, &mut log, &login("y", "bank.com", "al", "two", 20));
        for _ in 0..3 {
            let got = read(&v, &u, &mut log, NOW);
            assert_eq!(got.entries.len(), 1, "the save is there");
            assert_eq!(got.entries[0].password, "two");
        }
    }
}
