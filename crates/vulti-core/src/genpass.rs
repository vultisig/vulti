//! Generated passwords: a few words from the BIP-39 English list (the one
//! Bitcoin wallets use for seed phrases), each capitalised, then three digits
//! and one special character, e.g. `BridgeOrbitTiger482!`. Easy to read
//! out and type on a phone, long enough to be strong.
//!
//! The list (`words/bip39-english.txt`) is the one in the bitcoin/bips
//! repository, unchanged: 2048 common words of 3 to 8 letters, each unique
//! in its first four letters. SHA-256
//! `2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda`.
//!
//! Strength with the defaults (3 words, 3 digits, 1 of 8 special
//! characters): 3·11 + 10 + 3 = about 45 bits; each word adds 11 bits (and
//! multiplies the time to guess by 2048). Sites that refuse special
//! characters or digits can leave them out; add a word to make up for it.
//! `strength_line` puts it as time to guess.

use crate::error::{Error, Result};
use rand_core::CryptoRng;
use zeroize::Zeroizing;

const WORDS: &str = include_str!("words/bip39-english.txt");
const WORD_COUNT: usize = 2048;
/// Where each word starts in `WORDS`, and where one more would. The
/// compiler fills it in, and refuses a list of another shape.
static STARTS: [u16; WORD_COUNT + 1] = {
    let text = WORDS.as_bytes();
    assert!(text.len() <= u16::MAX as usize);
    let mut starts = [0; WORD_COUNT + 1];
    let (mut i, mut n) = (0, 0);
    while i < text.len() {
        if text[i] == b'\n' {
            assert!(i > starts[n] as usize, "an empty line in the word list");
            n += 1;
            starts[n] = (i + 1) as u16;
        } else {
            assert!(text[i].is_ascii_lowercase(), "not a-z in the word list");
        }
        i += 1;
    }
    assert!(n == WORD_COUNT && starts[n] as usize == text.len());
    starts
};
/// The special character is one of these: accepted by nearly every site
/// that asks for one, and on the first screen of a phone's symbol keyboard.
pub const SPECIALS: &[u8] = b"!@#$%&*?";
/// The form offers 2 to 5 words; an AI agent may ask for up to 10.
pub const MIN_WORDS: u8 = 2;
pub const MAX_WORDS: u8 = 10;
pub const DEFAULT_WORDS: u8 = 3;

/// The longest word of the list.
const LONGEST_WORD: usize = 8;

/// What a generated password is made of.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PasswordStyle {
    /// Capitalised words, `MIN_WORDS..=MAX_WORDS`.
    pub words: u8,
    /// Three digits after the words.
    pub digits: bool,
    /// One special character at the end.
    pub special: bool,
}

impl Default for PasswordStyle {
    fn default() -> Self {
        Self {
            words: DEFAULT_WORDS,
            digits: true,
            special: true,
        }
    }
}

/// Word `i` of the list, `i` under `WORD_COUNT`.
fn word(i: usize) -> &'static str {
    &WORDS[STARTS[i] as usize..STARTS[i + 1] as usize - 1]
}

/// The whole list, for the health check's own set of it.
pub(crate) fn word_list() -> Vec<&'static str> {
    (0..WORD_COUNT).map(word).collect()
}

/// Draws under this are kept and the rest drawn again: the largest
/// multiple of `n` that is not over `u32::MAX`, so every remainder has
/// exactly `zone(n) / n` draws. (Where `n` divides 2^32, the words and the
/// special characters, no draw needs refusing; the last `n` are all the
/// same, because which draws make which password does not change.)
const fn zone(n: u32) -> u32 {
    u32::MAX - (u32::MAX % n)
}

/// A uniform integer in `0..n` (rejection sampling, so no bias). The draw
/// is part of the password: it is wiped when dropped.
fn below(rng: &mut impl CryptoRng, n: u32) -> Zeroizing<u32> {
    loop {
        let x = Zeroizing::new(rng.next_u32());
        if *x < zone(n) {
            return Zeroizing::new(*x % n);
        }
    }
}

/// A new password. THE CALLER WIPES IT: it is a plain `String`, because
/// that is what the apps' binding hands on. It is written once, into an
/// allocation that has room for the longest password of its style and so
/// never moves, and nothing else of it stays in memory.
pub fn generate_password(style: PasswordStyle, rng: &mut impl CryptoRng) -> Result<String> {
    if !(MIN_WORDS..=MAX_WORDS).contains(&style.words) {
        return Err(Error::Malformed);
    }
    let mut out = String::with_capacity(style.words as usize * LONGEST_WORD + 4);
    for _ in 0..style.words {
        // The list is a-z only (STARTS sees to it).
        let w = word(*below(rng, WORD_COUNT as u32) as usize);
        out.push(w.as_bytes()[0].to_ascii_uppercase() as char);
        out.push_str(&w[1..]);
    }
    if style.digits {
        let d = below(rng, 1000);
        for place in [100, 10, 1] {
            out.push((b'0' + (*d / place % 10) as u8) as char);
        }
    }
    if style.special {
        out.push(SPECIALS[*below(rng, SPECIALS.len() as u32) as usize] as char);
    }
    Ok(out)
}

