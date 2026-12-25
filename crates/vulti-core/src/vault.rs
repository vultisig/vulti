//! Full tier: the vault key hierarchy and entry sealing.
//!
//! ```text
//! threshold ECDH result x·R (P-384) and reconstructed Shamir key k
//!   └─ wrap → vault secret m   (one threshold unlock per session)
//!               └─ entry key (P-384 + ML-KEM-768) → opens every entry
//! ```
//!
//! The keys under `m` are in [`crate::vault3`] (docs/PQ-HYBRID.md 5).
//! Because entries are sealed to a *public* key, any single locked device can
//! add an entry. The setup host creates `m`. Later full unlocks use two
//! matching shares, which can include an emergency key. Both devices in
//! a paired unlock receive full local access.

use crate::blob::FileRef;
use crate::error::{Error, Result};
use crate::group::DeviceId;
use crate::pq_identity::PqPublic;
use crate::seal3::HybridPublic;
use crate::sharing::PublicShares;
use crate::unlock::{combine, PartialUnlock};
use crate::{pq_share, seal3, vault3};
use hmac::{Hmac, KeyInit, Mac};
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::{Zeroize, Zeroizing};

const ENTRY_AAD: &[u8] = b"vulti/entry/v1";

/// Its `Debug` shows nothing of it.
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Credential {
    pub username: String,
    pub password: String,
    /// A one-time code carried into the quick tier, so a locked device can
    /// show the live code. Absent on older slots, which decode unchanged.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub totp: Option<crate::totp::Totp>,
    /// The login's notes, so a locked device can show and edit them. Empty
    /// on older slots.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub notes: String,
    /// A passkey carried into the quick tier, so a locked device can sign
    /// in with it. Absent on older slots.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub passkey: Option<crate::passkey::Passkey>,
    /// Among the logins this device's Recent holds when the store was
    /// built, so a locked Get can mark it. False on older slots.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub recent: bool,
    /// Set when this slot is one of the login's alternate sites
    /// ([`Entry::alt_hosts`]): the site the login is saved for, so it is
    /// shown, noted and edited under that site. Empty in the login's own
    /// slot and on older slots.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub home: String,
}

/// Its `Debug` shows only which entry and version it is.
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Entry {
    /// Random unique id, stable across edits. Used to merge on sync.
    pub id: String,
    /// Host the entry belongs to (empty for a pure note).
    pub host: String,
    pub username: String,
    pub password: String,
    pub notes: String,
    /// Whether devices may copy this entry into their single-device quick tier.
    pub quick: bool,
    /// Unix seconds when the entry was first created. Set once by the device
    /// that creates it and carried unchanged through edits.
    #[serde(default)]
    pub created_at: u64,
    /// Unix seconds; last writer wins on merge.
    pub updated_at: u64,
    /// A deletion marker. Kept in the log so a delete beats older edits
    /// arriving later from a device that was offline.
    #[serde(default)]
    pub deleted: bool,
    /// Set when the entry is a file: where its blob is and the key to it.
    /// A file entry has an empty host, username and password. Keep this on
    /// the deletion marker too, so every device learns which blob to drop.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub file: Option<FileRef>,
    /// A time-based one-time code attached to this entry. Present both on a
    /// login (shown under its password) and on a standalone code entry (which
    /// has an empty password). Absent on older records, which open unchanged.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub totp: Option<crate::totp::Totp>,
    /// A passkey for this site. Usually on its own entry (empty password,
    /// username = the passkey's user name); it may also sit on a login.
    /// Absent on older records, which open unchanged.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub passkey: Option<crate::passkey::Passkey>,
    /// Only on a locked save (a proposal): it is an edit of the login with
    /// this username on the same site, so once approved it may change the
    /// username and notes as well as the password. Never on an accepted
    /// entry.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub edit_of: Option<String>,
    /// The login's earlier passwords, newest first, at most
    /// [`PASSWORD_HISTORY`]. Kept in the entry itself because reconcile
    /// retires every superseded version: the log does not keep old
    /// passwords. Maintained by [`Entry::carry_password_history`]; empty
    /// on a deletion marker, on a locked save and on older records. Never
    /// copied into the quick tier, a sharing package or a decoy vault.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub password_history: Vec<PastPassword>,
    /// Set when the entry is a typed item (a card, an ID, a Wi-Fi network,
    /// a secure note, an SSH key): see [`crate::item`]. An item entry has
    /// an empty host, username and password, `quick = false` and no file.
    /// Absent on logins, files and older records, which open unchanged; a
    /// version without the field reads an item as an empty login and keeps
    /// syncing it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub item: Option<crate::item::Item>,
    /// The login page: the true sign-in address, when the user gave one
    /// (see [`crate::login_page`]). Scheme, host, path and the query
    /// parameters that only pick a page, without tokens. Opened by
    /// "Open site" in place of `https://<host>/`. Kept only in the vault:
    /// never copied into the quick tier or a sharing package. Absent on
    /// older records, which open unchanged.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub login_url: Option<String>,
    /// Retired (SPEC.md 6.28): the user found the account lost or unused
    /// and put it away, at these Unix seconds; 0 when not. A retired entry
    /// stays in the vault but leaves the list, Get, fill and health. Absent
    /// on older records.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub retired_at: u64,
    /// How the site asks for a second factor when it is not a code Vulti
    /// holds (SPEC.md 6.28): SMS, email, a security key. Absent when not
    /// known, and on older records.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub second_factor: Option<SecondFactor>,
    /// Only on a locked Edit (`edit_of`): the user left the password as the
    /// form showed it, so an Update keeps the login's own password. The
    /// locked device's copy may be out of date. Never on an accepted entry.
    #[serde(default, skip_serializing_if = "is_false")]
    pub keeps_password: bool,
    /// Only on a locked Edit (`edit_of`): the fields it changes, by name
    /// ([`EDIT_FIELDS`]). An Update sets only those and keeps the rest of
    /// the login. Empty on an edit from before this field (SPEC.md 6.20).
    /// Never on an accepted entry.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub changes: Vec<String>,
    /// Only on a locked Edit that names "note_line": one line an Update
    /// adds under the login's notes, whatever they are by then (an agent's
    /// note). `notes` carries the sender's copy with it, for a device from
    /// before this field.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub note_line: String,
    /// The login's label (SPEC.md 6.29): one of [`LABELS`] or the user's
    /// own ([`clean_label`]), set by the user or an agent; empty when not
    /// labelled yet. Absent on older
    /// records.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub label: String,
    /// Alternate sites (SPEC.md 6.32): other sites this login also signs
    /// in on (`login.microsoftonline.com` for one saved under `live.com`),
    /// each a host as [`crate::sites::normalize_host`] gives it, at most
    /// [`MAX_ALT_HOSTS`]. Get and fill on one of them find the login,
    /// under its own site. Added when the user fills the login on a site
    /// it was not saved for, and in Edit. Absent on older records; a
    /// version without the field drops it when it edits the login.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub alt_hosts: Vec<String>,
    /// Set on the save an agent's password rotation makes (SPEC.md 6.22):
    /// a new password the site has not been seen to take. Every device's
    /// Review warns that keeping it may lock the user out; it is never
    /// added as a new login; no saved login carries it. Absent elsewhere.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub agent_change: bool,
    /// When each field last changed, in Unix seconds, by name
    /// ([`crate::merge::FIELDS`]): two versions of one entry written apart
    /// merge field by field, the newer change of each winning (SPEC.md
    /// 6.34). Set by [`UnlockedVault::seal_entry`], never by the apps.
    /// Absent on older records, and on a version written by a build from
    /// before it: every field then counts as changed at `updated_at`, and
    /// the whole entry merges as it did, newest wins.
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub stamps: std::collections::BTreeMap<String, u64>,
}

