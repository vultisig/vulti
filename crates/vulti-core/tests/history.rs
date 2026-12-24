//! Password history: earlier passwords travel inside the entry.

mod common;

use common::{save, setup, sync};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Resolution, Summary, VaultLog};
use vulti_core::vault::{Entry, PastPassword, UnlockedVault, PASSWORD_HISTORY};

/// A bank.com login first made at 1, last changed at `at`.
fn login(id: &str, pw: &str, at: u64) -> Entry {
    Entry {
        created_at: 1,
        ..common::login(id, "bank.com", "alice", pw, at)
    }
}

/// An unlocked edit as the apps make it: from the shown version, with the
/// history carried.
fn edit(previous: &Entry, pw: &str, now: u64) -> Entry {
    let mut e = Entry {
        password: pw.into(),
        updated_at: now,
        ..previous.clone()
    };
    e.carry_password_history(previous, now);
    e
}

fn past(h: &[PastPassword]) -> Vec<(&str, u64)> {
    h.iter()
        .map(|p| (p.password.as_str(), p.replaced_at))
        .collect()
}

/// Every record in the log, opened.
fn all_records(u: &UnlockedVault, log: &VaultLog) -> Vec<Entry> {
    log.delta_for(&Summary::default())
        .records
        .iter()
        .map(|r| u.open_entry(&hex::decode(r).unwrap()).unwrap())
        .collect()
}

#[test]
fn carrying_history_keeps_earlier_passwords_newest_first() {
    let a = login("a", "one", 10);
    let b = edit(&a, "two", 20);
    assert_eq!(past(&b.password_history), [("one", 20)]);
    // No change of password: nothing added.
    let same = edit(&b, "two", 30);
    assert_eq!(same.password_history, b.password_history);
    let c = edit(&b, "three", 40);
    assert_eq!(past(&c.password_history), [("two", 40), ("one", 20)]);
    // Back to an earlier password: it is current again, not history.
    let d = edit(&c, "one", 50);
    assert_eq!(past(&d.password_history), [("three", 50), ("two", 40)]);
    // Whatever history the edit came with is ignored.
    let mut forged = Entry {
        password: "four".into(),
        ..d.clone()
    };
    forged.password_history = vec![PastPassword {
        password: "planted".into(),
        replaced_at: 1,
    }];
    forged.carry_password_history(&d, 60);
    assert_eq!(
        past(&forged.password_history),
        [("one", 60), ("three", 50), ("two", 40)]
    );
    // At most PASSWORD_HISTORY, oldest dropped.
    let mut e = login("a", "p0", 0);
    for i in 1..=PASSWORD_HISTORY as u64 + 5 {
        e = edit(&e, &format!("p{i}"), 100 + i);
    }
    assert_eq!(e.password_history.len(), PASSWORD_HISTORY);
    assert_eq!(
        e.password_history[0].password,
        format!("p{}", PASSWORD_HISTORY + 4)
    );
    assert_eq!(e.password_history.last().unwrap().password, "p5");
    // A deletion marker and a file have none.
    let dead = Entry {
        deleted: true,
        ..c.clone()
    };
    let mut dead2 = dead.clone();
    dead2.carry_password_history(&c, 70);
    assert!(dead2.password_history.is_empty());
    // An older record without the field opens with an empty history.
    let old = r#"{"id":"x","host":"h.com","username":"u","password":"p","notes":"","quick":true,"updated_at":1}"#;
    let parsed: Entry = serde_json::from_str(old).unwrap();
    assert!(parsed.password_history.is_empty());
    // And an entry without history writes no field, so older apps read it unchanged.
    assert!(!serde_json::to_string(&a)
        .unwrap()
        .contains("password_history"));
}

