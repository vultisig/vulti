//! Importing logins (`vulti_core::password_import`): what each manager's
//! export becomes, what counts as the same login, and files made to do harm.

use std::time::Instant;
use vulti_core::password_import::*;
use vulti_core::rng::OsRng;
use vulti_core::totp::Totp;
use vulti_core::vault::Entry;
use zeroize::Zeroizing;

const SEED: &str = "GEZDGNBVGY3TQOJQ";

fn plan(csv: &str, existing: &[Entry]) -> Result<Plan, ImportError> {
    plan_file(
        Zeroizing::new(csv.as_bytes().to_vec()),
        existing,
        1000,
        &mut OsRng,
    )
}

fn made(csv: &str) -> Plan {
    plan(csv, &[]).unwrap_or_else(|e| panic!("{e:?}"))
}

fn error(csv: &str) -> Option<ImportError> {
    plan(csv, &[]).err()
}

/// host, username, password, notes, the code's secret.
fn told(p: &Plan) -> Vec<[&str; 5]> {
    p.entries
        .iter()
        .map(|e| {
            let code = e.totp.as_ref().map_or("", |t| &t.secret);
            [&*e.host, &e.username, &e.password, &e.notes, code]
        })
        .collect()
}

fn counts(p: &Plan) -> [usize; 4] {
    [p.entries.len(), p.duplicates, p.repeated, p.unusable]
}

fn login(site: &str, username: &str, password: &str) -> Entry {
    let login = NewLogin {
        site,
        username,
        password: password.into(),
        quick: true,
        ..NewLogin::default()
    };
    Entry::clone(&new_login(login, 1, &mut OsRng))
}

#[test]
fn apple_passwords() {
    let csv = format!(
        "\u{FEFF}Title,URL,Username,Password,Notes,OTPAuth\r\n\
         Bank,https://www.Bank.example/login,alice,\"p,w\"\"1\",\"line one\nline two\",\r\n\
         Mail,https://mail.example,bob,  spaced  ,,otpauth://totp/Mail:bob?secret={SEED}\r\n\
         Wi-Fi at home,,,hunter2,,\r\n\
         Dup,https://mail.example/inbox,BOB,  spaced  ,,\r\n\
         ,,,,,\r\n\
         Known,https://hidden.example,h,hidden-pw,,\r\n"
    );
    let p = plan(&csv, &[login("hidden.example", "h", "hidden-pw")]).unwrap();
    assert_eq!(
        told(&p),
        [
            ["bank.example", "alice", "p,w\"1", "line one\nline two", ""],
            ["mail.example", "bob", "  spaced  ", "", SEED],
            ["", "", "hunter2", "Wi-Fi at home", ""],
        ]
    );
    assert_eq!(counts(&p), [3, 1, 1, 1]);
    assert!(!p.no_passwords);
    let quick: Vec<bool> = p.entries.iter().map(|e| e.quick).collect();
    assert_eq!(quick, [true, true, false]);
    let pages: Vec<_> = p.entries.iter().map(|e| e.login_url.as_deref()).collect();
    assert_eq!(pages, [Some("https://www.bank.example/login"), None, None]);
    assert!(p
        .entries
        .iter()
        .all(|e| (e.created_at, e.updated_at) == (1000, 1000)));
    assert!(p.entries.iter().all(|e| e.id.len() == 32));
    assert_ne!(p.entries[0].id, p.entries[1].id);
    assert_eq!(p.entries[1].totp.as_ref().unwrap().account, "bob");
}

