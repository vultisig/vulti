//! Typed items (cards, IDs, Wi-Fi, secure notes, SSH keys) on an entry:
//! they seal, sync, reload and reconcile like logins, older records still
//! read, older versions can still read and sync newer ones, and nothing of
//! an item reaches the quick tier or a locked device's proposals.
use rand_core::OsRng;
use serde::Deserialize;
use std::collections::BTreeMap;
use vulti_core::item::{self, Item};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::sharing::{dkg_deal, dkg_finalize, KeyShare};
use vulti_core::sync::VaultLog;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};
use vulti_core::Scalar;

fn shares() -> Vec<KeyShare> {
    let m = [1u8, 2, 3];
    let dealt: Vec<_> = m.iter().map(|&i| dkg_deal(i, 2, b"t", &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    m.iter()
        .map(|&me| {
            let s: BTreeMap<u8, Scalar> =
                dealt.iter().zip(m).map(|((sec, _), d)| (d, sec.share_for(me).unwrap())).collect();
            dkg_finalize(me, 2, &m, b"t", &dealings, &s).unwrap()
        })
        .collect()
}

fn setup() -> (VaultPublic, UnlockedVault) {
    let s = shares();
    let vault = VaultPublic::create(&s[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let partials =
        [partial_unlock(&s[0], &ch, &mut OsRng).unwrap(), partial_unlock(&s[1], &ch, &mut OsRng).unwrap()];
    (vault.clone(), vault.unlock(&s[0].public, &partials).unwrap())
}

fn login(id: &str, host: &str, at: u64) -> Entry {
    Entry {
        login_url: None,
        password_history: Vec::new(),
        passkey: None,
        id: id.into(),
        host: host.into(),
        username: "alice".into(),
        password: "pw".into(),
        notes: String::new(),
        quick: true,
        created_at: at,
        updated_at: at,
        deleted: false,
        file: None,
        totp: None,
        edit_of: None,
        item: None,
    }
}

fn typed(id: &str, kind: &str, title: &str, fields: &[(&str, &str)], notes: &str, at: u64) -> Entry {
    Entry {
        host: String::new(),
        username: String::new(),
        password: String::new(),
        notes: notes.into(),
        quick: false,
        item: Some(Item {
            kind: kind.into(),
            title: title.into(),
            fields: fields.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect(),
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

fn save(vault: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&u.seal_entry(vault, e, &mut OsRng).unwrap()));
}

/// Sync both ways using the wire messages, as two devices would.
fn sync(vault: &VaultPublic, a: &mut VaultLog, b: &mut VaultLog) {
    let (sa, sb) = (a.summary(), b.summary());
    let to_a = serde_json::to_vec(&b.delta_for(&sa)).unwrap();
    let to_b = serde_json::to_vec(&a.delta_for(&sb)).unwrap();
    a.apply(vault, &serde_json::from_slice(&to_a).unwrap()).unwrap();
    b.apply(vault, &serde_json::from_slice(&to_b).unwrap()).unwrap();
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
        assert_eq!(got.entries.iter().find(|g| g.id == e.id), Some(e), "{}", e.id);
    }
    assert!(got.blobs.is_empty() && got.pending.is_empty() && got.dropped == 0);

    // An edit on the phone (a new CVV, a renamed network) wins on the Mac.
    let mut card = items[0].clone();
    card.item.as_mut().unwrap().fields.insert("cvv".into(), "999".into());
    card.updated_at = 20;
    save(&vault, &u, &mut phone, &card);
    sync(&vault, &mut phone, &mut mac);
    let mut mac = reload(&mac);
    let there = u.reconcile(&vault, &mut mac, NOW, &mut OsRng).unwrap();
    assert_eq!(there.entries.iter().find(|e| e.id == "card"), Some(&card));

    // A delete (the apps clear the item on the marker) removes it everywhere.
    let marker = Entry { deleted: true, updated_at: 30, item: None, notes: String::new(), ..items[4].clone() };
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
    assert!(!serde_json::to_string(&login("a", "bank.com", 5)).unwrap().contains("item"));

    // An older version reads an item entry as an empty login: it parses (so
    // it is not dropped and retired) and syncs as ciphertext like any record.
    for e in one_of_each(10) {
        let json = serde_json::to_string(&e).unwrap();
        let seen: OldEntry = serde_json::from_str(&json).unwrap();
        assert_eq!((seen.id.as_str(), seen.host.as_str(), seen.password.as_str()), (e.id.as_str(), "", ""));
        assert!(!seen.quick);
    }

    // An item of a kind this version does not know, with fields it does not
    // know, survives a reconcile unchanged.
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let future = typed("f", "bank", "Savings", &[("iban", "DE00 1234"), ("bic", "ABCDEF")], "", 10);
    save(&vault, &u, &mut log, &future);
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!(got.entries, vec![future]);
}

#[test]
fn items_never_reach_the_quick_tier_or_come_from_a_locked_device() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    let mut items = one_of_each(10);
    // Even one marked quick, with a password and a host, stays out.
    items[2].quick = true;
    items[2].host = "wifi.example".into();
    items[2].password = "x".into();
    for e in &items {
        save(&vault, &u, &mut log, e);
    }
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let quick = QuickStore::rebuild(&device, &got.entries, 0, &mut OsRng).unwrap();
    assert_eq!(quick.len(), 0);

    // A locked device cannot add an item, even with a password set.
    let mut planted = typed("p", item::CARD, "Planted", &[("number", "4000")], "", 10);
    planted.password = "pw".into();
    planted.host = "shop.example".into();
    assert!(log.add(&vault.seal_entry(&planted, &mut OsRng).unwrap()));
    let after = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((after.accepted, after.dropped), (0, 1));
    assert_eq!(after.entries.len(), 5);
}
