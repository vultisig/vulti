//! TOTP (RFC 6238) one-time codes, carried as a field on a vault entry.
//!
//! A [`Totp`] holds the shared secret and its parameters. [`Totp::code_at`]
//! produces the current code and how many seconds remain in its step, so the
//! apps can show a live code with a countdown. Secrets are read from an
//! `otpauth://totp/...` URI (a scanned QR) with [`parse_otpauth`], or entered
//! by hand as a base32 "setup key".
//!
//! Because a `Totp` lives inside an [`crate::vault::Entry`], it is sealed,
//! synced and merged like any other entry field — no extra storage path.
//!
//! What this module makes of a secret on the way (the decoded key, its text,
//! the hash's output) is wiped before its memory is given back. What it hands
//! out is the caller's to wipe: a [`Totp`] with [`Zeroize`], a code with
//! `String::zeroize`. The hash crates' own state on the stack is not wiped
//! (sha1 and sha2 0.10 cannot).

use crate::error::{Error, Result};
use hmac::digest::KeyInit;
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha1::Sha1;
use sha2::{Sha256, Sha512};
use zeroize::{Zeroize, Zeroizing};

const DEFAULT_DIGITS: u8 = 6;
const DEFAULT_PERIOD: u32 = 30;

/// The HMAC hash a TOTP uses. SHA-1 is near-universal and the default when a
/// QR does not say. A stored code that names another does not read: it is
/// never taken for SHA-1.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum Algorithm {
    #[default]
    Sha1,
    Sha256,
    Sha512,
}

/// A time-based one-time-code generator: the shared secret plus its
/// parameters. The default `digits` (6) and `period` (30) fit almost every
/// site; the rest come from the QR.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Totp {
    /// The shared secret, base32 (RFC 4648): upper case, unpadded and with no
    /// white space, however the QR / setup key had it. Codes stored by earlier
    /// versions keep the text they were entered with; reading tolerates it, and
    /// does not rewrite it, so devices of both versions hold the same entry.
    pub secret: String,
    /// Who the code is for, e.g. "Northbank". May be empty.
    pub issuer: String,
    /// The specific account, e.g. an email or username. May be empty.
    pub account: String,
    /// Digits in the code, 6 to 8. 6 is near-universal. Nothing new is made
    /// with another number; one already stored counts as the nearest of
    /// these, as it always has ([`Totp::code_at`]).
    pub digits: u8,
    /// Seconds per step. 30 is near-universal, and what a stored 0 counts as.
    pub period: u32,
    #[serde(default)]
    pub algorithm: Algorithm,
    /// 0: `secret` is the whole secret. 1 to 255: `secret` is only this
    /// device's piece of it (the device's roster id), and a code needs a
    /// second device's piece too (`join`). Quick stores hold pieces.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub piece: u8,
    /// The user's choice to have this code on one device alone, as before:
    /// it is then never split, and fills like a password.
    #[serde(default, skip_serializing_if = "is_false")]
    pub alone: bool,
    /// Not a time-based code: the secret is the value itself, as text (a
    /// card's CVV, `Totp::fixed_value`). Split and joined like any code, so
    /// it too needs two devices; `code_at` gives it unchanged.
    #[serde(default, skip_serializing_if = "is_false")]
    pub fixed: bool,
}

/// Everything but the secret (or the piece of it): a `Totp` may end up in a
/// log or a test's output.
impl std::fmt::Debug for Totp {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Totp")
            .field("secret", &format_args!("[hidden]"))
            .field("issuer", &self.issuer)
            .field("account", &self.account)
            .field("digits", &self.digits)
            .field("period", &self.period)
            .field("algorithm", &self.algorithm)
            .field("piece", &self.piece)
            .field("alone", &self.alone)
            .field("fixed", &self.fixed)
            .finish()
    }
}

/// Wipes the secret, and the names with it. Not done on drop: a `Totp` is
/// taken apart by those who hold it, which a type with a `Drop` does not allow.
impl Zeroize for Totp {
    fn zeroize(&mut self) {
        self.secret.zeroize();
        self.issuer.zeroize();
        self.account.zeroize();
    }
}

fn is_zero(n: &u8) -> bool {
    *n == 0
}

fn is_false(b: &bool) -> bool {
    !*b
}

impl Totp {
    /// Stands for "this shared login has a one-time code; its owner has it"
    /// on a member's device (SPEC.md 6.11): no secret, so it can never make
    /// a code (`code_at` says whose it is), and kept on one device so a quick store
    /// holds it as it is.
    pub fn owner_marker() -> Self {
        Self {
            secret: String::new(),
            issuer: String::new(),
            account: String::new(),
            digits: 6,
            period: 30,
            algorithm: Algorithm::default(),
            piece: 0,
            alone: true,
            fixed: false,
        }
    }

