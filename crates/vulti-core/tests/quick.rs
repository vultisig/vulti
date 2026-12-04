//! The quick tier: blind single-device lookups, one site per approval.

mod common;

use common::{cred, login, Counting};
use vulti_core::rng::OsRng;
use vulti_core::blob::FileRef;
use vulti_core::quick::{normalize_host, Found, QuickStore, SoftwareDeviceKey};
use vulti_core::totp::Totp;
use vulti_core::vault::{Credential, Entry};
use vulti_core::Error;

/// A login whose Get result is [`noted`].
fn entry(host: &str) -> Entry {
    Entry {
        notes: "recovery: 1234".into(),
        ..login("e1", host, "alice", "correct horse", 1_800_000_000)
    }
}

fn found(site: &str, u: &str, p: &str) -> Found {
    Found {
        site: site.into(),
        username: u.into(),
        password: p.into(),
        totp: None,
        file: None,
        notes: String::new(),
        recent: false,
        card: None,
        item: None,
    }
}

/// A Get result for a login built by `rebuild` from `entry()`, which has notes.
fn noted(site: &str, u: &str, p: &str) -> Found {
    Found {
        notes: "recovery: 1234".into(),
        ..found(site, u, p)
    }
}

#[test]
fn quick_lookup_returns_only_the_asked_site() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::default();
    store
        .put(&device, "bank.com", &[cred("alice", "pw1")], &mut OsRng)
        .unwrap();
    store
        .put(
            &device,
            "mail.example",
            &[cred("alice@mail", "pw2")],
            &mut OsRng,
        )
        .unwrap();

    assert_eq!(
        store.get(&device, "bank.com").unwrap(),
        Some(vec![cred("alice", "pw1")])
    );
    assert_eq!(store.get(&device, "https-not-saved.org").unwrap(), None);
    // Subdomains resolve to the registrable domain; lookalikes do not.
    assert_eq!(
        store.get(&device, "Login.Bank.com.").unwrap(),
        Some(vec![cred("alice", "pw1")])
    );
    assert_eq!(store.get(&device, "bank.com.evil.net").unwrap(), None);
}

#[test]
fn quick_tier_carries_one_time_codes_including_standalone() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    // This device's piece of the code, as `code_pieces` gives it (a whole
    // one is never put in: tests/codes.rs).
    let totp = Totp::from_secret("GEZDGNBVGY3TQOJQ", "Westpac", "jo")
        .unwrap()
        .piece_for(1, &[5u8; 32])
        .unwrap();
    // A login that also has a code, and a standalone code (empty password).
    let login = Entry {
        totp: Some(totp.clone()),
        ..entry("westpac.com.au")
    };
    let standalone = Entry {
        id: "s1".into(),
        username: String::new(),
        password: String::new(),
        totp: Some(totp.clone()),
        ..entry("standalone.example")
    };
    let store = QuickStore::rebuild(&device, &[login, standalone], 0, &mut OsRng).unwrap();

    // The login carries its code into the locked tier.
    let got = store.get(&device, "westpac.com.au").unwrap().unwrap();
    assert_eq!(got[0].totp, Some(totp.clone()));
    // The standalone code survives rebuild despite its empty password.
    let solo = store.get(&device, "standalone.example").unwrap().unwrap();
    assert!(solo[0].password.is_empty());
    assert_eq!(solo[0].totp, Some(totp.clone()));
    // A bare-name lookup carries it too.
    assert_eq!(store.find(&device, "westpac").unwrap()[0].totp, Some(totp));
}

#[test]
fn quick_store_is_blind_and_device_bound() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::default();
    store
        .put(&device, "bank.com", &[cred("alice", "hunter2")], &mut OsRng)
        .unwrap();
    store.add_decoys(5, &mut OsRng);
    assert_eq!(store.len(), 6);

    let on_disk = serde_json::to_string(&store).unwrap();
    for needle in [
        "bank",
        "alice",
        "hunter2",
        &hex::encode("bank.com"),
        &hex::encode("alice"),
    ] {
        assert!(!on_disk.contains(needle), "store leaks {needle}");
    }
    // Another device's key finds nothing, even for the right host.
    let thief = SoftwareDeviceKey::generate(&mut OsRng);
    let copied: QuickStore = serde_json::from_str(&on_disk).unwrap();
    assert_eq!(copied.get(&thief, "bank.com").unwrap(), None);
    assert_eq!(
        copied.get(&device, "bank.com").unwrap(),
        Some(vec![cred("alice", "hunter2")])
    );
}