/// The same login in the layout of each manager that names its columns.
#[test]
fn every_layout_with_a_header() {
    for (header, row) in [
        ("Title,URL,Username,Password,Notes,OTPAuth", "T,U,N,P,X,O"),
        ("name,url,username,password,note", "T,U,N,P,X"),
        ("url,username,password,httpRealm,formActionOrigin,guid,timeCreated,timeLastUsed,timePasswordChanged", "U,N,P,,,,,,"),
        ("folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp", ",,login,T,X,,0,U,N,P,O"),
        ("Title,Url,Username,Password,OTPAuth,Favorite,Archived,Tags,Notes", "T,U,N,P,O,false,false,,X"),
        ("username,username2,username3,title,password,note,url,category,otpUrl", "N,,,T,P,X,U,c,O"),
        ("username,username2,username3,title,password,note,url,category,otpSecret", "N,,,T,P,X,U,c,S"),
        ("Name,Url,MatchUrl,Login,Pwd,Note,Folder,RfFieldsV2", "T,U,U,N,P,X,/Work,"),
        ("Title , WEBSITE,\"User Name\n\",Password,Comments,TOTP", "T,U,N,P,X,S"),
        ("web site,login,password,extra,otp", "U,N,P,X,O"),
        ("login url,email,password", "U,N,P"),
    ] {
        let row = row
            .replace('U', "https://Login.Example.com/signin")
            .replace('N', " me ")
            .replace('P', "\" p w \r\n\"")
            .replace('X', "\"  a note \"")
            .replace('T', "My bank")
            .replace('O', &format!("otpauth://totp/B:me?secret={SEED}"))
            .replace('S', SEED);
        let p = made(&format!("{header}\r\n{row}\r\n"));
        let (note, code) = (row.contains("a note"), row.contains(SEED));
        assert_eq!(
            told(&p),
            [[
                "login.example.com",
                "me",
                " p w ",
                if note { "  a note " } else { "" },
                if code { SEED } else { "" }
            ]],
            "{header}"
        );
        let page = p.entries[0].login_url.as_deref();
        assert_eq!(page, Some("https://login.example.com/signin"), "{header}");
    }
}

#[test]
fn dashlane_keeps_the_other_usernames() {
    let p = made(
        "username,username2,username3,title,password,note,url\n\
         alice,alice@alt.example, 07000 ,Bank,pw,my note,https://bank.example\n\
         bob,,b2,Bank,pw,,https://bank.example\n",
    );
    assert_eq!(p.entries[0].notes, "my note\nalice@alt.example\n07000");
    assert_eq!(p.entries[1].notes, "b2");
}

#[test]
fn keeper_has_no_header() {
    let p = made(&format!(
        "Personal,Bank, alice ,  s3 cret\t ,https://bank.example,\"  my note\n\",,TFC:Keeper,otpauth://totp/Bank:alice?secret={SEED},Door PIN,  12 34 ,empty,\r\n\
         Social,Example,bob,\" \",https://example.com,,,$ONEtimecode,{SEED},,no name\r\n\
         ,Safe,,4711,,\r\n"
    ));
    assert_eq!(
        told(&p),
        [
            [
                "bank.example",
                "alice",
                "  s3 cret\t ",
                "  my note\n\nDoor PIN:   12 34 ",
                SEED
            ],
            ["example.com", "bob", " ", "", SEED],
            ["safe", "", "4711", "", ""],
        ]
    );
    assert_eq!(error("a,b\n1,2\n"), Some(ImportError::NoColumns));
    // Six columns, but nothing with a title and a password or a site.
    let unknown = "1,2,3,,5,6\n1,2,3,,5,6\n";
    assert_eq!(error(unknown), Some(ImportError::NoColumns));
    // One row too short.
    let short = "f,Bank,a,pw,https://bank.example,\nf,b\n";
    assert_eq!(error(short), Some(ImportError::NoColumns));
}

#[test]
fn what_makes_two_logins_the_same() {
    let p = plan(
        "url,username,password\n\
         https://login.dup.com/x,ME,pw\n\
         https://www.sub.com,a,1\n\
         https://app.sub.com,A,1\n\
         https://other.com,me,pw\n",
        &[login("dup.com", "me", "pw")],
    )
    .unwrap();
    assert_eq!(counts(&p), [2, 1, 1, 0]);
    // Two customers of a hosting domain are two sites.
    let p = made("url,username,password\nhttps://a.okta.com,me,1\nhttps://b.okta.com,me,1\n");
    assert_eq!(p.entries.len(), 2);
    // An accent in one character or two: two usernames, two passwords.
    let both = "url,username,password\na.com,X,pw\na.com,Y,pw\nb.com,me,X\nb.com,me,Y\n";
    let p = made(&both.replace('X', "caf\u{E9}").replace('Y', "cafe\u{301}"));
    assert_eq!(counts(&p), [4, 0, 0, 0]);
    // Letter by letter: a Greek sigma is one at a word's end too, but one
    // typed as final is another letter, and so is a digraph's title case.
    for (a, b, same) in [
        ("ΝΙΚΟΣ", "νικοσ", true),
        ("ΝΙΚΟΣ", "νικος", false),
        ("\u{1C4}", "\u{1C5}", true),
        ("\u{1C4}", "\u{1C6}", true),
        ("\u{130}", "i\u{307}", true),
        ("I", "\u{131}", false),
        ("me", "me ", true),
        ("me", "m\u{200B}e", false),
    ] {
        let p = made(&format!(
            "url,username,password\na.com,{a},pw\na.com,{b},pw\n"
        ));
        assert_eq!(p.repeated == 1, same, "{a} {b}");
    }
}

