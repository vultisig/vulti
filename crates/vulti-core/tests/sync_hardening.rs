//! The vault log against damage, hostile devices and clocks gone wrong: what
//! one device, one damaged file or one old message can do to the others.

mod common;

use common::{create, dkg_k, locked_save, login, save, setup, sync, unlock, MEMBERS};
use std::time::{Duration, Instant};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Merge, Reconciled, Resolution, VaultLog};
use vulti_core::vault::{Entry, PastPassword, UnlockedVault, VaultPublic};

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

/// `log` as its file, changed by `change`, read back.
fn damaged(log: &VaultLog, change: impl FnOnce(&mut serde_json::Value)) -> VaultLog {
    let mut json = serde_json::to_value(log).unwrap();
    change(&mut json);
    serde_json::from_value(json).unwrap()
}

/// The last digit of `text` made another.
fn flip(text: &mut serde_json::Value) {
    let s = text.as_str().unwrap();
    let (head, last) = s.split_at(s.len() - 1);
    *text = format!("{head}{}", if last == "0" { "1" } else { "0" }).into();
}

/// One changed character in one device's file used to delete the login on
/// every device: the record did not open, so it was retired under the name
/// of the good record.
#[test]
fn a_record_damaged_in_one_devices_file_is_not_deleted_on_the_others() {
    let (v, u) = setup();
    let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
    save(&v, &u, &mut a, &login("a", "bank.com", "al", "pw", 10));
    sync(&v, &mut a, &mut b);
    let mut b = damaged(&b, |j| {
        flip(
            j["records"]
                .as_object_mut()
                .unwrap()
                .values_mut()
                .next()
                .unwrap(),
        )
    });
    assert!(read(&v, &u, &mut b, NOW).entries.is_empty());
    sync(&v, &mut a, &mut b);
    for log in [&mut a, &mut b] {
        let got = read(&v, &u, log, NOW + 1);
        assert_eq!(got.entries.len(), 1, "it is there, and back on b");
        assert_eq!(got.entries[0].password, "pw");
    }
}

/// The same record under two names, one of them not its hash: the right one
/// must not be the one that goes.
#[test]
fn a_record_filed_under_a_wrong_name_is_filed_under_its_own() {
    let (v, u) = setup();
    for wrong in ["00".repeat(32), "ff".repeat(32), "no name".into()] {
        let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
        save(&v, &u, &mut a, &login("a", "bank.com", "al", "pw", 10));
        sync(&v, &mut a, &mut b);
        let mut b = damaged(&b, |j| {
            let records = j["records"].as_object_mut().unwrap();
            let blob = records.values().next().unwrap().clone();
            records.insert(wrong, blob);
        });
        read(&v, &u, &mut b, NOW);
        sync(&v, &mut a, &mut b);
        assert_eq!(read(&v, &u, &mut a, NOW).entries.len(), 1);
        assert_eq!(a, b);
    }
}

/// A retirement that is damaged in one device's file made every other device
/// refuse all it sent, for good.
#[test]
fn a_damaged_retirement_does_not_end_syncing() {
    let (v, u) = setup();
    let batch = |j: &mut serde_json::Value| -> serde_json::Value {
        let all = j["batches"].as_object_mut().unwrap();
        all.values_mut().next().unwrap().take()
    };
    let put = |j: &mut serde_json::Value, b: serde_json::Value| {
        let all = j["batches"].as_object_mut().unwrap();
        *all.values_mut().next().unwrap() = b;
    };
    type Damage<'a> = &'a dyn Fn(&mut serde_json::Value);
    let cases: [(&str, Damage); 5] = [
        ("no batches", &|j| j["batches"] = serde_json::json!({})),
        ("a signature", &|j| {
            let mut b = batch(j);
            flip(&mut b["ec"]);
            put(j, b)
        }),
        ("the other signature", &|j| {
            let mut b = batch(j);
            let mut pq = b["pq"].as_str().unwrap().to_owned();
            pq.replace_range(..1, if pq.starts_with('0') { "1" } else { "0" });
            b["pq"] = pq.into();
            put(j, b)
        }),
        ("an id in a batch", &|j| {
            let mut b = batch(j);
            flip(&mut b["ids"][0]);
            put(j, b)
        }),
        ("a retirement no one signed", &|j| {
            let b = j["retired"].as_object().unwrap().values().next().unwrap();
            let b = b.clone();
            j["retired"]["ab".repeat(32)] = b;
        }),
    ];
    for (what, damage) in cases {
        let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
        for i in 0..3 {
            let e = login("a", "bank.com", "al", &format!("pw{i}"), 10 + i);
            save(&v, &u, &mut a, &e);
        }
        read(&v, &u, &mut a, NOW);
        let mut a = damaged(&a, damage);
        read(&v, &u, &mut a, NOW + 1);
        let delta = a.delta_for(&b.summary());
        assert!(b.apply(&v, &delta).is_ok(), "{what}");
        assert_eq!(read(&v, &u, &mut b, NOW + 2).entries[0].password, "pw2");
    }
}

