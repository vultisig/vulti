//! Which site an address belongs to: the one place that says so.
//!
//! A login is found by its site, and a page gets the logins of its own site
//! only, so every device and every app must read an address the same way.

use crate::error::{Error, Result};
use zeroize::Zeroizing;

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

// What a person types, a file holds and a browser hands over is an address,
// not a host. What follows reads one: `clean` and `typed_host` find the host
// in it, `lookup` its site. A host already in the vault is read by
// `site_of_login`, which still takes what earlier versions stored.

/// White space of any script, the ASCII separators, and the invisible U+200B
/// and U+FEFF that spreadsheets and web pages leave behind.
pub fn is_space(c: char) -> bool {
    matches!(c,
        '\u{9}'..='\u{D}' | '\u{1C}'..='\u{20}' | '\u{85}' | '\u{A0}' | '\u{1680}'
        | '\u{2000}'..='\u{200B}' | '\u{2028}' | '\u{2029}' | '\u{202F}' | '\u{205F}'
        | '\u{3000}' | '\u{FEFF}')
}

/// `s` without the white space at its ends.
pub fn trim(s: &str) -> &str {
    s.trim_matches(is_space)
}

/// `s` in lower case, letter by letter: Latin, Greek, Cyrillic and Armenian,
/// whose letters no longer change between Unicode versions. A Greek capital
/// sigma is always σ, as in a site's address.
pub fn lower(s: &str) -> String {
    if s.is_ascii() {
        return s.to_ascii_lowercase();
    }
    in_place_of(s, lower_chars(s))
}

/// A text of `letters`, those of `s` changed one by one. No letter takes more
/// than half as much room again, so the text never moves and leaves a copy
/// behind.
pub(crate) fn in_place_of(s: &str, letters: impl Iterator<Item = char>) -> String {
    let mut out = String::with_capacity(s.len() + s.len() / 2);
    out.extend(letters);
    out
}

/// The characters of [`lower`], for a text that must not be copied.
pub(crate) fn lower_chars(s: &str) -> impl Iterator<Item = char> + '_ {
    s.chars().flat_map(|c| {
        let cased =
            matches!(c, '\0'..='\u{58F}' | '\u{1E00}'..='\u{1FFF}' | '\u{FF21}'..='\u{FF3A}');
        let (changed, same) = if cased {
            (Some(c.to_lowercase()), None)
        } else {
            (None, Some(c))
        };
        changed.into_iter().flatten().chain(same)
    })
}

/// `s` as a list compares, groups and searches text: in lower case, a Greek
/// final sigma as any other.
pub fn fold(s: &str) -> String {
    if s.is_ascii() {
        return s.to_ascii_lowercase();
    }
    let small = s.chars().flat_map(char::to_lowercase);
    in_place_of(s, small.map(|c| if c == 'ς' { 'σ' } else { c }))
}

/// The host in an address, in lower case and not checked:
/// `https://me@www.Bank.com:443/login` is `www.bank.com`. Text that holds no
/// host comes back as text no host is equal to. Cleaning twice is cleaning
/// once.
///
/// As a browser reads one: a scheme only before the first `/`, `?` or `#`
/// (`bank.com/?next=https://evil.com` is `bank.com`), a port only of digits,
/// and a backslash is a slash to it (`evil.com\@bank.com` is on `evil.com`),
/// so what is before an `@` is not dropped where there is one.
pub fn clean(address: &str) -> String {
    // It may hold a name and a password, before the `@`.
    let text = Zeroizing::new(lower(trim(address)));
    let end = |s: &str| s.find(['/', '?', '#']).unwrap_or(s.len());
    let mut s = text.as_str();
    if let Some(i) = s.find("://").filter(|i| *i < end(s)) {
        s = &s[i + 3..];
    }
    s = &s[..end(s)];
    if !s.contains('\\') {
        s = s.rsplit('@').next().unwrap_or(s);
    }
    s = trim(s);
    let digits = |p: &str| p.bytes().all(|b| b.is_ascii_digit());
    let port = if s.starts_with('[') {
        // The brackets hold an IPv6 address.
        s.find(']')
            .map(|i| i + 1)
            .filter(|i| s[*i..].starts_with(':'))
    } else {
        // More than one colon is an IPv6 address, which has no port here.
        s.find(':').filter(|i| s.rfind(':') == Some(*i))
    };
    if let Some(i) = port.filter(|i| digits(&s[i + 1..])) {
        s = &s[..i];
    }
    trim(s).to_owned()
}