    /// A fixed value split like a code (a card's CVV): `code_at` gives
    /// `value` back. None for an empty value.
    pub fn fixed_value(value: &str) -> Option<Self> {
        let v = value.trim();
        if v.is_empty() {
            return None;
        }
        Some(Self {
            secret: encode_secret(v.as_bytes()),
            issuer: String::new(),
            account: String::new(),
            // Unused for a fixed value; 6 keeps it inside every check on digits.
            digits: 6,
            period: 30,
            algorithm: Algorithm::default(),
            piece: 0,
            alone: false,
            fixed: true,
        })
    }

    /// Whether this is [`Totp::owner_marker`].
    pub fn is_owner_marker(&self) -> bool {
        self.secret.is_empty() && self.piece == 0
    }

    /// Build from a base32 setup key typed by hand, with the usual defaults.
    /// Validates that the secret decodes.
    pub fn from_secret(secret: &str, issuer: &str, account: &str) -> Result<Self> {
        Ok(Self {
            secret: canonical_secret(secret, true)?,
            issuer: issuer.trim().to_string(),
            account: account.trim().to_string(),
            digits: DEFAULT_DIGITS,
            period: DEFAULT_PERIOD,
            algorithm: Algorithm::default(),
            piece: 0,
            alone: false,
            fixed: false,
        })
    }

    /// The code for the step containing `unix_seconds`, zero-padded to
    /// `digits`, and the whole seconds left before it rolls over (1..=period).
    /// [`Error::CodeNeedsTwoDevices`] for a piece, [`Error::CodeWithOwner`] for
    /// [`Totp::owner_marker`], [`Error::BadOtpauth`] for a secret that is damaged.
    pub fn code_at(&self, unix_seconds: u64) -> Result<(String, u32)> {
        let period = if self.period == 0 {
            DEFAULT_PERIOD
        } else {
            self.period
        } as u64;
        let digits = (self.digits.clamp(6, 8)) as u32;
        if self.piece != 0 {
            return Err(Error::CodeNeedsTwoDevices);
        }
        if self.is_owner_marker() {
            return Err(Error::CodeWithOwner);
        }
        let mut key = decode_secret(&self.secret)?;
        if self.fixed {
            // The value itself; it does not roll over (0 seconds left).
            return match String::from_utf8(std::mem::take(&mut *key)) {
                Ok(v) => Ok((v, 0)),
                Err(e) => {
                    e.into_bytes().zeroize();
                    Err(Error::BadOtpauth)
                }
            };
        }

        let counter = unix_seconds / period;
        let msg = counter.to_be_bytes();
        let mac = match self.algorithm {
            Algorithm::Sha1 => hmac::<Hmac<Sha1>>(&key, &[&msg]),
            Algorithm::Sha256 => hmac::<Hmac<Sha256>>(&key, &[&msg]),
            Algorithm::Sha512 => hmac::<Hmac<Sha512>>(&key, &[&msg]),
        };

        let code = truncate(&mac, digits);
        let remaining = (period - (unix_seconds % period)) as u32;
        Ok((code, remaining))
    }
}

impl Totp {
    /// Device [x]'s piece of this code's secret (docs/SPEC.md 6.23): a
    /// degree-one Shamir share over GF(2^8), byte by byte, with coefficients
    /// derived from [key] (the vault's code-piece key) and the secret, so
    /// every unlocked device makes the same pieces. Any two pieces give the
    /// secret back; one alone says how long it is and, as no coefficient is
    /// zero, one value of 256 that each byte is not: a tenth of a bit of a
    /// 160-bit secret.
    pub fn piece_for(&self, x: u8, key: &[u8; 32]) -> Result<Totp> {
        if x == 0 || self.piece != 0 {
            return Err(Error::BadOtpauth);
        }
        let secret = decode_secret(&self.secret)?;
        let coeffs = coefficients(key, &secret);
        let piece: Zeroizing<Vec<u8>> = Zeroizing::new(
            secret
                .iter()
                .zip(coeffs.iter())
                .map(|(s, a)| s ^ gf_mul(*a, x))
                .collect(),
        );
        Ok(self.with_secret(encode_secret(&piece), x))
    }

    /// The whole secret from two devices' pieces of the same code.
    pub fn join(a: &Totp, b: &Totp) -> Result<Totp> {
        let (x1, x2) = (a.piece, b.piece);
        if x1 == 0
            || x2 == 0
            || x1 == x2
            || a.digits != b.digits
            || a.period != b.period
            || a.algorithm != b.algorithm
            || a.fixed != b.fixed
        {
            return Err(Error::BadOtpauth);
        }
        let (y1, y2) = (decode_secret(&a.secret)?, decode_secret(&b.secret)?);
        if y1.len() != y2.len() {
            return Err(Error::BadOtpauth);
        }
        // f(0) = (y1*x2 + y2*x1) / (x1 + x2), with + = xor.
        let inv = gf_inv(x1 ^ x2);
        let secret: Zeroizing<Vec<u8>> = Zeroizing::new(
            y1.iter()
                .zip(y2.iter())
                .map(|(p, q)| gf_mul(gf_mul(*p, x2) ^ gf_mul(*q, x1), inv))
                .collect(),
        );
        Ok(a.with_secret(encode_secret(&secret), 0))
    }

