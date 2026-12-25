//! Importing one-time codes from authenticator apps (docs/APP-UI.md
//! "Importing one-time codes"):
//!
//! * Google Authenticator's transfer codes: one or more QR codes of
//!   `otpauth-migration://offline?data=<base64 protobuf>`, each a batch of
//!   a MigrationPayload ([`parse_migration`]).
//! * Aegis's plain JSON export, 2FAS's plain `.2fas` backup, and text files
//!   with one `otpauth://` link per line (Ente Auth and others):
//!   [`parse_export`]. Encrypted exports are refused with
//!   [`Error::EncryptedCodeExport`].
//!
//! An import never saves a code that would give wrong numbers. What each
//! format says of a code goes through one reader ([`Said::read`]): a setting
//! that is not there is the usual one, and a code with a setting that does
//! not read, or that Vulti has no code for, is skipped. Counter (HOTP), Steam
//! and other kinds are skipped too. All of them are listed, so the user can
//! set them up by hand.
//!
//! [`plan`] then decides where each code goes: onto the login it belongs to,
//! onto a new login, or to the user to place.
//!
//! What this module makes of a secret on the way is wiped before its memory
//! is given back. The input is the caller's to wipe, and so is a [`Codes`]
//! (with [`Zeroize`]).

use crate::error::{Error, Result};
use crate::sites::{clean, is_space, lower};
use crate::totp::{Algorithm, Totp};
use crate::vault::Entry;
use serde::de::{Deserialize, Deserializer, MapAccess, SeqAccess, Visitor};
use std::collections::{BTreeMap, HashSet};
use zeroize::{Zeroize, Zeroizing};

const DEFAULT_DIGITS: u8 = 6;
const DEFAULT_PERIOD: u32 = 30;

// Far above any real export, and what keeps a hostile file from taking the
// device's memory or time.

/// Bytes of a file (or of a link).
const MAX_EXPORT: usize = crate::blob::MAX_FILE;
/// Codes of one file or link, the skipped ones too.
const MAX_CODES: usize = 5_000;
/// Values in a JSON file, about: each `[`, `{` and `,` counts.
const MAX_VALUES: usize = 500_000;
/// Base32 letters of one secret (640 bytes; SHA-512 takes in 128 at a time).
const MAX_SECRET: usize = 1024;
/// Bytes of an issuer or an account.
const MAX_NAME: usize = 1024;

/// A code the import leaves out, and why.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Skipped {
    /// Who the code is for, as the export names it. Never a secret: empty
    /// where a damaged link has one in its place, or where there is no name.
    pub issuer: String,
    pub account: String,
    pub reason: SkipReason,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SkipReason {
    /// A counter-based (HOTP) code: Vulti keeps time-based codes only.
    Counter,
    /// Steam, mOTP, Yandex or another kind Vulti cannot make codes for.
    OtherKind,
    /// Its secret or settings do not read, or ask for what Vulti has no code
    /// for (MD5, 10 digits, an empty secret, ...).
    Unreadable,
}

/// What an export or one transfer code holds.
#[derive(Clone, Default, PartialEq, Eq)]
pub struct Codes {
    pub codes: Vec<Totp>,
    pub skipped: Vec<Skipped>,
    /// Google Authenticator only: this code's place in its export (0-based)
    /// and how many codes the export showed. 0 and 1 for anything else.
    pub batch_index: u32,
    pub batch_size: u32,
    /// Google Authenticator only: the same for every code of one export, so
    /// codes of two exports are not mixed. 0 for anything else.
    pub batch_id: u32,
    /// Google Authenticator only: how many of the export's transfer codes are
    /// not here, so that their one-time codes are missing. For one transfer
    /// code, the others of its export; for a file, those of every export it
    /// has a part of.
    pub missing_parts: u32,
}

/// How much is in it: a `Codes` may end up in a log or a test's output.
impl std::fmt::Debug for Codes {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Codes")
            .field("codes", &format_args!("[{} hidden]", self.codes.len()))
            .field("skipped", &self.skipped)
            .field("batch_index", &self.batch_index)
            .field("batch_size", &self.batch_size)
            .field("batch_id", &self.batch_id)
            .field("missing_parts", &self.missing_parts)
            .finish()
    }
}

/// Wipes the secrets, and leaves no codes.
impl Zeroize for Codes {
    fn zeroize(&mut self) {
        for t in &mut self.codes {
            t.secret.zeroize();
        }
        self.codes.clear();
        self.skipped.clear();
    }
}

impl Codes {
    fn single() -> Self {
        Self {
            batch_size: 1,
            ..Default::default()
        }
    }

    /// One code more, taken or skipped, if there is room for it.
    fn counted(&self) -> Result<()> {
        if self.codes.len() + self.skipped.len() < MAX_CODES {
            Ok(())
        } else {
            Err(Error::NotCodeExport)
        }
    }

    fn add(&mut self, mut t: Totp) -> Result<()> {
        if let Err(e) = self.counted() {
            t.secret.zeroize();
            return Err(e);
        }
        self.codes.push(t);
        Ok(())
    }

    /// The same code twice in one export is one code, where it was first. By
    /// sorting, as an export may hold thousands that differ in little.
    fn drop_repeats(&mut self) {
        let codes = &self.codes;
        let key = |i: usize| {
            let t = &codes[i];
            let names = (t.issuer.as_str(), t.account.as_str());
            (
                t.secret.as_str(),
                names,
                t.algorithm as u8,
                t.digits,
                t.period,
            )
        };
        let mut order: Vec<usize> = (0..codes.len()).collect();
        order.sort_by(|a, b| key(*a).cmp(&key(*b)));
        let mut repeats = vec![false; codes.len()];
        for w in order.windows(2) {
            repeats[w[1]] = key(w[0]) == key(w[1]);
        }
        let mut repeats = repeats.into_iter();
        self.codes.retain_mut(|t| {
            let repeat = repeats.next() == Some(true);
            if repeat {
                t.secret.zeroize();
            }
            !repeat
        });
    }

