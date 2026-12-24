//! Importing one-time codes from authenticator apps: Google Authenticator
//! transfer codes, Aegis and 2FAS exports, otpauth:// text files, and where
//! each code lands in the vault.

mod common;

use vulti_core::code_import::{parse_export, parse_migration, plan, Codes, Placement, SkipReason};
use vulti_core::totp::{Algorithm, Totp};
use vulti_core::vault::Entry;
use vulti_core::Error;

fn fixture(name: &str) -> Vec<u8> {
    let path = format!("{}/tests/fixtures/codes/{name}", env!("CARGO_MANIFEST_DIR"));
    std::fs::read(&path).unwrap_or_else(|e| panic!("{path}: {e}"))
}

fn text(name: &str) -> String {
    String::from_utf8(fixture(name)).unwrap()
}

/// The GitHub, Bank and Old VPN codes every export fixture holds.
fn assert_three(c: &Codes, bank_period: u32) {
    assert_eq!(c.codes.len(), 2, "{c:?}");
    let gh = &c.codes[0];
    assert_eq!(
        (gh.issuer.as_str(), gh.account.as_str()),
        ("GitHub", "octo@example.com")
    );
    assert_eq!(gh.secret, "JBSWY3DPEHPK3PXP");
    assert_eq!(
        (gh.digits, gh.period, gh.algorithm),
        (6, 30, Algorithm::Sha1)
    );
    let bank = &c.codes[1];
    assert_eq!(
        (bank.issuer.as_str(), bank.account.as_str()),
        ("Bank", "jo")
    );
    assert_eq!(bank.secret, "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
    assert_eq!(
        (bank.digits, bank.period, bank.algorithm),
        (8, bank_period, Algorithm::Sha256)
    );
    assert_eq!(c.skipped.len(), 1);
    assert_eq!(c.skipped[0].issuer, "Old VPN");
    assert_eq!(c.skipped[0].account, "me");
    assert_eq!(c.skipped[0].reason, SkipReason::Counter);
}

#[test]
fn google_transfer_codes_read_in_batches() {
    let first = parse_migration(&text("google_1_of_2.txt")).unwrap();
    assert_three(&first, 30);
    assert_eq!(
        (first.batch_index, first.batch_size, first.batch_id),
        (0, 2, 4242)
    );
    // The issuer comes from the name when the issuer field is empty.
    assert_eq!(first.codes[1].issuer, "Bank");

    let second = parse_migration(&text("google_2_of_2.txt")).unwrap();
    assert_eq!(
        (second.batch_index, second.batch_size, second.batch_id),
        (1, 2, 4242)
    );
    let c = &second.codes[0];
    // An unspecified type is time-based; SHA-512; a site as the issuer.
    assert_eq!(
        (c.issuer.as_str(), c.account.as_str()),
        ("example.com", "alice@example.com")
    );
    assert_eq!(c.algorithm, Algorithm::Sha512);
    assert_eq!(c.secret, "AAAPX3567PX3567P");
    // The code it makes is the code the secret makes.
    assert!(c.code_at(59).is_ok());
}

#[test]
fn a_google_code_is_also_read_from_a_text_file_or_as_an_export() {
    let c = parse_export(&fixture("google_1_of_2.txt")).unwrap();
    assert_three(&c, 30);
}

#[test]
fn a_damaged_google_code_is_refused() {
    let good = text("google_1_of_2.txt");
    let cut = &good.trim()[..good.trim().len() - 20];
    assert!(matches!(parse_migration(cut), Err(Error::NotCodeExport)));
    assert!(matches!(
        parse_migration("otpauth-migration://offline"),
        Err(Error::NotCodeExport)
    ));
    assert!(matches!(
        parse_migration("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP"),
        Err(Error::NotCodeExport)
    ));
}

#[test]
fn aegis_plain_export() {
    let c = parse_export(&fixture("aegis_plain.json")).unwrap();
    assert_eq!(c.codes.len(), 2);
    assert_eq!(c.codes[1].period, 60);
    // HOTP and Steam are listed, not imported.
    let reasons: Vec<_> = c
        .skipped
        .iter()
        .map(|s| (s.issuer.as_str(), s.reason))
        .collect();
    assert_eq!(
        reasons,
        [
            ("Old VPN", SkipReason::Counter),
            ("Steam", SkipReason::OtherKind)
        ]
    );
}

#[test]
fn two_fas_plain_export() {
    let c = parse_export(&fixture("twofas.2fas")).unwrap();
    // The Bank service has no otp.issuer: its name stands in.
    assert_three(&c, 60);
}

#[test]
fn otpauth_text_file() {
    let c = parse_export(&fixture("otpauth_list.txt")).unwrap();
    assert_three(&c, 60);
}

#[test]
fn encrypted_exports_say_so() {
    for f in ["aegis_encrypted.json", "twofas_encrypted.2fas"] {
        let e = parse_export(&fixture(f)).unwrap_err();
        assert!(matches!(e, Error::EncryptedCodeExport), "{f}: {e:?}");
        assert!(e.to_string().contains("encrypted"));
    }
}

#[test]
fn other_files_are_not_exports() {
    for data in [
        &b"Title,URL,Username,Password\n"[..],
        b"{\"items\":[]}",
        b"",
        &[0xff, 0xfe, 0x00],
    ] {
        assert!(
            matches!(parse_export(data), Err(Error::NotCodeExport)),
            "{data:?}"
        );
    }
}

// --- where codes land -------------------------------------------------------

fn code(issuer: &str, account: &str, secret: &str) -> Totp {
    Totp::from_secret(secret, issuer, account).unwrap()
}

fn with_code(mut e: Entry, t: Totp) -> Entry {
    e.totp = Some(t);
    e
}

#[test]
fn codes_find_their_logins() {
    let entries = vec![
        common::login("gh", "github.com", "octo@example.com", "pw", 1),
        common::login("gh2", "github.com", "other", "pw", 1),
        common::login("bank", "www.bank.co.uk", "jo", "pw", 1),
        common::login("aws1", "aws.amazon.com", "a", "pw", 1),
        common::login("aws2", "signin.aws.amazon.com", "b", "pw", 1),
        with_code(
            common::login("mail", "mail.example.com", "me", "pw", 1),
            code("Mail", "me", "MFRGGZDFMZTWQ2LK"),
        ),
        common::login("solo", "solo.org", "", "pw", 1),
    ];
    let codes = [
        code("GitHub", "OCTO@example.com", "JBSWY3DPEHPK3PXP"), // name + account (any case)
        code("bank.co.uk", "jo", "GEZDGNBVGY3TQOJQ"),           // a site
        code("Amazon", "c", "GEZDGNBVGY3TQOJR"),                // two logins, neither c
        code("Mail", "me", "MFRGGZDFMZTWQ2LK"),                 // already there
        code("Mail", "me", "MFRGGZDFMZTWQ2LL"),                 // the login has another code
        code("Solo", "someone", "MFRGGZDFMZTWQ2LM"),            // the only login has no username
        code("Nowhere", "x", "MFRGGZDFMZTWQ2LN"),               // no login: new
        code("new.example.net", "x", "MFRGGZDFMZTWQ2LO"),       // a site with no login
        code("GitHub", "octo@example.com", "MFRGGZDFMZTWQ2LP"), // a second code for the same login
    ];
    let got = plan(&entries, &codes);
    assert_eq!(
        got,
        [
            Placement::Attach("gh".into()),
            Placement::Attach("bank".into()),
            Placement::Place(vec!["aws1".into(), "aws2".into()]),
            Placement::AlreadyThere("mail".into()),
            Placement::Place(vec!["mail".into()]),
            Placement::Attach("solo".into()),
            Placement::NewLogin(String::new()),
            Placement::NewLogin("example.net".into()),
            Placement::Place(vec!["gh".into(), "gh2".into()]),
        ]
    );
}

#[test]
fn deleted_files_and_items_are_not_logins() {
    let mut gone = common::login("gone", "github.com", "octo", "pw", 1);
    gone.deleted = true;
    let got = plan(&[gone], &[code("GitHub", "octo", "JBSWY3DPEHPK3PXP")]);
    assert_eq!(got, [Placement::NewLogin(String::new())]);
}

#[test]
fn two_fas_schema_2_has_no_token_type_and_an_issuer_in_its_label() {
    let c = parse_export(&fixture("twofas_v2.2fas")).unwrap();
    assert_eq!(c.codes.len(), 1);
    assert_eq!(
        (c.codes[0].issuer.as_str(), c.codes[0].account.as_str()),
        ("GitHub", "octo@example.com")
    );
    // SHA-224 is a 2FAS choice Vulti cannot make codes with.
    assert_eq!(c.skipped.len(), 1);
    assert_eq!(
        (c.skipped[0].account.as_str(), c.skipped[0].reason),
        ("me", SkipReason::Unreadable)
    );
}

#[test]
fn a_transfer_code_whose_plus_signs_became_spaces_still_reads() {
    let good = text("google_2_of_2.txt");
    // A standard-base64 payload with '+' in it, pasted through a form.
    let payload = good
        .trim()
        .trim_start_matches("otpauth-migration://offline?data=");
    let raw = payload
        .replace("%2B", "+")
        .replace("%2F", "/")
        .replace("%3D", "=");
    let spaced = format!("otpauth-migration://offline?data={}", raw.replace('+', " "));
    assert_eq!(
        parse_migration(&spaced).unwrap(),
        parse_migration(&good).unwrap()
    );
}

// --- one code, whatever the format ------------------------------------------

const KEY: &str = "GEZDGNBVGY3TQOJQ";

fn link(uri: &str) -> Codes {
    parse_export(uri.as_bytes()).unwrap()
}

/// What a link with these parameters after its secret gives: its one code,
/// or why it is skipped.
fn read(c: Codes) -> Result<Totp, SkipReason> {
    assert_eq!(c.codes.len() + c.skipped.len(), 1, "{c:?}");
    match c.codes.into_iter().next() {
        Some(t) => Ok(t),
        None => Err(c.skipped[0].reason),
    }
}

fn params(more: &str) -> Result<Totp, SkipReason> {
    read(link(&format!("otpauth://totp/Shop:bob?secret={KEY}{more}")))
}

#[test]
fn a_link_reads_in_any_case_and_its_names_are_trimmed() {
    let plain = params("").unwrap();
    assert_eq!(
        (plain.issuer.as_str(), plain.account.as_str()),
        ("Shop", "bob")
    );
    for uri in [
        "OTPAUTH://TOTP/Shop:bob?SECRET=GEZDGNBVGY3TQOJQ",
        "otpauth://Totp/%20Shop%20:%20bob?secret=GEZDGNBVGY3TQOJQ&issuer=%20Shop%20",
        "otpauth://totp/Other:bob?secret=GEZDGNBVGY3TQOJQ&issuer=Shop",
        "otpauth://totp/Shop:bob?secret=GEZDGNBVGY3TQOJQ&issuer=%20",
    ] {
        assert_eq!(read(link(uri)).unwrap(), plain, "{uri}");
    }
    let hotp = "Otpauth://Hotp/Shop:bob?secret=GEZDGNBVGY3TQOJQ&counter=1";
    assert_eq!(read(link(hotp)), Err(SkipReason::Counter));
    // Which of the two is meant?
    assert_eq!(
        params("&Secret=JBSWY3DPEHPK3PXP"),
        Err(SkipReason::Unreadable)
    );
}

/// An Aegis export and a 2FAS backup of one code with these settings, given
/// as JSON; "" leaves a setting out.
fn in_json(kind: &str, algorithm: &str, digits: &str, period: &str) -> [Codes; 2] {
    let object = |fields: &[(&str, &str)]| {
        let given = fields.iter().filter(|(_, v)| !v.is_empty());
        let all: Vec<String> = given.map(|(k, v)| format!("\"{k}\":{v}")).collect();
        format!("{{{}}}", all.join(","))
    };
    let secret = &format!("\"{KEY}\"")[..];
    let info = [
        ("secret", secret),
        ("algo", algorithm),
        ("digits", digits),
        ("period", period),
    ];
    let entry = [
        ("type", kind),
        ("name", "\"bob\""),
        ("issuer", "\"Shop\""),
        ("info", &object(&info)),
    ];
    let otp = [
        ("account", "\"bob\""),
        ("issuer", "\"Shop\""),
        ("tokenType", kind),
        ("algorithm", algorithm),
        ("digits", digits),
        ("period", period),
    ];
    let service = [
        ("name", "\"Shop\""),
        ("secret", secret),
        ("otp", &object(&otp)),
    ];
    let aegis = format!(
        "{{\"header\":{{}},\"db\":{{\"entries\":[{}]}}}}",
        object(&entry)
    );
    let two_fas = format!("{{\"services\":[{}]}}", object(&service));
    [aegis, two_fas].map(|f| parse_export(f.as_bytes()).unwrap())
}

#[test]
fn a_code_of_another_length_is_skipped() {
    for digits in ["6", "7", "8"] {
        assert_eq!(
            params(&format!("&digits={digits}"))
                .unwrap()
                .digits
                .to_string(),
            digits
        );
        for c in in_json("", "", digits, "") {
            assert_eq!(read(c).unwrap().digits.to_string(), digits);
        }
    }
    for digits in ["0", "5", "9", "10", "256", "262", "4294967302"] {
        assert_eq!(
            params(&format!("&digits={digits}")),
            Err(SkipReason::Unreadable),
            "{digits}"
        );
        for c in in_json("", "", digits, "") {
            assert_eq!(read(c), Err(SkipReason::Unreadable), "{digits}");
        }
    }
    // Google's 1 is six digits, 2 eight.
    let google = |n: u8| read(parse_migration(&transfer(&[param(&[(5, n)])], &[])).unwrap());
    assert_eq!([0, 1, 2].map(|n| google(n).unwrap().digits), [6, 6, 8]);
}

/// An OtpParameters: a secret, "Shop:bob", and small numbers in fields.
fn param(numbers: &[(u8, u8)]) -> Vec<u8> {
    let mut p = b"\x0a\x0a1234567890\x12\x08Shop:bob".to_vec();
    for (field, n) in numbers {
        p.extend([field << 3, *n]);
    }
    p
}

/// A transfer code of these OtpParameters, and small numbers in fields.
fn transfer(params: &[Vec<u8>], numbers: &[(u8, u8)]) -> String {
    let mut m = Vec::new();
    for p in params {
        m.extend([0x0a, p.len() as u8]);
        m.extend(p);
    }
    for (field, n) in numbers {
        m.extend([field << 3, *n]);
    }
    format!("otpauth-migration://offline?data={}", base64(&m))
}

/// URL-safe, unpadded.
fn base64(bytes: &[u8]) -> String {
    const LETTERS: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::new();
    for c in bytes.chunks(3) {
        let n = (0..3).fold(0, |n, i| n << 8 | u32::from(*c.get(i).unwrap_or(&0)));
        for i in 0..=c.len() {
            out.push(LETTERS[(n >> (18 - 6 * i)) as usize & 63] as char);
        }
    }
    out
}

#[test]
fn a_setting_that_does_not_read_is_never_the_usual_one() {
    // Not there, null or blank is.
    for c in ["", "null", "\"\"", "\" \""]
        .into_iter()
        .flat_map(|x| in_json(x, x, x, x))
    {
        assert_eq!(read(c).unwrap(), params("").unwrap());
    }
    assert_eq!(params("&digits=&period=&algorithm="), params(""));
    // A whole number is, however it is written.
    for period in ["60", "60.0", "6e1", "\"60\"", "\" 60 \""] {
        for c in in_json("", "", "6.0", period) {
            let t = read(c).unwrap();
            assert_eq!((t.digits, t.period), (6, 60), "{period}");
        }
    }
    for c in in_json("", "", "", "4294967295") {
        assert_eq!(read(c).unwrap().period, u32::MAX);
    }
    for bad in [
        "0",
        "-30",
        "18446744073709551622",
        "-0.0",
        "30.5",
        "4294967296",
        "4294967296.0",
        "1e300",
        "\"30s\"",
        "\"-30\"",
        "\"30.0\"",
        "true",
        "[30]",
        "{}",
    ] {
        for c in in_json("", "", "", bad) {
            assert_eq!(read(c), Err(SkipReason::Unreadable), "period {bad}");
        }
        for c in in_json("", "", bad, "") {
            assert_eq!(read(c), Err(SkipReason::Unreadable), "digits {bad}");
        }
    }
    for bad in ["0", "-30", "30.0", "30s", "4294967296"] {
        assert_eq!(
            params(&format!("&period={bad}")),
            Err(SkipReason::Unreadable),
            "{bad}"
        );
    }
    // Which of the two is meant?
    for twice in ["&digits=6&digits=8", "&period=30&Period=60"] {
        assert_eq!(params(twice), Err(SkipReason::Unreadable), "{twice}");
    }
    // A type or an algorithm that is no text is not "none given" either.
    for bad in ["1", "true", "[\"SHA256\"]"] {
        let all = in_json(bad, "", "", "")
            .into_iter()
            .chain(in_json("", bad, "", ""));
        for c in all {
            assert_eq!(read(c), Err(SkipReason::Unreadable), "{bad}");
        }
    }
    // Google's enum has no such length.
    let google = parse_migration(&transfer(&[param(&[(5, 3)])], &[]));
    assert_eq!(read(google.unwrap()), Err(SkipReason::Unreadable));
}

#[test]
fn an_algorithm_is_known_by_its_name_or_the_code_is_skipped() {
    use Algorithm::{Sha1, Sha256, Sha512};
    for (name, algorithm) in [
        ("SHA1", Sha1),
        ("SHA-1", Sha1),
        ("sha1", Sha1),
        ("SHA256", Sha256),
        ("sha-256", Sha256),
        ("SHA512", Sha512),
        ("Sha-512", Sha512),
    ] {
        assert_eq!(
            params(&format!("&algorithm={name}")).unwrap().algorithm,
            algorithm
        );
        for c in in_json("", &format!("\"{name}\""), "", "") {
            assert_eq!(read(c).unwrap().algorithm, algorithm);
        }
    }
    for name in ["MD5", "SHA224", "SHA384", "SHA3", "S-H-A-1", "SHA2-56", "-"] {
        assert_eq!(
            params(&format!("&algorithm={name}")),
            Err(SkipReason::Unreadable),
            "{name}"
        );
        for c in in_json("", &format!("\"{name}\""), "", "") {
            assert_eq!(read(c), Err(SkipReason::Unreadable), "{name}");
        }
    }
    let google = |n: u8| read(parse_migration(&transfer(&[param(&[(4, n)])], &[])).unwrap());
    assert_eq!(
        [0, 1, 2, 3].map(|n| google(n).unwrap().algorithm),
        [Sha1, Sha1, Sha256, Sha512]
    );
    assert_eq!(
        [4, 5].map(google),
        [Err(SkipReason::Unreadable), Err(SkipReason::Unreadable)]
    );
}

#[test]
fn only_time_based_codes_are_taken_for_time_based() {
    let google =
        |numbers: &[(u8, u8)]| read(parse_migration(&transfer(&[param(numbers)], &[])).unwrap());
    // Not specified is what older exports wrote.
    assert!(google(&[]).is_ok() && google(&[(6, 0)]).is_ok() && google(&[(6, 2)]).is_ok());
    assert_eq!(google(&[(6, 1), (7, 5)]), Err(SkipReason::Counter));
    // But a time-based code has no counter.
    assert_eq!(google(&[(7, 5)]), Err(SkipReason::Counter));
    for kind in 3..20 {
        assert_eq!(google(&[(6, kind)]), Err(SkipReason::OtherKind), "{kind}");
    }
    for (kind, reason) in [
        ("hotp", SkipReason::Counter),
        ("HOTP", SkipReason::Counter),
        ("steam", SkipReason::OtherKind),
        ("motp", SkipReason::OtherKind),
        ("yandex", SkipReason::OtherKind),
        ("totp2", SkipReason::OtherKind),
    ] {
        for c in in_json(&format!("\"{kind}\""), "", "", "") {
            assert_eq!(read(c), Err(reason), "{kind}");
        }
        let uri = format!("otpauth://{kind}/Shop:bob?secret={KEY}");
        assert_eq!(read(link(&uri)), Err(reason), "{uri}");
    }
    // Steam's letters, in a link that says "totp" (KeePassXC).
    assert_eq!(params("&encoder=steam"), Err(SkipReason::OtherKind));
}

#[test]
fn a_scanned_steam_link_is_refused() {
    let scan = |more: &str| {
        let link = format!("otpauth://totp/Steam:bob?secret={KEY}&issuer=Steam{more}");
        vulti_core::totp::parse_otpauth(&link)
    };
    // Steam shows five letters: any digits would be wrong.
    for encoder in ["steam", "Steam", "%73team", "other"] {
        let got = scan(&format!("&encoder={encoder}"));
        assert!(
            matches!(got, Err(vulti_core::Error::CodeNotSupported)),
            "{encoder}"
        );
        assert!(scan(&format!("&digits=5&Encoder={encoder}")).is_err());
    }
    assert_eq!(scan("&encoder=").unwrap(), scan("").unwrap());
}

#[test]
fn a_secret_of_any_length_gives_google_authenticators_codes() {
    let of = |s: &str| read(link(&format!("otpauth://totp/x?secret={s}")));
    // floor(5n / 8) bytes, the bits left over ignored; kept in one form.
    for (key, kept) in [
        ("MY", "MY"),
        ("MZXW6YTB", "MZXW6YTB"),
        ("mzxw%206yq=", "MZXW6YQ"),
        ("MY==MY==", "MYMQ"),
        ("GEZD-GNBV", "GEZDGNBV"),
        ("77777777777777777", "7777777777777777"),
        ("GEZDGNBVGY3TQOJQG", "GEZDGNBVGY3TQOJQ"),
        ("GEZDGNBVGY3TQOJQGEZ", "GEZDGNBVGY3TQOJQGE"),
        ("GEZDGNBVGY3TQOJQGEZDGN", "GEZDGNBVGY3TQOJQGEZDG"),
        ("JBSWY3DPEHPK3PX", "JBSWY3DPEHPK3PQ"),
        ("MZ", "MY"),
        ("MZX", "MY"),
    ] {
        let t = of(key).unwrap();
        assert_eq!(t.secret, kept, "{key}");
        // As entered, which is how earlier versions stored it.
        let mut stored = t.clone();
        stored.secret = key.replace("%20", " ").replace('-', "");
        if !key.contains("==M") {
            assert_eq!(stored.code_at(59).unwrap(), t.code_at(59).unwrap());
        }
        // So it is the same code.
        let mut entry = common::login("e", "shop.com", "jo", "pw", 1);
        entry.totp = Some(stored);
        let there = Placement::AlreadyThere("e".into());
        assert_eq!(plan(&[entry], &[t]), [there], "{key}");
    }
    // The codes of 17 letters, from Python's hmac over floor(5n / 8) bytes.
    let t = of("GEZDGNBVGY3TQOJQG").unwrap();
    assert_eq!(t.code_at(59).unwrap().0, "263420");
    // Not one whole byte, or a letter base32 does not have.
    for bad in [
        "", "=", "-", "M", "MZXW1YTB", "MZXW0", "MZXW8", "MZ_W", "MZXWÉ",
    ] {
        assert_eq!(of(bad), Err(SkipReason::Unreadable), "{bad}");
    }
    assert_eq!(of(&"A".repeat(1_025)), Err(SkipReason::Unreadable));
    // One with dashes, stored by an earlier version, gives no codes there.
    let good = of("GEZDGNBV").unwrap();
    let mut entry = common::login("e", "shop.com", "jo", "pw", 1);
    entry.totp = Some(good.clone());
    entry.totp.as_mut().unwrap().secret = "GEZD-GNBV".into();
    let got = plan(&[entry], &[good]);
    assert_ne!(got, [Placement::AlreadyThere("e".into())]);
}

#[test]
fn a_transfer_code_is_strict_base64() {
    let uri = transfer(&[param(&[])], &[]);
    let whole = parse_migration(&uri).unwrap();
    assert_eq!(whole.codes.len(), 1);
    // 24 bytes, so no padding.
    assert_eq!(uri.split_once("data=").unwrap().1.len() % 4, 0);
    for after in ["=", "====", "=x", "=AAAA", "%3D%3D", "A", "AA=A"] {
        assert_eq!(
            parse_migration(&format!("{uri}{after}")),
            Err(Error::NotCodeExport),
            "{after}"
        );
    }
    // 26: one "=", or none.
    let one = transfer(&[param(&[(6, 2)])], &[]);
    assert_eq!(one.split_once("data=").unwrap().1.len() % 4, 3);
    for (after, ok) in [
        ("", true),
        ("=", true),
        ("%3D", true),
        ("==", false),
        ("=A", false),
    ] {
        assert_eq!(
            parse_migration(&format!("{one}{after}")).is_ok(),
            ok,
            "{after}"
        );
    }
    // A bit past the last byte.
    let mut stray = one.clone();
    let last = stray.pop().unwrap();
    stray.push((last as u8 + 1) as char);
    assert_eq!(parse_migration(&stray), Err(Error::NotCodeExport));
    // Which of the two is meant?
    assert_eq!(
        parse_migration(&format!("{one}&data=AAAA")),
        Err(Error::NotCodeExport)
    );
}

#[test]
fn damage_costs_the_code_it_is_in_and_no_other() {
    let good = text("google_1_of_2.txt");
    let cut = &good.trim()[..good.trim().len() - 20];
    let file = format!(
        "{cut}\notpauth://totp/Shop:bob?secret={KEY}\n{}",
        text("google_2_of_2.txt")
    );
    let c = link(&file);
    assert_eq!(
        c.codes.iter().map(|t| &t.issuer[..]).collect::<Vec<_>>(),
        ["Shop", "example.com"]
    );
    assert_eq!(c.skipped.len(), 1);
    assert_eq!(
        (&c.skipped[0].issuer[..], c.skipped[0].reason),
        ("Google Authenticator", SkipReason::Unreadable)
    );

    // One damaged code in a whole transfer code, under the name it has: a
    // field that is cut off, and an algorithm that is not a number.
    let (mut short, mut odd) = (param(&[]), param(&[]));
    short.extend([0x1a, 9, b'x']);
    odd.extend([0x22, 1, 2]);
    let c = parse_migration(&transfer(&[short, param(&[]), odd], &[])).unwrap();
    assert_eq!((c.codes.len(), c.skipped.len()), (1, 2));
    for s in &c.skipped {
        assert_eq!(
            (&s.issuer[..], &s.account[..], s.reason),
            ("Shop", "bob", SkipReason::Unreadable)
        );
    }
}

#[test]
fn missing_parts_of_a_google_export_are_counted() {
    let part = |id: u8, index: u8, size: u8| transfer(&[], &[(3, size), (4, index), (5, id)]);
    assert_eq!(parse_migration(&part(1, 0, 3)).unwrap().missing_parts, 2);
    assert_eq!(
        parse_migration(&transfer(&[param(&[])], &[]))
            .unwrap()
            .missing_parts,
        0
    );
    let file = |parts: &[String]| link(&parts.join("\n")).missing_parts;
    assert_eq!(file(&[part(1, 0, 3), part(1, 2, 3)]), 1);
    assert_eq!(file(&[part(1, 0, 3), part(1, 0, 3)]), 2);
    assert_eq!(file(&[part(1, 0, 2), part(1, 1, 2)]), 0);
    assert_eq!(file(&[part(1, 0, 2), part(2, 1, 2)]), 2);
    assert_eq!(
        parse_export(&fixture("google_1_of_2.txt"))
            .unwrap()
            .missing_parts,
        1
    );
    assert_eq!(
        parse_export(&fixture("aegis_plain.json"))
            .unwrap()
            .missing_parts,
        0
    );
    // A place outside the export says nothing about what is missing.
    assert_eq!(parse_migration(&part(1, 2, 2)), Err(Error::NotCodeExport));
}

#[test]
fn an_encrypted_export_is_never_an_empty_one() {
    for file in [
        r#"{"services":[],"servicesEncrypted":["c2VhbGVk"]}"#,
        r#"{"services":[],"servicesEncrypted":"","reference":{"a":1}}"#,
        r#"{"services":[{"name":"x","secret":"GEZDGNBV","otp":{}}],"servicesEncrypted":"c2VhbGVk"}"#,
        r#"{"services":null,"servicesEncrypted":"c2VhbGVk"}"#,
        r#"{"version":1,"kdfParams":{"memLimit":4096},"encryptedData":"c2VhbGVk","encryptionNonce":"x"}"#,
    ] {
        assert_eq!(
            parse_export(file.as_bytes()),
            Err(Error::EncryptedCodeExport),
            "{file}"
        );
    }
    // Nor is a file with no list of codes at all.
    for file in [
        r#"{"services":null}"#,
        r#"{"services":"c2VhbGVk"}"#,
        r#"{"servicesEncrypted":null}"#,
    ] {
        assert_eq!(
            parse_export(file.as_bytes()),
            Err(Error::NotCodeExport),
            "{file}"
        );
    }
    let empty = link(r#"{"services":[],"servicesEncrypted":null,"reference":null}"#);
    assert_eq!((empty.codes.len(), empty.skipped.len()), (0, 0));
}

#[test]
fn a_code_twice_in_an_export_is_one_code() {
    let one = format!("otpauth://totp/Shop:bob?secret={KEY}");
    let c = link(&format!(
        "{one}\n{one}&digits=8\n{one}&issuer=Shop\n{one}2\n{one}1"
    ));
    let digits: Vec<_> = c.codes.iter().map(|t| t.digits).collect();
    assert_eq!((digits, c.skipped.len()), (vec![6, 8], 1));
}

#[test]
fn a_large_vault_takes_no_time_to_plan_for() {
    let entries: Vec<Entry> = (0..10_000)
        .map(|i| {
            common::login(
                &format!("e{i}"),
                &format!("www.site{i}.co.uk"),
                "jo",
                "pw",
                1,
            )
        })
        .collect();
    let codes: Vec<Totp> = (0..5_000)
        .map(|i| code(&format!("Site{i}"), "jo", KEY))
        .collect();
    let start = std::time::Instant::now();
    let got = plan(&entries, &codes);
    // Far above what it takes, and far below working the sites out for each
    // pair.
    assert!(start.elapsed().as_secs() < 5, "{:?}", start.elapsed());
    assert!((0..5_000).all(|i| got[i] == Placement::Attach(format!("e{i}"))));
}

#[test]
fn the_same_secret_with_other_settings_is_another_code() {
    let mut there = code("Mail", "me", "mfrg gzdf mztw q2lk");
    there.secret = "mfrg gzdf mztw q2lk=".into();
    let entries = [with_code(
        common::login("mail", "mail.example.com", "me", "pw", 1),
        there,
    )];
    let same = code("Mail", "me", "MFRGGZDFMZTWQ2LK");
    let mut others = [same.clone(), same.clone(), same.clone()];
    others[0].digits = 8;
    others[1].period = 60;
    others[2].algorithm = Algorithm::Sha256;
    assert_eq!(
        plan(&entries, &[same]),
        [Placement::AlreadyThere("mail".into())]
    );
    assert_eq!(
        plan(&entries, &others),
        vec![Placement::Place(vec!["mail".into()]); 3]
    );
}

#[test]
fn a_file_no_app_writes_is_refused_at_once() {
    let big = vec![b' '; 16 * 1024 * 1024 + 1];
    assert_eq!(parse_export(&big), Err(Error::FileTooLarge));
    let refused = |s: String| assert_eq!(parse_export(s.as_bytes()), Err(Error::NotCodeExport));
    refused("otpauth://\n".repeat(5_001));
    let lines = |n: usize| {
        (0..n)
            .map(|i| format!("otpauth://totp/{i}?secret={KEY}\n"))
            .collect::<String>()
    };
    assert_eq!(link(&lines(5_000)).codes.len(), 5_000);
    refused(lines(5_001));
    let many = transfer(&vec![vec![]; 5_001], &[]);
    assert_eq!(parse_migration(&many), Err(Error::NotCodeExport));
    refused(format!("{{\"services\":[{}0]}}", "0,".repeat(500_000)));
    refused(format!("{{\"services\":{}", "[".repeat(100_000)));
    // Letters in a secret, and bytes in a name.
    let of = |secret: usize, name: usize| {
        read(link(&format!(
            "otpauth://totp/{}?secret={}",
            "n".repeat(name),
            "A".repeat(secret)
        )))
    };
    assert!(of(1024, 1024).is_ok());
    assert_eq!(of(1032, 1), Err(SkipReason::Unreadable));
    assert_eq!(of(8, 1025), Err(SkipReason::Unreadable));
    // A number of eleven bytes, or past 64 bits; a field numbered 0.
    for bad in [
        &b"\x10\x80\x80\x80\x80\x80\x80\x80\x80\x80\x80\x00"[..],
        b"\x10\xff\xff\xff\xff\xff\xff\xff\xff\xff\x02",
        b"\x00\x00",
    ] {
        let uri = format!("otpauth-migration://offline?data={}", base64(bad));
        assert_eq!(parse_migration(&uri), Err(Error::NotCodeExport));
    }
}

#[test]
fn what_is_shown_or_logged_has_no_secret() {
    for uri in [
        "otpauth://totp/Shop:bob&secret=GEZDGNBVGY3TQOJQ",
        "otpauth://totp/GEZDGNBVGY3TQOJQ",
        "otpauth://totp/Shop:bob%3FSecret=GEZDGNBVGY3TQOJQ?digits=6",
        "otpauth://totp/bob?issuer=Shop%26secret%3DGEZDGNBVGY3TQOJQ",
        "otpauth://totp/bob?issuer=Shop%2526secret%253DGEZDGNBVGY3TQOJQ",
        "otpauth://hotp/gezdgnbvgy3tqojq:bob?secret=GEZDGNBVGY3TQOJQ",
    ] {
        let c = link(uri);
        assert_eq!(c.skipped.len(), 1, "{uri}");
        let shown = format!("{:?}", c.skipped).to_uppercase();
        assert!(!shown.contains(KEY), "{uri}: {shown}");
    }
    let c = link(&format!("otpauth://totp/Shop:bob?secret={KEY}"));
    assert!(!format!("{c:?} {c:#?}").contains(KEY));
}

#[test]
fn a_repeated_code_counts_towards_the_most_a_file_may_have() {
    let one = format!("otpauth://totp/Shop:bob?secret={KEY}\n");
    assert_eq!(link(&one.repeat(5_000)).codes.len(), 1);
    assert!(matches!(
        parse_export(one.repeat(5_001).as_bytes()),
        Err(Error::NotCodeExport)
    ));
    // Where each was first, whatever it sorts as.
    let of = |name: &str| format!("otpauth://totp/{name}?secret={KEY}\n");
    let read = link(&["c", "a", "c", "b", "a"].map(of).concat());
    let names: Vec<_> = read.codes.iter().map(|t| t.account.as_str()).collect();
    assert_eq!(names, ["c", "a", "b"]);
}
