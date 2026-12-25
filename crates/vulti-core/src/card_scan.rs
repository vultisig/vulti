//! What a payment card's front says (docs/APP-UI.md "Scan card"), from the
//! lines of text a camera's reader found on it: the cardholder, the number and
//! the expiry. Never the CVV: it is on the back, and the user types it.
//!
//! The lines hold the card's number. What is made of it here is wiped, and
//! the number itself is not handed out: only where it is in the lines, which
//! the app has.

use crate::sites::trim;
use zeroize::Zeroizing;

/// What was read. No `Debug`: a cardholder's name is no log's business.
#[derive(Clone, Default, PartialEq, Eq)]
pub struct CardFront {
    pub cardholder: Option<String>,
    /// Where the number is among the digits (0 to 9) of all the lines, in
    /// their order: how many come before it, and how many it has.
    pub number: Option<(usize, usize)>,
    /// MM/YY.
    pub expiry: Option<String>,
}

/// Words on a card that are not a cardholder's name.
const NOT_NAMES: &[&str] = &[
    "VISA",
    "MASTERCARD",
    "MAESTRO",
    "ELECTRON",
    "AMEX",
    "AMERICAN",
    "EXPRESS",
    "DISCOVER",
    "UNIONPAY",
    "JCB",
    "DINERS",
    "CLUB",
    "DEBIT",
    "CREDIT",
    "PREPAID",
    "VALID",
    "THRU",
    "THROUGH",
    "FROM",
    "EXPIRES",
    "EXPIRY",
    "EXP",
    "GOOD",
    "UNTIL",
    "MONTH",
    "YEAR",
    "MEMBER",
    "SINCE",
    "CARD",
    "BANK",
    "PLATINUM",
    "GOLD",
    "CLASSIC",
    "BUSINESS",
    "CORPORATE",
    "WORLD",
    "ELITE",
    "SIGNATURE",
    "INFINITE",
    "REWARDS",
    "CONTACTLESS",
    "STANDARD",
    "PREMIER",
    "CUSTOMER",
    "AUTHORIZED",
    "AUTHORISED",
    "UNION",
    "FINANCIAL",
    "TRUST",
    "SAVINGS",
    "INTERNATIONAL",
];

/// Words by which a date is the expiry.
const EXPIRY_LABELS: [&str; 5] = ["THRU", "THROUGH", "EXP", "GOOD", "UNTIL"];

const FEWEST_DIGITS: usize = 13;
const MOST_DIGITS: usize = 19;

/// Reads a card's front. A text of several lines counts as those lines.
pub fn read<S: AsRef<str>>(texts: &[S]) -> CardFront {
    let lines: Vec<&str> = texts
        .iter()
        .flat_map(|t| t.as_ref().split(line_end))
        .map(trim)
        .filter(|l| !l.is_empty())
        .collect();
    CardFront {
        cardholder: cardholder(&lines),
        number: number(&lines),
        expiry: expiry(&lines),
    }
}

fn line_end(c: char) -> bool {
    matches!(c, '\n'..='\r' | '\u{85}' | '\u{2028}' | '\u{2029}')
}

/// The longest run of 13 to 19 digits in groups (up to three spaces or dashes
/// between) that passes the check digit; failing that, across two
/// neighbouring lines, as a number read in two pieces.
fn number(lines: &[&str]) -> Option<(usize, usize)> {
    let groups: Vec<Groups> = lines.iter().map(|l| Groups::of(l)).collect();
    let (mut best, mut best_of_two) = (None, None);
    let mut before = 0;
    for (i, line) in groups.iter().enumerate() {
        longest(line, before, &mut best);
        if let Some(next) = groups.get(i + 1) {
            longest(&line.then(next), before, &mut best_of_two);
        }
        before += line.digits.len();
    }
    best.or(best_of_two)
}

/// A line's digits, and where each group of them ends.
struct Groups {
    digits: Zeroizing<Vec<u8>>,
    /// Up to which digit a group goes, and whether the next one may be of the
    /// same number.
    ends: Vec<(usize, bool)>,
    /// How many spaces and dashes are before the first group and after the
    /// last one; none when something else is there too.
    lead: Option<usize>,
    trail: Option<usize>,
}

const GAP: usize = 3;

impl Groups {
    fn of(line: &str) -> Self {
        let mut digits = Zeroizing::new(Vec::with_capacity(line.len()));
        let mut ends: Vec<(usize, bool)> = vec![];
        let (mut lead, mut gap, mut in_group) = (Some(0), Some(0), false);
        for c in line.bytes() {
            if c.is_ascii_digit() {
                if !in_group {
                    match ends.last_mut() {
                        Some(last) => last.1 = gap.is_some_and(|n| n <= GAP),
                        None => lead = gap,
                    }
                    ends.push((0, false));
                    in_group = true;
                }
                digits.push(c - b'0');
                if let Some(last) = ends.last_mut() {
                    last.0 = digits.len();
                }
            } else {
                if in_group {
                    (gap, in_group) = (Some(0), false);
                }
                gap = gap.filter(|_| matches!(c, b' ' | b'-')).map(|n| n + 1);
            }
        }
        if ends.is_empty() {
            lead = gap;
        }
        Self {
            digits,
            ends,
            lead,
            trail: if in_group { Some(0) } else { gap },
        }
    }