#[test]
fn without_a_password_the_note_and_the_code_count() {
    let csv = "url,username,password,notes,otp\n\
         ,,,\" keep this\n\",\n\
         ,,,other,\n\
         a.com,me,,,gezd gnbv gy3t qojq\n\
         a.com,me,,,\n";
    assert_eq!(counts(&made(csv)), [4, 0, 0, 0]);
    // As an earlier version stored them: the note trimmed, the key as typed.
    let mut note = login("", "", "");
    note.notes = "keep this".into();
    let mut code = login("a.com", "me", "");
    code.totp = Some(Totp::from_secret(SEED, "", "").unwrap());
    code.totp.as_mut().unwrap().secret = "gezd gnbv gy3t qojq".into();
    let (mut gone, mut file) = (login("", "", ""), login("a.com", "me", ""));
    gone.notes = "other".into();
    gone.deleted = true;
    file.file = Some(vulti_core::blob::FileRef::default());
    let p = plan(csv, &[note, code, gone, file]).unwrap();
    assert_eq!(counts(&p), [2, 2, 0, 0]);
}

/// What a later row of a login says that the first does not is kept; what the
/// vault's login does not have is counted.
#[test]
fn a_repeated_login_keeps_its_other_notes_and_codes() {
    let head = "url,username,password,notes,otp\n";
    let other = "KRSXG5CTMVRXEZLU";
    let link = format!("otpauth://totp/B:me?secret={other}");
    let sums = |p: &Plan| [p.entries.len(), p.repeated, p.added, p.duplicates, p.other];
    let csv = format!(
        "{head}a.com,me,pw,\"one\ntwo \",\n\
         www.a.com,ME,pw,\" one\r\ntwo\",{SEED}\n\
         a.com,me,pw,two,\n\
         a.com,me,pw,\"two\nthree\",{link}\n\
         a.com,me,pw,three,{link}\n\
         a.com,me,pw,,\"{}\nnot a key!\"\n",
        SEED.to_lowercase()
    );
    let p = made(&csv);
    let notes = format!("one\ntwo \ntwo\nthree\n{link}\nnot a key!");
    assert_eq!(told(&p), [["a.com", "me", "pw", &*notes, SEED]]);
    assert_eq!(sums(&p), [1, 5, 3, 0, 0]);
    // Known the next time, all of it.
    let vault = [Entry::clone(&p.entries[0])];
    let again = plan(&csv, &vault).unwrap();
    assert_eq!(sums(&again), [0, 0, 0, 6, 0]);
    // What the vault's login does not have is counted, and not added.
    let more = format!(
        "{head}a.com,me,pw,four,\na.com,me,pw,one,{SEED}\n\
         a.com,me,pw,,GEZDGNBVGY3TQOJR\na.com,me,pw,wo,\n"
    );
    assert_eq!(sums(&plan(&more, &vault).unwrap()), [0, 0, 0, 4, 3]);
    // Two of them there: what one of them has is there.
    let mut two = [login("a.com", "me", "pw"), login("a.com", "me", "pw")];
    two[0].notes = "four\nwo".into();
    two[1].totp = Some(Totp::from_secret("gezd gnbv gy3t qojr", "", "").unwrap());
    let p = plan(&more, &two).unwrap();
    assert_eq!(sums(&p), [0, 0, 0, 4, 1]);
    // But not one that starts in the one's notes and ends in the other's.
    two[1].notes = "five".into();
    let across = format!("{head}a.com,me,pw,\"wo\nfive\",\na.com,me,pw,\"four\nwo\",\n");
    assert_eq!(sums(&plan(&across, &two).unwrap()), [0, 0, 0, 2, 1]);
    // The same key with other settings is another code, and one device's
    // piece of a code cannot be told.
    let eight = format!("otpauth://totp/B:me?secret={SEED}&digits=8");
    let p = made(&format!(
        "{head}a.com,me,pw,,{SEED}\na.com,me,pw,,{eight}\n"
    ));
    assert_eq!((p.added, &p.entries[0].notes), (1, &eight));
    let mut piece = login("a.com", "me", "pw");
    piece.totp = Some(Totp::from_secret(SEED, "", "").unwrap());
    let row = format!("{head}a.com,me,pw,,{SEED}\n");
    assert_eq!(plan(&row, &[piece.clone()]).unwrap().other, 0);
    piece.totp.as_mut().unwrap().piece = 1;
    assert_eq!(plan(&row, &[piece]).unwrap().other, 1);
}

