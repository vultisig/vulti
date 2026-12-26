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
use zeroize::Zeroizing;

/// The header row.
const HEADER: [&str; 6] = ["Title", "URL", "Username", "Password", "Notes", "OTPAuth"];

/// What the export makes: the file's text, and what it could not carry, for
/// the app to say beside it.
pub struct LoginsCsv {
    /// The CSV. It holds every password, and is wiped when dropped; a copy
    /// made of it is the caller's to wipe.
    pub text: Zeroizing<String>,
    /// The logins in it.
    pub logins: usize,
    /// One-time codes left out because they make no code on their own (see
    /// [`works_alone`]). Their logins are in the text without a code, or not
    /// at all when there is nothing else in them.
    pub codes_left_out: usize,
    /// Passkeys left out: a CSV cannot carry one. A login with a password or
    /// a code beside its passkey is in the text without the passkey.
    pub passkeys_left_out: usize,
    /// Logins with a NUL in a field, each written as U+FFFD: a password
    /// with one is not the login's password any more.
    pub nul_replaced: usize,
}

/// Never the text.
impl core::fmt::Debug for LoginsCsv {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("LoginsCsv")
            .field("text", &"<redacted>")
            .field("logins", &self.logins)
            .field("codes_left_out", &self.codes_left_out)
            .field("passkeys_left_out", &self.passkeys_left_out)
            .field("nul_replaced", &self.nul_replaced)
            .finish()
    }
}

/// The text as it is written. A `String` that grows leaves its old block, with
/// every password so far, to whoever gets that memory next; this one wipes
/// it. Everything secret is written straight into it, with no copy between.
#[derive(Default)]
pub(crate) struct Text(Zeroizing<String>);

impl Text {
    pub(crate) fn with_capacity(n: usize) -> Self {
        Self(Zeroizing::new(String::with_capacity(n)))
    }

    /// To go on with `s`.
    pub(crate) fn of(s: String) -> Self {
        Self(Zeroizing::new(s))
    }

    /// The text, for its next owner to wipe.
    pub(crate) fn take(mut self) -> String {
        std::mem::take(&mut *self.0)
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.0
    }

    pub(crate) fn push_str(&mut self, s: &str) {
        let need = self.0.len() + s.len();
        if need > self.0.capacity() {
            let mut grown = Zeroizing::new(String::with_capacity(need.max(2 * self.0.capacity())));
            grown.push_str(&self.0);
            // The old one is wiped as it is dropped here.
            self.0 = grown;
        }
        self.0.push_str(s);
    }

    pub(crate) fn push(&mut self, c: char) {
        self.push_str(c.encode_utf8(&mut [0; 4]));
    }
}

/// A character of a setup key as people paste it that is not part of the key.
fn is_filler(c: char) -> bool {
    c.is_whitespace() || c == '='
}

/// Whether another app makes this code from its URI alone. Not one device's
/// piece of a secret (it would make wrong codes), not a fixed value (a card's
/// CVV: not time-based), and not a secret that is no base32 key, as the empty
/// one that says a shared login's owner has the code.
fn works_alone(t: &Totp) -> bool {
    let mut n = 0;
    for c in t.secret.chars().filter(|c| !is_filler(*c)) {
        if !matches!(c, 'A'..='Z' | 'a'..='z' | '2'..='7') {
            return false;
        }
        n += 1;
    }
    // Two characters hold the first byte.
    t.piece == 0 && !t.fixed && n >= 2
}

/// The entry's one-time code, if it can be exported.
fn code(e: &Entry) -> Option<&Totp> {
    e.totp.as_ref().filter(|t| works_alone(t))
}

/// True for what the export calls a login: not a file, not deleted, with
/// a site, a username, a password, notes or a one-time code: the import takes
/// a row with any of them, so what it made can leave again. A retired login
/// is one: retiring deletes nothing (SPEC.md 6.28), and who leaves with this
/// file must not lose the old accounts without a word.
fn is_login(e: &Entry) -> bool {
    // Not an item (a card, a key, ...) and not a passkey alone: a CSV cannot carry either.
    let passkey_only = e.passkey.is_some() && e.password.is_empty() && code(e).is_none();
    !e.deleted
        && e.file.is_none()
        && e.item.is_none()
        && !passkey_only
        // It has only notes too, and they are not the user's.
        && !crate::merge::is_app_record(&e.id)
        && (code(e).is_some()
            || [&e.host, &e.username, &e.password, &e.notes]
                .iter()
                .any(|s| !s.is_empty()))
}

