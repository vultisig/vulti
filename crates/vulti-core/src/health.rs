//! Password health: which logins of an unlocked vault deserve a new
//! password, and why. Computed from the unlocked entries each time it is
//! shown; nothing here is stored or synced.
//!
//! A login is flagged when its password is
//!
//! * **reused**: the same password is on another login;
//! * **weak**: guessing it, if the site's password list leaks, takes under
//!   [`WEAK_BELOW_SECS`] (seven hours) where the site stored it properly
//!   ([`genpass::PROPER_GUESSES_PER_SEC`], the generator's own measure);
//! * **old**: the entry has not changed for [`OLD_AFTER_SECS`] (a year);
//! * **breached** (optional): Have I Been Pwned's list of leaked passwords
//!   has it. Only the first five hex characters of its SHA-1 are sent
//!   ([`breach_prefix`]); the reply, every suffix under that prefix, is
//!   matched here ([`breach_count`]);
//!
//! and the login has **no one-time code** when it carries no TOTP.
//!
//! Strength is estimated by the cheapest way to build the password from
//! pieces an attacker tries first ([`estimate_bits`]): the login's own site
//! and username, words from the BIP-39 list and a list of common passwords
//! and names (capitalised, with digits for letters, or backwards), years and
//! dates, runs (`aaaa`), sequences (`1234`, `abcd`, `112233`), walks over a
//! keyboard (`qwerty`, `1qaz2wsx`), repeats of what came before, and single
//! characters for the rest. A password in the generator's shape is measured
//! as the generator measures it, or by the estimate if that is lower.

use crate::genpass::{self, PasswordStyle, PROPER_GUESSES_PER_SEC, SPECIALS};
use crate::quick::normalize_host;
use crate::vault::Entry;
use sha1::{Digest, Sha1};
use std::cmp::Reverse;
use std::collections::{BTreeSet, HashMap, HashSet};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::OnceLock;
use zeroize::{Zeroize, Zeroizing};

/// A password is weak when guessing it takes less than this (seconds) where
/// the site stored it properly. Set by the least that should pass: two
/// capitalised words, a digit and a special character (`BridgeOrbit4!`, by
/// the estimate below about 7.7 hours). Without the capitals, the digit or
/// the special character it is weak. This is a low bar: a password just over
/// it falls within a day of a leak.
pub const WEAK_BELOW_SECS: f64 = 7.0 * 3600.0;

/// An entry is old when it has not changed for this long (seconds): a year.
/// Changing passwords on a schedule is no longer advised (NIST SP 800-63B),
/// so this is a gentle nudge, not an alarm: a year is long enough that a
/// leak from back then may have surfaced since, and short enough that the
/// list stays short for a vault that is looked after.
pub const OLD_AFTER_SECS: u64 = 365 * 86_400;

/// How long guessing a password takes (on average) if a site's password
/// list leaks and the site stored it properly, as the generator says.
/// `own` is what [`own_words`] gives for its login.
///
/// The generator's measure holds for words drawn at random, and the shape
/// does not show that they were. So it is the most such a password gets: one
/// with a word repeated (`AppleAppleApple`) or digits anyone tries (`123`)
/// gets the estimate, which is lower. For distinct words the estimate is
/// the higher of the two (it counts a bit for each capital, which the
/// generator always sets), so a password the generator made keeps its own.
/// That words were chosen for their meaning (`AppleOrangeLemon`) cannot be
/// told from the draw that gives them.
fn guess_secs(password: &str, own: &[String]) -> f64 {
    let estimate = exp2(estimate_bits(password, own)) / 2.0 / PROPER_GUESSES_PER_SEC;
    match vulti_style(password) {
        Some(style) => genpass::crack_times(style).proper_secs.min(estimate),
        None => estimate,
    }
}

/// The detail's line for `password` if it is weak.
fn weak_line(password: &str, own: &[String]) -> Option<String> {
    let secs = guess_secs(password, own);
    if secs >= WEAK_BELOW_SECS {
        return None;
    }
    let d = genpass::human_duration(secs);
    let d = if d.starts_with("under") {
        d
    } else {
        format!("about {d}")
    };
    Some(format!("If the site's password list leaks, guessing it takes {d}, even where the site stored it properly."))
}

/// The generator's shape: capitalised BIP-39 words, then optionally three
/// digits, then optionally one of [`SPECIALS`].
fn vulti_style(pw: &str) -> Option<PasswordStyle> {
    let mut rest = pw;
    let special = rest.as_bytes().last().is_some_and(|b| SPECIALS.contains(b));
    if special {
        rest = &rest[..rest.len() - 1];
    }
    let b = rest.as_bytes();
    let digits = b.len() >= 3 && b[b.len() - 3..].iter().all(u8::is_ascii_digit);
    if digits {
        rest = &rest[..rest.len() - 3];
    }
    if rest.is_empty() || !rest.bytes().all(|c| c.is_ascii_alphabetic()) {
        return None;
    }
    let words = bip39();
    let mut count = 0u8;
    let mut start = 0;
    let bytes = rest.as_bytes();
    if !bytes[0].is_ascii_uppercase() {
        return None;
    }
    for i in 1..=bytes.len() {
        if i == bytes.len() || bytes[i].is_ascii_uppercase() {
            let mut w = Word::default();
            for b in &bytes[start..i] {
                w.push(b.to_ascii_lowercase())?;
            }
            if !words.contains(w.text()) {
                return None;
            }
            count = count.checked_add(1)?;
            start = i;
        }
    }
    Some(PasswordStyle {
        words: count,
        digits,
        special,
    })
}

fn bip39() -> &'static HashSet<&'static str> {
    static S: OnceLock<HashSet<&'static str>> = OnceLock::new();
    S.get_or_init(|| genpass::word_list().into_iter().collect())
}

/// The first passwords, names and words any attacker tries (beyond the
/// BIP-39 list, which already holds many common English words). Counted as if
/// from a list of [`COMMON_SIZE`], so a password made of one is weak.
const COMMON: &str = include_str!("words/common.txt");
const COMMON_SIZE: u32 = 10_000;

fn common() -> &'static HashSet<&'static str> {
    static S: OnceLock<HashSet<&'static str>> = OnceLock::new();
    S.get_or_init(|| COMMON.lines().collect())
}

// The devices of a vault must agree on what is weak, and `f64::log2` and
// `powf` are the platform's own: their last place differs from one to the
// next, and from a debug build to a release one. So bits are counted in
// whole 2^-20ths, and only `+`, `*` and `/`, the same everywhere, turn them
// into seconds.

/// One bit.
const BIT: u64 = 1 << 20;

/// log2 of `n` (not 0), rounded up, so that what takes exactly a second
/// is not "under a second".
const fn log2(n: u32) -> u64 {
    let whole = n.ilog2();
    let mut bits = whole as u64;
    // What is left, from 1 to 2, in 2^-31ths: squared, it says the next bit.
    let mut x = (n as u64) << (31 - whole);
    let mut place = BIT;
    while place > 1 {
        place /= 2;
        x = (x * x) >> 31;
        bits *= 2;
        if x >> 32 == 1 {
            x /= 2;
            bits += 1;
        }
    }
    bits + !n.is_power_of_two() as u64
}

