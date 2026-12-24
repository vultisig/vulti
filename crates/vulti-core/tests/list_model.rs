//! The vault's list (`vulti_core::list_model`): its order, its sections, its
//! search and its folders, by example and on made-up vaults.

mod common;

use common::login;
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::sync::Arc;
use vulti_core::blob::FileRef;
use vulti_core::item::{self, Item};
use vulti_core::list_model::*;
use vulti_core::sites;
use vulti_core::vault::{Entry, PastPassword, SecondFactor};

fn file(id: &str, label: &str, folder: &str) -> Entry {
    let mut e = login(id, "", "", "", 1);
    e.file = Some(FileRef {
        label: label.into(),
        name: format!("{label}.pdf"),
        folder: folder.into(),
        ..Default::default()
    });
    e
}

fn item(id: &str, kind: &str, title: &str, fields: &[(&str, &str)]) -> Entry {
    let mut e = login(id, "", "", "", 1);
    let mut i = Item::default();
    i.kind = kind.into();
    i.title = title.into();
    for (k, v) in fields {
        i.fields.insert((*k).into(), (*v).into());
    }
    e.item = Some(i);
    e
}

fn index(v: &[Entry]) -> Index {
    Index::new(Arc::new(Rows::of(v)), &HashMap::new())
}

fn ask(query: &str, sort: Sort) -> Ask<'_> {
    Ask {
        query,
        sort,
        kind: Kind::All,
        factor: None,
        pill: None,
        used: &[],
    }
}

/// What a screen shows, by id.
fn shown(v: &[Entry], ask: &Ask) -> Vec<String> {
    let rows = index(v).view(ask, None).rows;
    rows.iter().map(|i| v[*i as usize].id.clone()).collect()
}

/// Entries whose title is the text, in list order.
fn in_order(titles: &[&str]) -> Vec<String> {
    let v: Vec<Entry> = titles.iter().map(|t| file(t, t, "")).collect();
    shown(&v, &ask("", Sort::Name))
}

#[test]
fn names_go_by_lower_case_unit_by_unit() {
    let right = [
        "", " a", "10", "9", "Apple", "apple", "Bank", "bank 2", "zoo", "e\u{301}", "Ähre", "é",
        "Ωmega", "Иван", "한", "🫨", "ﬁ", "Ａ",
    ];
    let mut mixed = right.to_vec();
    mixed.reverse();
    // "e" and an accent of its own is under "e", so before "zoo".
    let mut want: Vec<&str> = right.to_vec();
    want.retain(|t| *t != "e\u{301}");
    want.insert(8, "e\u{301}");
    assert_eq!(in_order(&mixed), want);
}

#[test]
fn a_title_is_under_its_first_letter() {
    for (title, letter_) in [
        ("apple", 'A'),
        ("Élan", 'E'),
        ("e\u{301}lan", 'E'),
        ("ÅNGSTRÖM", 'A'),
        ("\u{212B}ngström", 'A'),
        ("łukasz", '#'),
        ("Øyvind", '#'),
        ("ß", 'S'),
        ("ẞ", 'S'),
        ("ﬁle", 'F'),
        ("Ｚoo", 'Z'),
        ("ı", 'I'),
        // Spaces before it do not count, the invisible ones neither.
        ("  bank", 'B'),
        ("\u{200B}bank", 'B'),
        ("\u{FEFF}\u{2028}bank", 'B'),
        // Not letters of a section: shapes, two letters in one, numbers.
        ("①", '#'),
        ("Ⓐ", '#'),
        ("ǆ", '#'),
        ("𝐀", '#'),
        ("7-eleven", '#'),
        ("Иван", '#'),
        ("한", '#'),
        ("🫨", '#'),
        ("\u{200D}a", '#'),
        ("\u{301}a", '#'),
        ("", '#'),
        ("\u{200B}", '#'),
    ] {
        assert_eq!(letter(title) as char, letter_, "{title:?}");
    }
}