    /// This code with another secret. Field by field: `..self.clone()` would
    /// make a copy of the old secret only to drop it.
    fn with_secret(&self, secret: String, piece: u8) -> Totp {
        Totp {
            secret,
            issuer: self.issuer.clone(),
            account: self.account.clone(),
            digits: self.digits,
            period: self.period,
            algorithm: self.algorithm,
            piece,
            alone: self.alone,
            fixed: self.fixed,
        }
    }
}

const LETTERS: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

/// Base32, unpadded. Not the base32 crate's: that one outgrows its buffer, and
/// the block it leaves behind holds most of the secret.
fn encode_secret(bytes: &[u8]) -> String {
    let mut out = String::with_capacity((bytes.len() * 8).div_ceil(5));
    let (mut bits, mut held) = (0u32, 0);
    for b in bytes {
        bits = (bits << 8) | u32::from(*b);
        held += 8;
        while held >= 5 {
            held -= 5;
            out.push(LETTERS[(bits >> held) as usize & 31] as char);
        }
        bits &= (1 << held) - 1;
    }
    if held > 0 {
        out.push(LETTERS[(bits << (5 - held)) as usize & 31] as char);
    }
    out
}

fn hmac<M: Mac + KeyInit>(key: &[u8], message: &[&[u8]]) -> Zeroizing<Vec<u8>> {
    let mut m = <M as Mac>::new_from_slice(key).expect("HMAC takes any key length");
    for part in message {
        m.update(part);
    }
    let mut out = m.finalize().into_bytes();
    let mac = Zeroizing::new(out.to_vec());
    out.as_mut_slice().zeroize();
    mac
}

/// One nonzero coefficient per secret byte (a zero one would leave that
/// byte in the clear in every piece).
fn coefficients(key: &[u8; 32], secret: &[u8]) -> Zeroizing<Vec<u8>> {
    let mut out = Zeroizing::new(Vec::with_capacity(secret.len()));
    let mut block = 0u32;
    while out.len() < secret.len() {
        let message: [&[u8]; 3] = [b"vulti/code-piece/v1", &block.to_be_bytes(), secret];
        for b in hmac::<Hmac<Sha256>>(key, &message).iter() {
            if *b != 0 && out.len() < secret.len() {
                out.push(*b);
            }
        }
        block += 1;
    }
    out
}

/// GF(2^8) multiplication, AES polynomial, constant time.
fn gf_mul(mut a: u8, mut b: u8) -> u8 {
    let mut p = 0u8;
    for _ in 0..8 {
        p ^= a & 0u8.wrapping_sub(b & 1);
        let hi = 0u8.wrapping_sub(a >> 7);
        a = (a << 1) ^ (0x1b & hi);
        b >>= 1;
    }
    p
}

/// a^254 = a^-1 for a != 0.
fn gf_inv(a: u8) -> u8 {
    let mut r = 1u8;
    let mut base = a;
    let mut e = 254u8;
    while e > 0 {
        if e & 1 == 1 {
            r = gf_mul(r, base);
        }
        base = gf_mul(base, base);
        e >>= 1;
    }
    r
}

/// RFC 4226 dynamic truncation.
fn truncate(mac: &[u8], digits: u32) -> String {
    let offset = (mac[mac.len() - 1] & 0x0f) as usize;
    let bin = (u32::from(mac[offset] & 0x7f) << 24)
        | (u32::from(mac[offset + 1]) << 16)
        | (u32::from(mac[offset + 2]) << 8)
        | u32::from(mac[offset + 3]);
    let modulo = 10u32.pow(digits);
    format!("{:0width$}", bin % modulo, width = digits as usize)
}

/// A setup key as it comes in, in the one form a new code is stored in: upper
/// case, with no white space, dashes or padding.
///
/// Some sites make keys of a length base32 does not have, or with bits left
/// over in the last letter. They are taken as Google Authenticator takes them,
/// so that both show the same codes: what makes no whole byte at the end is
/// dropped. That leaves a key cut short or mistyped to be found out by its
/// first code, which the site refuses. No other app has a least length for
/// every key, so the least here is one byte.
///
/// `typed`: 1 is I and 0 is O, as in Google Authenticator for a key typed by
/// hand; base32 has neither digit. Not in a link, there or here.
fn canonical_secret(entered: &str, typed: bool) -> Result<String> {
    let cleaned = letters(entered).filter(|c| *c != '-').map(|c| match c {
        '1' if typed => 'I',
        '0' if typed => 'O',
        c => c,
    });
    Ok(encode_secret(&decode_letters(cleaned, entered.len())?))
}

/// The letters of a base32 secret, tolerating whitespace, lowercase and padding,
/// as people paste setup keys by hand.
fn letters(secret: &str) -> impl Iterator<Item = char> + '_ {
    secret
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '=')
        .map(|c| c.to_ascii_uppercase())
}