#[test]
fn history_syncs_between_devices_with_the_entry() {
    let (vault, u) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    save(&vault, &u, &mut mac, &login("a", "one", 10));
    sync(&vault, &mut mac, &mut phone);
    let shown = u
        .reconcile(&vault, &mut mac, 15, &mut OsRng)
        .unwrap()
        .entries[0]
        .clone();
    save(&vault, &u, &mut mac, &edit(&shown, "two", 20));
    u.reconcile(&vault, &mut mac, 21, &mut OsRng).unwrap();
    sync(&vault, &mut mac, &mut phone);
    let on_phone = u
        .reconcile(&vault, &mut phone, 22, &mut OsRng)
        .unwrap()
        .entries[0]
        .clone();
    assert_eq!(on_phone.password, "two");
    assert_eq!(past(&on_phone.password_history), [("one", 20)]);
    // The phone changes it again; the Mac gets both earlier passwords.
    save(&vault, &u, &mut phone, &edit(&on_phone, "three", 30));
    u.reconcile(&vault, &mut phone, 31, &mut OsRng).unwrap();
    sync(&vault, &mut phone, &mut mac);
    let on_mac = u
        .reconcile(&vault, &mut mac, 32, &mut OsRng)
        .unwrap()
        .entries[0]
        .clone();
    assert_eq!(on_mac.password, "three");
    assert_eq!(past(&on_mac.password_history), [("two", 30), ("one", 20)]);
    // Reconcile retired the older versions: the log holds one record.
    assert_eq!(mac.len(), 1);
    assert_eq!(mac, phone);
}

#[test]
fn a_delete_drops_the_history_and_an_older_version_does_not_bring_it_back() {
    let (vault, u) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    let a = login("a", "one", 10);
    save(&vault, &u, &mut mac, &a);
    let b = edit(&a, "two", 20);
    save(&vault, &u, &mut mac, &b);
    u.reconcile(&vault, &mut mac, 21, &mut OsRng).unwrap();
    sync(&vault, &mut mac, &mut phone);
    // The phone, offline, changes the password again ...
    u.reconcile(&vault, &mut phone, 22, &mut OsRng).unwrap();
    save(&vault, &u, &mut phone, &edit(&b, "three", 25));
    u.reconcile(&vault, &mut phone, 26, &mut OsRng).unwrap();
    // ... while the Mac deletes the login (the app keeps the shown fields;
    // the marker must not keep the history).
    let marker = Entry {
        deleted: true,
        updated_at: 30,
        ..b.clone()
    };
    assert!(!marker.password_history.is_empty());
    save(&vault, &u, &mut mac, &marker);
    let got = u.reconcile(&vault, &mut mac, 31, &mut OsRng).unwrap();
    assert!(got.entries.is_empty());
    sync(&vault, &mut mac, &mut phone);
    for log in [&mut mac, &mut phone] {
        assert!(u
            .reconcile(&vault, log, 40, &mut OsRng)
            .unwrap()
            .entries
            .is_empty());
        let records = all_records(&u, log);
        assert_eq!(records.len(), 1);
        assert!(records[0].deleted && records[0].password_history.is_empty());
    }
}

#[test]
fn a_locked_device_cannot_write_history_and_an_approved_update_records_the_old_password() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "one", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let planted = vec![PastPassword {
        password: "planted".into(),
        replaced_at: 5,
    }];
    // A new login saved while locked, with a history: accepted without it.
    let new = Entry {
        host: "mail.example".into(),
        password_history: planted.clone(),
        ..login("x", "m", 12)
    };
    assert!(log.add(&vault.seal_entry(&new, &mut OsRng).unwrap()));
    // A change of the existing login saved while locked, with a history.
    let change = Entry {
        password_history: planted.clone(),
        ..login("y", "two", 13)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    let mail = got
        .entries
        .iter()
        .find(|e| e.host == "mail.example")
        .unwrap();
    assert!(mail.password_history.is_empty());
    assert_eq!(got.pending.len(), 1);
    let p = &got.pending[0];
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        30,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 31, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(bank.password, "two");
    assert_eq!(past(&bank.password_history), [("one", 30)]);
}