/// One field, quoted whenever it has text: what needs quotes differs from
/// reader to reader (separators, spaces of any kind at the ends, control
/// characters, signs a spreadsheet takes for a formula), and quoting all of
/// them is right for each.
///
/// Control characters are kept, except NUL: many readers end the text there
/// or refuse the whole file, and every login after it would be lost. It is
/// written as U+FFFD, so the place shows. No site takes a NUL in a password;
/// one can only come from a damaged import.
fn field(out: &mut Text, s: &str) {
    if s.is_empty() {
        return;
    }
    out.push('"');
    quoted(out, s);
    out.push('"');
}

/// Text inside a quoted field.
fn quoted(out: &mut Text, s: &str) {
    for piece in s.split_inclusive(['"', '\0']) {
        match piece.strip_suffix('\0') {
            Some(before) => {
                out.push_str(before);
                out.push('\u{fffd}');
            }
            None => {
                out.push_str(piece);
                if piece.ends_with('"') {
                    out.push('"');
                }
            }
        }
    }
}

fn percent(out: &mut Text, s: &str) {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"-._~".contains(&b) {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX[usize::from(b >> 4)] as char);
            out.push(HEX[usize::from(b & 15)] as char);
        }
    }
}

/// The `otpauth://totp/` URI for a one-time code, as an authenticator app
/// or another password manager reads it back. Digits and period as
/// [`Totp::code_at`] uses them (6 to 8, and 30 for 0), so the other app makes
/// the same codes from a record with odd ones.
fn otpauth_uri(out: &mut Text, t: &Totp) {
    out.push_str("otpauth://totp/");
    // The label is "issuer:account", and readers split it at the first colon
    // after undoing the percent signs. So a colon in the issuer is a space
    // here (the `issuer` parameter has it as it is, and wins), and an account
    // with a colon and no issuer follows an empty one.
    for (i, part) in t.issuer.split(':').enumerate() {
        if i > 0 {
            out.push_str("%20");
        }
        percent(out, part);
    }
    if !t.issuer.is_empty() || t.account.contains(':') {
        out.push(':');
    }
    percent(out, &t.account);
    out.push_str("?secret=");
    for c in t.secret.chars().filter(|c| !is_filler(*c)) {
        out.push(c.to_ascii_uppercase());
    }
    if !t.issuer.is_empty() {
        out.push_str("&issuer=");
        percent(out, &t.issuer);
    }
    let algorithm = match t.algorithm {
        Algorithm::Sha1 => "SHA1",
        Algorithm::Sha256 => "SHA256",
        Algorithm::Sha512 => "SHA512",
    };
    let digits = t.digits.clamp(6, 8);
    let period = if t.period == 0 { 30 } else { t.period };
    out.push_str(&format!(
        "&algorithm={algorithm}&digits={digits}&period={period}"
    ));
}

/// Every login in `entries` as CSV text, header first, in the order given.
/// The caller wipes it, and every copy made of it. [`export_logins`] also
/// says what was left out.
pub fn logins_csv(entries: &[Entry]) -> String {
    std::mem::take(&mut *export_logins(entries).text)
}

