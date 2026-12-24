//! Which site an address belongs to: the one place that says so.
//!
//! A login is found by its site, and a page gets the logins of its own site
//! only, so every device and every app must read an address the same way.

use crate::error::{Error, Result};

/// Reduce a host name to the string that is hashed. A blind lookup cannot
/// fuzzy-match, so every platform must normalise identically: lowercase,
/// without the one trailing dot of a full name (`bank.com..` is no host),
/// then the registrable domain per the Public Suffix List
/// (`login.bank.co.uk` → `bank.co.uk`). Hosts with no registrable domain
/// (`localhost`, IP addresses) are kept whole, and so is a customer's name
/// under a domain of [`SHARED_HOSTING`]. Internationalised names must
/// already be in punycode, which is what browsers report.
///
/// A name of several labels whose last one is a number is an IPv4 address,
/// read as browsers read it (`10.0.0.01`, `127.1` and `0x7f.0.0.1` are
/// `10.0.0.1` and `127.0.0.1`). When it is none (`256.1.1.1`, `nas.01`) no
/// browser opens it: it is kept whole, so it is never another host's site.
/// A number alone (`163`) stays as it is: it is a name a person types, and
/// a browser reports such a host as four numbers.
pub fn normalize_host(host: &str) -> Result<String> {
    let h = host.trim();
    let h = h.strip_suffix('.').unwrap_or(h).to_ascii_lowercase();
    // IP literals have no registrable domain and must never go through the
    // suffix list, or 10.0.1.10 and 192.168.1.10 would share a slot.
    let bare = h
        .strip_prefix('[')
        .and_then(|s| s.strip_suffix(']'))
        .unwrap_or(&h);
    if let Ok(ip) = bare.parse::<std::net::IpAddr>() {
        return Ok(ip.to_string());
    }
    let valid = !h.is_empty()
        && h.len() <= 253
        && h.split('.').all(|label| {
            !label.is_empty()
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        });
    if !valid {
        return Err(Error::BadHost);
    }
    if h.contains('.') && ends_in_number(&h) {
        return Ok(ipv4(&h).map_or(h, |ip| ip.to_string()));
    }
    let Some(site) = psl::domain_str(&h) else {
        return Ok(h);
    };
    // The list knows no deeper suffix here, so a customer's name is whole.
    let whole = SHARED_HOSTING.contains(&site) && h.strip_suffix(site) != Some("www.");
    Ok(if whole { h } else { site.to_owned() })
}

/// Domains that give each customer a name of their own (`acme.okta.com`) and
/// that the Public Suffix List (`psl` 2.1.265) does not have, or has only
/// some deeper names of (`amazonaws.com`, `windows.net`). Every host under
/// one is a site of its own, whole: some have two owners' names more than one
/// label deep (`acme.eu.auth0.com`). The domain itself, with or without
/// `www.`, is one site too: people sign in there.
///
/// Every device must have the same table, like the list: it decides where a
/// login is kept. Take a domain out once the list has it (a test says so).
pub const SHARED_HOSTING: &[&str] = &[
    "amazonaws.com",
    "atlassian.net",
    "auth0.com",
    "glitch.me",
    "okta.com",
    "sharepoint.com",
    "squarespace.com",
    "tumblr.com",
    "weebly.com",
    "windows.net",
    "wordpress.com",
    "zendesk.com",
];

/// The site of `host` as versions released before [`SHARED_HOSTING`] read it
/// (`acme.okta.com` was `okta.com`). Never for finding a login: only to know
/// which login a locked Edit from such a version is for, since it can name
/// its login's site this way. `None` for what they took for no host.
pub fn released_site(host: &str) -> Option<String> {
    let h = host.trim().trim_end_matches('.').to_ascii_lowercase();
    let bare = h.strip_prefix('[').and_then(|s| s.strip_suffix(']'));
    if let Ok(ip) = bare.unwrap_or(&h).parse::<std::net::IpAddr>() {
        return Some(ip.to_string());
    }
    let label =
        |l: &str| !l.is_empty() && l.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    (h.len() <= 253 && h.split('.').all(label))
        .then(|| psl::domain_str(&h).map_or_else(|| h.clone(), str::to_owned))
}

/// Whether browsers take `host` (lowercase, no trailing dot) for an IPv4
/// address or for nothing at all: the WHATWG URL standard's "ends in a
/// number" check.
pub(crate) fn ends_in_number(host: &str) -> bool {
    let last = host.rsplit('.').next().unwrap_or(host);
    !last.is_empty() && (last.bytes().all(|b| b.is_ascii_digit()) || ipv4_number(last).is_some())
}

/// The WHATWG IPv4 parser: one to four numbers, the last of them filling
/// the bytes that are left.
pub(crate) fn ipv4(host: &str) -> Option<std::net::Ipv4Addr> {
    let numbers: Vec<u64> = host.split('.').map(ipv4_number).collect::<Option<_>>()?;
    let (last, front) = numbers.split_last()?;
    if front.len() > 3 || front.iter().any(|n| *n > 255) || *last >= 1 << (32 - 8 * front.len()) {
        return None;
    }
    let ip = front
        .iter()
        .enumerate()
        .fold(*last, |ip, (i, n)| ip | n << (24 - 8 * i));
    u32::try_from(ip).ok().map(Into::into)
}

/// One number of an IPv4 address: hex after `0x` (`0x` alone is 0), octal
/// after `0`, otherwise decimal. One too large for 64 bits is too large.
fn ipv4_number(s: &str) -> Option<u64> {
    let (digits, radix) = match (s.strip_prefix("0x"), s.strip_prefix('0')) {
        (Some(hex), _) => (hex, 16),
        (None, Some(octal)) if !octal.is_empty() => (octal, 8),
        _ if s.is_empty() => return None,
        _ => (s, 10),
    };
    digits.chars().try_fold(0u64, |n, c| {
        let d = c.to_digit(radix)?;
        Some(n.saturating_mul(radix.into()).saturating_add(d.into()))
    })
}

/// The bare site name of a normalised host: `github.com` → `github`,
/// `bank.co.uk` → `bank`, `localhost` → `localhost`. `None` for IP addresses.
/// A person types this instead of the full domain; see [`QuickStore::find`](crate::quick::QuickStore::find).
pub(crate) fn site_name(normalized: &str) -> Option<String> {
    if normalized.parse::<std::net::IpAddr>().is_ok() {
        return None;
    }
    normalized
        .split('.')
        .next()
        .filter(|l| !l.is_empty())
        .map(str::to_owned)
}