#[test]
fn every_quick_operation_costs_exactly_one_approval() {
    let device = Counting::new();
    let mut store = QuickStore::default();
    store
        .upsert(&device, "bank.com", cred("alice", "old"), &mut OsRng)
        .unwrap();
    store
        .upsert(&device, "bank.com", cred("alice", "new"), &mut OsRng)
        .unwrap();
    store
        .upsert(&device, "bank.com", cred("bob", "pw"), &mut OsRng)
        .unwrap();
    // Each save writes the host slot and the name slot.
    assert_eq!(device.count(), 6);
    let got = store.get(&device, "bank.com").unwrap().unwrap();
    assert_eq!(device.count(), 7);
    assert_eq!(got, vec![cred("alice", "new"), cred("bob", "pw")]);
    assert_eq!(
        store.find(&device, "bank").unwrap(),
        vec![
            found("bank.com", "alice", "new"),
            found("bank.com", "bob", "pw")
        ]
    );
    assert_eq!(device.count(), 8);
    assert_eq!(store.len(), 2);
}

#[test]
fn find_matches_a_bare_site_name_across_domains() {
    let device = Counting::new();
    let entries = vec![
        Entry {
            id: "1".into(),
            username: "alice".into(),
            password: "pw-com".into(),
            ..entry("accounts.google.com")
        },
        Entry {
            id: "2".into(),
            username: "alice".into(),
            password: "pw-de".into(),
            ..entry("google.de")
        },
        Entry {
            id: "3".into(),
            username: "bob".into(),
            password: "pw-gh".into(),
            ..entry("github.com")
        },
        Entry {
            id: "4".into(),
            username: "admin".into(),
            password: "pw-ip".into(),
            ..entry("192.168.1.10")
        },
    ];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    // 4 host slots + 2 name slots (google, github); the IP has no name.
    assert_eq!(store.len(), 6);
    // One key operation per name (google covers google.com, google.de and
    // its name slot; github), one for the IP: 3, not 6.
    assert_eq!(device.count(), 3);
    assert_eq!(vulti_core::quick::key_operations(&entries), 3);

    let before = device.count();
    let hits = store.find(&device, " Google ").unwrap();
    assert_eq!(device.count(), before + 1, "one approval");
    assert_eq!(
        hits,
        vec![
            noted("google.com", "alice", "pw-com"),
            noted("google.de", "alice", "pw-de")
        ]
    );
    // With a dot it is an exact host lookup.
    assert_eq!(
        store.find(&device, "google.de").unwrap(),
        vec![noted("google.de", "alice", "pw-de")]
    );
    assert_eq!(
        store.find(&device, "192.168.1.10").unwrap(),
        vec![noted("192.168.1.10", "admin", "pw-ip")]
    );
    assert_eq!(store.find(&device, "goog").unwrap(), vec![]);
    assert_eq!(store.find(&device, "nothing").unwrap(), vec![]);
    // The exact lookup browsers use never falls back to a name.
    assert_eq!(store.get(&device, "google").unwrap(), None);

    // A locked save shows up under the name at once, keyed by site and user.
    store
        .upsert(&device, "google.de", cred("alice", "pw-de2"), &mut OsRng)
        .unwrap();
    store
        .upsert(&device, "github.io", cred("bob", "pw-io"), &mut OsRng)
        .unwrap();
    assert_eq!(
        store.find(&device, "google").unwrap(),
        vec![
            noted("google.com", "alice", "pw-com"),
            noted("google.de", "alice", "pw-de2")
        ]
    );
    assert_eq!(
        store.find(&device, "github").unwrap(),
        vec![
            noted("github.com", "bob", "pw-gh"),
            found("github.io", "bob", "pw-io")
        ]
    );
}

