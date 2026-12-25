//! Reading an ID from a photo of it (`SPEC.md` 6.16): the platforms find
//! the text (passport lines) or the barcode (a driver's licence) in the
//! photo; this turns what they found into the ID kind's fields, the same
//! on every app.
//!
//! - **Machine-readable zone** (passports, most ID cards, ICAO 9303): the
//!   two or three lines of capitals, digits and `<` at the bottom of the
//!   photo page. TD3 (passport, 2 × 44), TD2 (2 × 36) and TD1 (ID card,
//!   3 × 30). Every check digit must pass (the number's, the birth date's,
//!   the expiry's, the optional field's and the last, over all of them), so
//!   a misread line gives nothing rather than a wrong number. Letters are
//!   mended only where a zone has digits; a number that fails its digit is
//!   read only as the page also prints it.
//! - **AAMVA barcode** (the PDF417 on the back of a US or Canadian driver's
//!   licence or state ID): its `DAQ` (number), names, `DBA` / `DBD` (expiry,
//!   issue) and `DAJ` / `DCG` (state, country).
//! - **A licence's printed front** (Australia and others with no barcode the
//!   app can read): the labelled number, expiry and issue date, the state
//!   or territory, and the name in capitals near the top. Nothing is checked
//!   here, so the user is asked to check what was found.
//!
//! Each ID found is named for its list row, "<first name> <kind> <issuer>"
//! ("AJ Passport AUS", "AJ Driver's licence NT"), for the form to use when
//! its Name is empty.
//!
//! Nothing here sees the photo itself, and nothing is kept: the fields go
//! into the form, and the user saves them. The copies made on the way are
//! wiped; the caller wipes the lines it gave and the [`Item`] it got.

use crate::item::{Item, IDENTITY};
use std::collections::BTreeMap;
use std::fmt::Write;
use zeroize::{Zeroize, Zeroizing};

/// A copy of some of the ID's text, wiped when it is dropped. Made with room
/// for all of it, so that growing leaves no part behind.
type Text = Zeroizing<String>;
/// A zone's line: capitals, digits and `<`.
type Line = Zeroizing<Vec<u8>>;

/// The ID fields in a photo's text lines (as the platform's text reader
/// gave them, any order, with whatever else the photo showed), from its
/// machine-readable zone. `None` when no zone passes its check digits.
pub fn from_mrz_lines<S: AsRef<str>>(lines: &[S]) -> Option<Item> {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs());
    from_mrz_lines_at(lines, now)
}

/// [`from_mrz_lines`] at the time `now` (seconds since 1970, UTC), which a
/// two-digit year's century is counted from. An earlier time than 2026 is a
/// clock that is not set, and is taken as 1 January 2026.
pub fn from_mrz_lines_at<S: AsRef<str>>(lines: &[S], now: u64) -> Option<Item> {
    from_mrz_lines_fields(lines, civil(now.max(1_767_225_600))).map(named)
}

fn from_mrz_lines_fields<S: AsRef<str>>(lines: &[S], today: Day) -> Option<Item> {
    // Each line as a zone line could be: capitals, digits and fillers only.
    let zone: Vec<Line> = lines
        .iter()
        .filter(|l| l.as_ref().len() >= 25)
        .map(|l| clean_line(l.as_ref()))
        .filter(|l| l.len() >= 25)
        .collect();
    if zone.len() < 2 {
        return None;
    }
    let printed = printed_numbers(lines);
    for i in 0..zone.len() - 1 {
        let (l1, l2, l3) = (&zone[i], &zone[i + 1], zone.get(i + 2));
        if let Some(mut item) = two_line_zone(l1, l2, today).or_else(|| td1(l1, l2, l3?, today)) {
            // G and 6, L and 1 pass the same check digit: when the page has
            // the number the other way, neither is known to be right.
            let number = item.field("number").as_bytes();
            let mut places = Zeroizing::new([b'<'; 9]);
            let contradicted = number.len() <= 9 && {
                places[..number.len()].copy_from_slice(number);
                printed_like(&printed, &*places)
                    .any(|w| *w != *places && check_digit(w) == check_digit(&*places))
            };
            if contradicted {
                item.fields.values_mut().for_each(Zeroize::zeroize);
                return None;
            }
            return Some(item);
        }
    }
    // A number that fails its digit is read when the page also has it in
    // print, passing that digit, and the two differ only in what a reader
    // confuses. (A guess that passes would be a wrong number one time in ten.)
    for i in 0..zone.len() - 1 {
        let (l1, l2) = (&zone[i], &zone[i + 1]);
        for number in printed_like(&printed, &l2[..9]) {
            let l2 = with_number(l2, 0, number);
            if let Some(item) = two_line_zone(l1, &l2, today) {
                return Some(item);
            }
        }
        let Some(l3) = zone.get(i + 2) else { continue };
        for number in printed_like(&printed, &l1[5..14]) {
            if let Some(item) = td1(&with_number(l1, 5, number), l2, l3, today) {
                return Some(item);
            }
        }
    }
    None
}

/// A document number in its nine places, fillers after it.
type Number = [u8; 9];

/// The page's words that could be a document number (5 to 9 letters and
/// digits), sorted by what they are with a reader's confusions evened out.
fn printed_numbers<S: AsRef<str>>(lines: &[S]) -> Zeroizing<Vec<Number>> {
    let words = || {
        lines
            .iter()
            .flat_map(|l| l.as_ref().split_whitespace())
            .map(|w| w.trim_matches(|c: char| c.is_ascii_punctuation()))
            .filter(|w| (5..=9).contains(&w.len()))
            .filter(|w| w.bytes().all(|c| c.is_ascii_alphanumeric()))
    };
    let mut out = Zeroizing::new(Vec::with_capacity(words().count()));
    out.extend(words().map(|w| {
        let mut number = [b'<'; 9];
        number[..w.len()].copy_from_slice(w.as_bytes());
        number.make_ascii_uppercase();
        number
    }));
    out.sort_unstable_by_key(|w| (evened(w), *w));
    out.dedup();
    out
}

/// A number with each letter a reader takes for a digit as that digit.
fn evened(number: &[u8]) -> Number {
    std::array::from_fn(|i| digit_of(number[i]))
}

/// The printed numbers that a reader could have taken for `number`, or it
/// for one of them; four at most.
fn printed_like<'a>(printed: &'a [Number], number: &[u8]) -> impl Iterator<Item = &'a Number> {
    let key = evened(number);
    let from = printed.partition_point(|w| evened(w) < key);
    printed[from..]
        .iter()
        .take(4)
        .take_while(move |w| evened(*w) == key)
}

/// `line` with `number` in the nine places from `at`.
fn with_number(line: &[u8], at: usize, number: &Number) -> Line {
    let mut line = line.to_vec();
    line[at..at + 9].copy_from_slice(number);
    line.into()
}

/// More than any PDF417 barcode holds: 2,710 characters at most.
const BARCODE_MAX: usize = 8_192;

/// The ID fields in a driver's licence barcode's text (AAMVA, starting
/// `@` / `ANSI ` or `AAMVA`). `None` for any other text or one with no
/// licence number.
pub fn from_aamva(text: &str) -> Option<Item> {
    from_aamva_fields(text).map(named)
}

fn from_aamva_fields(text: &str) -> Option<Item> {
    let is_header =
        |l: &[u8]| l.windows(4).any(|w| w == b"ANSI") || l.windows(5).any(|w| w == b"AAMVA");
    if text.len() > BARCODE_MAX || !is_header(&text.as_bytes()[..text.len().min(40)]) {
        return None;
    }
    let mut data: BTreeMap<&str, &str> = BTreeMap::new();
    let mut header = false;
    // Elements are a three-letter id and a value, one per line.
    for raw in text.split(['\n', '\r', '\u{1e}']) {
        let mut line = raw.trim();
        // The header line ("ANSI 636014…DL00410288…DLDAQ…"), the first that
        // names the format: the first subfile marker followed by an element
        // starts the first element. The header's version, count, offsets and
        // lengths are not read, so wrong ones do no harm.
        if !header && is_header(line.as_bytes()) {
            header = true;
            // Compared as bytes: a letter beyond ASCII is two or more of them.
            let marker = |w: &[u8]| matches!(&w[..2], b"DL" | b"ID") && is_element(&w[2..]);
            if let Some(i) = line.as_bytes().windows(5).position(marker) {
                line = &line[i + 2..];
            }
        }
        if let Some(key) = line
            .get(..3)
            .filter(|k| line.len() > 3 && is_element(k.as_bytes()))
        {
            let value = line[3..].trim();
            if !value.is_empty() && !value.eq_ignore_ascii_case("NONE") {
                data.entry(key).or_insert(value);
            }
        }
    }
    let get = |id: &str| data.get(id).copied();
    let number = get("DAQ")?;
    let (given, family) = (get("DAC").or(get("DCT")), get("DCS"));
    let (first, middle, last) = match get("DAA").filter(|_| given.is_none() || family.is_none()) {
        // Version 1: "DAA" is LAST,FIRST,MIDDLE.
        Some(full) => {
            let (last, rest) = full.split_once(',').unwrap_or((full, ""));
            let (first, middle) = rest.split_once(',').unwrap_or((rest, ""));
            (first, middle, last)
        }
        // One of them alone is the whole name of someone with one name.
        None => (
            given.unwrap_or(""),
            get("DAD").unwrap_or(""),
            family.unwrap_or(""),
        ),
    };
    let mut name = room_for(first.len() + middle.len() + last.len() + 2);
    for word in [first, middle, last]
        .iter()
        .flat_map(|p| p.split(|c: char| c == ',' || c.is_whitespace()))
        .filter(|w| !w.is_empty())
    {
        if !name.is_empty() {
            name.push(' ');
        }
        push_title_case(&mut name, word);
    }
    let issuer = match (get("DAJ"), get("DCG")) {
        (Some(state), Some(country)) => [state, country].join(", "),
        (state, country) => state.or(country).unwrap_or("").to_owned(),
    };
    let mut fields = BTreeMap::new();
    fields.insert("document".to_owned(), "Driver's licence".to_owned());
    put(&mut fields, "name", name);
    put(&mut fields, "number", number.to_owned());
    put(&mut fields, "issuer", issuer);
    for (key, id) in [("birth", "DBB"), ("issued", "DBD"), ("expires", "DBA")] {
        put(&mut fields, key, iso(get(id).and_then(aamva_date)));
    }
    Some(Item {
        kind: IDENTITY.to_owned(),
        title: String::new(),
        fields,
        folder: String::new(),
    })
}