/// The tables behind the order: with another compiler, letters newer than
/// the ones below may come to be found under their small letter. If this
/// fails, say so in the release's notes and put the new numbers here.
#[test]
fn the_order_is_this_compilers_unicode() {
    let mut h = 0xcbf2_9ce4_8422_2325u64;
    let mut add = |s: &str| {
        for b in s.bytes().chain([0xFF]) {
            h = (h ^ b as u64).wrapping_mul(0x100_0000_01b3);
        }
    };
    for c in (0..0x11_0000).filter_map(char::from_u32) {
        let s = c.to_string();
        let title = format!("{c}m");
        add(&sites::fold(&s));
        add(&caseless(&s));
        add(sites::trim(&s));
        add(char::from(letter(&title)).to_string().as_str());
    }
    if char::UNICODE_VERSION == (18, 0, 0) {
        assert_eq!(h, 5786168466521231803, "the order of the list changed");
    }
}

#[test]
fn sections_have_a_row_for_each_site_and_entry() {
    let v = vec![
        login("1", "login.bank.com", "zoe", "p", 1),
        login("2", "www.bank.com", "Bob", "p", 2),
        login("3", "bank.com", "", "p", 3),
        login("4", "apple.com", "me", "p", 4),
        login("5", "10.0.0.1", "me", "p", 5),
        item("6", item::CARD, "", &[]),
        file("7", "Élan", ""),
        login("8", "", "lost", "p", 6),
        login("9", "", "lost too", "p", 6),
    ];
    let ix = index(&v);
    let a = ix.view(&ask("", Sort::Name), None);
    assert!(a.long);
    let letters: String = a.sections.iter().map(|s| s.0 as char).collect();
    assert_eq!(letters, "#ABCE");
    let counts: Vec<u32> = a.sections.iter().map(|s| s.1).collect();
    // No site: a row each. The bank's three are one.
    assert_eq!(counts, [3, 1, 1, 1, 1]);
    assert_eq!(a.lines, [7, 8, 4, 3, 2, 5, 6]);
    assert_eq!(a.sites.len(), 1);
    assert_eq!(a.sites[0].shown, "bank.com");
    assert_eq!(a.sites[0].line, 4);
    assert_eq!(a.sites[0].logins, [2, 1, 0]);
    assert_eq!(a.rows, [7, 8, 4, 3, 2, 1, 0, 5, 6]);
    // An item without a title is under the word the app shows.
    let words = HashMap::from([("Card".to_owned(), "Tarjeta".to_owned())]);
    let es = Index::new(Arc::new(Rows::of(&v)), &words).view(&ask("", Sort::Name), None);
    assert_eq!(es.lines, [7, 8, 4, 3, 2, 6, 5]);
    // The site's page: the one used last first, then by username.
    assert_eq!(ix.site("www.bank.com", &[]), [2, 1, 0]);
    assert_eq!(ix.site("bank.com", &[("1".into(), 5)]), [0, 2, 1]);
    assert!(ix.site("nowhere.com", &[]).is_empty());
    assert!(ix.site("", &[]).is_empty());
}

#[test]
fn a_search_finds_what_a_row_shows() {
    let mut texted = login("1", "beta.foreflight.com", "Bob@Mail.example", "hunter2", 1);
    texted.notes = "my notes".into();
    texted.second_factor = Some(SecondFactor {
        method: "sms".into(),
        detail: "+1 555 0100".into(),
    });
    let v = vec![
        texted,
        login("2", "login.bbc.co.uk", "ann", "p", 1),
        login("3", "10.0.0.1", "", "p", 1),
        file("4", "Tax return", "Taxes"),
        item(
            "5",
            item::WIFI,
            "Home",
            &[("ssid", "Vulti5G"), ("password", "kept to itself")],
        ),
    ];
    for (q, ids) in [
        ("", "32154"),
        ("  ", "32154"),
        ("foreflight", "1"),
        ("FORE", "1"),
        // Not the part before the site, nor its ending; with a dot, its start.
        ("beta", ""),
        ("com", ""),
        ("foreflight.c", "1"),
        ("bbc", "2"),
        ("0.0.1", "3"),
        ("bob@", "1"),
        ("5550100", "1"),
        ("555-01", "1"),
        ("555", "1"),
        ("tax return.pdf", "4"),
        ("vulti5g", "5"),
        // Never what a row does not show.
        ("hunter2", ""),
        ("my notes", ""),
        ("kept", ""),
        // By character: another way to write a letter is another text.
        ("\u{200B}", "32154"),
        ("\0", ""),
    ] {
        assert_eq!(shown(&v, &ask(q, Sort::Name)).concat(), ids, "{q:?}");
    }
}

