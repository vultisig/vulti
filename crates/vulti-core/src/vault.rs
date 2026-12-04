//! Full tier: the vault key hierarchy and entry sealing.
//!
//! ```text
//! threshold key P (2-of-3, never assembled)
//!   └─ wraps → vault entry key e   (one threshold unlock per session)
//!                └─ opens → every entry, each sealed to E = e·G
//! ```
//!
//! Because entries are sealed to a *public* key, any single locked device can
//! add an entry. Reading entries requires `e`, which requires two devices.

use crate::blob::FileRef;
use crate::error::{Error, Result};
use crate::group::{hash_to_scalar, pk, DeviceId};
use crate::pq_identity::PqPublic;
use crate::seal3::HybridPublic;
use crate::sharing::PublicShares;
use crate::unlock::{combine, PartialUnlock};
use crate::{pq_share, seal, seal3, vault3};
use hmac::{Hmac, Mac};
use p256::ecdsa::SigningKey;
use p256::elliptic_curve::{Field, PrimeField};
use p256::{ProjectivePoint, PublicKey, Scalar};
use p384::NistP384;
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::Zeroize;

const WRAP_AAD: &[u8] = b"vulti/vault-key/v1";
const ENTRY_AAD: &[u8] = b"vulti/entry/v1";

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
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
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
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
    /// (see [`crate::login_page`]). Scheme, host and path only. Opened by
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
pub const EDIT_FIELDS: [&str; 7] = [
    "password",
    "username",
    "notes",
    "note_line",
    "totp",
    "second_factor",
    "label",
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
    let mut custom: Vec<String> = Vec::new();
    for l in in_use {
        if l.is_empty() || LABELS.contains(&l) {
            continue;
        }
        if !custom.iter().any(|c| c.to_lowercase() == l.to_lowercase()) {
            custom.push(l.to_string());
        }
    }
    custom.sort_by_key(|c| c.to_lowercase());
    let mut out: Vec<String> = LABELS[..LABELS.len() - 1]
        .iter()
        .map(|s| s.to_string())
        .collect();
    out.extend(custom);
    out.push("other".into());
    out
}

/// How many earlier passwords a login keeps.
pub const PASSWORD_HISTORY: usize = 10;

/// One earlier password of a login.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PastPassword {
    pub password: String,
    /// Unix seconds when it stopped being the login's password.
    pub replaced_at: u64,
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
        let mut history = previous.password_history.clone();
        if !previous.password.is_empty() && previous.password != self.password {
            history.insert(
                0,
                PastPassword {
                    password: previous.password.clone(),
                    replaced_at: now,
                },
            );
        }
        let mut seen = std::collections::BTreeSet::new();
        history.retain(|p| {
            !p.password.is_empty() && p.password != self.password && seen.insert(p.password.clone())
        });
        history.truncate(PASSWORD_HISTORY);
        if self.deleted || self.file.is_some() {
            history.clear();
        }
        self.password_history = history;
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

fn author_key(entry_secret: &Scalar) -> [u8; 32] {
    let mut bytes = entry_secret.to_repr();
    let key = Sha256::new()
        .chain_update(b"vulti/author-key/v1")
        .chain_update(bytes)
        .finalize();
    bytes.zeroize();
    key.into()
}

/// The key the code pieces' coefficients come from (SPEC.md 6.23): known to
/// every unlocked device of the vault, so all make the same pieces.
fn code_piece_key(entry_secret: &Scalar) -> [u8; 32] {
    let mut bytes = entry_secret.to_repr();
    let key = Sha256::new()
        .chain_update(b"vulti/code-piece-key/v1")
        .chain_update(bytes)
        .finalize();
    bytes.zeroize();
    key.into()
}

fn tag(author: &[u8; 32], body: &str) -> String {
    let mut mac = Hmac::<Sha256>::new_from_slice(author).expect("any key length is valid");
    mac.update(body.as_bytes());
    hex::encode(mac.finalize().into_bytes())
}