/// The most alternate sites a login keeps ([`Entry::alt_hosts`]).
pub const MAX_ALT_HOSTS: usize = 12;

/// `alt` cleaned for `host`'s login: each a normalised host, none the
/// login's own site, none twice, at most [`MAX_ALT_HOSTS`] (the first
/// kept), in the order given. What is not a host is dropped.
pub fn clean_alt_hosts(host: &str, alt: &[String]) -> Vec<String> {
    let own = crate::sites::site_of_login(host).unwrap_or_default();
    let mut out: Vec<String> = Vec::new();
    for a in alt {
        let Ok(h) = crate::sites::normalize_host(a) else {
            continue;
        };
        if h != own && !out.contains(&h) && out.len() < MAX_ALT_HOSTS {
            out.push(h);
        }
    }
    out
}

fn is_false(b: &bool) -> bool {
    !*b
}

fn is_zero(n: &u64) -> bool {
    *n == 0
}

/// A login's second factor, as known (SPEC.md 6.28).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SecondFactor {
    /// One of [`SECOND_FACTOR_METHODS`].
    pub method: String,
    /// Where it goes, as the user or agent gave it: "+1 555 0142",
    /// "me@example.com", "YubiKey on keychain". May be empty.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub detail: String,
}

/// The second-factor methods, in menu order: an authenticator app (a code
/// kept elsewhere), a text message, an email, a security key, anything else.
pub const SECOND_FACTOR_METHODS: [&str; 5] = ["app", "sms", "email", "key", "other"];

/// A login's built-in labels, in menu order (SPEC.md 6.29). "other" is a
/// label too: a login an agent or the user looked at that fits none of the
/// rest, unlike one with no label yet. A label can also be the user's own
/// words ([`clean_label`]).
/// The fields a locked Edit can change (`Entry::changes`).
pub const EDIT_FIELDS: [&str; 8] = [
    "password",
    "username",
    "notes",
    "note_line",
    "totp",
    "second_factor",
    "label",
    "title",
];

/// `notes` with `line` added as its last line; as they are when they end
/// with it already, or when it is empty.
pub fn with_note_line(notes: &str, line: &str) -> String {
    let line = line.trim();
    if line.is_empty() || notes.lines().last().map(str::trim) == Some(line) {
        return notes.to_string();
    }
    let body = notes.trim_end_matches(['\n', '\r']);
    if body.is_empty() {
        line.to_string()
    } else {
        format!("{body}\n{line}")
    }
}

pub const LABELS: [&str; 11] = [
    "finance",
    "work",
    "home",
    "health",
    "shopping",
    "social",
    "entertainment",
    "travel",
    "government",
    "education",
    "other",
];

/// The built-in labels' words, as [`LABELS`].
pub const LABEL_NAMES: [&str; 11] = [
    "Finance",
    "Work",
    "Home",
    "Health",
    "Shopping",
    "Social",
    "Entertainment",
    "Travel",
    "Government",
    "Education",
    "Other",
];

/// The longest custom label, in characters.
pub const LABEL_MAX: usize = 24;