/// The ID fields printed on a card (its text reader's lines, top to bottom,
/// [front] and [back]): a Medicare card's number, reference number, name and
/// "Valid to"; else a driver's licence's number and dates after their labels
/// ("Licence No", "Expiry", "Issued"), its state or territory and name; else
/// any other card's labelled number, expiry and name. The name is read from
/// the front only. `None` when no number or expiry is found.
pub fn from_printed_text<S: AsRef<str>>(front: &[S], back: &[S]) -> Option<Item> {
    from_printed_text_fields(front, back).map(named)
}

fn from_printed_text_fields<S: AsRef<str>>(front: &[S], back: &[S]) -> Option<Item> {
    let mut all = Vec::with_capacity(front.len() + back.len());
    all.extend(front.iter().filter_map(|l| capitals(l.as_ref())));
    let fronts = all.len();
    all.extend(back.iter().filter_map(|l| capitals(l.as_ref())));
    let front = &all[..fronts];
    if all.iter().any(|l| l.contains("MEDICARE")) {
        return medicare(front, &all);
    }
    if all
        .iter()
        .any(|l| l.contains("LICENCE") || l.contains("LICENSE"))
    {
        return licence(front, &all);
    }
    other_card(front, &all)
}

/// A line in capitals, one space between its words; `None` when it has none.
fn capitals(line: &str) -> Option<Text> {
    let ascii = line.is_ascii();
    let mut out = Zeroizing::new(if ascii {
        String::with_capacity(line.len())
    } else {
        room_for(line.len())
    });
    for w in line.split_whitespace() {
        if !out.is_empty() {
            out.push(' ');
        }
        if ascii {
            out.push_str(w);
        } else {
            out.extend(w.chars().flat_map(char::to_uppercase));
        }
    }
    out.make_ascii_uppercase();
    (!out.is_empty()).then_some(out)
}

/// Room for `len` bytes in another case: at most three times as many.
fn room_for(len: usize) -> String {
    String::with_capacity(len * 3)
}

/// A driver's licence's printed text ([upper]: both sides, capitals).
fn licence(front: &[Text], upper: &[Text]) -> Option<Item> {
    let earliest = upper.iter().flat_map(|l| dates(l)).min();
    let latest = upper.iter().flat_map(|l| dates(l)).max();
    let number = labelled(
        upper,
        &[
            "LICENCE NO",
            "LICENSE NO",
            "LICENCE NUMBER",
            "LICENSE NUMBER",
            "LIC NO",
            "LICENCE #",
            "DL NO",
        ],
        licence_number,
    );
    let expires = labelled(
        upper,
        &["EXPIRY", "EXPIRES", "EXP DATE", "EXP"],
        printed_date,
    )
    .or_else(|| {
        // No label read: the latest date printed, if it is too late to be a
        // licence holder's birth date (the birth date is the earliest).
        let several = upper.iter().flat_map(|l| dates(l)).nth(1).is_some();
        latest.filter(|d| several || d.0 >= 2015)
    });
    if number.is_none() && expires.is_none() {
        return None;
    }
    let issued = labelled(
        upper,
        &["DATE OF ISSUE", "ISSUE DATE", "ISSUED"],
        printed_date,
    );
    // The birth date: the earliest date printed, when it is more than fifteen
    // years before the latest (an issue date is not: no licence runs longer);
    // it is not the expiry found.
    let born =
        earliest.filter(|&(y, m, d)| latest > Some((y + 15, m, d)) && expires != Some((y, m, d)));
    let mut fields = BTreeMap::new();
    fields.insert("document".to_owned(), "Driver's licence".to_owned());
    put(&mut fields, "name", printed_name(front));
    put(&mut fields, "birth", iso(born));
    put(&mut fields, "number", take(number));
    put(&mut fields, "issuer", printed_issuer(upper));
    put(&mut fields, "issued", iso(issued));
    put(&mut fields, "expires", iso(expires));
    Some(Item {
        kind: IDENTITY.to_owned(),
        title: String::new(),
        fields,
        folder: String::new(),
    })
}

/// A Medicare card: its 10-digit number (4, 5, 1) with the holder's
/// reference number ("1234 56789 0, IRN 1"), the name after that reference
/// number, and "Valid to" (a month: its last day).
fn medicare(front: &[Text], all: &[Text]) -> Option<Item> {
    let mut number = all.iter().find_map(|l| {
        let only_number = l.bytes().all(|c| c.is_ascii_digit() || c == b' ');
        if !only_number || digit_count(l) != 10 {
            return None;
        }
        // With room for the reference number.
        let mut out = Zeroizing::new(String::with_capacity(19));
        for c in l.chars().filter(char::is_ascii_digit) {
            if matches!(out.len(), 4 | 10) {
                out.push(' ');
            }
            out.push(c);
        }
        Some(out)
    });
    // "1 SAM PLE": the reference number (a text reader may give "I" or "l" for 1) and the name.
    let holder = front.iter().find_map(|l| {
        let (irn, name) = l.split_once(' ')?;
        let irn = match irn {
            "I" | "L" | "|" => "1",
            d if d.len() == 1 && d.chars().all(|c| c.is_ascii_digit()) => d,
            _ => return None,
        };
        let name_ok = name
            .chars()
            .all(|c| c.is_ascii_uppercase() || " -'".contains(c))
            && name.split_whitespace().any(|w| w.len() >= 2);
        name_ok.then_some((irn, name))
    });
    let expires = labelled(all, &["VALID TO", "VALID THRU", "EXPIRES"], month_end);
    if number.is_none() && expires.is_none() {
        return None;
    }
    let mut fields = BTreeMap::new();
    fields.insert("document".to_owned(), "Medicare card".to_owned());
    if let (Some(n), Some((irn, _))) = (&mut number, holder) {
        n.push_str(", IRN ");
        n.push_str(irn);
    }
    let name = holder.map(|(_, n)| name_case(n)).unwrap_or_default();
    put(&mut fields, "number", take(number));
    put(&mut fields, "name", name);
    put(&mut fields, "issuer", "AUS".to_owned());
    put(&mut fields, "expires", iso(expires));
    Some(Item {
        kind: IDENTITY.to_owned(),
        title: String::new(),
        fields,
        folder: String::new(),
    })
}

/// Any other card (a concession or health card, a membership card): a
/// labelled number, else the first long run of digits; a labelled expiry
/// (a date or a month); the name from the front.
fn other_card(front: &[Text], all: &[Text]) -> Option<Item> {
    let number = labelled(
        all,
        &["CARD NUMBER", "CARD NO", "CRN", "NUMBER", "NO"],
        card_number,
    )
    .or_else(|| front.iter().find_map(|l| card_number(l)));
    // A payment card's number (Card is its own kind): not an ID.
    if number.as_ref().is_some_and(|n| is_payment_number(n)) {
        return None;
    }
    let expires = labelled(
        all,
        &[
            "VALID TO",
            "VALID THRU",
            "VALID UNTIL",
            "EXPIRY",
            "EXPIRES",
            "EXP",
        ],
        |s| printed_date(s).or_else(|| month_end(s)),
    );
    if number.is_none() && expires.is_none() {
        return None;
    }
    let mut fields = BTreeMap::new();
    fields.insert("document".to_owned(), "ID card".to_owned());
    put(&mut fields, "name", printed_name(front));
    put(&mut fields, "number", take(number));
    put(&mut fields, "issuer", printed_issuer(all));
    put(&mut fields, "expires", iso(expires));
    Some(Item {
        kind: IDENTITY.to_owned(),
        title: String::new(),
        fields,
        folder: String::new(),
    })
}

/// 13 to 19 digits that pass the Luhn check, as a payment card's number.
fn is_payment_number(n: &str) -> bool {
    if !(13..=19).contains(&digit_count(n)) || n.bytes().any(|c| c.is_ascii_alphabetic()) {
        return false;
    }
    let digits = n.bytes().rev().filter(u8::is_ascii_digit).map(value);
    let sum: u32 = digits
        .enumerate()
        .map(|(i, x)| match x * (1 + i as u32 % 2) {
            x if x > 9 => x - 9,
            x => x,
        })
        .sum();
    sum.is_multiple_of(10)
}