    /// This line, a space, and the next one.
    fn then(&self, next: &Self) -> Self {
        let n = self.digits.len();
        let mut digits = Zeroizing::new(Vec::with_capacity(n + next.digits.len()));
        digits.extend_from_slice(&self.digits);
        digits.extend_from_slice(&next.digits);
        let mut ends = self.ends.clone();
        if let Some(last) = ends.last_mut() {
            last.1 = matches!((self.trail, next.lead), (Some(a), Some(b)) if a + 1 + b <= GAP);
        }
        ends.extend(next.ends.iter().map(|(end, joins)| (n + end, *joins)));
        Self {
            digits,
            ends,
            lead: None,
            trail: None,
        }
    }
}

/// The longest number of `line` into `best`, if it is longer; of two as long
/// the first. `before`: how many digits come before the line.
fn longest(line: &Groups, before: usize, best: &mut Option<(usize, usize)>) {
    let mut start = 0;
    for first in 0..line.ends.len() {
        for (end, joins) in &line.ends[first..] {
            let n = end - start;
            if n > MOST_DIGITS {
                break;
            }
            if n >= FEWEST_DIGITS
                && best.is_none_or(|(_, most)| n > most)
                && check_digit(&line.digits[start..*end])
            {
                *best = Some((before + start, n));
            }
            if !joins {
                break;
            }
        }
        start = line.ends[first].0;
    }
}

/// The Luhn check over digits 0 to 9: it finds a misread digit.
fn check_digit(digits: &[u8]) -> bool {
    let of = |(i, d): (usize, &u8)| match (i % 2 == 1, u32::from(*d) * 2) {
        (false, twice) => twice / 2,
        (true, twice) => twice / 10 + twice % 10,
    };
    digits.iter().rev().enumerate().map(of).sum::<u32>() % 10 == 0
}

/// MM/YY or MM/YYYY, month 01 to 12: the first by "VALID THRU", "EXP" or
/// "GOOD THRU" (on its line or the one before), otherwise the latest (a
/// "VALID FROM" date is earlier).
fn expiry(lines: &[&str]) -> Option<String> {
    let mut latest = None;
    let mut labelled_before = false;
    for line in lines {
        let label = is_expiry_label(line);
        for date in dates(line) {
            if label || labelled_before {
                return Some(shown(date));
            }
            latest = latest.max(Some(date));
        }
        labelled_before = label;
    }
    latest.map(shown)
}

fn shown((year, month): (u32, u32)) -> String {
    format!("{month:02}/{year:02}")
}

fn is_expiry_label(line: &str) -> bool {
    let capitals = Zeroizing::new(line.to_uppercase());
    EXPIRY_LABELS.iter().any(|l| capitals.contains(l))
}

/// The dates of a line as (year, month), the year from 0 to 99.
fn dates(line: &str) -> Vec<(u32, u32)> {
    let b = line.as_bytes();
    let digit = |i: usize| {
        b.get(i)
            .filter(|c| c.is_ascii_digit())
            .map(|c| u32::from(c - b'0'))
    };
    let space = |i: usize| usize::from(b.get(i) == Some(&b' '));
    let mut found = vec![];
    let mut i = 0;
    while i < b.len() {
        let at = i;
        i += 1;
        let (Some(tens), Some(ones)) = (digit(at), digit(at + 1)) else {
            continue;
        };
        let month = tens * 10 + ones;
        if at > 0 && digit(at - 1).is_some() || !(1..=12).contains(&month) {
            continue;
        }
        let mut j = at + 2;
        j += space(j);
        if !matches!(b.get(j), Some(b'/' | b'-')) {
            continue;
        }
        j += 1;
        j += space(j);
        let run = (0..5).take_while(|k| digit(j + k).is_some()).count();
        if run != 2 && run != 4 {
            continue;
        }
        let year = (0..run)
            .filter_map(|k| digit(j + k))
            .fold(0, |y, d| y * 10 + d);
        i = j + run;
        let year = if year >= 2000 { year - 2000 } else { year };
        if year < 100 {
            found.push((year, month));
        }
    }
    found
}

/// A line of two to four words in capitals, letters only (and . ' -), none of
/// them a network's, a bank's or a label's word; the last such line, as the
/// name is printed below the bank's.
fn cardholder(lines: &[&str]) -> Option<String> {
    lines.iter().rev().find_map(|line| {
        if line.chars().count() > 32 {
            return None;
        }
        let words: Vec<&str> = line.split(' ').filter(|w| !w.is_empty()).collect();
        let long = |w: &&&str| w.chars().filter(|c| capital(*c)).count() >= 2;
        let is_name = (2..=4).contains(&words.len())
            && words.iter().all(|w| name_word(w))
            && words.iter().filter(long).count() >= 2;
        is_name.then(|| words.join(" "))
    })
}