/// A label as typed, made one to store: spaces trimmed and runs of them
/// made one, control characters dropped; a built-in's key or name in any
/// case gives that built-in (`"Home"`, `"home"`: `home`); anything else is a
/// custom label, kept as typed. `Some("")`: none (no label). `None`: longer
/// than [`LABEL_MAX`].
pub fn clean_label(text: &str) -> Option<String> {
    let t = text
        .chars()
        .filter(|c| !c.is_control())
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if t.chars().count() > LABEL_MAX {
        return None;
    }
    let lower = t.to_lowercase();
    for (k, n) in LABELS.iter().zip(LABEL_NAMES) {
        if lower == *k || lower == n.to_lowercase() {
            return Some(k.to_string());
        }
    }
    Some(t)
}

/// The labels a menu or the Label sort shows, in order: the built-ins but
/// "other", then the custom labels in `in_use` (A to Z, each once whatever
/// its case), then "other".
pub fn label_menu<'a>(in_use: impl IntoIterator<Item = &'a str>) -> Vec<String> {
    // By their lower case, which is the order too; the first of each kept.
    let mut custom = std::collections::BTreeMap::new();
    for l in in_use {
        if l.is_empty() || LABELS.contains(&l) {
            continue;
        }
        custom.entry(l.to_lowercase()).or_insert(l);
    }
    let mut out: Vec<String> = LABELS[..LABELS.len() - 1]
        .iter()
        .map(|s| s.to_string())
        .collect();
    out.extend(custom.into_values().map(str::to_string));
    out.push("other".into());
    out
}

/// How many earlier passwords a login keeps.
pub const PASSWORD_HISTORY: usize = 10;

/// One earlier password of a login. Its `Debug` does not show it.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PastPassword {
    pub password: String,
    /// Unix seconds when it stopped being the login's password.
    pub replaced_at: u64,
}

impl std::fmt::Debug for Credential {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Credential").finish_non_exhaustive()
    }
}

impl std::fmt::Debug for Entry {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Entry")
            .field("id", &self.id)
            .field("updated_at", &self.updated_at)
            .field("deleted", &self.deleted)
            .finish_non_exhaustive()
    }
}

impl std::fmt::Debug for PastPassword {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PastPassword")
            .field("replaced_at", &self.replaced_at)
            .finish_non_exhaustive()
    }
}

/// Overwrites every text of the entry, what says nothing secret too: whoever
/// holds one that is no longer used wipes it with this.
impl Zeroize for Entry {
    fn zeroize(&mut self) {
        for text in [
            &mut self.id,
            &mut self.host,
            &mut self.username,
            &mut self.password,
            &mut self.notes,
            &mut self.note_line,
            &mut self.label,
        ] {
            text.zeroize();
        }
        for p in &mut self.password_history {
            p.password.zeroize();
        }
        self.password_history.clear();
        if let Some(t) = &mut self.totp {
            t.secret.zeroize();
            t.issuer.zeroize();
            t.account.zeroize();
        }
        if let Some(p) = &mut self.passkey {
            p.private_key.zeroize();
            p.credential_id.zeroize();
            p.user_handle.zeroize();
            p.rp_id.zeroize();
            p.user_name.zeroize();
            p.user_display_name.zeroize();
        }
        if let Some(i) = &mut self.item {
            i.title.zeroize();
            i.folder.zeroize();
            for (mut key, mut value) in std::mem::take(&mut i.fields) {
                key.zeroize();
                value.zeroize();
            }
        }
        if let Some(f) = &mut self.file {
            for text in [
                &mut f.key,
                &mut f.blob,
                &mut f.label,
                &mut f.name,
                &mut f.mime,
                &mut f.folder,
            ] {
                text.zeroize();
            }
        }
        if let Some(s) = &mut self.second_factor {
            s.detail.zeroize();
        }
        self.edit_of.zeroize();
        self.login_url.zeroize();
        self.alt_hosts.zeroize();
        self.changes.zeroize();
    }
}

impl Entry {
    /// Not deleted and not retired: in the list, Get, fill and health.
    pub fn is_live(&self) -> bool {
        !self.deleted && self.retired_at == 0
    }

    /// Make `self` (an edit of `previous`) carry the password history:
    /// `previous`'s history, plus `previous.password` (replaced `now`) if
    /// the password changed. Whatever history `self` already had is
    /// ignored, so an app cannot drop or invent entries by accident. An
    /// earlier password equal to the new one is left out, the list is
    /// newest first without repeats, and at most [`PASSWORD_HISTORY`] long.
    /// A file or a deletion marker has no history.
    pub fn carry_password_history(&mut self, previous: &Entry, now: u64) {
        // Only what is kept is copied, and what `self` had is wiped.
        for p in &mut self.password_history {
            p.password.zeroize();
        }
        self.password_history.clear();
        if self.deleted || self.file.is_some() {
            return;
        }
        let earlier = previous.password_history.iter();
        for (password, replaced_at) in std::iter::once((&previous.password, now))
            .chain(earlier.map(|p| (&p.password, p.replaced_at)))
        {
            if self.password_history.len() == PASSWORD_HISTORY {
                break;
            }
            if !password.is_empty()
                && *password != self.password
                && self
                    .password_history
                    .iter()
                    .all(|k| k.password != *password)
            {
                self.password_history.push(PastPassword {
                    password: password.clone(),
                    replaced_at,
                });
            }
        }
    }
}