    fn skip(&mut self, issuer: String, account: String, reason: SkipReason) -> Result<()> {
        self.counted()?;
        self.skipped.push(Skipped {
            issuer,
            account,
            reason,
        });
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// One code, whatever the format

/// One setting of a code as an export gives it.
#[derive(Clone, Copy)]
enum Setting<'a> {
    /// Not there, null or blank: the usual one.
    Absent,
    Text(&'a str),
    Number(u64),
    /// There, but not to be read.
    Other,
}

impl<'a> Setting<'a> {
    fn text(s: &'a str) -> Self {
        match s.trim() {
            "" => Self::Absent,
            s => Self::Text(s),
        }
    }

    /// A whole number, written as one or as text.
    fn number(self, usual: u32) -> Option<u32> {
        match self {
            Self::Absent => Some(usual),
            Self::Text(s) => s.parse().ok(),
            Self::Number(n) => n.try_into().ok(),
            Self::Other => None,
        }
    }

    /// SHA-1, SHA-256 or SHA-512, in the two spellings apps write
    /// ("SHA256", "SHA-256"), in any case.
    fn algorithm(self) -> Option<Algorithm> {
        let name = match self {
            Self::Absent => return Some(Algorithm::Sha1),
            Self::Text(s) => s,
            _ => return None,
        };
        let is = |known: &[&str]| known.iter().any(|k| k.eq_ignore_ascii_case(name));
        if is(&["SHA1", "SHA-1"]) {
            Some(Algorithm::Sha1)
        } else if is(&["SHA256", "SHA-256"]) {
            Some(Algorithm::Sha256)
        } else if is(&["SHA512", "SHA-512"]) {
            Some(Algorithm::Sha512)
        } else {
            None
        }
    }
}

/// What an export says of one code.
struct Said<'a> {
    kind: Setting<'a>,
    /// Base32.
    secret: Setting<'a>,
    issuer: &'a str,
    account: &'a str,
    algorithm: Setting<'a>,
    digits: Setting<'a>,
    period: Setting<'a>,
}

impl Said<'_> {
    /// The code, onto the codes; or its names, onto the skipped ones.
    fn read(self, out: &mut Codes) -> Result<()> {
        let reason = match self.kind {
            Setting::Absent => SkipReason::Unreadable,
            Setting::Text(k) if k.eq_ignore_ascii_case("totp") => SkipReason::Unreadable,
            Setting::Text(k) if k.eq_ignore_ascii_case("hotp") => {
                return self.skip(SkipReason::Counter, out)
            }
            Setting::Text(_) => return self.skip(SkipReason::OtherKind, out),
            _ => return self.skip(SkipReason::Unreadable, out),
        };
        match self.time_based() {
            Some(t) => out.add(t),
            None => self.skip(reason, out),
        }
    }

    fn time_based(&self) -> Option<Totp> {
        let algorithm = self.algorithm.algorithm()?;
        let digits = self.digits.number(DEFAULT_DIGITS.into())?;
        let period = self.period.number(DEFAULT_PERIOD)?;
        let (issuer, account) = (self.issuer.trim(), self.account.trim());
        let Setting::Text(secret) = self.secret else {
            return None;
        };
        if !(6..=8).contains(&digits)
            || period == 0
            || issuer.len() > MAX_NAME
            || account.len() > MAX_NAME
        {
            return None;
        }
        Some(Totp {
            secret: canonical_secret(secret)?,
            issuer: issuer.to_string(),
            account: account.to_string(),
            digits: digits as u8,
            period,
            algorithm,
            piece: 0,
            alone: false,
            fixed: false,
        })
    }

    fn skip(&self, reason: SkipReason, out: &mut Codes) -> Result<()> {
        let secret = match self.secret {
            Setting::Text(s) => s,
            _ => "",
        };
        out.skip(
            shown(self.issuer, secret),
            shown(self.account, secret),
            reason,
        )
    }
}

/// A name for the list of skipped codes: empty if it has the secret in it, as
/// a damaged link's may ("Bank:jo&secret=..."), or is no name for its length.
fn shown(name: &str, secret: &str) -> String {
    let name = name.trim();
    if name.len() > MAX_NAME {
        return String::new();
    }
    let lower = Zeroizing::new(name.to_ascii_lowercase());
    // A few letters may well be in both.
    let has_it = (8..=MAX_NAME).contains(&secret.len())
        && lower.contains(Zeroizing::new(secret.to_ascii_lowercase()).as_str());
    if has_it || lower.contains("secret=") || lower.contains("secret%3d") {
        return String::new();
    }
    name.to_string()
}

/// "Issuer:account", or the account alone.
fn label(name: &str) -> (&str, &str) {
    name.split_once(':').unwrap_or(("", name))
}

const BASE32: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

/// A base32 secret in the one form a code is stored in: upper case, with no
/// white space, dashes or padding. Some sites make keys of a length base32
/// does not have, or with bits left over in the last letter: they are taken as
/// Google Authenticator takes them, so what makes no whole byte at the end is
/// dropped, and the codes are those of the app the export is from. None for
/// any other character, or for less than one byte.
fn canonical_secret(text: &str) -> Option<String> {
    let mut out = Zeroizing::new(String::with_capacity(text.len().min(MAX_SECRET)));
    for c in text.chars() {
        let c = c.to_ascii_uppercase();
        match c {
            'A'..='Z' | '2'..='7' if out.len() < MAX_SECRET => out.push(c),
            '=' | '-' => {}
            c if c.is_whitespace() => {}
            _ => return None,
        }
    }
    let bytes = out.len() * 5 / 8;
    out.truncate((bytes * 8).div_ceil(5));
    let last = out.pop()?;
    let value = BASE32.iter().position(|b| char::from(*b) == last)?;
    // The last letter's bits past the last byte.
    let spare = (out.len() + 1) * 5 - bytes * 8;
    out.push(char::from(BASE32[value >> spare << spare]));
    Some(std::mem::take(&mut *out))
}

fn encode_base32(bytes: &[u8]) -> Zeroizing<String> {
    // Room for all of it, so that it never moves and leaves a copy behind.
    let mut out = Zeroizing::new(String::with_capacity((bytes.len() * 8).div_ceil(5)));
    let (mut bits, mut held) = (0u32, 0);
    for b in bytes {
        bits = (bits << 8) | u32::from(*b);
        held += 8;
        while held >= 5 {
            held -= 5;
            out.push(BASE32[(bits >> held) as usize & 31] as char);
        }
        bits &= (1 << held) - 1;
    }
    if held > 0 {
        out.push(BASE32[(bits << (5 - held)) as usize & 31] as char);
    }
    out
}

// ---------------------------------------------------------------------------
// Google Authenticator: otpauth-migration://offline?data=...

const MIGRATION: &str = "otpauth-migration://";
const LINK: &str = "otpauth://";

/// What follows `prefix`, in any case, at the start of `s`.
fn after<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    let head = s.get(..prefix.len())?;
    head.eq_ignore_ascii_case(prefix)
        .then(|| &s[prefix.len()..])
}

