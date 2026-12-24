//! Plain-text export of logins, as a CSV other password managers import.
//!
//! Columns: `Title,URL,Username,Password,Notes,OTPAuth`, the layout Apple
//! Passwords and Safari export, which Chrome, Firefox, 1Password and
//! Bitwarden read by column name. Every field with text in it is quoted as
//! RFC 4180 says, quotes doubled; lines end in CRLF. Nothing is encrypted:
//! the file holds every password.
//!
//! Text is never changed to protect a spreadsheet. A password may start with
//! `=`, `+`, `-` or `@`, and the usual defence (a `'` or a tab before it)
//! would import as a wrong password, so other password managers do not use
//! it either. Quotes keep the text whole for every importer, and let a
//! spreadsheet that offers it read quoted fields as text, but Excel still
//! runs a quoted formula: the file is for a password manager, and the apps
//! should say not to open it in a spreadsheet.

use crate::totp::{Algorithm, Totp};
use crate::vault::Entry;

/// The header row.
const HEADER: [&str; 6] = ["Title", "URL", "Username", "Password", "Notes", "OTPAuth"];

/// True for what the export calls a login: not a file, not deleted, with
/// a site, a password or a one-time code. A note alone is left out.
fn is_login(e: &Entry) -> bool {
    // Not an item (a card, a key, ...) and not a passkey alone: a CSV cannot carry either.
    let passkey_only = e.passkey.is_some() && e.password.is_empty() && e.totp.is_none();
    !e.deleted
        && e.file.is_none()
        && e.item.is_none()
        && !passkey_only
        && (!e.host.is_empty() || !e.password.is_empty() || e.totp.is_some())
}

/// One field, quoted whenever it has text: what needs quotes differs from
/// reader to reader (separators, spaces of any kind at the ends, control
/// characters, signs a spreadsheet takes for a formula), and quoting all of
/// them is right for each.
fn field(out: &mut String, s: &str) {
    if s.is_empty() {
        return;
    }
    out.push('"');
    out.push_str(&s.replace('"', "\"\""));
    out.push('"');
}