#[test]
fn groups_are_labels_in_menu_order_and_usernames_in_theirs() {
    let mut v = vec![
        login("1", "a.com", "Bob ", "p", 1),
        login("2", "b.com", "bob", "p", 1),
        login("3", "c.com", "é", "p", 1),
        login("4", "d.com", "e\u{301}", "p", 1),
        login("5", "e.com", " ", "p", 1),
    ];
    for (e, l) in v.iter_mut().zip(["other", "Pets", "work", "boat", ""]) {
        e.label = l.into();
    }
    let ix = index(&v);
    let of = |sort| {
        let a = ix.view(&ask("", sort), None);
        assert!(!a.long);
        a.groups
            .into_iter()
            .map(|g| (g.key, g.name, g.count))
            .collect::<Vec<_>>()
    };
    let g = |k: &str, n: &str, c| (k.to_owned(), n.to_owned(), c);
    assert_eq!(
        of(Sort::Label),
        [
            g("work", "work", 1),
            g("boat", "boat", 1),
            g("Pets", "Pets", 1),
            g("other", "other", 1),
            g("", "", 1)
        ]
    );
    // Two ways to write one letter are two usernames.
    assert_eq!(
        of(Sort::Username),
        [
            g("user:bob", "Bob", 2),
            g("user:e\u{301}", "e\u{301}", 1),
            g("user:é", "é", 1),
            g("user:", "", 1)
        ]
    );
}

#[test]
fn retired_logins_have_a_sort_of_their_own() {
    let mut v = vec![
        login("1", "a.com", "", "p", 1),
        login("2", "b.com", "", "p", 9),
        login("3", "c.com", "", "p", 5),
        login("4", "d.com", "", "p", 7),
    ];
    v[0].retired_at = 3;
    v[2].retired_at = 8;
    assert_eq!(shown(&v, &ask("", Sort::Name)).concat(), "24");
    assert_eq!(shown(&v, &ask("", Sort::Newest)).concat(), "24");
    assert_eq!(shown(&v, &ask("", Sort::Retired)).concat(), "31");
    let ix = index(&v);
    assert!(ix.view(&ask("", Sort::Name), None).retired);
    // In a segment's own set they are listed like any other.
    let own = ix.pick(&["1".into(), "2".into(), "gone".into()]);
    assert_eq!(ix.view(&ask("", Sort::Name), Some(&own)).rows, [0, 1]);
}

#[test]
fn the_passwords_side_leaves_files_and_notes_to_the_other() {
    let v = vec![
        login("1", "a.com", "", "p", 1),
        file("2", "Tax", ""),
        item("3", item::NOTE, "Tax note", &[]),
        item("4", item::CARD, "Visa", &[]),
    ];
    let ix = index(&v);
    let with = |query, pill, kind| {
        let a = Ask {
            pill,
            kind,
            ..ask(query, Sort::Name)
        };
        ix.view(&a, None)
    };
    let all = with("", Some(Pill::All), Kind::All);
    assert_eq!(all.rows, [0, 3]);
    assert_eq!(all.counts[Kind::All as usize], 2);
    assert_eq!(with("tax", Some(Pill::All), Kind::All).rows, [2]);
    assert_eq!(with("tax", Some(Pill::Shared), Kind::All).rows, [1, 2]);
    // A kind of the other side is no filter here.
    assert_eq!(with("", Some(Pill::All), Kind::Files).rows, [0, 3]);
    assert_eq!(with("", None, Kind::Files).rows, [1]);
    // The counts stay while a search goes on.
    assert_eq!(with("tax", Some(Pill::All), Kind::All).counts, all.counts);
}

