//! The site rule (`vulti_core::sites`): what an address is read as, what a
//! new login is stored as, and that what is stored is found again.

mod common;

use common::login;
use std::collections::BTreeMap;
use vulti_core::quick::{QuickStore, SoftwareDeviceKey, SHARED_HOSTING};
use vulti_core::rng::OsRng;
use vulti_core::sites::*;

#[test]
fn an_address_is_cut_down_to_its_host() {
    for (address, host) in [
        ("https://www.Bank.com:443/login", "www.bank.com"),
        ("HTTPS://user@Login.Bank.com:8443/a?b", "login.bank.com"),
        ("https://me:p:w@bank.com#x", "bank.com"),
        ("bank.com?x", "bank.com"),
        ("bank.com:", "bank.com"),
        ("  bank.com\u{200B}\u{FEFF}", "bank.com"),
        ("android://hash==@com.bank.app/", "com.bank.app"),
        ("::1", "::1"),
        ("http://[::1]:8080/x", "[::1]"),
        ("[2001:db8::10]", "[2001:db8::10]"),
        ("2001:DB8::10", "2001:db8::10"),
        ("https://me@[fe80::1]:443", "[fe80::1]"),
        ("10.0.0.1:8080", "10.0.0.1"),
        ("localhost:3000", "localhost"),
        ("https://a.com/\u{301}x", "a.com"),
        ("ΑΣ.gr", "ασ.gr"),
        ("", ""),
        // A host's own full stop is kept in what is stored, as it was.
        ("bank.com.", "bank.com."),
        // No port: digits only, and an IPv6 address has none here.
        ("a.com:\u{BD}", "a.com:\u{BD}"),
        ("bank.com:abc", "bank.com:abc"),
        ("bank.com:80:90", "bank.com:80:90"),
        // Spaces inside the address, round its host.
        ("https:// bank.com /login", "bank.com"),
        ("bank.com :443", "bank.com"),
    ] {
        assert_eq!(clean(address), host, "{address:?}");
        assert_eq!(clean(host), host, "clean twice, {host:?}");
    }
}

/// The addresses that name a second site further on, or that a browser refuses.
#[test]
fn an_address_is_on_the_site_a_browser_opens() {
    for (address, site) in [
        ("bank.com/login?next=https://evil.com/", Some("bank.com")),
        ("bank.com?next=https://evil.com", Some("bank.com")),
        ("bank.com#https://evil.com", Some("bank.com")),
        ("https://bank.com/?next=https://evil.com", Some("bank.com")),
        ("https://bank.com@evil.com", Some("evil.com")),
        ("https://bank.com:80@evil.com:81", Some("evil.com")),
        // A backslash is a slash to a browser: this one is on evil.com.
        ("https://evil.com\\@bank.com", None),
        ("https://evil.com\\.bank.com", None),
        // Refused by browsers, taken by the Kotlin apps before.
        ("bank.com:abc", None),
        ("[::1", None),
        ("[::1]x", None),
        // Another host to a browser.
        ("https://bank.com../", None),
        ("\u{212A}iosk.com", None),
        ("bücher.de", None),
    ] {
        assert_eq!(lookup(address).as_deref(), site, "{address}");
        assert_eq!(typed_host(address).is_some(), site.is_some(), "{address}");
    }
}

#[test]
fn a_typed_host_is_whole_and_without_its_last_dot() {
    for (address, host) in [
        ("https://Login.Bank.com:443/x?y", Some("login.bank.com")),
        ("user@shop.example.", Some("shop.example")),
        ("[::1]:80", Some("[::1]")),
        ("127.1", Some("127.1")),
        ("not a site", None),
        ("bank.com..", None),
        (".", None),
        ("", None),
    ] {
        assert_eq!(typed_host(address).as_deref(), host, "{address}");
    }
}

#[test]
fn a_new_login_is_stored_without_www_when_that_is_the_same_site() {
    for (address, stored) in [
        ("https://WWW.Bank.com/login", "bank.com"),
        ("https://beta.foreflight.com/x", "beta.foreflight.com"),
        ("www.okta.com", "okta.com"),
        ("www.\u{301}a.b", "\u{301}a.b"),
        ("www.a.\u{301}b", "a.\u{301}b"),
        ("www.\u{301}com", "www.\u{301}com"),
        ("wwwbank.com", "wwwbank.com"),
        // Here www is the site's own name. Stored without it, the login was
        // never found on the page it was saved on.
        ("https://www.gov.uk/x", "www.gov.uk"),
        ("www.github.io", "www.github.io"),
        ("www.acme.okta.com", "www.acme.okta.com"),
        ("www.com", "www.com"),
        ("www.com.", "www.com."),
        ("www.1.2.3.4", "www.1.2.3.4"),
    ] {
        assert_eq!(to_store(address), stored, "{address}");
        assert_eq!(site_of_login(stored), lookup(address), "{address}");
    }
}

