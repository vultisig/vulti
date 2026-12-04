//! Typed items (cards, IDs, Wi-Fi, secure notes, SSH keys) on an entry:
//! they seal, sync, reload and reconcile like logins, older records still
//! read, older versions can still read and sync newer ones, and nothing of
//! an item reaches the quick tier or a locked device's proposals.

mod common;

use common::{save, setup, sync};
use serde::Deserialize;
use vulti_core::item::{self, Item};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::Entry;

fn login(id: &str, host: &str, at: u64) -> Entry {
    common::login(id, host, "alice", "pw", at)
}

fn typed(
    id: &str,
    kind: &str,
    title: &str,
    fields: &[(&str, &str)],
    notes: &str,
    at: u64,
) -> Entry {
    Entry {
        host: String::new(),
        username: String::new(),
        password: String::new(),
        notes: notes.into(),
        quick: false,
        item: Some(Item {
            kind: kind.into(),
            title: title.into(),
            folder: String::new(),
            fields: fields
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect(),
        }),
        ..login(id, "", at)
    }
}

/// One of each kind, with every field of the kind filled in.
fn one_of_each(at: u64) -> Vec<Entry> {
    vec![
        typed(
            "card",
            item::CARD,
            "Visa",
            &[("cardholder", "A Smith"), ("number", "4111111111111111"), ("expiry", "08/29"), ("cvv", "123"), ("pin", "0000")],
            "travel card",
            at,
        ),
        typed(
            "id",
            item::IDENTITY,
            "Passport",
            &[
                ("document", "Passport"),
                ("name", "Alice Smith"),
                ("number", "PA1234567"),
                ("issuer", "NZ"),
                ("issued", "2021-03-01"),
                ("expires", "2031-03-01"),
            ],
            "",
            at,
        ),
        typed("wifi", item::WIFI, "Home", &[("ssid", "Home 5G"), ("password", "correct horse"), ("security", "WPA")], "", at),
        typed("note", item::NOTE, "Safe combination", &[], "12-34-56\nturn left first", at),
        typed(
            "ssh",
            item::SSH,
            "github",
            &[
                ("private_key", "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk\n-----END OPENSSH PRIVATE KEY-----\n"),
                ("public_key", "ssh-ed25519 AAAAC3Nza alice@mac"),
                ("passphrase", "hunter2"),
            ],
            "",
            at,
        ),
    ]
}

/// What a device stores and reads back (a restart).
fn reload(log: &VaultLog) -> VaultLog {
    serde_json::from_slice(&serde_json::to_vec(log).unwrap()).unwrap()
}

const NOW: u64 = 1000;

#[test]
fn every_kind_round_trips_through_save_sync_and_reload() {
    let (vault, u) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    let items = one_of_each(10);
    for e in &items {
        save(&vault, &u, &mut mac, e);
    }
    save(&vault, &u, &mut mac, &login("l", "bank.com", 10));
    sync(&vault, &mut mac, &mut phone);
    let mut phone = reload(&phone);
    let got = u.reconcile(&vault, &mut phone, NOW, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 6);
    for e in &items {
        assert_eq!(
            got.entries.iter().find(|g| g.id == e.id),
            Some(e),
            "{}",
            e.id
        );
    }
    assert!(got.blobs.is_empty() && got.pending.is_empty() && got.dropped == 0);

    // An edit on the phone (a new CVV, a renamed network) wins on the Mac.
    let mut card = items[0].clone();
    card.item
        .as_mut()
        .unwrap()
        .fields
        .insert("cvv".into(), "999".into());
    card.updated_at = 20;
    save(&vault, &u, &mut phone, &card);
    sync(&vault, &mut phone, &mut mac);
    let mut mac = reload(&mac);
    let there = u.reconcile(&vault, &mut mac, NOW, &mut OsRng).unwrap();
    assert_eq!(there.entries.iter().find(|e| e.id == "card"), Some(&card));

    // A delete (the apps clear the item on the marker) removes it everywhere.
    let marker = Entry {
        deleted: true,
        updated_at: 30,
        item: None,
        notes: String::new(),
        ..items[4].clone()
    };
    save(&vault, &u, &mut mac, &marker);
    sync(&vault, &mut mac, &mut phone);
    let after = u.reconcile(&vault, &mut phone, NOW, &mut OsRng).unwrap();
    assert!(after.entries.iter().all(|e| e.id != "ssh"));
    assert_eq!(after.entries.len(), 5);
}

/// The entry as it was before items existed, the way an older app version
/// decodes a record. serde ignores fields it does not know.
#[derive(Deserialize, Debug)]
#[allow(dead_code)]
struct OldEntry {
    id: String,
    host: String,
    username: String,
    password: String,
    notes: String,
    quick: bool,
    #[serde(default)]
    created_at: u64,
    updated_at: u64,
    #[serde(default)]
    deleted: bool,
}

