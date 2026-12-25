//! The quick tier: blind single-device lookups, one site per approval.

mod common;

use common::{cred, login, Counting};
use vulti_core::blob::FileRef;
use vulti_core::quick::{code_site, normalize_host, Found, QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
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
        id: String::new(),
        file_ref: None,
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
    let totp = Totp::from_secret("GEZDGNBVGY3TQOJQ", "Northbank", "jo")
        .unwrap()
        .piece_for(1, &[5u8; 32])
        .unwrap();
    // A login that also has a code, and a standalone code (empty password).
    let login = Entry {
        totp: Some(totp.clone()),
        ..entry("northbank.com.au")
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
    let got = store.get(&device, "northbank.com.au").unwrap().unwrap();
    assert_eq!(got[0].totp, Some(totp.clone()));
    // The standalone code survives rebuild despite its empty password.
    let solo = store.get(&device, "standalone.example").unwrap().unwrap();
    assert!(solo[0].password.is_empty());
    assert_eq!(solo[0].totp, Some(totp.clone()));
    // A bare-name lookup carries it too.
    assert_eq!(
        store.find(&device, "northbank").unwrap()[0].totp,
        Some(totp)
    );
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
        id: String::new(),
        // A vault's own file: its name only, never its key.
        file_ref: None,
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
fn a_rebuilt_store_and_a_locked_save_key_their_slots_the_same_way() {
    let device = Counting::new();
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
    let mut saved = new.clone();
    saved
        .upsert(&device, "login.bank.com", cred("bob", "pw2"), &mut OsRng)
        .unwrap();
    assert_eq!(
        saved.get(&device, "bank.com").unwrap(),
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

/// Alternate sites (SPEC.md 6.32): a login is found on each, under the
/// site it is saved for.
#[test]
fn a_login_is_found_on_its_alternate_sites_under_its_own_site() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let hotmail = Entry {
        alt_hosts: vec![
            "login.microsoftonline.com".into(),
            "Live.com".into(),
            "microsoft.com".into(),
            "microsoft.com".into(),
            "not a host".into(),
        ],
        quick: true,
        ..login("h1", "live.com", "aj@hotmail.com", "pw", 1_800_000_000)
    };
    let other = Entry {
        quick: true,
        ..login(
            "m1",
            "microsoftonline.com",
            "work@corp",
            "pw2",
            1_800_000_000,
        )
    };
    assert_eq!(
        vulti_core::vault::clean_alt_hosts(&hotmail.host, &hotmail.alt_hosts),
        vec!["microsoftonline.com".to_owned(), "microsoft.com".to_owned()],
        "normalised; never the login's own site, never twice, never a non-host"
    );
    let entries = [hotmail.clone(), other];
    let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();

    // The alternate site's slot holds the site's own login and the alternate, marked.
    let at_alt = store
        .get(&device, "login.microsoftonline.com")
        .unwrap()
        .unwrap();
    assert_eq!(
        at_alt
            .iter()
            .map(|c| (c.username.as_str(), c.home.as_str()))
            .collect::<Vec<_>>(),
        vec![("work@corp", ""), ("aj@hotmail.com", "live.com")]
    );
    // find names the site the login is saved for.
    let by_host = store.find(&device, "login.microsoftonline.com").unwrap();
    assert_eq!(
        by_host
            .iter()
            .map(|f| (f.site.as_str(), f.username.as_str()))
            .collect::<Vec<_>>(),
        vec![
            ("microsoftonline.com", "work@corp"),
            ("live.com", "aj@hotmail.com")
        ]
    );
    assert_eq!(
        QuickStore::find_in_entries(&entries, "microsoftonline.com").unwrap(),
        by_host,
        "the same from the entries as from the store"
    );
    // By the alternate's name, and once only by its own.
    let by_name = store.find(&device, "microsoft").unwrap();
    assert_eq!(
        by_name
            .iter()
            .map(|f| (f.site.as_str(), f.username.as_str()))
            .collect::<Vec<_>>(),
        vec![("live.com", "aj@hotmail.com")]
    );
    assert_eq!(store.find(&device, "live").unwrap().len(), 1);
    assert_eq!(store.find(&device, "live.com").unwrap()[0].site, "live.com");
    // A site that is no alternate still gets nothing.
    assert_eq!(
        store.get(&device, "microsoftonline.com.evil.net").unwrap(),
        None
    );

    // An alternate with the same name as the login's site is listed once under that name.
    let google = Entry {
        alt_hosts: vec!["google.de".into()],
        quick: true,
        ..login("g1", "google.com", "jo", "pw", 1_800_000_000)
    };
    let store = QuickStore::rebuild(&device, &[google], 0, &mut OsRng).unwrap();
    assert_eq!(store.find(&device, "google").unwrap().len(), 1);
    assert_eq!(
        store.find(&device, "accounts.google.de").unwrap()[0].site,
        "google.com"
    );

    // Retired: no alternate slot either.
    let gone = Entry {
        retired_at: 5,
        ..hotmail
    };
    let store = QuickStore::rebuild(&device, &[gone], 0, &mut OsRng).unwrap();
    assert_eq!(store.get(&device, "microsoftonline.com").unwrap(), None);
}

/// A member's ask for a code (SPEC.md 6.30): the login of the host it names,
/// never the one of another subdomain.
#[test]
fn a_code_is_for_the_host_asked_for() {
    let two = ["accounts.google.com", "admin.google.com"];
    assert_eq!(code_site(&two, "accounts.google.com"), Some(0));
    assert_eq!(code_site(&two, "Admin.Google.com."), Some(1));
    assert_eq!(code_site(&two, "mail.google.com"), None);
    // A bare site: its only login, or none when it could be either.
    assert_eq!(code_site(&two[..1], "google.com"), Some(0));
    assert_eq!(code_site(&["admin.google.com"; 2], "google.com"), Some(0));
    assert_eq!(code_site(&two, "google.com"), None);
    // A login saved for the whole site is for its subdomains too.
    assert_eq!(
        code_site(&["admin.google.com", "google.com"], "mail.google.com"),
        Some(1)
    );
    assert_eq!(
        code_site(&["admin.google.com", "google.com"], "google.com"),
        Some(1)
    );
    assert_eq!(code_site(&["bank.com"], "www.bank.com"), Some(0));
    // Hosts where each subdomain is someone else's, and names that only look alike.
    for (saved, asked) in [
        ("alice.github.io", "bob.github.io"),
        ("alice.github.io", "github.io"),
        ("shop.co.uk", "bank.co.uk"),
        ("alice.example.com", "bob.example.com"),
        ("google.com", "notgoogle.com"),
        ("google.com", "google.com.evil.net"),
        ("10.0.1.10", "10.0.1.11"),
    ] {
        assert_eq!(code_site(&[saved], asked), None, "{saved} for {asked}");
    }
    assert_eq!(code_site::<&str>(&[], "google.com"), None);
}

#[test]
fn a_locked_code_is_the_asked_logins_own() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let with_code = |id: &str, host: &str, secret: &str| {
        let mut e = login(id, host, "jo", "pw", 1_800_000_000);
        e.quick = true;
        e.totp = Some(Totp {
            alone: true,
            ..Totp::from_secret(secret, "", "").unwrap()
        });
        e
    };
    let a = with_code("a", "accounts.google.com", "JBSWY3DPEHPK3PXP");
    let b = with_code("b", "admin.google.com", "GEZDGNBVGY3TQOJQ");
    let store = QuickStore::rebuild(&device, &[a.clone(), b.clone()], 0, &mut OsRng).unwrap();
    let code = |s: &QuickStore, host: &str| s.code_for(&device, host, "jo").unwrap();
    assert_eq!(code(&store, "accounts.google.com"), a.totp);
    assert_eq!(code(&store, "admin.google.com"), b.totp);
    assert_eq!(code(&store, "google.com"), None);
    assert_eq!(code(&store, "mail.google.com"), None);
    assert_eq!(
        store.code_for(&device, "admin.google.com", "al").unwrap(),
        None
    );
    // One login on the site: a bare ask finds it, another subdomain's does not.
    let one = QuickStore::rebuild(&device, std::slice::from_ref(&b), 0, &mut OsRng).unwrap();
    assert_eq!(code(&one, "google.com"), b.totp);
    assert_eq!(code(&one, "accounts.google.com"), None);
    // A store from before the host was kept: only when it can be no other login.
    let old = |entries: &[Entry]| {
        let mut s = QuickStore::default();
        for e in entries {
            let c = Credential {
                username: "jo".into(),
                password: "pw".into(),
                totp: e.totp.clone(),
                ..Default::default()
            };
            let mut all = s.get(&device, "google.com").unwrap().unwrap_or_default();
            all.push(c);
            s.put(&device, "google.com", &all, &mut OsRng).unwrap();
        }
        s
    };
    assert_eq!(
        code(&old(std::slice::from_ref(&a)), "accounts.google.com"),
        a.totp
    );
    assert_eq!(code(&old(&[a, b]), "accounts.google.com"), None);
}