fn name_word(word: &str) -> bool {
    let mut letters = String::new();
    for c in word.chars() {
        if capital(c) {
            letters.push(c);
        } else if !matches!(c, '.' | '\'' | '-')
            // An accent typed as its own character, after its letter.
            && (letters.is_empty() || !('\u{300}'..='\u{36F}').contains(&c))
        {
            return false;
        }
    }
    !letters.is_empty() && !NOT_NAMES.contains(&letters.as_str())
}

/// A capital letter; the Roman numerals and circled letters Unicode has as
/// capitals too are none.
fn capital(c: char) -> bool {
    c.is_uppercase()
        && !matches!(c, '\u{2160}'..='\u{216F}' | '\u{24B6}'..='\u{24CF}' | '\u{1F130}'..='\u{1F189}')
}

#[cfg(test)]
mod tests {
    use super::*;

    fn number_of(texts: &[&str]) -> Option<String> {
        let digits: String = texts
            .iter()
            .flat_map(|t| t.chars())
            .filter(char::is_ascii_digit)
            .collect();
        read(texts)
            .number
            .map(|(skip, n)| digits[skip..skip + n].to_owned())
    }

    #[test]
    fn a_front_gives_name_number_and_expiry() {
        let texts = [
            "MY BANK 24",
            "DEBIT",
            "4111 1111 1111 1111",
            "VALID",
            "THRU",
            "04/27",
            "JANE Q SMITH",
            "VISA",
        ];
        let f = read(&texts);
        assert_eq!(f.cardholder.as_deref(), Some("JANE Q SMITH"));
        assert_eq!(f.expiry.as_deref(), Some("04/27"));
        assert_eq!(f.number, Some((2, 16)), "after the bank's 24");
        assert_eq!(number_of(&texts).as_deref(), Some("4111111111111111"));
    }

    #[test]
    fn a_number_is_one_that_checks_out() {
        assert_eq!(number_of(&["4111 1111 1111 1112"]), None);
        assert_eq!(
            number_of(&["3782 822463 10005"]).as_deref(),
            Some("378282246310005")
        );
        assert_eq!(
            number_of(&["4111 1111 1111 1111 12/27"]).as_deref(),
            Some("4111111111111111")
        );
        assert_eq!(
            number_of(&["5555 5555", "5555 4444"]).as_deref(),
            Some("5555555555554444")
        );
        assert_eq!(
            number_of(&["5555 5555\n5555 4444"]).as_deref(),
            Some("5555555555554444")
        );
        assert_eq!(
            number_of(&["5555 5555 x", "5555 4444"]),
            None,
            "not only a gap between"
        );
        assert_eq!(
            number_of(&["4111    1111 1111 1111"]),
            None,
            "four spaces are no gap"
        );
        assert_eq!(number_of(&["41111111111111110000"]), None, "20 digits");
        assert_eq!(
            number_of(&["\u{664}111 1111 1111 1111"]),
            None,
            "the digits a site takes"
        );
    }

    #[test]
    fn the_expiry_is_the_labelled_date_or_the_latest() {
        let expiry = |t: &[&str]| read(t).expiry;
        assert_eq!(
            expiry(&["VALID FROM 01/22", "VALID THRU 09/2029"]).as_deref(),
            Some("09/29")
        );
        assert_eq!(expiry(&["01/22   09/26"]).as_deref(), Some("09/26"));
        assert_eq!(expiry(&["12-30", "exp 01 / 26"]).as_deref(), Some("01/26"));
        for none in [
            "13/27", "00/25", "1/27", "01/1999", "01/123", "112/27", "01/20271",
        ] {
            assert_eq!(expiry(&[none]), None, "{none}");
        }
    }

    #[test]
    fn a_name_is_two_to_four_words_in_capitals() {
        let name = |t: &str| read(&[t]).cardholder;
        for yes in [
            "JANE SMITH",
            "J. O'NEIL-SMITH JR",
            "ZOE\u{301} MU\u{308}LLER",
            "ÉVA KISS",
        ] {
            assert_eq!(name(yes).as_deref(), Some(yes));
        }
        for no in [
            "Jane Smith",
            "JANE",
            "VISA DEBIT",
            "JANE SMITH 2",
            "J Q SMITH",
            "A B C D SMITH",
            "\u{301}JANE SMITH",
            "Ⅷ ⅨⅩ ⅪⅫ",
        ] {
            assert_eq!(name(no), None, "{no}");
        }
        assert_eq!(
            read(&["ACME LTD", "JANE SMITH"]).cardholder.as_deref(),
            Some("JANE SMITH")
        );
    }
}