/// Decode a secret as stored, by this version or an earlier one: letters or
/// bits that make no whole byte at the end are dropped.
fn decode_secret(secret: &str) -> Result<Zeroizing<Vec<u8>>> {
    decode_letters(letters(secret), secret.len())
}

/// The bytes of at most `most` letters.
fn decode_letters(letters: impl Iterator<Item = char>, most: usize) -> Result<Zeroizing<Vec<u8>>> {
    // Room for all of it, so that it never moves and leaves a copy behind.
    let mut key = Zeroizing::new(Vec::with_capacity(most * 5 / 8));
    let (mut bits, mut held) = (0u32, 0);
    for c in letters {
        let value = match c {
            'A'..='Z' => c as u32 - 'A' as u32,
            '2'..='7' => c as u32 - '2' as u32 + 26,
            _ => return Err(Error::BadOtpauth),
        };
        bits = (bits << 5) | value;
        held += 5;
        if held >= 8 {
            held -= 8;
            key.push((bits >> held) as u8);
            bits &= (1 << held) - 1;
        }
    }
    if key.is_empty() {
        return Err(Error::BadOtpauth);
    }
    Ok(key)
}

/// Parse an `otpauth://totp/LABEL?secret=..&issuer=..&digits=..&period=..&algorithm=..`
/// URI, as scanned from a QR. The LABEL is `Issuer:Account` or just `Account`,
/// and its first colon parts them, written as `:` or `%3A`: the Key URI format
/// allows either, and a colon in neither name. White space around the two is
/// passed over, as the format has it for the account. An explicit `issuer=`
/// parameter wins over the label's issuer, and is taken exactly as it is. So
/// the links the CSV export writes read back with the names they had. HOTP URIs and
/// anything without a valid secret are rejected, and so is a link that asks for
/// a code Vulti does not make ([`Error::CodeNotSupported`]): with another
/// algorithm, length or period in its place every code would be wrong, and
/// nothing would say so. A parameter that is missing or empty is the usual one;
/// a link that gives its secret, or what the code depends on, twice is rejected.
pub fn parse_otpauth(uri: &str) -> Result<Totp> {
    // A link's scheme and host may be in either case (RFC 3986, 3.1 and 3.2.2),
    // and QR codes hold capitals in less space.
    const START: &str = "otpauth://totp/";
    let rest = uri
        .get(..START.len())
        .filter(|start| start.eq_ignore_ascii_case(START))
        .map(|_| &uri[START.len()..])
        .ok_or(Error::BadOtpauth)?;
    let (label, query) = rest.split_once('?').unwrap_or((rest, ""));

    let label = percent_decode(label);
    let (label_issuer, account) = match label.split_once(':') {
        Some((issuer, account)) => (issuer.trim().to_string(), account.trim().to_string()),
        None => (String::new(), label.trim().to_string()),
    };

    let mut secret = Zeroizing::new(String::new());
    let mut issuer = String::new();
    let mut digits = DEFAULT_DIGITS;
    let mut period = DEFAULT_PERIOD;
    let mut algorithm = Algorithm::default();
    let mut given: Vec<String> = Vec::new();

    for pair in query.split('&').filter(|s| !s.is_empty()) {
        let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
        let value = percent_decode(value);
        let key = key.to_ascii_lowercase();
        // Which of two keys is meant? Another app may take the other one.
        if matches!(key.as_str(), "secret" | "digits" | "period" | "algorithm") {
            if given.contains(&key) {
                return Err(Error::BadOtpauth);
            }
            given.push(key.clone());
        }
        match key.as_str() {
            "secret" => secret = value,
            "issuer" => issuer = value.to_string(),
            "digits" => digits = number(&value, DEFAULT_DIGITS)?,
            "period" => period = number(&value, DEFAULT_PERIOD)?,
            "algorithm" => {
                algorithm = match value.to_ascii_uppercase().replace('-', "").as_str() {
                    "" | "SHA1" => Algorithm::Sha1,
                    "SHA256" => Algorithm::Sha256,
                    "SHA512" => Algorithm::Sha512,
                    _ => return Err(Error::CodeNotSupported),
                }
            }
            // `encoder=steam` (KeePassXC and others) is the letters Steam
            // shows: the digits made here would be wrong.
            "encoder" if !value.trim().is_empty() => return Err(Error::CodeNotSupported),
            _ => {}
        }
    }

    if !(6..=8).contains(&digits) || period == 0 {
        return Err(Error::CodeNotSupported);
    }

    Ok(Totp {
        secret: canonical_secret(&secret, false)?,
        issuer: if issuer.is_empty() {
            label_issuer
        } else {
            issuer
        },
        account,
        digits,
        period,
        algorithm,
        piece: 0,
        alone: false,
        fixed: false,
    })
}

