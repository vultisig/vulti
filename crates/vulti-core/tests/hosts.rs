//! The core's rule for hosts (`normalize_host`) beside a browser's: how one
//! reads each host is in `fixtures/hosts.json`, written by `hosts.mjs`.
//! Which logins a page gets depends on the two agreeing.

use std::collections::BTreeMap;
use vulti_core::quick::normalize_host;

fn table() -> BTreeMap<String, Option<String>> {
    serde_json::from_str(include_str!("fixtures/hosts.json")).unwrap()
}

/// Text the core takes and no browser opens, so no page can ask for it. Each
/// is its own site.
const NO_BROWSER: &[&str] = &[
    "1.0x1000000",
    "1.16777216",
    "1.2.3.08",
    "1.2.3.256",
    "1.2.3.4.5",
    "1.2.65536",
    "1.256.1.1",
    "1.99999999999999999999999",
    "256.1.1.1",
    "4294967296",
    "a.0xfffffffff",
    "a.163",
    "foo.0x",
    "foo.0x10",
    "foo.123",
    "nas.server.01",
];
/// The same, for addresses with brackets missing or too many: read as the
/// address they hold.
const BRACKETS: &[&str] = &["::1", "[1.2.3.4]"];
/// A number alone is a name a person types (`163` for 163.com). A browser
/// reports its four numbers, so no page asks for it either.
const NUMBERS: &[&str] = &["0", "017700000001", "0x7f000001", "163", "2130706433"];
/// A page can be here, and the core gives it nothing: a character no login's
/// site may have, or an empty label.
const REFUSED: &[&str] = &[
    "%31.2.3.4",
    ".bank.com",
    "1.+2",
    "1.2.3.4..",
    "a'b.com",
    "a*b.com",
    "a..b.com",
    "a_b.com",
    "b%61nk.com",
    "bank.com..",
    "bank。com",
    "ba\u{ad}nk.com",
    "bücher.example",
    "b\u{430}nk.com",
    "faß.de",
    "my_app.bank.com",
    "\u{212a}iosk.com",
    "ＢＡＮＫ.com",
    "１.2.3.4",
];

#[test]
fn a_host_is_the_site_of_what_a_browser_reads_it_as() {
    for (typed, browser) in table() {
        let t = typed.as_str();
        let core = normalize_host(t).ok();
        let listed = [NO_BROWSER, BRACKETS, NUMBERS, REFUSED]
            .iter()
            .filter(|l| l.contains(&t))
            .count();
        assert!(listed <= 1, "{t}");
        match (&core, &browser) {
            (Some(site), Some(host)) if !NUMBERS.contains(&t) => {
                assert_eq!(listed, 0, "{t}");
                assert_eq!(Some(site), normalize_host(host).ok().as_ref(), "{t}");
            }
            (Some(site), Some(_)) => assert_eq!(site, t),
            (Some(site), None) if NO_BROWSER.contains(&t) => assert_eq!(site, t),
            (Some(_), None) => assert!(BRACKETS.contains(&t), "{t}"),
            (None, Some(_)) => assert!(REFUSED.contains(&t), "{t}"),
            (None, None) => assert_eq!(listed, 0, "{t}"),
        }
    }
}

/// Two hosts to a browser are one site only as names under one registrable
/// domain: no address is ever the site of another host.
#[test]
fn an_address_shares_its_site_with_no_other_host() {
    let hosts: Vec<String> = table().into_values().flatten().collect();
    for a in &hosts {
        for b in &hosts {
            let (Ok(x), Ok(y)) = (normalize_host(a), normalize_host(b)) else {
                continue;
            };
            let address = x.contains(':') || x.parse::<std::net::Ipv4Addr>().is_ok();
            if x == y && address {
                assert_eq!(a, b);
            }
        }
    }
}

/// For a comparison over more hosts than the table: one JSON string a line
/// in the file `VULTI_HOSTS`, its site or null a line in `VULTI_SITES`.
#[test]
#[ignore = "reads the files the environment names"]
fn sites_of_the_hosts_in_a_file() {
    let var = |n: &str| std::env::var(n).unwrap();
    let mut out = String::new();
    for line in std::fs::read_to_string(var("VULTI_HOSTS")).unwrap().lines() {
        let host: String = serde_json::from_str(line).unwrap();
        out += &serde_json::to_string(&normalize_host(&host).ok()).unwrap();
        out.push('\n');
    }
    std::fs::write(var("VULTI_SITES"), out).unwrap();
}