/// Seal a [`Record`] holding `body` to `to`'s entry key under `aad`, tagged
/// when an author key is given.
fn seal_body(
    to: &VaultPublic,
    body: String,
    author: Option<&[u8; 32]>,
    aad: &[u8],
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    let auth = author.map(|key| tag(key, &body));
    let mut json = serde_json::to_vec(&Record { body, auth }).map_err(|_| Error::Malformed)?;
    let out = to.seal_to(&json, aad, rng);
    json.zeroize();
    out
}

fn seal_record(
    vault: &VaultPublic,
    entry: &Entry,
    author: Option<&[u8; 32]>,
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    let body = serde_json::to_string(entry).map_err(|_| Error::Malformed)?;
    seal_body(vault, body, author, ENTRY_AAD, rng)
}

/// The key that authorises removing records from a version 1 vault log. It
/// is derived from the entry secret, so only an unlocked (two-device)
/// session has it: a single device can add records but never remove or
/// replace them.
fn retire_key(entry_secret: &Scalar) -> Result<SigningKey> {
    let mut bytes = entry_secret.to_repr();
    let s = hash_to_scalar(b"vulti/retire-key/v1", &[&bytes]);
    bytes.zeroize();
    SigningKey::from_bytes(&s.to_repr()).map_err(|_| Error::Malformed)
}

/// Public material of a version 1 vault (P-256).
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct VaultV1 {
    /// Entries are sealed to this key.
    pub entry_public: PublicKey,
    /// The matching private key, sealed to the threshold key.
    pub wrapped_entry_secret: Vec<u8>,
    /// Verifies that a record was retired by an unlocked session.
    pub retire_public: PublicKey,
}

/// Public material of a version 3 vault (docs/PQ-HYBRID.md 5.2): the
/// hybrid entry key, the wrapped vault secret and both retire keys, all
/// derived from `m`. Byte fields are hex.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct VaultV3 {
    /// The entry key: P-384 (49) || ML-KEM-768 (1184).
    pub entry3: String,
    /// `m` wrapped under the threshold key and the Shamir key `k`.
    pub wrapped_m: String,
    /// The retire key's P-384 ECDSA half.
    pub retire_ec: p384::PublicKey,
    /// The retire key's ML-DSA-65 half (1952).
    pub retire_pq: String,
}

impl VaultV3 {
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
}

/// Public vault material. Safe to store unencrypted and sync between
/// devices. A version 3 vault (post-quantum) or a version 1 vault (P-256,
/// kept only until the owner's vault is migrated: docs/PQ-HYBRID.md 8).
/// Serialised untagged, so a version 1 vault reads and writes exactly as
/// before.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(untagged)]
pub enum VaultPublic {
    V3(VaultV3),
    V1(VaultV1),
}

/// A vault's threshold key: P-256 (version 1) or P-384 (version 3).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GroupPublic {
    V1(PublicKey),
    V3(p384::PublicKey),
}

/// The unlock challenge: the point each device multiplies by its share.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Challenge {
    V1(PublicKey),
    V3(p384::PublicKey),
}

impl Challenge {
    /// X9.63 uncompressed: 65 bytes (P-256) or 97 (P-384).
    pub fn to_bytes(&self) -> Vec<u8> {
        use p256::elliptic_curve::sec1::ToSec1Point;
        match self {
            Self::V1(p) => p.to_sec1_point(false).as_bytes().to_vec(),
            Self::V3(p) => p.to_sec1_point(false).as_bytes().to_vec(),
        }
    }
}

impl VaultPublic {
    /// Create the entry key and wrap it to the threshold key. Run once at
    /// vault setup; the creating device forgets the secret when this returns.
    pub fn create(group_public: &PublicKey, rng: &mut impl CryptoRng) -> Result<Self> {
        Ok(Self::create_unlocked(group_public, rng)?.0)
    }

