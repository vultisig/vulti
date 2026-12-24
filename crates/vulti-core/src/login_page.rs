//! A login's optional login page: the true sign-in address, kept beside
//! the site ([`crate::vault::Entry::login_url`]).
//!
//! Only what the user gives is ever stored: typed, shared from a browser,
//! a CSV row's URL, or the address a browser hands over with a save. It is
//! cut down to scheme, host, path and the query parameters that only say
//! which page it is (`?action=login`) before it is stored, so no other
//! query, fragment or credentials in the address reach the vault, nor what
//! may be a token in the path or in those parameters. What cannot be told
//! from a page's name is kept: a token made only of short words, one under
//! 22 characters in the path, or a UUID there.

use crate::health::change_password_url;
use crate::quick::normalize_host;
use crate::vault::Entry;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

/// Longest address looked at, and longest one stored.
const MAX_LEN: usize = 2048;

/// Who an address comes from.
#[derive(Clone, Copy, PartialEq)]
enum Source {
    /// The user, a browser, a file, or a locked device: to be stored.
    Given,
    /// The vault, to be opened. A released version may have stored it, and
    /// what it kept still opens.
    Stored,
}

struct Parts {
    https: bool,
    /// Lowercase, without a port ([`url_host`]).
    host: String,
    /// Only a port that is not the scheme's own.
    port: Option<u16>,
    /// Starts with `/`.
    path: String,
    /// `?` and the kept parameters ([`kept_query`]), or empty.
    query: String,
}

/// Parameters that pick a page, not a person or a session: a sign-in page
/// such as `index.php?action=login` is only that page with them.
const PAGE_KEYS: &[&str] = &[
    "a",
    "act",
    "action",
    "cmd",
    "controller",
    "do",
    "flow",
    "form",
    "m",
    "mode",
    "module",
    "op",
    "option",
    "p",
    "page",
    "route",
    "screen",
    "section",
    "step",
    "tab",
    "task",
    "type",
    "view",
];
/// A parameter with no value that is kept (`index.php?login`).
const PAGE_WORDS: &[&str] = &[
    "account", "auth", "login", "logon", "signin", "sign_in", "sign-in",
];

/// Parts of the words sign-in pages are named by: a page name longer than
/// ten letters has one of them.
const PAGE_NAME_PARTS: &[&str] = &[
    "account", "admin", "anmeld", "auth", "autent", "bank", "conne", "customer", "ident", "kunde",
    "log", "member", "page", "pass", "portal", "regis", "sesion", "session", "sign", "user",
    "verif",
];

/// Where `part` first is in `s`, in any case. Like [`among`], it makes no
/// lowercase copy: what is dropped from an address may be a secret, and
/// nothing here leaves one behind in memory.
fn position(s: &str, part: &str) -> Option<usize> {
    s.as_bytes()
        .windows(part.len())
        .position(|w| w.eq_ignore_ascii_case(part.as_bytes()))
}

fn among(words: &[&str], s: &str) -> bool {
    words.iter().any(|w| w.eq_ignore_ascii_case(s))
}

/// More than four capitals among small letters: not how names are written.
fn odd_case(s: &str) -> bool {
    s.bytes().any(|b| b.is_ascii_lowercase())
        && s.bytes().filter(u8::is_ascii_uppercase).count() > 4
}

/// Whether `value` reads as a page's name or number (`login`, `UserLogin2`,
/// `account/login`, `com_users`, `b2b`, `1024`) and not as a token: at most
/// four words of letters between `_./-`, each ten letters at most, or 20
/// with a sign-in word in it; at most four digits, at the end of a word or
/// in one short word; at most four capitals unless all are.
fn page_name(value: &str) -> bool {
    let digits = value.bytes().filter(u8::is_ascii_digit).count();
    if value.is_empty() || value.len() > 32 || digits > 4 || odd_case(value) {
        return false;
    }
    let (mut words, mut mixed) = (0, 0);
    value.split(['_', '.', '/', '-']).all(|word| {
        words += !word.is_empty() as usize;
        let letters = word.trim_end_matches(|c: char| c.is_ascii_digit());
        if letters.bytes().all(|b| b.is_ascii_alphabetic()) {
            let named = || {
                PAGE_NAME_PARTS
                    .iter()
                    .any(|p| position(letters, p).is_some())
            };
            words <= 4 && (letters.len() <= 10 || letters.len() <= 20 && named())
        } else {
            mixed += 1;
            words <= 4
                && mixed == 1
                && word.len() <= 4
                && word.bytes().all(|b| b.is_ascii_alphanumeric())
        }
    })
}

/// Any short plain value: what released versions kept.
fn plain(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 32
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_./-".contains(&b))
}