#[test]
fn a_refused_delta_changes_nothing() {
    let (v, u) = setup();
    let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
    save(&v, &u, &mut a, &login("a", "bank.com", "al", "pw", 10));
    sync(&v, &mut a, &mut b);
    save(&v, &u, &mut a, &login("a", "bank.com", "al", "pw2", 20));
    read(&v, &u, &mut a, NOW);
    let mut delta = a.delta_for(&b.summary());
    delta.records.push("not hex".into());
    let before = b.clone();
    assert!(b.apply(&v, &delta).is_err());
    assert!(b == before, "one bad record, and nothing of it is taken");
}

/// A device can send again, for ever, the batches it was once sent. They
/// neither come back once merged nor pile up.
#[test]
fn old_batches_sent_again_do_not_pile_up() {
    let (v, u) = setup();
    let mut a = VaultLog::default();
    let mut old = Vec::new();
    for i in 0..40 {
        let e = login("a", "bank.com", "al", &format!("pw{i}"), 10 + i);
        save(&v, &u, &mut a, &e);
        let before = a.summary();
        read(&v, &u, &mut a, NOW + i);
        old.push(a.delta_for(&before));
    }
    // Its own retirements, all under few batches.
    let mut b = VaultLog::default();
    b.apply(&v, &a.delta_for(&b.summary())).unwrap();
    let held = b.batch_count();
    // The newest first: the one that merged them would clear up after the rest.
    for mut delta in old.into_iter().rev() {
        b.apply(&v, &delta).unwrap();
        // And one that no retirement in the message names.
        delta.retired.clear();
        b.apply(&v, &delta).unwrap();
    }
    assert_eq!(b.batch_count(), held);
}

/// The least of three runs of `f`.
fn time<T>(mut f: impl FnMut() -> T) -> Duration {
    let run = |_| {
        let t = Instant::now();
        std::hint::black_box(f());
        t.elapsed()
    };
    (0..3).map(run).min().unwrap()
}

/// `n` records retired in as few batches as there are.
fn retired_log(v: &VaultPublic, u: &UnlockedVault, n: u64) -> VaultLog {
    let mut log = VaultLog::default();
    for i in 0..n {
        log.add(&i.to_be_bytes());
    }
    read(v, u, &mut log, NOW);
    log
}

/// What a new device lacks, and any device can ask for again and again: the
/// batch was copied once for each retirement in it.
#[test]
fn a_delta_of_many_retirements_takes_time_in_proportion() {
    let (v, u) = setup();
    let took = |n| {
        let log = retired_log(&v, &u, n);
        time(|| log.delta_for(&Default::default()))
    };
    let (few, many) = (took(1_000), took(8_000));
    let most = few * 8 * 3 + Duration::from_millis(50);
    assert!(many < most, "{few:?} for 1,000, {many:?} for 8,000");
}

/// A frame of the protocol holds 1 MiB (docs/APP-PROTOCOL.md). One batch for
/// every retirement ever made outgrew it, and no new device could be sent
/// the vault any more.
#[test]
fn a_vault_with_many_retirements_still_fits_the_links_frames() {
    const FRAME: usize = 1 << 20;
    const PART: usize = 64 * 1024;
    let (v, u) = setup();
    let mut a = retired_log(&v, &u, 40_000);
    // Used on, until its batches merge.
    for i in 0..45 {
        let e = login("a", "bank.com", "al", &format!("pw{i}"), 10 + i);
        save(&v, &u, &mut a, &e);
        read(&v, &u, &mut a, NOW + i);
    }
    let parts = a.delta_for(&Default::default()).split(PART);
    let mut b = VaultLog::default();
    let (mut most, mut all) = (0, 0);
    for part in parts {
        // The bigger of the two ways a part is sent: JSON as base64.
        let sent = serde_json::to_vec(&part).unwrap().len().div_ceil(3) * 4;
        most = most.max(sent);
        all += sent;
        b.apply(&v, &part).unwrap();
    }
    assert!(most < FRAME, "a part of {most} bytes");
    let once = serde_json::to_vec(&a).unwrap().len();
    assert!(all < 4 * once, "{all} bytes sent for a log of {once}");
    assert_eq!(a.summary().retired, b.summary().retired);
    assert_eq!(read(&v, &u, &mut b, NOW + 99).entries[0].password, "pw44");
}

/// Every locked save was compared with every login: one device could make
/// each unlock take minutes.
#[test]
fn many_locked_saves_are_read_in_proportion() {
    let (v, u) = setup();
    let took = |n: usize| {
        let mut log = VaultLog::default();
        for i in 0..n {
            let e = login(&format!("e{i}"), &format!("s{i}.com"), "al", "pw", 10);
            save(&v, &u, &mut log, &e);
            locked_save(
                &v,
                &mut log,
                &Entry {
                    password: "new".into(),
                    ..e
                },
            );
        }
        assert_eq!(read(&v, &u, &mut log, NOW).pending.len(), n);
        time(|| read(&v, &u, &mut log, NOW))
    };
    let (few, many) = (took(300), took(3_000));
    let most = few * 10 * 2 + Duration::from_millis(50);
    assert!(many < most, "{few:?} for 300, {many:?} for 3,000");
}