#[test]
fn get_finds_files_by_label_but_autofill_does_not() {
    let device = Counting::new();
    let file = |id: &str, label: &str, name: &str| Entry {
        id: id.into(),
        file: Some(FileRef {
            label: label.into(),
            name: name.into(),
            size: 1,
            blob: "00".repeat(32),
            key: "11".repeat(32),
            ..FileRef::default()
        }),
        ..entry("")
    };
    let entries = vec![
        file("1", "slamdamm", "SPEC.md"),
        file("2", " Tax  Return ", "2025.pdf"),
        file("3", "GitHub", "keys.txt"),
        Entry {
            id: "4".into(),
            username: "bob".into(),
            password: "pw-gh".into(),
            ..entry("github.com")
        },
        Entry {
            deleted: true,
            ..file("5", "gone", "x.txt")
        },
    ];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    let as_file = |label: &str, name: &str| Found {
        site: label.into(),
        username: String::new(),
        password: String::new(),
        totp: None,
        file: Some(name.into()),
        notes: String::new(),
        recent: false,
        card: None,
        item: None,
    };

    let before = device.count();
    assert_eq!(
        store.find_with_files(&device, "SlamDamm").unwrap(),
        vec![as_file("slamdamm", "SPEC.md")]
    );
    assert_eq!(device.count(), before + 1, "one approval");
    assert_eq!(
        store.find_with_files(&device, "tax return").unwrap(),
        vec![as_file("Tax  Return", "2025.pdf")]
    );
    // A file and a login with the same name come back together.
    assert_eq!(
        store.find_with_files(&device, "github").unwrap(),
        vec![
            noted("github.com", "bob", "pw-gh"),
            as_file("GitHub", "keys.txt")
        ]
    );
    assert_eq!(store.find_with_files(&device, "gone").unwrap(), vec![]);
    // Autofill's lookups never see files.
    assert_eq!(
        store.find(&device, "github").unwrap(),
        vec![noted("github.com", "bob", "pw-gh")]
    );
    assert_eq!(store.find(&device, "slamdamm").unwrap(), vec![]);
    // A locked save keeps the file in the shared name slot.
    store
        .upsert(&device, "github.io", cred("bob", "pw-io"), &mut OsRng)
        .unwrap();
    assert_eq!(
        store.find_with_files(&device, "github").unwrap(),
        vec![
            noted("github.com", "bob", "pw-gh"),
            as_file("GitHub", "keys.txt"),
            found("github.io", "bob", "pw-io")
        ]
    );
}

#[test]
fn a_locked_edit_renames_in_both_slots_and_sets_notes() {
    let device = Counting::new();
    let entries = vec![Entry {
        id: "1".into(),
        username: "alice".into(),
        password: "pw".into(),
        ..entry("bank.com")
    }];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    let before = device.count();
    let edited = Credential {
        notes: "new notes".into(),
        ..cred("alice.b", "pw2")
    };
    store
        .upsert_edit(&device, "bank.com", "alice", edited.clone(), &mut OsRng)
        .unwrap();
    assert_eq!(device.count(), before + 2, "host slot and name slot");
    assert_eq!(store.get(&device, "bank.com").unwrap(), Some(vec![edited]));
    let want = Found {
        notes: "new notes".into(),
        ..found("bank.com", "alice.b", "pw2")
    };
    assert_eq!(store.find(&device, "bank").unwrap(), vec![want]);
    // A plain upsert keeps the notes.
    store
        .upsert(&device, "bank.com", cred("alice.b", "pw3"), &mut OsRng)
        .unwrap();
    assert_eq!(store.find(&device, "bank").unwrap()[0].notes, "new notes");
}