    /// Like [`Self::create`], but also returns an unlocked session, so the
    /// device that creates the vault can open it straight after setup
    /// without a second device. This grants nothing new: the creating device
    /// necessarily holds the entry secret at the moment it generates it. It
    /// is gone again as soon as the returned session is dropped.
    pub fn create_unlocked(
        group_public: &PublicKey,
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        Self::create_with(Scalar::random(&mut *rng), group_public, rng)
    }

    fn create_with(
        secret: Scalar,
        group_public: &PublicKey,
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        let unlocked = UnlockedVault::new(secret)?;
        let mut bytes = secret.to_repr();
        let wrapped = seal::seal(group_public, &bytes, WRAP_AAD, rng);
        bytes.zeroize();
        let retire_public = match &unlocked.keys {
            Keys::V1 { retire, .. } => PublicKey::from(retire.verifying_key()),
            Keys::V3(_) => unreachable!("made as version 1 above"),
        };
        let vault = Self::V1(VaultV1 {
            entry_public: pk(ProjectivePoint::GENERATOR * secret)?,
            wrapped_entry_secret: wrapped?,
            retire_public,
        });
        Ok((vault, unlocked))
    }

    /// A version 3 vault (docs/PQ-HYBRID.md 5.2) under the P-384 threshold
    /// key `group_public` and the Shamir key `k`, with an unlocked session:
    /// the dealer holds `m` at this moment anyway.
    pub fn create_v3(
        group_public: &p384::PublicKey,
        k: &p256::Scalar,
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        Self::create_v3_with(vault3::Keys::random(rng)?.with_k(k), group_public, k, rng)
    }

    fn create_v3_with(
        keys: vault3::Keys,
        group_public: &p384::PublicKey,
        k: &p256::Scalar,
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        let wrapped = vault3::wrap(&keys.m, group_public, k, rng)?;
        let vault = Self::V3(VaultV3::new(&keys.public(), &wrapped));
        Ok((vault, UnlockedVault::from_keys(Keys::V3(Box::new(keys)))))
    }

    /// Whether this is a version 3 vault.
    pub fn is_v3(&self) -> bool {
        matches!(self, Self::V3(_))
    }

    /// The version 1 material; [`Error::Malformed`] for a version 3 vault.
    pub fn v1(&self) -> Result<&VaultV1> {
        match self {
            Self::V1(v) => Ok(v),
            Self::V3(_) => Err(Error::Malformed),
        }
    }

    /// The version 3 material; [`Error::Malformed`] for a version 1 vault.
    pub fn v3(&self) -> Result<&VaultV3> {
        match self {
            Self::V3(v) => Ok(v),
            Self::V1(_) => Err(Error::Malformed),
        }
    }

    /// The point each device must multiply by its share to unlock.
    pub fn challenge(&self) -> Result<Challenge> {
        match self {
            Self::V1(v) => Ok(Challenge::V1(seal::ephemeral_of(&v.wrapped_entry_secret)?)),
            Self::V3(v) => Ok(Challenge::V3(vault3::challenge(&v.wrapped()?)?)),
        }
    }

    /// The version 1 challenge.
    pub fn unlock_challenge(&self) -> Result<PublicKey> {
        seal::ephemeral_of(&self.v1()?.wrapped_entry_secret)
    }

    /// Seal `plaintext` to the entry key under `aad`: ECIES (version 1) or
    /// the hybrid seal (version 3).
    pub(crate) fn seal_to(
        &self,
        plaintext: &[u8],
        aad: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        match self {
            Self::V1(v) => seal::seal(&v.entry_public, plaintext, aad, rng),
            Self::V3(v) => seal3::seal(&v.entry()?, plaintext, aad, rng),
        }
    }

    /// The same entry and retire keys.
    pub(crate) fn same_keys(&self, other: &VaultPublic) -> bool {
        match (self, other) {
            (Self::V1(a), Self::V1(b)) => {
                a.entry_public == b.entry_public && a.retire_public == b.retire_public
            }
            (Self::V3(a), Self::V3(b)) => {
                a.entry3 == b.entry3 && a.retire_ec == b.retire_ec && a.retire_pq == b.retire_pq
            }
            _ => false,
        }
    }

