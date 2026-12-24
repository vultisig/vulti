//! The vault log: locked saves, sync, reconcile, files and the decoy vault.

mod common;

use common::{
    create, cred, dkg_k, locked_save, login as entry, save, setup, sync, unlock, MEMBERS,
};
use vulti_core::blob::{blob_id, is_blob_id, open_file, seal_file, FileRef, MAX_FILE};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Resolution, VaultLog};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::Entry;
use vulti_core::Error;

fn gone(id: &str, at: u64) -> Entry {
    Entry {
        deleted: true,
        ..entry(id, "", "", "", at)
    }
}

const NOW: u64 = 1000;

#[test]
fn locked_devices_sync_by_union_and_new_logins_are_accepted() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone, mut backup) = (
        VaultLog::default(),
        VaultLog::default(),
        VaultLog::default(),
    );
    locked_save(
        &vault,
        &mut mac,
        &entry("a", "bank.com", "alice", "pw1", 10),
    );
    locked_save(
        &vault,
        &mut phone,
        &entry("b", "mail.example", "alice", "pw2", 11),
    );
    locked_save(
        &vault,
        &mut backup,
        &entry("c", "shop.example", "alice", "pw3", 12),
    );

    sync(&vault, &mut mac, &mut phone);
    sync(&vault, &mut phone, &mut backup);
    sync(&vault, &mut backup, &mut mac);
    assert_eq!(mac, phone);
    assert_eq!(phone, backup);
    assert_eq!(mac.len(), 3);
    let disk = serde_json::to_string(&mac).unwrap();
    assert!(!disk.contains("bank") && !disk.contains("alice") && !disk.contains("pw1"));
    assert!(mac.delta_for(&phone.summary()).records.is_empty());

    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    let hosts: Vec<_> = got.entries.iter().map(|e| e.host.as_str()).collect();
    assert_eq!(hosts, ["bank.com", "mail.example", "shop.example"]);
    assert_eq!((got.accepted, got.pending.len(), got.dropped), (3, 0, 0));
    // The ids the locked devices chose are not used; each is dated by its save.
    assert!(got
        .entries
        .iter()
        .zip([10, 11, 12])
        .all(|(e, at)| e.id.len() == 32
            && !["a", "b", "c"].contains(&e.id.as_str())
            && e.updated_at == at
            && e.created_at == at));

    // Idempotent, and two devices accepting independently agree.
    let before = mac.clone();
    let again = unlocked
        .reconcile(&vault, &mut mac, NOW + 5, &mut OsRng)
        .unwrap();
    assert_eq!(mac, before);
    assert_eq!(again.entries, got.entries);
    unlocked
        .reconcile(&vault, &mut phone, NOW + 9, &mut OsRng)
        .unwrap();
    sync(&vault, &mut mac, &mut phone);
    let merged = unlocked
        .reconcile(&vault, &mut mac, NOW + 20, &mut OsRng)
        .unwrap();
    assert_eq!(merged.entries.len(), 3);
    let ids = |v: &[Entry]| v.iter().map(|e| e.id.clone()).collect::<Vec<_>>();
    assert_eq!(ids(&merged.entries), ids(&got.entries));
}

#[test]
fn newest_edit_wins_and_old_versions_are_retired_everywhere() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    save(
        &vault,
        &unlocked,
        &mut mac,
        &entry("a", "bank.com", "alice", "old", 10),
    );
    sync(&vault, &mut mac, &mut phone);

    save(
        &vault,
        &unlocked,
        &mut mac,
        &entry("a", "bank.com", "alice", "new", 20),
    );
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].password, "new");
    assert_eq!(got.entries[0].id, "a");
    assert_eq!(mac.len(), 1);

    sync(&vault, &mut mac, &mut phone);
    assert_eq!(phone, mac);
    let before = mac.clone();
    unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(mac, before);
}

#[test]
fn a_locked_save_for_an_existing_login_waits_for_confirmation() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    let mut original = entry("aaa", "bank.com", "alice", "old-pw", 10);
    original.notes = "security question: blue".into();
    original.quick = false;
    save(&vault, &unlocked, &mut mac, &original);
    save(
        &vault,
        &unlocked,
        &mut mac,
        &entry("bbb", "bank.com", "bob", "bob-pw", 10),
    );
    sync(&vault, &mut mac, &mut phone);

    // Phone, locked, saves a changed password from the browser.
    locked_save(
        &vault,
        &mut phone,
        &entry("zzz", "login.bank.com", "alice", "new-pw", 30),
    );
    sync(&vault, &mut mac, &mut phone);

    // Nothing changes until the user decides.
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), 2);
    assert_eq!(
        got.entries
            .iter()
            .find(|e| e.username == "alice")
            .unwrap()
            .password,
        "old-pw"
    );
    assert_eq!(got.pending.len(), 1);
    let p = &got.pending[0];
    assert_eq!(
        (p.username.as_str(), p.password.as_str(), p.saved_at),
        ("alice", "new-pw", 30)
    );
    assert_eq!(p.matches, ["aaa"]);
    // Still pending after another reconcile and a sync.
    sync(&vault, &mut mac, &mut phone);
    assert_eq!(
        unlocked
            .reconcile(&vault, &mut mac, NOW, &mut OsRng)
            .unwrap()
            .pending
            .len(),
        1
    );

    // Accept: only the password changes.
    unlocked
        .resolve(
            &vault,
            &mut mac,
            &p.record,
            Resolution::Update {
                entry_id: "aaa".into(),
            },
            NOW,
            &mut OsRng,
        )
        .unwrap();
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert!(got.pending.is_empty());
    assert_eq!(got.entries.len(), 2);
    let alice = got.entries.iter().find(|e| e.username == "alice").unwrap();
    assert_eq!(
        (
            alice.id.as_str(),
            alice.host.as_str(),
            alice.password.as_str()
        ),
        ("aaa", "bank.com", "new-pw")
    );
    assert_eq!(alice.notes, "security question: blue");
    assert!(
        !alice.quick,
        "accepting a save must not switch the quick tier on"
    );
    assert_eq!(alice.updated_at, NOW);
    assert_eq!(alice.created_at, 10, "date added survives an accepted save");
    assert_eq!(mac.len(), 2);

    // The proposal is gone on the phone too after sync, and cannot return.
    sync(&vault, &mut mac, &mut phone);
    assert_eq!(phone, mac);
}