/// A username alone is something the user had.
#[test]
fn a_username_alone_is_a_login() {
    let csv = "url,username,password\n,jo,\n,JO,\n, \u{200B},\n,,\n";
    let p = made(csv);
    assert_eq!(told(&p), [["", "jo", "", "", ""]]);
    assert_eq!(counts(&p), [1, 0, 1, 2]);
    assert!(!p.entries[0].quick);
    assert_eq!(
        counts(&plan(csv, &[login("", "jo", "")]).unwrap()),
        [0, 2, 0, 2]
    );
}

#[test]
fn a_code_or_a_line_of_the_notes() {
    let code = |otp: &str| {
        let p = made(&format!(
            "title,url,username,password,otp\nBank,a.com,me,pw,\"{otp}\"\n"
        ));
        let e = &p.entries[0];
        let t = e.totp.as_ref();
        (
            t.map(|t| (t.secret.clone(), t.issuer.clone(), t.account.clone())),
            e.notes.clone(),
        )
    };
    let bare = Some((SEED.to_string(), "Bank".to_string(), "me".to_string()));
    let link = format!("OTPauth://totp/B:x?secret={SEED}");
    let hotp = format!("otpauth://hotp/B:x?secret={SEED}");
    assert_eq!(code("gezd gnbv gy3t qojq"), (bare.clone(), String::new()));
    assert_eq!(code(&link).0.unwrap().1, "B");
    assert_eq!(code(&hotp), (None, hotp.clone()));
    assert_eq!(code("not a key!"), (None, "not a key!".into()));
    // The first that reads; the rest is kept, in its order.
    assert_eq!(
        code(&format!("not a key!\r\n{SEED}\r{link}\n\n x! ")),
        (bare, format!("not a key!\n{link}\nx!"))
    );
}

#[test]
fn the_site_and_the_title() {
    for (title, url, host, notes) in [
        ("Bank", "bank.com", "bank.com", ""),
        // A title that may be a host is one; any other goes to the notes.
        ("bank.com", "", "bank.com", "x"),
        ("My bank", " ", "", "My bank\nx"),
        ("b", "https://www.gov.uk", "www.gov.uk", "x"),
        (
            "b",
            "https://bank.com/?next=https://evil.com",
            "bank.com",
            "x",
        ),
    ] {
        let p = made(&format!("title,url,password,notes\n{title},{url},pw,x\n"));
        let e = &p.entries[0];
        assert_eq!(e.host, host, "{title} {url}");
        assert_eq!(e.notes, if notes.is_empty() { "x" } else { notes });
        assert_eq!(e.quick, !host.is_empty());
        assert_eq!(e.login_url, None);
    }
}