/// A number found, as the item takes it.
fn take(number: Option<Text>) -> String {
    number
        .map(|mut n| std::mem::take(&mut *n))
        .unwrap_or_default()
}

fn digit_count(s: &str) -> usize {
    s.bytes().filter(u8::is_ascii_digit).count()
}

/// A card number at the start of [s]: digits (in groups, maybe a letter at
/// the end, as "123 456 789A"), 6 to 20 of them, and not a date.
fn card_number(s: &str) -> Option<Text> {
    if printed_date(s).is_some() || month_end(s).is_some() {
        return None;
    }
    // The words' length, one space after each (as `capitals` leaves them).
    let mut end = 0;
    for w in s.split(' ') {
        let number = w
            .strip_suffix(|c: char| c.is_ascii_uppercase())
            .unwrap_or(w);
        if number.is_empty() || !number.bytes().all(|c| c.is_ascii_digit()) {
            break;
        }
        end += w.len() + 1;
    }
    let out = s.get(..end.saturating_sub(1))?;
    (6..=20)
        .contains(&digit_count(out))
        .then(|| out.to_owned().into())
}

/// A month at the start of [s] (`MM/YYYY` or `MM/YY`, as a card's "Valid
/// to"), as its last day.
fn month_end(s: &str) -> Option<Day> {
    let w = s.split_whitespace().next()?;
    let (m, y) = w.split_once(['/', '-'])?;
    let m: u32 = m.parse().ok()?;
    let y: u32 = match y.len() {
        2 => 2000 + y.parse::<u32>().ok()?,
        4 => y.parse().ok()?,
        _ => return None,
    };
    ymd(y, m, last_day(y, m))
}

/// The last day of a month: 0 for a month that is not one.
fn last_day(y: u32, m: u32) -> u32 {
    let leap = (y.is_multiple_of(4) && !y.is_multiple_of(100)) || y.is_multiple_of(400);
    match m {
        2 if leap => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        1..=12 => 31,
        _ => 0,
    }
}

/// A date, if it is a day of the calendar in the years 1900 to 2199.
fn ymd(y: u32, m: u32, d: u32) -> Option<Day> {
    ((1900..2200).contains(&y) && (1..=last_day(y, m)).contains(&d)).then_some((y, m, d))
}

/// A date as YYYY-MM-DD, empty for none.
fn iso(day: Option<Day>) -> String {
    let mut out = String::new();
    if let Some((y, m, d)) = day {
        out.reserve_exact(10);
        let _ = write!(out, "{y:04}-{m:02}-{d:02}");
    }
    out
}

/// The first value [read] finds after one of [labels]: on the label's line
/// after it, else on the next line.
fn labelled<T>(lines: &[Text], labels: &[&str], read: fn(&str) -> Option<T>) -> Option<T> {
    for label in labels {
        for (i, line) in lines.iter().enumerate() {
            let Some(end) = find_label(line, label) else {
                continue;
            };
            let after = line[end..].trim_start_matches(|c: char| !c.is_ascii_alphanumeric());
            if let Some(v) = read(after) {
                return Some(v);
            }
            // The value under the label: the next line, or the one after when
            // another label sits between (two labels side by side, read as two lines).
            for next in lines.iter().skip(i + 1).take(2) {
                if let Some(v) = read(next) {
                    return Some(v);
                }
            }
        }
    }
    None
}

/// Where [label] ends in [line]: as whole words, else (a label of six or
/// more letters) with its spaces lost or one letter misread, as a text
/// reader gives "LICENCENO" or "LICENDE NO" for "LICENCE NO".
fn find_label(line: &str, label: &str) -> Option<usize> {
    if let Some(at) = find_word(line, label) {
        return Some(at + label.len());
    }
    let letters = || label.bytes().filter(|&c| c != b' ');
    if letters().count() < 6 {
        return None;
    }
    // From each letter that is the label's first and starts a word.
    let mut before = ' ';
    for (start, c) in line.char_indices().filter(|(_, c)| !c.is_whitespace()) {
        if !before.is_alphabetic() && c == label.as_bytes()[0] as char {
            let mut read = line[start..]
                .char_indices()
                .filter(|(_, c)| !c.is_whitespace());
            let (mut misses, mut end) = (0, None);
            for want in letters() {
                end = read.next().map(|(i, c)| {
                    misses += usize::from(c != want as char);
                    start + i + c.len_utf8()
                });
                if end.is_none() || misses > 1 {
                    end = None;
                    break;
                }
            }
            if end.is_some() {
                return end;
            }
        }
        before = c;
    }
    None
}

/// Where [word] starts in [line] as a whole word (not inside another).
fn find_word(line: &str, word: &str) -> Option<usize> {
    let mut from = 0;
    while let Some(i) = line[from..].find(word).map(|i| i + from) {
        let letter = |at: usize| line.as_bytes().get(at).is_some_and(u8::is_ascii_alphabetic);
        if !(i > 0 && letter(i - 1) || letter(i + word.len())) {
            return Some(i);
        }
        from = i + word.len();
    }
    None
}

/// A licence number in [s]: its first word of 4–15 letters and digits with at least 4 digits.
fn licence_number(s: &str) -> Option<Text> {
    if printed_date(s).is_some() {
        return None;
    }
    // The first word that looks like one: a name's initials ("AJ") may come first on the line.
    s.split_whitespace().find_map(|w| {
        let token = || w.chars().filter(char::is_ascii_alphanumeric);
        (digit_count(w) >= 4 && token().count() <= 15).then(|| {
            let mut out = String::with_capacity(15);
            out.extend(token());
            out.into()
        })
    })
}

const MONTHS: [&str; 12] = [
    "JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC",
];

/// The first date in [s] (`DD MMM YYYY`, `DD-MM-YYYY`, `DD/MM/YYYY`,
/// `DD.MM.YYYY` or `YYYY-MM-DD`).
fn printed_date(s: &str) -> Option<Day> {
    dates(s).next()
}

/// The dates in [s] (in capitals), each of three words one after another.
fn dates(s: &str) -> impl Iterator<Item = Day> + '_ {
    let mut words = s
        .split(|c: char| c.is_whitespace() || matches!(c, '-' | '/' | '.' | ','))
        .filter(|w| !w.is_empty());
    let mut three = [words.next(), words.next(), words.next()];
    std::iter::from_fn(move || loop {
        let [Some(a), b @ Some(m), c @ Some(z)] = three else {
            return None;
        };
        let found = date_of(a, m, z);
        three = match found {
            Some(_) => [words.next(), words.next(), words.next()],
            None => [b, c, words.next()],
        };
        if found.is_some() {
            return found;
        }
    })
}

/// The date three words make: the year first, else last.
fn date_of(a: &str, b: &str, c: &str) -> Option<Day> {
    // A word's digits, ignoring what is stuck to them ("2031(A)" is 2031).
    let num = |w: &str| {
        let from = w.bytes().position(|c| c.is_ascii_digit())?;
        let w = &w.as_bytes()[from..];
        let len = w.iter().take_while(|c| c.is_ascii_digit()).count();
        (len <= 4).then(|| w[..len].iter().fold(0, |n, &c| n * 10 + value(c)))
    };
    // A year a mark has turned into 26xx: the card's own century.
    let year = |y: u32| {
        if (2100..3000).contains(&y) {
            2000 + y % 100
        } else {
            y
        }
    };
    let month = |w: &str| {
        let named = || MONTHS.iter().position(|m| w.starts_with(m));
        num(w).or_else(|| named().map(|i| i as u32 + 1))
    };
    let last = num(c)?;
    if a.len() == 4 {
        ymd(year(num(a)?), month(b)?, last)
    } else if last >= 1000 {
        ymd(year(last), month(b)?, num(a)?)
    } else {
        None
    }
}

/// The state or territory (Australia), as `NSW, AUS`.
fn printed_issuer(lines: &[Text]) -> String {
    const STATES: [(&str, &str); 8] = [
        ("NEW SOUTH WALES", "NSW"),
        ("VICTORIA", "VIC"),
        ("QUEENSLAND", "QLD"),
        ("WESTERN AUSTRALIA", "WA"),
        ("SOUTH AUSTRALIA", "SA"),
        ("TASMANIA", "TAS"),
        ("AUSTRALIAN CAPITAL TERRITORY", "ACT"),
        ("NORTHERN TERRITORY", "NT"),
    ];
    let mut text = Text::new(String::with_capacity(
        lines.iter().map(|l| l.len() + 1).sum(),
    ));
    for line in lines {
        text.push_str(line);
        text.push(' ');
    }
    for (name, code) in STATES {
        if text.contains(name) {
            return format!("{code}, AUS");
        }
    }
    // The name misread: the state in the address ("VIC 3116") or the roads authority.
    let postcode = |w: &str| w.len() == 4 && digit_count(w) == 4;
    let coded = |code: &str| {
        let mut last = "";
        text.split_whitespace()
            .any(|w| std::mem::replace(&mut last, w) == code && postcode(w))
    };
    for (_, code) in STATES {
        if coded(code) || (code == "VIC" && text.contains("VICROADS")) {
            return format!("{code}, AUS");
        }
    }
    if text.contains("AUSTRALIA") {
        "AUS".to_owned()
    } else {
        String::new()
    }
}

/// Street words: an address line is not the name.
const STREET: [&str; 18] = [
    "RD", "ROAD", "ST", "STREET", "AVE", "AVENUE", "DR", "DRIVE", "CT", "COURT", "PL", "PLACE",
    "CRES", "HWY", "LANE", "LN", "WAY", "PDE",
];

