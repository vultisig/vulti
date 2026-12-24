//! The locked Get (the quick store) agrees with the unlocked vault: for any
//! vault, what a query finds while locked is what the vault holds for it.
//!
//! Guards net-vault-bugs b1-04/b4-03/b5-03 (bare name `kiln` finds
//! kiln.com), b1-05/b4-04 (two `southbank` logins, Get shows one), b1-26/b4-30
//! (`google` finds nothing), b2-09 (`harbour` finds "Harbour Farm"),
//! b4-42/b6-26 (`www.` ignored), b4-41/b6-25 (a subdomain finds its site),
//! and b3-02/b5-17/b1-34 (a locked edit keeps the login's notes).

mod common;

use common::{locked_save, login, save, setup, Counting};
use std::collections::BTreeSet;
use vulti_core::item::{Item, NOTE};
use vulti_core::quick::{normalize_host, Found, QuickStore};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Resolution, VaultLog};
use vulti_core::vault::{clean_alt_hosts, Credential, Entry};

/// SplitMix64, seeded.
struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }
    fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
    fn chance(&mut self, percent: u64) -> bool {
        self.next() % 100 < percent
    }
}

const NAMES: &[&str] = &[
    "southbank",
    "kiln",
    "google",
    "harbour",
    "northbank",
    "github",
    "amazon",
    "apple",
    "bank",
    "myob",
    "ato",
    "telstra",
    "optus",
    "medicare",
    "linkedin",
];
const SUFFIXES: &[&str] = &["com", "com.au", "co.uk", "de", "io", "net.au", "org"];

/// How a site is typed or imported: `www.`, a subdomain, capitals, a
/// trailing dot.
fn spelling(rng: &mut Rng, domain: &str) -> String {
    match rng.below(8) {
        0 => format!("www.{domain}"),
        1 => format!("login.{domain}"),
        2 => format!("banking.{domain}"),
        3 => domain.to_ascii_uppercase(),
        4 => format!("{domain}."),
        _ => domain.to_owned(),
    }
}

fn note(id: &str, title: &str, text: &str) -> Entry {
    Entry {
        id: id.into(),
        notes: text.into(),
        item: Some(Item {
            kind: NOTE.into(),
            title: title.into(),
            fields: Default::default(),
            folder: String::new(),
        }),
        created_at: 1,
        updated_at: 1,
        ..Entry::default()
    }
}

/// A vault of about `n` logins: many names, each under several suffixes
/// and spellings, the same site under several usernames, some logins not
/// in the quick tier, deleted or retired, some with alternate sites; and
/// secure notes with titles of several words.
fn vault(seed: u64, n: usize) -> Vec<Entry> {
    let mut rng = Rng(seed);
    let mut entries = Vec::new();
    let mut taken = BTreeSet::new();
    let mut i = 0;
    while entries.len() < n {
        i += 1;
        let name = if rng.chance(40) {
            NAMES[rng.below(NAMES.len())].to_owned()
        } else {
            format!("brand{}", rng.below(n / 4 + 1))
        };
        let domain = format!("{name}.{}", SUFFIXES[rng.below(SUFFIXES.len())]);
        let host = spelling(&mut rng, &domain);
        // The same site twice is common: a personal and a work login.
        let user = format!("user{}", rng.below(4));
        if !taken.insert((normalize_host(&host).unwrap(), user.clone())) {
            continue;
        }
        let mut e = login(
            &format!("e{i}"),
            &host,
            &user,
            &format!("pw{i}"),
            100 + i as u64,
        );
        if rng.chance(30) {
            e.notes = format!("notes of {i}");
        }
        match rng.below(40) {
            0 => e.quick = false,
            1 => e.deleted = true,
            2 => e.retired_at = 500,
            3 => e.password.clear(), // nothing to fill: not in Get
            4 | 5 => {
                let alt = format!(
                    "{}.{}",
                    NAMES[rng.below(NAMES.len())],
                    SUFFIXES[rng.below(3)]
                );
                e.alt_hosts = clean_alt_hosts(&host, &[alt]);
            }
            _ => {}
        }
        entries.push(e);
    }
    entries.push(note("n1", "Harbour Farm", "dish at the shed"));
    entries.push(note("n2", "Home  Wifi Router", "admin / admin"));
    entries.push(note("n3", "Kiln club membership", "no. 4471"));
    entries.push(note("n4", "Passwords", "a one-word title"));
    entries
}

/// What Get returns, as (site, username, password, notes), sorted.
type Row = (String, String, String, String);