/// Several locked saves for one new login become one login with what each of
/// them set, whichever is newest.
#[test]
fn locked_saves_for_one_new_login_lose_nothing() {
    let (v, u) = setup();
    let mut add = login("x", "bank.com", "al", "one", 10);
    add.totp = code("JBSWY3DPEHPK3PXP");
    add.notes = "blue".into();
    // The password changed from a quick store, which has no whole code.
    let mut new = add.clone();
    new.password = "two".into();
    new.totp = None;
    // The notes, by a device whose copy of the password is the first one.
    let mut noted = add.clone();
    noted.totp = None;
    noted.notes = "green".into();
    let saves = [
        add.clone(),
        edit(&new, &["password"], 20),
        edit(&noted, &["notes"], 30),
    ];
    let mut log = VaultLog::default();
    for e in &saves {
        locked_save(&v, &mut log, e);
    }
    let got = read(&v, &u, &mut log, NOW);
    assert_eq!((got.entries.len(), got.pending.len()), (1, 0));
    let e = &got.entries[0];
    assert_eq!((&*e.password, &*e.notes), ("two", "green"));
    assert_eq!(e.totp, add.totp, "the 2FA code is not lost");
    let past: Vec<_> = e.password_history.iter().map(|p| &*p.password).collect();
    assert_eq!(past, ["one"]);
    assert_eq!((e.updated_at, &e.edit_of, e.changes.len()), (30, &None, 0));
}

/// A device dates its save as it likes. One dated ahead cannot make the save
/// of an honest device vanish.
#[test]
fn a_locked_save_dated_ahead_does_not_make_another_vanish() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let real = login("x", "bank.com", "al", "real", NOW - 5);
    locked_save(&v, &mut log, &real);
    for i in 0..3 {
        let e = login("y", "bank.com", "al", &format!("other{i}"), u64::MAX - i);
        locked_save(&v, &mut log, &e);
    }
    let got = read(&v, &u, &mut log, NOW);
    let e = &got.entries[0];
    let mut all: Vec<_> = e.password_history.iter().map(|p| &*p.password).collect();
    assert!(all.contains(&"real"));
    all.push(&e.password);
    all.sort_unstable();
    assert_eq!(all, ["other0", "other1", "other2", "real"]);
    assert_eq!(e.updated_at, NOW);
    assert!(e.password_history.iter().all(|p| p.replaced_at <= NOW));
}

/// "Keep both" of a login first saved while locked: its id is that of an
/// early copy, but the other login is newer than it, and nothing folds.
#[test]
fn keep_both_keeps_both() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    locked_save(&v, &mut log, &login("x", "bank.com", "al", "one", 20));
    let first = read(&v, &u, &mut log, NOW).entries.remove(0);
    let mut used = first.clone();
    used.password = "changed since".into();
    used.updated_at = NOW + 1;
    used.carry_password_history(&first, NOW + 1);
    save(&v, &u, &mut log, &used);
    locked_save(&v, &mut log, &login("y", "bank.com", "al", "two", NOW + 5));
    let got = read(&v, &u, &mut log, NOW + 9);
    let record = &got.pending[0].record;
    u.resolve(
        &v,
        &mut log,
        record,
        Resolution::AddAsNew,
        NOW + 10,
        &mut OsRng,
    )
    .unwrap();
    for i in 11..14 {
        let got = read(&v, &u, &mut log, NOW + i);
        assert_eq!((got.entries.len(), got.pending.len()), (2, 0));
        let old = got.entries.iter().find(|e| e.id == first.id).unwrap();
        assert_eq!(old.password_history[0].password, "one");
    }
}

/// An early copy without notes or a label says nothing about the login's.
#[test]
fn an_early_copy_never_empties_the_login() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    locked_save(&v, &mut log, &login("x", "bank.com", "al", "pw", 20));
    read(&v, &u, &mut log, NOW);
    let mut real = login("a", "bank.com", "al", "pw", 10);
    real.label = "work".into();
    save(&v, &u, &mut log, &real);
    // The copy's label would have been "set" to none at the read after next.
    for i in 1..5 {
        let got = read(&v, &u, &mut log, NOW + i);
        assert_eq!((got.entries.len(), got.pending.len()), (1, 0));
        assert_eq!(got.entries[0].label, "work");
    }
    // Nor does it ask to empty the notes.
    let mut log = VaultLog::default();
    locked_save(&v, &mut log, &login("x", "bank.com", "al", "new", 20));
    read(&v, &u, &mut log, NOW);
    real.notes = "security question: blue".into();
    save(&v, &u, &mut log, &real);
    read(&v, &u, &mut log, NOW + 1);
    let got = read(&v, &u, &mut log, NOW + 2);
    assert_eq!(got.pending.len(), 1);
    assert_eq!(got.pending[0].changes.names(), ["password"]);
}