#[test]
fn a_locked_edit_can_change_username_and_notes_once_approved() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    let mut original = entry("aaa", "bank.com", "alice", "old-pw", 10);
    original.notes = "old notes".into();
    save(&vault, &unlocked, &mut mac, &original);
    sync(&vault, &mut mac, &mut phone);

    // Phone, locked, edits alice: new username, password and notes.
    let mut edit = entry("zzz", "bank.com", "alice.b", "new-pw", 30);
    edit.notes = "new notes".into();
    edit.edit_of = Some("alice".into());
    locked_save(&vault, &mut phone, &edit);
    // An edit that changes nothing is dropped.
    let mut same = entry("yyy", "bank.com", "alice", "old-pw", 31);
    same.notes = "old notes".into();
    same.edit_of = Some("alice".into());
    locked_save(&vault, &mut phone, &same);
    sync(&vault, &mut mac, &mut phone);

    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(
        got.entries,
        vec![original.clone()],
        "nothing changes until approved"
    );
    assert_eq!(got.pending.len(), 1);
    let p = &got.pending[0];
    assert_eq!(
        (p.username.as_str(), p.notes.as_str(), p.edit_of.as_deref()),
        ("alice.b", "new notes", Some("alice"))
    );
    assert_eq!(p.matches, ["aaa"]);

    unlocked
        .resolve(
            &vault,
            &mut mac,
            &p.record,
            Resolution::Update {
                entry_id: "aaa".into(),
            },
            NOW,
            &mut OsRng,
        )
        .unwrap();
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert!(got.pending.is_empty());
    let e = &got.entries[0];
    assert_eq!(
        (
            e.id.as_str(),
            e.username.as_str(),
            e.password.as_str(),
            e.notes.as_str(),
            e.edit_of.as_ref()
        ),
        ("aaa", "alice.b", "new-pw", "new notes", None)
    );

    // A plain locked Add for an existing login still changes only the password.
    let mut add = entry("xxx", "bank.com", "alice.b", "add-pw", 40);
    add.notes = "ignored".into();
    locked_save(&vault, &mut phone, &add);
    sync(&vault, &mut mac, &mut phone);
    let p = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap()
        .pending
        .remove(0);
    assert_eq!(p.edit_of, None);
    unlocked
        .resolve(
            &vault,
            &mut mac,
            &p.record,
            Resolution::Update {
                entry_id: "aaa".into(),
            },
            NOW + 1,
            &mut OsRng,
        )
        .unwrap();
    let e = unlocked
        .reconcile(&vault, &mut mac, NOW + 1, &mut OsRng)
        .unwrap()
        .entries
        .remove(0);
    assert_eq!(
        (e.password.as_str(), e.notes.as_str()),
        ("add-pw", "new notes")
    );

    // An edit whose login is gone becomes a new login, never carrying edit_of.
    let mut orphan = entry("www", "other.com", "carol", "c-pw", 50);
    orphan.edit_of = Some("nobody".into());
    locked_save(&vault, &mut phone, &orphan);
    sync(&vault, &mut mac, &mut phone);
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW + 2, &mut OsRng)
        .unwrap();
    let carol = got.entries.iter().find(|e| e.username == "carol").unwrap();
    assert_eq!(carol.edit_of, None);
}

#[test]
fn pending_saves_can_be_rejected_or_kept_separate() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    save(
        &vault,
        &unlocked,
        &mut log,
        &entry("aaa", "bank.com", "alice", "pw", 10),
    );
    locked_save(
        &vault,
        &mut log,
        &entry("x", "bank.com", "alice", "typo", 20),
    );
    locked_save(
        &vault,
        &mut log,
        &entry("y", "app.bank.com", "alice", "other-account", 21),
    );
    locked_save(&vault, &mut log, &entry("z", "bank.com", "alice", "pw", 22)); // same as stored

    let got = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(
        got.pending.len(),
        2,
        "the save equal to the stored password is dropped"
    );
    let typo = got
        .pending
        .iter()
        .find(|p| p.password == "typo")
        .unwrap()
        .record
        .clone();
    let other = got
        .pending
        .iter()
        .find(|p| p.password == "other-account")
        .unwrap()
        .record
        .clone();

    unlocked
        .resolve(&vault, &mut log, &typo, Resolution::Reject, NOW, &mut OsRng)
        .unwrap();
    unlocked
        .resolve(
            &vault,
            &mut log,
            &other,
            Resolution::AddAsNew,
            NOW,
            &mut OsRng,
        )
        .unwrap();
    assert_eq!(
        unlocked.resolve(&vault, &mut log, &typo, Resolution::Reject, NOW, &mut OsRng),
        Err(Error::NoSuchRecord)
    );
    let got = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap();
    assert!(got.pending.is_empty());
    let pws: Vec<_> = got.entries.iter().map(|e| e.password.as_str()).collect();
    assert_eq!(got.entries.len(), 2);
    assert!(pws.contains(&"pw") && pws.contains(&"other-account"));
    // Two deliberate entries for one site and username stay separate.
    let again = unlocked
        .reconcile(&vault, &mut log, NOW + 1, &mut OsRng)
        .unwrap();
    assert_eq!(again.entries, got.entries);
}

