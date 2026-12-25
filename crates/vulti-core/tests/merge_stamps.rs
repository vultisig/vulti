//! What a save says it changed, when the session wrote the version before it
//! by itself: a merge (SPEC.md 6.34).

mod common;

use common::{create, dkg_k, locked_save, login, repassword, save, setup, sync, unlock, MEMBERS};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Reconciled, VaultLog};
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

const NOW: u64 = 1_800_000_000;

fn read(v: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog, now: u64) -> Reconciled {
    u.reconcile(v, log, now, &mut OsRng).unwrap()
}

/// One device changes a login's password, another its notes; the user then
/// sets its label on a device that has merged the two. Only the label
/// changed there: a password that a third device set in between is newer
/// than the merged one, and stays.
#[test]
fn a_save_after_a_merge_changes_only_what_it_changes() {
    let (s, k) = dkg_k(&MEMBERS);
    let v = create(&s, &k).0;
    let session = || unlock(&v, &s[0], &s[1]);
    let edit = |log: &mut VaultLog, at: u64, change: &dyn Fn(&Entry) -> Entry| {
        let u = session();
        let shown = read(&v, &u, log, NOW + 1).entries.remove(0);
        let new = Entry {
            updated_at: NOW + at,
            ..change(&shown)
        };
        save(&v, &u, log, &new);
    };
    for (password_at, notes_at) in [(20, 21), (21, 20)] {
        for reads in 1..=2 {
            let mut one = VaultLog::default();
            let base = login("a", "bank.com", "al", "pw", NOW);
            save(&v, &session(), &mut one, &base);
            let (mut two, mut three) = (one.clone(), one.clone());
            edit(&mut one, password_at, &|e| repassword(e, "old", NOW));
            edit(&mut two, notes_at, &|e| Entry {
                notes: "note".into(),
                ..e.clone()
            });
            edit(&mut three, 30, &|e| repassword(e, "new", NOW + 30));

            sync(&v, &mut one, &mut two);
            let u = session();
            let mut shown = read(&v, &u, &mut one, NOW + 25);
            if reads == 2 {
                shown = read(&v, &u, &mut one, NOW + 25);
            }
            let e = shown.entries.remove(0);
            assert_eq!((&*e.password, &*e.notes), ("old", "note"));
            let labelled = Entry {
                label: "work".into(),
                updated_at: NOW + 40,
                ..e
            };
            save(&v, &u, &mut one, &labelled);

            sync(&v, &mut one, &mut three);
            for log in [&mut one, &mut three] {
                let e = read(&v, &session(), log, NOW + 50).entries.remove(0);
                let what = format!("password at {password_at}, notes at {notes_at}, read {reads}");
                assert_eq!((&*e.notes, &*e.label), ("note", "work"), "{what}");
                assert_eq!(e.password, "new", "{what}");
            }
        }
    }
}

/// The same for a label that a locked Edit sets in the very read that merges.
#[test]
fn a_locked_label_read_with_a_merge_changes_only_the_label() {
    let (v, u) = setup();
    let mut one = VaultLog::default();
    let base = login("a", "bank.com", "al", "pw", NOW);
    save(&v, &u, &mut one, &base);
    read(&v, &u, &mut one, NOW + 1);
    let (mut two, mut three) = (one.clone(), one.clone());
    save(&v, &u, &mut one, &repassword(&base, "old", NOW + 20));
    let noted = Entry {
        notes: "note".into(),
        updated_at: NOW + 21,
        ..base.clone()
    };
    save(&v, &u, &mut two, &noted);
    save(&v, &u, &mut three, &repassword(&base, "new", NOW + 30));
    sync(&v, &mut one, &mut two);
    let labelled = Entry {
        label: "work".into(),
        ..base.clone()
    };
    let edit = Entry {
        edit_of: Some("al".into()),
        changes: vec!["label".into()],
        keeps_password: true,
        updated_at: NOW + 22,
        ..labelled
    };
    locked_save(&v, &mut one, &edit);
    let e = read(&v, &u, &mut one, NOW + 40).entries.remove(0);
    assert_eq!(
        (&*e.password, &*e.notes, &*e.label),
        ("old", "note", "work")
    );
    sync(&v, &mut one, &mut three);
    let e = read(&v, &u, &mut three, NOW + 50).entries.remove(0);
    assert_eq!(
        (&*e.password, &*e.notes, &*e.label),
        ("new", "note", "work")
    );
}

/// A released app dates what another device had by its own next save. Such a
/// time still beats an earlier real change here, as between two released
/// apps, and this app no longer beats it by a time as wrong. The password
/// that loses is in the login's history.
#[test]
fn known_limitation_a_released_apps_too_late_time_still_wins() {
    let (s, k) = dkg_k(&MEMBERS);
    let v = create(&s, &k).0;
    let session = || unlock(&v, &s[0], &s[1]);
    let u = session();
    let mut one = VaultLog::default();
    let base = login("a", "bank.com", "al", "pw", NOW);
    save(&v, &u, &mut one, &base);
    read(&v, &u, &mut one, NOW + 1);
    let mut two = one.clone();
    save(&v, &u, &mut one, &repassword(&base, "newer", NOW + 20));
    let noted = Entry {
        notes: "note".into(),
        updated_at: NOW + 21,
        ..base.clone()
    };
    save(&v, &u, &mut two, &noted);
    let mut released = two.clone();
    // Each field dated by the save: a session that has read nothing does that.
    let late = Entry {
        updated_at: NOW + 35,
        ..noted
    };
    save(&v, &session(), &mut released, &late);

    sync(&v, &mut one, &mut two);
    let e = read(&v, &u, &mut one, NOW + 25).entries.remove(0);
    let labelled = Entry {
        label: "work".into(),
        updated_at: NOW + 40,
        ..e
    };
    save(&v, &u, &mut one, &labelled);
    sync(&v, &mut one, &mut released);
    let e = read(&v, &u, &mut one, NOW + 50).entries.remove(0);
    assert_eq!((&*e.password, &*e.notes, &*e.label), ("pw", "note", "work"));
    assert!(e.password_history.iter().any(|p| p.password == "newer"));
}