/// The whole host an address names, without the trailing dot of a full name:
/// `https://Login.Bank.com:443/x` is `login.bank.com`. `None` when it names
/// none.
pub fn typed_host(address: &str) -> Option<String> {
    let mut host = clean(address);
    normalize_host(&host).ok()?;
    if host.ends_with('.') {
        host.pop();
    }
    Some(host)
}

/// The site of an address: what a page's logins are found by. `None` when it
/// names no host.
pub fn lookup(address: &str) -> Option<String> {
    normalize_host(&clean(address)).ok()
}

/// The site a login is for, from its host as the vault has it. Earlier
/// versions took `bank.com..` for `bank.com` and may have stored it, so every
/// trailing dot is dropped. Only for a host from the vault: a page's own is
/// read by [`normalize_host`] or [`lookup`], since `bank.com..` is another
/// host to a browser.
pub fn site_of_login(host: &str) -> Option<String> {
    normalize_host(host.trim().trim_end_matches('.')).ok()
}

/// `host` without a leading `www.`, when it is the same site without it:
/// `www.com`, `www.gov.uk` (every name under `gov.uk` is a site of its own)
/// and `www.acme.okta.com` stay as they are.
pub fn without_www(host: &str) -> &str {
    let Some((www, rest)) = host.split_at_checked(4) else {
        return host;
    };
    let same = || site_of_login(rest) == site_of_login(host);
    if www.eq_ignore_ascii_case("www.") && rest.contains('.') && same() {
        rest
    } else {
        host
    }
}

/// What a new login's site is stored as: [`clean`], [`without_www`].
pub fn to_store(address: &str) -> String {
    without_www(&clean(address)).to_owned()
}

/// How a list names a login's site, finds it and groups by it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Labels {
    /// The site ([`site_of_login`]): `beta.foreflight.com` is
    /// `foreflight.com`, beside the site's other logins. What is no host is
    /// shown as it is, without a leading `www.`.
    pub shown: String,
    /// What a search looks in: the site without its public suffix
    /// (`foreflight`; `bbc` for `login.bbc.co.uk`), so neither a subdomain
    /// nor `.com` finds it. An address is whole.
    pub name: String,
    /// What the logins of one site have in common.
    pub key: String,
}

fn shown(host: &str) -> String {
    site_of_login(host).unwrap_or_else(|| without_www(host).to_owned())
}

/// [`Labels::key`] alone.
pub fn key(host: &str) -> String {
    lower(&shown(host))
}

/// The [`Labels`] of a login's host as the vault has it.
pub fn labels(host: &str) -> Labels {
    let shown = shown(host);
    let mut name = fold(&shown);
    let address = name.contains(':') || name.bytes().all(|b| b == b'.' || b.is_ascii_digit());
    if !address {
        if let Some(first) = name.split('.').find(|l| !l.is_empty()) {
            name = first.to_owned();
        }
    }
    let key = lower(&shown);
    Labels { shown, name, key }
}

/// What Get looks up for what was typed: a bare name in lower case (`github`,
/// or `tax return`, which can name a file), otherwise the address's host
/// ([`typed_host`]). `None` when it is neither.
pub fn query(typed: &str) -> Option<String> {
    let t = trim(typed);
    if !t.is_empty() && !t.contains(['.', ':', '/', '@', '?', '#']) {
        return Some(t.to_lowercase());
    }
    typed_host(typed)
}

/// The web address in text shared to Vulti (some apps share a title and then
/// the address): the first `https` or `http` address that names a host.
pub fn from_text(text: &str) -> Option<&str> {
    let web = |w: &&str| {
        ["https://", "http://"].iter().any(|s| {
            w.get(..s.len())
                .is_some_and(|start| start.eq_ignore_ascii_case(s))
        })
    };
    text.split([' ', '\t', '\n', '\u{B}', '\u{C}', '\r'])
        .find(|w| web(w) && typed_host(w).is_some())
}
