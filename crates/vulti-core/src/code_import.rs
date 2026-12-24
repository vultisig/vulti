//! Importing one-time codes from authenticator apps (docs/APP-UI.md
//! "Importing passwords"):
//!
//! * Google Authenticator's transfer codes: one or more QR codes of
//!   `otpauth-migration://offline?data=<base64 protobuf>`, each a batch of
//!   a MigrationPayload ([`parse_migration`]).
//! * Aegis's plain JSON export, 2FAS's plain `.2fas` backup, and text files
//!   with one `otpauth://` link per line (Ente Auth and others):
//!   [`parse_export`]. Encrypted exports are refused with
//!   [`Error::EncryptedCodeExport`].
//!
//! Only time-based codes import. Counter (HOTP), Steam and other kinds are
//! listed as skipped so the user can set them up by hand.
//!
//! [`plan`] then decides where each code goes: onto the login it belongs to,
//! onto a new login, or to the user to place.

use crate::error::{Error, Result};
use crate::totp::{parse_otpauth, Algorithm, Totp};
use crate::vault::Entry;
use serde_json::Value;

const DEFAULT_PERIOD: u32 = 30;

/// A code the import leaves out, and why.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Skipped {
    /// Who the code is for, as the export names it.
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
    /// Its secret or parameters do not read (MD5, an empty secret, ...).
    Unreadable,
}

/// What an export or one transfer code holds.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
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
}

impl Codes {
    fn single() -> Self {
        Self {
            batch_size: 1,
            ..Default::default()
        }
    }
}

// ---------------------------------------------------------------------------
// Google Authenticator: otpauth-migration://offline?data=...

/// Read one Google Authenticator transfer code
/// (`otpauth-migration://offline?data=...`).
pub fn parse_migration(uri: &str) -> Result<Codes> {
    let uri = uri.trim();
    let lower = uri.to_ascii_lowercase();
    if !lower.starts_with("otpauth-migration://") {
        return Err(Error::NotCodeExport);
    }
    let query = uri.split_once('?').map(|(_, q)| q).unwrap_or("");
    let data = query
        .split('&')
        .find_map(|p| p.strip_prefix("data="))
        .ok_or(Error::NotCodeExport)?;
    let bytes =
        base64_decode(&percent_decode(data).replace(' ', "+")).ok_or(Error::NotCodeExport)?;
    decode_payload(&bytes)
}

/// MigrationPayload: repeated OtpParameters otp_parameters = 1; int32
/// version = 2; batch_size = 3; batch_index = 4; batch_id = 5.
fn decode_payload(bytes: &[u8]) -> Result<Codes> {
    let mut out = Codes::single();
    let mut r = Reader(bytes);
    while let Some((field, value)) = r.field()? {
        match (field, value) {
            (1, Wire::Bytes(b)) => decode_parameters(b, &mut out)?,
            (3, Wire::Varint(n)) => out.batch_size = n as u32,
            (4, Wire::Varint(n)) => out.batch_index = n as u32,
            (5, Wire::Varint(n)) => out.batch_id = n as u32,
            _ => {}
        }
    }
    if out.batch_size == 0 {
        out.batch_size = 1;
    }
    Ok(out)
}