/// What is actually sealed: the entry as JSON, plus an optional tag.
///
/// The tag is a MAC under a key derived from the vault secret, so only an
/// unlocked (two-device) session can produce it. A record with a valid tag
/// is an *authenticated* version of an entry. A record without one was
/// written by a single locked device and is only a *proposal*: it can never
/// change or delete anything by itself (see [`crate::sync`]).
#[derive(Serialize, Deserialize)]
struct Record {
    body: String,
    #[serde(default)]
    auth: Option<String>,
}

impl Drop for Record {
    fn drop(&mut self) {
        self.body.zeroize();
    }
}

/// `serde_json::from_slice`, for JSON that holds secrets. serde_json puts a
/// text with an escape in it together in a buffer of its own, which it frees
/// as it is: a password with a quote in it, notes of two lines, and the whole
/// of a [`Record`]'s body. The buffer cannot be reached, but it is one buffer,
/// kept from text to text and used from its start. So the JSON is read
/// between two texts longer than any in it: the first gives the buffer its
/// full size, so that it never grows and leaves an old one behind, and the
/// last overwrites it. JSON that is refused half-way leaves the buffer as it
/// was then.
fn from_json<T: serde::de::DeserializeOwned>(json: &[u8]) -> Result<T> {
    /// A text's length, without a copy of it.
    struct Length;
    impl serde::de::Visitor<'_> for Length {
        type Value = usize;
        fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.write_str("a text")
        }
        fn visit_str<E>(self, s: &str) -> std::result::Result<usize, E> {
            Ok(s.len())
        }
    }
    use serde::Deserializer;
    if !json.contains(&b'\\') {
        return serde_json::from_slice(json).map_err(|_| Error::Malformed);
    }
    // No text is longer than its JSON. It starts with an escape, or it would
    // not go through the buffer.
    let mut filler = br#""\n"#.to_vec();
    filler.resize(filler.len() + json.len(), b'0');
    filler.push(b'"');
    let length = 1 + json.len();
    let all = Zeroizing::new([&filler, json, &filler].concat());
    let mut read = serde_json::Deserializer::from_slice(&all);
    let fill = |read: &mut serde_json::Deserializer<_>| match read.deserialize_str(Length) {
        Ok(n) if n == length => Ok(()),
        // Something more after the value: no text of its own is this long.
        _ => Err(Error::Malformed),
    };
    fill(&mut read)?;
    let value = T::deserialize(&mut read).map_err(|_| Error::Malformed)?;
    fill(&mut read)?;
    read.end().map_err(|_| Error::Malformed)?;
    Ok(value)
}

/// `serde_json::to_vec`, for a value that holds secrets: into one buffer of
/// its full size, as one that grows leaves its old self behind unwiped.
fn to_json<T: Serialize>(value: &T) -> Result<Zeroizing<Vec<u8>>> {
    struct Count(usize);
    impl std::io::Write for Count {
        fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
            self.0 += bytes.len();
            Ok(bytes.len())
        }
        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }
    let mut size = Count(0);
    serde_json::to_writer(&mut size, value).map_err(|_| Error::Malformed)?;
    let mut out = Zeroizing::new(Vec::with_capacity(size.0));
    serde_json::to_writer(&mut *out, value).map_err(|_| Error::Malformed)?;
    Ok(out)
}

fn tag(author: &[u8; 32], body: &str) -> String {
    let mut mac = Hmac::<Sha256>::new_from_slice(author).expect("any key length is valid");
    mac.update(body.as_bytes());
    hex::encode(mac.finalize().into_bytes())
}

/// Seal a [`Record`] holding `body` to `to`'s entry key under `aad`, tagged
/// when an author key is given. `body` is wiped.
fn seal_body(
    to: &VaultPublic,
    body: String,
    author: Option<&[u8; 32]>,
    aad: &[u8],
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    let auth = author.map(|key| tag(key, &body));
    to.seal_to(&to_json(&Record { body, auth })?, aad, rng)
}

fn seal_record(
    vault: &VaultPublic,
    entry: &Entry,
    author: Option<&[u8; 32]>,
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    let body =
        String::from_utf8(std::mem::take(&mut *to_json(entry)?)).map_err(|_| Error::Malformed)?;
    seal_body(vault, body, author, ENTRY_AAD, rng)
}

/// Public vault material (docs/PQ-HYBRID.md 5.2): the hybrid entry key,
/// the wrapped vault secret and both retire keys, all derived from `m`.
/// Safe to store unencrypted and sync between devices. Byte fields are hex.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct VaultPublic {
    /// The entry key: P-384 (49) || ML-KEM-768 (1184).
    pub entry3: String,
    /// `m` wrapped under the threshold key and the Shamir key `k`.
    pub wrapped_m: String,
    /// The retire key's P-384 ECDSA half.
    pub retire_ec: p384::PublicKey,
    /// The retire key's ML-DSA-65 half (1952).
    pub retire_pq: String,
}

impl VaultPublic {
    fn new(parts: &vault3::PublicParts, wrapped_m: &[u8]) -> Self {
        Self {
            entry3: hex::encode(parts.entry.to_bytes()),
            wrapped_m: hex::encode(wrapped_m),
            retire_ec: parts.retire_ec,
            retire_pq: hex::encode(parts.retire_pq.0),
        }
    }

    pub(crate) fn entry(&self) -> Result<HybridPublic> {
        HybridPublic::from_bytes(&hex::decode(&self.entry3).map_err(|_| Error::Malformed)?)
    }

    pub(crate) fn wrapped(&self) -> Result<Vec<u8>> {
        hex::decode(&self.wrapped_m).map_err(|_| Error::Malformed)
    }