#[test]
fn old_records_read_and_old_versions_read_new_ones() {
    // A login written by an older version: no `item` (nor `file`, `totp`, ...).
    let old = r#"{"id":"a","host":"bank.com","username":"alice","password":"pw","notes":"","quick":true,"updated_at":5}"#;
    let e: Entry = serde_json::from_str(old).unwrap();
    assert_eq!(e.item, None);
    assert_eq!(e.password, "pw");
    // And a login is still written without the field.
    assert!(!serde_json::to_string(&login("a", "bank.com", 5))
        .unwrap()
        .contains("item"));

    // An older version reads an item entry as an empty login: it parses (so
    // it is not dropped and retired) and syncs as ciphertext like any record.
    for e in one_of_each(10) {
        let json = serde_json::to_string(&e).unwrap();
        let seen: OldEntry = serde_json::from_str(&json).unwrap();
        assert_eq!(
            (seen.id.as_str(), seen.host.as_str(), seen.password.as_str()),
            (e.id.as_str(), "", "")
        );
        assert!(!seen.quick);
    }

    // An item of a kind this version does not know, with fields it does not
    // know, survives a reconcile unchanged.
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let future = typed(
        "f",
        "bank",
        "Savings",
        &[("iban", "DE00 1234"), ("bic", "ABCDEF")],
        "",
        10,
    );
    save(&vault, &u, &mut log, &future);
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!(got.entries, vec![future]);
}

#[test]
fn items_reach_a_locked_get_only_as_items_and_never_come_from_a_locked_device() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let mut items = one_of_each(10);
    // Even one marked quick, with a password and a host, is never a login.
    items[2].quick = true;
    items[2].host = "wifi.example".into();
    items[2].password = "x".into();
    for e in &items {
        save(&vault, &u, &mut log, e);
    }
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    // A locked Get finds them by title and kind (SPEC.md 6.24, 6.25;
    // tests/cards.rs, tests/quick_items.rs), never by a host: no fill.
    let quick = QuickStore::rebuild(&device, &got.entries, 0, &mut OsRng).unwrap();
    assert!(!quick.is_empty());
    assert!(quick.find(&device, "wifi.example").unwrap().is_empty());
    assert!(quick
        .get(&device, "wifi.example")
        .unwrap()
        .unwrap_or_default()
        .is_empty());
    for found in quick.find_with_files(&device, "wifi").unwrap() {
        assert!(
            found.password.is_empty() && found.item.is_some(),
            "an item, never a login"
        );
    }

    // A locked device cannot pass a login off as an item: one with a
    // password or a host is dropped.
    let mut planted = typed("p", item::CARD, "Planted", &[("number", "4000")], "", 10);
    planted.password = "pw".into();
    planted.host = "shop.example".into();
    assert!(log.add(&vault.seal_entry(&planted, &mut OsRng).unwrap()));
    let after = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((after.accepted, after.dropped), (0, 1));
    assert_eq!(after.entries.len(), 5);
}

#[test]
fn a_locked_device_adds_a_new_item_and_never_edits_one() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let home = typed(
        "h",
        item::WIFI,
        "Home",
        &[("ssid", "Home"), ("password", "w1f1")],
        "router",
        10,
    );
    save(&vault, &u, &mut log, &home);
    u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();

    // A locked Add of a Wi-Fi network: a new entry at the next unlock, with a
    // derived id, everything it was given kept.
    let farm = typed(
        "chosen-by-device",
        item::WIFI,
        "Starlink Farm",
        &[
            ("ssid", "Starlink Farm"),
            ("password", "dish"),
            ("security", "WPA"),
        ],
        "shed",
        20,
    );
    let sealed = vault.seal_entry(&farm, &mut OsRng).unwrap();
    assert!(log.add(&sealed));
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((got.accepted, got.dropped), (1, 0));
    let added = got
        .entries
        .iter()
        .find(|e| e.id == vulti_core::sync::accepted_entry_id(&sealed))
        .unwrap();
    assert_eq!(added.item, farm.item);
    assert_eq!(added.notes, "shed");
    assert_eq!((added.created_at, added.updated_at), (NOW, NOW));
    assert!(got.entries.iter().all(|e| e.id != "chosen-by-device"));

    // Two of the same title stay two: an item never matches another.
    let again = vault.seal_entry(&farm, &mut OsRng).unwrap();
    assert!(log.add(&again));
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!(got.accepted, 1);
    assert_eq!(
        got.entries.iter().filter(|e| e.item == farm.item).count(),
        2
    );

    // Never an edit of an existing item, nor a delete.
    let mut edit = home.clone();
    edit.edit_of = Some(String::new());
    edit.item
        .as_mut()
        .unwrap()
        .fields
        .insert("password".into(), "stolen".into());
    let mut gone = home.clone();
    gone.deleted = true;
    for e in [&edit, &gone] {
        assert!(log.add(&vault.seal_entry(e, &mut OsRng).unwrap()));
    }
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((got.accepted, got.dropped), (0, 2));
    let kept = got.entries.iter().find(|e| e.id == "h").unwrap();
    assert_eq!(kept.item.as_ref().unwrap().fields["password"], "w1f1");
}