#[test]
fn delete_beats_an_older_offline_edit_but_not_a_newer_one() {
    let (vault, unlocked) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    save(
        &vault,
        &unlocked,
        &mut mac,
        &entry("a", "bank.com", "alice", "pw", 10),
    );
    save(
        &vault,
        &unlocked,
        &mut mac,
        &entry("b", "mail.example", "alice", "pw", 10),
    );
    sync(&vault, &mut mac, &mut phone);

    // Unlocked edits made elsewhere while offline: "a" before the delete, "b" after.
    save(
        &vault,
        &unlocked,
        &mut phone,
        &entry("a", "bank.com", "alice", "stale-edit", 15),
    );
    save(
        &vault,
        &unlocked,
        &mut phone,
        &entry("b", "mail.example", "alice", "later-edit", 50),
    );
    save(&vault, &unlocked, &mut mac, &gone("a", 20));
    save(&vault, &unlocked, &mut mac, &gone("b", 20));
    assert!(unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap()
        .entries
        .is_empty());

    sync(&vault, &mut mac, &mut phone);
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].password, "later-edit");
}

/// Everything a single device can do without a second device.
#[test]
fn a_single_device_cannot_change_or_delete_existing_entries() {
    let (vault, unlocked) = setup();
    let (mut mac, mut rogue) = (VaultLog::default(), VaultLog::default());
    let mut real = entry("aaa", "bank.com", "alice", "real-pw", 10);
    real.notes = "keep me".into();
    save(&vault, &unlocked, &mut mac, &real);
    sync(&vault, &mut mac, &mut rogue);
    let victim = mac.summary().records.into_iter().next().unwrap();
    let unchanged = |log: &mut VaultLog| {
        let got = unlocked.reconcile(&vault, log, NOW, &mut OsRng).unwrap();
        assert_eq!(got.entries.iter().find(|e| e.id == "aaa"), Some(&real));
        assert_eq!(
            got.entries.iter().filter(|e| e.host == "bank.com").count(),
            1
        );
        got
    };

    // 1. Overwrite by guessing the site and username, dated far in the future.
    locked_save(
        &vault,
        &mut rogue,
        &entry("anything", "bank.com", "alice", "evil-pw", u64::MAX - 1),
    );
    // 2. Overwrite using the real entry id (known to any once-unlocked device).
    locked_save(
        &vault,
        &mut rogue,
        &entry("aaa", "evil.example", "mallory", "evil-pw2", u64::MAX - 1),
    );
    // 3. Delete using the real entry id.
    locked_save(&vault, &mut rogue, &gone("aaa", u64::MAX - 1));
    sync(&vault, &mut mac, &mut rogue);
    let got = unchanged(&mut mac);
    assert_eq!(got.dropped, 1, "the unauthenticated delete is dropped");
    assert_eq!(got.pending.len(), 1, "the overwrite is only a pending save");
    assert_eq!(got.accepted, 1, "the other is a new login under a fresh id");
    assert!(got.pending[0].password == "evil-pw");
    // Rejecting it leaves no trace.
    unlocked
        .resolve(
            &vault,
            &mut mac,
            &got.pending[0].record,
            Resolution::Reject,
            NOW,
            &mut OsRng,
        )
        .unwrap();

    // 4. A removal signed by a different vault's key, aimed at the real record.
    let (other_vault, other_unlocked) = setup();
    let mut forged = VaultLog::default();
    save(
        &other_vault,
        &other_unlocked,
        &mut forged,
        &entry("q", "x.example", "u", "1", 1),
    );
    save(
        &other_vault,
        &other_unlocked,
        &mut forged,
        &entry("q", "x.example", "u", "2", 2),
    );
    other_unlocked
        .reconcile(&other_vault, &mut forged, NOW, &mut OsRng)
        .unwrap();
    let mut delta = forged.delta_for(&mac.summary());
    let sig = delta
        .retired
        .values()
        .next()
        .expect("one record was retired")
        .clone();
    delta.retired.insert(victim, sig);
    let before = mac.clone();
    assert_eq!(mac.apply(&vault, &delta), Err(Error::BadRetirement));
    assert_eq!(mac, before);

    // 5. A record from another vault that claims to be authenticated.
    let foreign = other_unlocked
        .seal_entry(
            &vault,
            &entry("aaa", "bank.com", "alice", "evil-pw3", u64::MAX),
            &mut OsRng,
        )
        .unwrap();
    assert!(mac.add(&foreign));
    // 6. Junk.
    assert!(mac.add(b"not a real record"));
    let got = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(got.dropped, 2);
    assert_eq!(got.entries.iter().find(|e| e.id == "aaa"), Some(&real));
    assert!(got
        .entries
        .iter()
        .all(|e| !e.password.starts_with("evil-pw") || e.id != "aaa"));
    assert!(!mac.add(b"not a real record"));
}