/// The same login added twice becomes one, and what only one of them has
/// stays: a login imported without its 2FA code has not removed it.
#[test]
fn the_same_login_added_twice_keeps_its_code() {
    let (v, u) = setup();
    for with_code in [20, 30] {
        let mut log = VaultLog::default();
        for (id, at) in [("a", 20), ("b", 30)] {
            let mut e = login(id, "bank.com", "al", "pw", at);
            if at == with_code {
                e.totp = code("JBSWY3DPEHPK3PXP");
                e.label = "work".into();
                e.login_url = Some("https://bank.com/in".into());
            }
            save(&v, &u, &mut log, &e);
        }
        for i in 0..3 {
            let got = read(&v, &u, &mut log, NOW + i);
            assert_eq!(got.entries.len(), 1);
            let e = &got.entries[0];
            assert_eq!(e.id, "a");
            assert!(e.totp.is_some() && e.label == "work" && e.login_url.is_some());
        }
    }
}

/// With two different codes only the site knows which is the one in use, and
/// a lost one can lock the user out: both logins stay.
#[test]
fn the_same_login_with_two_codes_stays_two() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    for (id, at, secret) in [("a", 20, "JBSWY3DPEHPK3PXP"), ("b", 30, "GEZDGNBVGY3TQOJQ")] {
        let mut e = login(id, "bank.com", "al", "pw", at);
        e.totp = code(secret);
        save(&v, &u, &mut log, &e);
    }
    for i in 0..3 {
        let got = read(&v, &u, &mut log, NOW + i);
        assert_eq!(got.entries.len(), 2);
        assert!(got.entries.iter().all(|e| e.totp.is_some()));
    }
}

/// A deletion marker stays in the log for ever, on every device. Those the
/// apps write kept the login's 2FA code and passkey, and a fold's the whole
/// login. What is in a vault already is put right too.
#[test]
fn a_deletion_leaves_no_secret_in_the_log() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let mut e = login("a", "bank.com", "al", "pw", 10);
    e.totp = code("JBSWY3DPEHPK3PXP");
    e.label = "work".into();
    e.passkey = Some(
        serde_json::from_str(
            r#"{"rp_id":"bank.com","credential_id":"01","user_handle":"02",
                "user_name":"al","private_key":"0303"}"#,
        )
        .unwrap(),
    );
    save(&v, &u, &mut log, &e);
    read(&v, &u, &mut log, NOW);
    // As the apps write it.
    let marker = Entry {
        deleted: true,
        host: String::new(),
        username: String::new(),
        password: String::new(),
        notes: String::new(),
        quick: false,
        updated_at: 20,
        ..e.clone()
    };
    save(&v, &u, &mut log, &marker);
    // And a copy folded into the login it was for.
    locked_save(&v, &mut log, &login("x", "shop.com", "bo", "locked", 20));
    read(&v, &u, &mut log, NOW);
    save(&v, &u, &mut log, &login("b", "shop.com", "bo", "pw", 10));
    for i in 1..4 {
        assert_eq!(read(&v, &u, &mut log, NOW + i).entries.len(), 1);
    }
    let left = markers(&u, &log);
    assert_eq!(left.len(), 2);
    for m in &left {
        let bare = Entry {
            id: m.id.clone(),
            created_at: m.created_at,
            updated_at: m.updated_at,
            deleted: true,
            ..Entry::default()
        };
        assert!(*m == bare, "the marker of {} holds more", m.id);
    }
    // Once: a read that finds nothing to do writes nothing.
    let before = log.clone();
    read(&v, &u, &mut log, NOW + 9);
    assert!(log == before);
}

/// A file's marker names its blob, for every device to drop, and no more:
/// without the key a copy of the blob left somewhere says nothing.
#[test]
fn a_deleted_files_key_goes_with_it() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let file = vulti_core::blob::FileRef {
        label: "passport".into(),
        name: "scan.pdf".into(),
        mime: "application/pdf".into(),
        size: 9,
        blob: "ab".repeat(32),
        key: "cd".repeat(32),
        folder: "IDs".into(),
    };
    let e = Entry {
        file: Some(file.clone()),
        ..login("f", "", "", "", 10)
    };
    save(&v, &u, &mut log, &e);
    read(&v, &u, &mut log, NOW);
    let marker = Entry {
        deleted: true,
        updated_at: 20,
        ..e
    };
    save(&v, &u, &mut log, &marker);
    for i in 0..3 {
        let got = read(&v, &u, &mut log, NOW + i);
        assert_eq!(got.gone_blobs, std::slice::from_ref(&file.blob));
    }
    let left = markers(&u, &log).remove(0).file.unwrap();
    assert_eq!(left.blob, file.blob);
    assert!(left.key.is_empty() && left.name.is_empty() && left.label.is_empty());
}