/// Read one Google Authenticator transfer code
/// (`otpauth-migration://offline?data=...`). A code in it that does not read
/// is skipped; a link that is itself damaged is refused whole.
pub fn parse_migration(uri: &str) -> Result<Codes> {
    let mut out = Zeroizing::new(Codes::single());
    read_migration(uri.trim(), &mut out)?;
    out.missing_parts = out.batch_size - 1;
    out.drop_repeats();
    Ok(std::mem::take(&mut *out))
}

/// The link's codes onto `out`, which takes its place in its export too.
fn read_migration(uri: &str, out: &mut Codes) -> Result<()> {
    if uri.len() > MAX_EXPORT {
        return Err(Error::NotCodeExport);
    }
    let rest = after(uri, MIGRATION).ok_or(Error::NotCodeExport)?;
    let query = rest.split_once('?').map_or("", |(_, q)| q);
    let mut data = query.split('&').filter_map(|p| p.strip_prefix("data="));
    let (Some(data), None) = (data.next(), data.next()) else {
        return Err(Error::NotCodeExport);
    };
    let bytes = base64_decode(&percent_decode(data)).ok_or(Error::NotCodeExport)?;
    decode_payload(&bytes, out)
}

/// MigrationPayload: repeated OtpParameters otp_parameters = 1; int32
/// version = 2; batch_size = 3; batch_index = 4; batch_id = 5.
fn decode_payload(bytes: &[u8], out: &mut Codes) -> Result<()> {
    let (mut size, mut index, mut id) = (0, 0, 0);
    let mut r = Reader(bytes);
    while let Some((field, value)) = r.field()? {
        match (field, value) {
            (1, Wire::Bytes(b)) => decode_parameters(b, out)?,
            (3, Wire::Varint(n)) => size = n,
            (4, Wire::Varint(n)) => index = n,
            (5, Wire::Varint(n)) => id = n,
            (1 | 3..=5, _) => return Err(Error::NotCodeExport),
            _ => {}
        }
    }
    let size = size.max(1);
    // A place outside the export: whether parts are missing would be a guess.
    if size > i32::MAX as u64 || index >= size {
        return Err(Error::NotCodeExport);
    }
    out.batch_size = size as u32;
    out.batch_index = index as u32;
    // An int32, so its low 32 bits.
    out.batch_id = id as u32;
    Ok(())
}

/// One OtpParameters of a payload. The payload around a damaged one is whole,
/// so it is skipped by itself, under the names it has.
fn decode_parameters(bytes: &[u8], out: &mut Codes) -> Result<()> {
    let mut p = Parameters::default();
    let whole = p.read(bytes).is_ok();
    let name = String::from_utf8_lossy(p.name);
    let given = String::from_utf8_lossy(p.issuer);
    let (label_issuer, account) = label(&name);
    let secret = encode_base32(&p.secret[..p.secret.len().min(MAX_SECRET)]);
    Said {
        kind: match p.kind {
            _ if !whole => Setting::Other,
            // Unspecified is what older exports wrote for a time-based code,
            // which has no counter.
            0 if p.counter == 0 => Setting::Absent,
            0 | 1 => Setting::Text("hotp"),
            2 => Setting::Text("totp"),
            _ => Setting::Text("other"),
        },
        secret: Setting::text(&secret),
        issuer: if given.trim().is_empty() {
            label_issuer
        } else {
            &given
        },
        account,
        algorithm: match p.algorithm {
            0 | 1 => Setting::Absent,
            2 => Setting::Text("SHA256"),
            3 => Setting::Text("SHA512"),
            _ => Setting::Other,
        },
        digits: match p.digits {
            0 | 1 => Setting::Absent,
            2 => Setting::Number(8),
            _ => Setting::Other,
        },
        period: Setting::Absent,
    }
    .read(out)
}

/// OtpParameters: bytes secret = 1; string name = 2; string issuer = 3;
/// Algorithm algorithm = 4 (1 SHA1, 2 SHA256, 3 SHA512, 4 MD5);
/// DigitCount digits = 5 (1 six, 2 eight); OtpType type = 6 (1 HOTP,
/// 2 TOTP); int64 counter = 7. An enum's 0 is "unspecified": the usual one.
#[derive(Default)]
struct Parameters<'a> {
    secret: &'a [u8],
    name: &'a [u8],
    issuer: &'a [u8],
    algorithm: u64,
    digits: u64,
    kind: u64,
    counter: u64,
}

impl<'a> Parameters<'a> {
    fn read(&mut self, bytes: &'a [u8]) -> Result<()> {
        let mut r = Reader(bytes);
        while let Some((field, value)) = r.field()? {
            match (field, value) {
                (1, Wire::Bytes(b)) => self.secret = b,
                (2, Wire::Bytes(b)) => self.name = b,
                (3, Wire::Bytes(b)) => self.issuer = b,
                (4, Wire::Varint(n)) => self.algorithm = n,
                (5, Wire::Varint(n)) => self.digits = n,
                (6, Wire::Varint(n)) => self.kind = n,
                (7, Wire::Varint(n)) => self.counter = n,
                // Passed over, it would count as not there.
                (1..=7, _) => return Err(Error::NotCodeExport),
                _ => {}
            }
        }
        Ok(())
    }
}

enum Wire<'a> {
    Varint(u64),
    Bytes(&'a [u8]),
    Other,
}

/// Just enough protobuf to read a MigrationPayload.
struct Reader<'a>(&'a [u8]);

impl<'a> Reader<'a> {
    fn varint(&mut self) -> Result<u64> {
        let mut n = 0u64;
        for shift in (0..64).step_by(7) {
            let (&b, rest) = self.0.split_first().ok_or(Error::NotCodeExport)?;
            self.0 = rest;
            // The tenth byte has room for one bit.
            if shift == 63 && b > 1 {
                break;
            }
            n |= u64::from(b & 0x7f) << shift;
            if b & 0x80 == 0 {
                return Ok(n);
            }
        }
        Err(Error::NotCodeExport)
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        if n > self.0.len() {
            return Err(Error::NotCodeExport);
        }
        let (head, rest) = self.0.split_at(n);
        self.0 = rest;
        Ok(head)
    }