/// 2 to the power of `bits`.
fn exp2(bits: u64) -> f64 {
    // The series of e^x, x under 0.7: the 18th term is below the last place.
    let x = (bits % BIT) as f64 / BIT as f64 * std::f64::consts::LN_2;
    let (mut sum, mut term) = (1.0, 1.0);
    for k in 1..=18 {
        term = term * x / f64::from(k);
        sum += term;
    }
    // More than 2^1000 guesses are as good as that.
    for _ in 0..(bits / BIT).min(1000) {
        sum *= 2.0;
    }
    sum
}

fn class_bits(c: char) -> u64 {
    match c {
        'a'..='z' | 'A'..='Z' => log2(26),
        '0'..='9' => log2(10),
        c if c.is_ascii() => log2(33),
        _ => log2(100),
    }
}

/// A piece of a password, in ASCII: no longer than any word in the lists.
#[derive(Default)]
struct Word {
    bytes: Zeroizing<[u8; MAX_WORD]>,
    len: usize,
}

const MAX_WORD: usize = 14;

impl Word {
    fn push(&mut self, b: u8) -> Option<()> {
        *self.bytes.get_mut(self.len)? = b;
        self.len += 1;
        Some(())
    }

    fn text(&self) -> &str {
        std::str::from_utf8(&self.bytes[..self.len]).unwrap_or("")
    }

    fn backwards(&self) -> Word {
        let mut w = Word {
            bytes: self.bytes.clone(),
            len: self.len,
        };
        w.bytes[..self.len].reverse();
        w
    }

    /// Bits for picking it from the lists, if it is there.
    fn listed(&self) -> Option<u64> {
        if bip39().contains(self.text()) {
            Some(log2(2048))
        } else if common().contains(self.text()) {
            Some(log2(COMMON_SIZE))
        } else {
            None
        }
    }
}

/// The letter a digit or sign stands for in a word. `one`: what `1`, `!` and
/// `|` are, an `i` or an `l`. `c` is lowercase.
fn unleet(c: char, one: char) -> char {
    match c {
        '0' => 'o',
        '1' | '!' | '|' => one,
        '2' => 'z',
        '3' => 'e',
        '4' | '@' => 'a',
        '5' | '$' => 's',
        '6' | '9' => 'g',
        '7' | '+' => 't',
        '8' => 'b',
        '(' => 'c',
        c => c,
    }
}

/// How a word can be written: as it is, or with digits for letters.
const WRITINGS: [(Option<char>, u64); 3] = [(None, 0), (Some('i'), 2 * BIT), (Some('l'), 2 * BIT)];

/// `c` (lowercase) in one of the [`WRITINGS`].
fn read(c: char, one: Option<char>) -> char {
    one.map_or(c, |one| unleet(c, one))
}

/// Bits for the capitals of a word: none, the first letter or all of them
/// are what anyone tries.
fn case_bits(word: &[char]) -> u64 {
    let upper = word.iter().filter(|c| c.is_ascii_uppercase()).count();
    let lower = word.iter().any(|c| c.is_ascii_lowercase());
    if upper == 0 {
        0
    } else if !lower || (upper == 1 && word[0].is_ascii_uppercase()) {
        BIT
    } else {
        word.len() as u64 * BIT
    }
}

/// The keys of a US, a German and a French keyboard, without and with shift:
/// four rows each. A key's neighbours are those beside it, and in the row
/// below the one at the same place and the one before.
const KEYBOARDS: [[&str; 4]; 6] = [
    ["1234567890-=", "qwertyuiop[]", "asdfghjkl;'", "zxcvbnm,./"],
    ["!@#$%^&*()_+", "qwertyuiop{}", "asdfghjkl:\"", "zxcvbnm<>?"],
    ["1234567890", "qwertzuiop", "asdfghjkl", "yxcvbnm,.-"],
    ["!\"\u{A7}$%&/()=", "qwertzuiop", "asdfghjkl", "yxcvbnm;:_"],
    ["1234567890", "azertyuiop", "qsdfghjklm", "wxcvbn?./"],
    [
        "&\u{E9}\"'(-\u{E8}_\u{E7}\u{E0}",
        "azertyuiop",
        "qsdfghjklm",
        "wxcvbn,;:!",
    ],
];

/// Row and place of `c` (lowercase) on a keyboard.
fn key(keyboard: usize, c: char) -> Option<(i32, i32)> {
    let find = |rows: &[&str; 4]| {
        rows.iter().enumerate().find_map(|(row, keys)| {
            let place = keys.chars().position(|k| k == c)?;
            Some((row as i32, place as i32))
        })
    };
    find(&KEYBOARDS[2 * keyboard]).or_else(|| find(&KEYBOARDS[2 * keyboard + 1]))
}

/// A walk from key to neighbouring key, from the start of `keys`, which are
/// those of `text`: `found` gets each length it can have, and its bits. A
/// zigzag (`1q2w3e`) turns once: a step like the one two before is none. A
/// short walk that turns is left out: too many words are one ("were").
fn walks(text: &[char], keys: &[Option<(i32, i32)>], mut found: impl FnMut(usize, u64)) {
    let (mut turns, mut digit, mut sign) = (0, false, false);
    let mut before = [None; 2];
    for (i, pair) in keys.windows(2).enumerate() {
        let [Some(a), Some(b)] = pair else { return };
        let step = (b.0 - a.0, b.1 - a.1);
        if !matches!(step, (0, 1 | -1) | (1, 0 | -1) | (-1, 0 | 1)) {
            return;
        }
        turns += (i > 0 && !before.contains(&Some(step))) as u64;
        before = [Some(step), before[0]];
        let len = i + 2;
        for c in if i == 0 {
            &text[..2]
        } else {
            &text[len - 1..len]
        } {
            digit |= c.is_ascii_digit();
            sign |= c.is_ascii_punctuation();
        }
        if len >= if turns == 0 { 3 } else { 5 } {
            // Where shift went down is one more thing to guess (`567*`).
            let shift = (digit && sign) as u64 * BIT;
            found(
                len,
                6 * BIT + log2(len as u32) + turns * 5 * BIT / 2 + shift,
            );
        }
    }
}

/// The dates that start `text`: day, month and year in the three usual
/// orders, the year 1900 to 2099 or its last two digits, with one separator
/// or none. `found` gets the length and the bits: a day of 200 or 100 years,
/// and two for the way it is written.
fn dates(text: &[char], mut found: impl FnMut(usize, u64)) {
    for order in ["dmy", "mdy", "ymd"] {
        for (year, days) in [(4, 366 * 200), (2, 366 * 100)] {
            if let Some(len) = date(text, order, year) {
                found(len, log2(days) + 2 * BIT);
            }
        }
    }
}

