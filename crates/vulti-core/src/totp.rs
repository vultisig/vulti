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

use crate::error::{Error, Result};
use base32::Alphabet;
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha1::Sha1;
use sha2::{Sha256, Sha512};

const DEFAULT_DIGITS: u8 = 6;
const DEFAULT_PERIOD: u32 = 30;

/// The HMAC hash a TOTP uses. SHA-1 is near-universal and the default when a
/// QR does not say.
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
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Totp {
    /// The shared secret, base32 (RFC 4648) as it appears in the QR / setup key.
    pub secret: String,
    /// Who the code is for, e.g. "Westpac". May be empty.
    pub issuer: String,
    /// The specific account, e.g. an email or username. May be empty.
    pub account: String,
    /// Digits in the code, 6 to 8. 6 is near-universal.
    pub digits: u8,
    /// Seconds per step. 30 is near-universal.
    pub period: u32,
    #[serde(default)]
    pub algorithm: Algorithm,
}

impl Totp {
    /// Build from a base32 setup key typed by hand, with the usual defaults.
    /// Validates that the secret decodes.
    pub fn from_secret(secret: &str, issuer: &str, account: &str) -> Result<Self> {
        let totp = Self {
            secret: secret.trim().to_string(),
            issuer: issuer.trim().to_string(),
            account: account.trim().to_string(),
            digits: DEFAULT_DIGITS,
            period: DEFAULT_PERIOD,
            algorithm: Algorithm::default(),
        };
        decode_secret(&totp.secret)?;
        Ok(totp)
    }

    /// The code for the step containing `unix_seconds`, zero-padded to
    /// `digits`, and the whole seconds left before it rolls over (1..=period).
    pub fn code_at(&self, unix_seconds: u64) -> Result<(String, u32)> {
        let period = if self.period == 0 {
            DEFAULT_PERIOD
        } else {
            self.period
        } as u64;
        let digits = (self.digits.clamp(6, 8)) as u32;
        let key = decode_secret(&self.secret)?;

        let counter = unix_seconds / period;
        let msg = counter.to_be_bytes();
        let mac = match self.algorithm {
            Algorithm::Sha1 => {
                let mut m = Hmac::<Sha1>::new_from_slice(&key).expect("HMAC takes any key length");
                m.update(&msg);
                m.finalize().into_bytes().to_vec()
            }
            Algorithm::Sha256 => {
                let mut m =
                    Hmac::<Sha256>::new_from_slice(&key).expect("HMAC takes any key length");
                m.update(&msg);
                m.finalize().into_bytes().to_vec()
            }
            Algorithm::Sha512 => {
                let mut m =
                    Hmac::<Sha512>::new_from_slice(&key).expect("HMAC takes any key length");
                m.update(&msg);
                m.finalize().into_bytes().to_vec()
            }
        };

        let code = truncate(&mac, digits);
        let remaining = (period - (unix_seconds % period)) as u32;
        Ok((code, remaining))
    }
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

/// Decode a base32 secret, tolerating whitespace, lowercase and padding, as
/// people paste setup keys by hand.
fn decode_secret(secret: &str) -> Result<Vec<u8>> {
    let cleaned: String = secret
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '=')
        .collect::<String>()
        .to_ascii_uppercase();
    if cleaned.is_empty() {
        return Err(Error::BadOtpauth);
    }
    base32::decode(Alphabet::Rfc4648 { padding: false }, &cleaned)
        .filter(|bytes| !bytes.is_empty())
        .ok_or(Error::BadOtpauth)
}

/// Parse an `otpauth://totp/LABEL?secret=..&issuer=..&digits=..&period=..&algorithm=..`
/// URI, as scanned from a QR. The LABEL is `Issuer:Account` or just `Account`;
/// an explicit `issuer=` parameter wins over the label's issuer. HOTP URIs and
/// anything without a valid secret are rejected.
pub fn parse_otpauth(uri: &str) -> Result<Totp> {
    let rest = uri
        .strip_prefix("otpauth://totp/")
        .or_else(|| uri.strip_prefix("otpauth://TOTP/"))
        .ok_or(Error::BadOtpauth)?;
    let (label, query) = rest.split_once('?').unwrap_or((rest, ""));

    let label = percent_decode(label);
    let (label_issuer, account) = match label.split_once(':') {
        Some((issuer, account)) => (issuer.trim().to_string(), account.trim().to_string()),
        None => (String::new(), label.trim().to_string()),
    };

    let mut secret = String::new();
    let mut issuer = String::new();
    let mut digits = DEFAULT_DIGITS;
    let mut period = DEFAULT_PERIOD;
    let mut algorithm = Algorithm::default();

    for pair in query.split('&').filter(|s| !s.is_empty()) {
        let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
        let value = percent_decode(value);
        match key.to_ascii_lowercase().as_str() {
            "secret" => secret = value,
            "issuer" => issuer = value,
            "digits" => digits = value.parse().unwrap_or(DEFAULT_DIGITS),
            "period" => period = value.parse().unwrap_or(DEFAULT_PERIOD),
            "algorithm" => {
                algorithm = match value.to_ascii_uppercase().as_str() {
                    "SHA256" => Algorithm::Sha256,
                    "SHA512" => Algorithm::Sha512,
                    _ => Algorithm::Sha1,
                }
            }
            _ => {}
        }
    }

    if secret.is_empty() {
        return Err(Error::BadOtpauth);
    }
    decode_secret(&secret)?;

    Ok(Totp {
        secret,
        issuer: if issuer.is_empty() {
            label_issuer
        } else {
            issuer
        },
        account,
        digits: digits.clamp(6, 8),
        period: if period == 0 { DEFAULT_PERIOD } else { period },
        algorithm,
    })
}

/// Minimal percent-decoding for otpauth labels and parameters (`%XX`). Leaves
/// anything that is not a valid escape untouched.
fn percent_decode(s: &str) -> String {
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
    String::from_utf8_lossy(&out).into_owned()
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
            "otpauth://totp/Westpac:jo%40example.com?secret=GEZDGNBVGY3TQOJQ&issuer=Westpac&digits=6&period=30&algorithm=SHA1",
        )
        .unwrap();
        assert_eq!(totp.secret, "GEZDGNBVGY3TQOJQ");
        assert_eq!(totp.issuer, "Westpac");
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
}