    pub(crate) fn retire_pq(&self) -> Result<PqPublic> {
        PqPublic::from_bytes(&hex::decode(&self.retire_pq).map_err(|_| Error::Malformed)?)
    }

    fn matches(&self, parts: &vault3::PublicParts) -> bool {
        self.entry().is_ok_and(|e| e == parts.entry)
            && self.retire_ec == parts.retire_ec
            && self.retire_pq().is_ok_and(|p| p == parts.retire_pq)
    }

    /// A new vault under the P-384 threshold key `group_public` and the
    /// Shamir key `k`, with an unlocked session: the dealer holds `m` at
    /// this moment. Dropping the session clears its copy of `m`.
    pub fn create(
        group_public: &p384::PublicKey,
        k: &p256::Scalar,
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        seal3::off_the_stack(|| {
            Self::create_with(vault3::Keys::random(rng)?.with_k(k), group_public, k, rng)
        })
    }

    fn create_with(
        keys: vault3::Keys,
        group_public: &p384::PublicKey,
        k: &p256::Scalar,
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        let wrapped = vault3::wrap(&keys.m, group_public, k, rng)?;
        let vault = Self::new(&keys.public(), &wrapped);
        Ok((vault, UnlockedVault::from_keys(keys)))
    }

    /// The point each device multiplies by its share to unlock.
    pub fn challenge(&self) -> Result<p384::PublicKey> {
        vault3::challenge(&self.wrapped()?)
    }

    /// Seal `plaintext` to the entry key under `aad` with the hybrid seal.
    pub(crate) fn seal_to(
        &self,
        plaintext: &[u8],
        aad: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        seal3::seal(&self.entry()?, plaintext, aad, rng)
    }

    /// The same entry and retire keys.
    pub(crate) fn same_keys(&self, other: &VaultPublic) -> bool {
        self.entry3 == other.entry3
            && self.retire_ec == other.retire_ec
            && self.retire_pq == other.retire_pq
    }

    /// Seal an entry WITHOUT unlocking, as a single locked device does when
    /// it saves a login. The result is a proposal: at the next full unlock it
    /// becomes a new entry if the site and username are new, or waits for the
    /// user to confirm if it would change an existing entry.
    pub fn seal_entry(&self, entry: &Entry, rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        seal_record(self, entry, None, rng)
    }

    /// Complete a full unlock: `threshold` verified partials give `x·R`,
    /// the members' `k_j` give `k`, and both open `m`.
    pub fn unlock(
        &self,
        shares: &PublicShares,
        partials: &[PartialUnlock],
        ks: &[(DeviceId, p256::Scalar)],
    ) -> Result<UnlockedVault> {
        seal3::off_the_stack(|| self.unlock_with(shares, partials, ks))
    }

    fn unlock_with(
        &self,
        shares: &PublicShares,
        partials: &[PartialUnlock],
        ks: &[(DeviceId, p256::Scalar)],
    ) -> Result<UnlockedVault> {
        let wrapped = self.wrapped()?;
        let x_r = combine(shares, &vault3::challenge(&wrapped)?, partials)?;
        let mut k = pq_share::interpolate(ks)?;
        let m = vault3::unwrap(&wrapped, &x_r, &k, &shares.group_public);
        let keys = m.and_then(vault3::Keys::from_m).map(|keys| keys.with_k(&k));
        k.zeroize();
        UnlockedVault::checked(keys?, self)
    }

    /// Restore on a new device (docs/SPEC.md 6.27): open the wrapped `m` of
    /// a backup's public part with two shares of the vault held here (its
    /// two keys, `emergency::restore_pair`), each with its `k_j`, and
    /// rebuild the vault's public material from it. The AEAD on the wrap is
    /// the check: [`Error::OtherVault`] if it does not open.
    pub fn restore(
        a: &crate::sharing::KeyShare,
        b: &crate::sharing::KeyShare,
        wrapped_m: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        seal3::off_the_stack(|| Self::restore_with(a, b, wrapped_m, rng))
    }

    fn restore_with(
        a: &crate::sharing::KeyShare,
        b: &crate::sharing::KeyShare,
        wrapped_m: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        let r = vault3::challenge(wrapped_m).map_err(|_| Error::OtherVault)?;
        let partials = [
            crate::unlock::partial_unlock(a, &r, rng)?,
            crate::unlock::partial_unlock(b, &r, rng)?,
        ];
        let x_r = combine(&a.public, &r, &partials)?;
        let ks = [
            (a.id, a.pq.ok_or(Error::OtherVault)?),
            (b.id, b.pq.ok_or(Error::OtherVault)?),
        ];
        let mut k = pq_share::interpolate(&ks)?;
        let m = vault3::unwrap(wrapped_m, &x_r, &k, &a.public.group_public)
            .map_err(|_| Error::OtherVault);
        let keys = m.and_then(vault3::Keys::from_m).map(|keys| keys.with_k(&k));
        k.zeroize();
        let keys = keys?;
        let vault = Self::new(&keys.public(), wrapped_m);
        Ok((vault, UnlockedVault::from_keys(keys)))
    }
}

/// An unlocked session. Holds the vault's keys in memory; drop it to lock.
pub struct UnlockedVault {
    keys: Box<vault3::Keys>,
    /// Records already opened, by the SHA-256 of their sealed bytes (their
    /// record id), with whether they were authenticated. A record never
    /// changes, so reading the vault again opens only the new ones: each
    /// open costs a hybrid open, which with a big vault made every save
    /// slow. Wiped when forgotten, at the latest when the session ends.
    opened: std::sync::Mutex<Opened>,
}