fn date(text: &[char], order: &str, year: usize) -> Option<usize> {
    let mut at = 0;
    let mut separator = None;
    for (i, part) in order.chars().enumerate() {
        if i == 1 {
            separator = text.get(at).filter(|c| "./- _".contains(**c));
        }
        if i > 0 && separator.is_some() {
            if text.get(at) != separator {
                return None;
            }
            at += 1;
        }
        let max = if part == 'y' { year } else { 2 };
        let digits = text[at..].iter().take(max);
        let digits = digits.map_while(|c| c.to_digit(10));
        let (len, n) = digits.fold((0, 0), |(len, n), d| (len + 1, n * 10 + d));
        let ok = match part {
            'y' => len == year && (year == 2 || (1900..2100).contains(&n)),
            'm' => (1..=12).contains(&n),
            _ => (1..=31).contains(&n),
        };
        // One digit alone only where a separator shows it is one.
        if !ok || (i > 0 && len == 1 && separator.is_none()) {
            return None;
        }
        at += len;
    }
    Some(at)
}

/// Only this many characters are scored: the work grows with the square of
/// the length, and a login someone else shares can have a password of any.
/// What is weak this far is called weak, whatever follows.
const MAX_SCORED: usize = 256;

/// A login's own words: the parts of its site and username that are in its
/// password, lowercase. The first thing tried against a login.
fn own_words(e: &Entry) -> Vec<String> {
    let host = e.host.split(':').next().unwrap_or("");
    // Not the last label: `com` says nothing. A bare word is all there is.
    let site = host.rsplit_once('.').map_or(host, |(site, _)| site);
    let mut words: Vec<String> = Vec::new();
    let short = |s: &str| s.chars().take(MAX_SCORED).collect::<String>();
    let password: Zeroizing<Vec<char>> = lower(&e.password);
    for text in [short(site), short(&e.username)] {
        for part in text.split(|c: char| c.is_ascii() && !c.is_ascii_alphanumeric()) {
            let part = part.to_ascii_lowercase();
            // `anna1987` is `anna` as well.
            let name = part.trim_end_matches(|c: char| c.is_ascii_digit());
            for word in [part.as_str(), name] {
                let len = word.chars().count();
                if len >= 3
                    && word != "www"
                    && words.len() < 16
                    && !words.iter().any(|w| w == word)
                    && password.windows(len).any(|p| written(p, word).is_some())
                {
                    words.push(word.to_owned());
                }
            }
        }
    }
    words
}

/// The characters scored, ASCII letters lowercase. No other letter's case
/// counts: every device must agree, and Unicode's tables grow.
fn lower(password: &str) -> Zeroizing<Vec<char>> {
    // Its full size at once, so no part is left behind by growing.
    let mut chars = Zeroizing::new(Vec::with_capacity(MAX_SCORED));
    chars.extend(password.chars().take(MAX_SCORED));
    chars.iter_mut().for_each(|c| c.make_ascii_lowercase());
    chars
}

/// Whether `piece` (lowercase) is `word`, perhaps with digits for letters:
/// the bits for that. As long as each other.
fn written(piece: &[char], word: &str) -> Option<u64> {
    WRITINGS
        .iter()
        .find(|(one, _)| {
            piece
                .iter()
                .zip(word.chars())
                .all(|(c, w)| *c == w || read(*c, *one) == w)
        })
        .map(|(_, bits)| *bits)
}

/// Bits of the cheapest way to build `pw` (its first [`MAX_SCORED`]
/// characters) from the pieces the module's documentation lists, in 2^-20ths
/// ([`BIT`]). `own` is what [`own_words`] gives for its login.
fn estimate_bits(pw: &str, own: &[String]) -> u64 {
    let low = lower(pw);
    let mut chars = Zeroizing::new(Vec::with_capacity(MAX_SCORED));
    chars.extend(pw.chars().take(MAX_SCORED));
    let n = chars.len();
    let own: Vec<(usize, &str)> = own
        .iter()
        .map(|w| (w.chars().count(), w.as_str()))
        .collect();
    let mut keys = Zeroizing::new(Vec::with_capacity(3 * n));
    for keyboard in 0..3 {
        keys.extend(low.iter().map(|c| key(keyboard, *c)));
    }
    // The least for the characters from each on; filled from the end.
    let mut best = vec![0; n + 1];
    // How far the text from each place on goes on like that from `i` on, as
    // written and with case aside.
    let mut same = vec![0usize; n + 1];
    let mut alike = vec![0usize; n + 1];
    for i in (0..n).rev() {
        let rest = &low[i..];
        // One character on its own.
        let mut least = class_bits(chars[i]) + best[i + 1];
        let mut piece = |len: usize, bits: u64| least = least.min(bits + best[i + len]);

        // A word from the lists; or one backwards, with no digits for letters
        // (`Trap4` is not `apart`).
        for (one, bits) in WRITINGS {
            let mut word = Word::default();
            for (k, c) in rest.iter().enumerate() {
                let c = read(*c, one);
                if !c.is_ascii_lowercase() || word.push(c as u8).is_none() {
                    break;
                }
                if word.len < 3 {
                    continue;
                }
                let bits = bits + case_bits(&chars[i..=i + k]);
                if let Some(b) = word.listed() {
                    piece(k + 1, bits + b);
                } else if one.is_none() {
                    if let Some(b) = word.backwards().listed() {
                        piece(k + 1, bits + b + BIT);
                    }
                }
            }
        }
        // One of the login's own, as if from a list of 32.
        for (len, word) in &own {
            if let Some(bits) = rest.get(..*len).and_then(|p| written(p, word)) {
                piece(*len, 5 * BIT + bits + case_bits(&chars[i..i + len]));
            }
        }

        // A year, 1900 to 2099, or a date.
        if let [a, b, c, d, ..] = rest {
            if matches!((a, b), ('1', '9') | ('2', '0')) && c.is_ascii_digit() && d.is_ascii_digit()
            {
                piece(4, log2(200));
            }
        }
        dates(rest, &mut piece);

        // A run of one character.
        let run = chars[i..].iter().take_while(|c| **c == chars[i]).count();
        for len in 3..=run {
            piece(len, class_bits(chars[i]) + log2(len as u32));
        }
        // A sequence up or down, of single characters (abcd, 4321) or of
        // as many of each (aabbcc, 333222).
        let run = rest.iter().take_while(|c| **c == rest[0]).count();
        for step in [1, -1] {
            let mut next = rest[0] as i32;
            let mut len = 0;
            for group in rest.chunks_exact(run) {
                if !group
                    .iter()
                    .all(|c| *c as i32 == next && c.is_ascii_alphanumeric())
                {
                    break;
                }
                next += step;
                len += run;
                if len >= 3 && len > run {
                    let each = if run > 1 { 2 * BIT } else { BIT };
                    piece(len, class_bits(chars[i]) + each + log2(len as u32));
                }
            }
        }
        // A walk over a keyboard.
        for keys in keys.chunks_exact(n) {
            walks(rest, &keys[i..], &mut piece);
        }

        // What came before, again: all of the last few characters, once or
        // more (BridgeBridge), or any part of it.
        for from in 0..i {
            let next = |ends: usize, eq: bool| if eq { ends + 1 } else { 0 };
            same[from] = next(same[from + 1], chars[from] == chars[i]);
            alike[from] = next(alike[from + 1], low[from] == low[i]);
            let unit = i - from;
            if unit >= 3 {
                for times in 1..=same[from] / unit {
                    piece(times * unit, BIT + log2(times as u32 + 1));
                }
            }
        }
        let place = 4 * BIT + log2(i.max(1) as u32);
        for (ends, case) in [(&same, 0), (&alike, BIT)] {
            for len in 3..=ends[..i].iter().copied().max().unwrap_or(0) {
                piece(len, place + case + log2(len as u32));
            }
        }
        best[i] = least;
    }
    best[0]
}