fn rows(found: &[Found]) -> Vec<Row> {
    let mut r: Vec<Row> = found
        .iter()
        .map(|f| {
            (
                f.site.clone(),
                f.username.clone(),
                f.password.clone(),
                f.notes.clone(),
            )
        })
        .collect();
    r.sort();
    r
}

fn site_name(host: &str) -> Option<String> {
    host.split('.').next().map(str::to_owned)
}

/// What the locked Get must find for `query`, read straight from the vault
/// by the core's rules (quick.rs `find`/`find_with_files`): a query with a
/// dot is a site, matched by its registrable domain (`www.` and any
/// subdomain stripped); one without is a site's name (`kiln` for kiln.com,
/// kiln.com.au, ...), or a word of a note's title of several words, or the
/// whole title. Every login that matches, whatever its username; never one
/// that is deleted, retired, not in the quick tier or has nothing to fill.
fn reference(entries: &[Entry], query: &str) -> Vec<Row> {
    let q = query.trim().trim_end_matches('.').to_lowercase();
    let mut out = Vec::new();
    if q.is_empty() {
        return out;
    }
    let logins = entries
        .iter()
        .filter(|e| e.item.is_none() && e.quick && e.is_live() && !e.password.is_empty());
    if q.contains('.') {
        let site = normalize_host(&q).unwrap();
        for e in logins {
            let home = normalize_host(&e.host).unwrap();
            let row = |s: &str| {
                (
                    s.to_owned(),
                    e.username.clone(),
                    e.password.clone(),
                    e.notes.clone(),
                )
            };
            if home == site {
                out.push(row(&home));
            }
            if clean_alt_hosts(&e.host, &e.alt_hosts).contains(&site) {
                out.push(row(&home));
            }
        }
    } else {
        let name = q.split_whitespace().collect::<Vec<_>>().join(" ");
        for e in logins {
            let home = normalize_host(&e.host).unwrap();
            let row = |s: &str| {
                (
                    s.to_owned(),
                    e.username.clone(),
                    e.password.clone(),
                    e.notes.clone(),
                )
            };
            if site_name(&home).as_deref() == Some(&name) {
                out.push(row(&home));
            }
            for alt in clean_alt_hosts(&e.host, &e.alt_hosts) {
                if site_name(&alt).as_deref() == Some(&name)
                    && site_name(&home).as_deref() != Some(&name)
                {
                    out.push(row(&home));
                }
            }
        }
        for e in entries.iter().filter(|e| e.is_live()) {
            let Some(item) = &e.item else { continue };
            let title = item.title.trim();
            let lower = title.to_lowercase();
            let words: Vec<String> = lower
                .split_whitespace()
                .map(|w| w.trim_matches(|c: char| !c.is_alphanumeric()).to_owned())
                .filter(|w| w.chars().count() >= 2)
                .collect();
            let whole = lower.split_whitespace().collect::<Vec<_>>().join(" ");
            if whole == name || name == "note" || (words.len() >= 2 && words.contains(&name)) {
                out.push((
                    title.to_owned(),
                    String::new(),
                    String::new(),
                    e.notes.clone(),
                ));
            }
        }
    }
    out.sort();
    out
}

/// Every query a person might type for this vault.
fn queries(entries: &[Entry]) -> Vec<String> {
    let mut q = BTreeSet::new();
    for e in entries.iter().filter(|e| e.item.is_none()) {
        let Ok(site) = normalize_host(&e.host) else {
            continue;
        };
        let name = site_name(&site).unwrap();
        q.insert(name.clone());
        q.insert(name.to_ascii_uppercase());
        q.insert(format!(" {name} "));
        q.insert(site.clone());
        q.insert(format!("www.{site}"));
        q.insert(format!("signin.{site}"));
        q.insert(format!("{}.", site.to_ascii_uppercase()));
        q.insert(e.host.clone());
    }
    for w in [
        "harbour",
        "farm",
        "Harbour Farm",
        "HARBOUR  farm",
        "wifi",
        "router",
        "home wifi router",
        "kiln",
        "club",
        "membership",
        "note",
        "passwords",
        "nothere",
        "nothere.com",
        "www.nothere.com",
    ] {
        q.insert(w.to_owned());
    }
    q.into_iter().collect()
}