#[test]
fn folders_and_files_go_by_name_whatever_the_case() {
    let v = vec![
        file("1", "b", "Taxes/2024"),
        file("2", "A", "Taxes/2024"),
        file("3", "c", "Year 10"),
        file("4", "É", "taxes"),
        file("5", "z", ""),
    ];
    let ix = index(&v);
    let extra = ["Year 9".to_owned(), "a-b".to_owned(), "a b/c".to_owned()];
    let all = ix.folders(&extra);
    assert_eq!(
        all,
        [
            "a b",
            "a b/c",
            "a-b",
            "taxes",
            "Taxes",
            "Taxes/2024",
            "Year 10",
            "Year 9"
        ]
    );
    assert_eq!(folders_inside("Taxes", all.clone()), ["Taxes/2024"]);
    assert_eq!(ix.files_in("Taxes/2024"), [1, 0]);
    assert_eq!(ix.count_in("Taxes"), 2);
    assert_eq!(ix.count_in(""), 5);
    assert_eq!(ix.files_found("2024"), [1, 0]);
    let to = |i, f: &str| (i, f.to_owned());
    assert_eq!(
        ix.moved("Taxes", "Old"),
        [to(0, "Old/2024"), to(1, "Old/2024")]
    );
    assert_eq!(folder_named("", " a/b ", &all, None), None);
    assert_eq!(
        folder_named("Taxes", "a/b", &all, None).unwrap(),
        "Taxes/a-b"
    );
    assert_eq!(
        folder_named("", "taxes", &all, Some("taxes")).unwrap(),
        "taxes"
    );
}

#[test]
fn a_file_is_named_by_type_and_size() {
    for (name, t) in [
        ("a.pdf", "PDF"),
        ("a b.tar.gz", "GZ"),
        (".x", ""),
        ("a", ""),
        ("a.", ""),
        ("a.my file", "MY FILE"),
    ] {
        assert_eq!(file_type(name), t);
    }
    for (n, s) in [
        (999, "999 B"),
        (1000, "1 KB"),
        (999_499, "999 KB"),
        (999_500, "1,0 MB"),
        (3_950_000, "4,0 MB"),
        (u64::MAX, "18446744073709,6 MB"),
    ] {
        assert_eq!(file_size(n, ","), s);
    }
}

/// Two vaults that differ only in what no row may show are one list: the
/// index cannot hold it, so no answer can.
#[test]
fn no_secret_gets_into_the_list() {
    let vault = |x: &str| {
        let mut l = login("1", "a.com", "bob", x, 1);
        l.notes = x.into();
        l.password_history.push(PastPassword {
            password: x.into(),
            replaced_at: 1,
        });
        l.login_url = Some(format!("https://a.com/{x}"));
        let mut v = vec![l];
        for k in item::kinds() {
            // A card is called by its last four digits.
            let secret = |f: &item::Field| match f.key {
                "number" => format!(
                    "{}4242",
                    if x == "one" {
                        "411111111111"
                    } else {
                        "422222222222"
                    }
                ),
                _ => x.to_owned(),
            };
            let fields: Vec<(&str, String)> = k
                .fields
                .iter()
                .filter(|f| f.secret)
                .map(|f| (f.key, secret(f)))
                .collect();
            let fields: Vec<(&str, &str)> = fields.iter().map(|(k, v)| (*k, v.as_str())).collect();
            assert!(k.kind != item::CARD || !fields.is_empty());
            v.push(item(k.kind, k.kind, "", &fields));
        }
        Rows::of(&v)
    };
    assert!(vault("one") == vault("two"));
}

#[test]
fn a_second_factor_is_filtered_by_where_it_goes() {
    let mut v: Vec<Entry> = (1..8)
        .map(|i| login(&i.to_string(), "a.com", &i.to_string(), "p", 1))
        .collect();
    let goes = [
        ("sms", "+1 555 0100"),
        ("sms", "1 (555) 0100 "),
        ("email", " Me@Mail.example"),
        ("email", "me@mail.example"),
        ("email", ""),
        ("app", "Phone"),
    ];
    for (e, (m, d)) in v.iter_mut().zip(goes) {
        e.second_factor = Some(SecondFactor {
            method: m.into(),
            detail: d.into(),
        });
    }
    v[1].retired_at = 9;
    let ix = index(&v);
    let way = |f: Factor, shown: &str, n| (f, shown.to_owned(), n);
    let want = |a, b, c, d, e| {
        [
            way(Factor::Email(String::new()), "", a),
            way(
                Factor::Email("me@mail.example".into()),
                "me@mail.example",
                b,
            ),
            way(Factor::Number("15550100".into()), "+1 555 0100", c),
            way(Factor::Other, "", d),
            way(Factor::None, "", e),
        ]
    };
    assert_eq!(ix.factors(None), want(1, 2, 1, 1, 1));
    // In a segment's own set a retired login counts.
    let own = ix.pick(&["1".into(), "2".into(), "3".into()]);
    assert_eq!(ix.factors(Some(&own)), want(0, 1, 2, 0, 0));
    for (f, _, n) in ix.factors(None) {
        let a = Ask {
            kind: Kind::Codes,
            factor: Some(f),
            ..ask("", Sort::Name)
        };
        assert_eq!(ix.view(&a, None).rows.len() as u32, n);
    }
}

