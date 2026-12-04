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
use crate::group::{hash_to_scalar, pk};
use crate::seal;
use crate::sharing::PublicShares;
use crate::unlock::{combine, PartialUnlock};
use hmac::{Hmac, Mac};
use p256::ecdsa::SigningKey;
use p256::elliptic_curve::{Field, PrimeField};
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRngCore;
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
    let mut out: Vec<String> = LABELS[..LABELS.len() - 1].iter().map(|s| s.to_string()).collect();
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
/// The tag is a MAC under a key derived from the entry secret, so only an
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

/// Seal a [`Record`] holding `body` to `to` under `aad`, tagged when an
/// author key is given.
fn seal_body(
    to: &PublicKey,
    body: String,
    author: Option<&[u8; 32]>,
    aad: &[u8],
    rng: &mut impl CryptoRngCore,
) -> Result<Vec<u8>> {
    let auth = author.map(|key| tag(key, &body));
    let mut json = serde_json::to_vec(&Record { body, auth }).map_err(|_| Error::Malformed)?;
    let out = seal::seal(to, &json, aad, rng);
    json.zeroize();
    out
}

fn seal_record(
    entry_public: &PublicKey,
    entry: &Entry,
    author: Option<&[u8; 32]>,
    rng: &mut impl CryptoRngCore,
) -> Result<Vec<u8>> {
    let body = serde_json::to_string(entry).map_err(|_| Error::Malformed)?;
    seal_body(entry_public, body, author, ENTRY_AAD, rng)
}

/// The key that authorises removing records from the vault log. It is
/// derived from the entry secret, so only an unlocked (two-device) session
/// has it: a single device can add records but never remove or replace them.
fn retire_key(entry_secret: &Scalar) -> Result<SigningKey> {
    let mut bytes = entry_secret.to_repr();
    let s = hash_to_scalar(b"vulti/retire-key/v1", &[&bytes]);
    bytes.zeroize();
    SigningKey::from_bytes(&s.to_repr()).map_err(|_| Error::Malformed)
}

/// Public vault material. Safe to store unencrypted and sync between devices.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct VaultPublic {
    /// Entries are sealed to this key.
    pub entry_public: PublicKey,
    /// The matching private key, sealed to the threshold key.
    pub wrapped_entry_secret: Vec<u8>,
    /// Verifies that a record was retired by an unlocked session.
    pub retire_public: PublicKey,
}

impl VaultPublic {
    /// Create the entry key and wrap it to the threshold key. Run once at
    /// vault setup; the creating device forgets the secret when this returns.
    pub fn create(group_public: &PublicKey, rng: &mut impl CryptoRngCore) -> Result<Self> {
        Ok(Self::create_unlocked(group_public, rng)?.0)
    }

    /// Like [`Self::create`], but also returns an unlocked session, so the
    /// device that creates the vault can open it straight after setup
    /// without a second device. This grants nothing new: the creating device
    /// necessarily holds the entry secret at the moment it generates it. It
    /// is gone again as soon as the returned session is dropped.
    pub fn create_unlocked(
        group_public: &PublicKey,
        rng: &mut impl CryptoRngCore,
    ) -> Result<(Self, UnlockedVault)> {
        Self::create_with(Scalar::random(&mut *rng), group_public, rng)
    }

    fn create_with(
        secret: Scalar,
        group_public: &PublicKey,
        rng: &mut impl CryptoRngCore,
    ) -> Result<(Self, UnlockedVault)> {
        let unlocked = UnlockedVault::new(secret)?;
        let mut bytes = secret.to_repr();
        let wrapped = seal::seal(group_public, &bytes, WRAP_AAD, rng);
        bytes.zeroize();
        let vault = Self {
            entry_public: pk(ProjectivePoint::GENERATOR * secret)?,
            wrapped_entry_secret: wrapped?,
            retire_public: PublicKey::from(unlocked.retire.verifying_key()),
        };
        Ok((vault, unlocked))
    }

    /// The point each device must multiply by its share to unlock.
    pub fn unlock_challenge(&self) -> Result<PublicKey> {
        seal::ephemeral_of(&self.wrapped_entry_secret)
    }

    /// Seal an entry WITHOUT unlocking, as a single locked device does when
    /// it saves a login. The result is a proposal: at the next full unlock it
    /// becomes a new entry if the site and username are new, or waits for the
    /// user to confirm if it would change an existing entry.
    pub fn seal_entry(&self, entry: &Entry, rng: &mut impl CryptoRngCore) -> Result<Vec<u8>> {
        seal_record(&self.entry_public, entry, None, rng)
    }

