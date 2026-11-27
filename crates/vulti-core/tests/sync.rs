use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::sharing::{dkg_deal, dkg_finalize, KeyShare};
use vulti_core::sync::VaultLog;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Credential, Entry, UnlockedVault, VaultPublic};
use vulti_core::{Error, Scalar};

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
    let unlocked = vault.unlock(&s[0].public, &partials).unwrap();
    (vault, unlocked)
}

fn entry(id: &str, host: &str, user: &str, pw: &str, at: u64) -> Entry {
    Entry {
        id: id.into(),
        host: host.into(),
        username: user.into(),
        password: pw.into(),
        notes: String::new(),
        quick: true,
        updated_at: at,
        deleted: false,
    }
}

fn add(vault: &VaultPublic, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&vault.seal_entry(e, &mut OsRng).unwrap()));
}

/// Sync both ways using the wire messages, as two devices would.
fn sync(vault: &VaultPublic, a: &mut VaultLog, b: &mut VaultLog) {
    let (sa, sb) = (a.summary(), b.summary());
    let to_a = serde_json::to_vec(&b.delta_for(&sa)).unwrap();
    let to_b = serde_json::to_vec(&a.delta_for(&sb)).unwrap();
    a.apply(vault, &serde_json::from_slice(&to_a).unwrap()).unwrap();
    b.apply(vault, &serde_json::from_slice(&to_b).unwrap()).unwrap();
}

#[test]
fn locked_devices_sync_by_union_and_converge() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone, mut backup) = (VaultLog::default(), VaultLog::default(), VaultLog::default());
    add(&vault, &mut mac, &entry("a", "bank.com", "alice", "pw1", 10));
    add(&vault, &mut phone, &entry("b", "mail.example", "alice", "pw2", 11));
    add(&vault, &mut backup, &entry("c", "shop.example", "alice", "pw3", 12));

    sync(&vault, &mut mac, &mut phone);
    sync(&vault, &mut phone, &mut backup);
    sync(&vault, &mut backup, &mut mac);
    assert_eq!(mac, phone);
    assert_eq!(phone, backup);
    assert_eq!(mac.len(), 3);
    // Nothing readable in what gets stored or sent.
    let disk = serde_json::to_string(&mac).unwrap();
    assert!(!disk.contains("bank") && !disk.contains("alice") && !disk.contains("pw1"));
    // Already in sync: nothing to send.
    assert!(mac.delta_for(&phone.summary()).records.is_empty());

    let got = unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    let hosts: Vec<_> = got.entries.iter().map(|e| e.host.as_str()).collect();
    assert_eq!(hosts, ["bank.com", "mail.example", "shop.example"]);
}

#[test]
fn newest_edit_wins_and_old_versions_are_retired_everywhere() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    add(&vault, &mut mac, &entry("a", "bank.com", "alice", "old", 10));
    sync(&vault, &mut mac, &mut phone);

    add(&vault, &mut mac, &entry("a", "bank.com", "alice", "new", 20));
    let got = unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].password, "new");
    assert_eq!(mac.len(), 1);

    // The locked phone drops the old version on sync, and can't get it back.
    assert_eq!(phone.len(), 1);
    sync(&vault, &mut mac, &mut phone);
    assert_eq!(phone, mac);
    let old_only = {
        let mut l = VaultLog::default();
        add(&vault, &mut l, &entry("zzz", "x.example", "u", "p", 1));
        l
    };
    sync(&vault, &mut phone, &mut old_only.clone());
    assert_eq!(phone.len(), 2);

    // Reconcile is idempotent.
    let before = mac.clone();
    unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    assert_eq!(mac, before);
}

#[test]
fn login_saved_while_locked_folds_into_the_existing_entry() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    let mut original = entry("aaa", "bank.com", "alice", "old-pw", 10);
    original.notes = "security question: blue".into();
    original.quick = false;
    add(&vault, &mut mac, &original);
    add(&vault, &mut mac, &entry("bbb", "bank.com", "bob", "bob-pw", 10));
    sync(&vault, &mut mac, &mut phone);

    // Phone, locked, saves a changed password from the browser. It cannot
    // see the existing entry, so it gets a new id and a subdomain host.
    add(&vault, &mut phone, &entry("zzz", "login.bank.com", "alice", "new-pw", 30));
    sync(&vault, &mut mac, &mut phone);

    let got = unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    assert_eq!(got.merged, 1);
    assert_eq!(got.entries.len(), 2);
    let alice = got.entries.iter().find(|e| e.username == "alice").unwrap();
    assert_eq!(alice.id, "aaa");
    assert_eq!(alice.host, "bank.com");
    assert_eq!(alice.password, "new-pw");
    assert_eq!(alice.notes, "security question: blue");
    assert!(alice.quick);
    assert_eq!(got.entries.iter().find(|e| e.username == "bob").unwrap().password, "bob-pw");
    assert_eq!(mac.len(), 2);

    // Both devices reconciling independently still converge to one entry.
    let mut phone_copy = phone.clone();
    unlocked.reconcile(&vault, &mut phone_copy, &mut OsRng).unwrap();
    sync(&vault, &mut mac, &mut phone_copy);
    let again = unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    assert_eq!(again.entries, got.entries);
    assert_eq!(again.merged, 0);
    assert_eq!(mac.len(), 2);
}