/// Three devices: one edits a login, one deletes it later, and one, offline
/// all along, edits its first version later still. That edit beats the
/// deletion; the other one went with it, in whatever order they meet.
#[test]
fn an_edit_a_deletion_beat_does_not_come_back_with_a_later_one() {
    let (s, k) = common::dkg_k(&common::MEMBERS);
    let v = common::create(&s, &k).0;
    let [a, b, c] = [(0, 1), (0, 2), (1, 2)].map(|(x, y)| common::unlock(&v, &s[x], &s[y]));
    let first = login("a", "bank.com", "al", "pw", 10);
    let mut start = VaultLog::default();
    save(&v, &a, &mut start, &first);
    for u in [&a, &b, &c] {
        read(&v, u, &mut start, 11);
    }
    let edited = |u, log: &mut VaultLog, at, change: &dyn Fn(&mut Entry)| {
        let mut e = first.clone();
        e.updated_at = at;
        change(&mut e);
        save(&v, u, log, &e);
    };
    let mut logs = [start.clone(), start.clone(), start];
    edited(&a, &mut logs[0], 20, &|e| e.notes = "deleted notes".into());
    edited(&b, &mut logs[1], 30, &|e| e.deleted = true);
    edited(&c, &mut logs[2], 40, &|e| e.password = "newer".into());
    for order in [
        [0, 1, 2],
        [0, 2, 1],
        [1, 0, 2],
        [1, 2, 0],
        [2, 0, 1],
        [2, 1, 0],
    ] {
        // All three at once, nothing read in between.
        let mut all = VaultLog::default();
        for i in order {
            sync(&v, &mut all, &mut logs[i].clone());
        }
        let got = read(&v, &a, &mut all, NOW).entries;
        assert_eq!((got.len(), &*got[0].password), (1, "newer"));
        assert_eq!(got[0].notes, "");
    }
}

/// Deleting a login with a save for it waiting for review: the save was a
/// change to that login, and it goes too. It used to come back as a login of
/// its own, with the deleted password and notes.
#[test]
fn a_waiting_edit_does_not_bring_a_deleted_login_back() {
    let (v, u) = setup();
    let real = login("a", "bank.com", "al", "pw", 10);
    let delete = |at| Entry {
        id: "a".into(),
        deleted: true,
        updated_at: at,
        ..Entry::default()
    };
    let mut log = VaultLog::default();
    save(&v, &u, &mut log, &real);
    let mut noted = real.clone();
    noted.notes = "more".into();
    locked_save(&v, &mut log, &edit(&noted, &["notes"], 20));
    assert_eq!(read(&v, &u, &mut log, NOW).pending.len(), 1);
    // Another device has all of it, and hears of the deletion later.
    let mut other = log.clone();
    save(&v, &u, &mut log, &delete(30));
    for _ in 0..2 {
        let got = read(&v, &u, &mut log, NOW);
        assert_eq!((got.entries.len(), got.pending.len()), (0, 0));
    }
    sync(&v, &mut log, &mut other);
    assert!(read(&v, &u, &mut other, NOW).entries.is_empty());

    // An Edit made after the deletion, by a device that had not heard of it,
    // and a locked Add are new: kept, as before.
    for late in [
        edit(&noted, &["notes"], 40),
        login("x", "bank.com", "al", "new", 20),
    ] {
        let mut log = VaultLog::default();
        save(&v, &u, &mut log, &real);
        read(&v, &u, &mut log, NOW);
        save(&v, &u, &mut log, &delete(30));
        locked_save(&v, &mut log, &late);
        assert_eq!(read(&v, &u, &mut log, NOW).entries.len(), 1);
    }
}

/// Two devices that each fold an early copy each write the change it holds.
/// The user is asked once, and one answer is enough.
#[test]
fn the_same_change_is_asked_about_once() {
    let (v, u) = setup();
    let mut a = VaultLog::default();
    save(&v, &u, &mut a, &login("a", "bank.com", "al", "pw", 10));
    let e = edit(&login("z", "bank.com", "al", "new", 10), &["password"], 20);
    for _ in 0..3 {
        locked_save(&v, &mut a, &e);
    }
    let mut b = a.clone();
    let (x, y) = (read(&v, &u, &mut a, NOW), read(&v, &u, &mut b, NOW + 1));
    assert_eq!((x.pending.len(), y.pending.len()), (1, 1));
    assert_eq!(x.pending[0].record, y.pending[0].record);
    sync(&v, &mut a, &mut b);
    let record = &x.pending[0].record;
    u.resolve(&v, &mut a, record, Resolution::Reject, NOW + 2, &mut OsRng)
        .unwrap();
    sync(&v, &mut a, &mut b);
    assert!(read(&v, &u, &mut b, NOW + 3).pending.is_empty());
}