/// OtpParameters: bytes secret = 1; string name = 2; string issuer = 3;
/// Algorithm algorithm = 4 (1 SHA1, 2 SHA256, 3 SHA512, 4 MD5);
/// DigitCount digits = 5 (1 six, 2 eight); OtpType type = 6 (1 HOTP,
/// 2 TOTP); int64 counter = 7.
fn decode_parameters(bytes: &[u8], out: &mut Codes) -> Result<()> {
    let mut r = Reader(bytes);
    let (mut secret, mut name, mut issuer) = (Vec::new(), String::new(), String::new());
    let (mut algorithm, mut digits, mut kind) = (0u64, 0u64, 0u64);
    while let Some((field, value)) = r.field()? {
        match (field, value) {
            (1, Wire::Bytes(b)) => secret = b.to_vec(),
            (2, Wire::Bytes(b)) => name = String::from_utf8_lossy(b).into_owned(),
            (3, Wire::Bytes(b)) => issuer = String::from_utf8_lossy(b).into_owned(),
            (4, Wire::Varint(n)) => algorithm = n,
            (5, Wire::Varint(n)) => digits = n,
            (6, Wire::Varint(n)) => kind = n,
            _ => {}
        }
    }
    // The name is "Issuer:account" or the account alone.
    let (label_issuer, account) = match name.split_once(':') {
        Some((i, a)) => (i.trim().to_string(), a.trim().to_string()),
        None => (String::new(), name.trim().to_string()),
    };
    let issuer = if issuer.trim().is_empty() {
        label_issuer
    } else {
        issuer.trim().to_string()
    };
    let skip = |reason| Skipped {
        issuer: issuer.clone(),
        account: account.clone(),
        reason,
    };
    // Unspecified (0) is what older exports wrote for a time-based code.
    if kind == 1 {
        out.skipped.push(skip(SkipReason::Counter));
        return Ok(());
    }
    let algorithm = match algorithm {
        0 | 1 => Algorithm::Sha1,
        2 => Algorithm::Sha256,
        3 => Algorithm::Sha512,
        _ => {
            out.skipped.push(skip(SkipReason::Unreadable));
            return Ok(());
        }
    };
    if secret.is_empty() {
        out.skipped.push(skip(SkipReason::Unreadable));
        return Ok(());
    }
    out.codes.push(Totp {
        secret: base32::encode(base32::Alphabet::Rfc4648 { padding: false }, &secret),
        issuer,
        account,
        digits: if digits == 2 { 8 } else { 6 },
        period: DEFAULT_PERIOD,
        algorithm,
        piece: 0,
        alone: false,
        fixed: false,
    });
    Ok(())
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

/// Standard or URL-safe base64, padding optional, whitespace ignored.
fn base64_decode(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(s.len() * 3 / 4);
    let (mut acc, mut bits) = (0u32, 0u32);
    for c in s.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            b'=' => break,
            c if c.is_ascii_whitespace() => continue,
            _ => return None,
        };
        acc = (acc << 6) | u32::from(v);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    (!out.is_empty()).then_some(out)
}

fn percent_decode(s: &str) -> String {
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
    String::from_utf8_lossy(&out).into_owned()
}

// ---------------------------------------------------------------------------
// Aegis, 2FAS and otpauth:// text files

/// Read an authenticator app's export: Aegis plain JSON, a 2FAS `.2fas`
/// backup, or text with one `otpauth://` (or `otpauth-migration://`) link
/// per line. Fails with [`Error::EncryptedCodeExport`] for an encrypted
/// Aegis or 2FAS file and [`Error::NotCodeExport`] for anything else.
pub fn parse_export(data: &[u8]) -> Result<Codes> {
    let text = std::str::from_utf8(data).map_err(|_| Error::NotCodeExport)?;
    let text = text.trim_start_matches('\u{feff}').trim();
    if text.starts_with('{') {
        let json: Value = serde_json::from_str(text).map_err(|_| Error::NotCodeExport)?;
        if json.get("db").is_some() && json.get("header").is_some() {
            return parse_aegis(&json);
        }
        if json.get("services").is_some() || json.get("servicesEncrypted").is_some() {
            return parse_two_fas(&json);
        }
        return Err(Error::NotCodeExport);
    }
    parse_uri_lines(text)
}

fn str_of<'a>(v: &'a Value, key: &str) -> &'a str {
    v.get(key).and_then(Value::as_str).unwrap_or("").trim()
}

fn num_of(v: &Value, key: &str) -> Option<u64> {
    let x = v.get(key)?;
    x.as_u64().or_else(|| x.as_str()?.trim().parse().ok())
}

fn algorithm_of(name: &str) -> Option<Algorithm> {
    match name.to_ascii_uppercase().replace('-', "").as_str() {
        "" | "SHA1" => Some(Algorithm::Sha1),
        "SHA256" => Some(Algorithm::Sha256),
        "SHA512" => Some(Algorithm::Sha512),
        _ => None,
    }
}

/// One time-based code from an export's fields, or why it is skipped.
#[allow(clippy::too_many_arguments)]
fn code_from(
    kind: &str,
    secret: &str,
    issuer: &str,
    account: &str,
    algorithm: &str,
    digits: Option<u64>,
    period: Option<u64>,
    out: &mut Codes,
) {
    let skip = |reason| Skipped {
        issuer: issuer.to_string(),
        account: account.to_string(),
        reason,
    };
    match kind.to_ascii_lowercase().as_str() {
        "" | "totp" => {}
        "hotp" => return out.skipped.push(skip(SkipReason::Counter)),
        _ => return out.skipped.push(skip(SkipReason::OtherKind)),
    }
    let (Some(algorithm), Ok(mut t)) = (
        algorithm_of(algorithm),
        Totp::from_secret(secret, issuer, account),
    ) else {
        return out.skipped.push(skip(SkipReason::Unreadable));
    };
    t.algorithm = algorithm;
    t.digits = digits.map_or(6, |d| d.clamp(6, 8) as u8);
    t.period = period
        .filter(|p| *p > 0 && *p <= u64::from(u32::MAX))
        .map_or(DEFAULT_PERIOD, |p| p as u32);
    out.codes.push(t);
}