/// [`logins_csv`] with what the CSV could not carry.
pub fn export_logins(entries: &[Entry]) -> LoginsCsv {
    let mut logins = 0;
    let mut nul_replaced = 0;
    let (mut codes_left_out, mut passkeys_left_out) = (0, 0);
    for e in entries {
        if !e.deleted && e.file.is_none() && e.item.is_none() {
            codes_left_out += usize::from(e.totp.is_some() && code(e).is_none());
            passkeys_left_out += usize::from(e.passkey.is_some());
        }
    }
    let mut out = Text::with_capacity(0);
    out.push_str(&HEADER.join(","));
    out.push_str("\r\n");
    for e in entries.iter().filter(|e| is_login(e)) {
        field(&mut out, &e.host);
        out.push(',');
        // The login page when the login has one, otherwise the site.
        match crate::login_page::open_url("", e.login_url.as_deref()) {
            Some(page) => field(&mut out, &Zeroizing::new(page)),
            None if e.host.is_empty() => {}
            None => {
                out.push_str("\"https://");
                quoted(&mut out, &e.host);
                out.push('"');
            }
        }
        for f in [&e.username, &e.password, &e.notes] {
            out.push(',');
            field(&mut out, f);
        }
        out.push(',');
        if let Some(t) = code(e) {
            // Nothing in a URI needs doubling.
            out.push('"');
            otpauth_uri(&mut out, t);
            out.push('"');
        }
        out.push_str("\r\n");
        logins += 1;
        let nul = [&e.host, &e.username, &e.password, &e.notes]
            .iter()
            .any(|s| s.contains('\0'));
        nul_replaced += usize::from(nul);
    }
    LoginsCsv {
        text: out.0,
        logins,
        codes_left_out,
        passkeys_left_out,
        nul_replaced,
    }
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
        let user = login("", "just a username", "", "");
        let mut gone = login("gone.com", "u", "p", "");
        gone.deleted = true;
        let csv = logins_csv(&[a.clone(), b.clone(), note, user, gone]);
        let rows = parse(&csv);
        assert_eq!(
            rows.len(),
            5,
            "header and four logins: the deleted one is left out"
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
        assert_eq!(rows[3], ["", "", "", "", "just a note", ""]);
        assert_eq!(rows[4], ["", "", "just a username", "", "", ""]);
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

    fn uri_of(t: &Totp) -> String {
        let mut out = Text::with_capacity(0);
        otpauth_uri(&mut out, t);
        out.0.to_string()
    }

    /// A code with everything a stored one can hold.
    fn coded(secret: &str) -> Totp {
        Totp {
            secret: secret.into(),
            ..Totp::from_secret("JBSWY3DPEHPK3PXP", "Acme", "me").unwrap()
        }
    }

    #[test]
    fn only_a_code_that_works_on_its_own_is_exported() {
        let with = |t: Totp| Entry {
            totp: Some(t),
            ..login("a.com", "u", "p", "")
        };
        let mut piece = coded("JBSWY3DPEHPK3PXP");
        piece.piece = 2;
        let fixed = Totp::fixed_value("123").unwrap();
        // A co-owner's marker, one device's piece, a card's CVV, no setup key.
        for t in [
            Totp::owner_marker(),
            piece,
            fixed,
            coded("not a key!"),
            coded("A"),
            coded("\u{e9}A"),
        ] {
            let e = with(t);
            let rows = parse(&logins_csv(std::slice::from_ref(&e)));
            assert_eq!(rows[1][..4], ["a.com", "https://a.com", "u", "p"]);
            assert_eq!(rows[1][5], "", "{:?}", e.totp);
        }
        let rows = parse(&logins_csv(&[with(coded(" jbsw\u{a0}y3dp= "))]));
        assert!(rows[1][5].contains("?secret=JBSWY3DP&"));
        // Without it, what else the login has is written; one with nothing else is not.
        let alone = |user: &str, notes: &str| Entry {
            totp: Some(Totp::owner_marker()),
            ..login("", user, "", notes)
        };
        let rows = parse(&logins_csv(&[alone("u", "n"), alone("", "")]));
        assert_eq!(rows[1..], [["", "", "u", "", "n", ""]]);
    }

    #[test]
    fn the_export_says_how_many_codes_it_left_out() {
        let with = |host: &str, t: Totp| Entry {
            totp: Some(t),
            ..login(host, "u", "", "")
        };
        let mut gone = with("a.com", Totp::owner_marker());
        gone.deleted = true;
        let x = export_logins(&[
            with("a.com", coded("JBSWY3DP")),
            with("b.com", Totp::owner_marker()),
            with("", Totp::owner_marker()),
            gone,
            login("c.com", "u", "secret-pw", ""),
        ]);
        assert_eq!((x.logins, x.codes_left_out), (4, 2));
        let shown = format!("{x:?}");
        assert!(shown.contains("redacted") && !shown.contains("secret-pw"));
    }

    #[test]
    fn works_alone_is_what_makes_a_code() {
        for s in [
            "",
            "=",
            " ",
            "A",
            "AB",
            "a b",
            "A=B",
            "ABC1",
            "ABC8",
            "AB\u{e9}",
            "\u{17f}A",
            "AB\0",
            "A\u{2003}B=",
            "JBSWY3DPEHPK3PXP",
            "jbsw y3dp",
        ] {
            assert_eq!(works_alone(&coded(s)), coded(s).code_at(0).is_ok(), "{s:?}");
        }
    }

    #[test]
    fn a_nul_never_reaches_the_file() {
        let csv = logins_csv(&[
            login("a\0.com", "\0", "p\0w", "n\0\0"),
            login("b.com", "u", "p", ""),
        ]);
        assert!(!csv.contains('\0'));
        let rows = parse(&csv);
        assert_eq!(
            rows[1][..5],
            [
                "a\u{fffd}.com",
                "https://a\u{fffd}.com",
                "\u{fffd}",
                "p\u{fffd}w",
                "n\u{fffd}\u{fffd}"
            ]
        );
        // Every other control character is kept.
        for c in (1..=0x1f).chain(0x7f..=0x9f).filter_map(char::from_u32) {
            assert_eq!(
                parse(&logins_csv(&[login("a.com", "u", &c.to_string(), "")]))[1][3],
                c.to_string()
            );
        }
    }

    #[test]
    fn a_code_is_exported_as_vulti_makes_it() {
        for (digits, period) in [(6, 30), (8, 60), (0, 0), (5, 1), (9, 30), (255, u32::MAX)] {
            let t = Totp {
                digits,
                period,
                ..coded("JBSWY3DPEHPK3PXP")
            };
            let uri = uri_of(&t);
            assert!(
                !uri.contains("period=0") && !uri.contains("digits=255"),
                "{uri}"
            );
            let digits: u8 = uri.split("&digits=").nth(1).unwrap()[..1].parse().unwrap();
            assert!(
                (6..=8).contains(&digits) && !uri.contains("&digits=25"),
                "{uri}"
            );
            let back = parse_otpauth(&uri).unwrap();
            assert_eq!(
                back.code_at(1_234_567_890).unwrap(),
                t.code_at(1_234_567_890).unwrap()
            );
        }
    }

    #[test]
    fn every_issuer_and_account_reads_back() {
        let names = [
            "",
            "Acme",
            "a:b",
            ":",
            "::",
            ":a",
            "a:",
            "Ex ample & Co",
            "me@x.com",
            "100%",
            "%3A",
            "a%3Ab",
            "?&=#/",
            "\u{e9}\u{4e2d}\u{1f511}",
            "a\"b,c",
            "a b",
            "https://x.com:8443/y",
            "a\0b",
            "\u{fffd}",
        ];
        for issuer in names {
            for account in names {
                let t = Totp {
                    issuer: issuer.into(),
                    account: account.into(),
                    ..coded("JBSWY3DPEHPK3PXP")
                };
                let back = parse_otpauth(&uri_of(&t)).unwrap();
                assert_eq!(
                    (back.issuer.as_str(), back.account.as_str()),
                    (issuer, account)
                );
            }
        }
    }

    #[test]
    fn the_export_says_how_many_passkeys_it_left_out() {
        let passkey =
            crate::passkey::Passkey::create("a.com", b"u", "u", "", 1, &mut crate::rng::OsRng)
                .unwrap();
        let with = |pw: &str| Entry {
            passkey: Some(passkey.clone()),
            ..login("a.com", "u", pw, "")
        };
        let mut gone = with("p");
        gone.deleted = true;
        let x = export_logins(&[with("p"), with(""), gone, login("b.com", "u", "p", "")]);
        assert_eq!((x.logins, x.passkeys_left_out), (2, 2));
        // A passkey alone stays out with a username and notes too: the row would pass for a login.
        let mut alone = with("");
        (alone.host, alone.notes) = (String::new(), "n".into());
        let x = export_logins(&[alone]);
        assert_eq!((x.logins, x.passkeys_left_out), (0, 1));
    }

    #[test]
    fn a_typed_item_is_not_exported() {
        let mut item = login("", "", "", "a secure note's text");
        item.item = Some(crate::item::Item::default());
        assert_eq!(parse(&logins_csv(&[item])).len(), 1);
    }

    #[test]
    fn a_record_the_app_keeps_for_itself_is_not_exported() {
        // One of a kind this version does not know reaches the export.
        let mut record = login("", "", "", "{\"new\":1}");
        record.id = "vulti-newer-1".into();
        assert_eq!(parse(&logins_csv(&[record])).len(), 1);
    }

    #[test]
    fn a_retired_login_is_exported() {
        let mut old = login("old.com", "u", "p", "");
        old.retired_at = 5;
        assert_eq!(parse(&logins_csv(&[old]))[1][0], "old.com");
    }
}