struct Rng(u64);

impl Rng {
    fn below(&mut self, n: usize) -> usize {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ z >> 30).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ z >> 27).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ z >> 31) % n as u64) as usize
    }
}

const PARTS: &[&str] = &[
    "a",
    "B",
    "z",
    "bank",
    ".com",
    ".",
    "www.",
    "/",
    " ",
    "1",
    "0400 111",
    "10",
    "é",
    "e\u{301}",
    "É",
    "ß",
    "ẞ",
    "ǅ",
    "ǆ",
    "Σ",
    "ς",
    "İ",
    "ı",
    "ﬁ",
    "\u{200B}",
    "\u{FEFF}",
    "\u{2028}",
    "\0",
    "\r\n",
    "שלום",
    "🫨",
    "👨\u{200D}👩",
    "\u{E000}",
    "\u{10FFFF}",
    "한",
    "Ａ",
    "-",
];

fn text(r: &mut Rng) -> String {
    let n = r.below(4);
    (0..n)
        .map(|_| match r.below(12) {
            0 => char::from_u32(r.below(0x11_0000) as u32).map_or_else(String::new, String::from),
            _ => PARTS[r.below(PARTS.len())].to_owned(),
        })
        .collect()
}

fn made_up(r: &mut Rng) -> Vec<Entry> {
    (0..r.below(12))
        .map(|i| {
            let id = i.to_string();
            let mut e = match r.below(6) {
                0 => file(&id, &text(r), &vulti_core::blob::folder_path(&text(r))),
                1 => {
                    let k = item::kinds()[r.below(item::kinds().len())].kind;
                    let mut e = item(&id, k, &text(r), &[]);
                    e.notes = text(r);
                    if k == item::NOTE {
                        let folder = vulti_core::blob::folder_path(&text(r));
                        e.item.as_mut().unwrap().folder = folder;
                    }
                    e
                }
                _ => login(&id, &text(r), &text(r), "p", r.below(4) as u64),
            };
            if r.below(3) == 0 {
                e.label = text(r);
            }
            if e.file.is_none() && e.item.is_none() && r.below(4) == 0 {
                e.second_factor = Some(SecondFactor {
                    method: ["sms", "email", "app"][r.below(3)].into(),
                    detail: text(r),
                });
            }
            e.retired_at = [0, 0, 0, 5][r.below(4)];
            e
        })
        .collect()
}

/// `few` is in the order of `all`.
fn among(few: &[u32], all: &[u32]) -> bool {
    let mut all = all.iter();
    few.iter().all(|i| all.any(|a| a == i))
}