    fn field(&mut self) -> Result<Option<(u64, Wire<'a>)>> {
        if self.0.is_empty() {
            return Ok(None);
        }
        let key = self.varint()?;
        // Fields are numbered 1 to 2^29 - 1.
        if key >> 3 == 0 || key > u64::from(u32::MAX) {
            return Err(Error::NotCodeExport);
        }
        let value = match key & 7 {
            0 => Wire::Varint(self.varint()?),
            1 => {
                self.take(8)?;
                Wire::Other
            }
            2 => {
                let n = usize::try_from(self.varint()?).map_err(|_| Error::NotCodeExport)?;
                Wire::Bytes(self.take(n)?)
            }
            5 => {
                self.take(4)?;
                Wire::Other
            }
            _ => return Err(Error::NotCodeExport),
        };
        Ok(Some((key >> 3, value)))
    }
}

/// Standard or URL-safe base64. Padding may be left out, but not be wrong,
/// and nothing may follow it; white space is passed over, except for a space,
/// which is a "+" that went through a form.
fn base64_decode(s: &str) -> Option<Zeroizing<Vec<u8>>> {
    let mut out = Zeroizing::new(Vec::with_capacity(s.len().div_ceil(4) * 3));
    let (mut acc, mut letters, mut pads) = (0u32, 0usize, 0usize);
    for c in s.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' | b'-' | b' ' => 62,
            b'/' | b'_' => 63,
            b'=' => {
                pads += 1;
                continue;
            }
            c if c.is_ascii_whitespace() => continue,
            _ => return None,
        };
        if pads > 0 {
            return None;
        }
        acc = (acc << 6) | u32::from(v);
        letters += 1;
        if letters % 4 != 1 {
            // 4, 2 or 0 bits stay for the next byte.
            let bits = 6 - 2 * ((letters + 3) % 4);
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    let whole = letters % 4 != 1 && acc == 0 && (pads == 0 || pads == (4 - letters % 4) % 4);
    (whole && letters > 0).then_some(out)
}

fn percent_decode(s: &str) -> Zeroizing<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hex = |c: u8| (c as char).to_digit(16);
            if let (Some(h), Some(l)) = (hex(b[i + 1]), hex(b[i + 2])) {
                out.push((h * 16 + l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    Zeroizing::new(String::from_utf8(out).unwrap_or_else(|e| {
        let out = Zeroizing::new(e.into_bytes());
        String::from_utf8_lossy(&out).into_owned()
    }))
}

// ---------------------------------------------------------------------------
// Aegis, 2FAS and otpauth:// text files

/// Read an authenticator app's export: Aegis plain JSON, a 2FAS `.2fas`
/// backup, or text with one `otpauth://` (or `otpauth-migration://`) link
/// per line. Fails with [`Error::EncryptedCodeExport`] for an encrypted
/// Aegis, 2FAS or Ente Auth file, [`Error::FileTooLarge`] for one no app
/// writes and [`Error::NotCodeExport`] for anything else.
pub fn parse_export(data: &[u8]) -> Result<Codes> {
    if data.len() > MAX_EXPORT {
        return Err(Error::FileTooLarge);
    }
    let text = std::str::from_utf8(data).map_err(|_| Error::NotCodeExport)?;
    let text = text.trim_start_matches('\u{feff}').trim();
    let mut out = Zeroizing::new(Codes::single());
    if text.starts_with('{') {
        let plain = plain_json(text).ok_or(Error::NotCodeExport)?;
        let json: Json = serde_json::from_str(&plain).map_err(|_| Error::NotCodeExport)?;
        read_json(&json, &mut out)?;
    } else {
        read_lines(text, &mut out)?;
    }
    out.drop_repeats();
    Ok(std::mem::take(&mut *out))
}

/// `text` with the escapes of characters that need none written out ("\u003d"
/// is "=" to some apps), so that a secret has none and the JSON reader makes
/// no copy of it. None if there are too many values.
fn plain_json(text: &str) -> Option<Zeroizing<String>> {
    let mut out = Zeroizing::new(String::with_capacity(text.len()));
    let b = text.as_bytes();
    let (mut from, mut i) = (0, 0);
    let (mut quoted, mut values) = (false, 0);
    while i < b.len() {
        match b[i] {
            b'"' => quoted = !quoted,
            b'[' | b'{' | b',' if !quoted => values += 1,
            b'\\' if quoted => {
                let (c, len) = match (b.get(i + 1), b.get(i + 2..i + 6)) {
                    (Some(b'/'), _) => (Some('/'), 2),
                    (Some(b'u'), Some([b'0', b'0', h, l])) => {
                        let hex = |c: u8| (c as char).to_digit(16);
                        let c = hex(*h)
                            .zip(hex(*l))
                            .map(|(h, l)| (h * 16 + l) as u8 as char);
                        (
                            c.filter(|c| matches!(c, ' '..='~') && !matches!(c, '"' | '\\')),
                            6,
                        )
                    }
                    _ => (None, 2),
                };
                if let Some(c) = c {
                    out.push_str(&text[from..i]);
                    out.push(c);
                    from = i + len;
                    i = from;
                } else {
                    i += 2;
                }
                continue;
            }
            _ => {}
        }
        i += 1;
    }
    out.push_str(&text[from..]);
    (values <= MAX_VALUES).then_some(out)
}

/// A JSON file's text, where the reader could not leave it in place.
enum Text<'a> {
    Here(&'a str),
    Copy(Zeroizing<String>),
}

impl Text<'_> {
    fn as_str(&self) -> &str {
        match self {
            Self::Here(s) => s,
            Self::Copy(s) => s,
        }
    }
}

/// A JSON file. Not serde_json's `Value`, which leaves the secrets behind.
enum Json<'a> {
    Null,
    Bool,
    /// The whole number it is; None for any other.
    Number(Option<u64>),
    Text(Text<'a>),
    List(Vec<Json<'a>>),
    Object(Vec<(Text<'a>, Json<'a>)>),
}

impl<'a> Json<'a> {
    /// A key given twice is the last one, as in every app's reader.
    fn get(&self, key: &str) -> Option<&Json<'a>> {
        let Self::Object(fields) = self else {
            return None;
        };
        let found = fields.iter().rev().find(|(k, _)| k.as_str() == key);
        found.map(|(_, v)| v)
    }

    /// Something other than null and blank text.
    fn has(&self, key: &str) -> bool {
        !matches!(self.setting(key), Setting::Absent)
    }

    fn text(&self, key: &str) -> &str {
        match self.setting(key) {
            Setting::Text(s) => s,
            _ => "",
        }
    }

    fn setting(&self, key: &str) -> Setting<'_> {
        match self.get(key) {
            None | Some(Self::Null) => Setting::Absent,
            Some(Self::Text(s)) => Setting::text(s.as_str()),
            Some(Self::Number(Some(n))) => Setting::Number(*n),
            Some(_) => Setting::Other,
        }
    }
}