/// The name: the first line or two of only capital letters (one to four
/// words each) that is not a heading or a label.
fn printed_name(lines: &[Text]) -> String {
    const NOT_NAME: [&str; 33] = [
        "PASSPORT",
        "PASSEPORT",
        "LICENCE",
        "LICENSE",
        "DRIVER",
        "AUSTRALIA",
        "WALES",
        "VICTORIA",
        "QUEENSLAND",
        "TASMANIA",
        "TERRITORY",
        "CLASS",
        "EXPIRY",
        "BIRTH",
        "DATE",
        "ISSUE",
        "ADDRESS",
        "CONDITIONS",
        "CARD",
        "NUMBER",
        "SIGNATURE",
        "GOVERNMENT",
        "TRANSPORT",
        "ROADS",
        "PROVISIONAL",
        "LEARNER",
        "ENDORSEMENT",
        "SURNAME",
        "GIVEN",
        "MOTOR",
        "VEHICLE",
        "REGISTRY",
        "NORTHERN",
    ];
    let is_name = |l: &str| {
        l.bytes()
            .all(|c| c.is_ascii_uppercase() || matches!(c, b' ' | b'-' | b'\''))
            && (1..=4).contains(&l.split_whitespace().count())
            && l.bytes().filter(u8::is_ascii_uppercase).count() >= 2
            && !l.split_whitespace().any(|w| {
                NOT_NAME.iter().any(|n| w.starts_with(n))
                    || MONTHS.contains(&w)
                    || ["NO", "DL", "OF", "THE", "AND"].contains(&w)
                    || STREET.contains(&w)
            })
    };
    // The first name line, joined with the next when that is one too; lone
    // codes ("LR MR": licence classes) are not a name, so some word has
    // three letters or more.
    let long = |n: &str| n.split_whitespace().any(|w| w.len() >= 3);
    for (i, line) in lines.iter().enumerate() {
        if !is_name(line) {
            continue;
        }
        let words = |l: &str| l.split_whitespace().count();
        let next = lines
            .get(i + 1)
            .filter(|l| is_name(l) && words(line) + words(l) <= 4)
            .map_or("", |l| l.as_str());
        if long(line) || long(next) {
            return name_case(&Text::new([line.as_str(), next].join(" ")));
        }
    }
    String::new()
}

/// A name in capitals as written: each word capitalised, initials ("AJ") kept in capitals.
fn name_case(name: &str) -> String {
    let mut out = room_for(name.len());
    for w in name.split_whitespace() {
        if !out.is_empty() {
            out.push(' ');
        }
        push_name(&mut out, w);
    }
    out
}

fn push_name(out: &mut String, word: &str) {
    if word.len() <= 3 && !word.chars().any(|c| "AEIOUY".contains(c)) {
        out.push_str(word);
    } else {
        push_title_case(out, word);
    }
}

/// [item] with its title: the holder's first name, the kind of document and
/// the issuer (a state's code when it has one: "NT", not "NT, AUS"), from
/// what was found.
fn named(mut item: Item) -> Item {
    item.title = item.id_name();
    item
}

/// An element's id: `D` and two capitals. (None is `DL…`: that is a marker.)
fn is_element(id: &[u8]) -> bool {
    id.len() == 3 && id[0] == b'D' && id[1] != b'L' && id.iter().all(u8::is_ascii_uppercase)
}

/// An AAMVA date: `MMDDCCYY` (US) or `CCYYMMDD` (Canada).
fn aamva_date(d: &str) -> Option<Day> {
    if digit_count(d) != 8 {
        return None;
    }
    let digits = d.bytes().filter(u8::is_ascii_digit);
    let n = digits.fold(0, |n, c| n * 10 + value(c));
    ymd(n % 10_000, n / 1_000_000, n / 10_000 % 100)
        .or_else(|| ymd(n / 10_000, n / 100 % 100, n % 100))
}

fn put(fields: &mut BTreeMap<String, String>, key: &str, value: String) {
    if !value.is_empty() {
        fields.insert(key.to_owned(), value);
    }
}

/// A text reader's line as a zone line: capitals, digits and `<`, with the
/// usual misreadings of `<` mended and spaces dropped.
fn clean_line(line: &str) -> Line {
    let mut out = Line::new(Vec::with_capacity(line.len()));
    out.extend(line.chars().filter_map(|c| {
        match c {
            '«' | '‹' | '〈' | '(' | '[' | '{' | '<' => Some(b'<'),
            c => c
                .is_ascii_alphanumeric()
                .then(|| c.to_ascii_uppercase() as u8),
        }
    }));
    out
}

/// `line` made exactly `len` long: cut, or filled with `<` (a reader often
/// drops the fillers at the end).
fn fit(line: &[u8], len: usize) -> Option<Line> {
    if line.len() + 3 < len || line.len() > len + 2 {
        return None;
    }
    let mut s = Line::new(Vec::with_capacity(len));
    s.extend_from_slice(&line[..line.len().min(len)]);
    s.resize(len, b'<');
    Some(s)
}

/// What a line that ends in a check digit can have been, `len` long: itself;
/// or cut; or with the fillers a reader lost or added put right in one run
/// of them, from `from` on. Its digits say which.
fn fits(line: &[u8], len: usize, from: usize) -> Vec<Line> {
    let mut out = Vec::new();
    if line.len() + 3 < len || line.len() > len + 2 {
        return out;
    }
    if line.len() >= len {
        out.push(line[..len].to_vec().into());
    }
    let mut at = from;
    while line.len() != len && at < line.len() {
        let run = line[at..].iter().take_while(|&&c| c == b'<').count();
        let rest = line.len() - run;
        if run > 0 && rest <= len {
            let mut s = Line::new(Vec::with_capacity(len));
            s.extend_from_slice(&line[..at]);
            s.resize(at + len - rest, b'<');
            s.extend_from_slice(&line[at + run..]);
            out.push(s);
        }
        at += run.max(1);
    }
    out
}

fn value(c: u8) -> u32 {
    match c {
        b'0'..=b'9' => (c - b'0') as u32,
        b'A'..=b'Z' => (c - b'A') as u32 + 10,
        _ => 0,
    }
}

/// The check digit ICAO 9303 gives a field: weights 7, 3, 1.
fn check_digit<'a>(field: impl IntoIterator<Item = &'a u8>) -> u8 {
    let sum: u32 = field
        .into_iter()
        .zip([7, 3, 1].iter().cycle())
        .map(|(&c, w)| value(c) * w)
        .sum();
    b'0' + (sum % 10) as u8
}

/// A letter a reader confuses with a digit, as that digit.
fn digit_of(c: u8) -> u8 {
    match c {
        b'O' | b'D' | b'Q' => b'0',
        b'I' | b'L' => b'1',
        b'Z' => b'2',
        b'S' => b'5',
        b'G' => b'6',
        b'B' => b'8',
        c => c,
    }
}

/// Mends letters where a zone has only digits (dates and check digits).
fn mend(s: &mut [u8]) {
    for c in s {
        *c = digit_of(*c);
    }
}

fn trim_fillers(s: &[u8]) -> &[u8] {
    let end = s.iter().rposition(|&c| c != b'<').map_or(0, |i| i + 1);
    &s[..end]
}

/// Whether a date (`YYMMDD`, a part not known left as fillers) passes the
/// check digit after it.
fn date_checks(field: &[u8]) -> bool {
    field[..6].iter().all(|c| c.is_ascii_digit() || *c == b'<')
        && check_digit(&field[..6]) == field[6]
}

/// Whether a passport's optional field passes the check digit after it,
/// which can be a filler when the field is empty.
fn optional_checks(field: &[u8]) -> bool {
    let (field, digit) = (&field[..14], field[14]);
    check_digit(field) == digit || (digit == b'<' && trim_fillers(field).is_empty())
}

/// A number over nine characters goes on in the optional field `more`, up to
/// a filler: the last character there is the check digit of all of it.
fn long_number(more: &[u8]) -> &[u8] {
    more.split(|&c| c == b'<').next().unwrap_or(&[])
}

/// A document number, its fillers dropped, when it passes its check digit:
/// nine places and the digit after them, or a filler there and the rest in
/// `more`. (So a filler never stands for the digit 0: that would read a long
/// number's first nine as all of it.) Its letters are not mended.
fn number(field: &[u8], more: &[u8]) -> Option<Text> {
    let (first, rest, digit) = if field[9] == b'<' {
        let (digit, rest) = long_number(more).split_last()?;
        (&field[..9], rest, *digit)
    } else {
        (trim_fillers(&field[..9]), &[][..], field[9])
    };
    if first.is_empty() || check_digit(first.iter().chain(rest)) != digit {
        return None;
    }
    let mut whole = Text::new(String::with_capacity(first.len() + rest.len()));
    whole.extend(first.iter().chain(rest).map(|&c| c as char));
    Some(whole)
}

/// A date's numbers.
fn two_digits(field: &[u8]) -> Option<Day> {
    let n = |i: usize| {
        let (a, b) = (field[i], field[i + 1]);
        (a.is_ascii_digit() && b.is_ascii_digit()).then(|| value(a) * 10 + value(b))
    };
    Some((n(0)?, n(2)?, n(4)?))
}

