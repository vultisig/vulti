//! Generated passwords: a few words from the BIP-39 English list (the one
//! Bitcoin wallets use for seed phrases), each capitalised, then three digits
//! and one special character, e.g. `BridgeOrbitTigerCanvas482!`. Easy to read
//! out and type on a phone, long enough to be strong.
//!
//! The list (`words/bip39-english.txt`) is the one in the bitcoin/bips
//! repository, unchanged: 2048 common words of 3 to 8 letters, each unique
//! in its first four letters. SHA-256
//! `2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda`.
//!
//! Strength with the defaults (4 words, 3 digits, 1 of 8 special
//! characters): 4·11 + 10 + 3 = about 56 bits. Each word adds 11 bits. Sites that refuse special characters or digits can leave them out;
//! add a word to make up for it.

use crate::error::{Error, Result};
use rand_core::CryptoRngCore;

const WORDS: &str = include_str!("words/bip39-english.txt");
/// The special character is one of these: accepted by nearly every site
/// that asks for one, and on the first screen of a phone's symbol keyboard.
pub const SPECIALS: &[u8] = b"!@#$%&*?";
pub const MIN_WORDS: u8 = 3;
pub const MAX_WORDS: u8 = 8;
pub const DEFAULT_WORDS: u8 = 4;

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
        Self { words: DEFAULT_WORDS, digits: true, special: true }
    }
}

fn word_list() -> Vec<&'static str> {
    WORDS.lines().filter(|w| !w.is_empty()).collect()
}

/// A uniform integer in `0..n` (rejection sampling, so no bias).
fn below(rng: &mut impl CryptoRngCore, n: u32) -> u32 {
    let zone = u32::MAX - (u32::MAX % n);
    loop {
        let x = rng.next_u32();
        if x < zone {
            return x % n;
        }
    }
}

pub fn generate_password(style: PasswordStyle, rng: &mut impl CryptoRngCore) -> Result<String> {
    if !(MIN_WORDS..=MAX_WORDS).contains(&style.words) {
        return Err(Error::Malformed);
    }
    let list = word_list();
    let mut out = String::new();
    for _ in 0..style.words {
        let w = list[below(rng, list.len() as u32) as usize];
        let mut chars = w.chars();
        if let Some(first) = chars.next() {
            out.extend(first.to_uppercase());
            out.push_str(chars.as_str());
        }
    }
    if style.digits {
        out.push_str(&format!("{:03}", below(rng, 1000)));
    }
    if style.special {
        out.push(SPECIALS[below(rng, SPECIALS.len() as u32) as usize] as char);
    }
    Ok(out)
}

/// Bits of strength of a password made this way (for the form's hint).
pub fn password_bits(style: PasswordStyle) -> u32 {
    let n = word_list().len() as f64;
    let mut bits = style.words as f64 * n.log2();
    if style.digits {
        bits += 1000f64.log2();
    }
    if style.special {
        bits += (SPECIALS.len() as f64).log2();
    }
    bits.floor() as u32
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand_core::OsRng;

    #[test]
    fn the_word_list_is_clean() {
        let list = word_list();
        let mut sorted = list.clone();
        sorted.sort_unstable();
        sorted.dedup();
        assert_eq!(sorted.len(), list.len(), "no word twice");
        assert_eq!(list.len(), 2048, "the whole BIP-39 list");
        assert_eq!(list.first(), Some(&"abandon"));
        assert_eq!(list.last(), Some(&"zoo"));
        assert!(list.iter().all(|w| (3..=8).contains(&w.len()) && w.bytes().all(|b| b.is_ascii_lowercase())));
    }

    #[test]
    fn default_shape() {
        for _ in 0..200 {
            let p = generate_password(PasswordStyle::default(), &mut OsRng).unwrap();
            let b = p.as_bytes();
            assert!(SPECIALS.contains(b.last().unwrap()), "{p}");
            assert!(b[b.len() - 4..b.len() - 1].iter().all(u8::is_ascii_digit), "{p}");
            let letters = &p[..p.len() - 4];
            assert!(letters.bytes().all(|c| c.is_ascii_alphabetic()), "{p}");
            assert_eq!(letters.bytes().filter(u8::is_ascii_uppercase).count(), 4, "{p}");
            assert!(letters.as_bytes()[0].is_ascii_uppercase());
            assert!(p.len() >= 4 * 3 + 4);
        }
    }

    #[test]
    fn options() {
        let p = generate_password(PasswordStyle { words: 5, digits: false, special: false }, &mut OsRng).unwrap();
        assert!(p.bytes().all(|c| c.is_ascii_alphabetic()), "{p}");
        assert_eq!(p.bytes().filter(u8::is_ascii_uppercase).count(), 5);
        let p = generate_password(PasswordStyle { words: 3, digits: true, special: false }, &mut OsRng).unwrap();
        assert!(p.as_bytes()[p.len() - 3..].iter().all(u8::is_ascii_digit) && p.bytes().all(|c| c.is_ascii_alphanumeric()));
        assert!(generate_password(PasswordStyle { words: 2, digits: true, special: true }, &mut OsRng).is_err());
        assert!(generate_password(PasswordStyle { words: 9, digits: true, special: true }, &mut OsRng).is_err());
        assert_eq!(password_bits(PasswordStyle::default()), 56);
        assert_eq!(password_bits(PasswordStyle { words: 5, digits: false, special: false }), 55);
    }

    #[test]
    fn passwords_differ() {
        let a = generate_password(PasswordStyle::default(), &mut OsRng).unwrap();
        let b = generate_password(PasswordStyle::default(), &mut OsRng).unwrap();
        assert_ne!(a, b);
    }
}