impl<'de> Deserialize<'de> for Text<'de> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Read;
        impl<'de> Visitor<'de> for Read {
            type Value = Text<'de>;

            fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("text")
            }

            fn visit_borrowed_str<E>(self, s: &'de str) -> std::result::Result<Text<'de>, E> {
                Ok(Text::Here(s))
            }

            fn visit_str<E>(self, s: &str) -> std::result::Result<Text<'de>, E> {
                Ok(Text::Copy(Zeroizing::new(s.to_string())))
            }
        }
        d.deserialize_str(Read)
    }
}

impl<'de> Deserialize<'de> for Json<'de> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Read;
        impl<'de> Visitor<'de> for Read {
            type Value = Json<'de>;

            fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("JSON")
            }

            fn visit_unit<E>(self) -> std::result::Result<Json<'de>, E> {
                Ok(Json::Null)
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Json<'de>, E> {
                Ok(Json::Bool)
            }

            fn visit_u64<E>(self, n: u64) -> std::result::Result<Json<'de>, E> {
                Ok(Json::Number(Some(n)))
            }

            fn visit_i64<E>(self, n: i64) -> std::result::Result<Json<'de>, E> {
                Ok(Json::Number(n.try_into().ok()))
            }

            fn visit_f64<E>(self, x: f64) -> std::result::Result<Json<'de>, E> {
                // "30.0" is 30. No setting is past u32.
                let whole = x.fract() == 0.0 && (0.0..=f64::from(u32::MAX)).contains(&x);
                Ok(Json::Number(whole.then_some(x as u64)))
            }

            fn visit_borrowed_str<E>(self, s: &'de str) -> std::result::Result<Json<'de>, E> {
                Ok(Json::Text(Text::Here(s)))
            }

            fn visit_str<E>(self, s: &str) -> std::result::Result<Json<'de>, E> {
                Ok(Json::Text(Text::Copy(Zeroizing::new(s.to_string()))))
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                mut items: A,
            ) -> std::result::Result<Json<'de>, A::Error> {
                let mut list = Vec::new();
                while let Some(x) = items.next_element()? {
                    list.push(x);
                }
                Ok(Json::List(list))
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                mut fields: A,
            ) -> std::result::Result<Json<'de>, A::Error> {
                let mut object = Vec::new();
                while let Some(f) = fields.next_entry()? {
                    object.push(f);
                }
                Ok(Json::Object(object))
            }
        }
        d.deserialize_any(Read)
    }
}

fn read_json(json: &Json, out: &mut Codes) -> Result<()> {
    if let (Some(db), Some(header)) = (json.get("db"), json.get("header")) {
        return read_aegis(db, header, out);
    }
    if json.get("services").is_some() || json.get("servicesEncrypted").is_some() {
        return read_two_fas(json, out);
    }
    // Ente Auth's: {"version":1,"kdfParams":{..},"encryptedData":"..",..}
    if json.has("encryptedData") && json.has("kdfParams") {
        return Err(Error::EncryptedCodeExport);
    }
    Err(Error::NotCodeExport)
}

/// Aegis's export: `{"version":1,"header":{"slots":..,"params":..},
/// "db":{"version":..,"entries":[{"type":"totp","name":..,"issuer":..,
/// "info":{"secret":..,"algo":..,"digits":..,"period":..}}]}}`. Encrypted,
/// `header.slots` is a list and `db` a base64 string.
fn read_aegis(db: &Json, header: &Json, out: &mut Codes) -> Result<()> {
    if matches!(db, Json::Text(_)) || matches!(header.get("slots"), Some(Json::List(_))) {
        return Err(Error::EncryptedCodeExport);
    }
    let Some(Json::List(entries)) = db.get("entries") else {
        return Err(Error::NotCodeExport);
    };
    for e in entries {
        let info = e.get("info").unwrap_or(&Json::Null);
        Said {
            kind: e.setting("type"),
            secret: info.setting("secret"),
            issuer: e.text("issuer"),
            account: e.text("name"),
            algorithm: info.setting("algo"),
            digits: info.setting("digits"),
            period: info.setting("period"),
        }
        .read(out)?;
    }
    Ok(())
}

/// 2FAS's `.2fas` backup: `{"services":[{"name":..,"secret":..,"otp":{
/// "account":..,"issuer":..,"digits":..,"period":..,"algorithm":..,
/// "tokenType":"TOTP"}}],"schemaVersion":..}`. Before schema 3 there is no
/// `tokenType` (every code is time-based) and `label` is "Issuer:Account".
/// Encrypted, `services` is empty and the codes are in `servicesEncrypted`,
/// with `reference` to check the password against.
fn read_two_fas(json: &Json, out: &mut Codes) -> Result<()> {
    let services = match json.get("services") {
        Some(Json::List(services)) => services.as_slice(),
        _ => &[],
    };
    // Anything sealed is codes that are not in the list.
    if json.has("servicesEncrypted") || (services.is_empty() && json.has("reference")) {
        return Err(Error::EncryptedCodeExport);
    }
    // No list at all is not an export with no codes.
    if !matches!(json.get("services"), Some(Json::List(_))) {
        return Err(Error::NotCodeExport);
    }
    for s in services {
        let otp = s.get("otp").unwrap_or(&Json::Null);
        Said {
            kind: otp.setting("tokenType"),
            secret: s.setting("secret"),
            issuer: match otp.text("issuer") {
                "" => s.text("name"),
                i => i,
            },
            account: match otp.text("account") {
                "" => label(otp.text("label")).1,
                a => a,
            },
            algorithm: otp.setting("algorithm"),
            digits: otp.setting("digits"),
            period: otp.setting("period"),
        }
        .read(out)?;
    }
    Ok(())
}