#[test]
fn quick_store_is_rebuilt_from_the_unlocked_vault() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    save(
        &vault,
        &unlocked,
        &mut log,
        &entry("a", "bank.com", "alice", "pw-a", 10),
    );
    save(
        &vault,
        &unlocked,
        &mut log,
        &entry("b", "www.bank.com", "bob", "pw-b", 10),
    );
    let mut full_only = entry("c", "tax.example", "alice", "pw-c", 10);
    full_only.quick = false;
    save(&vault, &unlocked, &mut log, &full_only);
    let mut note = entry("d", "", "", "", 10);
    note.notes = "wifi password".into();
    save(&vault, &unlocked, &mut log, &note);

    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let entries = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap()
        .entries;
    assert_eq!(entries.len(), 4);
    let store = QuickStore::rebuild(&device, &entries, 3, &mut OsRng).unwrap();
    // One host slot and one name slot for the bank, plus the decoys: the 3
    // asked for, and more to a multiple of 16.
    assert_eq!(store.len(), 16);
    assert_eq!(store.find(&device, "bank").unwrap().len(), 2);
    assert_eq!(store.find(&device, "tax").unwrap(), vec![]);
    let bank = store.get(&device, "bank.com").unwrap().unwrap();
    assert_eq!(bank.len(), 2);
    assert!(bank.contains(&cred("bob", "pw-b")));
    assert_eq!(store.get(&device, "tax.example").unwrap(), None);

    save(&vault, &unlocked, &mut log, &gone("a", 20));
    save(&vault, &unlocked, &mut log, &gone("b", 20));
    let entries = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap()
        .entries;
    let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    assert_eq!(store.get(&device, "bank.com").unwrap(), None);
    assert!(store.is_empty());
}

#[test]
fn the_creating_device_can_open_the_vault_straight_after_setup() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, fresh) = create(&s, &k);
    let mut log = VaultLog::default();
    save(
        &vault,
        &fresh,
        &mut log,
        &entry("a", "bank.com", "alice", "pw", 10),
    );
    assert_eq!(
        fresh
            .reconcile(&vault, &mut log, NOW, &mut OsRng)
            .unwrap()
            .entries
            .len(),
        1
    );
    drop(fresh);
    // Afterwards it is an ordinary vault: two devices unlock it and read the same data.
    let later = unlock(&vault, &s[1], &s[2]);
    let got = later.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!(got.entries[0].password, "pw");
    assert_eq!(got.dropped, 0);
}

/// Encrypts `data` and returns the blob and the entry that points at it.
fn file_entry(id: &str, label: &str, data: &[u8], at: u64) -> (Vec<u8>, Entry) {
    let (blob, blob_id, key) = seal_file(data, &mut OsRng).unwrap();
    let file = FileRef {
        label: label.into(),
        name: format!("{label}.pdf"),
        mime: "application/pdf".into(),
        size: data.len() as u64,
        blob: blob_id,
        key,
        folder: String::new(),
    };
    (
        blob,
        Entry {
            quick: false,
            file: Some(file),
            ..entry(id, "", "", "", at)
        },
    )
}

#[test]
fn a_file_is_sealed_into_a_blob_that_only_its_entry_opens() {
    let data = b"%PDF-1.7 passport scan".to_vec();
    let (blob, e) = file_entry("f1", "passport", &data, 10);
    let file = e.file.clone().unwrap();
    assert_eq!(blob.len(), data.len() + 40);
    assert_eq!(blob_id(&blob), file.blob);
    assert!(is_blob_id(&file.blob));
    assert!(!is_blob_id("../../etc/passwd") && !is_blob_id(&file.blob.to_uppercase()));
    assert!(
        !blob.windows(8).any(|w| w == b"%PDF-1.7"),
        "the blob is ciphertext"
    );
    assert_eq!(open_file(&file, &blob).unwrap(), data);

    // A changed blob, another file's blob, a wrong key and a wrong length all fail.
    let mut bad = blob.clone();
    *bad.last_mut().unwrap() ^= 1;
    assert_eq!(open_file(&file, &bad), Err(Error::Decrypt));
    let (other_blob, other) = file_entry("f2", "tax", b"other", 10);
    assert_eq!(open_file(&file, &other_blob), Err(Error::Decrypt));
    let wrong_key = FileRef {
        key: other.file.clone().unwrap().key,
        ..file.clone()
    };
    assert_eq!(open_file(&wrong_key, &blob), Err(Error::Decrypt));
    let wrong_size = FileRef {
        size: file.size + 1,
        ..file.clone()
    };
    assert_eq!(open_file(&wrong_size, &blob), Err(Error::Decrypt));

    // The same file sealed twice gives unrelated blobs.
    let (again, _) = file_entry("f1", "passport", &data, 10);
    assert_ne!(again, blob);
    assert_eq!(
        seal_file(&vec![0u8; MAX_FILE + 1], &mut OsRng).map(|_| ()),
        Err(Error::FileTooLarge)
    );
    assert!(seal_file(&[], &mut OsRng).is_ok());
}