#[test]
fn a_login_is_named_and_found_by_its_site() {
    for (host, shown, name) in [
        ("beta.foreflight.com", "foreflight.com", "foreflight"),
        ("login.bbc.co.uk", "bbc.co.uk", "bbc"),
        ("www.bank.com", "bank.com", "bank"),
        ("Bank.com..", "bank.com", "bank"),
        ("localhost", "localhost", "localhost"),
        ("10.0.0.1", "10.0.0.1", "10.0.0.1"),
        ("[::1]", "::1", "::1"),
        ("bank.\u{301}x.\u{301}y", "bank.\u{301}x.\u{301}y", "bank"),
        ("www.My_App.x", "My_App.x", "my_app"),
        (".bank.com", ".bank.com", "bank"),
        ("ΟΔΟΣ.gr", "ΟΔΟΣ.gr", "οδοσ"),
        ("", "", ""),
        ("...", "...", "..."),
    ] {
        let l = labels(host);
        assert_eq!((l.shown.as_str(), l.name.as_str()), (shown, name), "{host}");
        assert_eq!(l.key, lower(shown), "{host}");
    }
}

#[test]
fn get_takes_a_bare_name_or_an_address() {
    for (typed, query_) in [
        (" GitHub ", Some("github")),
        ("tax return", Some("tax return")),
        ("https://Login.Bank.com/x", Some("login.bank.com")),
        ("github/", Some("github")),
        ("::1", Some("::1")),
        ("bank.com:abc", None),
        ("a_b.com", None),
        (" ", None),
        ("", None),
    ] {
        assert_eq!(query(typed).as_deref(), query_, "{typed}");
    }
}

#[test]
fn a_shared_text_gives_its_first_web_address() {
    for (text, address) in [
        (
            "https://shop.example/login?x=1",
            Some("https://shop.example/login?x=1"),
        ),
        (
            "Sign in - Shop\nHTTPS://shop.example/login",
            Some("HTTPS://shop.example/login"),
        ),
        ("http://a_b.com https://b.com", Some("https://b.com")),
        ("just some text", None),
        ("shop.example", None),
        ("ftp://shop.example/x", None),
        ("https:// shop.example", None),
        ("é", None),
    ] {
        assert_eq!(from_text(text), address, "{text}");
    }
}

/// A released app took `bank.com..` for `bank.com` and kept it as typed.
#[test]
fn a_login_stored_with_trailing_dots_is_found_on_its_site() {
    let key = SoftwareDeviceKey::generate(&mut OsRng);
    let entries = [
        login("a", "bank.com..", "ann", "pw", 1),
        login("b", "Login.Shop.example...", "bo", "pw", 1),
        login("c", "1.2.3.4..", "cy", "pw", 1),
    ];
    let s = QuickStore::rebuild(&key, &entries, 0, &mut OsRng).unwrap();
    for (host, user) in [
        ("www.bank.com", "ann"),
        ("shop.example", "bo"),
        ("1.2.3.4", "cy"),
    ] {
        let found = s.get(&key, host).unwrap().unwrap();
        assert_eq!(found[0].username, user, "{host}");
        assert_eq!(site_of_login(&entries[0].host).as_deref(), Some("bank.com"));
    }
    // A page there is another host to a browser: nothing is given to it.
    assert!(s.get(&key, "bank.com..").is_err());
}

/// The browser's own table (`fixtures/hosts.json`): what it reports for a
/// host is the site the core reads in an address with that host.
#[test]
fn a_whole_address_is_read_as_its_host_is() {
    let table: BTreeMap<String, Option<String>> =
        serde_json::from_str(include_str!("fixtures/hosts.json")).unwrap();
    for host in table.into_values().flatten() {
        let site = normalize_host(&host).ok();
        for address in [
            format!("https://{host}/"),
            format!("http://me:pw@{host}:8443/a?b=https://evil.com#c@d"),
            format!("{host}/x"),
        ] {
            assert_eq!(lookup(&address), site, "{address}");
            assert_eq!(typed_host(&address).is_some(), site.is_some(), "{address}");
        }
        assert_eq!(
            site_of_login(&to_store(&host)),
            site_of_login(&host),
            "{host}"
        );
    }
}

/// splitmix64
struct Rng(u64);

impl Rng {
    fn below(&mut self, n: usize) -> usize {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ (z >> 31)) % n as u64) as usize
    }
}

const PARTS: &[&str] = &[
    "https://",
    "http://",
    "://",
    "//",
    "/",
    "?",
    "#",
    "@",
    "\\",
    ":",
    ":443",
    ":abc",
    "::",
    "[",
    "]",
    "[::1]",
    "2001:db8::1",
    "www.",
    "WWW.",
    "www",
    ".",
    ".",
    "..",
    " ",
    "\t",
    "\n",
    "\u{200B}",
    "\u{FEFF}",
    "\u{A0}",
    "\u{85}",
    "\u{301}",
    "\u{200D}",
    "\0",
    "%",
    "_",
    "-",
    "bank",
    "Bank.com",
    "co.uk",
    "gov.uk",
    "okta.com",
    "github.io",
    "s3.amazonaws.com",
    "acme",
    "xn--bcher-kva",
    "bücher",
    "Σ",
    "ς",
    "İ",
    "\u{212A}",
    "。",
    "１",
    "0",
    "1",
    "127",
    "0x7f",
    "256",
    "99999999999999999999999",
    "me",
    "evil.com",
    "localhost",
    "😀",
];