/// One link per line: `otpauth://totp/..`, `otpauth://hotp/..` (skipped)
/// or `otpauth-migration://..`. Blank lines and lines that are not links
/// are ignored; a file with no link at all is not an export. A link that is
/// damaged is skipped, and the rest read.
fn read_lines(text: &str, out: &mut Codes) -> Result<()> {
    let mut any = false;
    let mut parts = Vec::new();
    for line in text.lines().map(str::trim) {
        if after(line, MIGRATION).is_some() {
            any = true;
            let mut part = Zeroizing::new(Codes::single());
            if read_migration(line, &mut part).is_err() {
                // It has no name of its own: the app's that made it.
                out.skip(
                    "Google Authenticator".into(),
                    String::new(),
                    SkipReason::Unreadable,
                )?;
                continue;
            }
            parts.push((part.batch_id, part.batch_size, part.batch_index));
            for t in &mut part.codes {
                let secret = std::mem::take(&mut t.secret);
                out.add(Totp {
                    secret,
                    ..t.clone()
                })?;
            }
            for s in part.skipped.drain(..) {
                out.skip(s.issuer, s.account, s.reason)?;
            }
        } else if let Some(link) = after(line, LINK) {
            any = true;
            read_link(link, out)?;
        }
    }
    if !any {
        return Err(Error::NotCodeExport);
    }
    out.missing_parts = missing(parts);
    Ok(())
}

/// How many parts the exports these are parts of (id, size, index) lack.
fn missing(mut parts: Vec<(u32, u32, u32)>) -> u32 {
    parts.sort_unstable();
    parts.dedup();
    parts
        .chunk_by(|a, b| (a.0, a.1) == (b.0, b.1))
        .fold(0, |n: u32, have| {
            n.saturating_add(have[0].1 - have.len() as u32)
        })
}

/// A link (after its `otpauth://`) by the Key URI format:
/// `TYPE/LABEL?secret=..&issuer=..&digits=..&period=..&algorithm=..`, with
/// the type in any case. The LABEL is `Issuer:Account` or just `Account`; an
/// `issuer=` parameter wins over the label's. A setting given twice does not
/// read: another app may take the other one.
fn read_link(link: &str, out: &mut Codes) -> Result<()> {
    let (path, query) = link.split_once('?').unwrap_or((link, ""));
    let (kind, name) = path.split_once('/').unwrap_or((path, ""));
    // With no parameters, a secret could be anywhere in the rest.
    let name = percent_decode(if query.is_empty() { "" } else { name });
    let (label_issuer, account) = label(&name);

    const SETTINGS: [&str; 5] = ["secret", "algorithm", "digits", "period", "encoder"];
    let mut settings = [const { None }; SETTINGS.len()];
    let mut twice = [false; SETTINGS.len()];
    let mut issuer = Zeroizing::new(String::new());
    for pair in query.split('&') {
        let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
        if key.eq_ignore_ascii_case("issuer") {
            issuer = percent_decode(value);
        } else if let Some(i) = SETTINGS.iter().position(|s| key.eq_ignore_ascii_case(s)) {
            twice[i] = settings[i].replace(percent_decode(value)).is_some();
        }
    }
    let setting = |i: usize| match &settings[i] {
        _ if twice[i] => Setting::Other,
        None => Setting::Absent,
        Some(s) => Setting::text(s),
    };
    Said {
        // `encoder=steam` (KeePassXC and others): the letters Steam shows,
        // from a link that otherwise says "totp".
        kind: match setting(4) {
            Setting::Absent => Setting::Text(kind),
            _ => Setting::Text("other"),
        },
        secret: setting(0),
        issuer: if issuer.trim().is_empty() {
            label_issuer
        } else {
            &issuer
        },
        account,
        algorithm: setting(1),
        digits: setting(2),
        period: setting(3),
    }
    .read(out)
}

// ---------------------------------------------------------------------------
// Where each code goes

/// Where [`plan`] puts one code.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Placement {
    /// Onto this login, which has no code yet.
    Attach(String),
    /// This login already has this very code: nothing to do.
    AlreadyThere(String),
    /// Onto a new login for `site` (empty when the issuer names no site):
    /// no login in the vault looks like this code's.
    NewLogin(String),
    /// The user picks: more than one login fits, or the one that fits has
    /// another code already. The ids of the logins that fit, best first.
    Place(Vec<String>),
}

/// The code's site key and a looser name key, both lowercase. An issuer
/// with a dot is a site ("github.com"); otherwise it is a name ("GitHub",
/// "Amazon Web Services").
fn issuer_keys(issuer: &str) -> (Option<String>, String) {
    let i = issuer.trim().to_ascii_lowercase();
    let site = (i.contains('.') && !i.contains(' '))
        .then(|| crate::sites::normalize_host(&i).ok())
        .flatten();
    (site, squash(&i))
}

/// Letters and digits only: "Amazon Web Services" -> "amazonwebservices".
fn squash(s: &str) -> String {
    s.chars()
        .filter(char::is_ascii_alphanumeric)
        .collect::<String>()
        .to_ascii_lowercase()
}

/// A login's site, worked out once for all the codes.
struct Site {
    /// The registrable domain; None fits no code.
    root: Option<String>,
    /// The names it goes by, squashed: the site's own ("bank" of
    /// bank.co.uk), any label in front of it ("aws" of aws.amazon.com), and
    /// the whole root ("bankcouk").
    names: Vec<String>,
}

impl Site {
    fn of(host: &str) -> Self {
        let Some(root) = crate::sites::site_of_login(host) else {
            return Self {
                root: None,
                names: Vec::new(),
            };
        };
        let host = host.trim().trim_end_matches('.').to_ascii_lowercase();
        let front = host.strip_suffix(root.as_str()).unwrap_or("");
        let names = root
            .split('.')
            .take(1)
            .chain(front.split('.'))
            .chain([root.as_str()])
            .map(squash)
            .filter(|n| !n.is_empty())
            .collect();
        Self {
            root: Some(root),
            names,
        }
    }

    /// How well it fits a code's issuer: 2 the same site, 1 the site's name
    /// (bank.com for "Bank"), 0 not at all.
    fn fit(&self, site: &Option<String>, name: &str) -> u8 {
        if site.is_some() && *site == self.root {
            2
        } else {
            u8::from(self.names.iter().any(|n| n == name))
        }
    }
}

/// A secret, and its algorithm, digits and period.
type Made = (Zeroizing<String>, u8, u8, u32);

/// What the numbers a code gives depend on. A stored code's odd digits or
/// period count as `Totp::code_at` takes them. None for a device's piece of a
/// code and for a fixed value, which are no code to compare with.
fn makes(t: &Totp) -> Option<Made> {
    // An earlier version stored a secret as it came: with dashes it gives no
    // codes.
    if t.piece != 0 || t.fixed || t.secret.contains('-') {
        return None;
    }
    let secret = canonical_secret(&t.secret)?;
    let period = if t.period == 0 {
        DEFAULT_PERIOD
    } else {
        t.period
    };
    let digits = t.digits.clamp(6, 8);
    Some((Zeroizing::new(secret), t.algorithm as u8, digits, period))
}