    /// Seal an entry WITHOUT unlocking, as a single locked device does when
    /// it saves a login. The result is a proposal: at the next full unlock it
    /// becomes a new entry if the site and username are new, or waits for the
    /// user to confirm if it would change an existing entry.
    pub fn seal_entry(&self, entry: &Entry, rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        seal_record(self, entry, None, rng)
    }

    /// Complete a full unlock of a version 1 vault from `threshold`
    /// verified partials.
    pub fn unlock(
        &self,
        shares: &PublicShares,
        partials: &[PartialUnlock],
    ) -> Result<UnlockedVault> {
        let v = self.v1()?;
        let shared = combine(shares, &self.unlock_challenge()?, partials)?;
        let mut bytes = seal::open_with_shared(
            &shared,
            &shares.group_public,
            &v.wrapped_entry_secret,
            WRAP_AAD,
        )?;
        let repr: [u8; 32] = bytes.as_slice().try_into().map_err(|_| Error::Malformed)?;
        bytes.zeroize();
        let secret =
            Option::<Scalar>::from(Scalar::from_repr(repr.into())).ok_or(Error::Malformed)?;
        UnlockedVault::checked(secret, self)
    }

    /// Complete a full unlock of a version 3 vault: `threshold` verified
    /// partials give `x·R`, the members' `k_j` give `k`, and both open `m`.
    pub fn unlock_v3(
        &self,
        shares: &PublicShares<NistP384>,
        partials: &[PartialUnlock<NistP384>],
        ks: &[(DeviceId, p256::Scalar)],
    ) -> Result<UnlockedVault> {
        let v = self.v3()?;
        let wrapped = v.wrapped()?;
        let x_r = combine(shares, &vault3::challenge(&wrapped)?, partials)?;
        let mut k = pq_share::interpolate(ks)?;
        let m = vault3::unwrap(&wrapped, &x_r, &k, &shares.group_public);
        let keys = m.and_then(vault3::Keys::from_m).map(|keys| keys.with_k(&k));
        k.zeroize();
        UnlockedVault::checked_v3(keys?, self)
    }
}