#[test]
fn an_approved_locked_edit_brings_its_second_factor() {
    use vulti_core::vault::SecondFactor;
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "one", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let sms = SecondFactor {
        method: "sms".into(),
        detail: "+1 555 0100".into(),
    };
    let change = Entry {
        edit_of: Some("alice".into()),
        second_factor: Some(sms.clone()),
        ..login("y", "two", 13)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    let p = &got.pending[0];
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        30,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 31, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(bank.password, "two");
    assert_eq!(bank.second_factor, Some(sms));
}

#[test]
fn a_locked_edit_of_only_the_second_factor_is_held_with_it() {
    use vulti_core::vault::SecondFactor;
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "one", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let email = SecondFactor {
        method: "email".into(),
        detail: "a@example.com".into(),
    };
    // Same password, username and notes: only the second factor changes.
    let change = Entry {
        edit_of: Some("alice".into()),
        second_factor: Some(email.clone()),
        ..login("y", "one", 13)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    assert_eq!(got.pending.len(), 1, "not dropped as nothing to change");
    assert_eq!(got.pending[0].second_factor, Some(email));
    // A locked Add of the same password names nothing to change.
    let add = Entry {
        second_factor: Some(SecondFactor::default()),
        ..login("z", "one", 14)
    };
    assert!(log.add(&vault.seal_entry(&add, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 21, &mut OsRng).unwrap();
    assert_eq!(
        got.pending.len(),
        1,
        "the Add is dropped: the login has its password"
    );
}

#[test]
fn a_locked_edit_that_left_the_password_keeps_the_logins_newer_one() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let first = login("a", "one", 10);
    save(&vault, &u, &mut log, &first);
    // The password changes on an unlocked device; the locked one still has "one".
    save(&vault, &u, &mut log, &edit(&first, "two", 20));
    u.reconcile(&vault, &mut log, 21, &mut OsRng).unwrap();
    // Locked: only the username and notes change; the form's password stays "one".
    let change = Entry {
        username: "alice2".into(),
        notes: "new notes".into(),
        edit_of: Some("alice".into()),
        keeps_password: true,
        ..login("y", "one", 15)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 30, &mut OsRng).unwrap();
    let p = &got.pending[0];
    assert!(p.keeps_password);
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        31,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 32, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (
            bank.username.as_str(),
            bank.password.as_str(),
            bank.notes.as_str()
        ),
        ("alice2", "two", "new notes")
    );
    assert!(!bank.keeps_password);
    assert_eq!(
        past(&bank.password_history),
        vec![("one", 20)],
        "no password change recorded"
    );

    // Left alone with nothing else changed: nothing to review.
    let same = Entry {
        username: "alice2".into(),
        notes: "new notes".into(),
        edit_of: Some("alice2".into()),
        keeps_password: true,
        ..login("z", "one", 40)
    };
    assert!(log.add(&vault.seal_entry(&same, &mut OsRng).unwrap()));
    assert!(u
        .reconcile(&vault, &mut log, 41, &mut OsRng)
        .unwrap()
        .pending
        .is_empty());
}

/// A locked edit changes only what it names (`changes`): the rest of the
/// login stays, whatever the edit carries for it. One from before `changes`
/// with a label or second factor (an older agent's, notes empty) keeps the
/// notes too.
#[test]
fn a_locked_edit_that_left_the_notes_keeps_the_logins_notes() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let first = Entry {
        notes: "recovery codes in the safe".into(),
        ..login("a", "one", 10)
    };
    save(&vault, &u, &mut log, &first);
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    // A new password only; the notes it carries (empty, as an agent sends) are not set.
    let change = Entry {
        edit_of: Some("alice".into()),
        changes: vec!["password".into()],
        ..login("y", "two", 15)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    let p = &got.pending[0];
    assert!(p.changes.password && !p.changes.notes && !p.changes.username);
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        21,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 22, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (bank.password.as_str(), bank.notes.as_str()),
        ("two", "recovery codes in the safe")
    );
    assert!(bank.changes.is_empty());

    // An older agent's label: notes empty, no changes named. Applied at once, notes kept.
    let label = Entry {
        edit_of: Some("alice".into()),
        label: "Finance".into(),
        ..login("z", "two", 30)
    };
    assert!(log.add(&vault.seal_entry(&label, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 31, &mut OsRng).unwrap();
    assert!(got.pending.is_empty(), "a label alone needs no review");
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (bank.label.as_str(), bank.notes.as_str()),
        ("finance", "recovery codes in the safe")
    );

    // An older agent's second factor with a new password: Update keeps the notes.
    let factor = Entry {
        edit_of: Some("alice".into()),
        second_factor: Some(vulti_core::vault::SecondFactor::default()),
        ..login("w", "three", 40)
    };
    assert!(log.add(&vault.seal_entry(&factor, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 41, &mut OsRng).unwrap();
    let p = &got.pending[0];
    assert!(p.changes.second_factor && !p.changes.notes);
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        42,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 43, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (bank.password.as_str(), bank.notes.as_str()),
        ("three", "recovery codes in the safe")
    );

    // Only the username, from a device whose copy is out of date: the
    // password and notes it carries are not put back.
    let rename = Entry {
        username: "alice2".into(),
        notes: "old notes".into(),
        edit_of: Some("alice".into()),
        changes: vec!["username".into()],
        ..login("u", "one", 45)
    };
    assert!(log.add(&vault.seal_entry(&rename, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 46, &mut OsRng).unwrap();
    let p = &got.pending[0];
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        47,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 48, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (
            bank.username.as_str(),
            bank.password.as_str(),
            bank.notes.as_str()
        ),
        ("alice2", "three", "recovery codes in the safe")
    );

    // An edit naming the notes, empty: they are removed.
    let clear = Entry {
        username: "alice2".into(),
        edit_of: Some("alice2".into()),
        changes: vec!["notes".into()],
        ..login("v", "three", 50)
    };
    assert!(log.add(&vault.seal_entry(&clear, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 51, &mut OsRng).unwrap();
    let p = &got.pending[0];
    assert!(p.changes.notes && !p.changes.password);
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        52,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 53, &mut OsRng).unwrap();
    assert_eq!(got.entries.iter().find(|e| e.id == "a").unwrap().notes, "");
}

/// An agent's note (`note_line`): Update adds the line under the login's
/// notes as they are then, not the agent's copy; a line already last is
/// nothing to review.
#[test]
fn a_note_line_is_added_under_the_logins_notes() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let first = Entry {
        notes: "pin 1234".into(),
        ..login("a", "one", 10)
    };
    save(&vault, &u, &mut log, &first);
    // The owner changes the notes after the agent's copy was made.
    save(
        &vault,
        &u,
        &mut log,
        &Entry {
            notes: "pin 9999".into(),
            updated_at: 12,
            ..first.clone()
        },
    );
    u.reconcile(&vault, &mut log, 13, &mut OsRng).unwrap();
    let note = Entry {
        notes: "pin 1234\n2FA is SMS".into(),
        note_line: "2FA is SMS".into(),
        edit_of: Some("alice".into()),
        changes: vec!["note_line".into()],
        ..login("y", "one", 15)
    };
    assert!(log.add(&vault.seal_entry(&note, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    let p = &got.pending[0];
    assert!(p.changes.note_line && !p.changes.notes && p.note_line == "2FA is SMS");
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        21,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 22, &mut OsRng).unwrap();
    assert_eq!(
        got.entries.iter().find(|e| e.id == "a").unwrap().notes,
        "pin 9999\n2FA is SMS"
    );
    // The same line again: already there, nothing to review.
    let again = Entry {
        id: "z".into(),
        ..note
    };
    assert!(log.add(&vault.seal_entry(&again, &mut OsRng).unwrap()));
    assert!(u
        .reconcile(&vault, &mut log, 30, &mut OsRng)
        .unwrap()
        .pending
        .is_empty());
    assert_eq!(vulti_core::vault::with_note_line("", " x "), "x");
}

/// A 2FA code saved while locked (`changes: ["totp"]`): Update puts it on
/// the login and changes nothing else; the same code again is nothing to
/// review; a quick store's piece is not a code and sets nothing.
#[test]
fn a_locked_edit_can_add_a_2fa_code() {
    use vulti_core::totp::Totp;
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let first = Entry {
        notes: "keep me".into(),
        ..login("a", "one", 10)
    };
    save(&vault, &u, &mut log, &first);
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let code = Totp::from_secret("JBSWY3DPEHPK3PXP", "Bank", "alice").unwrap();
    // The locked copy's notes are old: they are not put back.
    let add = Entry {
        notes: "old".into(),
        totp: Some(code.clone()),
        edit_of: Some("alice".into()),
        changes: vec!["totp".into()],
        ..login("y", "one", 15)
    };
    assert!(log.add(&vault.seal_entry(&add, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    let p = &got.pending[0];
    assert!(p.changes.totp && !p.changes.password && !p.changes.notes);
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        21,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 22, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        bank.totp.as_ref().map(|t| t.secret.as_str()),
        Some("JBSWY3DPEHPK3PXP")
    );
    assert_eq!(
        (bank.password.as_str(), bank.notes.as_str()),
        ("one", "keep me")
    );
    // The same code again: nothing to review.
    assert!(log.add(
        &vault
            .seal_entry(
                &Entry {
                    id: "z".into(),
                    ..add.clone()
                },
                &mut OsRng
            )
            .unwrap()
    ));
    assert!(u
        .reconcile(&vault, &mut log, 30, &mut OsRng)
        .unwrap()
        .pending
        .is_empty());
    // A piece only: not a code, nothing set.
    let piece = Entry {
        id: "w".into(),
        totp: Some(Totp {
            piece: 2,
            secret: "GEZDGNBVGY3TQOJQ".into(),
            ..code
        }),
        ..add
    };
    assert!(log.add(&vault.seal_entry(&piece, &mut OsRng).unwrap()));
    assert!(u
        .reconcile(&vault, &mut log, 31, &mut OsRng)
        .unwrap()
        .pending
        .is_empty());
}

/// A member's Retire (an agent's, SPEC.md 6.28): a locked edit carrying
/// `retired_at`. It waits as a pending save marked `retire`; Update retires
/// the login and changes nothing else; one for a login already retired, or
/// for no login, is dropped.
#[test]
fn a_member_retire_waits_and_retires_only_when_kept() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "one", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let retire = |id: &str, host: &str| Entry {
        edit_of: Some("alice".into()),
        retired_at: 13,
        ..common::login(id, host, "alice", "one", 13)
    };
    assert!(log.add(
        &vault
            .seal_entry(&retire("y", "bank.com"), &mut OsRng)
            .unwrap()
    ));
    // For a login that is not there: nothing, and not kept as a new login.
    assert!(log.add(
        &vault
            .seal_entry(&retire("z", "gone.example"), &mut OsRng)
            .unwrap()
    ));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    assert_eq!(got.accepted, 0);
    assert!(got.entries.iter().all(|e| e.host != "gone.example"));
    assert_eq!(got.pending.len(), 1);
    let p = got.pending[0].clone();
    assert!(p.retire);
    // Still in the list until the owner keeps it.
    assert_eq!(
        got.entries.iter().find(|e| e.id == "a").unwrap().retired_at,
        0
    );
    // Kept as new, it adds nothing.
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::AddAsNew,
        25,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 26, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 1);
    assert!(got.pending.is_empty());

    assert!(log.add(
        &vault
            .seal_entry(&retire("w", "bank.com"), &mut OsRng)
            .unwrap()
    ));
    let got = u.reconcile(&vault, &mut log, 27, &mut OsRng).unwrap();
    let p = got.pending[0].clone();
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        30,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 31, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(bank.retired_at, 30);
    assert_eq!(bank.password, "one");
    assert!(bank.password_history.is_empty());

    // Once retired, another Retire is dropped.
    assert!(log.add(
        &vault
            .seal_entry(&retire("v", "bank.com"), &mut OsRng)
            .unwrap()
    ));
    let got = u.reconcile(&vault, &mut log, 32, &mut OsRng).unwrap();
    assert!(got.pending.is_empty());
}

/// A label (SPEC.md 6.29): a locked Edit that changes only the label is
/// applied at once; one that also changes the password waits, and Update
/// brings its label.
#[test]
fn a_locked_label_is_applied_at_once_unless_it_changes_more() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "one", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let label = |id: &str, pw: &str, label: &str, at: u64| Entry {
        edit_of: Some("alice".into()),
        label: label.into(),
        ..login(id, pw, at)
    };
    assert!(log.add(
        &vault
            .seal_entry(&label("y", "one", "finance", 12), &mut OsRng)
            .unwrap()
    ));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    assert!(got.pending.is_empty(), "nothing to review");
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!((bank.label.as_str(), bank.updated_at), ("finance", 20));
    assert!(bank.password_history.is_empty());

    // With a new password: it waits, and Update brings the label.
    assert!(log.add(
        &vault
            .seal_entry(&label("z", "two", "work", 21), &mut OsRng)
            .unwrap()
    ));
    let got = u.reconcile(&vault, &mut log, 22, &mut OsRng).unwrap();
    assert_eq!(
        got.entries.iter().find(|e| e.id == "a").unwrap().label,
        "finance"
    );
    let p = got.pending[0].clone();
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        30,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 31, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (bank.label.as_str(), bank.password.as_str()),
        ("work", "two")
    );

    // An edit naming no label keeps the login's.
    assert!(log.add(
        &vault
            .seal_entry(&label("w", "three", "", 32), &mut OsRng)
            .unwrap()
    ));
    let got = u.reconcile(&vault, &mut log, 33, &mut OsRng).unwrap();
    let p = got.pending[0].clone();
    u.resolve(
        &vault,
        &mut log,
        &p.record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        40,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut log, 41, &mut OsRng).unwrap();
    assert_eq!(
        got.entries.iter().find(|e| e.id == "a").unwrap().label,
        "work"
    );
}

#[test]
fn labels_are_built_in_or_the_users_own() {
    use vulti_core::vault::{clean_label, label_menu};
    assert_eq!(clean_label("Home").as_deref(), Some("home"));
    assert_eq!(clean_label("  GOVERNMENT ").as_deref(), Some("government"));
    assert_eq!(
        clean_label("  Kids   school ").as_deref(),
        Some("Kids school")
    );
    assert_eq!(clean_label("   ").as_deref(), Some(""));
    assert_eq!(clean_label(&"x".repeat(25)), None);
    assert_eq!(
        clean_label(&"é".repeat(24)).map(|s| s.chars().count()),
        Some(24)
    );
    let menu = label_menu(["Kids", "home", "", "boat", "kids", "other"]);
    assert_eq!(
        menu,
        [
            "finance",
            "work",
            "home",
            "health",
            "shopping",
            "social",
            "entertainment",
            "travel",
            "government",
            "education",
            "boat",
            "Kids",
            "other"
        ]
    );
}

#[test]
fn a_locked_label_is_cleaned_before_it_is_applied() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "one", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let mut change = Entry {
        edit_of: Some("alice".into()),
        label: "  Kids  ".into(),
        ..login("y", "one", 13)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    assert_eq!(
        got.entries.iter().find(|e| e.id == "a").unwrap().label,
        "Kids"
    );
    // Too long: not a label, and nothing else changed, so the save is held as an ordinary edit.
    change = Entry {
        edit_of: Some("alice".into()),
        label: "x".repeat(40),
        ..login("z", "one", 21)
    };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 30, &mut OsRng).unwrap();
    assert_eq!(
        got.entries.iter().find(|e| e.id == "a").unwrap().label,
        "Kids"
    );
}

#[test]
fn an_agents_new_password_is_flagged_everywhere_and_never_a_login_of_its_own() {
    use common::locked_save;
    let (vault, u) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    save(&vault, &u, &mut mac, &login("a", "one", 10));
    // The agent's rotation proposes its new password, flagged.
    let rotation = Entry {
        id: "r".into(),
        agent_change: true,
        ..common::login("r", "bank.com", "alice", "new-pw", 20)
    };
    locked_save(&vault, &mut mac, &rotation);
    sync(&vault, &mut mac, &mut phone);
    // The phone sees it flagged, as the Mac does.
    let got = u.reconcile(&vault, &mut phone, 21, &mut OsRng).unwrap();
    assert_eq!(got.pending.len(), 1);
    assert!(
        got.pending[0].agent_change,
        "the flag travels with the save"
    );
    // Kept: the login has the new password, and no flag.
    u.resolve(
        &vault,
        &mut phone,
        &got.pending[0].record,
        Resolution::Update {
            entry_id: "a".into(),
        },
        22,
        &mut OsRng,
    )
    .unwrap();
    let got = u.reconcile(&vault, &mut phone, 23, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(bank.password, "new-pw");
    assert!(!bank.agent_change, "a saved login never carries it");
    // For a login that is not there, it is dropped, never added as a login.
    let mut empty = VaultLog::default();
    locked_save(
        &vault,
        &mut empty,
        &Entry {
            id: "s".into(),
            agent_change: true,
            ..common::login("s", "shop.com", "bob", "x", 30)
        },
    );
    let got = u.reconcile(&vault, &mut empty, 31, &mut OsRng).unwrap();
    assert!(
        got.entries.is_empty() && got.pending.is_empty(),
        "no login made from it"
    );
    // A plain locked save for a new site still is.
    locked_save(
        &vault,
        &mut empty,
        &common::login("t", "shop.com", "bob", "y", 32),
    );
    assert_eq!(
        u.reconcile(&vault, &mut empty, 33, &mut OsRng)
            .unwrap()
            .entries
            .len(),
        1
    );
}