#[test]
fn csv_as_it_comes() {
    let read = |field: &str| {
        let p = made(&format!("url,username,password\na.com,me,{field}"));
        p.entries[0].password.clone()
    };
    for (field, password) in [
        ("\"a\"\"b\"", "a\"b"),
        ("a\"b,c\"d", "ab,cd"),
        ("\"a\"b\"c\"", "abc"),
        ("\"\"\"\"", "\""),
        ("\"open, to the\nend", "open, to the\nend"),
        ("\"\r\npw\n\r\"", "pw"),
        ("\"\u{85}\t pw\u{2028}\"", "\u{85}\t pw\u{2028}"),
        ("pw\u{0}x", "pw\u{0}x"),
    ] {
        assert_eq!(read(field), password, "{field:?}");
    }
    for end in ["\n", "\r", "\r\n", "\n\n\r\n\r"] {
        let p = made(&format!(
            "\u{FEFF}\u{FEFF}{end}url,password{end}a.com,1{end}b.com,2,more{end}c.com{end}"
        ));
        assert_eq!(counts(&p), [3, 0, 0, 0], "{end:?}");
    }
    // The first of two columns of one name; the name that counts most of two.
    let p = made("password,password,url,website,pwd\n1,2,a.com,b.com,3\n");
    assert_eq!(told(&p)[0][..3], ["a.com", "", "1"]);
}

#[test]
fn what_is_refused() {
    for (csv, e) in [
        ("", ImportError::Empty),
        ("\u{FEFF}\r\n\n", ImportError::Empty),
        ("\"\"", ImportError::Empty),
        ("url,username,password\n", ImportError::Empty),
        ("url,username,password\n,,\n , ,\n", ImportError::Empty),
        ("title,notes\na,b\n", ImportError::NoColumns),
    ] {
        assert_eq!(error(csv), Some(e), "{csv:?}");
    }
    // Text only once its quotes are gone is no text.
    let bytes: [&[u8]; 3] = [
        b"url,password\na.com,\xFF",
        b"url\n\xC3\"\xA9\"",
        b"\xFF\xFEu\0",
    ];
    for b in bytes {
        let r = plan_file(Zeroizing::new(b.to_vec()), &[], 0, &mut OsRng);
        assert_eq!(r.err(), Some(ImportError::NotText));
    }
    assert!(!made("url,username,password\na.com,me,\nb.com,me,pw\n").no_passwords);
    assert!(made("url,username,passwort\na.com,me,pw\n").no_passwords);
}

#[test]
fn the_rows_of_an_exchange() {
    let rows = [
        Row {
            title: "Bank",
            url: "https://www.bank.example/login",
            username: "alice",
            password: "s3cret",
            notes: "n",
            otp: SEED,
        },
        Row {
            title: "Door code",
            notes: "4711",
            ..Row::default()
        },
        Row {
            url: "bank.example",
            username: "ALICE ",
            password: "s3cret",
            ..Row::default()
        },
        Row::default(),
    ];
    let p = plan_rows(rows, &[], 7, &mut OsRng);
    assert_eq!(
        told(&p),
        [
            ["bank.example", "alice", "s3cret", "n", SEED],
            ["", "", "", "Door code\n4711", ""]
        ]
    );
    assert_eq!(counts(&p), [2, 0, 1, 1]);
    assert!(!p.no_passwords);
}

#[test]
fn not_in_the_vault_any_more_or_yet() {
    let p = made("url,username,password\na.com,me,1\nb.com,me,2\nc.com,me,3\n");
    let entries = || p.entries.iter().map(|e| &**e);
    assert_eq!(not_in(&[], entries()), [0, 1, 2]);
    let b = login("www.b.com", "ME", "2");
    assert_eq!(not_in([&b], entries()), [0, 2]);
    assert!(not_in(entries(), entries()).is_empty());
}

/// What a vault exports comes back as what it already has.
#[test]
fn an_export_is_known() {
    let mut a = login("https://www.bank.com/login", "a,\"b\"", " \"p\n,w ");
    a.notes = "line\r\n\"two\"".into();
    a.totp = Some(Totp::from_secret(SEED, "B:x", "a@b").unwrap());
    let entries = [
        a,
        login("", "", "just a password"),
        login("10.0.0.1", "root", "=1"),
        login("", "just a username", ""),
        Entry {
            notes: "and a note".into(),
            ..login("", "a username", "")
        },
        Entry {
            notes: "just a note".into(),
            ..login("", "", "")
        },
    ];
    let csv = vulti_core::csv::logins_csv(&entries);
    assert_eq!(counts(&plan(&csv, &entries).unwrap()), [0, 6, 0, 0]);
    let back = plan(&csv, &[]).unwrap();
    assert_eq!(back.entries.len(), entries.len());
    for (old, new) in entries.iter().zip(&back.entries) {
        assert_eq!(
            (
                &old.host,
                &old.username,
                &old.password,
                &old.notes,
                &old.totp
            ),
            (
                &new.host,
                &new.username,
                &new.password,
                &new.notes,
                &new.totp
            )
        );
    }
}