/// A link's number; `usual` when it is given empty.
fn number<T: std::str::FromStr>(value: &str, usual: T) -> Result<T> {
    if value.is_empty() {
        return Ok(usual);
    }
    value.parse().map_err(|_| Error::CodeNotSupported)
}

/// Minimal percent-decoding for otpauth labels and parameters (`%XX`). Leaves
/// anything that is not a valid escape untouched.
fn percent_decode(s: &str) -> Zeroizing<String> {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((h << 4) | l);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    Zeroizing::new(String::from_utf8(out).unwrap_or_else(|e| {
        let mut out = e.into_bytes();
        let text = String::from_utf8_lossy(&out).into_owned();
        out.zeroize();
        text
    }))
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // RFC 6238 appendix B test secret: ASCII "12345678901234567890" in base32.
    const RFC_SECRET: &str = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    fn code(secret: &str, algo: Algorithm, t: u64) -> String {
        Totp {
            secret: secret.into(),
            issuer: String::new(),
            account: String::new(),
            digits: 8,
            period: 30,
            algorithm: algo,
            piece: 0,
            alone: false,
            fixed: false,
        }
        .code_at(t)
        .unwrap()
        .0
    }

    #[test]
    fn rfc6238_sha1_vectors() {
        // 8-digit codes from RFC 6238 appendix B (SHA-1 column).
        assert_eq!(code(RFC_SECRET, Algorithm::Sha1, 59), "94287082");
        assert_eq!(code(RFC_SECRET, Algorithm::Sha1, 1111111109), "07081804");
        assert_eq!(code(RFC_SECRET, Algorithm::Sha1, 1111111111), "14050471");
        assert_eq!(code(RFC_SECRET, Algorithm::Sha1, 1234567890), "89005924");
        assert_eq!(code(RFC_SECRET, Algorithm::Sha1, 2000000000), "69279037");
        assert_eq!(code(RFC_SECRET, Algorithm::Sha1, 20000000000), "65353130");
    }

    #[test]
    fn rfc6238_sha256_and_sha512_vectors() {
        // RFC 6238 appendix B: the SHA-256 seed is 32 bytes, the SHA-512 seed 64.
        const S256: &str = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA";
        const S512: &str = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNA";
        assert_eq!(code(S256, Algorithm::Sha256, 59), "46119246");
        assert_eq!(code(S256, Algorithm::Sha256, 1111111109), "68084774");
        assert_eq!(code(S256, Algorithm::Sha256, 20000000000), "77737706");
        assert_eq!(code(S512, Algorithm::Sha512, 59), "90693936");
        assert_eq!(code(S512, Algorithm::Sha512, 1111111109), "25091201");
        assert_eq!(code(S512, Algorithm::Sha512, 20000000000), "47863826");
    }

    #[test]
    fn code_is_stable_across_a_step_and_rolls_at_the_boundary() {
        let totp = Totp::from_secret(RFC_SECRET, "", "").unwrap();
        // 30-second steps: at t=0 a full step remains; at t=29, one second.
        assert_eq!(totp.code_at(0).unwrap().1, 30);
        assert_eq!(totp.code_at(29).unwrap().1, 1);
        assert_eq!(totp.code_at(30).unwrap().1, 30);
        assert_eq!(totp.code_at(0).unwrap().0, totp.code_at(29).unwrap().0);
        assert_ne!(totp.code_at(29).unwrap().0, totp.code_at(30).unwrap().0);
        // 6 digits by default.
        assert_eq!(totp.code_at(0).unwrap().0.len(), 6);
    }

    #[test]
    fn parse_full_otpauth_uri() {
        let totp = parse_otpauth(
            "otpauth://totp/Northbank:jo%40example.com?secret=GEZDGNBVGY3TQOJQ&issuer=Northbank&digits=6&period=30&algorithm=SHA1",
        )
        .unwrap();
        assert_eq!(totp.secret, "GEZDGNBVGY3TQOJQ");
        assert_eq!(totp.issuer, "Northbank");
        assert_eq!(totp.account, "jo@example.com");
        assert_eq!(totp.digits, 6);
        assert_eq!(totp.period, 30);
        assert_eq!(totp.algorithm, Algorithm::Sha1);
    }

    #[test]
    fn issuer_falls_back_to_the_label() {
        let totp = parse_otpauth("otpauth://totp/GitHub:octocat?secret=GEZDGNBVGY3TQOJQ").unwrap();
        assert_eq!(totp.issuer, "GitHub");
        assert_eq!(totp.account, "octocat");
    }

    #[test]
    fn hand_typed_setup_key_is_tolerant() {
        // Lowercase, spaces and padding all accepted.
        let totp = Totp::from_secret("gezd gnbv gy3t qojq", "Bank", "me").unwrap();
        assert!(totp.code_at(59).is_ok());
    }

    #[test]
    fn bad_input_is_rejected() {
        assert!(parse_otpauth("otpauth://hotp/x?secret=GEZDGNBVGY3TQOJQ").is_err());
        assert!(parse_otpauth("https://example.com").is_err());
        assert!(parse_otpauth("otpauth://totp/x").is_err()); // no secret
        assert!(parse_otpauth("otpauth://totp/x?secret=10").is_err()); // "1","0" not base32
        assert!(Totp::from_secret("", "", "").is_err());
    }

    #[test]
    fn any_two_pieces_give_the_code_and_one_gives_none() {
        let whole = Totp::from_secret("JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", "Shop", "bob").unwrap();
        let key = [7u8; 32];
        let pieces: Vec<Totp> = (1..=3).map(|x| whole.piece_for(x, &key).unwrap()).collect();
        let want = whole.code_at(59).unwrap();
        for a in 0..3 {
            assert!(matches!(
                pieces[a].code_at(59),
                Err(Error::CodeNeedsTwoDevices)
            ));
            assert_ne!(
                decode_secret(&pieces[a].secret).unwrap(),
                decode_secret(&whole.secret).unwrap()
            );
            for b in 0..3 {
                if a == b {
                    assert!(
                        Totp::join(&pieces[a], &pieces[b]).is_err(),
                        "one device twice is not two"
                    );
                } else {
                    let joined = Totp::join(&pieces[a], &pieces[b]).unwrap();
                    assert_eq!(joined.piece, 0);
                    assert_eq!(joined.code_at(59).unwrap(), want);
                }
            }
        }
        // Every unlocked device makes the same pieces; another vault's key makes others.
        assert_eq!(whole.piece_for(2, &key).unwrap(), pieces[1]);
        assert_ne!(
            whole.piece_for(2, &[8u8; 32]).unwrap().secret,
            pieces[1].secret
        );
        assert!(whole.piece_for(0, &key).is_err() && pieces[0].piece_for(2, &key).is_err());
        // No byte is left in the clear: every coefficient is nonzero.
        let c = coefficients(&key, &[0u8; 300]);
        assert!(c.len() == 300 && c.iter().all(|&b| b != 0));
    }

    #[test]
    fn gf256_inverse() {
        for a in 1..=255u8 {
            assert_eq!(gf_mul(a, gf_inv(a)), 1);
        }
        assert_eq!(gf_mul(0x57, 0x83), 0xc1); // FIPS-197 4.2
    }

    #[test]
    fn a_link_for_a_code_vulti_does_not_make_is_refused() {
        let link =
            |more: &str| parse_otpauth(&format!("otpauth://totp/x?secret=GEZDGNBVGY3TQOJQ{more}"));
        for more in [
            "&algorithm=SHA3",
            "&algorithm=MD5",
            "&algorithm=SHA224",
            "&digits=5",
            "&digits=9",
            "&digits=10",
            "&digits=0",
            "&digits=300",
            "&digits=six",
            "&period=0",
            "&period=4294967296",
            "&period=30s",
        ] {
            assert_eq!(link(more), Err(Error::CodeNotSupported), "{more}");
        }
        // Not given, or given empty, is the usual one; SHA-256 has two spellings.
        let usual = link("").unwrap();
        assert_eq!(link("&algorithm=&digits=&period=").unwrap(), usual);
        assert_eq!(link("&algorithm=sha-1").unwrap(), usual);
        let sha256 = link("&algorithm=SHA256").unwrap();
        assert_eq!(sha256.algorithm, Algorithm::Sha256);
        assert_eq!(link("&algorithm=SHA-256").unwrap(), sha256);
        for digits in 6..=8 {
            assert_eq!(link(&format!("&digits={digits}")).unwrap().digits, digits);
        }
    }

    #[test]
    fn a_stored_code_reads_as_it_always_has() {
        let stored = |digits: u32, period: u32, algorithm: &str| {
            serde_json::from_str::<Totp>(&format!(
                r#"{{"secret":"{RFC_SECRET}","issuer":"","account":"","digits":{digits},"period":{period},"algorithm":"{algorithm}"}}"#
            ))
        };
        let code = |digits, period| {
            let (code, left) = stored(digits, period, "Sha1").unwrap().code_at(59).unwrap();
            (code, left)
        };
        assert_eq!(code(9, 30), code(8, 30));
        assert_eq!(code(255, 30), code(8, 30));
        assert_eq!(code(0, 30), code(6, 30));
        assert_eq!(code(6, 0), code(6, 30));
        assert!(stored(6, 30, "Sha3").is_err());
    }

    #[test]
    fn a_link_that_gives_its_key_twice_is_refused() {
        for more in [
            "secret=JBSWY3DPEHPK3PXP",
            "SECRET=GEZDGNBVGY3TQOJQ",
            "secret=",
            "digits=6&digits=8",
            "period=30&period=60",
            "algorithm=SHA1&Algorithm=SHA256",
        ] {
            let link = format!("otpauth://totp/x?secret=GEZDGNBVGY3TQOJQ&{more}");
            assert_eq!(parse_otpauth(&link), Err(Error::BadOtpauth), "{more}");
        }
        // A name given twice changes no code: the last one, as before.
        let t = parse_otpauth("otpauth://totp/x?secret=GEZDGNBVGY3TQOJQ&issuer=A&issuer=B");
        assert_eq!(t.unwrap().issuer, "B");
    }

    #[test]
    fn a_setup_key_of_any_length_gives_google_authenticators_codes() {
        let link = |s: &str| parse_otpauth(&format!("otpauth://totp/x?secret={s}"));
        // Google Authenticator's Base32String.decode: floor(5n / 8) bytes, the
        // bits left over ignored. Its own documentation has the example of 16
        // and 17 sevens.
        for (key, whole) in [
            ("7777777777777777", "7777777777777777"),
            ("77777777777777777", "7777777777777777"),
            ("GEZDGNBVGY3TQOJQG", "GEZDGNBVGY3TQOJQ"),
            ("GEZDGNBVGY3TQOJQGEZ", "GEZDGNBVGY3TQOJQGE"),
            ("GEZDGNBVGY3TQOJQGEZDGN", "GEZDGNBVGY3TQOJQGEZDG"),
            ("JBSWY3DPEHPK3PX", "JBSWY3DPEHPK3PQ"),
            ("MZ", "MY"),
        ] {
            assert_eq!(Totp::from_secret(key, "", "").unwrap().secret, whole);
            let t = link(key).unwrap();
            assert_eq!(t.secret, whole);
            // Stored as entered, by an earlier version: the same codes.
            let stored = Totp {
                secret: key.into(),
                ..t.clone()
            };
            assert_eq!(stored.code_at(59).unwrap(), t.code_at(59).unwrap());
        }
        // The codes of 17 letters, from Python's hmac over floor(5n / 8) bytes.
        let t = link("GEZDGNBVGY3TQOJQG").unwrap();
        assert_eq!(t.code_at(59).unwrap().0, "263420");
        let t = link("JBSWY3DPEHPK3PX").unwrap();
        assert_eq!(t.code_at(1_111_111_109).unwrap().0, "463839");
        // Not one whole byte, or a letter base32 does not have.
        for bad in ["", "A", "-", " = ", "MZXW8", "MZXW9", "MZ_W", "MZXWÉ"] {
            assert_eq!(Totp::from_secret(bad, "", ""), Err(Error::BadOtpauth));
            assert_eq!(link(bad), Err(Error::BadOtpauth));
        }
    }

    #[test]
    fn dashes_and_typed_look_alikes_are_as_in_google_authenticator() {
        let link = |s: &str| parse_otpauth(&format!("otpauth://totp/x?secret={s}"));
        let secret = |t: Result<Totp>| t.map(|t| t.secret);
        assert_eq!(
            secret(Totp::from_secret("gezd-gnbv-gy3t-qojq", "", "")).unwrap(),
            "GEZDGNBVGY3TQOJQ"
        );
        assert_eq!(
            secret(link("GEZD-GNBV-GY3T-QOJQ")).unwrap(),
            "GEZDGNBVGY3TQOJQ"
        );
        // Typed by hand only.
        assert_eq!(secret(Totp::from_secret("M10W", "", "")).unwrap(), "MIOQ");
        assert_eq!(link("M10W"), Err(Error::BadOtpauth));
    }

    #[test]
    fn one_key_is_stored_one_way_however_it_came_in() {
        let typed = Totp::from_secret(" gezd gnbv\tgy3t qojq== ", "Shop", "bob").unwrap();
        assert_eq!(typed.secret, "GEZDGNBVGY3TQOJQ");
        for secret in [
            "GEZDGNBVGY3TQOJQ",
            "gezdgnbvgy3tqojq",
            "GEZD%20GNBV%20gy3tqojq%3D%3D",
        ] {
            let link = format!("otpauth://totp/Shop:bob?secret={secret}&issuer=Shop");
            assert_eq!(parse_otpauth(&link).unwrap(), typed, "{secret}");
        }
        // One stored in another form gives the same code and stays as it is.
        let old: Totp = serde_json::from_str(
            r#"{"secret":"gezd gnbv gy3t qojq=","issuer":"Shop","account":"bob","digits":6,"period":30}"#,
        )
        .unwrap();
        assert_eq!(old.code_at(59).unwrap(), typed.code_at(59).unwrap());
        assert_eq!(old.secret, "gezd gnbv gy3t qojq=");
    }

    #[test]
    fn base32_is_the_base32_crates() {
        let rfc4648 = base32::Alphabet::Rfc4648 { padding: false };
        let bytes: Vec<u8> = (0..200u32).map(|i| (i * 167 + 13) as u8).collect();
        for n in 1..bytes.len() {
            let text = base32::encode(rfc4648, &bytes[..n]);
            assert_eq!(encode_secret(&bytes[..n]), text);
            // Every length, so those no encoder makes as well.
            for text in [&text[..], &text[1..]] {
                let want = base32::decode(rfc4648, text).filter(|b| !b.is_empty());
                assert_eq!(decode_secret(text).ok().map(|k| k.to_vec()), want);
            }
        }
        assert!(decode_secret("GEZD0").is_err() && decode_secret("GEZDé").is_err());
    }

    #[test]
    fn debug_does_not_show_the_secret() {
        let whole = Totp::from_secret(RFC_SECRET, "Shop", "bob").unwrap();
        let piece = whole.piece_for(1, &[7; 32]).unwrap();
        for t in [whole, piece] {
            for shown in [format!("{t:?}"), format!("{t:#?}")] {
                assert!(!shown.contains(&t.secret));
                assert!(shown.contains("[hidden]") && shown.contains("Shop"));
            }
        }
    }

    #[test]
    fn a_code_that_is_with_its_owner_says_so() {
        let marker = Totp::owner_marker();
        assert_eq!(marker.code_at(59), Err(Error::CodeWithOwner));
        let damaged = Totp {
            secret: "GEZD1".into(),
            ..marker
        };
        assert_eq!(damaged.code_at(59), Err(Error::BadOtpauth));
    }

    #[test]
    fn a_link_in_capitals_is_the_same_link() {
        let want = parse_otpauth("otpauth://totp/Shop:bob?secret=GEZDGNBVGY3TQOJQ").unwrap();
        for start in ["OTPAUTH://TOTP/", "OTPAUTH://totp/", "Otpauth://Totp/"] {
            let link = format!("{start}Shop:bob?SECRET=GEZDGNBVGY3TQOJQ");
            assert_eq!(parse_otpauth(&link).unwrap(), want, "{start}");
        }
        assert!(parse_otpauth("OTPAUTH://HOTP/x?secret=GEZDGNBVGY3TQOJQ").is_err());
        assert!(parse_otpauth("otpauth://totpé?secret=GEZDGNBVGY3TQOJQ").is_err());
    }

    #[test]
    fn a_cards_cvv_and_a_code_do_not_join() {
        let key = [7u8; 32];
        let code = Totp::from_secret("GEZDG", "", "").unwrap();
        let cvv = Totp::fixed_value("123").unwrap();
        let (a, b) = (
            code.piece_for(1, &key).unwrap(),
            cvv.piece_for(2, &key).unwrap(),
        );
        assert_eq!(Totp::join(&a, &b), Err(Error::BadOtpauth));
        assert_eq!(Totp::join(&b, &a), Err(Error::BadOtpauth));
    }

    /// csv.rs's `otpauth_uri` and `percent`, as they write a link (harden-csv,
    /// 4c4db3a).
    fn exported(t: &Totp) -> String {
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
        let label = if t.issuer.is_empty() && !t.account.contains(':') {
            percent(&t.account)
        } else {
            format!(
                "{}:{}",
                percent(&t.issuer.replace(':', " ")),
                percent(&t.account)
            )
        };
        let mut uri = format!("otpauth://totp/{label}?secret={}", percent(&t.secret));
        if !t.issuer.is_empty() {
            uri.push_str(&format!("&issuer={}", percent(&t.issuer)));
        }
        uri.push_str(&format!(
            "&algorithm=SHA1&digits={}&period={}",
            t.digits, t.period
        ));
        uri
    }

    #[test]
    fn an_exported_link_reads_back_with_its_names() {
        // Every name of up to four of these: 781, and all pairs of them.
        let parts = [":", " ", "%3A", "a", "\u{e9}&=?#/+"];
        let mut names = vec![String::new()];
        let mut from = 0;
        for _ in 0..4 {
            let to = names.len();
            for i in from..to {
                for part in parts {
                    names.push(format!("{}{part}", names[i]));
                }
            }
            from = to;
        }
        assert_eq!(names.len(), 781);
        for issuer in &names {
            for account in &names {
                let t = Totp {
                    issuer: issuer.clone(),
                    account: account.clone(),
                    ..Totp::from_secret("GEZDGNBVGY3TQOJQ", "", "").unwrap()
                };
                let back = parse_otpauth(&exported(&t)).unwrap();
                // No account Vulti saves has white space around it, and in a
                // link it is not part of the name.
                let want = Totp {
                    account: account.trim().into(),
                    ..t
                };
                assert_eq!(back, want);
            }
        }
    }

    #[test]
    fn other_apps_labels_read_as_before() {
        for (label, issuer, account) in [
            ("Shop:bob", "Shop", "bob"),
            ("Shop%3Abob", "Shop", "bob"),
            ("Shop%3a%20bob", "Shop", "bob"),
            ("Shop:%20%20bob%20", "Shop", "bob"),
            ("%20bob", "", "bob"),
            ("a:b:c", "a", "b:c"),
        ] {
            let t = parse_otpauth(&format!("otpauth://totp/{label}?secret=MY")).unwrap();
            assert_eq!((&*t.issuer, &*t.account), (issuer, account), "{label}");
        }
    }
}