#[test]
fn host_normalisation() {
    assert_eq!(normalize_host("WWW.Example.COM").unwrap(), "example.com");
    assert_eq!(normalize_host("a.b.bank.co.uk").unwrap(), "bank.co.uk");
    assert_eq!(
        normalize_host("alice.github.io").unwrap(),
        "alice.github.io"
    );
    assert_eq!(normalize_host("localhost").unwrap(), "localhost");
    assert_eq!(normalize_host("192.168.1.10").unwrap(), "192.168.1.10");
    assert_eq!(normalize_host("10.0.1.10").unwrap(), "10.0.1.10");
    assert_eq!(normalize_host("[::1]").unwrap(), "::1");
    for bad in [
        "",
        "https://bank.com",
        "bank.com/login",
        "user@bank.com",
        "bank com",
        "bank.com:8443",
        "a..b",
    ] {
        assert_eq!(normalize_host(bad), Err(Error::BadHost), "{bad}");
    }
}

#[test]
fn a_store_from_before_v2_still_answers_until_its_rebuild() {
    let device = Counting::new();
    // A store written before v2 has no "v": each host slot is keyed by its own operation.
    let mut old: QuickStore = serde_json::from_str(r#"{"slots":{}}"#).unwrap();
    old.upsert(&device, "bank.com", cred("alice", "pw"), &mut OsRng)
        .unwrap();
    let on_disk = serde_json::to_string(&old).unwrap();
    let old: QuickStore = serde_json::from_str(&on_disk).unwrap();
    assert_eq!(
        old.get(&device, "bank.com").unwrap(),
        Some(vec![cred("alice", "pw")])
    );
    assert_eq!(
        old.find(&device, "bank").unwrap(),
        vec![found("bank.com", "alice", "pw")]
    );

    // Its rebuild is v2: the same answers, keyed from the name, and a host
    // slot the old way finds nothing in it.
    let entries = vec![login("e1", "bank.com", "alice", "pw", 1_800_000_000)];
    let new = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    assert!(serde_json::to_string(&new).unwrap().contains("\"v\":2"));
    assert_eq!(
        new.get(&device, "bank.com").unwrap(),
        Some(vec![cred("alice", "pw")])
    );
    assert_eq!(
        new.find(&device, "bank").unwrap(),
        vec![found("bank.com", "alice", "pw")]
    );
    let legacy: QuickStore = serde_json::from_str(
        &serde_json::to_string(&new)
            .unwrap()
            .replace("\"v\":2", "\"v\":0"),
    )
    .unwrap();
    assert_eq!(
        legacy.get(&device, "bank.com").unwrap(),
        None,
        "v2 host slots are not the old ones"
    );
    // A locked save into a v2 store keys the same way the rebuild did.
    let mut v2 = new.clone();
    v2.upsert(&device, "login.bank.com", cred("bob", "pw2"), &mut OsRng)
        .unwrap();
    assert_eq!(
        v2.get(&device, "bank.com").unwrap(),
        Some(vec![cred("alice", "pw"), cred("bob", "pw2")])
    );
}

#[test]
fn a_rebuild_marks_the_logins_in_recent() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let a = login("a", "github.com", "alice", "pw1", 1);
    let b = login("b", "github.com", "bob", "pw2", 1);
    let store = QuickStore::rebuild_ranked(
        &device,
        &[a.clone(), b.clone()],
        &["b".to_owned()],
        0,
        &mut OsRng,
    )
    .unwrap();
    let got = store.get(&device, "github.com").unwrap().unwrap();
    assert_eq!(
        got.iter()
            .map(|c| (c.username.as_str(), c.recent))
            .collect::<Vec<_>>(),
        [("alice", false), ("bob", true)]
    );
    let found = store.find_with_files(&device, "github").unwrap();
    assert_eq!(
        found
            .iter()
            .filter(|f| f.recent)
            .map(|f| f.username.as_str())
            .collect::<Vec<_>>(),
        ["bob"]
    );
    let early = QuickStore::find_in_entries_ranked(&[a, b], &["a".to_owned()], "github").unwrap();
    assert_eq!(
        early
            .iter()
            .filter(|f| f.recent)
            .map(|f| f.username.as_str())
            .collect::<Vec<_>>(),
        ["alice"]
    );
}