type Opened = std::collections::HashMap<[u8; 32], (Zeroizing<Entry>, bool)>;

/// A retirement's signature: ECDSA P-384 and ML-DSA-65 over the same
/// message.
pub(crate) struct RetireSig(
    pub p384::ecdsa::Signature,
    pub Box<[u8; crate::pq_identity::SIG_LEN]>,
);

impl UnlockedVault {
    fn from_keys(keys: vault3::Keys) -> Self {
        Self {
            keys: Box::new(keys),
            opened: Default::default(),
        }
    }

    /// Sign `message` with the retire key.
    pub(crate) fn sign_retirement(
        &self,
        message: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<RetireSig> {
        use p384::ecdsa::signature::Signer;
        Ok(RetireSig(
            self.keys.retire_ec.sign(message),
            Box::new(
                self.keys
                    .retire_pq
                    .sign_in(vault3::RETIRE_CONTEXT, message, rng)?,
            ),
        ))
    }

    /// What a co-signer with id [id] holds of [entries] (docs/SPEC.md
    /// 6.35): its piece of each split code, by entry id, with the issuer
    /// and account dropped, so it holds no site or name. A code kept on
    /// one device (`alone`) and a card's CVV give none.
    pub fn cosigner_pieces(
        &self,
        entries: &[Entry],
        id: u8,
    ) -> Result<Vec<(String, crate::totp::Totp)>> {
        if !crate::cosign::is_cosigner(id) {
            return Err(Error::BadDeviceId);
        }
        Ok(entries
            .iter()
            .filter(|e| !e.deleted)
            .filter_map(|e| {
                let t = e.totp.as_ref().filter(|t| !t.alone && !t.fixed)?;
                let mut piece = t.piece_for(id, &self.keys.codes).ok()?;
                piece.issuer.zeroize();
                piece.account.zeroize();
                Some((e.id.clone(), piece))
            })
            .collect())
    }

    /// What device [me] (its roster id) puts in its quick store: [entries]
    /// with each one-time code replaced by that device's piece of it, so a
    /// code shows only with a second device's piece (SPEC.md 6.23). A code
    /// the user keeps on one device alone (`alone`) stays whole; one whose
    /// secret does not decode is left out.
    pub fn code_pieces(&self, entries: &[Entry], me: u8) -> Result<Vec<Entry>> {
        if me == 0 {
            return Err(Error::BadOtpauth);
        }
        Ok(entries
            .iter()
            .map(|e| {
                let mut e = e.clone();
                if let Some(t) = e.totp.take() {
                    e.totp = if t.alone { Some(t) } else { self.piece(t, me) };
                }
                // A card: its CVV goes in as this device's piece, like a
                // code, and its PIN not at all (SPEC.md 6.24).
                if let Some(item) = e.item.as_mut().filter(|i| i.kind == crate::item::CARD) {
                    let mut cvv = item.fields.remove("cvv").unwrap_or_default();
                    item.fields.remove("pin").zeroize();
                    e.totp = crate::totp::Totp::fixed_value(&cvv).and_then(|t| self.piece(t, me));
                    cvv.zeroize();
                }
                e
            })
            .collect())
    }

    /// Device [me]'s piece of `code`, whose own secret is wiped.
    fn piece(&self, mut code: crate::totp::Totp, me: u8) -> Option<crate::totp::Totp> {
        let piece = code.piece_for(me, &self.keys.codes).ok();
        code.secret.zeroize();
        piece
    }

    /// A session of `vault` from `keys`, if they are its keys.
    fn checked(keys: vault3::Keys, vault: &VaultPublic) -> Result<Self> {
        if !vault.matches(&keys.public()) {
            return Err(Error::Decrypt);
        }
        Ok(Self::from_keys(keys))
    }

    /// Create this vault's decoy vault: an ordinary vault under the same
    /// threshold key, which any two of the devices can unlock like this
    /// one, and which this vault's unlocked session can also open on its
    /// own ([`Self::open_decoy`]) to decide what the decoy holds. The
    /// decoy's `m` comes from this one's, wrapped under the same `x` and
    /// the `k` this session learned when it was made or unlocked. Create it
    /// once and give every device the same result.
    pub fn create_decoy(
        &self,
        group_public: &p384::PublicKey,
        rng: &mut impl CryptoRng,
    ) -> Result<VaultPublic> {
        let k = self.keys.k.ok_or(Error::Malformed)?;
        Ok(VaultPublic::create_with(self.keys.decoy()?, group_public, &k, rng)?.0)
    }

    /// An unlocked session of this vault's decoy vault, without a second
    /// device. Fails if `decoy` is not this vault's decoy.
    pub fn open_decoy(&self, decoy: &VaultPublic) -> Result<UnlockedVault> {
        Self::checked(self.keys.decoy()?, decoy)
    }

    /// Seal an authenticated version of an entry. Use this for every save,
    /// edit and delete made while unlocked.
    pub fn seal_entry(
        &self,
        vault: &VaultPublic,
        entry: &Entry,
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        // The fields it changes from this session's newest version of the
        // entry are stamped with its time; the rest keep theirs.
        self.seal_exact(vault, &Zeroizing::new(self.stamped(entry)), rng)
    }

    /// `entry` with its change times, as [`Self::seal_entry`] seals it.
    pub(crate) fn stamped(&self, entry: &Entry) -> Entry {
        let previous = self.cached_version(&entry.id).map(Zeroizing::new);
        crate::merge::stamped(entry, previous.as_deref())
    }

    /// This session's newest authenticated version of entry `id`, among
    /// the records it has read. Of two with one date, the one with the
    /// higher record id, as every device reads the log (`sync`).
    fn cached_version(&self, id: &str) -> Option<Entry> {
        self.cache()
            .iter()
            .filter(|(_, (e, authenticated))| *authenticated && e.id == id)
            .max_by_key(|(record, (e, _))| (e.updated_at, *record))
            .map(|(_, (e, _))| Entry::clone(e))
    }

    /// [`Self::seal_entry`] with its change times as given: a merge of
    /// versions ([`crate::merge`]) keeps each field's own.
    pub(crate) fn seal_exact(
        &self,
        vault: &VaultPublic,
        entry: &Entry,
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        let mut entry = Zeroizing::new(crate::merge::compact(entry.clone()));
        // A quick store's piece of a code is never the code: writing one
        // would lose the secret (SPEC.md 6.23).
        if entry.totp.as_ref().is_some_and(|t| t.piece != 0) {
            return Err(Error::BadOtpauth);
        }
        if entry.deleted && (!entry.password_history.is_empty() || entry.login_url.is_some()) {
            // A deletion marker stays in the log for ever: it carries no
            // earlier passwords and no login page.
            for p in &mut entry.password_history {
                p.password.zeroize();
            }
            entry.password_history.clear();
            entry.login_url.zeroize();
            entry.login_url = None;
        }
        seal_record(vault, &entry, Some(&self.keys.author), rng)
    }

    fn open_body(&self, sealed: &[u8], aad: &[u8]) -> Result<Record> {
        let mut json = self.open_sealed(sealed, aad)?;
        let record = from_json::<Record>(&json);
        json.zeroize();
        record
    }

    fn verify(&self, body: &str, tag: &str) -> Result<()> {
        let tag = hex::decode(tag).map_err(|_| Error::Malformed)?;
        let mut mac =
            Hmac::<Sha256>::new_from_slice(&self.keys.author).expect("any key length is valid");
        mac.update(body.as_bytes());
        mac.verify_slice(&tag).map_err(|_| Error::Decrypt)
    }

    /// Decrypt a record. The flag is `true` if an unlocked session wrote it.
    /// A record carrying a tag that does not verify is rejected outright.
    pub fn open_record(&self, sealed: &[u8]) -> Result<(Entry, bool)> {
        let record = self.open_body(sealed, ENTRY_AAD)?;
        let authenticated = match &record.auth {
            None => false,
            Some(tag) => {
                self.verify(&record.body, tag)?;
                true
            }
        };
        let entry = from_json(record.body.as_bytes())?;
        Ok((entry, authenticated))
    }

    /// Open something sealed to this vault's entry key under `aad` (the
    /// activity box, `crate::activity`).
    pub(crate) fn open_sealed(&self, sealed: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
        seal3::open(&self.keys.entry, sealed, aad)
    }

    /// Seal `plaintext` for this device's own disk under `label`: only an
    /// unlocked session of this vault opens it ([`Self::open_local`]).
    /// XChaCha20-Poly1305 under a key derived from the author key; the
    /// output is a random 24-byte nonce, then the ciphertext.
    pub fn seal_local(&self, label: &[u8], plaintext: &[u8], rng: &mut impl CryptoRng) -> Vec<u8> {
        use chacha20poly1305::aead::{Aead, KeyInit, Payload};
        let mut key = self.derived_key(&[b"vulti/local/v1/".as_slice(), label].concat());
        let cipher = chacha20poly1305::XChaCha20Poly1305::new((&key).into());
        key.zeroize();
        let mut nonce = [0u8; 24];
        rng.fill_bytes(&mut nonce);
        let body = cipher
            .encrypt(
                (&nonce).into(),
                Payload {
                    msg: plaintext,
                    aad: label,
                },
            )
            .expect("encryption of a slice cannot fail");
        [nonce.as_slice(), &body].concat()
    }

    /// Open what [`Self::seal_local`] sealed under the same `label`.
    pub fn open_local(&self, label: &[u8], sealed: &[u8]) -> Result<Vec<u8>> {
        use chacha20poly1305::aead::{Aead, KeyInit, Payload};
        if sealed.len() < 24 {
            return Err(Error::Malformed);
        }
        let (nonce, body) = sealed.split_at(24);
        let mut key = self.derived_key(&[b"vulti/local/v1/".as_slice(), label].concat());
        let cipher = chacha20poly1305::XChaCha20Poly1305::new((&key).into());
        key.zeroize();
        cipher
            .decrypt(
                nonce.into(),
                Payload {
                    msg: body,
                    aad: label,
                },
            )
            .map_err(|_| Error::Decrypt)
    }

    /// A 32-byte key for `label` that only an unlocked session of this
    /// vault can compute (derived from the author key, never stored).
    pub(crate) fn derived_key(&self, label: &[u8]) -> [u8; 32] {
        Sha256::new()
            .chain_update(label)
            .chain_update(self.keys.author)
            .finalize()
            .into()
    }

    fn cosign_mac(&self, request: &[u8]) -> Hmac<Sha256> {
        let mut key = self.derived_key(b"vulti/cosign-request/v1");
        let mut mac = Hmac::<Sha256>::new_from_slice(&key).expect("any key length is valid");
        key.zeroize();
        mac.update(request);
        mac
    }

    /// Shows another device of the owner that this one has the vault open:
    /// a tag over `request` that a locked device cannot make (docs/SPEC.md
    /// 6.35, adding a co-signer over a link).
    pub fn cosign_proof(&self, request: &[u8]) -> [u8; 32] {
        self.cosign_mac(request).finalize().into_bytes().into()
    }

    /// Whether `proof` is [`Self::cosign_proof`] of `request`.
    pub fn cosign_proof_ok(&self, request: &[u8], proof: &[u8]) -> bool {
        self.cosign_mac(request).verify_slice(proof).is_ok()
    }

    /// [`Self::open_record`], from the session's cache when this record was
    /// opened before. After a full read of the log the cache is trimmed to
    /// the records just read ([`Self::trim_opened`]).
    pub(crate) fn open_record_cached(&self, sealed: &[u8]) -> Result<(Entry, bool)> {
        let id: [u8; 32] = Sha256::digest(sealed).into();
        if let Some((entry, authenticated)) = self.cache().get(&id) {
            return Ok((Entry::clone(entry), *authenticated));
        }
        let (entry, authenticated) = self.open_record(sealed)?;
        let kept = Zeroizing::new(entry.clone());
        self.cache().insert(id, (kept, authenticated));
        Ok((entry, authenticated))
    }

    /// Forget opened records that are no longer in the log (retired ones).
    pub(crate) fn trim_opened(&self, live: &std::collections::HashSet<[u8; 32]>) {
        self.cache().retain(|id, _| live.contains(id));
    }

    fn cache(&self) -> std::sync::MutexGuard<'_, Opened> {
        self.opened.lock().unwrap_or_else(|p| p.into_inner())
    }