#[test]
fn a_new_logins_label_is_cleaned_like_any_other() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let long = "x".repeat(5_000);
    for (i, label) in ["\u{7} Work ", "my\nown", &long].into_iter().enumerate() {
        let mut e = login("x", &format!("s{i}.com"), "al", "pw", 10);
        e.label = label.into();
        locked_save(&v, &mut log, &e);
    }
    let got = read(&v, &u, &mut log, NOW);
    let labels: Vec<_> = got.entries.iter().map(|e| &*e.label).collect();
    assert_eq!(labels, ["work", "myown", ""]);
}

#[test]
fn debug_shows_no_secret_of_a_waiting_save_or_a_vault() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let mut e = login("a", "bank.com", "al", "SECRET-pw", 10);
    e.notes = "SECRET notes".into();
    save(&v, &u, &mut log, &e);
    let mut new = e.clone();
    new.password = "SECRET-new".into();
    new.notes = "SECRET more".into();
    new.note_line = "SECRET line".into();
    locked_save(&v, &mut log, &edit(&new, &["password", "note_line"], 20));
    let got = read(&v, &u, &mut log, NOW);
    assert_eq!(got.pending.len(), 1);
    for text in [format!("{got:?}"), format!("{:#?}", got.pending[0])] {
        assert!(!text.contains("SECRET"));
        assert!(text.contains(&got.pending[0].record));
    }
}

/// Two devices with one login twice: "early", the copy a locked save became,
/// and "real", there before it. The copy, as read.
fn early_and_real(v: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog) -> Entry {
    locked_save(v, log, &login("x", "bank.com", "al", "early", 20));
    read(v, u, log, NOW).entries.remove(0)
}

/// An edit of the early copy, made on a device that had not seen the login
/// yet, is newer than the copy but older than the moment another device
/// folds it: it waits for review like the copy's own, not lost.
#[test]
fn an_edit_of_an_early_copy_outlives_its_folding() {
    let (v, u) = setup();
    let mut one = VaultLog::default();
    let copy = early_and_real(&v, &u, &mut one);
    let mut two = one.clone();
    let mut edited = copy.clone();
    edited.password = "edited".into();
    edited.updated_at = NOW + 5;
    edited.carry_password_history(&copy, NOW + 5);
    save(&v, &u, &mut two, &edited);
    save(
        &v,
        &u,
        &mut one,
        &login("real", "bank.com", "al", "real", 10),
    );
    read(&v, &u, &mut one, NOW + 100);
    sync(&v, &mut one, &mut two);
    for log in [&mut one, &mut two] {
        read(&v, &u, log, NOW + 101);
        let got = read(&v, &u, log, NOW + 102);
        assert_eq!(got.entries.len(), 1);
        assert_eq!(got.entries[0].password, "real");
        assert!(got.pending.iter().any(|p| p.password == "edited"));
    }
}

/// The early copy had passwords before its last: the login keeps them in its
/// history, as far as there is room, and none of its own makes place.
#[test]
fn a_folded_copy_leaves_its_earlier_passwords() {
    for own in [0, 10] {
        let (v, u) = setup();
        let mut log = VaultLog::default();
        let copy = early_and_real(&v, &u, &mut log);
        let mut edited = copy.clone();
        edited.password = "edited".into();
        edited.updated_at = NOW + 5;
        edited.carry_password_history(&copy, NOW + 5);
        save(&v, &u, &mut log, &edited);
        let mut real = login("real", "bank.com", "al", "real", 10);
        for i in 0..own {
            let past = PastPassword {
                password: format!("own {i}"),
                replaced_at: 10 - i,
            };
            real.password_history.push(past);
        }
        save(&v, &u, &mut log, &real);
        read(&v, &u, &mut log, NOW + 6);
        let got = read(&v, &u, &mut log, NOW + 7);
        assert_eq!((got.entries.len(), got.pending.len()), (1, 1));
        let past = &got.entries[0].password_history;
        if own == 0 {
            assert_eq!(past.len(), 1);
            assert_eq!(past[0].password, "early");
        } else {
            assert_eq!(*past, real.password_history);
        }
    }
}

/// A save waiting for review names only logins that are still there: "Update"
/// for one folded away in the same read was refused.
#[test]
fn a_waiting_save_names_no_login_that_is_gone() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let copy = early_and_real(&v, &u, &mut log);
    save(
        &v,
        &u,
        &mut log,
        &login("real", "bank.com", "al", "real", 10),
    );
    locked_save(&v, &mut log, &login("y", "bank.com", "al", "third", 30));
    let got = read(&v, &u, &mut log, NOW + 1);
    assert_eq!(got.entries.len(), 1);
    assert!(!got.pending.is_empty());
    for p in &got.pending {
        assert_eq!(p.matches, ["real"], "not {}", copy.id);
    }
}