// ------------------------------------------------------------ breaches

/// The SHA-1 of `password` in upper-case hex, as Have I Been Pwned lists
/// it. All of it narrows a guess at the password to one, so it is wiped
/// after use; only [`breach_prefix`] leaves this module.
fn sha1_hex(password: &str) -> Zeroizing<String> {
    let mut hash = Sha1::digest(password.as_bytes());
    let hex = Zeroizing::new(hex::encode_upper(hash));
    hash.as_mut_slice().zeroize();
    hex
}

/// What a breach check sends for `password`: the first five hex characters
/// of its SHA-1 (`GET https://api.pwnedpasswords.com/range/<prefix>`).
pub fn breach_prefix(password: &str) -> String {
    sha1_hex(password)[..5].to_owned()
}

/// A reply is read this far (bytes): twenty times the longest there is.
const MAX_RANGE: usize = 1 << 20;

/// How often `password` appears in a range reply (lines `SUFFIX:COUNT`),
/// 0 if it does not. Padding lines (`Add-Padding: true`) have count 0.
///
/// The reply comes from the network, so nothing in it is relied on: a line
/// of any other form is skipped, of a suffix listed twice the highest count
/// holds, and a count past the largest number is that number.
pub fn breach_count(password: &str, range: &str) -> u64 {
    let hash = sha1_hex(password);
    let suffix = &hash.as_bytes()[5..];
    let mut body = range.as_bytes();
    if body.len() > MAX_RANGE {
        // Up to the last whole line.
        body = &body[..MAX_RANGE];
        let end = body.iter().rposition(|b| *b == b'\n').unwrap_or(0);
        body = &body[..end];
    }
    body.split(|b| *b == b'\n')
        .map(|l| l.trim_ascii())
        .filter(|l| l.len() > suffix.len() && l[suffix.len()] == b':')
        .filter(|l| l[..suffix.len()].eq_ignore_ascii_case(suffix))
        .filter_map(|l| count(&l[suffix.len() + 1..]))
        .max()
        .unwrap_or(0)
}

fn count(digits: &[u8]) -> Option<u64> {
    if digits.is_empty() || !digits.iter().all(u8::is_ascii_digit) {
        return None;
    }
    Some(digits.iter().fold(0u64, |n, d| {
        n.saturating_mul(10).saturating_add(u64::from(d - b'0'))
    }))
}

// ------------------------------------------------------------ the report

/// What is wrong with one login. Only flagged logins are in a [`Report`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LoginHealth {
    pub id: String,
    /// How many logins (this one included) have this password; 0 if only
    /// this one.
    pub reused: u32,
    /// Set when weak: the detail's line saying how long guessing takes.
    pub weak: Option<String>,
    pub no_totp: bool,
    pub old: bool,
    /// Times the password appears in Have I Been Pwned's list; 0 when not
    /// found or not checked.
    pub breaches: u64,
    /// Uses in the last 90 days, on every device (SPEC.md 6.28).
    pub uses: u32,
    /// Not used or edited for half a year: when it last was (Unix seconds);
    /// 0 when it was, or when the vault has not counted uses that long.
    pub unused_since: u64,
}

impl LoginHealth {
    pub fn flagged(&self) -> bool {
        self.reused > 0
            || self.weak.is_some()
            || self.no_totp
            || self.old
            || self.breaches > 0
            || self.unused_since > 0
    }