impl VaultPublic {
    /// Restore on a new device (docs/SPEC.md 6.27): open the entry key
    /// `wrapped_entry_secret` (from a backup's public part) with two shares
    /// of the vault held here (its two keys, `emergency::restore_pair`),
    /// and rebuild the vault's public material from it (the entry and
    /// retire keys follow from the secret). The AEAD on the wrapped key is
    /// the check: [`Error::OtherVault`] if it does not open.
    pub fn restore(
        a: &crate::sharing::KeyShare,
        b: &crate::sharing::KeyShare,
        wrapped_entry_secret: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<(Self, UnlockedVault)> {
        let shares: &PublicShares = &a.public;
        let ephemeral = seal::ephemeral_of(wrapped_entry_secret).map_err(|_| Error::OtherVault)?;
        let partials = [
            crate::unlock::partial_unlock(a, &ephemeral, rng)?,
            crate::unlock::partial_unlock(b, &ephemeral, rng)?,
        ];
        let shared = combine(shares, &ephemeral, &partials)?;
        let mut bytes = seal::open_with_shared(
            &shared,
            &shares.group_public,
            wrapped_entry_secret,
            WRAP_AAD,
        )
        .map_err(|_| Error::OtherVault)?;
        let repr: [u8; 32] = bytes.as_slice().try_into().map_err(|_| Error::Malformed)?;
        bytes.zeroize();
        let secret =
            Option::<Scalar>::from(Scalar::from_repr(repr.into())).ok_or(Error::Malformed)?;
        let unlocked = UnlockedVault::new(secret)?;
        let retire_public = match &unlocked.keys {
            Keys::V1 { retire, .. } => PublicKey::from(retire.verifying_key()),
            Keys::V3(_) => unreachable!("made as version 1 above"),
        };
        let vault = Self::V1(VaultV1 {
            entry_public: pk(ProjectivePoint::GENERATOR * secret)?,
            wrapped_entry_secret: wrapped_entry_secret.to_vec(),
            retire_public,
        });
        Ok((vault, unlocked))
    }

    /// Restore a version 3 vault on a new device: as [`Self::restore`],
    /// from two shares of the P-384 key, each with its `k_j`, and the
    /// wrapped `m` of a backup.
    pub fn restore_v3(
        a: &crate::sharing::KeyShare<NistP384>,
        b: &crate::sharing::KeyShare<NistP384>,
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
        let vault = Self::V3(VaultV3::new(&keys.public(), wrapped_m));
        Ok((vault, UnlockedVault::from_keys(Keys::V3(Box::new(keys)))))
    }
}

/// The secret keys of an unlocked session.
enum Keys {
    V1 { secret: Scalar, retire: SigningKey },
    V3(Box<vault3::Keys>),
}

/// An unlocked session. Holds the vault's keys in memory; drop it to lock.
pub struct UnlockedVault {
    keys: Keys,
    author: [u8; 32],
    codes: [u8; 32],
    /// Records already opened, by the SHA-256 of their sealed bytes (their
    /// record id), with whether they were authenticated. A record never
    /// changes, so reading the vault again opens only the new ones: each
    /// open costs a scalar multiplication, which with a big vault made
    /// every save slow.
    opened: std::sync::Mutex<std::collections::HashMap<[u8; 32], (Entry, bool)>>,
}

/// A retirement's signature: ECDSA P-256 (version 1), or ECDSA P-384 and
/// ML-DSA-65 over the same message (version 3).
pub(crate) enum RetireSig {
    V1(p256::ecdsa::Signature),
    V3(
        p384::ecdsa::Signature,
        Box<[u8; crate::pq_identity::SIG_LEN]>,
    ),
}

impl UnlockedVault {
    fn new(secret: Scalar) -> Result<Self> {
        Ok(Self {
            author: author_key(&secret),
            codes: code_piece_key(&secret),
            keys: Keys::V1 {
                retire: retire_key(&secret)?,
                secret,
            },
            opened: Default::default(),
        })
    }

    fn from_keys(keys: Keys) -> Self {
        let (author, codes) = match &keys {
            Keys::V1 { secret, .. } => (author_key(secret), code_piece_key(secret)),
            Keys::V3(k) => (k.author, k.codes),
        };
        Self {
            keys,
            author,
            codes,
            opened: Default::default(),
        }
    }

    /// Whether this session is of a version 3 vault.
    pub fn is_v3(&self) -> bool {
        matches!(self.keys, Keys::V3(_))
    }