/// Any text gets an answer, and the answers agree with each other. For more
/// cases than the usual few: `VULTI_FUZZ=2000000 cargo test --release`.
#[test]
fn every_text_is_read_and_read_alike() {
    let cases = std::env::var("VULTI_FUZZ").map_or(20_000, |n| n.parse().unwrap());
    let mut rng = Rng(7);
    let mut sites = 0;
    for _ in 0..cases {
        let t: String = (0..rng.below(9))
            .map(|_| PARTS[rng.below(PARTS.len())])
            .collect();
        let host = clean(&t);
        assert_eq!(clean(&host), host, "clean twice, {t:?}");
        assert!(!host.contains(['/', '?', '#']), "{t:?}");
        let site = lookup(&t);
        assert_eq!(
            typed_host(&t).map(|h| normalize_host(&h).unwrap()),
            site,
            "{t:?}"
        );
        // What is stored for an address is found on that address's page.
        let stored = to_store(&t);
        if let Some(site) = &site {
            sites += 1;
            assert_eq!(site_of_login(&stored).as_ref(), Some(site), "{t:?}");
            assert_eq!(lookup(&stored).as_ref(), Some(site), "{t:?}");
            assert_eq!(lookup(site).as_ref(), Some(site), "{t:?}");
            assert_eq!(labels(&stored).shown, *site, "{t:?}");
            assert_eq!(labels(site), labels(&stored), "{t:?}");
            assert!(site.is_ascii(), "{t:?}");
        }
        let l = labels(&t);
        assert!(
            l.key == lower(&l.shown) && (l.name.len() <= fold(&l.shown).len()),
            "{t:?}"
        );
        if let Some(address) = from_text(&t) {
            assert!(lookup(address).is_some() && t.contains(address), "{t:?}");
        }
        if let Some(q) = query(&t) {
            assert!(!q.is_empty() && !q.contains(['/', '@', '?', '#']), "{t:?}");
        }
    }
    assert!(sites * 20 > cases, "too few hosts to say much: {sites}");
}

/// Two hosts to a browser are one site only when both are names under one
/// registrable domain that no list says is shared, or a shared domain itself
/// with and without `www.`.
#[test]
fn two_hosts_are_one_site_only_under_one_owner() {
    const LABELS: &[&str] = &["www", "acme", "evil", "a", "login", "163", "xn--55qx5d"];
    let ends: Vec<&str> = SHARED_HOSTING
        .iter()
        .copied()
        .chain([
            "bank.com",
            "bank.co.uk",
            "co.uk",
            "gov.uk",
            "github.io",
            "localhost",
            "1.2.3.4",
            "2.3.4",
            "0x7f.1",
            "blob.core.windows.net",
        ])
        .collect();
    let mut rng = Rng(11);
    let mut hosts: Vec<String> = (0..3000)
        .map(|_| {
            let mut h = ends[rng.below(ends.len())].to_owned();
            for _ in 0..rng.below(4) {
                h = format!("{}.{h}", LABELS[rng.below(LABELS.len())]);
            }
            h
        })
        .collect();
    hosts.sort();
    hosts.dedup();
    for a in &hosts {
        for b in &hosts {
            let (Some(x), Some(y)) = (lookup(a), lookup(b)) else {
                panic!("{a} {b}")
            };
            if a == b || x != y || x.parse::<std::net::IpAddr>().is_ok() {
                continue;
            }
            let under = |h: &str| h == x || h.ends_with(&format!(".{x}"));
            assert!(under(a) && under(b), "{a} {b}: {x}");
            if SHARED_HOSTING.contains(&x.as_str()) {
                assert!(
                    a.strip_prefix("www.").unwrap_or(a) == x
                        && b.strip_prefix("www.").unwrap_or(b) == x,
                    "{a} {b}"
                );
            }
        }
    }
}

/// The extension names the hosting domains whose customers it keeps apart in
/// the frames of a page (extension/background.js, `SHARED_SITES`) without
/// asking the app. The core keeps the same customers apart.
#[test]
fn the_extensions_shared_sites_are_shared_here_too() {
    let js = include_str!("../../../extension/background.js");
    let line = js
        .lines()
        .find(|l| l.starts_with("const SHARED_SITES = "))
        .unwrap();
    let list = line
        .split_once(r"(^|\.)(")
        .unwrap()
        .1
        .split_once(")\\.?$/")
        .unwrap()
        .0;
    let domains: Vec<String> = list.split('|').map(|d| d.replace('\\', "")).collect();
    assert_eq!(domains.len(), 25, "{domains:?}");
    for d in domains {
        let (a, b) = (format!("acme.{d}"), format!("evil.{d}"));
        assert_ne!(lookup(&a), lookup(&b), "{d}");
        assert_ne!(lookup(&a), lookup(&d), "{d}");
        assert_eq!(lookup(&a), Some(a), "{d}");
    }
}