/// The parameters of `query` (after `?`, before `#`) that only pick a page:
/// a key in [`PAGE_KEYS`] with a page's name ([`page_name`]), or a word in
/// [`PAGE_WORDS`] alone. Anything else (a token, an email, a return
/// address) is dropped.
fn kept_query(query: &str, source: Source) -> String {
    let value = match source {
        Source::Given => page_name,
        Source::Stored => plain,
    };
    let kept: Vec<&str> = query
        .split('&')
        .filter(|kv| match kv.split_once('=') {
            Some((k, v)) => among(PAGE_KEYS, k) && value(v),
            None => among(PAGE_WORDS, kv),
        })
        .collect();
    if kept.is_empty() {
        String::new()
    } else {
        format!("?{}", kept.join("&"))
    }
}

/// `path` without what may be a token: the parameters of its parts
/// (`;jsessionid=...`), a session in a part of its own (ASP.NET's
/// `(S(...))`), and a part with a long random run in it ([`random`]) with
/// all that follows.
fn kept_path(path: &str) -> String {
    let mut kept = String::with_capacity(path.len());
    for part in path.split('/').skip(1) {
        let end = [";", "%3b"].iter().filter_map(|s| position(part, s)).min();
        let part = &part[..end.unwrap_or(part.len())];
        let b = part.as_bytes();
        if b.len() > 3
            && b[0] == b'('
            && b[1].is_ascii_alphabetic()
            && b[2] == b'('
            && b.ends_with(b")")
        {
            continue;
        }
        kept.push('/');
        if random(part) {
            break;
        }
        kept.push_str(part);
    }
    kept
}

/// Whether a part of a path looks random and has room for a 128-bit token:
/// 22 characters or more, where what mixes letters and digits, is a long
/// number or has an odd case is 22 characters or half of it, or there is
/// any and the part as a whole has an odd case. A UUID (a tenant's, in many
/// addresses) and a word with a number after it do not count.
fn random(part: &str) -> bool {
    let uuid = part.len() == 36
        && part.bytes().enumerate().all(|(i, b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => b.is_ascii_hexdigit(),
        });
    if part.len() < 22 || uuid {
        return false;
    }
    let mut sum = 0;
    for (i, piece) in part.split('%').enumerate() {
        // The two digits of a percent-encoding are not part of a run.
        let piece = if i == 0 {
            piece
        } else {
            piece.get(2..).unwrap_or("")
        };
        for run in piece.split(|c: char| !c.is_ascii_alphanumeric()) {
            let letters = run.trim_end_matches(|c: char| c.is_ascii_digit());
            let word = letters.bytes().all(|b| b.is_ascii_alphabetic());
            if !word || run.len() - letters.len() > 4 || odd_case(letters) {
                sum += run.len();
            }
        }
    }
    sum >= 22 || sum * 2 >= part.len() || (sum > 0 && odd_case(part))
}

/// `host` as an address holds it: an IPv6 address in brackets, an IPv4 one
/// without, in its usual form. `None` for what is not a host name or an IP
/// address.
pub(crate) fn url_host(host: &str) -> Option<String> {
    normalize_host(host).ok()?;
    let bare = host
        .strip_prefix('[')
        .and_then(|h| h.strip_suffix(']'))
        .unwrap_or(host);
    Some(match bare.parse::<IpAddr>() {
        Ok(IpAddr::V6(_)) => format!("[{bare}]"),
        Ok(IpAddr::V4(ip)) => ip.to_string(),
        // A name never ends in a number: browsers read such a host as an
        // IPv4 address, or refuse it.
        Err(_) if ends_in_number(host) => ipv4(host)?.to_string(),
        Err(_) => host.to_owned(),
    })
}

fn ends_in_number(host: &str) -> bool {
    host.rsplit('.')
        .next()
        .is_some_and(|l| l.bytes().all(|b| b.is_ascii_digit()) || number(l).is_some())
}

/// An IPv4 address as browsers read one: up to four numbers, the last
/// filling what is left (`127.1`).
fn ipv4(host: &str) -> Option<Ipv4Addr> {
    let parts: Vec<u32> = host.split('.').map(number).collect::<Option<_>>()?;
    let (last, front) = parts.split_last()?;
    if front.len() > 3 || front.iter().any(|p| *p > 255) {
        return None;
    }
    let mut ip = u64::from(*last);
    if ip >= 1 << (8 * (4 - front.len())) {
        return None;
    }
    for (i, p) in front.iter().enumerate() {
        ip |= u64::from(*p) << (8 * (3 - i));
    }
    Some(Ipv4Addr::from(ip as u32))
}

/// A part of an IPv4 address: decimal, octal after `0`, hex after `0x`.
/// `s` is lowercase.
fn number(s: &str) -> Option<u32> {
    let (digits, radix) = match s.strip_prefix("0x") {
        Some("") => return Some(0),
        Some(hex) => (hex, 16),
        None if s.len() > 1 && s.starts_with('0') => (&s[1..], 8),
        None => (s, 10),
    };
    u32::from_str_radix(digits, radix).ok()
}