#[test]
fn delete_beats_an_older_offline_edit_but_not_a_newer_one() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    add(&vault, &mut mac, &entry("a", "bank.com", "alice", "pw", 10));
    add(&vault, &mut mac, &entry("b", "mail.example", "alice", "pw", 10));
    sync(&vault, &mut mac, &mut phone);

    // Phone (offline) edits both: "a" before the delete, "b" after it.
    add(&vault, &mut phone, &entry("a", "bank.com", "alice", "stale-edit", 15));
    add(&vault, &mut phone, &entry("b", "mail.example", "alice", "later-edit", 50));
    for id in ["a", "b"] {
        let mut gone = entry(id, "", "", "", 20);
        gone.deleted = true;
        add(&vault, &mut mac, &gone);
    }
    assert!(unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap().entries.is_empty());

    sync(&vault, &mut mac, &mut phone);
    let got = unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].password, "later-edit");
}

#[test]
fn a_single_device_cannot_delete_or_replace_records() {
    let (vault, unlocked) = setup();
    let (mut mac, mut rogue) = (VaultLog::default(), VaultLog::default());
    add(&vault, &mut mac, &entry("a", "bank.com", "alice", "pw", 10));
    sync(&vault, &mut mac, &mut rogue);
    let victim = mac.summary().records.into_iter().next().unwrap();

    // Forged removal: signed with a key from a different vault.
    let (other_vault, other_unlocked) = setup();
    let mut forged = rogue.clone();
    add(&other_vault, &mut forged, &entry("a", "bank.com", "alice", "evil", 99));
    other_unlocked.reconcile(&other_vault, &mut forged, &mut OsRng).unwrap();
    let mut delta = forged.delta_for(&mac.summary());
    assert!(!delta.retired.is_empty());
    // Point one of those (validly signed, wrong vault) removals at the victim.
    let sig = delta.retired.values().next().unwrap().clone();
    delta.retired.insert(victim.clone(), sig);
    let before = mac.clone();
    assert_eq!(mac.apply(&vault, &delta), Err(Error::BadRetirement));
    assert_eq!(mac, before);

    // Junk records are accepted while locked, then cleaned up on unlock.
    assert!(mac.add(b"not a real record"));
    let got = unlocked.reconcile(&vault, &mut mac, &mut OsRng).unwrap();
    assert_eq!(got.unreadable, 1);
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].password, "pw");
    assert!(!mac.add(b"not a real record"));
}

#[test]
fn quick_store_is_rebuilt_from_the_unlocked_vault() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    add(&vault, &mut log, &entry("a", "bank.com", "alice", "pw-a", 10));
    add(&vault, &mut log, &entry("b", "www.bank.com", "bob", "pw-b", 10));
    let mut full_only = entry("c", "tax.example", "alice", "pw-c", 10);
    full_only.quick = false;
    add(&vault, &mut log, &full_only);
    let mut note = entry("d", "", "", "", 10);
    note.notes = "wifi password".into();
    add(&vault, &mut log, &note);

    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let entries = unlocked.reconcile(&vault, &mut log, &mut OsRng).unwrap().entries;
    assert_eq!(entries.len(), 4);
    let store = QuickStore::rebuild(&device, &entries, 3, &mut OsRng).unwrap();
    assert_eq!(store.len(), 1 + 3);
    let bank = store.get(&device, "bank.com").unwrap().unwrap();
    assert_eq!(bank.len(), 2);
    assert!(bank.contains(&Credential { username: "bob".into(), password: "pw-b".into() }));
    assert_eq!(store.get(&device, "tax.example").unwrap(), None);

    // After a delete, the next rebuild no longer has the site.
    for id in ["a", "b"] {
        let mut gone = entry(id, "", "", "", 20);
        gone.deleted = true;
        add(&vault, &mut log, &gone);
    }
    let entries = unlocked.reconcile(&vault, &mut log, &mut OsRng).unwrap().entries;
    let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    assert_eq!(store.get(&device, "bank.com").unwrap(), None);
    assert!(store.is_empty());
}