    /// Sign `message` with the retire key.
    pub(crate) fn sign_retirement(
        &self,
        message: &[u8],
        rng: &mut impl CryptoRng,
    ) -> Result<RetireSig> {
        use p256::ecdsa::signature::Signer;
        match &self.keys {
            Keys::V1 { retire, .. } => Ok(RetireSig::V1(retire.sign(message))),
            Keys::V3(k) => Ok(RetireSig::V3(
                k.retire_ec.sign(message),
                Box::new(k.retire_pq.sign_in(vault3::RETIRE_CONTEXT, message, rng)?),
            )),
        }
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
                if let Some(t) = &e.totp {
                    if !t.alone {
                        e.totp = t.piece_for(me, &self.codes).ok();
                    }
                }
                // A card: its CVV goes in as this device's piece, like a
                // code, and its PIN not at all (SPEC.md 6.24).
                if let Some(item) = e.item.as_mut().filter(|i| i.kind == crate::item::CARD) {
                    let cvv = item.fields.remove("cvv").unwrap_or_default();
                    item.fields.remove("pin");
                    e.totp = crate::totp::Totp::fixed_value(&cvv)
                        .and_then(|t| t.piece_for(me, &self.codes).ok());
                }
                e
            })
            .collect())
    }

    /// A session of `vault` from `secret`, if that is its entry key.
    fn checked(secret: Scalar, vault: &VaultPublic) -> Result<Self> {
        let unlocked = Self::new(secret)?;
        let v = vault.v1().map_err(|_| Error::Decrypt)?;
        let Keys::V1 { retire, .. } = &unlocked.keys else {
            unreachable!("made as version 1 above")
        };
        if pk(ProjectivePoint::GENERATOR * secret)? != v.entry_public
            || PublicKey::from(retire.verifying_key()) != v.retire_public
        {
            return Err(Error::Decrypt);
        }
        Ok(unlocked)
    }

    /// A session of the version 3 `vault` from `keys`, if they are its keys.
    fn checked_v3(keys: vault3::Keys, vault: &VaultPublic) -> Result<Self> {
        if !vault.v3().is_ok_and(|v| v.matches(&keys.public())) {
            return Err(Error::Decrypt);
        }
        Ok(Self::from_keys(Keys::V3(Box::new(keys))))
    }

    /// The entry key of this version 1 vault's decoy vault. One-way: the
    /// decoy's key says nothing about this vault's.
    fn decoy_secret(secret: &Scalar) -> Scalar {
        let mut bytes = secret.to_repr();
        let s = hash_to_scalar(b"vulti/decoy-key/v1", &[&bytes]);
        bytes.zeroize();
        s
    }

    /// Create this version 1 vault's decoy vault: an ordinary vault under
    /// the same threshold key, which any two of the devices can unlock like
    /// this one, and which this vault's unlocked session can also open on
    /// its own ([`Self::open_decoy`]) to decide what the decoy holds. Create
    /// it once and give every device the same result.
    pub fn create_decoy(
        &self,
        group_public: &PublicKey,
        rng: &mut impl CryptoRng,
    ) -> Result<VaultPublic> {
        match &self.keys {
            Keys::V1 { secret, .. } => {
                Ok(VaultPublic::create_with(Self::decoy_secret(secret), group_public, rng)?.0)
            }
            Keys::V3(_) => Err(Error::Malformed),
        }
    }

    /// [`Self::create_decoy`] for a version 3 vault: the decoy's `m` comes
    /// from this one's, wrapped under the same `x` and the `k` this
    /// session learned when it was made or unlocked.
    pub fn create_decoy_v3(
        &self,
        group_public: &p384::PublicKey,
        rng: &mut impl CryptoRng,
    ) -> Result<VaultPublic> {
        match &self.keys {
            Keys::V3(keys) => {
                let k = keys.k.ok_or(Error::Malformed)?;
                Ok(VaultPublic::create_v3_with(keys.decoy()?, group_public, &k, rng)?.0)
            }
            Keys::V1 { .. } => Err(Error::Malformed),
        }
    }

    /// An unlocked session of this vault's decoy vault, without a second
    /// device. Fails if `decoy` is not this vault's decoy.
    pub fn open_decoy(&self, decoy: &VaultPublic) -> Result<UnlockedVault> {
        match &self.keys {
            Keys::V1 { secret, .. } => Self::checked(Self::decoy_secret(secret), decoy),
            Keys::V3(keys) => Self::checked_v3(keys.decoy()?, decoy),
        }
    }

    /// Seal an authenticated version of an entry. Use this for every save,
    /// edit and delete made while unlocked.
    pub fn seal_entry(
        &self,
        vault: &VaultPublic,
        entry: &Entry,
        rng: &mut impl CryptoRng,
    ) -> Result<Vec<u8>> {
        // A quick store's piece of a code is never the code: writing one
        // would lose the secret (SPEC.md 6.23).
        if entry.totp.as_ref().is_some_and(|t| t.piece != 0) {
            return Err(Error::BadOtpauth);
        }
        if entry.deleted && (!entry.password_history.is_empty() || entry.login_url.is_some()) {
            // A deletion marker stays in the log for ever: it carries no
            // earlier passwords and no login page.
            let marker = Entry {
                password_history: Vec::new(),
                login_url: None,
                ..entry.clone()
            };
            return seal_record(vault, &marker, Some(&self.author), rng);
        }
        seal_record(vault, entry, Some(&self.author), rng)
    }

    fn open_body(&self, sealed: &[u8], aad: &[u8]) -> Result<Record> {
        let mut json = self.open_sealed(sealed, aad)?;
        let record = serde_json::from_slice::<Record>(&json).map_err(|_| Error::Malformed);
        json.zeroize();
        record
    }

    fn verify(&self, body: &str, tag: &str) -> Result<()> {
        let tag = hex::decode(tag).map_err(|_| Error::Malformed)?;
        let mut mac =
            Hmac::<Sha256>::new_from_slice(&self.author).expect("any key length is valid");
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
        let entry = serde_json::from_str(&record.body).map_err(|_| Error::Malformed)?;
        Ok((entry, authenticated))
    }

    /// Open something sealed to this vault's entry key under `aad` (the
    /// activity box, `crate::activity`).
    pub(crate) fn open_sealed(&self, sealed: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
        match &self.keys {
            Keys::V1 { secret, .. } => seal::open_with_secret(secret, sealed, aad),
            Keys::V3(k) => seal3::open(&k.entry, sealed, aad),
        }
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
            .chain_update(self.author)
            .finalize()
            .into()
    }

    /// [`Self::open_record`], from the session's cache when this record was
    /// opened before. After a full read of the log the cache is trimmed to
    /// the records just read ([`Self::trim_opened`]).
    pub(crate) fn open_record_cached(&self, sealed: &[u8]) -> Result<(Entry, bool)> {
        let id: [u8; 32] = Sha256::digest(sealed).into();
        if let Some(hit) = self.cache().get(&id) {
            return Ok(hit.clone());
        }
        let opened = self.open_record(sealed)?;
        self.cache().insert(id, opened.clone());
        Ok(opened)
    }

    /// Forget opened records that are no longer in the log (retired ones).
    pub(crate) fn trim_opened(&self, live: &std::collections::HashSet<[u8; 32]>) {
        self.cache().retain(|id, _| live.contains(id));
    }

    fn cache(
        &self,
    ) -> std::sync::MutexGuard<'_, std::collections::HashMap<[u8; 32], (Entry, bool)>> {
        self.opened.lock().unwrap_or_else(|p| p.into_inner())
    }

    pub fn open_entry(&self, sealed: &[u8]) -> Result<Entry> {
        Ok(self.open_record(sealed)?.0)
    }

    /// True if `vault` is the vault this session unlocked.
    pub(crate) fn owns(&self, vault: &VaultPublic) -> bool {
        match (&self.keys, vault) {
            (Keys::V1 { secret, .. }, VaultPublic::V1(v)) => {
                pk(ProjectivePoint::GENERATOR * secret).is_ok_and(|e| e == v.entry_public)
            }
            (Keys::V3(k), VaultPublic::V3(v)) => v.entry().is_ok_and(|e| e == k.entry.public()),
            _ => false,
        }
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
        seal_body(vault, body, Some(&self.author), aad, rng)
    }

    /// Open what [`Self::seal_authored`] wrote. Fails unless it was sealed
    /// to this vault and its tag verifies.
    pub(crate) fn open_authored(&self, sealed: &[u8], aad: &[u8]) -> Result<String> {
        let record = self.open_body(sealed, aad)?;
        self.verify(&record.body, record.auth.as_deref().ok_or(Error::Decrypt)?)?;
        Ok(record.body)
    }
}

impl Drop for UnlockedVault {
    fn drop(&mut self) {
        if let Keys::V1 { secret, .. } = &mut self.keys {
            secret.zeroize();
        }
        self.author.zeroize();
        self.codes.zeroize();
        self.cache().clear();
    }
}