/// Bits of strength of a password made this way (for the form's hint).
pub fn password_bits(style: PasswordStyle) -> u32 {
    let n = WORD_COUNT as f64;
    let mut bits = style.words as f64 * n.log2();
    if style.digits {
        bits += 1000f64.log2();
    }
    if style.special {
        bits += (SPECIALS.len() as f64).log2();
    }
    bits.floor() as u32
}

/// Guesses a second by a rented rig of a few gaming GPUs, against a leaked
/// password list stored carelessly (a fast hash like MD5 or SHA-1: about
/// 160 billion a second per RTX 4090 for MD5).
pub const CARELESS_GUESSES_PER_SEC: f64 = 1e12;
/// The same rig against a list stored properly (bcrypt, scrypt, Argon2:
/// tens of thousands a second per GPU).
pub const PROPER_GUESSES_PER_SEC: f64 = 1e5;

/// How long guessing takes, on average (half of every possible password),
/// for an attacker who knows exactly how Vulti makes them, words list and
/// all: the worst case.
pub struct CrackTimes {
    pub careless_secs: f64,
    pub proper_secs: f64,
}

pub fn crack_times(style: PasswordStyle) -> CrackTimes {
    let n = WORD_COUNT as f64;
    let mut space = n.powi(style.words as i32);
    if style.digits {
        space *= 1000.0;
    }
    if style.special {
        space *= SPECIALS.len() as f64;
    }
    let half = space / 2.0;
    CrackTimes {
        careless_secs: half / CARELESS_GUESSES_PER_SEC,
        proper_secs: half / PROPER_GUESSES_PER_SEC,
    }
}

/// A rough length of time, to two figures: "10 hours", "3 months",
/// "11,000 years", "4.8 million years". Rounded first, then given the unit
/// it rounded to: 59.6 seconds are "1 minute". What is under a second, or no
/// length of time at all (negative, NaN), is "under a second": the caller
/// shows it as strength, so a doubt never reads as strong. From 10^12 years
/// on, infinity included, it is "more than a trillion years"; just under,
/// "990 billion years" is the most it says.
pub fn human_duration(secs: f64) -> String {
    const MIN: f64 = 60.0;
    const HOUR: f64 = 3600.0;
    const DAY: f64 = 86_400.0;
    const YEAR: f64 = 365.25 * DAY;
    const MONTH: f64 = YEAR / 12.0;
    /// A unit, the next one, and how many of it are a whole next one.
    const UNITS: [(f64, f64, f64, &str); 5] = [
        (1.0, MIN, 60.0, "second"),
        (MIN, HOUR, 60.0, "minute"),
        (HOUR, DAY, 24.0, "hour"),
        (DAY, MONTH, 31.0, "day"),
        (MONTH, YEAR, 12.0, "month"),
    ];
    if secs.is_nan() || secs < 1.0 {
        return "under a second".into();
    }
    for (size, next, full, one) in UNITS {
        let n = (secs / size).round();
        if secs < next && n < full {
            let n = n as u64;
            return if n == 1 {
                format!("1 {one}")
            } else {
                format!("{n} {one}s")
            };
        }
    }
    let years = secs / YEAR;
    if years >= 1e12 {
        return "more than a trillion years".into();
    }
    // Two significant figures.
    let mag = 10f64.powi(years.log10().floor() as i32 - 1).max(1.0);
    let y = ((years / mag).round() * mag).min(990e9);
    for (size, name) in [(1e9, "billion"), (1e6, "million")] {
        if y >= size {
            let v = y / size;
            let v = if v < 10.0 {
                format!("{:.1}", v).trim_end_matches(".0").to_owned()
            } else {
                format!("{}", v.round())
            };
            return format!("{v} {name} years");
        }
    }
    let y = y as u64;
    if y == 1 {
        return "1 year".into();
    }
    let digits = y.to_string();
    let mut out = String::new();
    for (i, c) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(c);
    }
    format!("{out} years")
}