fn percent(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"-._~".contains(&b) {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// The `otpauth://totp/` URI for a one-time code, as an authenticator app
/// or another password manager reads it back.
fn otpauth_uri(t: &Totp) -> String {
    let secret: String = t
        .secret
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '=')
        .collect::<String>()
        .to_ascii_uppercase();
    let label = if t.issuer.is_empty() {
        percent(&t.account)
    } else {
        format!("{}:{}", percent(&t.issuer), percent(&t.account))
    };
    let algorithm = match t.algorithm {
        Algorithm::Sha1 => "SHA1",
        Algorithm::Sha256 => "SHA256",
        Algorithm::Sha512 => "SHA512",
    };
    let mut uri = format!("otpauth://totp/{label}?secret={}", percent(&secret));
    if !t.issuer.is_empty() {
        uri.push_str(&format!("&issuer={}", percent(&t.issuer)));
    }
    uri.push_str(&format!(
        "&algorithm={algorithm}&digits={}&period={}",
        t.digits, t.period
    ));
    uri
}

/// Every login in `entries` as CSV text, header first, in the order given.
pub fn logins_csv(entries: &[Entry]) -> String {
    let mut out = String::new();
    out.push_str(&HEADER.join(","));
    out.push_str("\r\n");
    for e in entries.iter().filter(|e| is_login(e)) {
        // The login page when the login has one, otherwise the site.
        let url = match crate::login_page::open_url("", e.login_url.as_deref()) {
            Some(page) => page,
            None if e.host.is_empty() => String::new(),
            None => format!("https://{}", e.host),
        };
        let otp = e.totp.as_ref().map(otpauth_uri).unwrap_or_default();
        for (i, f) in [&e.host, &url, &e.username, &e.password, &e.notes, &otp]
            .into_iter()
            .enumerate()
        {
            if i > 0 {
                out.push(',');
            }
            field(&mut out, f);
        }
        out.push_str("\r\n");
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::totp::parse_otpauth;

    /// RFC 4180, as the apps' importers read it.
    fn parse(text: &str) -> Vec<Vec<String>> {
        let mut rows = Vec::new();
        let mut row = Vec::new();
        let mut field = String::new();
        let mut quoted = false;
        let mut chars = text.chars().peekable();
        while let Some(c) = chars.next() {
            if quoted {
                if c == '"' {
                    if chars.peek() == Some(&'"') {
                        field.push('"');
                        chars.next();
                    } else {
                        quoted = false;
                    }
                } else {
                    field.push(c);
                }
                continue;
            }
            match c {
                '"' => quoted = true,
                ',' => row.push(std::mem::take(&mut field)),
                '\r' => {}
                '\n' => {
                    row.push(std::mem::take(&mut field));
                    rows.push(std::mem::take(&mut row));
                }
                c => field.push(c),
            }
        }
        rows
    }

    fn login(host: &str, user: &str, pw: &str, notes: &str) -> Entry {
        Entry {
            id: "x".into(),
            host: host.into(),
            username: user.into(),
            password: pw.into(),
            notes: notes.into(),
            quick: true,
            created_at: 1,
            updated_at: 1,
            ..Entry::default()
        }
    }

    #[test]
    fn awkward_fields_round_trip() {
        let mut a = login(
            "example.com",
            "a,b",
            "p\"w,\"x\" y",
            "line 1\nline 2, \"quoted\"\r\nend",
        );
        a.totp =
            Some(Totp::from_secret("JBSW Y3DP EHPK 3PXP", "Ex ample & Co", "me@x.com").unwrap());
        let b = login("", "", " leading and trailing ", "");
        let note = login("", "", "", "just a note");
        let mut gone = login("gone.com", "u", "p", "");
        gone.deleted = true;
        let csv = logins_csv(&[a.clone(), b.clone(), note, gone]);
        let rows = parse(&csv);
        assert_eq!(
            rows.len(),
            3,
            "header and two logins: the note and the deleted one are left out"
        );
        assert_eq!(rows[0], HEADER.map(String::from).to_vec());
        assert_eq!(rows[1][0], "example.com");
        assert_eq!(rows[1][1], "https://example.com");
        assert_eq!(rows[1][2], a.username);
        assert_eq!(rows[1][3], a.password);
        assert_eq!(rows[1][4], a.notes);
        let t = parse_otpauth(&rows[1][5]).unwrap();
        assert_eq!(
            (t.issuer.as_str(), t.account.as_str()),
            ("Ex ample & Co", "me@x.com")
        );
        assert_eq!(
            t.code_at(59).unwrap(),
            a.totp.as_ref().unwrap().code_at(59).unwrap()
        );
        assert_eq!(rows[2][3], b.password);
        assert!(csv.ends_with("\r\n"));
    }

    #[test]
    fn the_url_column_is_the_login_page_when_there_is_one() {
        let mut a = login("example.com", "u", "p", "");
        a.login_url = Some("https://accounts.example.com/signin".into());
        let b = login("plain.com", "u", "p", "");
        let rows = parse(&logins_csv(&[a, b]));
        assert_eq!(
            (rows[1][0].as_str(), rows[1][1].as_str()),
            ("example.com", "https://accounts.example.com/signin")
        );
        assert_eq!(
            (rows[2][0].as_str(), rows[2][1].as_str()),
            ("plain.com", "https://plain.com")
        );
    }

    #[test]
    fn files_are_not_logins() {
        let mut f = login("", "", "", "");
        f.file = Some(crate::blob::FileRef {
            label: "passport".into(),
            name: "p.pdf".into(),
            size: 1,
            blob: "0".repeat(64),
            key: "0".repeat(64),
            ..Default::default()
        });
        assert!(!is_login(&f));
        assert_eq!(
            logins_csv(&[f]),
            "Title,URL,Username,Password,Notes,OTPAuth\r\n"
        );
    }

    /// A login whose username, password and notes are all `s`.
    fn of(s: &str) -> Entry {
        login("a.com", s, s, s)
    }

    #[test]
    fn every_field_with_text_is_quoted_and_none_is_changed() {
        for s in [
            "=1+1",
            "+1",
            "-1",
            "@SUM(A1)",
            "\u{ff1d}1",
            "=1,\"x\"",
            "\ttab",
            "tab\t",
            "\rcr",
            "\nlf",
            "\u{a0}nbsp\u{a0}",
            "\u{3000}wide",
            "\u{85}nel",
            " space ",
            "\u{1b}[31m",
            "\u{7f}",
            "\u{1}",
            "\u{2028}",
            "\u{feff}bom",
            "'x",
            "plain",
            "\"",
        ] {
            let csv = logins_csv(&[of(s)]);
            let quoted = format!("\"{}\"", s.replace('"', "\"\""));
            assert!(
                csv.contains(&format!(",{quoted},{quoted},{quoted},")),
                "{s:?}"
            );
            assert_eq!(parse(&csv)[1][2..5], [s, s, s], "{s:?}");
        }
        // An empty field stays empty.
        assert!(logins_csv(&[login("a.com", "", "p", "")]).ends_with(",,\"p\",,\r\n"));
    }
}