#[test]
fn file_entries_sync_and_a_delete_names_the_blob_to_drop() {
    let (vault, u) = setup();
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    let (_, passport) = file_entry("f1", "passport", b"scan", 10);
    let blob = passport.file.clone().unwrap().blob;
    save(&vault, &u, &mut mac, &passport);
    save(
        &vault,
        &u,
        &mut mac,
        &entry("a", "bank.com", "alice", "pw", 10),
    );

    let got = u.reconcile(&vault, &mut mac, NOW, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 2);
    assert_eq!(got.blobs, vec![blob.clone()]);
    assert!(got.gone_blobs.is_empty());
    // Only a file's label and name reach the quick tier (so Get can say
    // "Unlock to open"), never its key: bank.com, name "bank", name "passport".
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let quick = QuickStore::rebuild(&device, &got.entries, 0, &mut OsRng).unwrap();
    assert_eq!(quick.len(), 3);
    let hit = quick.find_with_files(&device, "passport").unwrap();
    assert_eq!(hit.len(), 1);
    assert_eq!(
        hit[0].file.as_deref(),
        Some(passport.file.as_ref().unwrap().name.as_str())
    );
    assert!(hit[0].password.is_empty());
    let json = serde_json::to_string(&quick).unwrap();
    assert!(!json.contains(&passport.file.as_ref().unwrap().key));

    // The other device gets the entry (label, name, key) with the log.
    phone.merge_from(&vault, &mac).unwrap();
    let there = u.reconcile(&vault, &mut phone, NOW, &mut OsRng).unwrap();
    assert_eq!(
        there.entries.iter().find(|e| e.id == "f1").unwrap().file,
        passport.file
    );
    assert_eq!(there.blobs, vec![blob.clone()]);

    // Renaming keeps the blob.
    let renamed = Entry {
        updated_at: 20,
        file: Some(FileRef {
            label: "passport 2031".into(),
            ..passport.file.clone().unwrap()
        }),
        ..passport.clone()
    };
    save(&vault, &u, &mut phone, &renamed);
    let after = u.reconcile(&vault, &mut phone, NOW, &mut OsRng).unwrap();
    assert_eq!(after.blobs, vec![blob.clone()]);
    assert!(after.gone_blobs.is_empty());

    // Deleting on the phone tells the Mac, at its next reconcile, to drop the blob.
    save(
        &vault,
        &u,
        &mut phone,
        &Entry {
            deleted: true,
            updated_at: 30,
            ..renamed.clone()
        },
    );
    mac.merge_from(&vault, &phone).unwrap();
    let gone = u.reconcile(&vault, &mut mac, NOW, &mut OsRng).unwrap();
    assert_eq!(gone.entries.len(), 1);
    assert!(gone.blobs.is_empty());
    assert_eq!(gone.gone_blobs, vec![blob.clone()]);

    // A blob still used by a live entry is never reported as gone.
    let copy = Entry {
        id: "f2".into(),
        updated_at: 40,
        ..passport.clone()
    };
    save(&vault, &u, &mut mac, &copy);
    let kept = u.reconcile(&vault, &mut mac, NOW, &mut OsRng).unwrap();
    assert_eq!(kept.blobs, vec![blob]);
    assert!(kept.gone_blobs.is_empty());
}

#[test]
fn a_file_saved_while_locked_becomes_a_new_entry() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &entry("a", "bank.com", "alice", "pw", 10),
    );
    let (_, f) = file_entry("chosen-by-the-locked-device", "tax", b"return", 10);
    locked_save(&vault, &mut log, &f);
    // A locked device still cannot write an empty record.
    locked_save(&vault, &mut log, &entry("x", "", "", "", 10));

    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((got.accepted, got.dropped, got.pending.len()), (1, 1, 0));
    let stored = got.entries.iter().find(|e| e.file.is_some()).unwrap();
    assert_ne!(stored.id, "chosen-by-the-locked-device");
    assert_eq!(stored.file, f.file);
    assert_eq!(got.blobs, vec![f.file.unwrap().blob]);
    // Idempotent.
    let again = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((again.accepted, again.entries.len()), (0, 2));
}

#[test]
fn the_decoy_vault_opens_for_two_devices_and_for_its_real_vault_only() {
    let (s, k) = dkg_k(&MEMBERS);
    let group = &s[0].public.group_public;
    let (real, real_unlocked) = create(&s, &k);
    let decoy = real_unlocked.create_decoy(group, &mut OsRng).unwrap();
    assert_ne!(decoy.entry3, real.entry3);
    assert_ne!(decoy.challenge().unwrap(), real.challenge().unwrap());

    // The real vault's session writes what the decoy holds.
    let managed = real_unlocked.open_decoy(&decoy).unwrap();
    let mut decoy_log = VaultLog::default();
    save(
        &decoy,
        &managed,
        &mut decoy_log,
        &entry("1", "harmless.example", "me", "pw", NOW),
    );

    // Any two devices unlock the decoy like any vault, and read it.
    let opened = unlock(&decoy, &s[1], &s[2]);
    let got = opened
        .reconcile(&decoy, &mut decoy_log, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].host, "harmless.example");

    // Those partials do not open the real vault, and the decoy's session
    // cannot read a record of the real vault.
    let ch = decoy.challenge().unwrap();
    let partials = [
        partial_unlock(&s[1], &ch, &mut OsRng).unwrap(),
        partial_unlock(&s[2], &ch, &mut OsRng).unwrap(),
    ];
    let ks = [(2, s[1].pq.unwrap()), (3, s[2].pq.unwrap())];
    assert!(real.unlock(&s[1].public, &partials, &ks).is_err());
    let mut real_log = VaultLog::default();
    save(
        &real,
        &real_unlocked,
        &mut real_log,
        &entry("2", "bank.example", "me", "secret", NOW),
    );
    let seen = opened
        .reconcile(&real, &mut real_log.clone(), NOW, &mut OsRng)
        .unwrap();
    assert!(seen.entries.is_empty());

    // Another vault's session cannot open this decoy; a decoy has no decoy
    // of its own that the real vault did not make.
    let (_, other) = create(&s, &k);
    assert_eq!(other.open_decoy(&decoy).err(), Some(Error::Decrypt));
    assert_eq!(real_unlocked.open_decoy(&real).err(), Some(Error::Decrypt));
    // Created twice, it is the same key under a different wrapping.
    let again = real_unlocked.create_decoy(group, &mut OsRng).unwrap();
    assert_eq!(again.entry3, decoy.entry3);
    assert!(real_unlocked.open_decoy(&again).is_ok());
}

fn with_page(e: Entry, page: &str) -> Entry {
    Entry {
        login_url: Some(page.into()),
        ..e
    }
}