#[test]
fn a_locked_get_finds_what_the_vault_holds_for_every_query() {
    let entries = vault(3, 1500);
    let device = Counting::new();
    let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    let qs = queries(&entries);
    assert!(qs.len() > 500, "{} queries", qs.len());
    for (i, q) in qs.iter().enumerate() {
        let want = reference(&entries, q);
        let direct = rows(&QuickStore::find_in_entries(&entries, q).unwrap());
        assert_eq!(direct, want, "find_in_entries {q:?}");
        // The blind store itself (one key operation a query): every third
        // query, and every one that names something in the fixed lists.
        if i % 3 == 0 || NAMES.iter().any(|n| q.to_lowercase().contains(n)) || !q.contains('.') {
            let locked = rows(&store.find_with_files(&device, q).unwrap());
            assert_eq!(locked, want, "locked Get {q:?}");
        }
    }

    // The bugs' own queries, spelled out.
    let users = |q: &str| -> BTreeSet<String> {
        rows(&store.find_with_files(&device, q).unwrap())
            .into_iter()
            .map(|r| format!("{}/{}", r.0, r.1))
            .collect()
    };
    for name in ["southbank", "kiln", "google", "harbour", "northbank"] {
        let all: BTreeSet<String> = entries
            .iter()
            .filter(|e| e.item.is_none() && e.quick && e.is_live() && !e.password.is_empty())
            .filter(|e| site_name(&normalize_host(&e.host).unwrap()).as_deref() == Some(name))
            .map(|e| format!("{}/{}", normalize_host(&e.host).unwrap(), e.username))
            .collect();
        assert!(all.len() >= 2, "the vault has several {name} logins");
        let got = users(name);
        assert!(
            got.is_superset(&all),
            "{name}: every login, every username: {got:?} vs {all:?}"
        );
    }
    assert!(users("harbour").contains("Harbour Farm/"));
    assert!(users("farm").contains("Harbour Farm/"));
}

#[test]
fn a_locked_get_agrees_with_the_vault_for_many_vaults() {
    for seed in 10..20 {
        let entries = vault(seed, 120);
        let device = Counting::new();
        let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
        for q in queries(&entries) {
            let want = reference(&entries, &q);
            assert_eq!(
                rows(&store.find_with_files(&device, &q).unwrap()),
                want,
                "seed {seed} {q:?}"
            );
        }
    }
}

/// A login added on this device while locked, after the store was built:
/// both logins for the site come back (b1-05, b4-04).
#[test]
fn a_second_login_saved_while_locked_is_found_beside_the_first() {
    let device = Counting::new();
    let entries = vec![login("1", "southbank.com.au", "alice", "pw-a", 1)];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    store
        .upsert(
            &device,
            "www.southbank.com.au",
            common::cred("bob", "pw-b"),
            &mut OsRng,
        )
        .unwrap();
    for q in [
        "southbank",
        "SOUTHBANK",
        "southbank.com.au",
        "www.southbank.com.au",
        "ib.southbank.com.au",
    ] {
        let got: BTreeSet<String> = store
            .find_with_files(&device, q)
            .unwrap()
            .into_iter()
            .map(|f| f.username)
            .collect();
        assert_eq!(got, ["alice", "bob"].map(String::from).into(), "{q}");
    }
}