/// The year of a zone's date, which gives its last two digits only and
/// leaves the century to the reader: the latest year that does not put the
/// date after `limit`.
fn century(y: u32, m: u32, d: u32, limit: Day) -> u32 {
    let year = limit.0 - limit.0 % 100 + y;
    if (year, m, d) > limit {
        year - 100
    } else {
        year
    }
}

/// An expiry `YYMMDD`: at most 50 years ahead (documents last ten years,
/// some ID cards for longer), so a later one is a document that ran out last
/// century.
fn expiry(field: &[u8], today: Day) -> Option<Day> {
    let (y, m, d) = two_digits(field)?;
    ymd(century(y, m, d, (today.0 + 50, 12, 31)), m, d)
}

/// A birth date `YYMMDD`: a day that would be in the future is last
/// century's (so someone over a hundred reads as a child: the zone does not
/// say). `None` when a part is not known or it is not a date.
fn birth(field: &[u8], today: Day) -> Option<Day> {
    let (y, m, d) = two_digits(field)?;
    ymd(century(y, m, d, today), m, d)
}

/// A day of the calendar: year, month, day.
type Day = (u32, u32, u32);

/// The day `secs` seconds after 1970 began is in (UTC). A clock past 2199,
/// the last year a date is read in, is taken as that year's end.
fn civil(secs: u64) -> Day {
    // Days since 1 March of year 0, whose years end with the leap day.
    let days = (secs / 86_400).min(84_005) as u32 + 719_468;
    let (era, day) = (days / 146_097, days % 146_097);
    let year = (day - day / 1_460 + day / 36_524 - day / 146_096) / 365;
    let day = day - (365 * year + year / 4 - year / 100);
    let month = (5 * day + 2) / 153;
    let day = day - (153 * month + 2) / 5 + 1;
    let (month, next) = if month < 10 {
        (month + 3, 0)
    } else {
        (month - 9, 1)
    };
    (era * 400 + year + next, month, day)
}

/// The name field: `SURNAME<<GIVEN<NAMES`, as "Given Names Surname".
fn mrz_name(field: &[u8]) -> String {
    let field = trim_fillers(field);
    let at = field
        .windows(2)
        .position(|w| w == b"<<")
        .unwrap_or(field.len());
    let (surname, given) = field.split_at(at);
    let mut out = room_for(field.len());
    for word in [given, surname]
        .iter()
        .flat_map(|s| s.split(|&c| c == b'<'))
    {
        if let Some(word) = std::str::from_utf8(word).ok().filter(|w| !w.is_empty()) {
            if !out.is_empty() {
                out.push(' ');
            }
            push_name(&mut out, word);
        }
    }
    out
}

/// `word` added to `out`, its first letter a capital and the rest small.
fn push_title_case(out: &mut String, word: &str) {
    let lower = Text::new(word.to_lowercase());
    let mut c = lower.chars();
    if let Some(first) = c.next() {
        out.extend(first.to_uppercase());
        out.push_str(c.as_str());
    }
}

fn document(code: u8) -> &'static str {
    match code {
        b'P' => "Passport",
        b'V' => "Visa",
        _ => "ID card",
    }
}

/// The issuing state: the code as printed (`GBR`, `USA`; Germany's `D`).
fn issuer(code: &[u8]) -> String {
    match trim_fillers(code) {
        b"D" => "DEU".to_owned(),
        c => String::from_utf8_lossy(c).into_owned(),
    }
}

/// The item of a zone whose first line is `l1`.
fn identity(l1: &[u8], name: &[u8], born: Option<Day>, number: Text, expires: Day) -> Item {
    let mut fields = BTreeMap::new();
    fields.insert("document".to_owned(), document(l1[0]).to_owned());
    put(&mut fields, "name", mrz_name(name));
    put(&mut fields, "birth", iso(born));
    put(&mut fields, "number", take(Some(number)));
    put(&mut fields, "issuer", issuer(&l1[2..5]));
    put(&mut fields, "expires", iso(Some(expires)));
    Item {
        kind: IDENTITY.to_owned(),
        title: String::new(),
        fields,
        folder: String::new(),
    }
}

fn is_doc_code(line: &[u8]) -> bool {
    matches!(line[0], b'P' | b'I' | b'A' | b'C' | b'V')
}

/// A passport (TD3: 2 × 44), an older ID card (TD2: 2 × 36) or a visa of
/// either size. Every check digit must pass: the number's, the birth date's
/// and the expiry's; a passport's optional field's; and the last one, over
/// all of those and the optional field. A visa has the first three only.
fn two_line_zone(l1: &[u8], l2: &[u8], today: Day) -> Option<Item> {
    let len = match l2.len() {
        41..=46 => 44,
        33..=38 => 36,
        _ => return None,
    };
    let l1 = fit(l1, len)?;
    if !is_doc_code(&l1) || !l1.windows(2).any(|w| w == b"<<") {
        return None;
    }
    let visa = l1[0] == b'V';
    let read = if visa {
        vec![fit(l2, len)?]
    } else {
        fits(l2, len, 28)
    };
    read.into_iter().find_map(|mut l| {
        let last = len - 1;
        mend(&mut l[9..10]);
        mend(&mut l[13..20]);
        mend(&mut l[21..28]);
        let mut more = 28..28;
        if !visa {
            mend(&mut l[last..]);
            if len == 44 {
                mend(&mut l[42..43]);
            } else {
                more = 28..last;
                if l[9] == b'<' {
                    let end = 28 + long_number(&l[more.clone()]).len();
                    mend(&mut l[end - 1..end]);
                }
            }
        }
        let number = number(&l[..10], &l[more])?;
        let all = l[..10].iter().chain(&l[13..20]).chain(&l[21..last]);
        let passes = date_checks(&l[13..20])
            && date_checks(&l[21..28])
            && (visa || check_digit(all) == l[last])
            && (visa || len == 36 || optional_checks(&l[28..43]));
        if !passes {
            return None;
        }
        let expires = expiry(&l[21..27], today)?;
        let born = birth(&l[13..19], today);
        Some(identity(&l1, &l1[5..], born, number, expires))
    })
}