    /// Complete a full unlock from `threshold` verified partials.
    pub fn unlock(
        &self,
        shares: &PublicShares,
        partials: &[PartialUnlock],
    ) -> Result<UnlockedVault> {
        let shared = combine(shares, &self.unlock_challenge()?, partials)?;
        let mut bytes = seal::open_with_shared(
            &shared,
            &shares.group_public,
            &self.wrapped_entry_secret,
            WRAP_AAD,
        )?;
        let repr: [u8; 32] = bytes.as_slice().try_into().map_err(|_| Error::Malformed)?;
        bytes.zeroize();
        let secret =
            Option::<Scalar>::from(Scalar::from_repr(repr.into())).ok_or(Error::Malformed)?;
        UnlockedVault::checked(secret, self)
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
        rng: &mut impl CryptoRngCore,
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
        let vault = Self {
            entry_public: pk(ProjectivePoint::GENERATOR * secret)?,
            wrapped_entry_secret: wrapped_entry_secret.to_vec(),
            retire_public: PublicKey::from(unlocked.retire.verifying_key()),
        };
        Ok((vault, unlocked))
    }
}

/// An unlocked session. Holds the entry key in memory; drop it to lock.
pub struct UnlockedVault {
    secret: Scalar,
    pub(crate) retire: SigningKey,
    author: [u8; 32],
    codes: [u8; 32],
    /// Records already opened, by the SHA-256 of their sealed bytes (their
    /// record id), with whether they were authenticated. A record never
    /// changes, so reading the vault again opens only the new ones: each
    /// open costs a scalar multiplication, which with a big vault made
    /// every save slow.
    opened: std::sync::Mutex<std::collections::HashMap<[u8; 32], (Entry, bool)>>,
}

impl UnlockedVault {
    fn new(secret: Scalar) -> Result<Self> {
        Ok(Self {
            secret,
            retire: retire_key(&secret)?,
            author: author_key(&secret),
            codes: code_piece_key(&secret),
            opened: Default::default(),
        })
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
        if pk(ProjectivePoint::GENERATOR * secret)? != vault.entry_public
            || PublicKey::from(unlocked.retire.verifying_key()) != vault.retire_public
        {
            return Err(Error::Decrypt);
        }
        Ok(unlocked)
    }

    /// The entry key of this vault's decoy vault. One-way: the decoy's key
    /// says nothing about this vault's.
    fn decoy_secret(&self) -> Scalar {
        let mut bytes = self.secret.to_repr();
        let s = hash_to_scalar(b"vulti/decoy-key/v1", &[&bytes]);
        bytes.zeroize();
        s
    }

    /// Create this vault's decoy vault: an ordinary vault under the same
    /// threshold key, which any two of the devices can unlock like this one,
    /// and which this vault's unlocked session can also open on its own
    /// ([`Self::open_decoy`]) to decide what the decoy holds. Create it once
    /// and give every device the same result.
    pub fn create_decoy(
        &self,
        group_public: &PublicKey,
        rng: &mut impl CryptoRngCore,
    ) -> Result<VaultPublic> {
        Ok(VaultPublic::create_with(self.decoy_secret(), group_public, rng)?.0)
    }

    /// An unlocked session of this vault's decoy vault, without a second
    /// device. Fails if `decoy` is not this vault's decoy.
    pub fn open_decoy(&self, decoy: &VaultPublic) -> Result<UnlockedVault> {
        Self::checked(self.decoy_secret(), decoy)
    }

    /// Seal an authenticated version of an entry. Use this for every save,
    /// edit and delete made while unlocked.
    pub fn seal_entry(
        &self,
        vault: &VaultPublic,
        entry: &Entry,
        rng: &mut impl CryptoRngCore,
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
            return seal_record(&vault.entry_public, &marker, Some(&self.author), rng);
        }
        seal_record(&vault.entry_public, entry, Some(&self.author), rng)
    }

    fn open_body(&self, sealed: &[u8], aad: &[u8]) -> Result<Record> {
        let mut json = seal::open_with_secret(&self.secret, sealed, aad)?;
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
        seal::open_with_secret(&self.secret, sealed, aad)
    }

    /// Seal `plaintext` for this device's own disk under `label`: only an
    /// unlocked session of this vault opens it ([`Self::open_local`]).
    /// XChaCha20-Poly1305 under a key derived from the author key; the
    /// output is a random 24-byte nonce, then the ciphertext.
    pub fn seal_local(
        &self,
        label: &[u8],
        plaintext: &[u8],
        rng: &mut impl CryptoRngCore,
    ) -> Vec<u8> {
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
        pk(ProjectivePoint::GENERATOR * self.secret).is_ok_and(|e| e == vault.entry_public)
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
        rng: &mut impl CryptoRngCore,
    ) -> Result<Vec<u8>> {
        seal_body(&vault.entry_public, body, Some(&self.author), aad, rng)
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
        self.secret.zeroize();
        self.author.zeroize();
        self.cache().clear();
    }
}