/// Edits made on the locked device from what Get showed, as the apps make
/// them: the quick store is changed with `upsert_edit`, and a locked save
/// names the fields it changes. Once approved in the vault, the login keeps
/// everything the edit did not name: notes, label, login page, alternate
/// sites, history (b3-02, b5-17 "edit removed notes"; b1-30, b1-34).
#[test]
fn a_locked_edit_round_trips_into_the_vault_keeping_every_other_field() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    let mut original = login("aaa", "bank.com", "alice", "pw1", 10);
    original.notes = "security question: blue".into();
    original.label = "finance".into();
    original.login_url = Some("https://login.bank.com/signin".into());
    original.alt_hosts = vec!["bankonline.com".into()];
    save(&vault, &unlocked, &mut log, &original);
    let got = unlocked
        .reconcile(&vault, &mut log, 20, &mut OsRng)
        .unwrap();
    let device = Counting::new();
    let mut store = QuickStore::rebuild(&device, &got.entries, 0, &mut OsRng).unwrap();

    // Locked: Get shows the login with its notes.
    let shown = store.find_with_files(&device, "bank").unwrap().remove(0);
    assert_eq!(shown.notes, "security question: blue");

    // Edit 1: only the password, from the form Get filled.
    let cred = Credential {
        username: shown.username.clone(),
        password: "pw2".into(),
        notes: shown.notes.clone(),
        ..Credential::default()
    };
    store
        .upsert_edit(&device, "bank.com", "alice", cred, &mut OsRng)
        .unwrap();
    let edit = Entry {
        notes: shown.notes.clone(),
        edit_of: Some("alice".into()),
        changes: vec!["password".into()],
        ..login("x1", "bank.com", "alice", "pw2", 30)
    };
    locked_save(&vault, &mut log, &edit);
    // The locked device still shows the notes.
    let again = store.find_with_files(&device, "bank").unwrap();
    assert_eq!(
        rows(&again),
        vec![(
            "bank.com".into(),
            "alice".into(),
            "pw2".into(),
            "security question: blue".into()
        )]
    );

    // Edit 2: only the notes, on a device whose copy of the password is old.
    let notes_edit = Entry {
        notes: "security question: blue\nPIN 4321".into(),
        edit_of: Some("alice".into()),
        changes: vec!["notes".into()],
        ..login("x2", "bank.com", "alice", "pw1", 31)
    };
    locked_save(&vault, &mut log, &notes_edit);

    let got = unlocked
        .reconcile(&vault, &mut log, 40, &mut OsRng)
        .unwrap();
    assert_eq!(got.entries.len(), 1, "an edit is never a second login");
    assert_eq!(got.pending.len(), 2);
    for p in &got.pending {
        assert!(!p.changes.label, "neither edit names the label: {p:?}");
        assert_eq!(
            p.changes.notes,
            p.notes.contains("PIN"),
            "only edit 2 changes the notes: {p:?}"
        );
        assert_eq!(
            p.changes.password,
            p.password == "pw2",
            "only edit 1 changes the password: {p:?}"
        );
    }
    let mut now = 50;
    for p in got.pending {
        now += 1;
        unlocked
            .resolve(
                &vault,
                &mut log,
                &p.record,
                Resolution::Update {
                    entry_id: "aaa".into(),
                },
                now,
                &mut OsRng,
            )
            .unwrap();
    }
    let got = unlocked
        .reconcile(&vault, &mut log, now, &mut OsRng)
        .unwrap();
    assert!(got.pending.is_empty());
    let e = &got.entries[0];
    assert_eq!(e.id, "aaa");
    assert_eq!(
        e.password, "pw2",
        "the stale password of edit 2 is not written back"
    );
    assert_eq!(e.notes, "security question: blue\nPIN 4321");
    assert_eq!(e.label, "finance");
    assert_eq!(e.login_url, original.login_url);
    assert_eq!(e.alt_hosts, original.alt_hosts);
    assert_eq!(e.created_at, 10);
    assert_eq!(
        e.password_history
            .iter()
            .map(|h| h.password.as_str())
            .collect::<Vec<_>>(),
        ["pw1"]
    );

    // An agent's label edit (sent with no notes, as agents send) is applied
    // at once and leaves the notes alone, with and without `changes`.
    for (i, changes) in [vec!["label".to_owned()], vec![]].into_iter().enumerate() {
        let label = Entry {
            label: ["work", "home"][i].into(),
            edit_of: Some("alice".into()),
            changes,
            ..login(&format!("y{i}"), "bank.com", "alice", "pw2", 60 + i as u64)
        };
        locked_save(&vault, &mut log, &label);
        now += 10;
        let got = unlocked
            .reconcile(&vault, &mut log, now, &mut OsRng)
            .unwrap();
        assert!(
            got.pending.is_empty(),
            "a label is not held for review: {:?}",
            got.pending
        );
        let e = &got.entries[0];
        assert_eq!(e.label, ["work", "home"][i]);
        assert_eq!(
            e.notes, "security question: blue\nPIN 4321",
            "a label edit keeps the notes"
        );
        assert_eq!(e.password, "pw2");
    }

    // And the store rebuilt at the next unlock shows the vault as it is.
    let got = unlocked
        .reconcile(&vault, &mut log, now + 1, &mut OsRng)
        .unwrap();
    let store = QuickStore::rebuild(&device, &got.entries, 0, &mut OsRng).unwrap();
    for q in [
        "bank",
        "bank.com",
        "www.bank.com",
        "bankonline",
        "bankonline.com",
    ] {
        assert_eq!(
            rows(&store.find_with_files(&device, q).unwrap()),
            vec![(
                "bank.com".into(),
                "alice".into(),
                "pw2".into(),
                "security question: blue\nPIN 4321".into()
            )],
            "{q}"
        );
    }
    // A subdomain's own first label is no site's name.
    assert_eq!(
        rows(&store.find_with_files(&device, "banking").unwrap()),
        vec![]
    );
}