/// Any vault and any question get an answer, and the answers agree. For more
/// cases than the usual few: `VULTI_FUZZ=2000000 cargo test --release`.
#[test]
fn every_vault_has_one_whole_order() {
    let cases: usize = std::env::var("VULTI_FUZZ").map_or(10_000, |n| n.parse().unwrap());
    const SORTS: [Sort; 6] = [
        Sort::Name,
        Sort::Newest,
        Sort::Changed,
        Sort::Label,
        Sort::Username,
        Sort::Retired,
    ];
    let mut r = Rng(11);
    let (mut long, mut hits) = (0, 0);
    for _ in 0..cases {
        let v = made_up(&mut r);
        let ix = index(&v);
        let sort = SORTS[r.below(6)];
        let q = text(&mut r);
        let used: Vec<(String, u64)> = (0..r.below(4))
            .map(|i| (i.to_string(), r.below(3) as u64))
            .collect();
        let (kind, pill) = (
            KINDS[r.below(9)],
            [None, Some(Pill::All), Some(Pill::Shared), Some(Pill::Decoy)][r.below(4)],
        );
        let a = |query| Ask {
            kind,
            pill,
            used: &used,
            ..ask(query, sort)
        };
        let all = ix.view(&a(""), None);
        let found = ix.view(&a(&q), None);

        // Whole: every entry once, whatever the vault's own order.
        let mut turned = v.clone();
        turned.reverse();
        let back = index(&turned).view(&a(""), None);
        let id = |v: &[Entry], rows: &[u32]| -> Vec<String> {
            rows.iter().map(|i| v[*i as usize].id.clone()).collect()
        };
        assert_eq!(id(&v, &all.rows), id(&turned, &back.rows));
        assert_eq!(
            all.rows.iter().collect::<BTreeSet<_>>().len(),
            all.rows.len()
        );
        if kind == Kind::All && pill.is_none() {
            let want = v
                .iter()
                .filter(|e| (e.retired_at != 0) == (sort == Sort::Retired));
            assert_eq!(all.rows.len(), want.count());
        }

        // A search is part of the list, in its order, however it was typed.
        hits += !found.rows.is_empty() as usize;
        if pill.is_none() || pill == Some(Pill::Shared) {
            assert!(among(&found.rows, &all.rows), "{q:?}");
        }
        assert_eq!(found.counts, all.counts);
        let typed = index(&v);
        for (n, _) in q.char_indices() {
            typed.view(&a(&q[..n]), None);
        }
        assert_eq!(
            typed.view(&a(&q), None).rows,
            found.rows,
            "{q:?} letter by letter"
        );

        // Recent is some of what is shown.
        assert!(all.recent.len() <= RECENT_SHOWN);
        assert!(all.recent.iter().all(|i| all.rows.contains(i)));

        // Every row under one letter; every row in one group.
        if all.long {
            long += 1;
            assert_eq!(
                all.sections.iter().map(|s| s.1).sum::<u32>(),
                all.lines.len() as u32
            );
            assert!(all.sections.windows(2).all(|w| w[0].0 < w[1].0));
            let mut under: Vec<u32> = vec![];
            let mut sites: BTreeMap<u32, &SiteRow> =
                all.sites.iter().map(|s| (s.line, s)).collect();
            for (n, i) in all.lines.iter().enumerate() {
                match sites.remove(&(n as u32)) {
                    Some(s) => {
                        assert!(s.logins.len() > 1 && s.logins.contains(i));
                        under.extend(&s.logins);
                    }
                    None => under.push(*i),
                }
            }
            assert!(sites.is_empty());
            under.sort_unstable();
            let mut rows = all.rows.clone();
            rows.sort_unstable();
            assert_eq!(under, rows);
        }
        if matches!(sort, Sort::Label | Sort::Username) {
            assert_eq!(
                all.groups.iter().map(|g| g.count).sum::<u32>(),
                all.rows.len() as u32
            );
            assert_eq!(
                all.groups
                    .iter()
                    .map(|g| &g.key)
                    .collect::<BTreeSet<_>>()
                    .len(),
                all.groups.len()
            );
        }

        // The folders: each file in one, every folder but the top in the one
        // above it, and a move there and back is no move.
        let folders = ix.folders(&[]);
        let whole: BTreeSet<&String> = folders.iter().collect();
        assert_eq!(whole.len(), folders.len());
        let mut walked = vec![];
        let mut files = ix.files_in("").len();
        let mut open = vec![String::new()];
        while let Some(f) = open.pop() {
            for inside in folders_inside(&f, folders.clone()) {
                files += ix.files_in(&inside).len();
                walked.push(inside.clone());
                open.push(inside);
            }
        }
        walked.sort();
        assert_eq!(walked.iter().collect::<BTreeSet<_>>(), whole);
        assert_eq!(files as u32, ix.count_in(""));
        if let Some(from) = folders.first() {
            for (i, to) in ix.moved(from, "Somewhere else") {
                let e = &v[i as usize];
                let was = e.file.as_ref().map(|f| &f.folder);
                let was = was.or(e.item.as_ref().map(|i| &i.folder)).unwrap();
                assert_eq!(folder_moved(&to, "Somewhere else", from), *was);
            }
        }
        for h in [&q, "bank.com"] {
            let s = ix.site(h, &used);
            assert_eq!(s.iter().collect::<BTreeSet<_>>().len(), s.len());
        }
        ix.files_found(&q);
        for (f, _, n) in ix.factors(None) {
            let a = Ask {
                kind: Kind::Codes,
                factor: Some(f),
                ..ask("", Sort::Name)
            };
            assert_eq!(ix.view(&a, None).rows.len() as u32, n);
        }
        file_type(&q);
    }
    assert!(long > cases / 50 && hits > cases / 10, "{long} {hits}");
}