    pub fn open_entry(&self, sealed: &[u8]) -> Result<Entry> {
        Ok(self.open_record(sealed)?.0)
    }

    /// True if `vault` is the vault this session unlocked.
    pub(crate) fn owns(&self, vault: &VaultPublic) -> bool {
        vault.entry().is_ok_and(|e| e == self.keys.entry.public())
    }

    /// Seal `body` like an authenticated record (sealed to the entry key,
    /// tagged with the author key) but under `aad`, so it can never be
    /// taken for a record. Only an unlocked session can write one. Used for
    /// backups ([`crate::backup`]).
    pub(crate) fn seal_authored(
        &self,
        vault: &VaultPublic,
        body: String,
        aad: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        seal_body(vault, body, Some(&self.keys.author), aad, rng)
    }

    /// Open what [`Self::seal_authored`] wrote. Fails unless it was sealed
    /// to this vault and its tag verifies.
    pub(crate) fn open_authored(&self, sealed: &[u8], aad: &[u8]) -> Result<String> {
        let mut record = self.open_body(sealed, aad)?;
        self.verify(&record.body, record.auth.as_deref().ok_or(Error::Decrypt)?)?;
        Ok(std::mem::take(&mut record.body))
    }
}

impl Drop for UnlockedVault {
    fn drop(&mut self) {
        // The keys wipe themselves (`vault3::Keys`), as do the entries.
        self.cache().clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// [`from_json`] takes and refuses exactly what serde_json does.
    #[test]
    fn from_json_is_serde_json() {
        let entry = Entry {
            id: "a".into(),
            password: "q\"\\\u{1}é\u{1F511}\n".into(),
            notes: "two\nlines".into(),
            ..Entry::default()
        };
        let whole = serde_json::to_string(&entry).unwrap();
        let mut cases: Vec<Vec<u8>> = (0..=whole.len())
            .filter(|&n| whole.is_char_boundary(n))
            .map(|n| whole.as_bytes()[..n].to_vec())
            .collect();
        for i in 0..whole.len() {
            for b in [b'"', b'\\', b'}', b',', b'0', 0xff] {
                let mut c = whole.as_bytes().to_vec();
                c[i] = b;
                cases.push(c);
            }
        }
        // What the texts around the JSON must not make good, or be taken for.
        for tail in [
            "\"", "\"\\n", ",\"\\n\"", " \t\n", "x", "}", "\"\\n0\"", "\\",
        ] {
            cases.push(format!("{whole}{tail}").into_bytes());
            cases.push(format!("{tail}{whole}").into_bytes());
        }
        for n in 0..40 {
            cases.push(format!("{whole}\"\\n{}\"", "0".repeat(whole.len() + n)).into_bytes());
        }
        let mut good = 0;
        for c in &cases {
            let plain = serde_json::from_slice::<Entry>(c).ok();
            good += plain.is_some() as usize;
            assert_eq!(from_json::<Entry>(c).ok(), plain, "{}", hex::encode(c));
        }
        assert!(
            good > 100 && good < cases.len() / 2,
            "{good} of {}",
            cases.len()
        );
    }

    /// Labels come from every device of the vault: many must not stall a menu.
    #[test]
    fn a_label_menu_of_many_labels_is_quick() {
        let labels: Vec<String> = (0..40_000)
            .flat_map(|i| [format!("Label {i}"), format!("lABEL {i}")])
            .collect();
        let start = std::time::Instant::now();
        let menu = label_menu(labels.iter().map(String::as_str));
        assert!(start.elapsed().as_secs() < 5, "{:?}", start.elapsed());
        assert_eq!(menu.len(), LABELS.len() + 40_000);
        assert_eq!(menu[LABELS.len() - 1], "Label 0");
        assert_eq!(menu.last().unwrap(), "other");
    }
}