/// `n` bytes at most, as long as `piece` fits.
fn filled(start: &str, piece: &str, n: usize) -> String {
    start.to_owned() + &piece.repeat((n - start.len()) / piece.len())
}

/// Files of the largest size, each made to be slow for a reader that goes
/// back over what it has read, or that copies.
#[test]
fn the_largest_files_take_a_time_in_proportion() {
    let head = "url,username,password,notes,otp\n";
    let extras = "url,password".to_owned() + &",username2".repeat(1 << 19) + "\n";
    for (what, start, piece) in [
        ("quotes", head.to_owned() + "a.com,me,\"", "\"\""),
        ("quotes in and out", head.to_owned() + "a.com,me,", "\"a\"b"),
        ("commas", String::new(), ","),
        ("commas under a header", head.to_owned(), ","),
        ("rows", head.to_owned(), "a\n"),
        ("empty lines", head.to_owned(), "\r"),
        ("quoted nothing", head.to_owned(), "\"\"\n"),
        ("marks", String::new(), "\u{FEFF}"),
        ("extra columns, short rows", extras, "a\n"),
        ("columns", "url,password".into(), ",username2"),
        ("codes", head.to_owned() + "a.com,me,pw,,\"", "x!\n"),
        ("keeper pairs", "f,t,u,p,a.com,n,".into(), ",a,b"),
        ("notes", head.to_owned() + ",,,\"", " "),
        ("a site of dots", head.to_owned(), ".a"),
        ("a site of ats", head.to_owned(), "a@"),
        ("a site of colons", head.to_owned(), "a://"),
    ] {
        let time = |n: usize| {
            let data = Zeroizing::new(filled(&start, piece, n).into_bytes());
            let at = Instant::now();
            let r = plan_file(data, &[], 0, &mut OsRng);
            (at.elapsed().as_secs_f64(), r.map(|p| counts(&p)))
        };
        let (quarter, _) = time(MAX_BYTES / 4);
        let (whole, r) = time(MAX_BYTES);
        println!("{what}: {quarter:.3} s, {whole:.3} s, {r:?}");
        // Four times the bytes: 16 times the time would be a square's.
        assert!(
            whole < 10.0 * quarter + 0.5,
            "{what}: {quarter} s, {whole} s"
        );
    }
    // One login over and over, each time with another note: new, and known.
    let time = |n: usize| {
        let mut csv = head.to_owned();
        for i in 0..n / 20 {
            csv += &format!("a.com,m,p,{i:07}\n");
        }
        let at = Instant::now();
        let new = made(&csv);
        assert_eq!((new.repeated, new.added), (n / 20 - 1, n / 20 - 1));
        let known = plan(&csv, &[Entry::clone(&new.entries[0])]).unwrap();
        assert_eq!((known.duplicates, known.other), (n / 20, 0));
        at.elapsed().as_secs_f64()
    };
    let (quarter, whole) = (time(MAX_BYTES / 4), time(MAX_BYTES));
    println!("one login's notes: {quarter:.3} s, {whole:.3} s");
    assert!(whole < 10.0 * quarter + 0.5, "{quarter} s, {whole} s");
    let over = Zeroizing::new(vec![b'a'; MAX_BYTES + 1]);
    let r = plan_file(over, &[], 0, &mut OsRng);
    assert_eq!(r.err(), Some(ImportError::TooLarge));
}