/// Aegis's export: `{"version":1,"header":{"slots":..,"params":..},
/// "db":{"version":..,"entries":[{"type":"totp","name":..,"issuer":..,
/// "info":{"secret":..,"algo":..,"digits":..,"period":..}}]}}`. Encrypted,
/// `header.slots` is a list and `db` a base64 string.
fn parse_aegis(json: &Value) -> Result<Codes> {
    let db = &json["db"];
    if db.is_string() || json["header"]["slots"].is_array() {
        return Err(Error::EncryptedCodeExport);
    }
    let entries = db["entries"].as_array().ok_or(Error::NotCodeExport)?;
    let mut out = Codes::single();
    for e in entries {
        let info = &e["info"];
        code_from(
            str_of(e, "type"),
            str_of(info, "secret"),
            str_of(e, "issuer"),
            str_of(e, "name"),
            str_of(info, "algo"),
            num_of(info, "digits"),
            num_of(info, "period"),
            &mut out,
        );
    }
    Ok(out)
}

/// 2FAS's `.2fas` backup: `{"services":[{"name":..,"secret":..,"otp":{
/// "account":..,"issuer":..,"digits":..,"period":..,"algorithm":..,
/// "tokenType":"TOTP"}}],"schemaVersion":..}`. Before schema 3 there is no
/// `tokenType` (every code is time-based) and `label` is "Issuer:Account".
/// Encrypted, `services` is empty and the codes are in `servicesEncrypted`,
/// with `reference` to check the password against.
fn parse_two_fas(json: &Value) -> Result<Codes> {
    let services = json["services"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or(&[]);
    let sealed = |key| {
        json.get(key)
            .and_then(Value::as_str)
            .is_some_and(|v| !v.trim().is_empty())
    };
    if services.is_empty() && (sealed("servicesEncrypted") || sealed("reference")) {
        return Err(Error::EncryptedCodeExport);
    }
    let mut out = Codes::single();
    for s in services {
        let otp = &s["otp"];
        let issuer = match str_of(otp, "issuer") {
            "" => str_of(s, "name"),
            i => i,
        };
        let label = str_of(otp, "label");
        let account = match str_of(otp, "account") {
            "" => label.split_once(':').map_or(label, |(_, a)| a.trim()),
            a => a,
        };
        code_from(
            str_of(otp, "tokenType"),
            str_of(s, "secret"),
            issuer,
            account,
            str_of(otp, "algorithm"),
            num_of(otp, "digits"),
            num_of(otp, "period"),
            &mut out,
        );
    }
    Ok(out)
}

/// One link per line: `otpauth://totp/..`, `otpauth://hotp/..` (skipped)
/// or `otpauth-migration://..`. Blank lines and lines that are not links
/// are ignored; a file with no link at all is not an export.
fn parse_uri_lines(text: &str) -> Result<Codes> {
    let mut out = Codes::single();
    let mut any = false;
    for line in text.lines().map(str::trim) {
        let lower = line.to_ascii_lowercase();
        if lower.starts_with("otpauth-migration://") {
            any = true;
            let batch = parse_migration(line)?;
            out.codes.extend(batch.codes);
            out.skipped.extend(batch.skipped);
        } else if lower.starts_with("otpauth://") {
            any = true;
            match parse_otpauth(line) {
                Ok(t) => out.codes.push(t),
                Err(_) => {
                    let (issuer, account) = label_of(line);
                    let reason = if lower.starts_with("otpauth://hotp/") {
                        SkipReason::Counter
                    } else if lower.starts_with("otpauth://totp/") {
                        SkipReason::Unreadable
                    } else {
                        SkipReason::OtherKind
                    };
                    out.skipped.push(Skipped {
                        issuer,
                        account,
                        reason,
                    });
                }
            }
        }
    }
    if !any {
        return Err(Error::NotCodeExport);
    }
    Ok(out)
}

/// Issuer and account from an otpauth link's label, for naming a skipped code.
fn label_of(uri: &str) -> (String, String) {
    let after = uri.split_once("://").map(|(_, r)| r).unwrap_or("");
    let label = after.split_once('/').map(|(_, r)| r).unwrap_or("");
    let label = percent_decode(label.split('?').next().unwrap_or(""));
    let issuer = uri
        .split_once('?')
        .and_then(|(_, q)| q.split('&').find_map(|p| p.strip_prefix("issuer=")))
        .map(percent_decode);
    match label.split_once(':') {
        Some((i, a)) => (issuer.unwrap_or_else(|| i.trim().into()), a.trim().into()),
        None => (issuer.unwrap_or_default(), label.trim().into()),
    }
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
        .then(|| crate::quick::normalize_host(&i).ok())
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

/// How well a login's site fits a code's issuer: 2 the same site, 1 the
/// site's name (bank.com for "Bank"), 0 not at all.
fn site_fit(host: &str, site: &Option<String>, name: &str) -> u8 {
    let Ok(root) = crate::quick::normalize_host(host) else {
        return 0;
    };
    if site.as_deref() == Some(root.as_str()) {
        return 2;
    }
    if name.is_empty() {
        return 0;
    }
    // The site's name ("bank" of bank.co.uk), any label in front of it
    // ("aws" of aws.amazon.com), or the whole root squashed ("bankcouk").
    let host = host.trim().to_ascii_lowercase();
    let front = host.strip_suffix(root.as_str()).unwrap_or("");
    let label = root.split('.').next().unwrap_or("");
    let fits = std::iter::once(label)
        .chain(front.split('.'))
        .any(|l| !l.is_empty() && squash(l) == name)
        || squash(&root) == name;
    u8::from(fits)
}

fn same_secret(a: &Totp, b: &Totp) -> bool {
    let norm = |s: &str| {
        s.chars()
            .filter(|c| !c.is_whitespace() && *c != '=')
            .collect::<String>()
            .to_ascii_uppercase()
    };
    norm(&a.secret) == norm(&b.secret)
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
    let logins: Vec<&Entry> = entries
        .iter()
        .filter(|e| !e.deleted && e.file.is_none() && e.item.is_none() && !e.host.is_empty())
        .collect();
    let mut taken: Vec<String> = Vec::new();
    codes
        .iter()
        .map(|code| {
            // A code already in the vault, on any entry: done.
            if let Some(e) = entries
                .iter()
                .find(|e| !e.deleted && e.totp.as_ref().is_some_and(|t| same_secret(t, code)))
            {
                return Placement::AlreadyThere(e.id.clone());
            }
            let (site, name) = issuer_keys(&code.issuer);
            let mut fits: Vec<(u8, &Entry)> = logins
                .iter()
                .map(|e| (site_fit(&e.host, &site, &name), *e))
                .filter(|(f, _)| *f > 0)
                .collect();
            fits.sort_by_key(|(f, _)| std::cmp::Reverse(*f));
            if fits.is_empty() {
                return Placement::NewLogin(site.unwrap_or_default());
            }
            let account = code.account.trim().to_lowercase();
            let by_account: Vec<&Entry> = fits
                .iter()
                .filter(|(_, e)| !account.is_empty() && e.username.trim().to_lowercase() == account)
                .map(|(_, e)| *e)
                .collect();
            let chosen = match (by_account.as_slice(), fits.as_slice()) {
                ([one], _) => Some(*one),
                ([], [(_, only)]) if account.is_empty() || only.username.trim().is_empty() => {
                    Some(*only)
                }
                _ => None,
            };
            match chosen {
                Some(e) if e.totp.is_none() && !taken.contains(&e.id) => {
                    taken.push(e.id.clone());
                    Placement::Attach(e.id.clone())
                }
                _ => Placement::Place(fits.iter().map(|(_, e)| e.id.clone()).collect()),
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_reads_both_alphabets_with_or_without_padding() {
        assert_eq!(base64_decode("aGk=").unwrap(), b"hi");
        assert_eq!(base64_decode("aGk").unwrap(), b"hi");
        assert_eq!(
            base64_decode("-_8").unwrap(),
            base64_decode("+/8=").unwrap()
        );
        assert!(base64_decode("a*b").is_none());
    }

    #[test]
    fn percent_decoding_keeps_a_stray_percent() {
        assert_eq!(percent_decode("a%2Bb%3D%3D"), "a+b==");
        assert_eq!(percent_decode("100%"), "100%");
        assert_eq!(percent_decode("%2"), "%2");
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
