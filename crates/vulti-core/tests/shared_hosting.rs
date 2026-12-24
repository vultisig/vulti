//! Domains where each customer has a name of their own: one customer's
//! login is never found on another's page (docs/SPEC.md 6.7).

mod common;

use common::{cred, login};
use vulti_core::quick::{
    normalize_host, released_site, QuickStore, SoftwareDeviceKey, SHARED_HOSTING,
};
use vulti_core::rng::OsRng;
use vulti_core::vault::Entry;

/// The browser extension's own list (`SHARED_SITES` in background.js).
const EXTENSION: &[&str] = &[
    "github.io",
    "gitlab.io",
    "pages.dev",
    "workers.dev",
    "vercel.app",
    "netlify.app",
    "herokuapp.com",
    "web.app",
    "firebaseapp.com",
    "appspot.com",
    "blogspot.com",
    "wordpress.com",
    "cloudfront.net",
    "amazonaws.com",
    "azurewebsites.net",
    "windows.net",
    "glitch.me",
    "repl.co",
    "replit.app",
    "replit.dev",
    "ngrok.io",
    "ngrok-free.app",
    "onrender.com",
    "fly.dev",
    "myshopify.com",
];

fn site(host: &str) -> String {
    normalize_host(host).unwrap()
}

#[test]
fn two_customers_of_one_host_are_two_sites() {
    for d in SHARED_HOSTING.iter().chain(EXTENSION) {
        let (a, b) = (format!("customer-a.{d}"), format!("customer-b.{d}"));
        assert_eq!(site(&a), a);
        assert_eq!(site(&b), b);
        assert_eq!(site(d), *d);
        assert_eq!(site(&format!("Customer-A.{d}.")), a);
    }
}

#[test]
fn a_shared_domain_itself_is_one_site_with_or_without_www() {
    for d in SHARED_HOSTING {
        assert_eq!(site(&format!("www.{d}")), *d);
        // Owners can be more than one label deep: the host is kept whole.
        for deep in [format!("acme.eu.{d}"), format!("www.acme.{d}")] {
            assert_eq!(site(&deep), deep);
        }
    }
    // A name that only looks like one.
    assert_eq!(site("login.notokta.com"), "notokta.com");
    assert_eq!(site("okta.com.evil.net"), "evil.net");
}

/// Where the list has a deeper suffix, it decides, as before.
#[test]
fn the_list_goes_first() {
    assert_eq!(site("a.bucket.s3.amazonaws.com"), "bucket.s3.amazonaws.com");
    assert_eq!(
        site("a.acme.blob.core.windows.net"),
        "acme.blob.core.windows.net"
    );
}

/// The table holds only what the Public Suffix List lacks. When this fails
/// after an update of `psl`, take the domain out of the table.
#[test]
fn the_table_has_nothing_the_list_has() {
    assert!(SHARED_HOSTING.is_sorted());
    for d in SHARED_HOSTING {
        assert_eq!(psl::domain_str(&format!("a.{d}")), Some(*d), "{d}");
    }
}

fn users(s: &QuickStore, key: &SoftwareDeviceKey, host: &str) -> Vec<String> {
    let found = s.get(key, host).unwrap().unwrap_or_default();
    found.into_iter().map(|c| c.username.clone()).collect()
}

#[test]
fn a_login_is_found_on_the_host_it_was_saved_for_and_on_no_other_customers() {
    let key = SoftwareDeviceKey::generate(&mut OsRng);
    let entries = [
        login("a", "customer-a.wordpress.com", "ann", "pw", 1),
        login("b", "customer-b.wordpress.com", "bo", "pw", 1),
        login("c", "wordpress.com", "cy", "pw", 1),
    ];
    let mut s = QuickStore::rebuild(&key, &entries, 0, &mut OsRng).unwrap();
    assert_eq!(users(&s, &key, "customer-a.wordpress.com"), ["ann"]);
    assert_eq!(users(&s, &key, "customer-b.wordpress.com"), ["bo"]);
    assert_eq!(users(&s, &key, "wordpress.com"), ["cy"]);
    assert_eq!(users(&s, &key, "www.wordpress.com"), ["cy"]);
    assert!(users(&s, &key, "evil.wordpress.com").is_empty());

    // A locked save on one customer's site changes no other's login.
    let new = cred("ann", "new");
    s.upsert(&key, "customer-b.wordpress.com", new, &mut OsRng)
        .unwrap();
    let a = s.get(&key, "customer-a.wordpress.com").unwrap().unwrap();
    assert!(a[0].password == "pw");
    assert_eq!(users(&s, &key, "customer-b.wordpress.com"), ["bo", "ann"]);
}

/// A store from before the rule: its customers' logins are all in the
/// domain's slot. They stay readable there and move at the next rebuild.
#[test]
fn an_older_store_is_put_right_by_the_next_rebuild() {
    let key = SoftwareDeviceKey::generate(&mut OsRng);
    let e = login("a", "customer-a.wordpress.com", "ann", "pw", 1);
    let old = Entry {
        host: released_site(&e.host).unwrap(),
        ..e.clone()
    };
    assert_eq!(old.host, "wordpress.com");
    let s = QuickStore::rebuild(&key, &[old], 0, &mut OsRng).unwrap();
    assert_eq!(users(&s, &key, "wordpress.com"), ["ann"]);
    assert!(users(&s, &key, "customer-a.wordpress.com").is_empty());
    let s = QuickStore::rebuild(&key, &[e], 0, &mut OsRng).unwrap();
    assert!(users(&s, &key, "wordpress.com").is_empty());
    assert_eq!(users(&s, &key, "customer-a.wordpress.com"), ["ann"]);
}

/// One account on several of a company's own sites: the others are the
/// login's alternate sites (docs/SPEC.md 6.32).
#[test]
fn alternate_sites_link_a_companys_own_sites() {
    let key = SoftwareDeviceKey::generate(&mut OsRng);
    let e = Entry {
        alt_hosts: vec!["team-sandbox.atlassian.net".into()],
        ..login("a", "team.atlassian.net", "ann", "pw", 1)
    };
    let s = QuickStore::rebuild(&key, &[e], 0, &mut OsRng).unwrap();
    assert_eq!(users(&s, &key, "team.atlassian.net"), ["ann"]);
    assert_eq!(users(&s, &key, "team-sandbox.atlassian.net"), ["ann"]);
    assert!(users(&s, &key, "other.atlassian.net").is_empty());
}

#[test]
fn how_a_released_version_reads_a_host() {
    for (host, site) in [
        ("acme.okta.com", "okta.com"),
        ("login.bank.co.uk..", "bank.co.uk"),
        ("10.0.0.01", "0.01"),
        ("[::1]", "::1"),
        ("alice.github.io", "alice.github.io"),
        ("localhost", "localhost"),
    ] {
        assert_eq!(released_site(host).as_deref(), Some(site), "{host}");
    }
    assert_eq!(released_site("a_b.com"), None);
}