/// The form's strength line, the same on every app: the time to guess it
/// from a leaked list that the site stored properly.
pub fn strength_line(style: PasswordStyle) -> String {
    let d = human_duration(crack_times(style).proper_secs);
    let d = if d.starts_with("under") || d.starts_with("more than") {
        d
    } else {
        format!("about {d}")
    };
    format!("Takes {d} to guess.")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rng::OsRng;

    #[test]
    fn the_word_list_is_clean() {
        let list = word_list();
        let mut sorted = list.clone();
        sorted.sort_unstable();
        sorted.dedup();
        assert_eq!(sorted.len(), list.len(), "no word twice");
        assert_eq!(list.len(), 2048, "the whole BIP-39 list");
        assert_eq!(list, WORDS.lines().collect::<Vec<_>>());
        assert_eq!(list.first(), Some(&"abandon"));
        assert_eq!(list.last(), Some(&"zoo"));
        assert!(list
            .iter()
            .all(|w| (3..=8).contains(&w.len()) && w.bytes().all(|b| b.is_ascii_lowercase())));
    }

    /// Hands out these draws, then panics.
    struct Draws(std::vec::IntoIter<u32>);
    impl rand_core::TryRng for Draws {
        type Error = core::convert::Infallible;
        fn try_next_u32(&mut self) -> std::result::Result<u32, Self::Error> {
            Ok(self.0.next().expect("a draw too many"))
        }
        fn try_next_u64(&mut self) -> std::result::Result<u64, Self::Error> {
            unreachable!("draws are 32 bits")
        }
        fn try_fill_bytes(&mut self, _: &mut [u8]) -> std::result::Result<(), Self::Error> {
            unreachable!("draws are 32 bits")
        }
    }
    impl rand_core::TryCryptoRng for Draws {}

    /// No bias, for each choice made, by counting and not by sampling. The
    /// kept draws are `0..zone`. Those that give `r` are `r`, `r + n`, ...:
    /// `(zone - 1 - r) / n + 1` of them, which must be one number for all.
    #[test]
    fn every_choice_has_the_same_number_of_draws() {
        for n in [WORD_COUNT as u32, 1000, SPECIALS.len() as u32] {
            let z = zone(n);
            for r in 0..n {
                assert_eq!((z - 1 - r) / n + 1, z / n, "{r} of {n}");
            }
            assert_eq!(z % n, 0);
            // The refused are the few at the top: at most n in 2^32.
            assert!(u32::MAX - z < n);
            // `below` refuses from the zone on and keeps the draw before it.
            let mut draws = Draws(vec![z, u32::MAX, z - 1].into_iter());
            assert_eq!(*below(&mut draws, n), n - 1);
        }
    }

    /// Which draws make which password: words, digits, special character,
    /// one draw each. This does not change.
    #[test]
    fn the_same_draws_make_the_same_password() {
        let mut draws = Draws(vec![2049, u32::MAX, 0, 2047, 1007, 9].into_iter());
        assert_eq!(
            generate_password(PasswordStyle::default(), &mut draws).unwrap(),
            "AbilityAbandonZoo007@"
        );
        assert_eq!(draws.0.len(), 0);
    }

    #[test]
    fn default_shape() {
        let mut seen = std::collections::HashSet::new();
        for _ in 0..200 {
            let p = generate_password(PasswordStyle::default(), &mut OsRng).unwrap();
            seen.insert(p.clone());
            let b = p.as_bytes();
            assert!(SPECIALS.contains(b.last().unwrap()), "{p}");
            assert!(
                b[b.len() - 4..b.len() - 1].iter().all(u8::is_ascii_digit),
                "{p}"
            );
            let letters = &p[..p.len() - 4];
            assert!(letters.bytes().all(|c| c.is_ascii_alphabetic()), "{p}");
            assert_eq!(
                letters.bytes().filter(u8::is_ascii_uppercase).count(),
                3,
                "{p}"
            );
            assert!(letters.as_bytes()[0].is_ascii_uppercase());
            assert!(p.len() >= 3 * 3 + 4);
        }
        assert!(seen.len() > 190, "passwords differ");
    }

    #[test]
    fn options() {
        let p = generate_password(
            PasswordStyle {
                words: 2,
                digits: false,
                special: false,
            },
            &mut OsRng,
        )
        .unwrap();
        assert!(p.bytes().all(|c| c.is_ascii_alphabetic()), "{p}");
        assert_eq!(p.bytes().filter(u8::is_ascii_uppercase).count(), 2);
        let p = generate_password(
            PasswordStyle {
                words: 3,
                digits: true,
                special: false,
            },
            &mut OsRng,
        )
        .unwrap();
        assert!(
            p.as_bytes()[p.len() - 3..].iter().all(u8::is_ascii_digit)
                && p.bytes().all(|c| c.is_ascii_alphanumeric())
        );
        assert!(generate_password(
            PasswordStyle {
                words: 1,
                digits: true,
                special: true
            },
            &mut OsRng
        )
        .is_err());
        assert!(generate_password(
            PasswordStyle {
                words: 11,
                digits: true,
                special: true
            },
            &mut OsRng
        )
        .is_err());
        // As many as an agent may ask for (the `length` of its tools).
        for words in MIN_WORDS..=10 {
            let style = PasswordStyle {
                words,
                digits: false,
                special: false,
            };
            let p = generate_password(style, &mut OsRng).unwrap();
            assert_eq!(
                p.bytes().filter(u8::is_ascii_uppercase).count(),
                words as usize
            );
        }
        assert_eq!(password_bits(PasswordStyle::default()), 45);
        assert_eq!(
            password_bits(PasswordStyle {
                words: 4,
                digits: false,
                special: false
            }),
            44
        );
    }

    #[test]
    fn crack_time_wording() {
        assert_eq!(human_duration(0.2), "under a second");
        assert_eq!(human_duration(1.0), "1 second");
        assert_eq!(human_duration(90.0), "2 minutes");
        assert_eq!(human_duration(36_000.0), "10 hours");
        assert_eq!(human_duration(86_400.0 * 45.0), "1 month");
        assert_eq!(human_duration(86_400.0 * 400.0), "1 year");
        assert_eq!(human_duration(86_400.0 * 365.25 * 11_437.0), "11,000 years");
        assert_eq!(
            human_duration(86_400.0 * 365.25 * 4_790_000.0),
            "4.8 million years"
        );
        assert_eq!(human_duration(86_400.0 * 365.25 * 23e9), "23 billion years");
        assert_eq!(human_duration(1e30), "more than a trillion years");
    }

    /// The unit is chosen after rounding, so no unit shows a full one of
    /// the next, and what is not a length of time never looks long.
    #[test]
    fn crack_time_rounds_before_it_picks_the_unit() {
        const DAY: f64 = 86_400.0;
        const YEAR: f64 = 365.25 * DAY;
        for (secs, want) in [
            (59.4, "59 seconds"),
            (59.6, "1 minute"),
            (3_569.0, "59 minutes"),
            (3_590.0, "1 hour"),
            (23.4 * 3600.0, "23 hours"),
            (23.6 * 3600.0, "1 day"),
            (30.43 * DAY, "30 days"),
            (30.44 * DAY, "1 month"),
            (YEAR * 11.4 / 12.0, "11 months"),
            (YEAR * 11.6 / 12.0, "1 year"),
            (YEAR * 994.0, "990 years"),
            (YEAR * 999.6, "1,000 years"),
            (YEAR * 994_000.0, "990,000 years"),
            (YEAR * 996_000.0, "1 million years"),
            (YEAR * 996e6, "1 billion years"),
            (YEAR * 994e9, "990 billion years"),
            // Never more than it is, and never "1000 billion".
            (YEAR * 996e9, "990 billion years"),
            (YEAR * 1.0001e12, "more than a trillion years"),
            (f64::INFINITY, "more than a trillion years"),
            (f64::NAN, "under a second"),
            (f64::NEG_INFINITY, "under a second"),
            (-5.0, "under a second"),
        ] {
            assert_eq!(human_duration(secs), want, "{secs} seconds");
        }
    }

    /// Every line the form can show.
    #[test]
    fn strength_lines_of_the_form() {
        let mut lines = Vec::new();
        for words in 2..=5 {
            for (digits, special) in [(false, false), (false, true), (true, false), (true, true)] {
                lines.push(strength_line(PasswordStyle {
                    words,
                    digits,
                    special,
                }));
            }
        }
        let want = [
            "21 seconds",
            "3 minutes",
            "6 hours",
            "2 days",
            "12 hours",
            "4 days",
            "1 year",
            "11 years",
            "3 years",
            "22 years",
            "2,800 years",
            "22,000 years",
            "5,700 years",
            "46,000 years",
            "5.7 million years",
            "46 million years",
        ];
        assert_eq!(lines, want.map(|d| format!("Takes about {d} to guess.")));
    }

    #[test]
    fn strength_of_the_default() {
        let t = crack_times(PasswordStyle::default());
        assert_eq!(human_duration(t.careless_secs), "34 seconds");
        assert_eq!(human_duration(t.proper_secs), "11 years");
        assert_eq!(
            strength_line(PasswordStyle::default()),
            "Takes about 11 years to guess."
        );
    }
}
