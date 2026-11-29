//! Password history: earlier passwords travel inside the entry.
use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::sharing::{dkg_deal, dkg_finalize, KeyShare};
use vulti_core::sync::{Resolution, Summary, VaultLog};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, PastPassword, UnlockedVault, VaultPublic, PASSWORD_HISTORY};
use vulti_core::Scalar;

fn setup() -> (VaultPublic, UnlockedVault) {
    let m = [1u8, 2, 3];
    let dealt: Vec<_> = m.iter().map(|&i| dkg_deal(i, 2, b"t", &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let s: Vec<KeyShare> = m
        .iter()
        .map(|&me| {
            let s: BTreeMap<u8, Scalar> =
                dealt.iter().zip(m).map(|((sec, _), d)| (d, sec.share_for(me).unwrap())).collect();
            dkg_finalize(me, 2, &m, b"t", &dealings, &s).unwrap()
        })
        .collect();
    let vault = VaultPublic::create(&s[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let partials =
        [partial_unlock(&s[0], &ch, &mut OsRng).unwrap(), partial_unlock(&s[1], &ch, &mut OsRng).unwrap()];
    let unlocked = vault.unlock(&s[0].public, &partials).unwrap();
    (vault, unlocked)
}

fn login(id: &str, pw: &str, at: u64) -> Entry {
    Entry {
        login_url: None,
        passkey: None,
        item: None,
        id: id.into(),
        host: "bank.com".into(),
        username: "alice".into(),
        password: pw.into(),
        notes: String::new(),
        quick: true,
        created_at: 1,
        updated_at: at,
        deleted: false,
        file: None,
        totp: None,
        edit_of: None,
        password_history: Vec::new(),
    }
}

/// An unlocked edit as the apps make it: from the shown version, with the
/// history carried.
fn edit(previous: &Entry, pw: &str, now: u64) -> Entry {
    let mut e = Entry { password: pw.into(), updated_at: now, ..previous.clone() };
    e.carry_password_history(previous, now);
    e
}

fn save(vault: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&u.seal_entry(vault, e, &mut OsRng).unwrap()));
}

fn sync(vault: &VaultPublic, a: &mut VaultLog, b: &mut VaultLog) {
    let (sa, sb) = (a.summary(), b.summary());
    let to_a = b.delta_for(&sa);
    let to_b = a.delta_for(&sb);
    a.apply(vault, &to_a).unwrap();
    b.apply(vault, &to_b).unwrap();
}

fn past(h: &[PastPassword]) -> Vec<(&str, u64)> {
    h.iter().map(|p| (p.password.as_str(), p.replaced_at)).collect()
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
    let mut forged = Entry { password: "four".into(), ..d.clone() };
    forged.password_history = vec![PastPassword { password: "planted".into(), replaced_at: 1 }];
    forged.carry_password_history(&d, 60);
    assert_eq!(past(&forged.password_history), [("one", 60), ("three", 50), ("two", 40)]);
    // At most PASSWORD_HISTORY, oldest dropped.
    let mut e = login("a", "p0", 0);
    for i in 1..=PASSWORD_HISTORY as u64 + 5 {
        e = edit(&e, &format!("p{i}"), 100 + i);
    }
    assert_eq!(e.password_history.len(), PASSWORD_HISTORY);
    assert_eq!(e.password_history[0].password, format!("p{}", PASSWORD_HISTORY + 4));
    assert_eq!(e.password_history.last().unwrap().password, "p5");
    // A deletion marker and a file have none.
    let dead = Entry { deleted: true, ..c.clone() };
    let mut dead2 = dead.clone();
    dead2.carry_password_history(&c, 70);
    assert!(dead2.password_history.is_empty());
    // An older record without the field opens with an empty history.
    let old = r#"{"id":"x","host":"h.com","username":"u","password":"p","notes":"","quick":true,"updated_at":1}"#;
    let parsed: Entry = serde_json::from_str(old).unwrap();
    assert!(parsed.password_history.is_empty());
    // And an entry without history writes no field, so older apps read it unchanged.
    assert!(!serde_json::to_string(&a).unwrap().contains("password_history"));
}

#[test]
fn history_syncs_between_devices_with_the_entry() {
    let (vault, u) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    save(&vault, &u, &mut mac, &login("a", "one", 10));
    sync(&vault, &mut mac, &mut phone);
    let shown = u.reconcile(&vault, &mut mac, 15, &mut OsRng).unwrap().entries[0].clone();
    save(&vault, &u, &mut mac, &edit(&shown, "two", 20));
    u.reconcile(&vault, &mut mac, 21, &mut OsRng).unwrap();
    sync(&vault, &mut mac, &mut phone);
    let on_phone = u.reconcile(&vault, &mut phone, 22, &mut OsRng).unwrap().entries[0].clone();
    assert_eq!(on_phone.password, "two");
    assert_eq!(past(&on_phone.password_history), [("one", 20)]);
    // The phone changes it again; the Mac gets both earlier passwords.
    save(&vault, &u, &mut phone, &edit(&on_phone, "three", 30));
    u.reconcile(&vault, &mut phone, 31, &mut OsRng).unwrap();
    sync(&vault, &mut phone, &mut mac);
    let on_mac = u.reconcile(&vault, &mut mac, 32, &mut OsRng).unwrap().entries[0].clone();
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
    let marker = Entry { deleted: true, updated_at: 30, ..b.clone() };
    assert!(!marker.password_history.is_empty());
    save(&vault, &u, &mut mac, &marker);
    let got = u.reconcile(&vault, &mut mac, 31, &mut OsRng).unwrap();
    assert!(got.entries.is_empty());
    sync(&vault, &mut mac, &mut phone);
    for log in [&mut mac, &mut phone] {
        assert!(u.reconcile(&vault, log, 40, &mut OsRng).unwrap().entries.is_empty());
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
    let planted = vec![PastPassword { password: "planted".into(), replaced_at: 5 }];
    // A new login saved while locked, with a history: accepted without it.
    let new = Entry { host: "mail.example".into(), password_history: planted.clone(), ..login("x", "m", 12) };
    assert!(log.add(&vault.seal_entry(&new, &mut OsRng).unwrap()));
    // A change of the existing login saved while locked, with a history.
    let change = Entry { password_history: planted.clone(), ..login("y", "two", 13) };
    assert!(log.add(&vault.seal_entry(&change, &mut OsRng).unwrap()));
    let got = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
    let mail = got.entries.iter().find(|e| e.host == "mail.example").unwrap();
    assert!(mail.password_history.is_empty());
    assert_eq!(got.pending.len(), 1);
    let p = &got.pending[0];
    u.resolve(&vault, &mut log, &p.record, Resolution::Update { entry_id: "a".into() }, 30, &mut OsRng).unwrap();
    let got = u.reconcile(&vault, &mut log, 31, &mut OsRng).unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(bank.password, "two");
    assert_eq!(past(&bank.password_history), [("one", 30)]);
}