#[test]
fn the_login_page_stays_in_the_vault_and_old_records_open_without_one() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    let page = "https://accounts.bank.com/signin";
    save(
        &vault,
        &unlocked,
        &mut log,
        &with_page(entry("a", "bank.com", "alice", "pw1", 10), page),
    );
    save(
        &vault,
        &unlocked,
        &mut log,
        &entry("b", "mail.example", "alice", "pw2", 10),
    );
    let got = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries[0].login_url.as_deref(), Some(page));
    assert_eq!(got.entries[1].login_url, None);

    // Additive: a record written before the field parses, and an entry
    // without a login page is written exactly as before.
    let plain = serde_json::to_string(&entry("b", "mail.example", "alice", "pw2", 10)).unwrap();
    assert!(!plain.contains("login_url"));
    let old: Entry = serde_json::from_str(&plain).unwrap();
    assert_eq!(old.login_url, None);

    // Never in the quick store: what Get returns has no such field, and
    // the store's bytes do not hold it.
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let quick = QuickStore::rebuild(&device, &got.entries, 0, &mut OsRng).unwrap();
    let found = quick.get(&device, "bank.com").unwrap().unwrap();
    assert_eq!(found, vec![cred("alice", "pw1")]);
    assert!(!serde_json::to_string(&found).unwrap().contains("signin"));

    // A deletion marker drops it.
    let marker = with_page(
        Entry {
            deleted: true,
            ..entry("a", "bank.com", "", "", 20)
        },
        page,
    );
    let sealed = unlocked.seal_entry(&vault, &marker, &mut OsRng).unwrap();
    assert_eq!(unlocked.open_entry(&sealed).unwrap().login_url, None);
}

#[test]
fn a_locked_save_brings_a_login_page_only_with_a_new_login_on_its_own_site() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    save(
        &vault,
        &unlocked,
        &mut log,
        &with_page(
            entry("a", "bank.com", "alice", "pw1", 10),
            "https://bank.com/old-login",
        ),
    );

    // New logins: the page is kept (normalised again) when it is on the
    // login's own site, and dropped when it points somewhere else.
    locked_save(
        &vault,
        &mut log,
        &with_page(
            entry("x", "shop.example", "alice", "pw", 11),
            "https://Login.shop.example/in?session=1#x",
        ),
    );
    locked_save(
        &vault,
        &mut log,
        &with_page(
            entry("y", "mail.example", "alice", "pw", 11),
            "https://evil.example/mail",
        ),
    );
    locked_save(
        &vault,
        &mut log,
        &with_page(
            entry("z", "news.example", "alice", "pw", 11),
            "javascript:alert(1)",
        ),
    );
    locked_save(
        &vault,
        &mut log,
        &with_page(
            entry("w", "plain.example", "alice", "pw", 11),
            "https://plain.example/",
        ),
    );
    // A locked save for an existing login: Update never changes its page.
    locked_save(
        &vault,
        &mut log,
        &with_page(
            entry("q", "bank.com", "alice", "pw2", 12),
            "https://bank.com/new-login",
        ),
    );

    let got = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap();
    assert_eq!((got.accepted, got.pending.len()), (4, 1));
    let page = |host: &str| {
        got.entries
            .iter()
            .find(|e| e.host == host)
            .unwrap()
            .login_url
            .clone()
    };
    assert_eq!(
        page("shop.example").as_deref(),
        Some("https://login.shop.example/in")
    );
    assert_eq!(page("mail.example"), None);
    assert_eq!(page("news.example"), None);
    assert_eq!(page("plain.example"), None);

    let record = got.pending[0].record.clone();
    unlocked
        .resolve(
            &vault,
            &mut log,
            &record,
            Resolution::Update {
                entry_id: "a".into(),
            },
            NOW + 1,
            &mut OsRng,
        )
        .unwrap();
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 2, &mut OsRng)
        .unwrap();
    let bank = got.entries.iter().find(|e| e.id == "a").unwrap();
    assert_eq!(
        (bank.password.as_str(), bank.login_url.as_deref()),
        ("pw2", Some("https://bank.com/old-login"))
    );

    // Kept as a separate new login: the same rule as any new login.
    locked_save(
        &vault,
        &mut log,
        &with_page(
            entry("r", "bank.com", "alice", "pw3", 13),
            "https://bank.com/new-login",
        ),
    );
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 3, &mut OsRng)
        .unwrap();
    let record = got.pending[0].record.clone();
    unlocked
        .resolve(
            &vault,
            &mut log,
            &record,
            Resolution::AddAsNew,
            NOW + 4,
            &mut OsRng,
        )
        .unwrap();
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 5, &mut OsRng)
        .unwrap();
    assert!(got.entries.iter().any(
        |e| e.password == "pw3" && e.login_url.as_deref() == Some("https://bank.com/new-login")
    ));
}

#[test]
fn version_only_grows_and_is_equal_on_synced_copies() {
    let (vault, unlocked) = setup();
    let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
    assert_eq!(a.version(), 0);
    let one = entry("x", "bank.com", "alice", "one", 10);
    save(&vault, &unlocked, &mut a, &one);
    assert_eq!(a.version(), 1);
    // A copy that lacks a change is behind; once synced, both are equal.
    assert!(b.version() < a.version());
    sync(&vault, &mut a, &mut b);
    assert_eq!(a.version(), b.version());

    // An edit retires the old record: the count of records drops, the version does not.
    save(
        &vault,
        &unlocked,
        &mut a,
        &common::repassword(&one, "two", 20),
    );
    let v = a.version();
    unlocked.reconcile(&vault, &mut a, NOW, &mut OsRng).unwrap();
    assert_eq!(a.len(), 1);
    assert_eq!(a.version(), v);
    assert!(a.version() > b.version());

    // Two copies with one different change each: equal, and both behind the merge.
    save(
        &vault,
        &unlocked,
        &mut b,
        &entry("y", "mail.example", "bo", "p", 30),
    );
    let (va, vb) = (a.version(), b.version());
    sync(&vault, &mut a, &mut b);
    assert!(a.version() > va && a.version() > vb);
    assert_eq!(a.version(), b.version());
}