/// ID card (TD1): 3 × 30. Its last check digit is over the number and the
/// optional fields of both lines, the birth date and the expiry.
fn td1(l1: &[u8], l2: &[u8], l3: &[u8], today: Day) -> Option<Item> {
    let (mut l1, l3) = (fit(l1, 30)?, fit(l3, 30)?);
    if !is_doc_code(&l1) || !l3.contains(&b'<') {
        return None;
    }
    mend(&mut l1[14..15]);
    if l1[14] == b'<' {
        let end = 15 + long_number(&l1[15..]).len();
        mend(&mut l1[end - 1..end]);
    }
    let number = number(&l1[5..15], &l1[15..])?;
    fits(l2, 30, 18).into_iter().find_map(|mut l| {
        mend(&mut l[..7]);
        mend(&mut l[8..15]);
        mend(&mut l[29..]);
        let all = l1[5..].iter().chain(&l[..7]).chain(&l[8..15]);
        let passes = date_checks(&l[..7])
            && date_checks(&l[8..15])
            && check_digit(all.chain(&l[18..29])) == l[29];
        if !passes {
            return None;
        }
        let expires = expiry(&l[8..14], today)?;
        let born = birth(&l[..6], today);
        Some(identity(&l1, &l3, born, number.clone(), expires))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    // ICAO 9303's own specimens.
    const TD3: [&str; 2] = [
        "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<",
        "L898902C36UTO7408122F1204159ZE184226B<<<<<10",
    ];
    const TD1: [&str; 3] = [
        "I<UTOD231458907<<<<<<<<<<<<<<<",
        "7408122F1204159UTO<<<<<<<<<<<6",
        "ERIKSSON<<ANNA<MARIA<<<<<<<<<<",
    ];

    #[test]
    fn a_passport_zone_among_other_text() {
        let lines = [
            "PASSPORT",
            "Surname / Nom",
            "ERIKSSON",
            "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<",
            "L898902C36UTO7408122F1204159ZE184226B<<<<<10",
        ];
        let id = from_mrz_lines(&lines).unwrap();
        assert_eq!(id.kind, IDENTITY);
        assert_eq!(id.field("document"), "Passport");
        assert_eq!(id.field("name"), "Anna Maria Eriksson");
        assert_eq!(id.field("number"), "L898902C3");
        assert_eq!(id.field("issuer"), "UTO");
        assert_eq!(id.field("expires"), "2012-04-15");
        assert_eq!(id.field("birth"), "1974-08-12");
        assert_eq!(id.field("issued"), "");
    }

    #[test]
    fn a_reader_s_usual_mistakes_are_mended() {
        // Spaces, a dropped run of fillers, « for <, lower case, an O for a 0 in the expiry.
        let lines = [
            "P<UTOERIKSSON<<ANNA<MARIA«<<<<<<<<<<<<<<<",
            "l898902c36UTO7408122F12O4159ZE184226B<<<<<1 0",
        ];
        let id = from_mrz_lines(&lines).unwrap();
        assert_eq!(
            (id.field("number"), id.field("expires")),
            ("L898902C3", "2012-04-15")
        );
    }

    #[test]
    fn a_wrong_check_digit_gives_nothing() {
        let bad = [TD3[0], "L898902C46UTO7408122F1204159ZE184226B<<<<<10"];
        assert!(from_mrz_lines(&bad).is_none());
        let bad_expiry = [TD3[0], "L898902C36UTO7408122F1204169ZE184226B<<<<<10"];
        assert!(from_mrz_lines(&bad_expiry).is_none());
        assert!(from_mrz_lines(&["HELLO WORLD", "NOTHING HERE AT ALL TODAY"]).is_none());
    }

    #[test]
    fn an_id_card_zone() {
        let id = from_mrz_lines(&TD1).unwrap();
        assert_eq!(id.field("document"), "ID card");
        assert_eq!(id.field("name"), "Anna Maria Eriksson");
        assert_eq!(id.field("number"), "D23145890");
        assert_eq!(id.field("expires"), "2012-04-15");
        assert_eq!(id.field("birth"), "1974-08-12");
    }

    #[test]
    fn a_td2_zone() {
        let lines = [
            "I<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<",
            "D231458907UTO7408122F1204159<<<<<<<6",
        ];
        let id = from_mrz_lines(&lines).unwrap();
        assert_eq!(
            (id.field("number"), id.field("expires")),
            ("D23145890", "2012-04-15")
        );
    }

    #[test]
    fn a_us_licence_barcode() {
        let text = "@\n\u{1e}\rANSI 636014090102DL00410288ZC03290024DLDAQD1234562\nDCSSAMPLE\nDDEN\nDACJOHN\nDDFN\nDADNONE\nDDGN\nDCAC\nDCBNONE\nDCDNONE\nDBD08312019\nDBB08311977\nDBA08312026\nDBC1\nDAU064 in\nDAYBRO\nDAG2570 24TH STREET\nDAIANYTOWN\nDAJCA\nDAK958250000  \nDCF00/00/0000NNNAN/ANFD/YY\nDCGUSA\nDAW180\nDCK0000000000000000000\nDDB08292017\r";
        let id = from_aamva(text).unwrap();
        assert_eq!(id.field("document"), "Driver's licence");
        assert_eq!(id.field("name"), "John Sample");
        assert_eq!(id.field("number"), "D1234562");
        assert_eq!(id.field("issuer"), "CA, USA");
        assert_eq!(id.field("issued"), "2019-08-31");
        assert_eq!(id.field("expires"), "2026-08-31");
        assert_eq!(id.field("birth"), "1977-08-31");
    }

    #[test]
    fn a_canadian_licence_and_an_old_one() {
        let ca = "@\n\u{1e}\rANSI 636012030002DL00410200DLDAQ12345-67890-12345\nDCSDOE\nDACJANE\nDADQ\nDBA20280115\nDBD20230115\nDAJON\nDCGCAN\r";
        let id = from_aamva(ca).unwrap();
        assert_eq!(
            (id.field("name"), id.field("expires"), id.field("issuer")),
            ("Jane Q Doe", "2028-01-15", "ON, CAN")
        );
        let v1 = "@\n\u{1e}\rANSI 6360000102DL00390187DLDAADOE,JOHN,PAUL\nDAQ99999999\nDBA01012030\nDAJNY\r";
        let id = from_aamva(v1).unwrap();
        assert_eq!(
            (id.field("name"), id.field("number"), id.field("expires")),
            ("John Paul Doe", "99999999", "2030-01-01")
        );
        assert!(from_aamva("WIFI:S:x;;").is_none());
        assert!(from_aamva("@\nANSI 636014DLDCSX\r").is_none());
    }

    #[test]
    fn an_australian_licence_front() {
        let lines = [
            "NEW SOUTH WALES",
            "DRIVER LICENCE",
            "JANE",
            "CITIZEN",
            "1 SAMPLE ST",
            "SYDNEY NSW 2000",
            "Licence No. 12345678",
            "Date of Birth 01 JAN 1990",
            "Expiry Date 14 MAR 2029",
            "Class C",
        ];
        let id = from_printed_text(&lines, &[]).unwrap();
        assert_eq!(id.field("document"), "Driver's licence");
        assert_eq!(id.field("name"), "Jane Citizen");
        assert_eq!(id.field("number"), "12345678");
        assert_eq!(id.field("issuer"), "NSW, AUS");
        assert_eq!(id.field("expires"), "2029-03-14");
        assert_eq!(id.field("birth"), "1990-01-01");
    }

    #[test]
    fn a_licence_with_values_under_labels_and_numeric_dates() {
        let lines = [
            "DRIVER LICENCE Victoria Australia",
            "JOHN SAMPLE",
            "LICENCE EXPIRY  DATE OF BIRTH",
            "20-05-2027  03-07-1985",
            "LICENCE NO.",
            "012345678",
        ];
        let id = from_printed_text(&lines, &[]).unwrap();
        assert_eq!(id.field("name"), "John Sample");
        assert_eq!(id.field("number"), "012345678");
        assert_eq!(id.field("issuer"), "VIC, AUS");
        assert_eq!(id.field("expires"), "2027-05-20");
    }

    #[test]
    fn text_that_is_not_a_licence_gives_nothing() {
        assert!(from_printed_text(&["VISA", "4111 1111 1111 1111", "12/29"], &[]).is_none());
        assert!(from_printed_text(&["DRIVER LICENCE"], &[]).is_none());
    }

    #[test]
    fn values_two_lines_under_their_labels_and_a_marked_year() {
        let lines = [
            "DRIVER LICENCE",
            "VIGTORIA AUSTRALIA",
            "LICENCE NO",
            "012345678",
            "BT",
            "SAMPLE",
            "1 MAIN RD",
            "SOMEWHERE VIC 3000",
            "LICENCE EXPIRY",
            "DATE OF BIRTH",
            "01-02-2631(A) 03-04-1990",
            "LICENCE TYPE",
        ];
        let id = from_printed_text(&lines, &[]).unwrap();
        assert_eq!(id.field("name"), "BT Sample");
        assert_eq!(id.field("number"), "012345678");
        assert_eq!(id.field("issuer"), "VIC, AUS");
        assert_eq!(id.field("expires"), "2031-02-01");
        assert_eq!(id.field("birth"), "1990-04-03");
    }

    #[test]
    fn misread_labels_and_a_legend_on_the_back() {
        let lines = [
            "NORTHERN TERRITORY OF AUSTRALIA",
            "DRIVER LICENCE",
            "SAMPLE",
            "3. LICENCENO 1234567 4 CLASS C",
            "02/03/1990",
            "04/05/2030",
            "LR",
            "MR",
            "3. LICENCE NUMBER",
            "13. CARD NUMBER",
            "13. 7654321",
        ];
        let id = from_printed_text(&lines, &[]).unwrap();
        assert_eq!(id.field("number"), "1234567");
        assert_eq!(id.field("issuer"), "NT, AUS");
        assert_eq!(id.field("name"), "Sample");
        assert_eq!(id.field("birth"), "1990-03-02");
        assert_eq!(id.field("expires"), "2030-05-04");
        let misread = ["DRIVER LICENCE", "3. LICENDE NO 1234567 CLASS C"];
        assert_eq!(
            from_printed_text(&misread, &[]).unwrap().field("number"),
            "1234567"
        );
        // Only class codes: no name.
        let codes = ["DRIVER LICENCE", "LICENCE NO 1234567", "LR", "MR"];
        assert_eq!(from_printed_text(&codes, &[]).unwrap().field("name"), "");
    }

    #[test]
    fn a_medicare_card() {
        let front = ["medicare", "1234 56789 0", "I SAM PLE", "VALID TO 05/2030"];
        let back = ["This Medicare card can only be used by the persons listed on it"];
        let id = from_printed_text(&front, &back).unwrap();
        assert_eq!(id.field("document"), "Medicare card");
        assert_eq!(id.field("number"), "1234 56789 0, IRN 1");
        assert_eq!(id.field("name"), "Sam Ple");
        assert_eq!(id.field("issuer"), "AUS");
        assert_eq!(id.field("expires"), "2030-05-31");
    }

    #[test]
    fn another_card_and_the_name_from_the_front_only() {
        let front = [
            "HEALTH CARE CARD",
            "SAM SAMPLE",
            "CRN 123 456 789A",
            "VALID TO 02/28",
        ];
        let id = from_printed_text(&front, &[]).unwrap();
        assert_eq!(id.field("document"), "ID card");
        assert_eq!(id.field("number"), "123 456 789A");
        assert_eq!(id.field("expires"), "2028-02-29");
        assert_eq!(id.field("name"), "Sam Sample");
        let front = ["DRIVER LICENCE", "LICENCE NO 1234567", "01/02/2030"];
        let back = ["RANDOM WORDS"];
        assert_eq!(from_printed_text(&front, &back).unwrap().field("name"), "");
    }

    #[test]
    fn text_beyond_ascii_reads_without_a_crash() {
        // A passport page reads "N° du passeport": "°" is two bytes.
        let lines = [
            "Passport No. / N° du passeport",
            "N°",
            "°A",
            "1°",
            "Personal No. / N° personnel",
        ];
        let _ = from_printed_text(&lines, &lines);
        let _ = from_mrz_lines(&lines);
        let _ = from_aamva("ANSI 636014\nD°AB\n°DAQ1\nDA°");
    }

    #[test]
    fn a_scanned_id_is_named() {
        let id = from_mrz_lines(&TD3).unwrap();
        assert_eq!(id.title, "Anna Passport UTO");
        let lines = [
            "NORTHERN TERRITORY OF AUSTRALIA",
            "DRIVER LICENCE",
            "SAM SAMPLE",
            "LICENCE NO 1234567",
            "02/03/1990",
            "04/05/2030",
        ];
        assert_eq!(
            from_printed_text(&lines, &[]).unwrap().title,
            "Sam Driver's licence NT"
        );
        let medicare = [
            "medicare",
            "1234 56789 0",
            "1 SAM SAMPLE",
            "VALID TO 05/2030",
        ];
        assert_eq!(
            from_printed_text(&medicare, &[]).unwrap().title,
            "Sam Medicare card AUS"
        );
    }

    #[test]
    fn a_letter_beyond_ascii_after_the_marker_does_not_crash() {
        // "Ñ" is two bytes, and the marker search looked two bytes at a time.
        for text in [
            "ANSI 636014090102DL00410288DLDCSMUÑOZ\nDAQ1234\n",
            "ANSI 636014090102DL00410288DLDAQÑ12345\n",
            "ANSI ÑDLÑDLDAQ1234ÑÑ\n",
            "ANSI \u{1f600}DL\u{1f600}DAQ1\n",
        ] {
            let _ = from_aamva(text);
        }
        let id = from_aamva("ANSI 636014090102DL00410288DLDCSMUÑOZ\nDACANA\nDAQ1234\n").unwrap();
        assert_eq!(
            (id.field("number"), id.field("name")),
            ("1234", "Ana Muñoz")
        );
    }

    #[test]
    fn an_impossible_date_is_not_read() {
        // A barcode's, US and Canadian order: 30 February, a leap day in a
        // year without one (1900 has none, 2000 has one), 31 April.
        let date = |d: &str| {
            let text = format!("ANSI 636014DLDAQ1\nDBA{d}\n");
            from_aamva(&text).unwrap().field("expires").to_owned()
        };
        for (read, want) in [
            ("02302030", ""),
            ("20300230", ""),
            ("02292027", ""),
            ("02292028", "2028-02-29"),
            ("20280229", "2028-02-29"),
            ("02291900", ""),
            ("02292000", "2000-02-29"),
            ("02292100", ""),
            ("04312030", ""),
            ("04302030", "2030-04-30"),
            ("12312030", "2030-12-31"),
            ("12322030", ""),
            ("00102030", ""),
        ] {
            assert_eq!(date(read), want, "{read}");
        }
        // Printed.
        let printed = |d: &str| {
            let lines = [
                "DRIVER LICENCE",
                "LICENCE NO 1234567",
                &format!("EXPIRY {d}"),
            ];
            from_printed_text(&lines, &[])
                .unwrap()
                .field("expires")
                .to_owned()
        };
        assert_eq!(printed("31/02/2030"), "");
        assert_eq!(printed("29 FEB 2027"), "");
        assert_eq!(printed("29 FEB 2028"), "2028-02-29");
        assert_eq!(printed("2030-06-31"), "");
        assert_eq!(printed("2030-06-30"), "2030-06-30");
    }

    /// A digit of a zone, as ICAO 9303 makes it (made here apart from `check`).
    fn digit(field: &str) -> char {
        let sum: u32 = field
            .bytes()
            .zip([7, 3, 1].iter().cycle())
            .map(|(b, w)| w * (b as char).to_digit(36).unwrap_or(0))
            .sum();
        char::from_digit(sum % 10, 10).unwrap()
    }

    /// A field and its check digit.
    fn with_digit(field: &str) -> String {
        format!("{field}{}", digit(field))
    }

    /// A passport's second line, every check digit right.
    fn td3_line(number: &str, born: &str, until: &str, optional: &str) -> String {
        let number = with_digit(&format!("{number:<<9}"));
        let (born, until) = (with_digit(born), with_digit(until));
        let optional = with_digit(&format!("{optional:<<14}"));
        let all = digit(&format!("{number}{born}{until}{optional}"));
        format!("{number}UTO{born}F{until}{optional}{all}")
    }

    #[test]
    fn an_impossible_date_in_a_zone_is_not_read() {
        let zone = |born: &str, until: &str| {
            let line = td3_line("L898902C3", born, until, "");
            from_mrz_lines(&[TD3[0], line.as_str()])
        };
        assert_eq!(
            zone("740430", "300228").unwrap().field("birth"),
            "1974-04-30"
        );
        // Until 30 February: no expiry, so no ID.
        assert!(zone("740430", "300230").is_none());
        assert!(zone("740430", "270229").is_none());
        assert!(zone("740430", "280229").is_some());
        // Born on 31 April: the ID without its birth date.
        assert_eq!(zone("740431", "300228").unwrap().field("birth"), "");
    }

    #[test]
    fn the_day_is_exact() {
        // Seconds to days, against dates known from elsewhere.
        for (secs, want) in [
            (0, (1970, 1, 1)),
            (86_399, (1970, 1, 1)),
            (86_400, (1970, 1, 2)),
            (951_782_399, (2000, 2, 28)),
            (951_782_400, (2000, 2, 29)),
            (951_868_800, (2000, 3, 1)),
            (1_798_761_599, (2026, 12, 31)),
            (1_798_761_600, (2027, 1, 1)),
            (1_830_297_599, (2027, 12, 31)),
            (1_830_297_600, (2028, 1, 1)),
            (4_107_542_399, (2100, 2, 28)),
            (4_107_542_400, (2100, 3, 1)),
        ] {
            assert_eq!(civil(secs), want, "{secs}");
        }
        // Each day follows the one before, to the end of 2199.
        let mut day = (1970, 1, 1);
        for n in 1..=84_005 {
            let next = civil(n * 86_400);
            let (y, m, d) = day;
            let want = if d < last_day(y, m) {
                (y, m, d + 1)
            } else if m < 12 {
                (y, m + 1, 1)
            } else {
                (y + 1, 1, 1)
            };
            assert_eq!(next, want);
            day = next;
        }
        // Any clock: no overflow.
        let _ = from_mrz_lines_at(&TD3, u64::MAX);
        let _ = from_mrz_lines_at(&TD3, 0);
    }

    #[test]
    fn a_birth_year_turns_on_1_january() {
        let line = td3_line("L898902C3", "270101", "300228", "");
        let born = |now: u64| {
            let id = from_mrz_lines_at(&[TD3[0], line.as_str()], now).unwrap();
            id.field("birth").to_owned()
        };
        // The last second of 2026, and the first of 2027.
        assert_eq!(born(1_798_761_599), "1927-01-01");
        assert_eq!(born(1_798_761_600), "2027-01-01");
    }

    #[test]
    fn the_century_of_a_two_digit_year() {
        // 24 December 2026, and 1 January 2027.
        const NOW: u64 = 1_798_070_400;
        const NEXT: u64 = 1_798_761_600;
        let read = |born: &str, until: &str, now: u64| {
            let line = td3_line("L898902C3", born, until, "");
            let id = from_mrz_lines_at(&[TD3[0], line.as_str()], now).unwrap();
            (id.field("birth").to_owned(), id.field("expires").to_owned())
        };
        // A birth date is never in the future: today is, tomorrow was a
        // hundred years ago.
        let born = |yymmdd: &str, now: u64| read(yymmdd, "300228", now).0;
        assert_eq!(born("261224", NOW), "2026-12-24");
        assert_eq!(born("261225", NOW), "1926-12-25");
        assert_eq!(born("261225", NEXT), "2026-12-25");
        assert_eq!(born("270101", NOW), "1927-01-01");
        assert_eq!(born("270101", NEXT), "2027-01-01");
        for y in 28..100 {
            assert_eq!(born(&format!("{y}0615"), NEXT), format!("19{y}-06-15"));
        }
        for y in 0..27 {
            assert_eq!(
                born(&format!("{y:02}0615"), NEXT),
                format!("20{y:02}-06-15")
            );
        }
        // An expiry is at most 50 years ahead; later was last century.
        let until = |yymmdd: &str, now: u64| read("740812", yymmdd, now).1;
        assert_eq!(until("000229", NOW), "2000-02-29");
        assert_eq!(until("361224", NOW), "2036-12-24");
        assert_eq!(until("761231", NOW), "2076-12-31");
        assert_eq!(until("770101", NOW), "1977-01-01");
        assert_eq!(until("770101", NEXT), "2077-01-01");
        assert_eq!(until("991231", NOW), "1999-12-31");
        // The rule moves with the clock: 1 July 2060.
        assert_eq!(until("050101", 2_855_865_600), "2105-01-01");
        // A clock not set (1970) is taken as this version's first year.
        assert_eq!(read("740812", "300228", 0), read("740812", "300228", NOW));
        assert_eq!(born("050812", 0), "2005-08-12");
    }

    const TD2: [&str; 2] = [
        "I<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<",
        "D231458907UTO7408122F1204159<<<<<<<6",
    ];

    /// The number, birth date and expiry of a zone.
    fn read(lines: &[&str]) -> Option<[String; 3]> {
        from_mrz_lines(lines).map(|id| ["number", "birth", "expires"].map(|k| id.field(k).into()))
    }

    #[test]
    fn every_check_digit_is_verified() {
        // Any one character misread in what the digits cover: nothing is
        // read, or the same number and dates (a letter mended). Only what no
        // check digit tells apart gives another: values ten or twenty apart.
        for (zone, line, covered) in [
            (&TD3[..], 1, vec![0..10, 13..20, 21..44]),
            (&TD2[..], 1, vec![0..10, 13..20, 21..36]),
            (&TD1[..], 0, vec![5..15, 15..30]),
            (&TD1[..], 1, vec![0..7, 8..15, 18..30]),
        ] {
            let right = read(zone).unwrap();
            for at in covered.into_iter().flatten() {
                for c in ('0'..='9').chain('A'..='Z').chain(['<']) {
                    let mut wrong = zone[line].to_owned();
                    let old = value(wrong.as_bytes()[at]);
                    wrong.replace_range(at..=at, c.encode_utf8(&mut [0; 4]));
                    let mut lines = zone.to_vec();
                    lines[line] = &wrong;
                    if !(old + 40 - value(c as u8)).is_multiple_of(10) {
                        let got = read(&lines);
                        assert!(
                            got.as_ref().is_none_or(|got| *got == right),
                            "{wrong}: {got:?}"
                        );
                    }
                }
            }
        }
        // The last digit of each, and a passport's optional field's.
        assert!(read(&[TD3[0], "L898902C36UTO7408122F1204159ZE184226B<<<<<11"]).is_none());
        assert!(read(&[TD3[0], "L898902C36UTO7408122F1204159ZE184226B<<<<<20"]).is_none());
        assert!(read(&[TD2[0], "D231458907UTO7408122F1204159<<<<<<<7"]).is_none());
        assert!(read(&[TD1[0], "7408122F1204159UTO<<<<<<<<<<<7", TD1[2]]).is_none());
        // A birth date that fails its own.
        assert!(read(&[TD3[0], "L898902C36UTO7408123F1204159ZE184226B<<<<<10"]).is_none());
    }

    #[test]
    fn an_empty_optional_field_and_an_unknown_birth_date() {
        // The optional field's digit is 0 or a filler when the field is empty.
        let zero = td3_line("L898902C3", "740812", "120415", "");
        let filler = format!("{}<{}", &zero[..42], &zero[43..]);
        assert_eq!(&zero[42..43], "0");
        assert_eq!(read(&[TD3[0], &zero]), read(&TD3));
        assert_eq!(read(&[TD3[0], &filler]), read(&TD3));
        // Nothing known of the birth date, or its year only.
        for born in ["<<<<<<", "74<<<<"] {
            let line = td3_line("L898902C3", born, "120415", "");
            assert_eq!(read(&[TD3[0], &line]).unwrap()[1], "");
        }
        // A visa has the first three digits only.
        let visa = |l: &str| read(&["V<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<", l]);
        assert!(visa("L898902C36UTO7408122F1204159FREE<TEXT<HERE<7").is_some());
        assert!(visa("L898902C36UTO7408122F1204158FREE<TEXT<HERE<7").is_none());
    }

    #[test]
    fn a_long_number_is_read_whole_or_not_at_all() {
        // Its first nine characters, a filler, the rest and its digit.
        let digit_line = |l: String| {
            format!(
                "{l}{}",
                digit(&format!("{}{}{}", &l[..10], &l[13..20], &l[21..]))
            )
        };
        let line = digit_line("D23145890<UTO7408122F12041597349<<<".to_owned());
        assert_eq!(read(&[TD2[0], &line]).unwrap()[0], "D23145890734");
        // Nine characters whose digit would be 0, and nothing after: once
        // read as the whole number.
        assert_eq!(digit("D23145862"), '0');
        let cut = digit_line("D23145862<UTO7408122F1204159<<<<<<<".to_owned());
        assert!(read(&[TD2[0], &cut]).is_none());
        let line = td3_line("D23145862", "740812", "120415", "").replacen("0UTO", "<UTO", 1);
        assert!(read(&[TD3[0], &line]).is_none());
        // No number at all.
        let line = td3_line("", "740812", "120415", "");
        assert!(read(&[TD3[0], &line]).is_none());
    }

    #[test]
    fn a_misread_number_is_mended_only_from_the_page() {
        // An O for a 0: the digit fails, and nothing says which it was.
        let zone = [TD3[0], "L8989O2C36UTO7408122F1204159ZE184226B<<<<<10"];
        assert!(read(&zone).is_none());
        // The number is also printed on the page.
        let page = |printed: &str| read(&["Passport No.", printed, zone[0], zone[1]]);
        assert_eq!(page("L898902C3"), read(&TD3));
        assert_eq!(page("UTO L898902C3 F"), read(&TD3));
        // A printed number with the same digit that is not the same number.
        assert!(page("L898902C4").is_none());
        assert!(page("L8989O2C3").is_none());
        // An ID card's.
        let card = ["I<UTOD2314589O7<<<<<<<<<<<<<<<", TD1[1], TD1[2]];
        assert!(read(&card).is_none());
        let with = [card[0], card[1], card[2], "D23145890"];
        assert_eq!(read(&with), read(&TD1));
    }

    #[test]
    fn a_number_the_page_contradicts_is_not_read() {
        // No check digit tells G from 6 or L from 1: the zone and the
        // printed number both pass, and one of them is wrong.
        let with = |printed: &str| read(&[TD3[0], TD3[1], printed]);
        assert_eq!(with("L898902C3"), read(&TD3));
        assert!(with("1898902C3").is_none());
        // One that fails the digit is only itself misread.
        assert_eq!(with("L8989O2C3"), read(&TD3));
    }

    #[test]
    fn fillers_lost_or_added_inside_a_line_are_put_right() {
        let l2 = TD3[1];
        for (from, to) in [
            ("B<<<<<10", "B<<<<10"),
            ("B<<<<<10", "B<<10"),
            ("B<<<<<10", "B<<<<<<<10"),
            ("B<<<<<10", "B<<<<<10<<"),
            ("B<<<<<10", "B<<<<<10KK"),
        ] {
            assert_eq!(read(&[TD3[0], &l2.replace(from, to)]), read(&TD3), "{to}");
        }
        let short = TD1[1].replace("<<<6", "6");
        assert_eq!(read(&[TD1[0], &short, TD1[2]]), read(&TD1));
        // The last digits not read: they cannot be verified.
        assert!(read(&[TD3[0], &l2[..42]]).is_none());
    }

    #[test]
    fn a_barcode_s_header_starts_the_first_element_only() {
        let code = |body: &str| from_aamva(&format!("@\n\u{1e}\rANSI 636014090102{body}"));
        let field = |body: &str, key: &str| code(body).unwrap().field(key).to_owned();
        // "ID" and an element's letters inside the first element's value.
        let david = "DL00410288DLDCSDAVIDDEAN\nDACJO\nDAQ1234\n";
        assert_eq!(field(david, "name"), "Jo Daviddean");
        assert_eq!(field("DL00410288DLDAQX1IDDAB\n", "number"), "X1IDDAB");
        // "ANSI" in a value does not make its line a header.
        let hansi = "DL00410288DLDAQ1234\nDCSHANSIDDOE\nDACJO\n";
        assert_eq!(field(hansi, "name"), "Jo Hansiddoe");
        // Subfiles before and after the licence's, any version or count: the
        // header's numbers are not read, so none of them can lead outside.
        for header in [
            "DL00410288ZC03290024DL",
            "ID99999999DL",
            "DL00000000DL00000000DL",
            "99DL-1+999ID",
            "DL",
            "ID",
        ] {
            assert_eq!(
                field(&format!("{header}DAQ1234\nDAJCA\n"), "number"),
                "1234"
            );
        }
        // An element given twice: the first counts.
        assert_eq!(field("DLDAQ1\nDAQ2\n", "number"), "1");
    }

    #[test]
    fn a_barcode_with_one_name_or_a_letter_at_the_header_s_end() {
        let name = |body: &str| {
            let id = from_aamva(&format!("ANSI 636014DLDAQ1\n{body}")).unwrap();
            id.field("name").to_owned()
        };
        assert_eq!(name("DCSSUKARNO\nDACNONE\n"), "Sukarno");
        assert_eq!(name("DCSNONE\nDACSUKARNO\n"), "Sukarno");
        assert_eq!(name("DCSDOE\nDAADOE,JOHN\n"), "John Doe");
        // Byte 40 is inside the "É".
        let text = "@\n\u{1e}\rANSI 636014090002DL00310278DLDCSABCÉ\nDAQ1234\n";
        assert!(!text.is_char_boundary(40));
        assert_eq!(from_aamva(text).unwrap().field("number"), "1234");
    }

    #[test]
    fn more_text_than_a_barcode_holds_is_refused() {
        let text = |n: usize| format!("ANSI 636014DLDAQ1\nDAG{}", "x".repeat(n));
        assert!(from_aamva(&text(2_700)).is_some());
        assert!(from_aamva(&text(1 << 20)).is_none());
    }

    #[test]
    fn an_issue_date_is_not_a_birth_date() {
        let born = |lines: &[&str]| {
            let id = from_printed_text(lines, &[]).unwrap();
            id.field("birth").to_owned()
        };
        // Two dates, neither of them the holder's birth.
        let two = ["LICENCE", "ISSUED 01/02/2020", "EXPIRY 01/02/2030"];
        assert_eq!(born(&two), "");
        // Fifteen years, the longest a licence runs, and a day more.
        assert_eq!(born(&["LICENCE", "01/02/2015", "EXPIRY 01/02/2030"]), "");
        assert_eq!(
            born(&["LICENCE", "31/01/2015", "EXPIRY 01/02/2030"]),
            "2015-01-31"
        );
        assert_eq!(
            born(&["LICENCE", "03/04/1990", two[1], two[2]]),
            "1990-04-03"
        );
    }
}