#[test]
fn a_million_rows() {
    let mut csv = String::from("url,username,password\n");
    for i in 0..1_000_000 {
        csv += &format!("s{i}.com,u,p{i}\n");
    }
    assert!(csv.len() <= MAX_BYTES);
    let at = Instant::now();
    let p = made(&csv);
    println!("a million rows: {:?}", at.elapsed());
    assert_eq!(counts(&p), [1_000_000, 0, 0, 0]);
    let at = Instant::now();
    let entries = || p.entries.iter().map(|e| &**e);
    assert!(not_in(entries(), entries()).is_empty());
    println!("not in: {:?}", at.elapsed());
}

// ------------------------------------------------------------------- any bytes

struct Rng(u64);

impl Rng {
    fn below(&mut self, n: usize) -> usize {
        // splitmix64
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ (z >> 31)) % n as u64) as usize
    }
}

/// The reader as RFC 4180 is usually written, for the one that works in place.
fn plainly(text: &str) -> Vec<Vec<String>> {
    let (mut rows, mut row, mut field) = (vec![], vec![], String::new());
    let mut quoted = false;
    let mut chars = text.trim_start_matches('\u{FEFF}').chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '"' if quoted && chars.peek() == Some(&'"') => {
                field.push('"');
                chars.next();
            }
            '"' => quoted = !quoted,
            c if quoted => field.push(c),
            ',' => row.push(std::mem::take(&mut field)),
            '\r' | '\n' => {
                if c == '\r' && chars.peek() == Some(&'\n') {
                    chars.next();
                }
                row.push(std::mem::take(&mut field));
                rows.push(std::mem::take(&mut row));
            }
            c => field.push(c),
        }
    }
    if !field.is_empty() || !row.is_empty() {
        row.push(field);
        rows.push(row);
    }
    rows.retain(|r| r.len() != 1 || !r[0].is_empty());
    rows
}

/// Nothing panics, whatever the bytes, and no row is lost without being
/// counted. `VULTI_FUZZ` is how many files.
#[test]
fn any_bytes() {
    const PIECES: &[&str] = &[
        ",",
        ",",
        ",",
        "\n",
        "\n",
        "\r\n",
        "\r",
        "\"",
        "\"",
        "\"\"",
        " ",
        "\t",
        "\u{FEFF}",
        "\u{200B}",
        "\u{85}",
        "\u{2028}",
        "url",
        "username",
        "password",
        "title",
        "notes",
        "otp",
        "username2",
        "TFC:Keeper",
        "https://",
        "a.com",
        "www.",
        "@",
        ":",
        "/",
        "\\",
        "[::1]",
        "1.2.3.4",
        "GEZDGNBV",
        "otpauth://totp/a?secret=GEZDGNBV",
        "Σ",
        "ς",
        "ǅ",
        "İ",
        "e\u{301}",
        "é",
        "\0",
        "x",
        "Y",
        "10",
        "?",
        "#",
        "=",
        "…",
    ];
    let files = std::env::var("VULTI_FUZZ").map_or(50_000, |n| n.parse().unwrap());
    let mut r = Rng(0xD1FF);
    let (mut planned, mut refused) = (0, 0);
    let mut heads = vec![String::new(); 3];
    heads.push("url,username,password,notes,otp,title,username2\n".into());
    heads.push("name,url,username,password,note\r\n".into());
    for i in 0..files {
        let mut data = heads[r.below(heads.len())].clone().into_bytes();
        for _ in 0..r.below(60) {
            data.extend(PIECES[r.below(PIECES.len())].as_bytes());
        }
        if i % 4 == 0 && !data.is_empty() {
            for _ in 0..=r.below(3) {
                let at = r.below(data.len());
                data[at] = r.below(256) as u8;
            }
        }
        let text = String::from_utf8(data.clone());
        let existing = [login("a.com", "x", "y")];
        match plan_file(Zeroizing::new(data), &existing, 0, &mut OsRng) {
            Err(ImportError::NotText) => assert!(text.is_err()),
            Err(_) => refused += 1,
            Ok(p) => {
                let rows = plainly(&text.unwrap()).len();
                let all: usize = counts(&p).iter().sum();
                // With a header, or Keeper's without.
                assert!(all + 1 == rows || all == rows, "file {i}: {all} of {rows}");
                planned += 1;
            }
        }
    }
    println!("{files} files: {planned} planned, {refused} refused");
    assert!(planned > files / 10);
}