fn is_ipv6(s: &str) -> bool {
    s.parse::<Ipv6Addr>().is_ok()
}

fn parse(address: &str, source: Source) -> Option<Parts> {
    let s = address.trim();
    let max_len = match source {
        Source::Given => MAX_LEN,
        // Released versions counted an address typed without a scheme
        // before they added it.
        Source::Stored => MAX_LEN + "https://".len(),
    };
    // Printable ASCII only, as browsers hand addresses over (punycode,
    // percent-encoding). A backslash is read as a slash by browsers.
    if s.is_empty()
        || s.len() > max_len
        || !s.bytes().all(|b| b.is_ascii_graphic())
        || s.contains('\\')
    {
        return None;
    }
    let end = s.find(['/', '?', '#']).unwrap_or(s.len());
    let (https, rest, typed_bare) = match s.find("://").filter(|i| *i < end) {
        Some(i) if s[..i].eq_ignore_ascii_case("https") => (true, &s[i + 3..], false),
        Some(i) if s[..i].eq_ignore_ascii_case("http") => (false, &s[i + 3..], false),
        Some(_) => return None,
        // Typed without a scheme ("accounts.example.com/signin"): https.
        None => (true, s, true),
    };
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let (authority, after) = rest.split_at(end);
    // Without a scheme, "mailto:jo@example.com" is not a host with
    // credentials, and "jo@example.com" is an email address.
    if typed_bare && authority.contains('@') {
        return None;
    }
    // Credentials in the address are dropped.
    let hostport = authority.rsplit('@').next()?;
    let (host, port) = if hostport.starts_with('[') {
        let close = hostport.find(']')?;
        (&hostport[..=close], &hostport[close + 1..])
    } else {
        match hostport.rfind(':') {
            // An IPv6 address without its brackets: the last part is a port
            // when what is before it is a whole address, as every version
            // has read it.
            Some(i) if !is_ipv6(&hostport[..i]) && is_ipv6(hostport) => (hostport, ""),
            Some(i) => (&hostport[..i], &hostport[i..]),
            None => (hostport, ""),
        }
    };
    let port = match port.strip_prefix(':') {
        Some(p) if !p.is_empty() && p.len() <= 5 && p.bytes().all(|b| b.is_ascii_digit()) => {
            Some(p.parse::<u16>().ok().filter(|p| *p != 0)?)
        }
        Some(_) => return None,
        None if port.is_empty() => None,
        None => return None,
    };
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    // Nor must "tel:123" or "login" read as a host.
    if typed_bare && !host.contains('.') && !host.starts_with('[') {
        return None;
    }
    let host = url_host(&host)?;
    let path = &after[..after.find(['?', '#']).unwrap_or(after.len())];
    let query = match after
        .find('?')
        .filter(|q| after.find('#').is_none_or(|f| *q < f))
    {
        Some(q) => kept_query(
            &after[q + 1..after.find('#').unwrap_or(after.len())],
            source,
        ),
        None => String::new(),
    };
    if path.contains(['"', '<', '>', '^', '`', '{', '|', '}']) {
        return None;
    }
    let mut path = match source {
        Source::Given => kept_path(path),
        Source::Stored => path.to_owned(),
    };
    if path.is_empty() {
        path.push('/');
    }
    let port = port.filter(|p| *p != if https { 443 } else { 80 });
    Some(Parts {
        https,
        host,
        port,
        path,
        query,
    })
}

impl Parts {
    fn text(&self) -> String {
        let scheme = if self.https { "https" } else { "http" };
        match self.port {
            Some(p) => format!("{scheme}://{}:{p}{}{}", self.host, self.path, self.query),
            None => format!("{scheme}://{}{}{}", self.host, self.path, self.query),
        }
    }
}

/// The login page to store for an address the user gave, for a login whose
/// site is `site`. Keeps scheme, host (with a port that is not the scheme's
/// own), path without session parameters and tokens ([`kept_path`]), and
/// the query parameters that only pick a page (`?action=login`,
/// [`kept_query`]). Any other query, the fragment and any credentials are
/// dropped.
/// Only `https` and `http` are taken; a typed address without a scheme is
/// read as `https`. `None` for anything else, and for `https://<site>/`
/// alone, which says nothing the site does not.
pub fn normalize_login_url(address: &str, site: &str) -> Option<String> {
    let p = parse(address, Source::Given)?;
    let site = site.trim().trim_end_matches('.').to_ascii_lowercase();
    if p.https
        && p.port.is_none()
        && p.path == "/"
        && p.query.is_empty()
        && url_host(&site).as_ref() == Some(&p.host)
    {
        return None;
    }
    Some(p.text()).filter(|t| t.len() <= MAX_LEN)
}