/// Two logins become one when the first is given the second's password. A
/// new password the second got meanwhile, on a device that had not heard, is
/// newer than the login it was given to, not than the first's change: it is
/// still there, whichever device reads first.
#[test]
fn a_new_password_outlives_the_joining_of_its_login_elsewhere() {
    let (v, u) = setup();
    let mut one = VaultLog::default();
    let first = login("a", "bank.com", "al", "one", 10);
    let second = login("b", "bank.com", "al", "two", 20);
    save(&v, &u, &mut one, &first);
    save(&v, &u, &mut one, &second);
    assert_eq!(read(&v, &u, &mut one, NOW).entries.len(), 2);
    let mut two = one.clone();
    let change = |log: &mut VaultLog, e: &Entry, password: &str, at: u64| {
        let mut new = e.clone();
        new.password = password.into();
        new.updated_at = at;
        new.carry_password_history(e, at);
        save(&v, &u, log, &new);
        read(&v, &u, log, at + 1).entries.len()
    };
    assert_eq!(change(&mut two, &second, "three", NOW + 5), 2);
    assert_eq!(change(&mut one, &first, "two", NOW + 10), 1);
    sync(&v, &mut one, &mut two);
    for log in [&mut one, &mut two] {
        read(&v, &u, log, NOW + 20);
        let got = read(&v, &u, log, NOW + 21);
        let mut now: Vec<&str> = got.entries.iter().map(|e| e.password.as_str()).collect();
        now.sort_unstable();
        assert_eq!(now, ["three", "two"]);
    }
}

/// What a device finds that reads a fold and a rename of the login at once:
/// the copy's password waits as an Edit for a login of the old name, and the
/// only thing deleted under that name is the copy. Nobody deleted the login,
/// so the Edit is kept. If the login is deleted, it goes with it.
#[test]
fn a_folded_password_outlives_a_rename_but_not_a_deletion() {
    for deleted in [false, true] {
        let (v, u) = setup();
        let mut one = VaultLog::default();
        early_and_real(&v, &u, &mut one);
        let mut two = one.clone();
        let real = login("real", "bank.com", "al", "real", 10);
        save(&v, &u, &mut one, &real);
        assert_eq!(read(&v, &u, &mut one, NOW + 1).entries.len(), 1);
        let next = Entry {
            username: if deleted { "" } else { "al2" }.into(),
            deleted,
            updated_at: NOW + 5,
            ..real.clone()
        };
        // The version that was "al" is still there: this device was not
        // the one that replaced it.
        save(&v, &u, &mut one, &next);
        sync(&v, &mut one, &mut two);
        let kept = |got: Reconciled| {
            let entries = got.entries.iter().map(|e| e.password.clone());
            let mut all = entries.chain(got.pending.iter().map(|p| p.password.clone()));
            all.any(|p| p == "early")
        };
        for log in [&mut two, &mut one] {
            for i in 6..9 {
                assert_eq!(kept(read(&v, &u, log, NOW + i)), !deleted);
            }
        }
    }
}

/// Several saves for a login that was renamed before they came: the new
/// login has all their passwords, also where the renamed one, once a locked
/// save itself, has the id such a login gets.
#[test]
fn saves_for_a_renamed_login_all_leave_their_passwords() {
    let (v, u) = setup();
    let mut log = VaultLog::default();
    let mut renamed = early_and_real(&v, &u, &mut log);
    renamed.username = "al2".into();
    renamed.updated_at = NOW + 5;
    save(&v, &u, &mut log, &renamed);
    locked_save(&v, &mut log, &login("y", "bank.com", "al", "second", 30));
    locked_save(&v, &mut log, &login("z", "bank.com", "al", "third", 40));
    for i in 6..9 {
        let got = read(&v, &u, &mut log, NOW + i);
        assert_eq!((got.entries.len(), got.pending.len()), (2, 0));
        let new = got.entries.iter().find(|e| e.username == "al").unwrap();
        assert_eq!(new.password, "third");
        assert_eq!(new.password_history.len(), 1);
        assert_eq!(new.password_history[0].password, "second");
    }
}

/// The same with a login joined to another: a change that waited for it is
/// not dropped because the one that stayed has been renamed.
#[test]
fn a_waiting_change_outlives_a_joining_and_a_rename() {
    let (v, u) = setup();
    let mut one = VaultLog::default();
    save(&v, &u, &mut one, &login("a", "bank.com", "al", "pw", 10));
    save(&v, &u, &mut one, &login("b", "bank.com", "al", "pw", NOW));
    let change = login("x", "bank.com", "al", "waits", NOW - 5);
    let mut two = one.clone();
    locked_save(&v, &mut two, &edit(&change, &["password"], NOW - 5));
    let mut renamed = read(&v, &u, &mut one, NOW + 1).entries.remove(0);
    assert_eq!(renamed.id, "a");
    renamed.username = "al2".into();
    renamed.updated_at = NOW + 10;
    save(&v, &u, &mut one, &renamed);
    sync(&v, &mut one, &mut two);
    for log in [&mut two, &mut one] {
        for i in 11..14 {
            let got = read(&v, &u, log, NOW + i);
            assert!(got.entries.iter().any(|e| e.password == "waits"));
        }
    }
}