/// Why a scanned text gives no code.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ScanError {
    /// A Google Authenticator transfer code that does not read.
    Transfer,
    /// An `otpauth://` link that does not read.
    Link,
    /// Neither.
    NoCode,
}

/// What one scanned QR code holds: a Google Authenticator transfer code, or a
/// single `otpauth://` link.
pub fn read_scanned(text: &str) -> std::result::Result<Codes, ScanError> {
    let text = crate::sites::trim(text);
    if after(text, MIGRATION).is_some() {
        return parse_migration(text).map_err(|_| ScanError::Transfer);
    }
    if after(text, LINK).is_none() {
        return Err(ScanError::NoCode);
    }
    let mut one = Codes::single();
    one.codes
        .push(crate::totp::parse_otpauth(text).map_err(|_| ScanError::Link)?);
    Ok(one)
}

/// What two scans of one code have in common: issuer, account and secret,
/// whatever their case.
#[derive(PartialEq, Eq, Hash)]
struct Same([String; 3]);

impl Same {
    fn of(t: &Totp) -> Self {
        Self([&t.issuer, &t.account, &t.secret].map(|s| s.to_lowercase()))
    }
}

impl Drop for Same {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

/// Which of `fresh`, by their place, are not among `held` or earlier in
/// `fresh`: a QR code may be scanned twice.
pub fn not_held(held: &[Totp], fresh: &[Totp]) -> Vec<usize> {
    let mut seen: HashSet<Same> = held.iter().map(Same::of).collect();
    let new = |(i, t)| seen.insert(Same::of(t)).then_some(i);
    fresh.iter().enumerate().filter_map(new).collect()
}

/// The site a new login starts with, from its code's issuer: the host it
/// names, if it names one ("login.GitHub.com"), else none. With `guess`, for a
/// form where the user sees it and can correct it, a bare
/// name gets ".com" ("GitHub").
pub fn issuer_site(issuer: &str, guess: bool) -> String {
    let mut name = lower(issuer);
    name.retain(|c| !is_space(c));
    let host = clean(&name);
    if name.contains('.') || (guess && host.contains(':')) {
        host
    } else if guess && !host.is_empty() {
        format!("{host}.com")
    } else {
        String::new()
    }
}

/// What an import does with one code.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Action {
    /// Nothing: it is in the vault already.
    Nothing,
    /// It goes onto this login.
    Attach(String),
    /// It goes onto a new login with this site, or none.
    NewLogin(String),
}

/// What an import does with each of `codes`: as [`plan`] has it, and where
/// that leaves the code to the user, as `chosen` says (the code's place, and
/// the id of a login, or empty for a new one). A login gets one code: those
/// `plan` attaches come first, wherever they stand, then the user's in their
/// order. A code nobody placed, or whose login has a code by now, goes onto a
/// new login, so that none is lost.
pub fn actions(entries: &[Entry], codes: &[Totp], chosen: &BTreeMap<usize, String>) -> Vec<Action> {
    let mut free: HashSet<&str> = entries
        .iter()
        .filter(|e| e.totp.is_none() && !e.deleted)
        .map(|e| e.id.as_str())
        .collect();
    let planned = plan(entries, codes);
    for place in &planned {
        if let Placement::Attach(id) = place {
            free.remove(id.as_str());
        }
    }
    let planned = planned.into_iter().zip(codes).enumerate();
    planned
        .map(|(i, (place, code))| {
            let login = match place {
                Placement::AlreadyThere(_) => return Action::Nothing,
                Placement::Attach(id) => Some(id),
                Placement::Place(_) => chosen
                    .get(&i)
                    .filter(|id| free.remove(id.as_str()))
                    .cloned(),
                Placement::NewLogin(_) => None,
            };
            match login {
                Some(id) => Action::Attach(id),
                None => Action::NewLogin(issuer_site(&code.issuer, false)),
            }
        })
        .collect()
}