/// What "Open site" and "Change password on site" open: the login page if
/// the login has one, otherwise `https://<host>/`. `None` without either.
/// A page a released version stored opens as it did, with anything newer
/// versions would not store; it is cleaned when the login is next edited.
pub fn open_url(host: &str, login_url: Option<&str>) -> Option<String> {
    login_url
        .and_then(|u| parse(u, Source::Stored))
        .map(|p| p.text())
        .or_else(|| site_url(host))
}

/// `https://<host>/`, only when that is an address. `host` is a site as an
/// entry has it, so it may have a port, and an IPv6 address may lack its
/// brackets.
fn site_url(host: &str) -> Option<String> {
    let h = host.trim();
    let url = if is_ipv6(h) {
        format!("https://[{h}]/")
    } else {
        change_password_url(h)?
    };
    parse(&url, Source::Stored).map(|p| p.text())
}

/// The login page a locked save may bring into the vault with a new login:
/// its own, normalised again, and only when it is on the login's own site
/// (the same registrable domain). A single locked device can so never point
/// a login at another site.
pub(crate) fn of_proposal(entry: &Entry) -> Option<String> {
    let p = parse(entry.login_url.as_deref()?, Source::Given)?;
    let site = normalize_host(&entry.host).ok()?;
    if normalize_host(&p.host).ok()? != site {
        return None;
    }
    normalize_login_url(&p.text(), &entry.host)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn n(address: &str) -> Option<String> {
        normalize_login_url(address, "example.com")
    }

    #[test]
    fn keeps_scheme_host_and_path() {
        assert_eq!(
            n("https://accounts.example.com/signin").as_deref(),
            Some("https://accounts.example.com/signin")
        );
        assert_eq!(
            n("  HTTPS://Accounts.Example.COM/SignIn  ").as_deref(),
            Some("https://accounts.example.com/SignIn")
        );
        assert_eq!(
            n("http://example.com/login").as_deref(),
            Some("http://example.com/login")
        );
        assert_eq!(
            n("https://example.com/a/b/").as_deref(),
            Some("https://example.com/a/b/")
        );
        assert_eq!(
            n("https://example.com./login").as_deref(),
            Some("https://example.com/login")
        );
    }

    #[test]
    fn drops_query_fragment_and_credentials() {
        assert_eq!(
            n("https://example.com/login?next=/home&token=abc#top").as_deref(),
            Some("https://example.com/login")
        );
        assert_eq!(
            n("https://example.com/login#frag?x").as_deref(),
            Some("https://example.com/login")
        );
        assert_eq!(
            n("https://jo:secret@example.com/login").as_deref(),
            Some("https://example.com/login")
        );
        assert_eq!(
            n("https://jo@example.com/login?u=jo").as_deref(),
            Some("https://example.com/login")
        );
        // A page's own parameters stay; a token, a return address or a
        // username beside them does not.
        assert_eq!(
            n("https://bitcointalk.org/index.php?action=login").as_deref(),
            Some("https://bitcointalk.org/index.php?action=login")
        );
        assert_eq!(
            n("https://example.com/index.php?Action=Login&sid=9f8e7d6c5b4a&email=jo@x.com#top")
                .as_deref(),
            Some("https://example.com/index.php?Action=Login")
        );
        assert_eq!(
            n("https://example.com/index.php?login&next=%2Fhome").as_deref(),
            Some("https://example.com/index.php?login")
        );
        assert_eq!(
            n("https://example.com/?mode=a-very-long-value-that-is-not-a-page-name-at-all")
                .as_deref(),
            None
        );
        // Only a query: nothing is left but the site.
        assert_eq!(n("https://example.com?session=1"), None);
        assert_eq!(n("https://example.com/#/login"), None);
    }

    #[test]
    fn the_site_alone_is_not_stored() {
        assert_eq!(n("https://example.com"), None);
        assert_eq!(n("https://example.com/"), None);
        assert_eq!(n("https://EXAMPLE.com:443/"), None);
        assert_eq!(n("example.com"), None);
        // Another host, http or a port does say something.
        assert_eq!(
            n("https://login.example.com/").as_deref(),
            Some("https://login.example.com/")
        );
        assert_eq!(
            n("http://example.com/").as_deref(),
            Some("http://example.com/")
        );
        assert_eq!(
            n("https://example.com:8443/").as_deref(),
            Some("https://example.com:8443/")
        );
        assert_eq!(
            normalize_login_url("https://example.com/", "other.com").as_deref(),
            Some("https://example.com/")
        );
    }

    #[test]
    fn ports_and_addresses() {
        assert_eq!(
            n("http://example.com:80/x").as_deref(),
            Some("http://example.com/x")
        );
        assert_eq!(
            n("http://192.168.1.10:8080/admin").as_deref(),
            Some("http://192.168.1.10:8080/admin")
        );
        assert_eq!(
            n("https://[::1]:8443/x").as_deref(),
            Some("https://[::1]:8443/x")
        );
        assert_eq!(n("https://[::1]/x").as_deref(), Some("https://[::1]/x"));
        assert_eq!(
            n("http://localhost:3000/login").as_deref(),
            Some("http://localhost:3000/login")
        );
        assert_eq!(n("https://example.com:0/x"), None);
        assert_eq!(n("https://example.com:99999/x"), None);
        assert_eq!(n("https://example.com:/x"), None);
        assert_eq!(n("https://example.com:80a/x"), None);
        assert_eq!(n("https://[::1]x/y"), None);
    }

    #[test]
    fn typed_without_a_scheme_is_https() {
        assert_eq!(
            n("accounts.example.com/signin").as_deref(),
            Some("https://accounts.example.com/signin")
        );
        assert_eq!(
            n("example.com/login?x=1").as_deref(),
            Some("https://example.com/login")
        );
        assert_eq!(
            n("example.com:8443/login").as_deref(),
            Some("https://example.com:8443/login")
        );
    }

    #[test]
    fn nothing_else_is_taken() {
        for bad in [
            "",
            "   ",
            "ftp://example.com/x",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "javascript://example.com/%0aalert(1)",
            "data:text/html,<p>",
            "mailto:jo@example.com",
            "MAILTO:jo@example.com",
            "mailto:jo@example.com?subject=x",
            "sip:jo@example.com",
            "ssh:22@example.com/x",
            "jo@example.com",
            "jo:secret@example.com/login",
            "tel:123",
            "otpauth://totp/x?secret=abc",
            "vulti://example.com/x",
            "https://",
            "https:///x",
            "https://exa mple.com/x",
            "https://example.com/a b",
            "https://example.com\\@evil.com/x",
            "https://example.com/\u{e9}",
            "https://ex\u{e4}mple.com/x",
            "https://example.com/<script>",
            "https://exa_mple.com/x",
            "https://example.com/x\ny",
            "login",
            "/login",
            "//example.com/login",
        ] {
            assert_eq!(n(bad), None, "{bad:?}");
            // Not only because what is left is the login's own site.
            assert_eq!(normalize_login_url(bad, "a.example"), None, "{bad:?}");
        }
        assert_eq!(
            n(&format!("https://example.com/{}", "a".repeat(MAX_LEN))),
            None
        );
    }

    #[test]
    fn open_url_prefers_the_login_page() {
        assert_eq!(
            open_url("example.com", Some("https://accounts.example.com/signin")).as_deref(),
            Some("https://accounts.example.com/signin")
        );
        assert_eq!(
            open_url("example.com", None).as_deref(),
            Some("https://example.com/")
        );
        // A stored value that is not an address is never opened.
        assert_eq!(
            open_url("example.com", Some("javascript:alert(1)")).as_deref(),
            Some("https://example.com/")
        );
        assert_eq!(
            open_url("example.com", Some("https://a.example.com/x?y=1")).as_deref(),
            Some("https://a.example.com/x")
        );
        assert_eq!(open_url("", None), None);
        assert_eq!(
            open_url("", Some("https://example.com/login")).as_deref(),
            Some("https://example.com/login")
        );
    }

    #[test]
    fn the_host_is_one_a_browser_takes() {
        // An IPv6 address goes in brackets and an IPv4 one does not: what
        // lacks or has them is put right, as released versions stored it.
        for (given, kept) in [
            ("https://1::2:80/x", "https://[1::2]:80/x"),
            ("https://2001:DB8::1:8443/x", "https://[2001:db8::1]:8443/x"),
            ("https://1::2/x", "https://[1::2]/x"),
            ("https://::1/x", "https://[::1]/x"),
            ("https://[1.2.3.4]/x", "https://1.2.3.4/x"),
            ("https://[1.2.3.4]:8443/x", "https://1.2.3.4:8443/x"),
        ] {
            assert_eq!(n(given).as_deref(), Some(kept));
            assert_eq!(n(kept).as_deref(), Some(kept));
            assert_eq!(open_url("a.com", Some(given)).as_deref(), Some(kept));
        }
        for bad in [
            "https://[/x",
            "https://[]/x",
            "https://[a.com]/x",
            "https://1::2::3/x",
        ] {
            assert_eq!(n(bad), None, "{bad:?}");
        }
    }

    #[test]
    fn open_url_gives_only_an_address_for_the_site() {
        for (host, opens) in [
            ("::1", "https://[::1]/"),
            ("fe80::1:80", "https://[fe80::1:80]/"),
            ("[::1]", "https://[::1]/"),
            ("[::1]:8443", "https://[::1]:8443/"),
            ("192.168.1.10:8443", "https://192.168.1.10:8443/"),
            ("Bank.com.", "https://bank.com/"),
        ] {
            assert_eq!(open_url(host, None).as_deref(), Some(opens));
        }
        for bad in [
            "[", "]", ":", "[]", "[a.com]", "a..com", "a.com:b", ".com:0",
        ] {
            assert_eq!(open_url(bad, None), None, "{bad:?}");
        }
    }

    #[test]
    fn an_ip_address_is_shown_as_one() {
        // A browser reads a host that ends in a number as an IPv4 address,
        // in octal, hex or fewer parts too.
        for (given, kept) in [
            ("http://127.1/x", "http://127.0.0.1/x"),
            ("http://2130706433/x", "http://127.0.0.1/x"),
            ("http://0x7F.1/x", "http://127.0.0.1/x"),
            ("http://0177.0.0.01/x", "http://127.0.0.1/x"),
            ("http://10.0.258/x", "http://10.0.1.2/x"),
            ("http://1.2.3.4./x", "http://1.2.3.4/x"),
        ] {
            assert_eq!(n(given).as_deref(), Some(kept));
            assert_eq!(open_url("a.com", Some(given)).as_deref(), Some(kept));
        }
        for bad in [
            "http://256.1.1.1/x",
            "http://1.2.3.4.5/x",
            "http://1.2.3.256/x",
            "http://4294967296/x",
            "http://99999999999999999999/x",
            "http://08.1/x",
            "http://a.com.1/x",
            "http://a.0x1/x",
        ] {
            assert_eq!(n(bad), None, "{bad:?}");
        }
        assert_eq!(open_url("256.1.1.1", None), None);
        // The site alone says nothing, however its address is written.
        for (page, site) in [("https://[::1]/", "::1"), ("https://10.1/", "10.0.0.1")] {
            assert_eq!(normalize_login_url(page, site), None);
        }
        // A number anywhere else is part of a name.
        for name in ["http://1.2.3.com/x", "http://0x7f.a/x", "http://1.2.0xg/x"] {
            assert_eq!(n(name).as_deref(), Some(name));
        }
    }

    #[test]
    fn a_locked_save_brings_a_page_only_on_its_own_site() {
        let of = |page: &str, host: &str| {
            of_proposal(&Entry {
                host: host.into(),
                login_url: Some(page.into()),
                ..Default::default()
            })
        };
        for (page, host, kept) in [
            (
                "https://Login.Bank.CO.UK./in",
                "bank.co.uk",
                "https://login.bank.co.uk/in",
            ),
            (
                "https://bank.com/in",
                "WWW.Bank.com.",
                "https://bank.com/in",
            ),
            (
                "https://XN--MNCHEN-3YA.de/in",
                "xn--mnchen-3ya.de",
                "https://xn--mnchen-3ya.de/in",
            ),
            ("https://10.0.0.1/in", "10.0.0.1", "https://10.0.0.1/in"),
            ("https://[0:0::1]/in", "::1", "https://[0:0::1]/in"),
        ] {
            assert_eq!(of(page, host).as_deref(), Some(kept));
        }
        for (page, host) in [
            ("https://evil.co.uk/in", "bank.co.uk"),
            ("https://evil.github.io/in", "bank.github.io"),
            ("https://bank.com.evil.com/in", "bank.com"),
            ("https://bank.com@evil.com/in", "bank.com"),
            // Look-alikes: a name is compared as its ASCII form alone.
            ("https://xn--bnk-7cd.com/in", "bank.com"),
            ("https://b\u{430}nk.com/in", "bank.com"),
            ("https://bank.com/in", "b\u{430}nk.com"),
            ("https://mnchen-3ya.de/in", "xn--mnchen-3ya.de"),
            // An IP address is its own site, and never a name's.
            ("https://192.168.1.10/in", "10.0.1.10"),
            ("https://1.10/in", "10.0.1.10"),
            ("https://10.0.0.01/in", "5.5.0.01"),
            ("https://10.0.0.1/in", "0.1"),
            ("https://[::ffff:10.0.0.1]/in", "10.0.0.1"),
            ("https://bank.com/in", ""),
        ] {
            assert_eq!(of(page, host), None, "{page} for {host}");
        }
    }

    #[test]
    fn what_is_stored_can_be_opened() {
        // As long as an address may be, typed without its scheme: with it,
        // it would be stored and then never opened.
        let typed = format!("example.com/{}", "a".repeat(MAX_LEN - 12));
        assert_eq!(typed.len(), MAX_LEN);
        assert_eq!(n(&typed), None);
        let kept = n(&typed[..MAX_LEN - 8]).unwrap();
        assert_eq!(kept.len(), MAX_LEN);
        assert_eq!(open_url("a.com", Some(&kept)), Some(kept));
        // One a released version stored so opens now.
        let old = format!("https://{typed}");
        assert_eq!(open_url("a.com", Some(&old)), Some(old));
    }

    /// Sign-in pages as sites have them: each is kept whole.
    const REAL_PAGES: &[&str] = &[
        "https://accounts.google.com/v3/signin/identifier",
        "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
        "https://login.microsoftonline.com/72f988bf-86f1-41af-91ab-2d7cd011db47/oauth2/v2.0/authorize",
        "https://contoso.b2clogin.com/contoso.onmicrosoft.com/b2c_1a_signup_signin/oauth2/v2.0/authorize",
        "https://www.amazon.com/ap/signin",
        "https://signin.aws.amazon.com/console",
        "https://d-9067a1b2c3.awsapps.com/start/",
        "https://acme.okta.com/app/acme_portal_1/exk1fcia6d6EMsf331d8/sso/saml",
        "https://appleid.apple.com/sign-in",
        "https://github.com/login",
        "https://www.facebook.com/login/device-based/regular/login/",
        "https://id.atlassian.com/login",
        "https://sso.example.org/realms/main/protocol/openid-connect/auth",
        "https://sso.example.org/adfs/ls/",
        "https://sso.example.org/cas/login",
        "https://sso.example.org/idp/profile/SAML2/Redirect/SSO",
        "https://forum.example.org/index.php?action=login2",
        "https://forum.example.org/ucp.php?mode=login",
        "https://forum.example.org/member.php?do=login",
        "https://site.example.org/index.php?option=com_users&view=login",
        "https://shop.example.org/index.php?controller=authentication",
        "https://shop.example.org/index.php?route=account/login",
        "https://crm.example.org/index.php?module=Users&action=Login",
        "https://app.example.org/index.php?p=user/login&type=b2b",
        "https://app.example.org/?page=UserLogin&step=1&tab=2fa",
        "https://app.example.org/?page=1024&section=personalbanking",
        "https://app.example.org/?view=forgotpassword&a=sign-in",
        "https://app.example.org/?login",
        "https://medium.com/@someone/a-post-from-2024-12-24",
    ];

    #[test]
    fn real_sign_in_pages_are_kept() {
        for page in REAL_PAGES {
            assert_eq!(n(page).as_deref(), Some(*page));
            assert_eq!(open_url("a.com", Some(page)).as_deref(), Some(*page));
        }
    }

    #[test]
    fn tokens_are_not_stored() {
        for (given, kept) in [
            // Parameters of the path.
            ("/x;jsessionid=1A2B?a=b", "/x?a=b"),
            ("/a;v=1/b;jsessionid=1A2B.node1/", "/a/b/"),
            ("/x%3Bjsessionid=1A2B", "/x"),
            ("/x%3bjsessionid=1A2B/y", "/x/y"),
            ("/;jsessionid=1A2B", "/"),
            // ASP.NET keeps a session in a folder of its own.
            (
                "/app/(S(4kq2j5vqszqytt45ivxsrn45))/login.aspx",
                "/app/login.aspx",
            ),
            (
                "/(X(1)S(4kq2j5vqszqytt45ivxsrn45)F(ab12))/login.aspx",
                "/login.aspx",
            ),
            // A long random part of the path, and what is after it.
            ("/reset/9f8e7d6c5b4a39281706f5e4d3c2b1a0", "/reset/"),
            (
                "/reset/9f8e7d6c5b4a39281706f5e4d3c2b1a0/new?a=b",
                "/reset/?a=b",
            ),
            (
                "/magic/eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.dozjgNryP4J3jVmNHl0w5N",
                "/magic/",
            ),
            ("/l/Zm9v-YmFyMTIz_NDU2Nzg5-MGFiY2Rl", "/l/"),
            ("/l/1234567890123456789012", "/l/"),
            ("/l/a1b2c3d4%2Bg5h6i7j8%2Fk9l0m1", "/l/"),
            // A page key with what may be a token.
            ("/i?flow=9f8e7d6c5b4a39281706f5e4d3c2b1a0", "/i"),
            ("/i?p=X7K2M9QA&action=login", "/i?action=login"),
            ("/i?a=dGhpcyBpcyBh&m=123456", "/i"),
            ("/i?flow=550e8400-e29b-41d4-a716-446655440000", "/i"),
            ("/i?step=XK4F-9QRT-M2PL", "/i"),
            ("/i?type=qwjzkxvbnmrt&view=", "/i"),
        ] {
            let kept = format!("https://example.com{kept}");
            let kept = Some(kept).filter(|k| k != "https://example.com/");
            let given = format!("https://example.com{given}");
            assert_eq!(n(&given), kept, "{given}");
            let locked = Entry {
                host: "example.com".into(),
                login_url: Some(given.clone()),
                ..Default::default()
            };
            assert_eq!(of_proposal(&locked), kept, "{given}");
            if let Some(k) = kept {
                assert_eq!(n(&k).as_deref(), Some(k.as_str()));
            }
        }
    }

    #[test]
    fn what_a_released_version_stored_still_opens_the_same_page() {
        for old in [
            "https://example.com/x;jsessionid=1?a=b",
            "https://example.com/i?flow=9f8e7d6c5b4a39281706f5e4d3c2b1a0",
            "https://example.com/app/9f8e7d6c5b4a39281706f5e4d3c2b1a0/login",
            "https://example.com/(S(4kq2j5vqszqytt45ivxsrn45))/login.aspx",
        ] {
            assert_eq!(open_url("example.com", Some(old)).as_deref(), Some(old));
        }
    }

    /// Random tokens of the usual kinds, as a page key's value and as a
    /// part of the path: how many are kept. The rules go by looks, so this
    /// holds what they miss to a bound.
    #[test]
    fn random_tokens_are_seldom_kept() {
        const RUNS: usize = 10_000;
        const ALL: &[u8] = b"0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-_";
        let mut state = 1u64;
        let mut below = |n: usize| {
            state = state
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            (state >> 33) as usize % n
        };
        for (kind, set) in [
            ("hex", &ALL[..16]),
            ("base36", &ALL[..36]),
            ("base62", &ALL[..62]),
            ("base64url", ALL),
        ] {
            for len in [16, 22, 32, 43] {
                let (mut query, mut path) = (0, 0);
                for _ in 0..RUNS {
                    let token: String = (0..len).map(|_| set[below(set.len())] as char).collect();
                    let kept = |a: String| n(&a).is_some_and(|k| k.contains(&token));
                    query += kept(format!("https://example.com/?flow={token}")) as usize;
                    path += kept(format!("https://example.com/l/{token}")) as usize;
                }
                println!("{kind} {len}: {query} in the query, {path} in the path, of {RUNS}");
                assert!(
                    query <= if len == 16 { 50 } else { 5 },
                    "{kind} {len}: {query}"
                );
                if len >= 22 {
                    assert!(
                        path <= if len == 22 { 100 } else { 5 },
                        "{kind} {len}: {path}"
                    );
                }
            }
        }
    }

    #[test]
    fn credentials_and_tricks_never_reach_the_vault_or_the_browser() {
        // What is before the last "@" of the authority is dropped, and the
        // host is the one a browser would go to.
        for (given, kept) in [
            ("https://user:pass@a.example/x", "https://a.example/x"),
            ("https://user:p%40ss@a.example/x", "https://a.example/x"),
            ("https://user:p@ss@a.example/x", "https://a.example/x"),
            (
                "https://user%3Apass@a.example:81/x",
                "https://a.example:81/x",
            ),
            (
                "https://good.example@evil.example/x",
                "https://evil.example/x",
            ),
            (
                "https://good.example:443@evil.example/x",
                "https://evil.example/x",
            ),
            ("https://@a.example/x", "https://a.example/x"),
            ("https://jo:pw@[::1]/x", "https://[::1]/x"),
        ] {
            assert_eq!(n(given).as_deref(), Some(kept));
            assert_eq!(open_url("a.com", Some(given)).as_deref(), Some(kept));
        }
        let mut bad: Vec<String> = [
            // Not an "@" to a browser, so not a host.
            "https://good.example%40evil.example/x",
            "https://good.example\\@evil.example/x",
            "https://good.example/\\@evil.example/x",
            "https:\\\\evil.example/x",
            "https://good.example\u{ff20}evil.example/x",
            "https://good.example\u{2044}@evil.example/x",
            "https://good.example%2Fx@/x",
            "https://jo:pw@/x",
        ]
        .map(String::from)
        .to_vec();
        // Browsers drop a tab or a line break inside an address, and some
        // readers stop at a NUL.
        for c in (0..=0x20u8)
            .chain([0x7f])
            .map(char::from)
            .chain(['\u{85}', '\u{a0}', '\u{202e}'])
        {
            bad.push(format!("https://good.example{c}.evil.example/x"));
            bad.push(format!("ht{c}tps://evil.example/x"));
            bad.push(format!("https://evil.example/x{c}y"));
            bad.push(format!("https://jo:p{c}w@evil.example/x"));
        }
        for bad in bad {
            assert_eq!(n(&bad), None, "{bad:?}");
            assert_eq!(
                open_url("a.com", Some(&bad)).as_deref(),
                Some("https://a.com/"),
                "{bad:?}"
            );
        }
    }
}