    fn at_risk(&self) -> bool {
        self.reused > 0 || self.weak.is_some() || self.old || self.breaches > 0
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Report {
    /// Flagged logins: those whose password wants changing first, by uses,
    /// most first; then the rest. Equals are by site, username and id, as
    /// the vault lists them, so every device shows the same order.
    pub logins: Vec<LoginHealth>,
    pub reused: u32,
    pub weak: u32,
    pub no_totp: u32,
    pub old: u32,
    pub breached: u32,
    /// Not used for half a year (SPEC.md 6.28).
    pub unused: u32,
    /// Logins looked at (live, not a file, with a password).
    pub checked: u32,
    /// Flagged logins whose password itself wants changing (breached,
    /// reused, weak or old; a missing code alone does not count): the
    /// number the list shows beside "Password health".
    pub at_risk: u32,
}

/// The logins health looks at: live, not a file, with a password (a code
/// saved alone and a note have none).
fn is_login(e: &Entry) -> bool {
    e.is_live() && e.file.is_none() && !e.password.is_empty()
}

/// The prefixes a breach check asks for, one per distinct password, sorted.
pub fn breach_prefixes(entries: &[Entry]) -> Vec<String> {
    entries
        .iter()
        .filter(|e| is_login(e))
        .map(|e| breach_prefix(&e.password))
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect()
}

/// The health of every login in `entries` at `now` (Unix seconds).
/// `ranges` holds the breach check's replies by prefix; a prefix that is
/// missing (check off, or its fetch failed) counts as not breached.
pub fn analyze(entries: &[Entry], now: u64, ranges: &HashMap<String, String>) -> Report {
    analyze_with_usage(entries, now, ranges, &crate::usage::Summary::default())
}

/// [`analyze`] with the use history (SPEC.md 6.28): each login's uses in the
/// last 90 days, the logins not used for half a year flagged as unused, and
/// the flagged logins whose password wants changing ordered by those uses,
/// most first, ahead of the rest.
pub fn analyze_with_usage(
    entries: &[Entry],
    now: u64,
    ranges: &HashMap<String, String>,
    usage: &crate::usage::Summary,
) -> Report {
    // Unused needs half a year of counting first.
    let counting = usage
        .since
        .is_some_and(|s| now.saturating_sub(s) >= crate::usage::UNUSED_AFTER_SECS);
    let mut logins: Vec<&Entry> = entries.iter().filter(|e| is_login(e)).collect();
    logins.sort_by(|a, b| (&a.host, &a.username, &a.id).cmp(&(&b.host, &b.username, &b.id)));
    let mut uses: HashMap<&str, u32> = HashMap::new();
    for e in &logins {
        *uses.entry(e.password.as_str()).or_default() += 1;
    }
    // Each distinct password is scored and looked for once.
    let mut known: HashMap<&str, (Option<String>, u64)> = HashMap::new();
    let mut report = Report {
        checked: logins.len() as u32,
        ..Report::default()
    };
    for e in logins {
        let n = uses[e.password.as_str()];
        let (weak, breaches) = known.entry(e.password.as_str()).or_insert_with(|| {
            let range = ranges.get(&breach_prefix(&e.password));
            (
                weak_line(&e.password, &[]),
                range.map_or(0, |r| breach_count(&e.password, r)),
            )
        });
        // And again for a login whose own site or username is in it.
        let own = own_words(e);
        let weak = if own.is_empty() {
            weak.clone()
        } else {
            weak_line(&e.password, &own)
        };
        let h = LoginHealth {
            id: e.id.clone(),
            reused: if n > 1 { n } else { 0 },
            weak,
            // A second factor by SMS, email or key counts as one.
            no_totp: e.totp.is_none() && e.second_factor.is_none(),
            // When the password itself last changed: the history says so
            // once it has changed (6.15); before that, the last edit.
            old: now.saturating_sub(
                e.password_history
                    .first()
                    .map_or(e.updated_at, |p| p.replaced_at),
            ) > OLD_AFTER_SECS,
            breaches: *breaches,
            uses: usage.recent.get(&e.id).copied().unwrap_or(0),
            unused_since: {
                let last = usage
                    .last_used
                    .get(&e.id)
                    .copied()
                    .unwrap_or(0)
                    .max(e.updated_at)
                    .max(e.created_at);
                if counting && now.saturating_sub(last) > crate::usage::UNUSED_AFTER_SECS {
                    last
                } else {
                    0
                }
            },
        };
        if !h.flagged() {
            continue;
        }
        report.reused += (h.reused > 0) as u32;
        report.weak += h.weak.is_some() as u32;
        report.no_totp += h.no_totp as u32;
        report.old += h.old as u32;
        report.breached += (h.breaches > 0) as u32;
        report.unused += (h.unused_since > 0) as u32;
        report.at_risk += h.at_risk() as u32;
        report.logins.push(h);
    }
    // Stable, so equals keep the order above.
    report
        .logins
        .sort_by_key(|h| Reverse(h.at_risk().then_some(h.uses)));
    report
}

/// Where "Change password on site" goes: the site itself, `https://<host>/`.
/// `host` is a site as an entry has it: a name or an IP address, perhaps
/// with a port, an IPv6 address perhaps without its brackets. `None` for
/// what a browser would not open, and for a bare word (`netflix`).
pub fn change_password_url(host: &str) -> Option<String> {
    let h = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if !h.contains(['.', ':']) || !h.bytes().all(|b| b.is_ascii_graphic()) {
        return None;
    }
    let (name, port) = if h.parse::<Ipv6Addr>().is_ok() {
        (h.as_str(), "")
    } else {
        // After the brackets of an IPv6 address, or after the last colon.
        let end = h
            .find(']')
            .map(|i| i + 1)
            .or_else(|| h.rfind(':'))
            .unwrap_or(h.len());
        h.split_at(end)
    };
    let name = url_host(name.trim_end_matches('.'))?;
    let port = match port.strip_prefix(':') {
        Some(p) if p.len() <= 5 && p.bytes().all(|b| b.is_ascii_digit()) => {
            p.parse::<u16>().ok().filter(|p| *p != 0)?
        }
        None if port.is_empty() => 443,
        _ => return None,
    };
    Some(match port {
        443 => format!("https://{name}/"),
        _ => format!("https://{name}:{port}/"),
    })
}

/// `host` (lowercase) as an address holds it: an IPv6 address in brackets,
/// an IPv4 one without, in its usual form. `None` for what is not a host
/// name or an IP address.
fn url_host(host: &str) -> Option<String> {
    normalize_host(host).ok()?;
    let bare = host
        .strip_prefix('[')
        .and_then(|h| h.strip_suffix(']'))
        .unwrap_or(host);
    let last = host.rsplit('.').next()?;
    Some(match bare.parse::<IpAddr>() {
        Ok(IpAddr::V6(_)) => format!("[{bare}]"),
        Ok(IpAddr::V4(ip)) => ip.to_string(),
        // A name never ends in a number: browsers read such a host as an
        // IPv4 address, or refuse it.
        Err(_) if last.bytes().all(|b| b.is_ascii_digit()) || number(last).is_some() => {
            ipv4(host)?.to_string()
        }
        Err(_) => host.to_owned(),
    })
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
fn number(s: &str) -> Option<u32> {
    let (digits, radix) = match s.strip_prefix("0x") {
        Some("") => return Some(0),
        Some(hex) => (hex, 16),
        None if s.len() > 1 && s.starts_with('0') => (&s[1..], 8),
        None => (s, 10),
    };
    // `from_str_radix` alone would take a sign.
    if digits.starts_with('+') {
        return None;
    }
    u32::from_str_radix(digits, radix).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::totp::Totp;

    fn is_weak(pw: &str) -> bool {
        weak_line(pw, &[]).is_some()
    }

    #[test]
    fn passwords_outside_ascii_are_scored_not_crashed_on() {
        for pw in [
            "Ölkanne",
            "meinÖlkännchen1",
            "Пароль123",
            "ÉCOLE",
            "Ωmega-Ωmega",
            "İstanbul1",
            "ǅungla",
            "ßtraße",
            "密码密码密码",
            "🔑🔑🔑🔑",
            "e\u{301}cole\u{301}",
        ] {
            assert!(estimate_bits(pw, &[]) > 5 * BIT, "{pw}");
            let _ = weak_line(pw, &[]);
        }
    }

    /// What is slowest to score, `n` characters of each.
    fn slow_patterns(n: usize) -> Vec<String> {
        [
            "a",
            "\u{1F511}",
            "ab",
            "aB1!",
            "abcdefghijklmnopqrstuvwxyz",
            "qwertyuiop-Zx9",
            "1qaz2wsx3edc",
            "passwordmonkeydragon",
            "BridgeOrbitTiger",
            "P@ssw0rd",
        ]
        .iter()
        .map(|p| p.chars().cycle().take(n).collect())
        .collect()
    }

    // A login shared or imported from someone else can have any password:
    // 20,000 of one character took 6 seconds, on every change of the vault.
    #[test]
    fn a_very_long_password_is_scored_quickly() {
        for pw in slow_patterns(100_000) {
            let entries = [login("a", "a.com", &pw, NOW)];
            let start = std::time::Instant::now();
            analyze(&entries, NOW, &HashMap::new());
            let took = start.elapsed();
            assert!(took < std::time::Duration::from_secs(1), "{took:?}");
        }
    }

    #[test]
    fn a_password_past_the_limit_is_scored_by_its_start() {
        for pw in slow_patterns(MAX_SCORED + 50) {
            let start: String = pw.chars().take(MAX_SCORED).collect();
            assert_eq!(estimate_bits(&pw, &[]), estimate_bits(&start, &[]));
        }
    }

    fn login(id: &str, host: &str, password: &str, updated_at: u64) -> Entry {
        Entry {
            id: id.into(),
            host: host.into(),
            username: "me".into(),
            password: password.into(),
            quick: true,
            created_at: updated_at,
            updated_at,
            ..Entry::default()
        }
    }

    const NOW: u64 = 1_800_000_000;
    const DAY: u64 = 86_400;

    #[test]
    fn generated_passwords_measure_as_the_generator_says() {
        let secs = guess_secs("BridgeOrbitTiger482!", &[]);
        assert_eq!(genpass::human_duration(secs), "11 years");
        assert!(!is_weak("BridgeOrbitTiger482!"));
        // The generator's own options: two words need the digits and the
        // special character, three pass bare.
        assert!(!is_weak("BridgeOrbitTiger"));
        assert!(!is_weak("BridgeOrbit482!"));
        assert!(is_weak("BridgeOrbit482"));
        assert!(is_weak("BridgeOrbit!"));
        assert!(is_weak("BridgeOrbit"));
    }

    // Seconds from `powf` differed in the last place between a debug and a
    // release build for one score in 600, and between platforms.
    #[test]
    fn every_build_scores_the_same() {
        let got = ["Tr0ub4dor&3xQ", "BridgeOrbit4!", "monkey99", "\u{D6}lkanne"]
            .map(|pw| (estimate_bits(pw, &[]), guess_secs(pw, &[]).to_bits()));
        let want = [
            (60098237, 4785658203079546591),
            (33938550, 4673338502515171978),
            (18500926, 4607290510836737737),
            (36539203, 4684547163647240033),
        ];
        assert_eq!(got, want);
        // And right: against this platform's own.
        for n in 1..=20_000 {
            let off = log2(n) as f64 / BIT as f64 - f64::from(n).log2();
            assert!((-1e-9..2e-6).contains(&off), "log2({n}) is off by {off}");
        }
        for bits in (0..60 * BIT).step_by(98_765) {
            let real = (bits as f64 / BIT as f64).exp2();
            assert!((exp2(bits) / real - 1.0).abs() < 1e-14, "2^{bits}");
        }
        assert!(exp2(u64::MAX).is_finite());
    }

    #[test]
    fn the_least_that_passes() {
        assert!(!is_weak("BridgeOrbit4!"));
        for pw in ["bridgeorbit4!", "BridgeOrbit4", "BridgeOrbit!", "Bridge4!"] {
            assert!(is_weak(pw), "{pw} should be weak");
        }
    }

    #[test]
    fn weak_passwords() {
        for pw in [
            "123456",
            "password",
            "Password1",
            "P@ssw0rd!",
            "qwerty123",
            "Summer2024!",
            "letmein",
            "iloveyou",
            "aaaaaaaaaaaa",
            "abcdefgh",
            "monkey99",
            "Liverpool1892",
            "zxcvbnm,./",
            "hello",
            "Jennifer1987",
            "1q2w3e4r",
            "abc",
            "",
        ] {
            assert!(is_weak(pw), "{pw} should be weak");
        }
    }

    #[test]
    fn strong_passwords() {
        for pw in [
            "x7#Kp9!vQ2$m",
            "correct horse battery staple",
            "Tr0ub4dor&3xQ",
            "hT8@qL2!zR5w",
            "9fK2mX7pQ4vB8nL3",
        ] {
            assert!(
                !is_weak(pw),
                "{pw} should not be weak ({} bits)",
                estimate_bits(pw, &[]) / BIT
            );
        }
        assert!(weak_line("password", &[])
            .unwrap()
            .contains("under a second"));
    }

    fn rate(pw: &str) -> String {
        format!(
            "{pw}: {:.1} bits",
            estimate_bits(pw, &[]) as f64 / BIT as f64
        )
    }

    // Each of these came out "not weak".
    #[test]
    fn passwords_that_only_look_strong() {
        for pw in [
            // The generator's shape, but a word repeated.
            "AbandonAbandonAbandon123!",
            "AppleAppleApple",
            "AppleApple123!",
            "ArtistArtistArtist",
            // Repeats of anything.
            "passwordpasswordpassword",
            "hello-hello-hello-hello",
            "Bridge4!Bridge4!Bridge4!",
            "x7#x7#x7#x7#x7#",
            "bridgeBridgeBRIDGE",
            // Keyboards: backwards, down the columns, zigzag, with shift.
            "poiuytrewq",
            "1qaz2wsx3edc",
            "1qaz!QAZ2wsx@WSX",
            "zaq12wsx",
            "1q2w3e4r5t6y",
            "!@#$%^&*()",
            "!QAZ@WSX",
            // German and French ones.
            "\u{E9}\"'(-\u{E8}_",
            "mlkjhgfdsq",
            "-.,mnbvcxy",
            "/.?nbvcxw",
            // Dates.
            "25.12.1990!",
            "jo25.12.1990",
            "1990-12-25xy",
            "12/25/90!!",
            // Doubled sequences, longer than chance.
            "112233445566",
            "aabbccddeeff",
            // Words backwards, or with other signs for letters.
            "drowssap",
            "Drowssap1!",
            "6ood1uck99",
            "5un5h1n3!77",
            // Names, and common words the BIP-39 list lacks.
            "Elizabeth1",
            "Christopher1!",
            "Dolphin2019!",
            "Manchester2024!",
        ] {
            assert!(is_weak(pw), "{}", rate(pw));
        }
    }

    #[test]
    fn a_login_s_own_site_and_username_are_the_first_guess() {
        let weak = |host: &str, username: &str, password: &str| {
            let mut e = login("a", host, password, NOW);
            e.username = username.into();
            let r = analyze(&[e], NOW, &HashMap::new());
            assert_eq!(r.logins.len(), 1, "no code");
            r.weak == 1
        };
        for (host, username, password) in [
            ("login.zalando.de", "me", "Zalando#7291"),
            ("zalando.de:443", "me", "z4l4nd0#7291"),
            ("zalando", "me", "Zalando#7291"),
            ("my-zalando.co.uk", "me", "Zalando#7291"),
            ("a.com", "jo.kowalczyk@a.com", "Kowalczyk#7291"),
            ("a.com", "kowalczyk1987", "Kowalczyk#7291"),
            ("a.com", "x7Kp9vQ2mT", "x7Kp9vQ2mT"),
            ("a.com", "j\u{FC}rgens", "J\u{FC}rgens#7291"),
        ] {
            assert!(weak(host, username, password), "{password}");
            assert!(!weak("other.com", "me", password), "{password}");
        }
        // The same password on two sites is weak where it names the site.
        let entries = [
            login("a", "zalando.de", "Zalando#7291", NOW),
            login("b", "other.de", "Zalando#7291", NOW),
        ];
        let r = analyze(&entries, NOW, &HashMap::new());
        let flags = r.logins.iter().map(|l| (l.id.as_str(), l.weak.is_some()));
        assert!(flags.eq([("b", false), ("a", true)]));
        // `com` and `www` name nothing, and a strong password stays strong.
        let mut e = login("a", "www.com.com", "x", NOW);
        e.password = "www-and-com".into();
        assert_eq!(own_words(&e), ["com"]);
        assert!(!weak("tiger.com", "orbit", "BridgeOrbitTiger482!"));
        assert!(!weak("a.com", "x7", "x7#Kp9!vQ2$m"));
    }

    #[test]
    fn what_a_login_s_words_cost_has_a_bound() {
        let mut e = login("a", &"ab.".repeat(100_000), &"ab1".repeat(100_000), NOW);
        e.username = (0..100_000).map(|i| format!("ab{i}.")).collect();
        let start = std::time::Instant::now();
        assert!(own_words(&e).len() <= 16);
        analyze(&[e], NOW, &HashMap::new());
        let took = start.elapsed();
        assert!(took < std::time::Duration::from_secs(2), "{took:?}");
    }

    #[test]
    fn generated_passwords_keep_the_generators_measure() {
        use crate::rng::OsRng;
        for (words, digits, special) in [
            (2, true, true),
            (3, false, false),
            (3, true, true),
            (4, false, true),
        ] {
            let style = PasswordStyle {
                words,
                digits,
                special,
            };
            let mut kept = 0;
            for _ in 0..200 {
                let pw = genpass::generate_password(style, &mut OsRng).unwrap();
                let secs = guess_secs(&pw, &[]);
                let most = genpass::crack_times(style).proper_secs;
                assert!(secs <= most);
                kept += (secs > 0.9 * most) as u32;
            }
            // All but one in hundreds, that has the same word twice.
            assert!(kept >= 190, "{words} words: {kept} of 200");
        }
    }

    // Digits in a row and the sign on the next key came with the draw: one
    // generated password in 600 of this style was called weak for it.
    #[test]
    fn digits_a_generator_drew_in_a_row_do_not_make_it_weak() {
        for pw in ["WheelCurtain654#", "FlameDynamic567*", "BlouseSoccer234%"] {
            assert!(!is_weak(pw), "{}", rate(pw));
        }
        assert!(is_weak("WheelWheel654#"));
    }

    /// No other piece makes a listed word much cheaper than the list does
    /// (`def` in `defy` saves 0.02 bits), so [`the_least_that_passes`] holds
    /// for any two.
    #[test]
    fn a_word_costs_what_the_list_says() {
        for w in genpass::word_list() {
            let w = w[..1].to_uppercase() + &w[1..];
            let bits = estimate_bits(&w, &[]);
            assert!(
                bits <= 12 * BIT && bits > 12 * BIT - BIT / 50,
                "{}",
                rate(&w)
            );
        }
    }

    // Rust's `to_lowercase` gives a capital sigma another small letter at
    // the end of a word, which other languages' does not, and grows with
    // Unicode. No score depends on it: only ASCII letters have a case here.
    #[test]
    fn no_score_depends_on_a_case_table() {
        let bits = |pw: &str| estimate_bits(pw, &[]);
        for (a, b) in [
            (
                "\u{39F}\u{394}\u{39F}\u{3A3}",
                "\u{39F}\u{394}\u{39F}\u{3C2}",
            ),
            (
                "\u{39F}\u{394}\u{39F}\u{3A3}",
                "\u{39F}\u{394}\u{39F}\u{3C3}",
            ),
            ("Bridge\u{3A3}", "Bridge\u{3C2}"),
            ("\u{3A3}Bridge \u{3A3}4", "\u{3C3}Bridge \u{3C2}4"),
            // Kelvin's K, a dotted capital I, a title-case letter.
            ("mon\u{212A}ey", "mon\u{E9}ey"),
            ("\u{130}stanbul", "\u{E9}stanbul"),
            ("\u{1C5}ungla", "\u{E9}ungla"),
        ] {
            assert_eq!(bits(a), bits(b), "{a} {b}");
        }
    }

    #[test]
    fn dates_are_read_in_every_order() {
        let len = |s: &str| {
            let mut most = 0;
            dates(&s.chars().collect::<Vec<_>>(), |n, _| most = most.max(n));
            most
        };
        for (date, n) in [
            ("25.12.1990", 10),
            ("1.2.90", 6),
            ("12/25/1990", 10),
            ("1990-1-5", 8),
            ("19901225", 8),
            ("251290", 6),
            ("901225x", 6),
            ("25 12 1990", 10),
            ("25.12-1990", 0),
            ("32.13.1990", 0),
            ("25.12.1890", 8),
            ("0.12.1990", 0),
            ("2512", 0),
            ("1 2", 0),
            ("", 0),
        ] {
            assert_eq!(len(date), n, "{date}");
        }
    }

    #[test]
    fn breach_matching() {
        // SHA-1("password") = 5BAA61E4C9B93F3F0682250B6CF8331B7EE68FD8.
        assert_eq!(breach_prefix("password"), "5BAA6");
        let reply = "0018A45C4D1DEF81644B54AB7F969B88D65:1\r\n1E4C9B93F3F0682250B6CF8331B7EE68FD8:9659365\r\n1E4C9B93F3F0682250B6CF8331B7EE68FD9:0\r\n";
        assert_eq!(breach_count("password", reply), 9_659_365);
        assert_eq!(breach_count("password", &reply.to_lowercase()), 9_659_365);
        assert_eq!(
            breach_count("password", "1E4C9B93F3F0682250B6CF8331B7EE68FD9:0"),
            0
        );
        assert_eq!(breach_count("password", ""), 0);
        assert_eq!(breach_count("password", "garbage\nlines:x\n"), 0);
    }

    const SUFFIX: &str = "1E4C9B93F3F0682250B6CF8331B7EE68FD8";

    #[test]
    fn a_hostile_reply_is_read_safely() {
        for (reply, n) in [
            // Too large a count read as not breached.
            ("S:18446744073709551616", u64::MAX),
            ("S:18446744073709551615", u64::MAX),
            (&format!("S:{}", "9".repeat(10_000)), u64::MAX),
            // A padding line, or one that says nothing, hid the real one.
            ("S:0\r\nS:5\r\n", 5),
            ("S:\nS:x\nS:-1\nS:+1\nS:1.5\nS:7", 7),
            ("S:5\nS:0", 5),
            ("  S:0005\t\r\n", 5),
            ("\n\n:\n::\n:5\nS\nS;5\nS5\n0S:5\nS :5\n", 0),
            ("S:5\u{663}", 0),
            ("\u{FEFF}S:5", 0),
        ] {
            assert_eq!(
                breach_count("password", &reply.replace('S', SUFFIX)),
                n,
                "{}",
                &reply[..reply.len().min(40)]
            );
        }
    }

    #[test]
    fn an_endless_reply_is_read_only_so_far() {
        let real = format!("{SUFFIX}:42\r\n");
        let filler = "0018A45C4D1DEF81644B54AB7F969B88D65:1\r\n";
        let near = filler.repeat(20_000) + &real;
        assert!(near.len() < MAX_RANGE);
        assert_eq!(breach_count("password", &near), 42);
        let far = filler.repeat(MAX_RANGE / filler.len() + 1) + &real;
        assert_eq!(breach_count("password", &far), 0);
        // Nor is a line cut short read: 42 is not 4.
        let cut = " ".repeat(MAX_RANGE - real.len() + 3) + &real;
        assert_eq!(breach_count("password", &cut), 0);
        // One reply for many logins with the same password is read once.
        let entries: Vec<Entry> = (0..2_000)
            .map(|i| login(&i.to_string(), "a.com", "password", NOW))
            .collect();
        let ranges = HashMap::from([("5BAA6".to_owned(), "\n".repeat(MAX_RANGE))]);
        let start = std::time::Instant::now();
        assert_eq!(analyze(&entries, NOW, &ranges).breached, 0);
        let took = start.elapsed();
        assert!(took < std::time::Duration::from_secs(5), "{took:?}");
    }

    #[test]
    fn only_five_characters_of_the_hash_are_asked_for() {
        let entries = [
            login("a", "a.com", "password", NOW),
            login("b", "b.com", "p\u{E4}ssword", NOW),
            login("c", "c.com", &"x".repeat(1_000), NOW),
        ];
        let prefixes = breach_prefixes(&entries);
        assert_eq!(prefixes.len(), 3);
        for p in prefixes {
            assert_eq!((p.len(), p.capacity()), (5, 5));
            assert!(p
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'A'..=b'F').contains(&b)));
        }
    }

    #[test]
    fn the_report() {
        let mut with_code = login("c", "code.com", "x7#Kp9!vQ2$m", NOW);
        with_code.totp = Some(Totp::from_secret("JBSWY3DPEHPK3PXP", "code.com", "me").unwrap());
        let file = login("f", "", "", NOW);
        let mut gone = login("g", "gone.com", "password", NOW);
        gone.deleted = true;
        let mut note = login("n", "", "", NOW);
        note.notes = "just a note".into();
        let entries = vec![
            login("a", "bank.com", "hT8@qL2!zR5w", NOW),
            login("b", "shop.com", "hT8@qL2!zR5w", NOW - 400 * DAY),
            with_code,
            login("w", "weak.com", "password", NOW - 10 * DAY),
            gone,
            note,
            file,
        ];
        let r = analyze(&entries, NOW, &HashMap::new());
        assert_eq!(
            r.checked, 4,
            "the deleted one, the note and the file are not logins"
        );
        assert_eq!(
            r.logins.iter().map(|l| l.id.as_str()).collect::<Vec<_>>(),
            ["a", "b", "w"],
            "c has nothing wrong"
        );
        assert_eq!(
            (r.reused, r.weak, r.no_totp, r.old, r.breached),
            (2, 1, 3, 1, 0)
        );
        assert_eq!(r.at_risk, 3);
        let b = &r.logins[1];
        assert_eq!(b.reused, 2);
        assert!(b.old && b.no_totp && b.weak.is_none());
        assert!(r.logins[2].weak.is_some());
        // A notes edit today does not make an old password new: the history
        // says when the password last changed.
        let mut edited = login("h", "h.example", "Tr0ub4dor&3-horse-staple", NOW);
        edited.password_history = vec![crate::vault::PastPassword {
            password: "before".into(),
            replaced_at: NOW - 2 * OLD_AFTER_SECS,
        }];
        assert!(analyze(&[edited], NOW, &HashMap::new()).logins[0].old);
        // A year to the day is not old yet.
        assert!(!analyze(
            &[login("y", "y.com", "x7#Kp9!vQ2$m", NOW - 365 * DAY)],
            NOW,
            &HashMap::new()
        )
        .logins
        .iter()
        .any(|l| l.old));

        // The breach check: the replies come in by prefix; nothing missing is breached.
        let want: BTreeSet<String> = ["hT8@qL2!zR5w", "x7#Kp9!vQ2$m", "password"]
            .iter()
            .map(|p| breach_prefix(p))
            .collect();
        assert_eq!(
            breach_prefixes(&entries),
            want.into_iter().collect::<Vec<_>>(),
            "one per distinct password, the deleted one's not again"
        );
        let mut ranges = HashMap::new();
        ranges.insert(
            "5BAA6".to_owned(),
            "1E4C9B93F3F0682250B6CF8331B7EE68FD8:42\r\n".to_owned(),
        );
        let r = analyze(&entries, NOW, &ranges);
        assert_eq!(r.breached, 1);
        assert_eq!(r.logins.iter().find(|l| l.id == "w").unwrap().breaches, 42);
    }

    #[test]
    fn the_order_does_not_depend_on_the_order_given() {
        let strong = ["x7#Kp9!vQ2$m", "hT8@qL2!zR5w", "9fK2mX7pQ4vB8nL3"];
        let mut entries = vec![
            login("5", "b.com", strong[0], NOW),
            login("4", "a.com", strong[1], NOW),
            login("3", "a.com", "password", NOW),
            login("2", "a.com", "hello", NOW),
            login("1", "c.com", "monkey", NOW),
            login("0", "d.com", strong[2], NOW),
        ];
        entries[2].username = "zoe".into();
        let mut usage = crate::usage::Summary::default();
        usage.recent.insert("1".into(), 9);
        usage.recent.insert("0".into(), 99);
        for turn in 0..entries.len() {
            entries.rotate_left(turn);
            let r = analyze_with_usage(&entries, NOW, &HashMap::new(), &usage);
            let ids: Vec<_> = r.logins.iter().map(|l| l.id.as_str()).collect();
            // At risk by uses, then by site, username and id; then the rest.
            assert_eq!(ids, ["1", "2", "3", "4", "5", "0"]);
        }
    }

    #[test]
    fn change_password_urls() {
        assert_eq!(
            change_password_url("bank.com").as_deref(),
            Some("https://bank.com/")
        );
        assert_eq!(
            change_password_url("Login.Bank.co.uk.").as_deref(),
            Some("https://login.bank.co.uk/")
        );
        assert_eq!(
            change_password_url("192.168.1.10:8443").as_deref(),
            Some("https://192.168.1.10:8443/")
        );
        assert_eq!(change_password_url(""), None);
        assert_eq!(change_password_url("My bank"), None);
        assert_eq!(change_password_url("evil.com/path?x"), None);
        assert_eq!(change_password_url("user@evil.com"), None);
        for (host, url) in [
            ("::", "https://[::]/"),
            ("::1", "https://[::1]/"),
            ("2001:DB8::1", "https://[2001:db8::1]/"),
            ("[::1]", "https://[::1]/"),
            ("[::1]:8443", "https://[::1]:8443/"),
            ("[1.2.3.4]", "https://1.2.3.4/"),
            ("127.1", "https://127.0.0.1/"),
            ("10.0.0.01", "https://10.0.0.1/"),
            ("0x7F.1:81", "https://127.0.0.1:81/"),
            ("bank.com:443", "https://bank.com/"),
            ("bank.com.:0444", "https://bank.com:444/"),
            ("localhost:8443", "https://localhost:8443/"),
            ("xn--mnchen-3ya.de", "https://xn--mnchen-3ya.de/"),
        ] {
            assert_eq!(change_password_url(host).as_deref(), Some(url));
        }
    }

    // Letters, digits and `.-:[]` in any order used to do.
    #[test]
    fn a_host_no_browser_takes_has_no_change_password_url() {
        for host in [
            ":",
            "[",
            "]",
            "[]",
            ".",
            "...",
            "a..b",
            "a..com",
            ".a.com",
            "[a.com]",
            "[::1",
            "::1]",
            "[::1]x",
            "[::1]:",
            "[[::1]]",
            "1::2::3",
            "a.com:",
            "a.com:b",
            "a.com:0",
            "a.com:65536",
            "a.com:+80",
            "a.com:80:80",
            ":443",
            "256.1.1.1",
            "1.2.3.4.5",
            "a.com.1",
            "a.0x1",
            "a_b.com",
            "netflix",
            "m\u{FC}nchen.de",
            "a.com .",
            "a.com :80",
            "[::1]\u{FC}",
        ] {
            assert_eq!(change_password_url(host), None, "{host}");
        }
        assert_eq!(
            change_password_url(&format!("{}.com", "a".repeat(250))),
            None
        );
    }
}
