//! A login's optional login page: the true sign-in address, kept beside
//! the site ([`crate::vault::Entry::login_url`]).
//!
//! Only what the user gives is ever stored: typed, shared from a browser,
//! a CSV row's URL, or the address a browser hands over with a save. It is
//! cut down to scheme, host and path before it is stored, so no query,
//! fragment or credentials in the address reach the vault.

use crate::health::change_password_url;
use crate::quick::normalize_host;
use crate::vault::Entry;

/// Longest address looked at.
const MAX_LEN: usize = 2048;

struct Parts {
    https: bool,
    /// Lowercase, without a port.
    host: String,
    /// Only a port that is not the scheme's own.
    port: Option<u16>,
    /// Starts with `/`.
    path: String,
}

fn parse(address: &str) -> Option<Parts> {
    let s = address.trim();
    // Printable ASCII only, as browsers hand addresses over (punycode,
    // percent-encoding). A backslash is read as a slash by browsers.
    if s.is_empty()
        || s.len() > MAX_LEN
        || !s.bytes().all(|b| b.is_ascii_graphic())
        || s.contains('\\')
    {
        return None;
    }
    let end = s.find(['/', '?', '#']).unwrap_or(s.len());
    let (https, rest, typed_bare) = match s.find("://").filter(|i| *i < end) {
        Some(i) => match s[..i].to_ascii_lowercase().as_str() {
            "https" => (true, &s[i + 3..], false),
            "http" => (false, &s[i + 3..], false),
            _ => return None,
        },
        // Typed without a scheme ("accounts.example.com/signin"): https.
        None => (true, s, true),
    };
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let (authority, after) = rest.split_at(end);
    // Credentials in the address are dropped.
    let hostport = authority.rsplit('@').next()?;
    let (host, port) = if hostport.starts_with('[') {
        let close = hostport.find(']')?;
        (&hostport[..=close], &hostport[close + 1..])
    } else {
        match hostport.rfind(':') {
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
    normalize_host(&host).ok()?;
    // Without a scheme, "tel:123" or "mailto:x" must not read as a host.
    if typed_bare && !host.contains('.') && !host.starts_with('[') {
        return None;
    }
    let path = &after[..after.find(['?', '#']).unwrap_or(after.len())];
    if path.contains(['"', '<', '>', '^', '`', '{', '|', '}']) {
        return None;
    }
    let path = if path.is_empty() {
        "/".to_owned()
    } else {
        path.to_owned()
    };
    let port = port.filter(|p| *p != if https { 443 } else { 80 });
    Some(Parts {
        https,
        host,
        port,
        path,
    })
}

impl Parts {
    fn text(&self) -> String {
        let scheme = if self.https { "https" } else { "http" };
        match self.port {
            Some(p) => format!("{scheme}://{}:{p}{}", self.host, self.path),
            None => format!("{scheme}://{}{}", self.host, self.path),
        }
    }
}

/// The login page to store for an address the user gave, for a login whose
/// site is `site`. Keeps scheme, host (with a port that is not the scheme's
/// own) and path. The query, the fragment and any credentials are dropped.
/// Only `https` and `http` are taken; a typed address without a scheme is
/// read as `https`. `None` for anything else, and for `https://<site>/`
/// alone, which says nothing the site does not.
pub fn normalize_login_url(address: &str, site: &str) -> Option<String> {
    let p = parse(address)?;
    let site = site.trim().trim_end_matches('.').to_ascii_lowercase();
    if p.https && p.port.is_none() && p.path == "/" && p.host == site {
        return None;
    }
    Some(p.text())
}

/// What "Open site" and "Change password on site" open: the login page if
/// the login has one, otherwise `https://<host>/`. `None` without either.
pub fn open_url(host: &str, login_url: Option<&str>) -> Option<String> {
    login_url
        .and_then(parse)
        .map(|p| p.text())
        .or_else(|| change_password_url(host))
}

/// The login page a locked save may bring into the vault with a new login:
/// its own, normalised again, and only when it is on the login's own site
/// (the same registrable domain). A single locked device can so never point
/// a login at another site.
pub(crate) fn of_proposal(entry: &Entry) -> Option<String> {
    let p = parse(entry.login_url.as_deref()?)?;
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
}