/// Where each of `codes` goes among the vault's `entries`:
///
/// * a login whose site fits the code's issuer and whose username is the
///   code's account (or, if the code names no account, the only login on
///   that site) gets the code, unless it has a different code already;
/// * a code with no fitting login goes on a new login;
/// * anything else (several logins fit, or the one that fits has another
///   code) is left to the user, with the logins that fit.
///
/// Two codes are never put on one login: the second goes to the user.
pub fn plan(entries: &[Entry], codes: &[Totp]) -> Vec<Placement> {
    struct Login<'a> {
        entry: &'a Entry,
        site: Site,
        username: String,
        /// One of the codes is on it now.
        taken: bool,
    }
    let mut logins: Vec<Login> = entries
        .iter()
        .filter(|e| !e.deleted && e.file.is_none() && e.item.is_none() && !e.host.is_empty())
        .map(|entry| Login {
            entry,
            site: Site::of(&entry.host),
            username: entry.username.trim().to_lowercase(),
            taken: false,
        })
        .collect();
    // Sorted, for the first of each: a vault and an import may both be large.
    let mut there: Vec<_> = entries
        .iter()
        .filter(|e| !e.deleted)
        .filter_map(|e| Some((makes(e.totp.as_ref()?)?, &e.id)))
        .collect();
    let by_key =
        |a: &Made, b: &Made| (a.0.as_str(), a.1, a.2, a.3).cmp(&(b.0.as_str(), b.1, b.2, b.3));
    there.sort_by(|(a, _), (b, _)| by_key(a, b));
    codes
        .iter()
        .map(|code| {
            // A code already in the vault, on any entry: done.
            if let Some(made) = makes(code) {
                let at = there.partition_point(|(m, _)| by_key(m, &made).is_lt());
                if let Some((_, id)) = there.get(at).filter(|(m, _)| *m == made) {
                    return Placement::AlreadyThere((*id).clone());
                }
            }
            let (site, name) = issuer_keys(&code.issuer);
            let mut fits: Vec<(u8, usize)> = logins
                .iter()
                .enumerate()
                .map(|(i, l)| (l.site.fit(&site, &name), i))
                .filter(|(f, _)| *f > 0)
                .collect();
            fits.sort_by_key(|(f, _)| std::cmp::Reverse(*f));
            if fits.is_empty() {
                return Placement::NewLogin(site.unwrap_or_default());
            }
            let account = code.account.trim().to_lowercase();
            let mut by_account = fits
                .iter()
                .map(|(_, i)| *i)
                .filter(|i| !account.is_empty() && logins[*i].username == account);
            let chosen = match (by_account.next(), by_account.next(), fits.as_slice()) {
                (Some(one), None, _) => Some(one),
                (None, _, [(_, only)])
                    if account.is_empty() || logins[*only].username.is_empty() =>
                {
                    Some(*only)
                }
                _ => None,
            };
            if let Some(l) = chosen.map(|i| &mut logins[i]) {
                if l.entry.totp.is_none() && !l.taken {
                    l.taken = true;
                    return Placement::Attach(l.entry.id.clone());
                }
            }
            Placement::Place(
                fits.iter()
                    .map(|(_, i)| logins[*i].entry.id.clone())
                    .collect(),
            )
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_reads_both_alphabets_with_or_without_padding() {
        assert_eq!(*base64_decode("aGk=").unwrap(), b"hi");
        assert_eq!(*base64_decode("aGk").unwrap(), b"hi");
        assert_eq!(
            base64_decode("-_8").unwrap(),
            base64_decode("+/8=").unwrap()
        );
        assert!(base64_decode("a*b").is_none());
    }

    #[test]
    fn percent_decoding_keeps_a_stray_percent() {
        assert_eq!(*percent_decode("a%2Bb%3D%3D"), "a+b==");
        assert_eq!(*percent_decode("100%"), "100%");
        assert_eq!(*percent_decode("%2"), "%2");
    }

    fn code(issuer: &str, account: &str, secret: &str) -> Totp {
        Totp::from_secret(secret, issuer, account).unwrap()
    }

    #[test]
    fn a_scan_says_what_it_could_not_read() {
        let failed = |t: &str| read_scanned(t).err();
        assert_eq!(failed("hello"), Some(ScanError::NoCode));
        assert_eq!(failed("otpauth://nothing"), Some(ScanError::Link));
        assert_eq!(failed("OTPAUTH-migration://x"), Some(ScanError::Transfer));
        let one = read_scanned(" OTPAuth://totp/A:b?secret=JBSWY3DPEHPK3PXP\n").unwrap();
        assert_eq!((one.codes.len(), one.batch_size), (1, 1));
    }

    #[test]
    fn a_code_scanned_again_is_not_new() {
        let a = code("GitHub", "Jo", "JBSWY3DPEHPK3PXP");
        let same = code("github", "jo", "JBSWY3DPEHPK3PXP");
        let other = code("GitHub", "Jo", "GEZDGNBVGY3TQOJQ");
        assert_eq!(
            not_held(&[], &[a.clone(), same.clone(), other.clone()]),
            [0, 2]
        );
        assert_eq!(not_held(&[a], &[same, other]), [1]);
    }

    #[test]
    fn an_issuer_names_a_site_or_none() {
        for (issuer, site, guessed) in [
            ("Login.GitHub.com", "login.github.com", "login.github.com"),
            ("https://bank.com/x", "bank.com", "bank.com"),
            ("Acme Bank", "", "acmebank.com"),
            ("a:b", "", "a:b"),
            ("", "", ""),
            ("//", "", ""),
        ] {
            assert_eq!(issuer_site(issuer, false), site, "{issuer}");
            assert_eq!(issuer_site(issuer, true), guessed, "{issuer}");
        }
    }

    #[test]
    fn no_code_is_lost_whatever_the_user_chose() {
        let login = |id: &str, totp| Entry {
            id: id.into(),
            host: "github.com".into(),
            username: id.into(),
            totp,
            ..Entry::default()
        };
        let mine = code("GitHub", "x", "GEZDGNBVGY3TQOJQ");
        let entries = [
            login("jo", None),
            login("al", None),
            login("has", Some(mine.clone())),
        ];
        let codes = [
            code("GitHub", "jo", "JBSWY3DPEHPK3PXP"),
            code("GitHub", "", "JBSWY3DPEHPK3PXQ"),
            code("Other.com", "", "JBSWY3DPEHPK3PXR"),
            mine,
        ];
        let acts = |chosen: &[(usize, &str)]| {
            let chosen = chosen.iter().map(|(i, id)| (*i, id.to_string())).collect();
            actions(&entries, &codes, &chosen)
        };
        let new = |s: &str| Action::NewLogin(s.into());
        let jo = || Action::Attach("jo".into());
        assert_eq!(
            acts(&[]),
            [jo(), new(""), new("other.com"), Action::Nothing],
            "a bare name may be somebody else's site: none is made of it"
        );
        assert_eq!(acts(&[(1, "al")])[1], Action::Attach("al".into()));
        for no_place in ["", "has", "gone"] {
            assert_eq!(acts(&[(1, no_place)])[1], new(""));
        }
        assert_eq!(
            acts(&[(0, "al"), (2, "al")])[..],
            acts(&[])[..],
            "only where it was asked"
        );
    }

    #[test]
    fn a_login_gets_one_code() {
        let login = |id: &str| Entry {
            id: id.into(),
            host: "github.com".into(),
            username: id.into(),
            ..Entry::default()
        };
        let entries = [login("jo"), login("al")];
        let acts = |codes: &[Totp], chosen: &[(usize, &str)]| {
            let chosen = chosen.iter().map(|(i, id)| (*i, id.to_string())).collect();
            actions(&entries, codes, &chosen)
        };
        let onto = |id: &str| Action::Attach(id.into());
        let new = || Action::NewLogin(String::new());
        let any = |secret: &str| code("GitHub", "", secret);
        let (a, b) = (any("JBSWY3DPEHPK3PXP"), any("GEZDGNBVGY3TQOJQ"));
        let two = [a.clone(), b.clone()];
        assert_eq!(acts(&two, &[(0, "jo"), (1, "jo")]), [onto("jo"), new()]);
        assert_eq!(
            acts(&two, &[(0, "jo"), (1, "al")]),
            [onto("jo"), onto("al")]
        );
        // The code that is jo's by its account gets there, first or last.
        let jos = code("GitHub", "jo", "JBSWY3DPEHPK3PXQ");
        let last = [a.clone(), b.clone(), jos.clone()];
        assert_eq!(
            acts(&last, &[(0, "jo"), (1, "al")]),
            [new(), onto("al"), onto("jo")]
        );
        assert_eq!(acts(&[jos, a], &[(1, "jo")]), [onto("jo"), new()]);
    }

    #[test]
    fn issuer_with_a_dot_is_a_site() {
        assert_eq!(
            issuer_keys("login.GitHub.com").0.as_deref(),
            Some("github.com")
        );
        assert_eq!(issuer_keys("GitHub").0, None);
        assert_eq!(issuer_keys("Amazon Web Services").1, "amazonwebservices");
    }
}