#[test]
fn a_packed_summary_and_delta_unpack_to_the_same() {
    use vulti_core::sync::{Delta, Summary, PACKED_DELTA, PACKED_SUMMARY};
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    for round in 0..3u64 {
        for i in 0..5 {
            let id = format!("id{i}");
            save(
                &vault,
                &unlocked,
                &mut log,
                &entry(&id, "bank.com", &id, "pw", 10 + round),
            );
        }
        unlocked
            .reconcile(&vault, &mut log, NOW + round, &mut OsRng)
            .unwrap();
    }
    // Records, retirements and their batches, all in one delta.
    let summary = log.summary();
    let delta = log.delta_for(&VaultLog::default().summary());
    assert!(!delta.records.is_empty() && !delta.retired.is_empty() && !delta.batches.is_empty());

    let packed = summary.pack().unwrap();
    assert_eq!(packed[0], PACKED_SUMMARY);
    let back = Summary::unpack(&packed).unwrap();
    assert_eq!(
        (&back.records, &back.retired),
        (&summary.records, &summary.retired)
    );
    assert!(packed.len() * 2 < serde_json::to_vec(&summary).unwrap().len());

    let packed = delta.pack().unwrap();
    assert_eq!(packed[0], PACKED_DELTA);
    let back = Delta::unpack(&packed).unwrap();
    assert_eq!(
        serde_json::to_vec(&back).unwrap(),
        serde_json::to_vec(&delta).unwrap()
    );
    let json = serde_json::to_vec(&delta).unwrap().len();
    assert!(packed.len() * 19 < json * 10, "{} of {json}", packed.len());
    // What was unpacked applies as the delta itself does: the signatures hold.
    let mut fresh = VaultLog::default();
    fresh.apply(&vault, &back).unwrap();
    assert_eq!(fresh, log);
    // Every part of a split delta packs too.
    for part in delta.clone().split(4096) {
        let back = Delta::unpack(&part.pack().unwrap()).unwrap();
        assert_eq!(
            serde_json::to_vec(&back).unwrap(),
            serde_json::to_vec(&part).unwrap()
        );
    }

    // Cut short, with more after it, or of the other kind: malformed.
    for n in 0..packed.len().min(200) {
        assert!(Delta::unpack(&packed[..n]).is_err());
    }
    let mut more = packed.clone();
    more.push(0);
    assert!(Delta::unpack(&more).is_err());
    assert!(Summary::unpack(&packed).is_err());
    // A count far beyond what is there is refused, not allocated.
    assert!(Summary::unpack(&[PACKED_SUMMARY, 0xff, 0xff, 0xff, 0xff]).is_err());

    // What packing would change is not packed: an id that is not 32 bytes
    // of lowercase hex, a retirement that names no batch.
    let mut odd = summary.clone();
    odd.records.insert("abc".into());
    assert!(odd.pack().is_none());
    let mut upper = Summary::default();
    upper.retired.insert("AB".repeat(32));
    assert!(upper.pack().is_none());
    let mut loose = delta.clone();
    loose.retired.insert("ab".repeat(32), "cd".repeat(32));
    assert!(loose.pack().is_none());
}

/// A locked "add 2FA code" Edit: the whole login as the quick store had it,
/// naming the login by its username, setting only the code.
fn code_edit(id: &str, host: &str, user: &str, pw: &str, at: u64) -> Entry {
    Entry {
        edit_of: Some(user.to_owned()),
        keeps_password: true,
        changes: vec!["totp".to_owned()],
        totp: Some(
            vulti_core::totp::parse_otpauth("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP").unwrap(),
        ),
        ..entry(id, host, user, pw, at)
    }
}

#[test]
fn two_devices_taking_in_one_new_login_s_saves_each_make_one_login() {
    // A new login saved while locked, then its 2FA code added while still
    // locked; one device takes in the Add, another the code Edit, each
    // before it has seen the other's.
    let (vault, unlocked) = setup();
    let add = entry("x", "accounts.google.com", "aj", "pw", 10);
    let code = code_edit("y", "google.com", "aj", "pw", 20);
    let (mut mac, mut phone) = (VaultLog::default(), VaultLog::default());
    locked_save(&vault, &mut mac, &add);
    locked_save(&vault, &mut phone, &code);
    let on_mac = unlocked
        .reconcile(&vault, &mut mac, NOW, &mut OsRng)
        .unwrap();
    let on_phone = unlocked
        .reconcile(&vault, &mut phone, NOW + 50, &mut OsRng)
        .unwrap();
    assert_eq!((on_mac.accepted, on_phone.accepted), (1, 1));
    assert_eq!(
        on_mac.entries[0].id, on_phone.entries[0].id,
        "one login, whichever device took it in"
    );

    sync(&vault, &mut mac, &mut phone);
    for log in [&mut mac, &mut phone] {
        let got = unlocked
            .reconcile(&vault, log, NOW + 99, &mut OsRng)
            .unwrap();
        assert_eq!(got.entries.len(), 1, "{:?}", got.entries);
        let e = &got.entries[0];
        assert!(
            e.totp.is_some() && e.password == "pw" && e.username == "aj" && e.updated_at >= 20,
            "the newer save, with the code, wins: {e:?}"
        );
        assert_eq!(e.created_at, 10, "added when the first of them was saved");
        assert!(got.pending.is_empty());
    }
}