/// Released versions took every form here for `bank.com`, stored it as it
/// was, and name the login `bank.com` in a locked Edit of it.
#[test]
fn a_locked_edit_finds_its_login_whatever_form_its_host_was_stored_in() {
    for (stored, named) in [
        ("bank.com..", "bank.com"),
        ("BANK.com...", "bank.com"),
        ("bank.com", "bank.com.."),
        ("10.0.0.1..", "10.0.0.1"),
        // The Edit a released version's fold makes has the copy's own host.
        ("acme.okta.com..", "okta.com.."),
        ("acme.okta.com", "okta.com.."),
    ] {
        let (v, u) = setup();
        let mut log = VaultLog::default();
        save(&v, &u, &mut log, &login("a", stored, "al", "old", 10));
        let new = login("x", named, "al", "new", 30);
        locked_save(&v, &mut log, &edit(&new, &["password"], 30));
        let got = read(&v, &u, &mut log, NOW);
        assert_eq!(
            (got.entries.len(), got.pending.len()),
            (1, 1),
            "{named} for {stored}"
        );
        assert_eq!(got.entries[0].password, "old");
    }
}

/// KNOWN LIMITATION, not what is wanted: `reconcile` tells a join's deletion
/// from a user's by its date, one second after what it beat. The apps date a
/// user's deletion max(now, updated_at + 1), so one made on a device whose
/// clock is behind the login's last change looks like a join's, and a
/// password change that waited brings the login back. A marker that says it
/// is a join's would end this: then this test is to change.
#[test]
fn known_limitation_a_login_deleted_by_a_clock_that_is_behind_comes_back_with_the_waiting_password()
{
    let changed = NOW + 3600; // By another device; the deleting one is an hour behind.
    for (deleted_at, back) in [
        (NOW.max(changed + 1), true),
        // A clock that is right: the change that waited goes with the login.
        ((changed + 60).max(changed + 1), false),
    ] {
        let (v, u) = setup();
        let mut one = VaultLog::default();
        save(
            &v,
            &u,
            &mut one,
            &login("a", "bank.com", "al", "pw", changed),
        );
        let mut two = one.clone();
        let change = login("x", "bank.com", "al", "waits", NOW - 5);
        locked_save(&v, &mut two, &edit(&change, &["password"], NOW - 5));
        let marker = Entry {
            id: "a".into(),
            deleted: true,
            updated_at: deleted_at,
            ..Entry::default()
        };
        save(&v, &u, &mut one, &marker);
        sync(&v, &mut one, &mut two);
        for log in [&mut one, &mut two] {
            let got = read(&v, &u, log, changed + 120);
            assert_eq!(
                got.entries.iter().any(|e| e.password == "waits"),
                back,
                "deleted at {deleted_at}"
            );
            assert!(got.pending.is_empty());
        }
    }
}

/// Two devices edit one login in the same second. The next save made on a
/// device that read both is stamped against the one every device takes for
/// the newer (the date, then the record id), not against either by chance.
#[test]
fn a_save_after_two_in_one_second_has_the_same_change_times_every_time() {
    let (s, k) = dkg_k(&MEMBERS);
    let v = create(&s, &k).0;
    let session = || unlock(&v, &s[0], &s[1]);
    let base = login("a", "bank.com", "al", "pw", NOW);
    // Either may have the higher record id: enough logs to have both.
    for _ in 0..6 {
        let mut log = VaultLog::default();
        save(&v, &session(), &mut log, &base);
        let mut other = log.clone();
        for (log, password, notes) in [(&mut log, "new", ""), (&mut other, "pw", "note")] {
            let u = session();
            read(&v, &u, log, NOW);
            let e = Entry {
                password: password.into(),
                notes: notes.into(),
                updated_at: NOW + 10,
                ..base.clone()
            };
            save(&v, &u, log, &e);
        }
        sync(&v, &mut log, &mut other);

        let mut seen = std::collections::BTreeSet::new();
        for _ in 0..12 {
            let (u, mut log) = (session(), log.clone());
            // Copies are not merged: the newer stays, whole.
            let got = u.reconcile_copies(&v, &mut log, NOW + 20, &mut OsRng);
            let newer = got.unwrap().entries.remove(0);
            let mut next = Entry {
                label: "work".into(),
                updated_at: NOW + 30,
                ..newer.clone()
            };
            next.stamps.clear();
            let sealed = u.seal_entry(&v, &next, &mut OsRng).unwrap();
            let next = u.open_entry(&sealed).unwrap();
            let changed = |f: &&str| vulti_core::merge::stamp(&next, f) > NOW + 10;
            let fields = vulti_core::merge::FIELDS.iter().copied();
            seen.insert(fields.filter(changed).collect::<Vec<_>>());
        }
        assert_eq!(seen, [vec!["label"]].into(), "what changed with the label");
    }
}