#[test]
fn a_new_login_s_id_comes_from_its_site_and_username_unless_taken() {
    let (vault, unlocked) = setup();
    let first = entry("x", "shop.example", "kim", "pw1", 10);
    let sealed = vault.seal_entry(&first, &mut OsRng).unwrap();
    let mut log = VaultLog::default();
    log.add(&sealed);
    let got = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap();
    let id = got.entries[0].id.clone();
    assert_eq!(id, vulti_core::sync::accepted_save_id(&first, &sealed));
    assert_ne!(id, vulti_core::sync::accepted_entry_id(&sealed));

    // Renamed since: another locked save for "kim" is a new login, under its own id.
    let renamed = Entry {
        username: "kimberly".into(),
        updated_at: NOW + 1,
        ..got.entries[0].clone()
    };
    save(&vault, &unlocked, &mut log, &renamed);
    let again = entry("z", "shop.example", "kim", "pw2", NOW + 2);
    let sealed2 = vault.seal_entry(&again, &mut OsRng).unwrap();
    log.add(&sealed2);
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 3, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), 2);
    let kim = got.entries.iter().find(|e| e.username == "kim").unwrap();
    assert_eq!(kim.id, vulti_core::sync::accepted_entry_id(&sealed2));
    assert_eq!(
        got.entries
            .iter()
            .find(|e| e.username == "kimberly")
            .unwrap()
            .id,
        id
    );

    // Deleted, then saved again while locked with an older clock: it comes back, under the same id.
    locked_save(
        &vault,
        &mut log,
        &entry("l", "shop.example", "lee", "pw5", 10),
    );
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 4, &mut OsRng)
        .unwrap();
    let lee = got
        .entries
        .iter()
        .find(|e| e.username == "lee")
        .unwrap()
        .id
        .clone();
    let gone_at = NOW + 10;
    save(&vault, &unlocked, &mut log, &gone(&lee, gone_at));
    locked_save(
        &vault,
        &mut log,
        &entry("w", "shop.example", "lee", "pw3", 5),
    );
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 20, &mut OsRng)
        .unwrap();
    let back = got.entries.iter().find(|e| e.username == "lee").unwrap();
    assert!(
        back.id == lee && back.password == "pw3" && back.updated_at > gone_at,
        "{back:?}"
    );
    // Tidy for what follows: only kim and kimberly.
    save(&vault, &unlocked, &mut log, &gone(&lee, NOW + 21));

    // Keep both keeps a pending save apart, under its own id.
    let pending = entry("v", "shop.example", "kimberly", "pw4", NOW + 21);
    let before = unlocked
        .reconcile(&vault, &mut log, NOW + 21, &mut OsRng)
        .unwrap()
        .entries
        .len();
    let sealed4 = vault.seal_entry(&pending, &mut OsRng).unwrap();
    log.add(&sealed4);
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 22, &mut OsRng)
        .unwrap();
    let p = got.pending[0].record.clone();
    unlocked
        .resolve(
            &vault,
            &mut log,
            &p,
            Resolution::AddAsNew,
            NOW + 23,
            &mut OsRng,
        )
        .unwrap();
    let got = unlocked
        .reconcile(&vault, &mut log, NOW + 24, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), before + 1);
    assert!(got
        .entries
        .iter()
        .any(|e| e.id == vulti_core::sync::accepted_entry_id(&sealed4)));
}

#[test]
fn a_locked_save_dated_ahead_is_dated_now() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    locked_save(
        &vault,
        &mut log,
        &entry("x", "shop.example", "kim", "pw", NOW * 50),
    );
    let got = unlocked
        .reconcile(&vault, &mut log, NOW, &mut OsRng)
        .unwrap();
    assert_eq!(
        (got.entries[0].updated_at, got.entries[0].created_at),
        (NOW, NOW)
    );
}

/// Versions dated by a clock at the end of its range: the unlock merges
/// them, and logins added twice, and never fails or dates one at 0.
#[test]
fn versions_dated_at_the_end_of_time_still_merge() {
    let (vault, unlocked) = setup();
    let base = entry("x", "bank.com", "alice", "pw", 10);
    for at in [u64::MAX, u64::MAX - 1] {
        let mut log = VaultLog::default();
        save(&vault, &unlocked, &mut log, &base);
        unlocked
            .reconcile(&vault, &mut log, NOW, &mut OsRng)
            .unwrap();
        for (notes, label, updated_at) in [("n", "", at - 1), ("", "work", at)] {
            let e = Entry {
                notes: notes.into(),
                label: label.into(),
                updated_at,
                ..base.clone()
            };
            save(&vault, &unlocked, &mut log, &e);
        }
        let got = unlocked
            .reconcile(&vault, &mut log, NOW, &mut OsRng)
            .unwrap();
        let e = &got.entries[0];
        assert_eq!((&*e.notes, &*e.label), ("n", "work"));
        assert_eq!(e.updated_at, u64::MAX);
        // The same login again, under an id of its own.
        save(
            &vault,
            &unlocked,
            &mut log,
            &Entry {
                id: "y".into(),
                ..base.clone()
            },
        );
        let got = unlocked
            .reconcile(&vault, &mut log, NOW, &mut OsRng)
            .unwrap();
        assert_eq!(got.entries.len(), 1);
        assert_eq!(got.entries[0].notes, "n");
        assert_eq!(got.entries[0].updated_at, u64::MAX);
    }
}
