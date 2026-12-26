//! Swift and Kotlin bindings for the Vulti crypto core.
//!
//! Protocol messages (dealings, private shares, partial unlocks, public share
//! sets) cross the boundary as opaque byte blobs: apps move them between
//! devices and store them, but never look inside. Curve points the platform
//! must handle itself (for the Secure Enclave / Android Keystore, or to show
//! in a pairing QR) are X9.63 uncompressed, 65 bytes.
//!
//! The vault is fixed at 2-of-3 with device ids 1, 2 and 3.

use p256::elliptic_curve::sec1::ToSec1Point;
use p256::elliptic_curve::Field;
use p384::NistP384;
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, Mutex};
use vulti_core::frost::{self, RootScalar};
use vulti_core::pairing::{self, IdentityKey};
use vulti_core::quick::DeviceKey;
use vulti_core::rng::OsRng;
use vulti_core::sharing::{self, DealerSecret, Dealing, PublicShares};
use vulti_core::unlock::PartialUnlock;
use vulti_core::{activity, pq_share, ssh, vault, Ed25519, PublicKey};
use zeroize::Zeroize;

uniffi::setup_scaffolding!();

mod ask_first;
mod behind;
mod cosigner;
pub use behind::*;
mod health;
pub use ask_first::*;
pub use cosigner::*;
pub use health::*;
mod card_scan;
pub use card_scan::*;
mod code_placing;
pub use code_placing::*;
mod get_limit;
pub use get_limit::*;
mod items;
pub use items::*;
mod join_steps;
pub use join_steps::*;
mod list_model;
pub use list_model::*;
mod password_import;
pub use password_import::*;
mod roster;
pub use roster::*;
mod sites;
pub use sites::*;

const THRESHOLD: u8 = 2;
const MEMBERS: [u8; 3] = [1, 2, 3];
/// A two-device vault's members: the two devices and the emergency key.
const TWO_DEVICE_MEMBERS: [u8; 3] = [1, 2, 4];

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum VultiError {
    /// A blob could not be parsed. Usually corrupted storage or a version mismatch.
    #[error("malformed data: {reason}")]
    Malformed { reason: String },
    /// Fewer than two members contributed to an unlock or reshare.
    #[error("not enough devices")]
    NotEnoughDevices,
    /// Another device sent something that failed verification.
    #[error("device {device} sent invalid data: {reason}")]
    BadPeer { device: u8, reason: String },
    /// The hardware key refused or failed (e.g. the user cancelled biometrics).
    #[error("device key: {reason}")]
    DeviceKey { reason: String },
    /// The other device is not pinned as one of this vault's devices.
    #[error("unknown device")]
    UnknownDevice,
    /// The other device failed to prove its identity, or did not see the QR.
    #[error("handshake failed")]
    HandshakeFailed,
    /// A share from before the last reshare was used.
    #[error("share is from an old epoch")]
    StaleShare,
    /// The pending save or entry named in the call does not exist (any more).
    #[error("not found")]
    NotFound,
    /// A one-time code that is only this device's piece: it shows with a
    /// second device's piece (`totp_join`).
    #[error("this code needs a second device")]
    NeedsSecondDevice,
    #[error("{reason}")]
    Other { reason: String },
}

impl From<vulti_core::Error> for VultiError {
    fn from(e: vulti_core::Error) -> Self {
        use vulti_core::Error as E;
        let reason = e.to_string();
        match e {
            E::Malformed | E::BadPoint | E::BadOtpauth | E::BadPasskey => {
                Self::Malformed { reason }
            }
            E::NotEnoughDevices { .. } => Self::NotEnoughDevices,
            E::BadDealing(device)
            | E::BadShare(device)
            | E::BadPartial(device)
            | E::Missing(device) => Self::BadPeer { device, reason },
            E::DeviceKey(reason) => Self::DeviceKey { reason },
            E::UnknownDevice => Self::UnknownDevice,
            E::HandshakeFailed => Self::HandshakeFailed,
            E::EpochMismatch => Self::StaleShare,
            E::BadRetirement => Self::BadPeer { device: 0, reason },
            E::NoSuchRecord => Self::NotFound,
            E::CodeNeedsTwoDevices => Self::NeedsSecondDevice,
            _ => Self::Other { reason },
        }
    }
}

impl From<uniffi::UnexpectedUniFFICallbackError> for VultiError {
    fn from(e: uniffi::UnexpectedUniFFICallbackError) -> Self {
        Self::DeviceKey { reason: e.reason }
    }
}

type Result<T> = std::result::Result<T, VultiError>;

fn to_blob<T: Serialize>(value: &T) -> Result<Vec<u8>> {
    serde_json::to_vec(value).map_err(|e| VultiError::Malformed {
        reason: e.to_string(),
    })
}

fn from_blob<T: DeserializeOwned>(bytes: &[u8]) -> Result<T> {
    serde_json::from_slice(bytes).map_err(|e| VultiError::Malformed {
        reason: e.to_string(),
    })
}

fn x963(point: &PublicKey) -> Vec<u8> {
    point.to_sec1_point(false).as_bytes().to_vec()
}

fn parse_all<T: DeserializeOwned>(blobs: &[Vec<u8>]) -> Result<Vec<T>> {
    blobs.iter().map(|b| from_blob(b)).collect()
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct Credential {
    pub username: String,
    pub password: String,
    /// A one-time code, carried into the quick tier so a locked device can
    /// show the live code next to the login.
    #[uniffi(default = None)]
    pub totp: Option<Totp>,
    /// The login's notes, so a locked device can show and edit them.
    #[uniffi(default = "")]
    pub notes: String,
    /// A passkey, carried into the quick tier so a locked device can sign
    /// in with it (`QuickStore.passkeys`).
    #[uniffi(default = None)]
    pub passkey: Option<Passkey>,
    /// In this device's Recent when the quick store was built: a locked Get
    /// lists it first and marks it.
    #[uniffi(default = false)]
    pub recent: bool,
    /// Set when the site asked for is one of the login's alternate sites
    /// (`Entry.alt_hosts`): the site the login is saved for. Empty otherwise.
    #[uniffi(default = "")]
    pub home: String,
}

// ------------------------------------------------------------------ passkeys

/// A passkey (WebAuthn credential) for one site. Stored on an entry like a
/// password: usually its own entry with `host = rp_id`, `username =
/// user_name` and an empty password. Hold it only as long as a request
/// needs it: `private_key` is the secret.
#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct Passkey {
    /// The relying party id exactly as the site gave it, lowercased.
    pub rp_id: String,
    pub credential_id: Vec<u8>,
    /// The site's id for the account (1 to 64 bytes).
    pub user_handle: Vec<u8>,
    pub user_name: String,
    #[uniffi(default = "")]
    pub user_display_name: String,
    /// The P-256 private key, 32 bytes.
    pub private_key: Vec<u8>,
    #[uniffi(default = 0)]
    pub created_at: u64,
}

impl std::fmt::Debug for Passkey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Passkey")
            .field("rp_id", &self.rp_id)
            .field("user_name", &self.user_name)
            .finish_non_exhaustive()
    }
}

impl From<Passkey> for vulti_core::passkey::Passkey {
    fn from(p: Passkey) -> Self {
        Self {
            rp_id: p.rp_id,
            credential_id: p.credential_id,
            user_handle: p.user_handle,
            user_name: p.user_name,
            user_display_name: p.user_display_name,
            private_key: p.private_key,
            created_at: p.created_at,
        }
    }
}

// The core type zeroizes on drop, so its fields are copied, not moved.
impl From<vulti_core::passkey::Passkey> for Passkey {
    fn from(p: vulti_core::passkey::Passkey) -> Self {
        Self {
            rp_id: p.rp_id.clone(),
            credential_id: p.credential_id.clone(),
            user_handle: p.user_handle.clone(),
            user_name: p.user_name.clone(),
            user_display_name: p.user_display_name.clone(),
            private_key: p.private_key.clone(),
            created_at: p.created_at,
        }
    }
}

/// The answer to a site's passkey registration. On Apple:
/// `ASPasskeyRegistrationCredential(relyingParty:clientDataHash:credentialID:attestationObject:)`.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PasskeyRegistration {
    pub credential_id: Vec<u8>,
    pub attestation_object: Vec<u8>,
    pub authenticator_data: Vec<u8>,
    /// COSE_Key form of the public key.
    pub public_key_cose: Vec<u8>,
    /// DER SubjectPublicKeyInfo form (Android's response JSON `publicKey`).
    pub public_key_spki: Vec<u8>,
}

/// The answer to a site's passkey sign-in. On Apple:
/// `ASPasskeyAssertionCredential(userHandle:relyingParty:signature:clientDataHash:authenticatorData:credentialID:)`.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PasskeyAssertion {
    pub credential_id: Vec<u8>,
    pub user_handle: Vec<u8>,
    pub authenticator_data: Vec<u8>,
    /// DER ECDSA signature.
    pub signature: Vec<u8>,
}

/// A passkey as listed with the system (Apple's `ASPasskeyCredentialIdentity`)
/// so it offers Vulti for that site. No key.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PasskeyIdentity {
    pub rp_id: String,
    pub credential_id: Vec<u8>,
    pub user_handle: Vec<u8>,
    pub user_name: String,
}

/// A passkey's own entry that the apps show with a login: the login is
/// listed once, with "Passkey stored", and the passkey's entry is left out
/// of the list. See `passkey_folds`.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PasskeyFold {
    /// The id of the passkey's own entry.
    pub passkey: String,
    /// The id of the login it is shown with.
    pub login: String,
}

/// Which passkey entries are shown with which login: a live login with a
/// password, the passkey's user name (letter case aside) and the passkey's
/// site. The vault keeps them as two entries; only the lists and the
/// login's page put them together. A passkey with no such login is not in
/// the answer and stays its own entry.
#[uniffi::export]
pub fn passkey_folds(entries: Vec<Entry>) -> Vec<PasskeyFold> {
    let core: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    vulti_core::passkey::folds(&core)
        .into_iter()
        .map(|f| PasskeyFold {
            passkey: f.passkey,
            login: f.login,
        })
        .collect()
}

/// A new passkey for a site's registration request. Save it as an entry
/// (locked: `QuickStore.upsert` plus a sealed proposal, as for a login),
/// then answer the site with `passkey_register`.
#[uniffi::export]
pub fn passkey_create(
    rp_id: String,
    user_handle: Vec<u8>,
    user_name: String,
    user_display_name: String,
    now: u64,
) -> Result<Passkey> {
    Ok(vulti_core::passkey::Passkey::create(
        &rp_id,
        &user_handle,
        &user_name,
        &user_display_name,
        now,
        &mut OsRng,
    )?
    .into())
}

/// The registration answer for a new passkey. `client_data_hash` is the
/// 32-byte hash the platform passes with the request.
#[uniffi::export]
pub fn passkey_register(
    passkey: Passkey,
    client_data_hash: Vec<u8>,
) -> Result<PasskeyRegistration> {
    let r = vulti_core::passkey::Passkey::from(passkey).register(&client_data_hash)?;
    Ok(PasskeyRegistration {
        credential_id: r.credential_id,
        attestation_object: r.attestation_object,
        authenticator_data: r.authenticator_data,
        public_key_cose: r.public_key_cose,
        public_key_spki: r.public_key_spki,
    })
}

/// The sign-in answer: signs the platform's client data hash.
#[uniffi::export]
pub fn passkey_assert(passkey: Passkey, client_data_hash: Vec<u8>) -> Result<PasskeyAssertion> {
    let a = vulti_core::passkey::Passkey::from(passkey).assert(&client_data_hash)?;
    Ok(PasskeyAssertion {
        credential_id: a.credential_id,
        user_handle: a.user_handle,
        authenticator_data: a.authenticator_data,
        signature: a.signature,
    })
}

/// What to list with the system after an unlock (replace the whole list):
/// the vault's live passkeys that are in the quick tier.
#[uniffi::export]
pub fn passkey_identities(entries: Vec<Entry>) -> Vec<PasskeyIdentity> {
    let core: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    vulti_core::passkey::identities(&core)
        .into_iter()
        .map(|i| PasskeyIdentity {
            rp_id: i.rp_id,
            credential_id: i.credential_id,
            user_handle: i.user_handle,
            user_name: i.user_name,
        })
        .collect()
}

/// The client data JSON for a platform that is not handed a hash (Android
/// native apps). `kind` is "webauthn.create" or "webauthn.get". Send it to
/// the site as is and hash it (SHA-256) for `passkey_register` /
/// `passkey_assert`.
#[uniffi::export]
pub fn passkey_client_data_json(kind: String, challenge: Vec<u8>, origin: String) -> String {
    vulti_core::passkey::client_data_json(&kind, &challenge, &origin)
}

/// Vulti's AAGUID (authenticator model id), 16 bytes.
#[uniffi::export]
pub fn passkey_aaguid() -> Vec<u8> {
    vulti_core::passkey::AAGUID.to_vec()
}

/// Base64url without padding, as WebAuthn JSON uses for ids.
#[uniffi::export]
pub fn base64url(data: Vec<u8>) -> String {
    vulti_core::passkey::base64url(&data)
}

/// The HMAC hash a one-time code uses. SHA-1 is near-universal.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum TotpAlgorithm {
    Sha1,
    Sha256,
    Sha512,
}

impl From<TotpAlgorithm> for vulti_core::totp::Algorithm {
    fn from(a: TotpAlgorithm) -> Self {
        match a {
            TotpAlgorithm::Sha1 => Self::Sha1,
            TotpAlgorithm::Sha256 => Self::Sha256,
            TotpAlgorithm::Sha512 => Self::Sha512,
        }
    }
}

impl From<vulti_core::totp::Algorithm> for TotpAlgorithm {
    fn from(a: vulti_core::totp::Algorithm) -> Self {
        match a {
            vulti_core::totp::Algorithm::Sha1 => Self::Sha1,
            vulti_core::totp::Algorithm::Sha256 => Self::Sha256,
            vulti_core::totp::Algorithm::Sha512 => Self::Sha512,
        }
    }
}

/// A time-based one-time code attached to an entry: the secret and its
/// parameters. Build one from a scanned QR with `parse_otpauth` or from a
/// typed setup key with `totp_from_secret`, then read live codes with
/// `totp_code`.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct Totp {
    /// The shared secret, base32.
    pub secret: String,
    /// Who the code is for, e.g. "Northbank". May be empty.
    pub issuer: String,
    /// The specific account, e.g. an email or username. May be empty.
    pub account: String,
    /// Digits in the code, 6 to 8.
    pub digits: u8,
    /// Seconds per step.
    pub period: u32,
    pub algorithm: TotpAlgorithm,
    /// 0: `secret` is the whole secret. Otherwise this is only that
    /// device's piece (its roster id), as a quick store holds it: no code
    /// without a second device's piece (`totp_join`). Never save an entry
    /// with a piece in the vault.
    #[uniffi(default = 0)]
    pub piece: u8,
    /// The user keeps this code on one device alone ("Code on one
    /// device"): never split, and it fills like a password.
    #[uniffi(default = false)]
    pub alone: bool,
    /// A fixed value, not a time-based code: a card's CVV. Its "code" is
    /// the value; it never rolls over. Show it as "CVV", with no countdown.
    #[uniffi(default = false)]
    pub fixed: bool,
}

impl From<Totp> for vulti_core::totp::Totp {
    fn from(t: Totp) -> Self {
        Self {
            secret: t.secret,
            issuer: t.issuer,
            account: t.account,
            digits: t.digits,
            period: t.period,
            algorithm: t.algorithm.into(),
            piece: t.piece,
            alone: t.alone,
            fixed: t.fixed,
        }
    }
}

impl From<vulti_core::totp::Totp> for Totp {
    fn from(t: vulti_core::totp::Totp) -> Self {
        Self {
            secret: t.secret,
            issuer: t.issuer,
            account: t.account,
            digits: t.digits,
            period: t.period,
            algorithm: t.algorithm.into(),
            piece: t.piece,
            alone: t.alone,
            fixed: t.fixed,
        }
    }
}

/// The live code and its countdown, from `totp_code`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct TotpCode {
    /// The current code, zero-padded to the entry's digit count.
    pub code: String,
    /// Seconds per step, for drawing the countdown.
    pub period: u32,
    /// Whole seconds until the code rolls over (1..=period).
    pub seconds_remaining: u32,
}

/// Parse a scanned `otpauth://totp/...` QR into a code generator. Rejects
/// HOTP URIs and anything without a valid base32 secret.
#[uniffi::export]
pub fn parse_otpauth(uri: String) -> Result<Totp> {
    Ok(vulti_core::totp::parse_otpauth(&uri)?.into())
}

/// Build a generator from a hand-typed base32 setup key (spaces, lowercase
/// and padding are tolerated), with the usual 6-digit / 30-second defaults.
#[uniffi::export]
pub fn totp_from_secret(secret: String, issuer: String, account: String) -> Result<Totp> {
    Ok(vulti_core::totp::Totp::from_secret(&secret, &issuer, &account)?.into())
}

/// A card's CVV as a `fixed` code (SPEC.md 6.24), for showing it the way
/// a code shows: its "code" is the value. None for an empty value.
#[uniffi::export]
pub fn totp_fixed_value(value: String) -> Option<Totp> {
    vulti_core::totp::Totp::fixed_value(&value).map(Into::into)
}

/// The whole code from two devices' pieces of it (`Totp.piece`): this
/// device's own, from its quick store, and the one another device of the
/// vault sent after its Get (SPEC.md 6.23). Keep the result in memory only.
#[uniffi::export]
pub fn totp_join(mine: Totp, theirs: Totp) -> Result<Totp> {
    Ok(vulti_core::totp::Totp::join(&mine.into(), &theirs.into())?.into())
}

/// Why an authenticator export's code is not imported.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CodeSkipReason {
    /// A counter-based (HOTP) code: Vulti keeps time-based codes only.
    Counter,
    /// Steam, mOTP, Yandex or another kind Vulti cannot make codes for.
    OtherKind,
    /// Its secret or settings do not read (an MD5 code, an empty secret).
    Unreadable,
}

/// A code an import leaves out: show it by name so the user can set it up
/// by hand.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SkippedCode {
    pub issuer: String,
    pub account: String,
    pub reason: CodeSkipReason,
}

/// One-time codes read from an authenticator app (`parse_code_transfer`,
/// `parse_code_export`).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ImportedCodes {
    pub codes: Vec<Totp>,
    pub skipped: Vec<SkippedCode>,
    /// Google Authenticator: this transfer code's place among the export's
    /// codes (0-based) and how many it showed. 0 and 1 for anything else.
    pub batch_index: u32,
    pub batch_size: u32,
    /// Google Authenticator: the same on every code of one export. 0 for
    /// anything else.
    pub batch_id: u32,
}

impl From<vulti_core::code_import::Codes> for ImportedCodes {
    fn from(c: vulti_core::code_import::Codes) -> Self {
        use vulti_core::code_import::SkipReason as R;
        Self {
            codes: c.codes.into_iter().map(Into::into).collect(),
            skipped: c
                .skipped
                .into_iter()
                .map(|s| SkippedCode {
                    issuer: s.issuer,
                    account: s.account,
                    reason: match s.reason {
                        R::Counter => CodeSkipReason::Counter,
                        R::OtherKind => CodeSkipReason::OtherKind,
                        R::Unreadable => CodeSkipReason::Unreadable,
                    },
                })
                .collect(),
            batch_index: c.batch_index,
            batch_size: c.batch_size,
            batch_id: c.batch_id,
        }
    }
}

/// Whether scanned text is a Google Authenticator transfer code
/// (`otpauth-migration://`), to hand to `parse_code_transfer`.
#[uniffi::export]
pub fn is_code_transfer(text: String) -> bool {
    text.trim()
        .to_ascii_lowercase()
        .starts_with("otpauth-migration://")
}

/// One scanned Google Authenticator transfer code. An export may show
/// several: scan each, and keep those with the same `batch_id` until
/// `batch_size` distinct `batch_index`es are in.
#[uniffi::export]
pub fn parse_code_transfer(uri: String) -> Result<ImportedCodes> {
    Ok(vulti_core::code_import::parse_migration(&uri)?.into())
}

/// An authenticator app's export file: Aegis plain JSON, a 2FAS `.2fas`
/// backup, or text with one `otpauth://` link per line. An encrypted export
/// fails with a reason that says to export without a password; anything
/// else with one naming the formats Vulti reads.
#[uniffi::export]
pub fn parse_code_export(data: Vec<u8>) -> Result<ImportedCodes> {
    Ok(vulti_core::code_import::parse_export(&data)?.into())
}

/// Where `plan_code_import` puts one code.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CodePlacement {
    /// Onto this login (it has no code yet).
    Attach { entry_id: String },
    /// This entry has this very code already: nothing to do.
    AlreadyThere { entry_id: String },
    /// Onto a new login for `site` (empty when the code names no site).
    NewLogin { site: String },
    /// The user picks: several logins fit, or the one that fits has another
    /// code. `candidates` are the logins that fit, best first.
    Place { candidates: Vec<String> },
}

/// Where each of `codes` goes among the vault's `entries`, in order: onto
/// the login it belongs to (site from the issuer, username from the
/// account), onto a new login, or to the user to place. Never two codes on
/// one login, never over a login's own code.
#[uniffi::export]
pub fn plan_code_import(entries: Vec<Entry>, codes: Vec<Totp>) -> Vec<CodePlacement> {
    use vulti_core::code_import::Placement as P;
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    let codes: Vec<vulti_core::totp::Totp> = codes.into_iter().map(Into::into).collect();
    vulti_core::code_import::plan(&entries, &codes)
        .into_iter()
        .map(|p| match p {
            P::Attach(entry_id) => CodePlacement::Attach { entry_id },
            P::AlreadyThere(entry_id) => CodePlacement::AlreadyThere { entry_id },
            P::NewLogin(site) => CodePlacement::NewLogin { site },
            P::Place(candidates) => CodePlacement::Place { candidates },
        })
        .collect()
}

/// The code for `totp` at `unix_seconds`. Call it each second to drive a live
/// display with a countdown. A piece fails with `NeedsSecondDevice`.
#[uniffi::export]
pub fn totp_code(totp: Totp, unix_seconds: u64) -> Result<TotpCode> {
    let core: vulti_core::totp::Totp = totp.into();
    let (code, seconds_remaining) = core.code_at(unix_seconds)?;
    let period = if core.period == 0 { 30 } else { core.period };
    Ok(TotpCode {
        code,
        period,
        seconds_remaining,
    })
}

// ------------------------------------------------------------ passwords

/// What `generatePassword` makes: `words` capitalised English words, then
/// three digits if `digits`, then one special character if `special`.
#[derive(uniffi::Record)]
pub struct PasswordStyle {
    pub words: u8,
    pub digits: bool,
    pub special: bool,
}

impl From<PasswordStyle> for vulti_core::genpass::PasswordStyle {
    fn from(s: PasswordStyle) -> Self {
        Self {
            words: s.words,
            digits: s.digits,
            special: s.special,
        }
    }
}

/// The style the form starts with: 3 words, digits, a special character
/// (e.g. `BridgeOrbitTiger482!`).
#[uniffi::export]
pub fn default_password_style() -> PasswordStyle {
    let d = vulti_core::genpass::PasswordStyle::default();
    PasswordStyle {
        words: d.words,
        digits: d.digits,
        special: d.special,
    }
}

/// A new random password. `words` must be 2 to 10.
#[uniffi::export]
pub fn generate_password(style: PasswordStyle) -> Result<String> {
    Ok(vulti_core::genpass::generate_password(
        style.into(),
        &mut OsRng,
    )?)
}

/// About how many bits of strength a password of `style` has.
#[uniffi::export]
pub fn password_bits(style: PasswordStyle) -> u32 {
    vulti_core::genpass::password_bits(style.into())
}

/// The form's strength line: how long guessing a password of `style` takes
/// if a site's password list leaks, stored carelessly and stored properly.
#[uniffi::export]
pub fn password_strength(style: PasswordStyle) -> String {
    vulti_core::genpass::strength_line(style.into())
}

/// One result of `QuickStore.find`: a login and the site it is for.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct FoundLogin {
    pub site: String,
    pub username: String,
    pub password: String,
    #[uniffi(default = None)]
    pub totp: Option<Totp>,
    /// Set when this is a file (from `find_with_files`): its file name. Then
    /// `site` is the file's label, there is no username or password, and
    /// opening it needs a full unlock, unless `file_ref` is set.
    #[uniffi(default = None)]
    pub file: Option<String>,
    /// The login's notes.
    #[uniffi(default = "")]
    pub notes: String,
    /// From the logins someone shared with this device, not its own vault:
    /// set by the app, which knows which store it searched. A locked Edit of
    /// a shared login goes to the owner.
    #[uniffi(default = false)]
    pub shared: bool,
    /// In this device's Recent when the quick store was built.
    #[uniffi(default = false)]
    pub recent: bool,
    /// A shared login with a one-time code that only its owner has: say a
    /// code is needed, show none (`Entry.owner_code`).
    #[uniffi(default = false)]
    pub owner_code: bool,
    /// A card (SPEC.md 6.24): `site` is its title and `username` its holder;
    /// `totp` is this device's piece of its CVV (`fixed`), which shows on
    /// another device of the vault. Never the PIN.
    #[uniffi(default = None)]
    pub card: Option<FoundCard>,
    /// An ID, Wi-Fi network, secure note or SSH key (SPEC.md 6.25): `site`
    /// is its title; a note's text is `notes`. Never an SSH private key or
    /// passphrase.
    #[uniffi(default = None)]
    pub item: Option<FoundItem>,
    /// On a member, the entry id of a shared note, card, ID, Wi-Fi network,
    /// SSH key or file (empty otherwise, and for every login): a locked Edit
    /// of a note names the note by it (`note_edit`).
    #[uniffi(default = "")]
    pub id: String,
    /// A file shared with this device (SPEC.md 6.11): its whole reference,
    /// key included. Open it with `open_file(file_ref, blob)`, the blob from
    /// the member's own blobs (`file_ref.blob`). Set only by a store, or
    /// entries, that came from a share package; `None` for a vault's own
    /// file, which still needs a full unlock, and from a device package.
    #[uniffi(default = None)]
    pub file_ref: Option<FileRef>,
}

/// What a locked Get shows of an item that is not a card: its kind
/// ("identity", "wifi", "note", "ssh") and the fields it keeps
/// (`item_kinds()` gives their labels and which are secret).
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct FoundItem {
    pub kind: String,
    pub fields: std::collections::HashMap<String, String>,
}

/// What a locked Get shows of a card besides its CVV.
#[derive(Clone, Debug, Default, PartialEq, Eq, Hash, uniffi::Record)]
pub struct FoundCard {
    pub holder: String,
    pub number: String,
    /// As typed, MM/YY.
    pub expiry: String,
}

/// The locked home screen's Get on `entries` (what a device or share
/// package just opened to) without building their store: the same answer
/// `QuickStore::rebuild(...).find_with_files(query)` gives, with no key
/// operation. Lets a Get answer first and rebuild afterwards.
#[uniffi::export]
pub fn quick_find_in_entries(entries: Vec<Entry>, query: String) -> Result<Vec<FoundLogin>> {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    let found = vulti_core::quick::QuickStore::find_in_entries(&entries, &query)?;
    Ok(found.into_iter().map(found_out).collect())
}

/// For a locked device's `device_hello` (SPEC.md 6.26): how many of these
/// live entries changed after `seen` (unix seconds), leaving out `mine`,
/// the entry ids of that device's own locked saves (`accepted_entry_id`).
#[uniffi::export]
pub fn changed_since(entries: Vec<Entry>, seen: u64, mine: Vec<String>) -> u32 {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    vulti_core::device::changed_since(&entries, seen, &mine)
}

/// `quick_find_in_entries`, the logins whose entry id is in `recent` (this
/// device's Recent) marked, as `QuickStore::rebuild_ranked` would.
#[uniffi::export]
pub fn quick_find_in_entries_ranked(
    entries: Vec<Entry>,
    recent: Vec<String>,
    query: String,
) -> Result<Vec<FoundLogin>> {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    let found = vulti_core::quick::QuickStore::find_in_entries_ranked(&entries, &recent, &query)?;
    Ok(found.into_iter().map(found_out).collect())
}

fn found_out(c: vulti_core::quick::Found) -> FoundLogin {
    FoundLogin {
        site: c.site,
        username: c.username,
        password: c.password,
        owner_code: c
            .totp
            .as_ref()
            .is_some_and(vulti_core::totp::Totp::is_owner_marker),
        totp: c.totp.filter(|t| !t.is_owner_marker()).map(Into::into),
        file: c.file,
        notes: c.notes,
        shared: false,
        recent: c.recent,
        card: c.card.map(|k| FoundCard {
            holder: k.holder,
            number: k.number,
            expiry: k.expiry,
        }),
        item: c.item.map(|i| FoundItem {
            kind: i.kind,
            fields: i.fields.into_iter().collect(),
        }),
        id: c.id,
        file_ref: c.file_ref.map(Into::into),
    }
}

fn cred_in(c: Credential) -> vault::Credential {
    vault::Credential {
        username: c.username,
        password: c.password,
        totp: c.totp.map(Into::into),
        notes: c.notes,
        passkey: c.passkey.map(Into::into),
        recent: c.recent,
        home: c.home,
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct Entry {
    /// Random unique id, stable across edits. Used to merge on sync.
    pub id: String,
    /// Host the entry belongs to (empty for a pure note).
    pub host: String,
    pub username: String,
    pub password: String,
    pub notes: String,
    /// Whether devices may copy this entry into their quick tier.
    pub quick: bool,
    /// Unix seconds when first created ("date added"). Set it once when
    /// creating an entry and pass it through unchanged on every edit.
    pub created_at: u64,
    /// Unix seconds; last writer wins on merge.
    pub updated_at: u64,
    /// Deletion marker. To delete an entry, save it again with this set and
    /// a new `updated_at`.
    pub deleted: bool,
    /// Set when the entry is a file (see `seal_file`). A file entry has an
    /// empty host, username and password and `quick = false`. Keep it on
    /// the deletion marker when deleting.
    #[uniffi(default = None)]
    pub file: Option<FileRef>,
    /// A one-time code attached to this entry: shown under a login's password,
    /// or on its own as a standalone code entry (empty password).
    #[uniffi(default = None)]
    pub totp: Option<Totp>,
    /// A passkey for this site, usually on its own entry (`host = rp_id`,
    /// `username = user_name`, empty password).
    #[uniffi(default = None)]
    pub passkey: Option<Passkey>,
    /// Only on a locked save: an edit of the login with this username on the
    /// same site (`QuickStore.upsert_edit` goes with it). Never on an entry
    /// read from an unlocked vault.
    #[uniffi(default = None)]
    pub edit_of: Option<String>,
    /// A login's earlier passwords, newest first (at most 10). Read-only for
    /// the apps: an edit goes through `with_password_history`, which sets
    /// it. Empty on deletion markers and locked saves.
    #[uniffi(default = [])]
    pub password_history: Vec<PastPassword>,
    /// Set when the entry is a typed item: a card, an ID, a Wi-Fi network,
    /// a secure note or an SSH key (`item_kinds()`). An item entry has an
    /// empty host, username and password, `quick = false` and no file. On
    /// the deletion marker set it to `None`.
    #[uniffi(default = None)]
    pub item: Option<Item>,
    /// The login page: the true sign-in address, when the user gave one.
    /// Always set it from `normalize_login_url`; open it with
    /// `open_site_url`. Only in the vault: never in the quick store or a
    /// share package. Keep it unchanged on an edit that does not touch it.
    #[uniffi(default = None)]
    pub login_url: Option<String>,
    /// A login shared with this device (`SharePackage.logins`) that has a
    /// one-time code: the owner has the code, this device never does. Show
    /// that a code is needed, never a code. Always false in a vault.
    #[uniffi(default = false)]
    pub owner_code: bool,
    /// Retired (SPEC.md 6.28): put away at these Unix seconds, 0 when not.
    /// A retired entry leaves the list, Get, fill and health; the list's
    /// Retired filter shows it, with Restore (set 0).
    #[uniffi(default = 0)]
    pub retired_at: u64,
    /// The login's second factor when it is not a code Vulti holds: SMS,
    /// email, a security key (SPEC.md 6.28). Keep it on an edit that does
    /// not touch it.
    #[uniffi(default = None)]
    pub second_factor: Option<SecondFactor>,
    /// Only on a locked Edit (`edit_of`): set it when the user left the
    /// password as the form showed it. An approved Update then keeps the
    /// login's own password, which may be newer than this device's copy.
    #[uniffi(default = false)]
    pub keeps_password: bool,
    /// Only on a locked Edit (`edit_of`): the fields it changes, of
    /// `edit_fields()` ("password", "username", "notes", "note_line",
    /// "totp", "second_factor", "label"). An approved Update sets only those; the
    /// login keeps the rest. Still fill the whole login: a device from
    /// before this field sets it all.
    #[uniffi(default = [])]
    pub changes: Vec<String>,
    /// With "note_line" in `changes`: the line an Update adds under the
    /// login's notes (put it under `notes` too, for older devices).
    #[uniffi(default = "")]
    pub note_line: String,
    /// The login's label (SPEC.md 6.29): one of `login_labels()`, empty
    /// when not labelled. Keep it on an edit that does not touch it.
    #[uniffi(default = "")]
    pub label: String,
    /// Alternate sites (SPEC.md 6.32): other sites this login also signs
    /// in on, as `clean_alt_hosts` gives them. Keep them on an edit that
    /// does not touch them.
    #[uniffi(default = [])]
    pub alt_hosts: Vec<String>,
    /// Set on an agent's rotation's save (SPEC.md 6.22): a new password
    /// the site has not been seen to take.
    #[uniffi(default = false)]
    pub agent_change: bool,
}

/// A login's alternate sites cleaned for saving: each a normalised host,
/// none the login's own site (`host`), none twice, at most 12.
#[uniffi::export]
pub fn clean_alt_hosts(host: String, alt: Vec<String>) -> Vec<String> {
    vault::clean_alt_hosts(&host, &alt)
}

/// How a site asks for a second factor (SPEC.md 6.28).
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct SecondFactor {
    /// One of `second_factor_methods()`: "app", "sms", "email", "key", "other".
    pub method: String,
    /// Where it goes: a phone number, an address, which key. May be empty.
    pub detail: String,
}

impl From<SecondFactor> for vault::SecondFactor {
    fn from(f: SecondFactor) -> Self {
        Self {
            method: f.method,
            detail: f.detail,
        }
    }
}

impl From<vault::SecondFactor> for SecondFactor {
    fn from(f: vault::SecondFactor) -> Self {
        Self {
            method: f.method,
            detail: f.detail,
        }
    }
}

/// The second-factor methods, in menu order.
#[uniffi::export]
pub fn second_factor_methods() -> Vec<String> {
    vault::SECOND_FACTOR_METHODS
        .iter()
        .map(|s| s.to_string())
        .collect()
}

/// A method's words: "Authenticator app", "Text message", "Email",
/// "Security key", "Other"; the method itself when unknown.
#[uniffi::export]
pub fn second_factor_label(method: String) -> String {
    match method.as_str() {
        "app" => "Authenticator app",
        "sms" => "Text message",
        "email" => "Email",
        "key" => "Security key",
        "other" => "Other",
        _ => return method,
    }
    .to_string()
}

/// The built-in login labels, in menu order (SPEC.md 6.29): "finance",
/// "work", "home", "health", "shopping", "social", "entertainment",
/// "travel", "government", "education", "other".
#[uniffi::export]
pub fn login_labels() -> Vec<String> {
    vault::LABELS.iter().map(|s| s.to_string()).collect()
}

/// A label's words: "Finance", "Home", ..., "Other"; "No label" for an
/// empty one; a custom label as it is.
#[uniffi::export]
pub fn login_label_name(label: String) -> String {
    if label.is_empty() {
        return "No label".into();
    }
    match vault::LABELS.iter().position(|l| *l == label) {
        Some(i) => vault::LABEL_NAMES[i].to_string(),
        None => label,
    }
}

/// A label as the user or an agent typed it, made one to store: a
/// built-in's key or name in any case gives the built-in; anything else is a
/// custom label, trimmed. `Some("")`: no label. `None`: longer than 24
/// characters.
#[uniffi::export]
pub fn clean_label(text: String) -> Option<String> {
    vault::clean_label(&text)
}

/// The labels a menu and the Label sort show, in order: the built-ins but
/// Other, then the custom labels in `in_use` (A to Z), then "other".
#[uniffi::export]
pub fn label_menu(in_use: Vec<String>) -> Vec<String> {
    vault::label_menu(in_use.iter().map(String::as_str))
}

/// One earlier password of a login.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PastPassword {
    pub password: String,
    /// Unix seconds when it stopped being the login's password.
    pub replaced_at: u64,
}

impl From<PastPassword> for vault::PastPassword {
    fn from(p: PastPassword) -> Self {
        Self {
            password: p.password,
            replaced_at: p.replaced_at,
        }
    }
}

impl From<vault::PastPassword> for PastPassword {
    fn from(p: vault::PastPassword) -> Self {
        Self {
            password: p.password,
            replaced_at: p.replaced_at,
        }
    }
}

/// `edited` (an unlocked edit built from `previous`, the version shown)
/// with its password history set: `previous`'s, plus `previous.password`
/// replaced at `now` when the password changed. Call it on every unlocked
/// edit before sealing; every platform must, so all keep the same history.
#[uniffi::export]
pub fn with_password_history(previous: Entry, edited: Entry, now: u64) -> Entry {
    let previous: vault::Entry = previous.into();
    let mut edited: vault::Entry = edited.into();
    edited.carry_password_history(&previous, now);
    edited.into()
}

/// What an item entry carries (see `item_kinds()` for the fields of each
/// kind). Keep fields and kinds you do not know unchanged on an edit.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct Item {
    /// "card", "identity", "wifi", "note" or "ssh"; anything else is a kind
    /// this version does not know: show its title and notes only.
    pub kind: String,
    /// What the user calls it; may be empty (`item_title`).
    pub title: String,
    /// The kind's fields by key. Leave out empty ones.
    pub fields: HashMap<String, String>,
    /// A note's folder on the Files side: names joined by "/", empty for
    /// the top level (`folder_path` cleans a typed one).
    #[uniffi(default = "")]
    pub folder: String,
}

impl From<Item> for vulti_core::item::Item {
    fn from(i: Item) -> Self {
        Self {
            kind: i.kind,
            title: i.title,
            fields: i
                .fields
                .into_iter()
                .filter(|(_, v)| !v.is_empty())
                .collect(),
            folder: vulti_core::blob::folder_path(&i.folder),
        }
    }
}

impl From<vulti_core::item::Item> for Item {
    fn from(mut i: vulti_core::item::Item) -> Self {
        // Moved out, not copied. From here the core cannot wipe them: the
        // app's copy is in Swift's or Kotlin's memory.
        Self {
            kind: std::mem::take(&mut i.kind),
            title: std::mem::take(&mut i.title),
            fields: std::mem::take(&mut i.fields).into_iter().collect(),
            folder: std::mem::take(&mut i.folder),
        }
    }
}

/// One field of an item kind, as the add and edit forms show it.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ItemField {
    /// The key in `Item.fields`.
    pub key: String,
    pub label: String,
    /// Hidden until revealed and copied as a secret, like a password.
    pub secret: bool,
    /// Several lines (keys).
    pub multiline: bool,
    /// Placeholder for the form; may be empty.
    pub hint: String,
    /// When not empty, the value is one of these: offer a picker.
    pub choices: Vec<String>,
    /// A date, stored as YYYY-MM-DD: offer a date picker (and a way to clear it).
    pub date: bool,
}

/// A kind of item and its fields, in form order.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ItemKind {
    /// The value of `Item.kind`.
    pub kind: String,
    /// "Card", "ID", "Wi-Fi", "Secure note", "SSH key".
    pub name: String,
    /// The filter's word: "Cards", "IDs", "Wi-Fi", "Notes", "Secret keys".
    pub plural: String,
    pub fields: Vec<ItemField>,
    /// The kind it is offered and filtered under: its own, or another's.
    /// An SSH key's is "secret": the + menu offers it as a type of Secret
    /// key, and the Secret keys filter shows it.
    pub group: String,
    /// The form has a Title the user types (a note, a secret key).
    pub titled: bool,
    /// The types the + menu offers under this kind, kept in its "type"
    /// field (a secret key's: Private key, API key).
    pub types: Vec<String>,
}

/// Every item kind, in the order the + menu offers them. Every platform
/// builds its item forms, details and filters from this.
#[uniffi::export]
pub fn item_kinds() -> Vec<ItemKind> {
    vulti_core::item::kinds()
        .iter()
        .map(|k| ItemKind {
            kind: k.kind.into(),
            name: k.name.into(),
            plural: k.plural.into(),
            group: k.group.into(),
            titled: k.titled,
            types: k.types.iter().map(|t| (*t).into()).collect(),
            fields: k
                .fields
                .iter()
                .map(|f| ItemField {
                    key: f.key.into(),
                    label: f.label.into(),
                    secret: f.secret,
                    multiline: f.multiline,
                    hint: f.hint.into(),
                    choices: f.choices.iter().map(|c| c.to_string()).collect(),
                    date: f.date,
                })
                .collect(),
        })
        .collect()
}

/// What an item's row is called: its title, else its first non-secret
/// field with a value (a network's name), else the kind's name.
#[uniffi::export]
pub fn item_title(item: Item) -> String {
    vulti_core::item::Item::from(item).display_title()
}

/// The label of a photo kept with a card or an ID: an ID's own name from
/// its fields ("AJ Driver's licence NT photo"), else the item's title, then
/// " photo".
#[uniffi::export]
pub fn item_photo_label(item: Item) -> String {
    vulti_core::item::Item::from(item).photo_label()
}

/// The lowercased text search looks in: title, kind name and non-secret
/// fields. Never a secret.
#[uniffi::export]
pub fn item_search_text(item: Item) -> String {
    vulti_core::item::Item::from(item).search_text()
}

/// A Wi-Fi item's join-network QR text (`WIFI:T:WPA;S:<name>;P:<password>;;`),
/// or `None` for another kind or a network with no name.
#[uniffi::export]
pub fn wifi_qr(item: Item) -> Option<String> {
    vulti_core::item::Item::from(item).wifi_qr()
}

/// A Wi-Fi item from a join-network QR code's text (a router's sticker,
/// Android's or iOS's "Share Wi-Fi"), or `None` when the text is not one.
#[uniffi::export]
pub fn wifi_from_qr(text: String) -> Option<Item> {
    vulti_core::item::Item::from_wifi_qr(&text).map(Item::from)
}

/// An ID from the text lines read off a photo of it (any order, with the
/// rest of the page): its machine-readable zone (passport, ID card), when
/// one passes its check digits. Fills Kind, Name, Number, Issuer and
/// Expires; nothing else.
#[uniffi::export]
pub fn id_from_text(lines: Vec<String>) -> Option<Item> {
    vulti_core::idscan::from_mrz_lines(&lines).map(Item::from)
}

/// An ID from a barcode's text: a US or Canadian driver's licence's PDF417
/// (AAMVA). `None` for any other code.
#[uniffi::export]
pub fn id_from_barcode(text: String) -> Option<Item> {
    vulti_core::idscan::from_aamva(&text).map(Item::from)
}

/// An ID from a card's printed text (its text reader's lines, top to
/// bottom, front and back): a Medicare card, a driver's licence with no
/// barcode the app reads (Australia and others), or another card's labelled
/// number and expiry. The name is read from the front only. `None` when
/// nothing is found.
#[uniffi::export]
pub fn id_from_printed_text(front: Vec<String>, back: Vec<String>) -> Option<Item> {
    vulti_core::idscan::from_printed_text(&front, &back).map(Item::from)
}

/// A card's or ID's photos: the entry ids of its photo file entries, oldest
/// first (the `photos` field, which no form shows).
#[uniffi::export]
pub fn item_photos(item: Item) -> Vec<String> {
    vulti_core::item::Item::from(item).photos()
}

/// The item with these photos (an empty list removes the field).
#[uniffi::export]
pub fn item_with_photos(item: Item, ids: Vec<String>) -> Item {
    Item::from(vulti_core::item::Item::from(item).with_photos(&ids))
}

/// What a file entry says about its file.
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct FileRef {
    /// What the user calls it. Shown in the list.
    pub label: String,
    /// The file's own name, with its extension.
    pub name: String,
    /// Media type as the platform reported it; may be empty.
    pub mime: String,
    /// Length of the file in bytes.
    pub size: u64,
    /// Blob id: where the encrypted file is stored and what it is asked
    /// for by. 64 lowercase hex characters.
    pub blob: String,
    /// The blob's key. Never store or send it outside a sealed entry.
    pub key: String,
    /// The folder the file sits in: names joined by "/", empty for the top
    /// level. Clean a typed one with `folder_path`.
    #[uniffi(default = "")]
    pub folder: String,
}

impl From<FileRef> for vulti_core::blob::FileRef {
    fn from(f: FileRef) -> Self {
        Self {
            label: f.label,
            name: f.name,
            mime: f.mime,
            size: f.size,
            blob: f.blob,
            key: f.key,
            folder: f.folder,
        }
    }
}

impl From<vulti_core::blob::FileRef> for FileRef {
    fn from(f: vulti_core::blob::FileRef) -> Self {
        Self {
            label: f.label,
            name: f.name,
            mime: f.mime,
            size: f.size,
            blob: f.blob,
            key: f.key,
            folder: f.folder,
        }
    }
}

/// A typed folder path made clean: names trimmed, empty ones and "." /
/// ".." dropped, joined by "/".
#[uniffi::export]
pub fn folder_path(folder: String) -> String {
    vulti_core::blob::folder_path(&folder)
}

/// Result of `seal_file`.
#[derive(uniffi::Record)]
pub struct SealedFile {
    /// The encrypted file. Store it under `blob_id` before adding the entry
    /// to the log, so a linked device that asks for it can have it.
    pub blob: Vec<u8>,
    /// Goes into `FileRef.blob`.
    pub blob_id: String,
    /// Goes into `FileRef.key`.
    pub key: String,
}

/// Encrypt a file for the vault under a fresh random key. Refuses files
/// over `max_file_size()`.
#[uniffi::export]
pub fn seal_file(plaintext: Vec<u8>) -> Result<SealedFile> {
    let (blob, blob_id, key) = vulti_core::blob::seal_file(&plaintext, &mut OsRng)?;
    Ok(SealedFile { blob, blob_id, key })
}

/// Decrypt the blob a file entry points at. Fails if it is not that blob.
#[uniffi::export]
pub fn open_file(file: FileRef, blob: Vec<u8>) -> Result<Vec<u8>> {
    Ok(vulti_core::blob::open_file(&file.into(), &blob)?)
}

/// The id of a blob. A blob received from another device is kept only if
/// this equals the id that was asked for.
#[uniffi::export]
pub fn file_blob_id(blob: Vec<u8>) -> String {
    vulti_core::blob::blob_id(&blob)
}

/// True for a well-formed blob id. Check every id that comes from another
/// device before using it as a file name.
#[uniffi::export]
pub fn is_file_blob_id(id: String) -> bool {
    vulti_core::blob::is_blob_id(&id)
}

/// Largest file the vault takes, in bytes.
#[uniffi::export]
pub fn max_file_size() -> u64 {
    vulti_core::blob::MAX_FILE as u64
}

/// Largest blob a device accepts from another, in bytes.
#[uniffi::export]
pub fn max_blob_size() -> u64 {
    vulti_core::blob::MAX_BLOB as u64
}

impl From<Entry> for vault::Entry {
    fn from(e: Entry) -> Self {
        Self {
            login_url: e.login_url,
            id: e.id,
            host: e.host,
            username: e.username,
            password: e.password,
            notes: e.notes,
            quick: e.quick,
            created_at: e.created_at,
            updated_at: e.updated_at,
            deleted: e.deleted,
            file: e.file.map(Into::into),
            // A shared login's "the owner has a code" rides as the marker
            // code, so stores and Get carry it with no new field.
            totp: match e.totp {
                Some(t) => Some(t.into()),
                None if e.owner_code => Some(vulti_core::totp::Totp::owner_marker()),
                None => None,
            },
            passkey: e.passkey.map(Into::into),
            edit_of: e.edit_of,
            password_history: e.password_history.into_iter().map(Into::into).collect(),
            item: e.item.map(Into::into),
            retired_at: e.retired_at,
            second_factor: e.second_factor.map(Into::into),
            keeps_password: e.keeps_password,
            changes: e.changes,
            note_line: e.note_line,
            label: e.label,
            alt_hosts: e.alt_hosts,
            agent_change: e.agent_change,
            // The core stamps a save against the version it read.
            stamps: Default::default(),
        }
    }
}

impl From<vault::Entry> for Entry {
    fn from(e: vault::Entry) -> Self {
        Self {
            id: e.id,
            host: e.host,
            username: e.username,
            password: e.password,
            notes: e.notes,
            quick: e.quick,
            created_at: e.created_at,
            updated_at: e.updated_at,
            deleted: e.deleted,
            file: e.file.map(Into::into),
            owner_code: e
                .totp
                .as_ref()
                .is_some_and(vulti_core::totp::Totp::is_owner_marker),
            totp: e.totp.filter(|t| !t.is_owner_marker()).map(Into::into),
            passkey: e.passkey.map(Into::into),
            edit_of: e.edit_of,
            password_history: e.password_history.into_iter().map(Into::into).collect(),
            item: e.item.map(Into::into),
            login_url: e.login_url,
            retired_at: e.retired_at,
            second_factor: e.second_factor.map(Into::into),
            keeps_password: e.keeps_password,
            changes: e.changes,
            note_line: e.note_line,
            label: e.label,
            alt_hosts: e.alt_hosts,
            agent_change: e.agent_change,
        }
    }
}

/// The login page to store for an address the user gave (typed, shared
/// from a browser, a CSV row's URL), for a login whose site is `site`:
/// scheme, host and path only; the query, the fragment and credentials
/// are dropped; only https and http. `None`: store nothing (not an
/// address, or just `https://<site>/`).
#[uniffi::export]
pub fn normalize_login_url(address: String, site: String) -> Option<String> {
    vulti_core::login_page::normalize_login_url(&address, &site)
}

/// What "Open site" and "Change password on site" open: the login page if
/// the login has one, otherwise `https://<host>/`. `None` without either.
#[uniffi::export]
pub fn open_site_url(host: String, login_url: Option<String>) -> Option<String> {
    vulti_core::login_page::open_url(&host, login_url.as_deref())
}

/// The string that is hashed for a quick-tier lookup: lowercase registrable
/// domain. Use it wherever hosts are compared so every platform agrees.
#[uniffi::export]
pub fn normalize_host(host: String) -> Result<String> {
    Ok(vulti_core::quick::normalize_host(&host)?)
}

/// The device-key operations a quick-store rebuild of `entries` needs (one
/// per site name, IP address and file label that is no site's name), for a
/// progress bar: what a `QuickKeyMemo` counts as the rebuild goes.
#[uniffi::export]
pub fn quick_key_operations(entries: Vec<Entry>) -> u32 {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    vulti_core::quick::key_operations(&entries) as u32
}

// ---------------------------------------------------------------- key share

/// A share of the vault key (P-384), with its share `k_j` of the Shamir key
/// (docs/PQ-HYBRID.md 5). Its blob is `{"v3": ..}`.
#[derive(Clone, Serialize, Deserialize)]
struct Share {
    v3: sharing::KeyShare<NistP384>,
}

/// The public shares (`KeyShare.public_shares`): `{"v3": ..}`, and beside
/// it `"sign"`, the signing root's, in a vault that has one
/// (docs/SPEC.md 6.31).
#[derive(Serialize, Deserialize)]
struct Public {
    v3: PublicShares<NistP384>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sign: Option<PublicShares<Ed25519>>,
}

/// A dealing: `{"v3": ..}`, and beside it `"sign"`, the dealer's dealing
/// for the signing root.
#[derive(Serialize, Deserialize)]
struct AnyDealing {
    v3: Dealing<NistP384>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sign: Option<Dealing<Ed25519>>,
}

/// A P-384 contribution and the member's actual Shamir share `k_j`.
/// Both devices exchange these messages inside the encrypted session.
#[derive(Serialize, Deserialize)]
struct Partial {
    v3: PartialUnlock<NistP384>,
    k: p256::Scalar,
}

impl Drop for Partial {
    fn drop(&mut self) {
        self.k.zeroize();
    }
}

/// What a dealer sends one member: its share of `x`, and its share of `k`
/// (from every reshare participant; in a setup, from device 1 alone, which
/// deals `k`).
#[derive(Serialize, Deserialize)]
struct Part3 {
    x: p384::Scalar,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    k: Option<p256::Scalar>,
    /// Its share of the dealer's polynomial for the signing root.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    s: Option<RootScalar>,
}

impl Drop for Part3 {
    fn drop(&mut self) {
        self.x.zeroize();
        if let Some(k) = self.k.as_mut() {
            k.zeroize();
        }
        if let Some(s) = self.s.as_mut() {
            s.zeroize();
        }
    }
}

/// `{"v3": value}`.
#[derive(Serialize)]
struct Tagged<'a, T> {
    v3: &'a T,
}

/// `{"v3": value, "sign": value}`: [`Public`] and [`AnyDealing`], borrowed.
#[derive(Serialize)]
struct TaggedWithSign<'a, T, S> {
    v3: &'a T,
    #[serde(skip_serializing_if = "Option::is_none")]
    sign: Option<&'a S>,
}

/// This device's share of the vault key. Persist `to_bytes()` in the
/// hardware-backed keychain, never in plain files.
#[derive(uniffi::Object)]
pub struct KeyShare {
    share: Share,
    /// Device 1 of a setup: the `k` it dealt, to wrap the vault secret
    /// (`create_vault_unlocked`). Only in memory, never in the blob.
    dealt_k: Option<p256::Scalar>,
}

impl Drop for KeyShare {
    fn drop(&mut self) {
        if let Some(k) = self.dealt_k.as_mut() {
            k.zeroize();
        }
    }
}

impl KeyShare {
    fn of(v3: sharing::KeyShare<NistP384>) -> Arc<Self> {
        Arc::new(Self {
            share: Share { v3 },
            dealt_k: None,
        })
    }

    fn inner(&self) -> &sharing::KeyShare<NistP384> {
        &self.share.v3
    }

    fn group(&self) -> &p384::PublicKey {
        &self.share.v3.public.group_public
    }

    fn root(&self) -> Result<&frost::RootShare> {
        self.inner()
            .sign
            .as_deref()
            .ok_or_else(|| vulti_core::Error::NoSigningRoot.into())
    }
}

/// `data` as something the key `key_id` of `root` may sign.
fn signable(root: &frost::RootShare, key_id: &[u8], data: &[u8]) -> Result<ssh::Signable> {
    let key = ssh::ed25519_blob(&frost::public_key(&root.public, key_id)?);
    Ok(ssh::Signable::parse(data, &key)?)
}

/// What `KeyShare.ssh_cosign` answers: the co-signer's commitment and
/// signature share, hex. Its blob is `{"v3": ..}`.
#[derive(Serialize, Deserialize)]
struct Cosigned {
    c: String,
    s: String,
}

#[derive(Deserialize)]
struct AnyCosigned {
    v3: Cosigned,
}

/// A new SSH key two devices sign with together (`KeyShare.ssh_new_key`).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SshKey {
    /// 16 bytes; the key's item keeps it as hex in its `key_id` field.
    pub key_id: Vec<u8>,
    /// Its public key blob (`ssh_authorized_key` makes the line).
    pub public_key: Vec<u8>,
}

/// A device's share of the signing root alone (docs/SPEC.md 6.31): what it
/// signs with while its vault is locked. Kept sealed to the device's
/// hardware key beside its quick store (`KeyShare.ssh_sealed_share`) and
/// opened under one user check (`ssh_open_share`). It holds no share of
/// the vault key.
#[derive(uniffi::Object)]
pub struct SshShare {
    root: frost::RootShare,
}

impl SshShare {
    fn public_key_of(&self, key_id: &[u8]) -> Result<Vec<u8>> {
        Ok(ssh::ed25519_blob(&frost::public_key(
            &self.root.public,
            key_id,
        )?))
    }

    fn sign_with(&self, key_id: Vec<u8>) -> Result<Arc<SshSignSession>> {
        let root = self.root.clone();
        let (nonces, commitment) = frost::commit(&root, &key_id)?;
        Ok(Arc::new(SshSignSession {
            root,
            key_id,
            commitment,
            nonces: Mutex::new(Some(nonces)),
        }))
    }

    fn cosign_with(
        &self,
        key_id: &[u8],
        data: &[u8],
        asker: u8,
        commitment: &[u8],
    ) -> Result<Vec<u8>> {
        let message = signable(&self.root, key_id, data)?;
        let done = frost::cosign(&self.root, key_id, &message, asker, commitment)?;
        to_blob(&Tagged {
            v3: &Cosigned {
                c: hex_of(&done.commitment),
                s: hex_of(&done.share),
            },
        })
    }
}

#[uniffi::export]
impl SshShare {
    pub fn device_id(&self) -> u8 {
        self.root.id
    }

    /// The signing root's epoch: two shares sign together only at the same one.
    pub fn epoch(&self) -> u32 {
        self.root.public.epoch
    }

    /// As `KeyShare.ssh_public_key`.
    pub fn public_key(&self, key_id: Vec<u8>) -> Result<Vec<u8>> {
        self.public_key_of(&key_id)
    }

    /// As `KeyShare.ssh_sign`.
    pub fn sign(&self, key_id: Vec<u8>) -> Result<Arc<SshSignSession>> {
        self.sign_with(key_id)
    }

    /// As `KeyShare.ssh_cosign`, with its ONLY.
    pub fn cosign(
        &self,
        key_id: Vec<u8>,
        data: Vec<u8>,
        asker: u8,
        commitment: Vec<u8>,
    ) -> Result<Vec<u8>> {
        self.cosign_with(&key_id, &data, asker, &commitment)
    }
}

/// Opens this device's kept share of the signing root
/// (`KeyShare.ssh_sealed_share`). One device-key operation, so call it
/// under a user check that said what is to be signed. `own_key` is the
/// key's public half.
#[uniffi::export]
pub fn ssh_open_share(
    key: Arc<dyn DeviceKeyProvider>,
    own_key: Vec<u8>,
    sealed: Vec<u8>,
) -> Result<Arc<SshShare>> {
    let own = PublicKey::from_sec1_bytes(&own_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    if sealed.len() > 16 * 1024 {
        return Err(VultiError::Malformed {
            reason: "signing share too large".into(),
        });
    }
    let mut plain = frost::open_kept(&Adapter(key.as_ref()), &own, &sealed)?;
    let root = from_blob::<frost::RootShare>(&plain);
    plain.zeroize();
    Ok(Arc::new(SshShare { root: root? }))
}

/// The asking device's side of one signature (`KeyShare.ssh_sign`). Its
/// nonces sign once: `finish` works a single time.
#[derive(uniffi::Object)]
pub struct SshSignSession {
    root: frost::RootShare,
    key_id: Vec<u8>,
    commitment: Vec<u8>,
    nonces: Mutex<Option<frost::Nonces>>,
}

#[uniffi::export]
impl SshSignSession {
    /// To send the other device, with the key id and the bytes to sign.
    pub fn commitment(&self) -> Vec<u8> {
        self.commitment.clone()
    }

    /// The signature of `data`, as an SSH signature blob for the agent's
    /// answer, from the answer `cosigned` of device `cosigner`
    /// (`KeyShare.ssh_cosign`). Checked before it is returned: a wrong
    /// answer fails, and so does a second call.
    pub fn finish(&self, data: Vec<u8>, cosigner: u8, cosigned: Vec<u8>) -> Result<Vec<u8>> {
        let nonces = self
            .nonces
            .lock()
            .map_err(|_| vulti_core::Error::SignFailed)?
            .take()
            .ok_or(vulti_core::Error::SignFailed)?;
        let theirs = from_blob::<AnyCosigned>(&cosigned)?.v3;
        let message = signable(&self.root, &self.key_id, &data)?;
        let commitments = BTreeMap::from([
            (self.root.id, self.commitment.clone()),
            (cosigner, unhex(&theirs.c)?),
        ]);
        let mine = frost::sign_share(&self.root, &self.key_id, &message, &commitments, nonces)?;
        let shares = BTreeMap::from([(self.root.id, mine), (cosigner, unhex(&theirs.s)?)]);
        let signature = frost::aggregate(
            &self.root.public,
            &self.key_id,
            &message,
            &commitments,
            &shares,
        )?;
        Ok(ssh::ed25519_signature(&signature))
    }
}

#[uniffi::export]
impl KeyShare {
    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self {
            share: from_blob(&bytes)?,
            dealt_k: None,
        }))
    }

    pub fn to_bytes(&self) -> Result<Vec<u8>> {
        to_blob(&self.share)
    }

    pub fn device_id(&self) -> u8 {
        self.inner().id
    }

    /// Increases by one on every reshare.
    pub fn epoch(&self) -> u32 {
        self.inner().public.epoch
    }

    /// The ids that hold a share, devices and the emergency key alike:
    /// [1, 2, 3], [1, 2, 3, 4] (three devices and a key), [1, 2, 4] (two
    /// devices and their key) or [1, 4, 5] (one device, a code and a key). An id may be in it with no device yet (after
    /// a recovery, before the third device is added).
    pub fn members(&self) -> Vec<u8> {
        self.inner()
            .public
            .verification_shares
            .keys()
            .copied()
            .collect()
    }

    /// Whether the sharing has an emergency key (id 4). Says nothing about
    /// whether the user still has it.
    pub fn has_emergency_key(&self) -> bool {
        self.members()
            .contains(&vulti_core::emergency::EMERGENCY_ID)
    }

    /// A one-device vault (docs/SPEC.md 6.27): members 1, 4 and 5.
    pub fn is_one_device(&self) -> bool {
        self.members()
            .into_iter()
            .eq(vulti_core::emergency::ONE_DEVICE_MEMBERS)
    }

    /// The emergency key's share sealed under a hidden picture key
    /// (`HiddenPicture.seal`), kept with this share; nil when the key is a
    /// code, or there is none.
    pub fn sealed_key(&self) -> Option<Vec<u8>> {
        self.inner().sealed_key.clone()
    }

    /// This share keeping `sealed` (from `HiddenPicture.seal`, sent by the
    /// host of an export), to save in its place.
    pub fn with_sealed_key(&self, sealed: Vec<u8>) -> Arc<KeyShare> {
        let mut share = self.share.clone();
        share.v3.sealed_key = Some(sealed);
        Arc::new(Self {
            share,
            dealt_k: self.dealt_k,
        })
    }

    /// Public description of the sharing. Not secret; sync it freely.
    pub fn public_shares(&self) -> Result<Vec<u8>> {
        to_blob(&TaggedWithSign {
            v3: &self.inner().public,
            sign: self.inner().sign.as_deref().map(|s| &s.public),
        })
    }

    /// Whether this vault's devices have made their signing root
    /// (docs/SPEC.md 6.31): the SSH keys two devices sign with together.
    /// A vault without one gets it at its next key change.
    pub fn has_signing_root(&self) -> bool {
        self.inner().sign.is_some()
    }

    /// The signing root's epoch: two shares sign together only at the same
    /// one. Nil without a root.
    pub fn signing_epoch(&self) -> Option<u32> {
        self.inner().sign.as_deref().map(|s| s.public.epoch)
    }

    /// A new SSH key that two devices sign with together: a random key id
    /// and the public key it gives. Needs no other device and changes no
    /// share; save both in the key's item.
    pub fn ssh_new_key(&self) -> Result<SshKey> {
        let mut key_id = [0u8; frost::KEY_ID_LEN];
        rand_core::Rng::fill_bytes(&mut OsRng, &mut key_id);
        Ok(SshKey {
            key_id: key_id.to_vec(),
            public_key: self.ssh_public_key(key_id.to_vec())?,
        })
    }

    /// The public key blob of the key `key_id`.
    pub fn ssh_public_key(&self, key_id: Vec<u8>) -> Result<Vec<u8>> {
        let key = frost::public_key(&self.root()?.public, &key_id)?;
        Ok(ssh::ed25519_blob(&key))
    }

    /// This device's share of the signing root alone, sealed to its own
    /// hardware key `device_key` (X9.63), to keep beside the quick store:
    /// `ssh_open_share` opens it under one user check, so the device signs
    /// while its vault is locked. Written again after every key change.
    pub fn ssh_sealed_share(&self, device_key: Vec<u8>) -> Result<Vec<u8>> {
        let recipient =
            PublicKey::from_sec1_bytes(&device_key).map_err(|_| VultiError::Malformed {
                reason: "bad device key".into(),
            })?;
        let mut plain = to_blob(self.root()?)?;
        let sealed = frost::seal_kept(&recipient, &plain, &mut OsRng);
        plain.zeroize();
        Ok(sealed?)
    }

    /// The asking device's first step of a signature with the key `key_id`
    /// (docs/SPEC.md 6.31): its commitment, to send the other device with
    /// the bytes to sign.
    pub fn ssh_sign(&self, key_id: Vec<u8>) -> Result<Arc<SshSignSession>> {
        SshShare {
            root: self.root()?.clone(),
        }
        .sign_with(key_id)
    }

    /// The other device's whole part of a signature of `data` with the key
    /// `key_id`, asked by device `asker` with its `commitment`
    /// (`SshSignSession.commitment`): the answer to send back. ONLY call
    /// after authenticating the asking device and showing the user what
    /// `ssh_describe` says `data` is; it fails for anything that is not an
    /// SSH sign-in with this key or an SSH signature.
    pub fn ssh_cosign(
        &self,
        key_id: Vec<u8>,
        data: Vec<u8>,
        asker: u8,
        commitment: Vec<u8>,
    ) -> Result<Vec<u8>> {
        SshShare {
            root: self.root()?.clone(),
        }
        .cosign_with(&key_id, &data, asker, &commitment)
    }

    /// The vault's public key, X9.63: 97 bytes (P-384). A new device must
    /// compare this with the value in the pairing QR before accepting a
    /// reshare.
    pub fn vault_public_key(&self) -> Vec<u8> {
        self.group().to_sec1_point(false).as_bytes().to_vec()
    }

    /// Includes a proof for this wrapper and the member's Shamir share of `k`.
    /// Before sending to a peer, authenticate it, check the challenge
    /// against the selected vault and obtain user approval. The peer
    /// can then recover the full vault secret.
    pub fn partial_unlock(&self, challenge: Vec<u8>) -> Result<Vec<u8>> {
        let challenge =
            p384::PublicKey::from_sec1_bytes(&challenge).map_err(|_| VultiError::Malformed {
                reason: "bad unlock challenge".into(),
            })?;
        let s = self.inner();
        to_blob(&Partial {
            v3: vulti_core::unlock::partial_unlock(s, &challenge, &mut OsRng)?,
            k: s.pq.ok_or_else(|| VultiError::Malformed {
                reason: "no share of k".into(),
            })?,
        })
    }
}

// ---------------------------------------------------------------------- SSH

/// What a request to sign with an SSH key is (`ssh_describe`).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SshRequest {
    /// A sign-in as `user`. `host_key` is the server's public key blob when
    /// the client named it (OpenSSH 8.9 and later): `ssh_fingerprint` of it
    /// is what `known_hosts` and the server's first-connection prompt show.
    Login {
        user: String,
        host_key: Option<Vec<u8>>,
    },
    /// A signature of a file or message of the kind `namespace`: "git" for
    /// a commit or tag, "file".
    Signature { namespace: String },
}

/// What `data` is, if Vulti may sign it with the key whose public key blob
/// is `key` (docs/SPEC.md 6.31): an SSH sign-in with that very key, or an
/// SSH signature. Fails for anything else. Every device that takes part in
/// a signature calls this on the bytes it is asked to sign and shows the
/// user the answer.
#[uniffi::export]
pub fn ssh_describe(data: Vec<u8>, key: Vec<u8>) -> Result<SshRequest> {
    Ok(match ssh::Signable::parse(&data, &key)?.what() {
        ssh::SshUse::Login { user, host_key } => SshRequest::Login {
            user: user.clone(),
            host_key: host_key.clone(),
        },
        ssh::SshUse::Signature { namespace } => SshRequest::Signature {
            namespace: namespace.clone(),
        },
    })
}

/// The public key blob of a key in a device's hardware, from its X9.63
/// form (P-256, 65 bytes): an `ecdsa-sha2-nistp256` key.
#[uniffi::export]
pub fn ssh_device_key(x963: Vec<u8>) -> Result<Vec<u8>> {
    Ok(ssh::ecdsa_p256_blob(&x963)?)
}

/// The SSH signature blob of a hardware key's signature (ECDSA P-256 over
/// SHA-256, DER), for the agent's answer.
#[uniffi::export]
pub fn ssh_device_signature(der: Vec<u8>) -> Result<Vec<u8>> {
    Ok(ssh::ecdsa_p256_signature(&der)?)
}

/// The `authorized_keys` line of a public key blob: what the user copies
/// to a server or to GitHub, and what the key's item keeps as its public
/// key.
#[uniffi::export]
pub fn ssh_authorized_key(blob: Vec<u8>, comment: String) -> Result<String> {
    Ok(ssh::authorized_key(&blob, &comment)?)
}

/// The public key blob on an `authorized_keys` line, if it is of a kind
/// Vulti signs with (`ssh-ed25519`, `ecdsa-sha2-nistp256`).
#[uniffi::export]
pub fn ssh_key_blob(line: String) -> Result<Vec<u8>> {
    Ok(ssh::authorized_key_blob(&line)?)
}

/// A public key blob's fingerprint, as `ssh-keygen -l` prints it.
#[uniffi::export]
pub fn ssh_fingerprint(blob: Vec<u8>) -> String {
    ssh::fingerprint(&blob)
}

/// The item field that holds a co-signed key's id, as hex.
#[uniffi::export]
pub fn ssh_key_id_field() -> String {
    ssh::KEY_ID.into()
}

/// The item field that says who signs with a key: `ssh_signer_two()`, or
/// `device:<id>` for a key in that device's hardware. A key without it is
/// a pasted key: stored, never signed with.
#[uniffi::export]
pub fn ssh_signer_field() -> String {
    ssh::SIGNER.into()
}

/// The signer field's value for a key two devices sign with together.
#[uniffi::export]
pub fn ssh_signer_two() -> String {
    ssh::SIGNER_TWO.into()
}

/// A request to the SSH agent (`ssh_agent_request`).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SshAgentRequest {
    /// List the keys: answer `ssh_agent_identities`.
    Identities,
    /// Sign `data` with the key whose public key blob is `key`: answer
    /// `ssh_agent_signature`, or `ssh_agent_failure`.
    Sign { key: Vec<u8>, data: Vec<u8> },
    /// Anything else: answer `ssh_agent_failure`.
    Other,
}

/// A key the agent lists: its public key blob and its comment.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SshIdentity {
    pub blob: Vec<u8>,
    pub comment: String,
}

/// The length of the body after an agent frame's four-byte header; nil
/// when it is no request (empty, or over 256 KiB): close the connection.
#[uniffi::export]
pub fn ssh_agent_body_length(header: Vec<u8>) -> Option<u32> {
    ssh::agent_body_length(&header)
}

/// Read an agent request's body.
#[uniffi::export]
pub fn ssh_agent_request(body: Vec<u8>) -> SshAgentRequest {
    match ssh::agent_request(&body) {
        ssh::AgentRequest::Identities => SshAgentRequest::Identities,
        ssh::AgentRequest::Sign { key, data } => SshAgentRequest::Sign { key, data },
        ssh::AgentRequest::Other => SshAgentRequest::Other,
    }
}

/// The agent's answer to a list request: a whole frame.
#[uniffi::export]
pub fn ssh_agent_identities(keys: Vec<SshIdentity>) -> Vec<u8> {
    let keys: Vec<_> = keys.into_iter().map(|k| (k.blob, k.comment)).collect();
    ssh::agent_identities(&keys)
}

/// The agent's answer to a sign request: a whole frame around an SSH
/// signature blob (`SshSignSession.finish`, `ssh_device_signature`).
#[uniffi::export]
pub fn ssh_agent_signature(signature: Vec<u8>) -> Vec<u8> {
    ssh::agent_signature(&signature)
}

/// The agent's answer to anything it refuses: a whole frame.
#[uniffi::export]
pub fn ssh_agent_failure() -> Vec<u8> {
    ssh::agent_failure()
}

/// A dealer's secret side, kept until each member's share is sent: a
/// setup's or a reshare's.
struct Dealer {
    secret: DealerSecret<NistP384>,
    dealing: Dealing<NistP384>,
    /// Its polynomial for `k`: every reshare participant, and a setup's
    /// device 1.
    k: Option<pq_share::Poly>,
    /// Its dealing for the signing root (docs/SPEC.md 6.31): a new root's
    /// in a setup and in a reshare of a vault that has none, else a
    /// reshare's.
    sign: (DealerSecret<Ed25519>, Dealing<Ed25519>),
}

impl Dealer {
    fn dealing(&self) -> Result<Vec<u8>> {
        to_blob(&TaggedWithSign {
            v3: &self.dealing,
            sign: Some(&self.sign.1),
        })
    }

    fn share_for(&self, recipient: u8) -> Result<Vec<u8>> {
        to_blob(&Part3 {
            x: self.secret.share_for(recipient)?,
            k: self
                .k
                .as_ref()
                .map(|p| p.share_for(recipient))
                .transpose()?,
            s: Some(self.sign.0.share_for(recipient)?),
        })
    }
}

/// The dealings for the vault key, and for the signing root when every
/// dealer sent one (a device on an older version sends none: then there is
/// no root to make or keep).
#[allow(clippy::type_complexity)]
fn dealings_of(
    blobs: &[Vec<u8>],
) -> Result<(Vec<Dealing<NistP384>>, Option<Vec<Dealing<Ed25519>>>)> {
    let all = parse_all::<AnyDealing>(blobs)?;
    let sign = all.iter().map(|d| d.sign.clone()).collect();
    Ok((all.into_iter().map(|d| d.v3).collect(), sign))
}

/// Each dealer's share of its signing-root polynomial for this member, when
/// every one of `dealers` sent one.
fn sign_parts(parts: &BTreeMap<u8, Part3>, dealers: &[u8]) -> Option<BTreeMap<u8, RootScalar>> {
    dealers
        .iter()
        .map(|d| Some((*d, parts.get(d)?.s?)))
        .collect()
}

fn parse_parts(shares: HashMap<u8, Vec<u8>>) -> Result<BTreeMap<u8, Part3>> {
    shares
        .into_iter()
        .map(|(dealer, blob)| Ok((dealer, from_blob(&blob)?)))
        .collect()
}

fn no_k(device: u8) -> VultiError {
    VultiError::BadPeer {
        device,
        reason: "no share of k".into(),
    }
}

// -------------------------------------------------------------- vault setup

/// One member's side of the initial vault setup.
///
/// 1. Every member creates a session with the same `context` (a random
///    session id from the pairing QR) and broadcasts `dealing()`.
/// 2. Every member sends `share_for(n)` privately to member `n`, over a
///    channel encrypted to that device's pairing key.
/// 3. Every member calls `finalize` with all three dealings and the three
///    shares addressed to it (its own included).
///
/// Each member contributes to distributed generation of the P-384 key.
/// Device 1 also deals the separate Shamir key `k` and keeps it in its
/// in-memory `KeyShare` for `create_vault_unlocked`.
/// With three devices, each runs one role. With two devices, the host
/// also runs role 4 and both devices temporarily handle the emergency
/// share. With one device, the host runs roles 1, 4 and 5.
#[derive(uniffi::Object)]
pub struct SetupSession {
    me: u8,
    members: Vec<u8>,
    context: Vec<u8>,
    dealer: Dealer,
}

impl SetupSession {
    fn make(device_id: u8, context: Vec<u8>, members: &[u8]) -> Result<Arc<Self>> {
        if !members.contains(&device_id) {
            return Err(vulti_core::Error::BadDeviceId.into());
        }
        let (secret, dealing) =
            sharing::dkg_deal_on::<NistP384>(device_id, THRESHOLD, &context, &mut OsRng)?;
        let k = if device_id == members[0] {
            Some(pq_share::Poly::new(
                p256::Scalar::random(&mut OsRng),
                THRESHOLD,
                &mut OsRng,
            )?)
        } else {
            None
        };
        let sign = sharing::dkg_deal_on::<Ed25519>(device_id, THRESHOLD, &context, &mut OsRng)?;
        Ok(Arc::new(Self {
            me: device_id,
            members: members.to_vec(),
            context,
            dealer: Dealer {
                secret,
                dealing,
                k,
                sign,
            },
        }))
    }
}

#[uniffi::export]
impl SetupSession {
    /// Three-device setup: members 1, 2 and 3.
    #[uniffi::constructor]
    pub fn new(device_id: u8, context: Vec<u8>) -> Result<Arc<Self>> {
        Self::make(device_id, context, &MEMBERS)
    }

    /// Two-device setup: members 1, 2 and the emergency key (4). The host
    /// makes one for 1 and one for 4; the phone one for 2.
    #[uniffi::constructor]
    pub fn two_devices(device_id: u8, context: Vec<u8>) -> Result<Arc<Self>> {
        Self::make(device_id, context, &TWO_DEVICE_MEMBERS)
    }

    /// One-device setup (docs/SPEC.md 6.27): members 1, 4 and 5. The
    /// device makes all three, in memory, and plays every part itself.
    #[uniffi::constructor]
    pub fn one_device(device_id: u8, context: Vec<u8>) -> Result<Arc<Self>> {
        Self::make(
            device_id,
            context,
            &vulti_core::emergency::ONE_DEVICE_MEMBERS,
        )
    }

    /// The members of this setup, in order: [1, 2, 3], [1, 2, 4] or
    /// [1, 4, 5].
    pub fn members(&self) -> Vec<u8> {
        self.members.clone()
    }

    pub fn dealing(&self) -> Result<Vec<u8>> {
        self.dealer.dealing()
    }

    /// SECRET. Send only to `recipient`, encrypted.
    pub fn share_for(&self, recipient: u8) -> Result<Vec<u8>> {
        self.dealer.share_for(recipient)
    }

    pub fn finalize(
        &self,
        dealings: Vec<Vec<u8>>,
        shares_for_me: HashMap<u8, Vec<u8>>,
    ) -> Result<Arc<KeyShare>> {
        let parts = parse_parts(shares_for_me)?;
        let xs = parts.iter().map(|(d, p)| (*d, p.x)).collect();
        let k_dealer = self.members[0];
        let k_me = parts
            .get(&k_dealer)
            .and_then(|p| p.k)
            .ok_or_else(|| no_k(k_dealer))?;
        let (dealings, sign_dealings) = dealings_of(&dealings)?;
        let share = sharing::dkg_finalize(
            self.me,
            THRESHOLD,
            &self.members,
            &self.context,
            &dealings,
            &xs,
        )?;
        let root = match (sign_dealings, sign_parts(&parts, &self.members)) {
            (Some(dealings), Some(shares)) => Some(sharing::dkg_finalize::<Ed25519>(
                self.me,
                THRESHOLD,
                &self.members,
                &self.context,
                &dealings,
                &shares,
            )?),
            _ => None,
        };
        Ok(Arc::new(KeyShare {
            share: Share {
                v3: share.with_pq(k_me).with_sign(root),
            },
            dealt_k: self.dealer.k.as_ref().map(pq_share::Poly::constant),
        }))
    }
}

// ------------------------------------------------------------------ reshare

/// A surviving device's side of replacing a lost device. Both survivors
/// create one with the same `participants` (their two ids), broadcast
/// `dealing()` and send `share_for(n)` privately to all three ids: each
/// other, themselves, and the replacement device.
#[derive(uniffi::Object)]
pub struct ReshareSession {
    dealer: Dealer,
}

#[uniffi::export]
impl ReshareSession {
    #[uniffi::constructor]
    pub fn new(current: &KeyShare, participants: Vec<u8>) -> Result<Arc<Self>> {
        let s = current.inner();
        let (secret, dealing) = sharing::reshare_deal(s, &participants, THRESHOLD, &mut OsRng)?;
        let k_me = s.pq.ok_or_else(|| no_k(s.id))?;
        let k = pq_share::Poly::reshare(s.id, &k_me, &participants, THRESHOLD, &mut OsRng)?;
        // The signing root goes where the vault key goes. A vault that has
        // none yet gets one here: the participants deal a new one.
        let sign = match s.sign.as_deref() {
            Some(root) => sharing::reshare_deal(root, &participants, THRESHOLD, &mut OsRng)?,
            None => sharing::dkg_deal_on::<Ed25519>(
                s.id,
                THRESHOLD,
                &root_context(&s.public, &participants),
                &mut OsRng,
            )?,
        };
        Ok(Arc::new(Self {
            dealer: Dealer {
                secret,
                dealing,
                k: Some(k),
                sign,
            },
        }))
    }

    pub fn dealing(&self) -> Result<Vec<u8>> {
        self.dealer.dealing()
    }

    /// SECRET. Send only to `recipient`, encrypted.
    pub fn share_for(&self, recipient: u8) -> Result<Vec<u8>> {
        self.dealer.share_for(recipient)
    }
}

/// Every reshare's last step, for a new set `members`.
fn finalize_reshare(
    device_id: u8,
    old_public_shares: &[u8],
    participants: &[u8],
    members: &[u8],
    dealings: Vec<Vec<u8>>,
    shares_for_me: HashMap<u8, Vec<u8>>,
) -> Result<Arc<KeyShare>> {
    let Public {
        v3: old,
        sign: old_root,
    } = from_blob::<Public>(old_public_shares)?;
    let parts = parse_parts(shares_for_me)?;
    let xs = parts.iter().map(|(d, p)| (*d, p.x)).collect();
    let ks = participants
        .iter()
        .map(|p| parts.get(p).and_then(|x| x.k).ok_or_else(|| no_k(*p)))
        .collect::<Result<Vec<_>>>()?;
    let (dealings, sign_dealings) = dealings_of(&dealings)?;
    let share = sharing::reshare_finalize(
        device_id,
        &old,
        participants,
        THRESHOLD,
        members,
        &dealings,
        &xs,
    )?;
    // The signing root: reshared when the vault has one, made when it has
    // none. A participant on an older version deals nothing for it; then
    // the new shares have no root, and the next reshare makes one.
    let root = match (sign_dealings, sign_parts(&parts, participants)) {
        (Some(dealings), Some(shares)) => Some(match &old_root {
            Some(old_root) => sharing::reshare_finalize::<Ed25519>(
                device_id,
                old_root,
                participants,
                THRESHOLD,
                members,
                &dealings,
                &shares,
            )?,
            None => sharing::dkg_finalize_from::<Ed25519>(
                device_id,
                THRESHOLD,
                participants,
                members,
                &root_context(&old, participants),
                &dealings,
                &shares,
            )?,
        }),
        _ => None,
    };
    Ok(KeyShare::of(
        share.with_pq(pq_share::sum(&ks)).with_sign(root),
    ))
}

/// The context of the dealings that make a signing root during a reshare
/// from the sharing `old`.
fn root_context(old: &PublicShares<NistP384>, participants: &[u8]) -> Vec<u8> {
    frost::root_context(
        old.group_public.to_sec1_point(true).as_bytes(),
        old.epoch,
        participants,
    )
}

/// Run by all three devices of the new set to obtain their new share.
/// `old_public_shares` is the pre-reshare `KeyShare.public_shares()`. A
/// replacement device receives it from a survivor and MUST check the
/// resulting `vault_public_key()` against the pairing QR.
#[uniffi::export]
pub fn reshare_finalize(
    device_id: u8,
    old_public_shares: Vec<u8>,
    participants: Vec<u8>,
    dealings: Vec<Vec<u8>>,
    shares_for_me: HashMap<u8, Vec<u8>>,
) -> Result<Arc<KeyShare>> {
    finalize_reshare(
        device_id,
        &old_public_shares,
        &participants,
        &MEMBERS,
        dealings,
        shares_for_me,
    )
}

// ------------------------------------------------------------ emergency key

/// The id of the emergency key's share (docs/SPEC.md 6.18): 4.
#[uniffi::export]
pub fn emergency_device_id() -> u8 {
    vulti_core::emergency::EMERGENCY_ID
}

/// The id of a one-device vault's second key (docs/SPEC.md 6.27): 5. The
/// apps draw it as the picture key, and 4 as the QR code.
#[uniffi::export]
pub fn spare_key_id() -> u8 {
    vulti_core::emergency::SPARE_ID
}

/// The shortest emergency-key passphrase, in characters after trimming.
#[uniffi::export]
pub fn min_passphrase_length() -> u32 {
    vulti_core::emergency::MIN_PASSPHRASE as u32
}

/// The members an export deals to: every device taking part (all of the
/// vault's devices) and the emergency key. Three devices: [1, 2, 3, 4];
/// two devices: their ids and 4.
#[uniffi::export]
pub fn emergency_members(participants: Vec<u8>) -> Vec<u8> {
    vulti_core::emergency::export_members(&participants)
}

/// Make a new code and key, in a one-device vault (docs/SPEC.md 6.27): like
/// `reshare_finalize`, but the new set is the device and its code and key
/// (1, 4 and 5). The participants are the device and the key it was opened
/// with (`[1, 4]` or `[1, 5]`); the device runs every part, so it calls this
/// for 1, 4 and 5 in turn. Both old keys stop working.
#[uniffi::export]
pub fn new_keys_finalize(
    device_id: u8,
    old_public_shares: Vec<u8>,
    participants: Vec<u8>,
    dealings: Vec<Vec<u8>>,
    shares_for_me: HashMap<u8, Vec<u8>>,
) -> Result<Arc<KeyShare>> {
    finalize_reshare(
        device_id,
        &old_public_shares,
        &participants,
        &vulti_core::emergency::ONE_DEVICE_MEMBERS,
        dealings,
        shares_for_me,
    )
}

/// Add device, in a one-device vault (docs/SPEC.md 6.27 "Add device"):
/// like `reshare_finalize`, but the new set is a two-device vault's
/// (1, 2 and 4). The participants are the device and the key it was opened
/// with (`[1, 4]` or `[1, 5]`). The host calls this for 1 and for the new
/// key (4), the new device for 2. Both old keys stop working.
#[uniffi::export]
pub fn add_device_finalize(
    device_id: u8,
    old_public_shares: Vec<u8>,
    participants: Vec<u8>,
    dealings: Vec<Vec<u8>>,
    shares_for_me: HashMap<u8, Vec<u8>>,
) -> Result<Arc<KeyShare>> {
    finalize_reshare(
        device_id,
        &old_public_shares,
        &participants,
        &TWO_DEVICE_MEMBERS,
        dealings,
        shares_for_me,
    )
}

/// Export emergency key: like `reshare_finalize`, but the new set is the
/// devices taking part and the emergency key (`emergency_members`). Every
/// device of the export calls it for its own id; the host also calls it for
/// id 4, whose share it then passes to `seal_emergency_key`.
#[uniffi::export]
pub fn emergency_finalize(
    device_id: u8,
    old_public_shares: Vec<u8>,
    participants: Vec<u8>,
    dealings: Vec<Vec<u8>>,
    shares_for_me: HashMap<u8, Vec<u8>>,
) -> Result<Arc<KeyShare>> {
    finalize_reshare(
        device_id,
        &old_public_shares,
        &participants,
        &vulti_core::emergency::export_members(&participants),
        dealings,
        shares_for_me,
    )
}

fn passphrase_ok(passphrase: &str, vault_name: &str) -> Result<()> {
    if passphrase.trim().chars().count() < vulti_core::emergency::MIN_PASSPHRASE {
        return Err(VultiError::Other {
            reason: "passphrase too short".into(),
        });
    }
    // The QR can be attacked offline; it must never be a way to test names.
    let same = vulti_core::vaults::normalize_vault_name(passphrase).ok()
        == vulti_core::vaults::normalize_vault_name(vault_name).ok();
    if same {
        return Err(VultiError::Other {
            reason: "passphrase is the vault name".into(),
        });
    }
    Ok(())
}

/// The QR text of an emergency share (id 4 or 5) under `passphrase`. Refuses a
/// passphrase shorter than `min_passphrase_length()` or equal to the
/// vault's name.
#[uniffi::export]
pub fn seal_emergency_key(
    share: &KeyShare,
    passphrase: String,
    vault_name: String,
) -> Result<String> {
    passphrase_ok(&passphrase, &vault_name)?;
    Ok(vulti_core::emergency::seal_emergency_key(
        share.inner(),
        &passphrase,
        &mut OsRng,
    )?)
}

/// The code of a one-device vault: share 4 (`share`) and share 5 sealed
/// under the picture's key (`spare`, from `HiddenPicture.seal`), so the
/// code, its passphrase and the picture restore with no device. Same
/// passphrase rules as `seal_emergency_key`.
#[uniffi::export]
pub fn seal_emergency_code(
    share: &KeyShare,
    spare: Vec<u8>,
    passphrase: String,
    vault_name: String,
) -> Result<String> {
    passphrase_ok(&passphrase, &vault_name)?;
    Ok(vulti_core::emergency::seal_emergency_code(
        share.inner(),
        &spare,
        &passphrase,
        &mut OsRng,
    )?)
}

/// `decoy_emergency_key` for a one-device vault: as long as
/// `seal_emergency_code`'s text.
#[uniffi::export]
pub fn decoy_emergency_code(epoch: u32, passphrase: String, vault_name: String) -> Result<String> {
    passphrase_ok(&passphrase, &vault_name)?;
    Ok(vulti_core::emergency::decoy_emergency_code(
        epoch,
        &passphrase,
        &mut OsRng,
    )?)
}

/// What Export emergency key shows in the decoy vault: the same kind of
/// text, under the same rules, holding a share of nothing. `epoch` is the
/// epoch a real export would have given (the current one + 1).
#[uniffi::export]
pub fn decoy_emergency_key(epoch: u32, passphrase: String, vault_name: String) -> Result<String> {
    passphrase_ok(&passphrase, &vault_name)?;
    Ok(vulti_core::emergency::decoy_emergency_key(
        epoch,
        &passphrase,
        &mut OsRng,
    )?)
}

/// What the decoy vault sends and keeps where a real export has a share
/// sealed under the picture key (`HiddenPicture.seal`): random bytes of
/// the same length.
#[uniffi::export]
pub fn emergency_decoy_sealed() -> Vec<u8> {
    vulti_core::emergency::HiddenKey::decoy_sealed(&mut OsRng)
}

/// A picture with the key hidden in it, RGBA.
#[derive(uniffi::Record)]
pub struct MarkedPicture {
    pub rgba: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

/// The emergency key as a hidden picture (docs/SPEC.md 6.18, "The hidden
/// picture key"): 128 random bits hidden in a picture the user uploads or
/// picks from the gallery. It opens the share the devices keep sealed
/// under it (`seal`, `KeyShare.with_sealed_key`) or, for a one-device
/// vault, the one its code carries (`seal_emergency_code`). Only the host
/// of an export holds it, and only until the picture is saved.
#[derive(uniffi::Object)]
pub struct HiddenPicture(vulti_core::emergency::HiddenKey);

#[uniffi::export]
impl HiddenPicture {
    /// A new key, for an export.
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self(vulti_core::emergency::HiddenKey::random(&mut OsRng)))
    }

    /// The decoy vault's: made the same way; it seals nothing anyone keeps.
    #[uniffi::constructor]
    pub fn decoy() -> Arc<Self> {
        Self::new()
    }

    /// The key as bytes: a two-device setup's host sends them to the other
    /// device with share 4 (docs/APP-PROTOCOL.md), so either device makes
    /// the picture. Secret: never stored.
    pub fn bytes(&self) -> Vec<u8> {
        self.0.to_bytes()
    }

    /// The key from `bytes`. `Malformed` if they are not one.
    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        vulti_core::emergency::HiddenKey::from_bytes(&bytes)
            .map(|k| Arc::new(Self(k)))
            .ok_or_else(|| VultiError::Malformed {
                reason: "picture key".into(),
            })
    }

    /// `share` (an emergency share, 4 or 5) sealed under this key: the
    /// bytes every device of the export keeps with its own share
    /// (`KeyShare.with_sealed_key`), or a one-device code carries.
    pub fn seal(&self, share: &KeyShare) -> Result<Vec<u8>> {
        Ok(self.0.seal(share.inner(), &mut OsRng)?)
    }

    /// This key hidden in `rgba` (`width` x `height`, any size; the result
    /// is 2048 px on its long side). Slow (seconds; up to a minute on an
    /// old phone): call it off the main thread. `Other` ("this picture
    /// can't hold a key") when no strength survives a print: offer the
    /// gallery.
    pub fn hide(&self, rgba: Vec<u8>, width: u32, height: u32) -> Result<MarkedPicture> {
        let (w, h) = (width as usize, height as usize);
        // Checked: two u32 sides and 4 bytes a pixel can pass 2^64.
        if w.checked_mul(h).and_then(|n| n.checked_mul(4)) != Some(rgba.len()) {
            return Err(VultiError::Malformed {
                reason: "RGBA size".into(),
            });
        }
        self.0
            .hide(&rgba, w, h)
            .map(|m| MarkedPicture {
                rgba: m.rgba,
                width: m.width as u32,
                height: m.height as u32,
            })
            .ok_or_else(|| VultiError::Other {
                reason: "this picture can't hold a key".into(),
            })
    }
}

/// How many pictures the gallery offers for a hidden key.
#[uniffi::export]
pub fn emergency_gallery_count() -> u32 {
    vulti_core::emergency::GALLERY as u32
}

/// Gallery picture `index` (0 to `emergency_gallery_count() - 1`),
/// `width` x `height` RGBA (16 to 4096 each): the same picture at any size.
/// Render thumbnails small and the chosen one at 2048 on its long side
/// before `HiddenPicture.hide`.
#[uniffi::export]
pub fn emergency_gallery_picture(index: u32, width: u32, height: u32) -> Vec<u8> {
    vulti_core::emergency::gallery_picture(
        index as usize,
        width.clamp(16, 4096) as usize,
        height.clamp(16, 4096) as usize,
    )
}

/// Gallery picture `index`'s name, for its label ("Mountain lake",
/// "Tulips", ...).
#[uniffi::export]
pub fn emergency_gallery_style(index: u32) -> String {
    vulti_core::emergency::gallery_style(index as usize).to_string()
}

/// Whether scanned text is an emergency key.
#[uniffi::export]
pub fn is_emergency_key(text: String) -> bool {
    vulti_core::emergency::is_emergency_key(&text)
}

/// An emergency key: a code opened with its passphrase, or a hidden
/// picture key.
#[derive(uniffi::Object)]
pub struct EmergencyKey(Opened);

enum Opened {
    /// A code: a share's scalars and epoch.
    Share(vulti_core::emergency::OpenedKey),
    /// A hidden picture: opens a share sealed under it.
    Hidden(vulti_core::emergency::HiddenKey),
}

#[uniffi::export]
impl EmergencyKey {
    /// `Malformed` if `text` is not an emergency key; `Other` ("wrong
    /// passphrase") if the passphrase does not open it.
    #[uniffi::constructor]
    pub fn open(text: String, passphrase: String) -> Result<Arc<Self>> {
        match vulti_core::emergency::open_emergency_key(&text, &passphrase) {
            Ok(k) => Ok(Arc::new(Self(Opened::Share(k)))),
            Err(vulti_core::Error::Decrypt) => Err(VultiError::Other {
                reason: "wrong passphrase".into(),
            }),
            Err(e) => Err(e.into()),
        }
    }

    /// The hidden key in a picture (RGBA, `width` x `height`), with no
    /// passphrase. Slow (about a
    /// second): call it off the main thread. `Other` ("no key in this
    /// picture") when none is found; the message is the same for any image
    /// that holds no key.
    #[uniffi::constructor]
    pub fn from_picture(rgba: Vec<u8>, width: u32, height: u32) -> Result<Arc<Self>> {
        let (w, h) = (width as usize, height as usize);
        // Checked: two u32 sides and 4 bytes a pixel can pass 2^64.
        if w.checked_mul(h).and_then(|n| n.checked_mul(4)) != Some(rgba.len()) {
            return Err(VultiError::Malformed {
                reason: "RGBA size".into(),
            });
        }
        vulti_core::emergency::HiddenKey::find(&rgba, w, h)
            .map(|k| Arc::new(Self(Opened::Hidden(k))))
            .ok_or_else(|| VultiError::Other {
                reason: "no key in this picture".into(),
            })
    }

    /// The key's epoch; 0 for a hidden picture key, which carries none.
    pub fn epoch(&self) -> u32 {
        match &self.0 {
            Opened::Share(k) => k.epoch,
            Opened::Hidden(_) => 0,
        }
    }

    /// A hidden picture key (as opposed to a code).
    pub fn is_hidden(&self) -> bool {
        matches!(self.0, Opened::Hidden(_))
    }

    /// Whether this is the hidden key `picture` holds: the decoy vault's
    /// check, where nothing is sealed under it.
    pub fn is_key_of(&self, picture: &HiddenPicture) -> bool {
        match &self.0 {
            Opened::Hidden(k) => k == &picture.0,
            Opened::Share(_) => false,
        }
    }

    /// The emergency share, as a `KeyShare` of the vault `own` belongs to.
    /// `StaleShare` if the key was replaced (a later export, Add device) or
    /// is another vault's.
    pub fn share_for(&self, own: &KeyShare) -> Result<Arc<KeyShare>> {
        Ok(KeyShare::of(match &self.0 {
            Opened::Share(k) => k.share_for(own.inner())?,
            Opened::Hidden(k) => k.share_for(own.inner())?,
        }))
    }
}

// ---------------------------------------------------------------- full tier

/// Public vault material. Not secret; store and sync it freely.
#[derive(uniffi::Object)]
pub struct Vault(vault::VaultPublic);

#[uniffi::export]
impl Vault {
    /// Generate and wrap the vault secret. Run once on the host after
    /// setup, then sync `to_bytes()` to the others.
    #[uniffi::constructor]
    pub fn create(share: &KeyShare) -> Result<Arc<Self>> {
        Ok(create_vault_unlocked(share)?.vault)
    }

    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(from_blob(&bytes)?)))
    }

    pub fn to_bytes(&self) -> Result<Vec<u8>> {
        to_blob(&self.0)
    }

    /// Seal a login WITHOUT unlocking, as a single locked device does. The
    /// result is a proposal: at the next full unlock it becomes a new entry
    /// if the site and username are new, or a `PendingSave` the user must
    /// confirm if it would change an existing entry. While unlocked, use
    /// `UnlockedVault.seal_entry` instead.
    pub fn seal_entry(&self, entry: Entry) -> Result<Vec<u8>> {
        Ok(self.0.seal_entry(&entry.into(), &mut OsRng)?)
    }

    /// What each device passes to `KeyShare.partial_unlock`.
    pub fn unlock_challenge(&self) -> Result<Vec<u8>> {
        Ok(self.0.challenge()?.to_sec1_point(false).as_bytes().to_vec())
    }

    /// Recover the vault secret from two matching contributions. A
    /// device with an emergency key can supply both locally.
    pub fn unlock(
        &self,
        public_shares: Vec<u8>,
        partials: Vec<Vec<u8>>,
    ) -> Result<Arc<UnlockedVault>> {
        let partials = parse_all::<Partial>(&partials)?;
        let public = from_blob::<Public>(&public_shares)?.v3;
        let v3: Vec<_> = partials.iter().map(|p| p.v3.clone()).collect();
        let mut ks: Vec<_> = partials.iter().map(|p| (p.v3.id, p.k)).collect();
        let unlocked = self.0.unlock(&public, &v3, &ks);
        ks.iter_mut().for_each(|(_, k)| k.zeroize());
        let unlocked = unlocked?;
        Ok(Arc::new(UnlockedVault::new(unlocked)))
    }
}

/// Result of [`create_vault_unlocked`].
#[derive(uniffi::Record)]
pub struct NewVault {
    /// Public vault material: store it and send it to the other devices.
    pub vault: Arc<Vault>,
    /// An unlocked session for the device that just created the vault.
    pub unlocked: Arc<UnlockedVault>,
}

/// The setup host creates the complete vault secret and returns a full
/// session. Later full unlocks require two matching shares.
#[uniffi::export]
pub fn create_vault_unlocked(share: &KeyShare) -> Result<NewVault> {
    let k = share.dealt_k.as_ref().ok_or_else(|| VultiError::Other {
        reason: "only the device that dealt k creates the vault".into(),
    })?;
    let (vault, unlocked) = vault::VaultPublic::create(share.group(), k, &mut OsRng)?;
    Ok(NewVault {
        vault: Arc::new(Vault(vault)),
        unlocked: Arc::new(UnlockedVault::new(unlocked)),
    })
}

/// A full session holds the vault secret and derived keys in memory.
/// Release all references to end the session.
#[derive(uniffi::Object)]
pub struct UnlockedVault(vault::UnlockedVault, ActivityMemo, SeenMemo, Lists);

/// The activity records of each vault this session last reconciled, by
/// `Vault.to_bytes()`. Reading a vault opens every record in its log, so
/// the activity calls start from these instead of reconciling again.
type ActivityMemo = Mutex<HashMap<Vec<u8>, Vec<vault::Entry>>>;

/// The `updated_at` of each device's sync record at a vault's last
/// reconcile here, by `Vault.to_bytes()` and entry id: what a new one must
/// be later than to replace it (`behind::written_over`).
type SeenMemo = Mutex<HashMap<Vec<u8>, HashMap<String, u64>>>;

impl UnlockedVault {
    fn new(inner: vault::UnlockedVault) -> Self {
        Self(
            inner,
            Mutex::new(HashMap::new()),
            Mutex::new(HashMap::new()),
            Lists::default(),
        )
    }

    /// `vault`'s activity records as of its last reconcile here, or by
    /// reconciling now when there is none.
    fn activity_records(
        &self,
        vault: &Vault,
        log: &mut vulti_core::sync::VaultLog,
        now: u64,
    ) -> Result<Vec<vault::Entry>> {
        if let Some(r) = self
            .1
            .lock()
            .expect("not poisoned")
            .get(&vault.to_bytes().unwrap_or_default())
        {
            return Ok(r.clone());
        }
        let entries = self.0.reconcile(&vault.0, log, now, &mut OsRng)?.entries;
        Ok(self.remember(vault, &entries))
    }

    /// Keeps the activity records among a vault's reconciled entries.
    fn remember(&self, vault: &Vault, entries: &[vault::Entry]) -> Vec<vault::Entry> {
        let r: Vec<vault::Entry> = entries
            .iter()
            .filter(|e| activity::record_device(&e.id).is_some())
            .cloned()
            .collect();
        self.1
            .lock()
            .expect("not poisoned")
            .insert(vault.to_bytes().unwrap_or_default(), r.clone());
        r
    }

    /// A record just written by this session replaces the one it had.
    fn wrote(&self, vault: &Vault, entry: vault::Entry) {
        let mut memo = self.1.lock().expect("not poisoned");
        let r = memo
            .entry(vault.to_bytes().unwrap_or_default())
            .or_default();
        r.retain(|e| e.id != entry.id);
        r.push(entry);
    }
}

#[uniffi::export]
impl UnlockedVault {
    /// [entries] as device [me] (its roster id) puts them in its quick
    /// store: every one-time code replaced by this device's piece of it,
    /// except one kept on one device alone (SPEC.md 6.23). Give the result
    /// to `QuickStore.rebuild`; never save it in the vault.
    pub fn code_pieces(&self, entries: Vec<Entry>, me: u8) -> Result<Vec<Entry>> {
        let core: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
        Ok(self
            .0
            .code_pieces(&core, me)?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    /// Create this vault's decoy vault. Do it once per vault, then save
    /// `decoy_entry` with its bytes so every device gets the same one.
    pub fn create_decoy(&self, share: &KeyShare) -> Result<Arc<Vault>> {
        Ok(Arc::new(Vault(
            self.0.create_decoy(share.group(), &mut OsRng)?,
        )))
    }

    /// An unlocked session of this vault's decoy vault, with no second
    /// device. Fails if `decoy` belongs to another vault.
    pub fn open_decoy(&self, decoy: &Vault) -> Result<Arc<UnlockedVault>> {
        Ok(Arc::new(UnlockedVault::new(self.0.open_decoy(&decoy.0)?)))
    }

    /// Call on the DECOY vault's session (from `open_decoy`), with the decoy
    /// vault and its log: makes the decoy hold exactly `wanted` (the real
    /// vault's entries chosen for it), adding, updating and deleting as
    /// needed. Logins and items are copied; files (and so an item's
    /// `photos` link), and the quick flag, are never copied; the decoy vault's
    /// own decoy record is kept. Pass the real vault's device records too
    /// (`device_entry` of each `VaultContents.devices`), so the decoy shows
    /// the same devices and sync times. Returns true if the log changed;
    /// persist it then.
    pub fn mirror(
        &self,
        vault: &Vault,
        log: &VaultLog,
        wanted: Vec<Entry>,
        now: u64,
    ) -> Result<bool> {
        let mut log = log.lock();
        let mut changed = false;
        // Later passes repair a re-added entry that tied with, or lost to, its
        // own earlier deletion marker. A marker is at most 2 seconds ahead of
        // `now` (a copy re-added on a repair pass, then deleted in the same
        // second: `updated_at + 1`), so the fourth pass always wins; a pass
        // that writes nothing ends it.
        for pass in 0..4u64 {
            let now = now + pass;
            // The decoy vault's own decoy record (what makes it look like any
            // vault) is not a copy of anything and is left alone.
            let mut have = self
                .0
                .reconcile_copies(&vault.0, &mut log, now, &mut OsRng)?
                .entries;
            // Activity records are kept by `keep_decoy_activity`, not here.
            have.retain(|e| {
                e.id != DECOY_ENTRY_ID
                    && e.id != SHARED_ENTRY_ID
                    && status_device(&e.id).is_none()
                    && activity::record_device(&e.id).is_none()
            });
            let mut writes: Vec<vault::Entry> = Vec::new();
            // Device records (from `device_entry`): the decoy shows the same
            // devices and sync times as the real vault. Only ever moved
            // forward, but for a time that a wrong clock left ahead, and
            // never deleted here.
            for w in wanted.iter().filter(|w| device_of(&w.id).is_some()) {
                let old = have.iter().find(|e| e.id == w.id);
                let at = behind::synced_at(w.updated_at, &w.notes);
                if old.is_none_or(|e| {
                    let had = behind::synced_at(e.updated_at, &e.notes);
                    had < at || (had != at && behind::ahead(had, now)) || e.username != w.username
                }) {
                    let mut e: vault::Entry = w.clone().into();
                    if let Some(o) = old {
                        (e.updated_at, e.notes) =
                            behind::written_over(e.updated_at, e.notes, o.updated_at);
                    }
                    e.password_history.clear();
                    writes.push(e);
                }
            }
            for w in wanted
                .iter()
                .filter(|w| !w.deleted && w.file.is_none() && device_of(&w.id).is_none())
            {
                let old = have.iter().find(|e| e.id == w.id);
                // Files are not copied, so neither is a card's or ID's link to its photos.
                let item: Option<vulti_core::item::Item> = w
                    .item
                    .clone()
                    .map(|i| vulti_core::item::Item::from(i).with_photos(&[]));
                let same = old.is_some_and(|e| {
                    e.host == w.host
                        && e.username == w.username
                        && e.password == w.password
                        && e.notes == w.notes
                        && e.item == item
                        && e.login_url == w.login_url
                        && e.password_history.is_empty()
                });
                if !same {
                    // Never a password history: not the real vault's, and
                    // not one of the decoy's own either, which would be the
                    // real vault's earlier passwords.
                    writes.push(vault::Entry {
                        login_url: w.login_url.clone(),
                        id: w.id.clone(),
                        host: w.host.clone(),
                        username: w.username.clone(),
                        password: w.password.clone(),
                        notes: w.notes.clone(),
                        created_at: w.created_at,
                        updated_at: now.max(old.map_or(0, |e| e.updated_at + 1)),
                        totp: w.totp.clone().map(Into::into),
                        passkey: w.passkey.clone().map(Into::into),
                        item,
                        ..vault::Entry::default()
                    });
                }
            }
            for e in have
                .iter()
                .filter(|e| device_of(&e.id).is_none())
                .filter(|e| {
                    !wanted
                        .iter()
                        .any(|w| w.id == e.id && !w.deleted && w.file.is_none())
                })
            {
                writes.push(vault::Entry {
                    id: e.id.clone(),
                    created_at: e.created_at,
                    updated_at: now.max(e.updated_at + 1),
                    deleted: true,
                    file: e.file.clone(),
                    ..vault::Entry::default()
                });
            }
            if writes.is_empty() {
                break;
            }
            for e in &writes {
                let sealed = self.0.seal_entry(&vault.0, e, &mut OsRng)?;
                log.add(&sealed);
            }
            changed = true;
        }
        if changed {
            self.0
                .reconcile_copies(&vault.0, &mut log, now + 4, &mut OsRng)?;
        }
        Ok(changed)
    }

    /// Adds `events` to this device's activity record in `log` (`device`:
    /// this device's id; an event with device 0 gets it). Writes only when
    /// something is new; returns true then. Reconcile and persist the log
    /// afterwards, as after any save.
    pub fn add_activity(
        &self,
        vault: &Vault,
        log: &VaultLog,
        device: u8,
        events: Vec<ActivityEvent>,
        now: u64,
    ) -> Result<bool> {
        let events = events.into_iter().map(activity::Event::from).collect();
        let mut log = log.lock();
        let records = self.activity_records(vault, &mut log, now)?;
        let written = activity::add_to(
            &self.0, &vault.0, &mut log, &records, device, events, now, &mut OsRng,
        )?;
        let changed = written.is_some();
        if let Some(e) = written {
            self.wrote(vault, e);
        }
        Ok(changed)
    }

    /// The locked events in this device's box that this vault can read
    /// (the real vault reads its own, the decoy vault those it may show).
    /// Pass them to `add_activity` at every unlock; the box is not changed.
    pub fn open_activity_box(&self, activity_box: &ActivityBox, device: u8) -> Vec<ActivityEvent> {
        activity_box
            .lock()
            .open(&self.0, device)
            .into_iter()
            .map(ActivityEvent::from)
            .collect()
    }

    /// Real vault only, when it keeps its decoy up to date: tells the box
    /// the decoy vault's key and which logins it shows (`wanted`, as for
    /// `mirror`). Returns true if the box changed; save it then.
    pub fn set_activity_decoy(
        &self,
        activity_box: &ActivityBox,
        decoy: &Vault,
        wanted: Vec<Entry>,
    ) -> Result<bool> {
        let wanted: Vec<vault::Entry> = wanted.into_iter().map(Into::into).collect();
        Ok(activity_box
            .lock()
            .set_decoy(&self.0, &decoy.0, &activity::logins_of(&wanted))?)
    }

    /// Real vault only, after `mirror`: the decoy vault's activity (its own
    /// events, and copies of the real events it may show, in as many
    /// records of the same size as this vault has), and the events that
    /// happened inside the decoy into this device's record, marked
    /// `in_decoy`. Save each log the result says changed (the real one
    /// through a reconcile).
    #[allow(clippy::too_many_arguments)]
    pub fn keep_decoy_activity(
        &self,
        vault: &Vault,
        log: &VaultLog,
        decoy: &Vault,
        decoy_log: &VaultLog,
        device: u8,
        wanted: Vec<Entry>,
        now: u64,
    ) -> Result<DecoyActivity> {
        let wanted: Vec<vault::Entry> = wanted.into_iter().map(Into::into).collect();
        let mut log = log.lock();
        let records = self.activity_records(vault, &mut log, now)?;
        let (got, written) = activity::keep_decoy_with(
            &self.0,
            &vault.0,
            &mut log,
            &records,
            &decoy.0,
            &mut decoy_log.lock(),
            device,
            &wanted,
            now,
            &mut OsRng,
        )?;
        if let Some(e) = written {
            self.wrote(vault, e);
        }
        Ok(DecoyActivity {
            decoy_changed: got.decoy_changed,
            real_changed: got.real_changed,
        })
    }

    pub fn open_entry(&self, sealed: Vec<u8>) -> Result<Entry> {
        Ok(self.0.open_entry(&sealed)?.into())
    }

    /// Whether the owner takes in one of a member's saves (APP-PROTOCOL.md
    /// "The owner taking in a member's saves"): a new login, or a change to
    /// a login that is shared. A save that would change a login that is not
    /// shared, or one that does not open, is dropped. `entries`: the vault's
    /// entries now (`VaultContents.entries`).
    pub fn member_save_allowed(
        &self,
        sealed: Vec<u8>,
        entries: Vec<Entry>,
        shared: SharedState,
    ) -> bool {
        let Ok(save) = self.0.open_entry(&sealed) else {
            return false;
        };
        // A note Edit: only of a note that is shared, one by one or with
        // all notes.
        if let Some(id) = vulti_core::sync::note_edit(&save) {
            return (shared.ids.iter().any(|s| s == id)
                || shared.kinds.iter().any(|k| k == "note"))
                && entries.iter().any(|e| {
                    e.id == id && !e.deleted && e.item.as_ref().is_some_and(|i| i.kind == "note")
                });
        }
        // Nothing else that is not a login: a member never adds an item or
        // a file.
        if save.file.is_some() || save.item.is_some() {
            return false;
        }
        if shared.all {
            return true;
        }
        let Some(target) = vulti_core::sync::proposal_key(&save) else {
            return true;
        };
        let existing = entries.iter().find(|e| {
            !e.deleted
                && e.file.is_none()
                && vulti_core::sites::site_of_login(&e.host).is_some_and(|h| h == target.0)
                && e.username == target.1
        });
        if let Some(e) = existing {
            return shared.ids.contains(&e.id);
        }
        // An Edit that names the site as a released version reads it is for
        // a login on another host (`UnlockedVault::reconcile`): shared too.
        let released = vulti_core::quick::released_site;
        vulti_core::sync::names_released_site(&save).is_none_or(|site| {
            entries
                .iter()
                .filter(|e| !e.deleted && e.file.is_none() && e.username == target.1)
                .filter(|e| released(&e.host).as_ref() == Some(&site))
                .all(|e| shared.ids.contains(&e.id))
        })
    }

    /// The id the locked save `sealed` (a member's) will have if it is
    /// accepted as a new entry (`accepted_save_id`); a save that does not
    /// open: `accepted_entry_id`. Add it to `SharedState.ids` when taking in
    /// a member's save, so the login is shared as soon as it exists.
    pub fn accepted_id_of(&self, sealed: Vec<u8>) -> String {
        match self.0.open_entry(&sealed) {
            Ok(e) => vulti_core::sync::accepted_save_id(&e, &sealed),
            Err(_) => vulti_core::sync::accepted_entry_id(&sealed),
        }
    }

    /// Seal an authenticated version of an entry. Use for every save, edit
    /// and delete made while unlocked, then `VaultLog.add` it and reconcile.
    /// A device's sync record (`device_entry`) replaces the one the last
    /// reconcile read, even one dated ahead by a clock that was wrong.
    pub fn seal_entry(&self, vault: &Vault, entry: Entry) -> Result<Vec<u8>> {
        let mut entry = entry;
        if device_of(&entry.id).is_some() && !entry.deleted {
            let memo = self.2.lock().expect("not poisoned");
            let held = memo
                .get(&vault.to_bytes().unwrap_or_default())
                .and_then(|m| m.get(&entry.id));
            if let Some(&held) = held {
                (entry.updated_at, entry.notes) =
                    behind::written_over(entry.updated_at, entry.notes, held);
            }
        }
        Ok(self.0.seal_entry(&vault.0, &entry.into(), &mut OsRng)?)
    }

    /// Read the whole vault and tidy the log. Run after every full unlock,
    /// after syncing, and after every save, delete or `resolve`; then
    /// persist the log. `now` is the current Unix time in seconds.
    ///
    /// Logins saved by a locked device for a new site and username become
    /// entries here. Those that would change an existing entry come back in
    /// `pending` and change nothing until `resolve` is called.
    pub fn reconcile(&self, vault: &Vault, log: &VaultLog, now: u64) -> Result<VaultContents> {
        // The sharing record is written by several devices at once: its
        // versions are merged, not the newest taken.
        let merge = vulti_core::sync::Merge {
            id: SHARED_ENTRY_ID,
            merge: &merge_shared,
        };
        let mut got =
            self.0
                .reconcile_merging(&vault.0, &mut log.lock(), now, &mut OsRng, Some(&merge))?;
        self.remember(vault, &got.entries);
        // The decoy record is the vault's own bookkeeping, never a login.
        let decoy = got
            .entries
            .iter()
            .position(|e| e.id == DECOY_ENTRY_ID)
            .map(|i| got.entries.remove(i));
        // Device records too: which device last synced when, never logins.
        let held = got
            .entries
            .iter()
            .filter(|e| device_of(&e.id).is_some())
            .map(|e| (e.id.clone(), e.updated_at))
            .collect();
        self.2
            .lock()
            .expect("not poisoned")
            .insert(vault.to_bytes().unwrap_or_default(), held);
        let records: Vec<behind::SeenRecord> = got
            .entries
            .iter()
            .filter_map(|e| {
                device_of(&e.id).map(|id| behind::SeenRecord {
                    id,
                    name: e.username.clone(),
                    updated_at: e.updated_at,
                    notes: e.notes.clone(),
                })
            })
            .collect();
        got.entries.retain(|e| device_of(&e.id).is_none());
        // Recent records: every device's latest opens, merged (the newest open
        // of each entry), of live entries only.
        let mut used: std::collections::HashMap<String, u64> = std::collections::HashMap::new();
        for e in got.entries.iter().filter(|e| recent_of(&e.id).is_some()) {
            let pairs: Vec<(String, u64)> = serde_json::from_str(&e.notes).unwrap_or_default();
            for (id, t) in pairs {
                let at = used.entry(id).or_insert(0);
                *at = (*at).max(t);
            }
        }
        got.entries.retain(|e| recent_of(&e.id).is_none());
        // Use history records (SPEC.md 6.28): each device's, newest winning.
        let usage: Vec<UsageRecord> = got
            .entries
            .iter()
            .filter_map(|e| {
                Some(UsageRecord {
                    device: uses_of(&e.id)?,
                    notes: e.notes.clone(),
                })
            })
            .collect();
        got.entries.retain(|e| uses_of(&e.id).is_none());
        // Activity records: what happened, never logins.
        let activity = activity::events_of(&got.entries)
            .into_iter()
            .map(ActivityEvent::from)
            .collect();
        got.entries
            .retain(|e| activity::record_device(&e.id).is_none());
        let decoy = decoy.and_then(|e| {
            let note: DecoyNote = serde_json::from_str(&e.notes).ok()?;
            let live: std::collections::BTreeSet<&str> =
                got.entries.iter().map(|e| e.id.as_str()).collect();
            let ids: Vec<String> = note
                .ids
                .into_iter()
                .filter(|id| live.contains(id.as_str()))
                .collect();
            // "Use retired logins as decoy": every retired login shows too.
            let mut shown = ids.clone();
            if note.retired {
                let retired: Vec<String> = got
                    .entries
                    .iter()
                    .filter(|r| r.retired_at != 0 && !r.deleted && r.file.is_none())
                    .filter(|r| !ids.contains(&r.id))
                    .map(|r| r.id.clone())
                    .collect();
                shown.extend(retired);
            }
            Some(DecoyState {
                vault: note.vault,
                ids,
                retired: note.retired,
                shown,
                created_at: e.created_at,
                updated_at: e.updated_at,
            })
        });
        // So is the sharing record, and each device's record of its members' status.
        let shared = got
            .entries
            .iter()
            .position(|e| e.id == SHARED_ENTRY_ID)
            .map(|i| got.entries.remove(i));
        let mut share_status: Vec<ShareStatus> = got
            .entries
            .iter()
            .filter_map(|e| {
                let device = status_device(&e.id)?;
                let note: StatusNote = serde_json::from_str(&e.notes).ok()?;
                Some(ShareStatus {
                    device,
                    members: note.members,
                    created_at: e.created_at,
                    updated_at: e.updated_at,
                })
            })
            .collect();
        share_status.sort_by_key(|s| s.device);
        got.entries.retain(|e| status_device(&e.id).is_none());
        let shared = shared.and_then(|e| {
            let note = SharedNote::read(&e.notes)?;
            let base = serde_json::to_string(&note).ok()?;
            let kinds = note.shared_kinds();
            let mut members: Vec<SharedMember> =
                note.members.into_iter().map(SharedMember::from).collect();
            for m in &mut members {
                merge_status(m, &share_status);
            }
            Some(SharedState {
                all: note.all,
                codes: !note.codes_off,
                kinds,
                ids: note.ids,
                members,
                created_at: e.created_at,
                updated_at: e.updated_at,
                base,
            })
        });
        let recent = {
            let live: std::collections::HashSet<&str> = got
                .entries
                .iter()
                .filter(|e| !e.deleted && e.retired_at == 0 && device_of(&e.id).is_none())
                .map(|e| e.id.as_str())
                .collect();
            // A change is a use too (docs/APP-UI.md "Recent"), wherever it was
            // made: an edit (locked, on another device, by a member) at the
            // time it was made, and an entry added on its own. Entries added
            // together, as an import adds them, share their creation second:
            // those count only once edited.
            let mut born: std::collections::HashMap<u64, usize> = std::collections::HashMap::new();
            for e in got.entries.iter().filter(|e| live.contains(e.id.as_str())) {
                *born.entry(e.created_at).or_insert(0) += 1;
            }
            for e in got.entries.iter().filter(|e| live.contains(e.id.as_str())) {
                let changed = if e.updated_at > e.created_at {
                    e.updated_at
                } else if born.get(&e.created_at).copied().unwrap_or(0) <= ADDED_ALONE_MAX {
                    e.created_at
                } else {
                    continue;
                };
                if changed == 0 {
                    continue;
                }
                let at = used.entry(e.id.clone()).or_insert(0);
                *at = (*at).max(changed);
            }
            let mut r: Vec<RecentUse> = used
                .into_iter()
                .filter(|(id, _)| live.contains(id.as_str()))
                .map(|(id, used_at)| RecentUse { id, used_at })
                .collect();
            r.sort_by(|a, b| b.used_at.cmp(&a.used_at).then_with(|| a.id.cmp(&b.id)));
            r
        };
        let last_used = recent.clone();
        let mut recent = recent;
        recent.truncate(RECENT_KEPT);
        // What each device has (SPEC.md 6.36): the vault's changes newer than
        // its watermark, a deletion being one. Bookkeeping records (ids
        // `vulti-…`) are not changes.
        let changes: Vec<u64> = got
            .entries
            .iter()
            .map(|e| (&e.id, e.updated_at))
            .chain(got.deleted.iter().map(|(id, at)| (id, *at)))
            .filter(|(id, _)| !id.starts_with("vulti-"))
            .map(|(_, at)| at)
            .collect();
        let watermark = changes.iter().copied().max().unwrap_or(0);
        let seen = behind::read_records(&records, watermark, now);
        let behind = behind::of_devices(&seen, &changes);
        let devices = seen.into_iter().map(|s| s.device).collect();
        Ok(VaultContents {
            list: self
                .3
                .hold(vault.to_bytes().unwrap_or_default(), &got.entries),
            activity,
            recent,
            last_used,
            usage,
            decoy,
            devices,
            watermark,
            behind,
            shared,
            share_status,
            entries: got.entries.into_iter().map(Entry::from).collect(),
            pending: got
                .pending
                .into_iter()
                .map(|p| PendingSave {
                    record: p.record,
                    host: p.host,
                    username: p.username,
                    password: p.password,
                    notes: p.notes,
                    edit_of: p.edit_of,
                    second_factor: p.second_factor.map(Into::into),
                    keeps_password: p.keeps_password,
                    saved_at: p.saved_at,
                    matches: p.matches,
                    retire: p.retire,
                    changes: p.changes.names(),
                    note_line: p.note_line,
                    item: p.item.map(Into::into),
                    agent_change: p.agent_change,
                })
                .collect(),
            accepted: got.accepted as u32,
            dropped: got.dropped as u32,
            blobs: got.blobs,
            gone_blobs: got.gone_blobs,
        })
    }

    /// Accept or reject a pending save, then call `reconcile` again.
    pub fn resolve(
        &self,
        vault: &Vault,
        log: &VaultLog,
        record: String,
        resolution: SaveResolution,
        now: u64,
    ) -> Result<()> {
        use vulti_core::sync::Resolution;
        let resolution = match resolution {
            SaveResolution::Update { entry_id } => Resolution::Update { entry_id },
            SaveResolution::AddAsNew => Resolution::AddAsNew,
            SaveResolution::Reject => Resolution::Reject,
        };
        Ok(self.0.resolve(
            &vault.0,
            &mut log.lock(),
            &record,
            resolution,
            now,
            &mut OsRng,
        )?)
    }
}

/// A login saved by a single locked device that would change an existing
/// entry. Show it to the user ("Phone saved a new password for bank.com").
#[derive(Clone, Debug, uniffi::Record)]
pub struct PendingSave {
    /// Pass to `UnlockedVault.resolve`.
    pub record: String,
    pub host: String,
    pub username: String,
    pub password: String,
    /// The proposed notes; an Update sets them only for an edit.
    pub notes: String,
    /// A locked Edit: the login's username before it. Then Update also
    /// sets the username and notes. `None` for a locked Add.
    pub edit_of: Option<String>,
    /// The second factor a locked Edit names (an agent's, SPEC.md 6.28):
    /// Update sets it. `None`: the login keeps its own.
    pub second_factor: Option<SecondFactor>,
    /// A locked Edit that left the password alone: Update keeps the
    /// login's password (`pending_password` says `Same`).
    pub keeps_password: bool,
    /// When the saving device says it was saved.
    pub saved_at: u64,
    /// Ids of existing entries for the same site and username.
    pub matches: Vec<String>,
    /// A member's Retire of the login (an agent's): Update retires the
    /// matched entry ("Retire" in place of "Update"); nothing else changes.
    #[uniffi(default = false)]
    pub retire: bool,
    /// What Update sets, by name as in `Entry.changes`: for a locked Add
    /// "password"; the login keeps the rest. The review shows only these.
    #[uniffi(default = [])]
    pub changes: Vec<String>,
    /// With "note_line": the line Update adds under the notes.
    #[uniffi(default = "")]
    pub note_line: String,
    /// A member's Edit of a shared secure note: the note as proposed (its
    /// title; its text is `notes`). Then `edit_of` and `matches` name the
    /// note, `host` and `username` are empty, and `changes` holds "title"
    /// and/or "notes".
    #[uniffi(default = None)]
    pub item: Option<Item>,
    /// An agent's rotation's new password (`Entry.agent_change`): the site
    /// may still have the old one. Review warns and keeps Update apart.
    #[uniffi(default = false)]
    pub agent_change: bool,
}

/// The fields a locked Edit can name in `Entry.changes`.
#[uniffi::export]
pub fn edit_fields() -> Vec<String> {
    vault::EDIT_FIELDS.iter().map(|s| s.to_string()).collect()
}

/// `notes` with `line` added as its last line (an agent's note): as they
/// are when they end with it already or it is empty.
#[uniffi::export]
pub fn with_note_line(notes: String, line: String) -> String {
    vault::with_note_line(&notes, &line)
}

/// How a held save's password compares with the login it would update, for
/// the line the review shows: only `New` is a new password.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum PendingPassword {
    /// The login has it already: Update leaves the password as it is.
    Same,
    /// The login used it before, until `until` (Unix seconds): Update puts
    /// an earlier password back.
    Earlier { until: u64 },
    /// Saved before the login's password last changed (`changed`, Unix
    /// seconds): Update puts back a password older than the one it has.
    Older { changed: u64 },
    /// Not one the login has had: a new password.
    New,
}

/// What a held save does to `current`'s password (`PendingPassword`).
#[uniffi::export]
pub fn pending_password(save: PendingSave, current: Entry) -> PendingPassword {
    if save.keeps_password || save.password == current.password {
        return PendingPassword::Same;
    }
    if let Some(p) = current
        .password_history
        .iter()
        .find(|p| p.password == save.password)
    {
        return PendingPassword::Earlier {
            until: p.replaced_at,
        };
    }
    // The newest history entry is when the current password replaced it.
    match current.password_history.first() {
        Some(p) if save.saved_at < p.replaced_at => PendingPassword::Older {
            changed: p.replaced_at,
        },
        _ => PendingPassword::New,
    }
}

#[derive(Clone, Debug, uniffi::Enum)]
pub enum SaveResolution {
    /// Set this existing entry's password to the saved one. Nothing else
    /// about the entry changes.
    Update { entry_id: String },
    /// Keep it as a separate new entry.
    AddAsNew,
    /// Discard it.
    Reject,
}

const DECOY_ENTRY_ID: &str = "vulti-decoy";
const DEVICE_ENTRY_PREFIX: &str = "vulti-device-";
const RECENT_ENTRY_PREFIX: &str = "vulti-recent-";
/// How many entries the merged Recent (`VaultContents.recent`) lists at most.
const RECENT_KEPT: usize = 20;
/// At most this many entries made in the same second count as added on
/// their own, a use for Recent; more is an import.
const ADDED_ALONE_MAX: usize = 5;
/// How many uses a device's Recent record keeps: its newest, so each entry's
/// last use (`VaultContents.last_used`) outlives Recent's 20.
const USES_KEPT: usize = 500;

const USES_ENTRY_PREFIX: &str = "vulti-uses-";

/// The device id a use history record is for, or None for any other entry.
fn uses_of(id: &str) -> Option<u8> {
    id.strip_prefix(USES_ENTRY_PREFIX)?.parse().ok()
}

/// One device's use history record (SPEC.md 6.28), as `VaultContents.usage`
/// carries it. Pass it back; never shown.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct UsageRecord {
    pub device: u8,
    pub notes: String,
}

fn usage_records(usage: &[UsageRecord]) -> Vec<(u8, vulti_core::usage::Record)> {
    usage
        .iter()
        .filter_map(|u| Some((u.device, vulti_core::usage::Record::parse(&u.notes)?)))
        .collect()
}

/// The record that adds device `device`'s own uses (`own`: its own Recent,
/// entry id to when) to its use history, at `at` (newer than its last
/// record). `None` when nothing is new: write nothing. Write it when the
/// Recent record is written, and save it the same way.
#[uniffi::export]
pub fn uses_entry(
    device: u8,
    usage: Vec<UsageRecord>,
    own: Vec<RecentUse>,
    at: u64,
) -> Option<Entry> {
    let prev = usage_records(&usage)
        .into_iter()
        .find(|(d, _)| *d == device)
        .map(|(_, r)| r);
    let own: Vec<(String, u64)> = own.into_iter().map(|u| (u.id, u.used_at)).collect();
    let r = vulti_core::usage::add(prev, &own, at)?;
    Some(Entry {
        id: format!("{USES_ENTRY_PREFIX}{device}"),
        notes: r.to_notes(),
        created_at: at,
        updated_at: at,
        ..Entry::default()
    })
}

/// What a login's detail says about its uses (SPEC.md 6.28).
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct EntryUsage {
    /// Uses in the last two years, every device.
    pub total: u32,
    /// Uses in the last 90 days.
    pub recent: u32,
    /// Its last use, Unix seconds; 0 for none counted.
    pub last_used: u64,
    /// Uses per month, 12, the current month last.
    pub months: Vec<u32>,
    /// Uses per device, most first.
    pub devices: Vec<DeviceUses>,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DeviceUses {
    /// The device's id (`VaultContents.devices` names it).
    pub device: u8,
    pub count: u32,
}

/// Entry `id`'s uses on every device, at `now`.
#[uniffi::export]
pub fn entry_usage(usage: Vec<UsageRecord>, id: String, now: u64) -> EntryUsage {
    let u = vulti_core::usage::entry_usage(&usage_records(&usage), &id, now);
    EntryUsage {
        total: u.total,
        recent: u.recent,
        last_used: u.last_used,
        months: u.months,
        devices: u
            .devices
            .into_iter()
            .map(|(device, count)| DeviceUses { device, count })
            .collect(),
    }
}

/// "Used 23 times · mostly on iPhone": the detail's line, from `entry_usage`
/// and the devices' names (`VaultContents.devices`); `None` with no uses.
/// "mostly on" only with more than one device and one that has over half.
#[uniffi::export]
pub fn usage_line(usage: EntryUsage, devices: Vec<DeviceSeen>) -> Option<String> {
    if usage.total == 0 {
        return None;
    }
    let mut s = if usage.total == 1 {
        "Used once".to_string()
    } else {
        format!("Used {} times", usage.total)
    };
    if usage.devices.len() > 1 {
        if let Some(top) = usage.devices.first().filter(|d| d.count * 2 > usage.total) {
            if let Some(name) = devices
                .iter()
                .find(|d| d.id == top.device)
                .map(|d| d.name.trim())
                .filter(|n| !n.is_empty())
            {
                s.push_str(&format!(" · mostly on {name}"));
            }
        }
    }
    Some(s)
}

/// The device id a Recent record is for, or None for any other entry.
fn recent_of(id: &str) -> Option<u8> {
    id.strip_prefix(RECENT_ENTRY_PREFIX)?.parse().ok()
}

/// One entry of Recent (docs/APP-UI.md "Long lists"): an entry and when its
/// detail was last opened, on any device of the vault.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct RecentUse {
    pub id: String,
    /// Unix seconds.
    pub used_at: u64,
}

/// The record that stores device `device`'s latest opens in the vault, so
/// every device's Recent shows them (`VaultContents.recent`) and each entry's
/// last use (`VaultContents.last_used`). `uses` in any order; the newest 500
/// are kept. A device passes its own Recent merged with `last_used`, so the
/// record carries every use it knows of. `at` (Unix seconds) must be newer than this
/// device's last one. Save it like any edited entry (seal, add, reconcile).
#[uniffi::export]
pub fn recent_entry(device: u8, uses: Vec<RecentUse>, at: u64) -> Result<Entry> {
    let mut uses = uses;
    uses.sort_by(|a, b| b.used_at.cmp(&a.used_at).then_with(|| a.id.cmp(&b.id)));
    let mut seen = std::collections::HashSet::new();
    uses.retain(|u| seen.insert(u.id.clone()));
    uses.truncate(USES_KEPT);
    let pairs: Vec<(String, u64)> = uses.into_iter().map(|u| (u.id, u.used_at)).collect();
    let notes = serde_json::to_string(&pairs).map_err(|e| VultiError::Malformed {
        reason: e.to_string(),
    })?;
    Ok(Entry {
        id: format!("{RECENT_ENTRY_PREFIX}{device}"),
        notes,
        created_at: at,
        updated_at: at,
        ..Entry::default()
    })
}

/// The device id a device record is for, or None for any other entry.
fn device_of(id: &str) -> Option<u8> {
    id.strip_prefix(DEVICE_ENTRY_PREFIX)?.parse().ok()
}

/// When a device of the vault last synced, as it recorded itself. Kept in
/// the vault (as a record the apps never see as an entry), so every device
/// sees every device's, the newest one winning.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DeviceSeen {
    /// The device's id in the roster, 1 to 3.
    pub id: u8,
    /// The name it gives itself, as shown when linking.
    pub name: String,
    /// Unix seconds of its last sync. As `reconcile` gives it: never more
    /// than a day ahead of this device's clock unless that clock is behind,
    /// and 0 when a wrong clock left it unknown (SPEC.md 6.36).
    pub synced_at: u64,
    /// The newest change it holds (`VaultContents.watermark` when it
    /// synced), so the others can count what it is missing (SPEC.md 6.36).
    /// 0 in a record from before watermarks: its `synced_at` stands in.
    #[uniffi(default = 0)]
    pub watermark: u64,
}

/// The record that stores `seen` in the vault. Each device writes its own
/// after a sync: `synced_at` must be newer than its last one. Save it like
/// any edited entry (seal, add, reconcile).
#[uniffi::export]
pub fn device_entry(seen: DeviceSeen) -> Entry {
    Entry {
        id: format!("{DEVICE_ENTRY_PREFIX}{}", seen.id),
        username: seen.name.chars().take(64).collect(),
        notes: behind::seen_note(seen.watermark),
        created_at: seen.synced_at,
        updated_at: seen.synced_at,
        ..Entry::default()
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
struct DecoyNote {
    #[serde(with = "hex_bytes")]
    vault: Vec<u8>,
    ids: Vec<String>,
    /// "Use retired logins as decoy": on unless the record says `false`, so
    /// a record from before the setting reads as on, as a new one starts.
    #[serde(default = "decoy_retired_default", skip_serializing_if = "is_on")]
    retired: bool,
}

fn decoy_retired_default() -> bool {
    true
}

fn is_on(b: &bool) -> bool {
    *b
}

mod hex_bytes {
    use serde::{Deserialize, Deserializer, Serializer};
    pub fn serialize<S: Serializer>(bytes: &[u8], s: S) -> std::result::Result<S::Ok, S::Error> {
        s.serialize_str(&super::hex_of(bytes))
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> std::result::Result<Vec<u8>, D::Error> {
        super::parse_hex(&String::deserialize(d)?).map_err(serde::de::Error::custom)
    }
}

/// A vault's decoy: the vault that opens on every device when the name
/// typed at unlock is not this vault's name. It holds copies of the entries
/// listed in `ids` and nothing else. The state is kept inside the real
/// vault (as a record the apps never see as an entry), so it syncs with it.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DecoyState {
    /// `Vault.to_bytes()` of the decoy vault: the same on every device.
    pub vault: Vec<u8>,
    /// Ids of the live entries the user chose for the decoy vault ("Show in
    /// decoy"). Change these, never `shown`, and save with `decoy_entry`.
    pub ids: Vec<String>,
    pub created_at: u64,
    pub updated_at: u64,
    /// Settings, "Use retired logins as decoy": the decoy vault also shows
    /// every retired login (SPEC.md 6.12), as a login in use there. On by
    /// default.
    #[uniffi(default = true)]
    pub retired: bool,
    /// What the decoy vault shows: `ids`, then, with `retired`, every
    /// retired login. Read only (`reconcile` fills it; `decoy_entry`
    /// ignores it). Copy these into the decoy, its quick store and its
    /// activity marks, each with `retired_at` 0.
    #[uniffi(default = [])]
    pub shown: Vec<String>,
}

/// The record that stores `state` in the real vault. Save it like any
/// edited entry (seal with a newer `updated_at`, add, reconcile): to set up
/// the decoy (`ids` empty) and whenever the user adds an entry to the decoy
/// or takes one out.
#[uniffi::export]
pub fn decoy_entry(state: DecoyState) -> Result<Entry> {
    let notes = serde_json::to_string(&DecoyNote {
        vault: state.vault,
        ids: state.ids,
        retired: state.retired,
    })
    .map_err(|e| VultiError::Malformed {
        reason: e.to_string(),
    })?;
    Ok(Entry {
        id: DECOY_ENTRY_ID.to_owned(),
        notes,
        created_at: state.created_at,
        updated_at: state.updated_at,
        ..Entry::default()
    })
}

// ----------------------------------------------------------------- activity

/// One thing that happened, for the Activity list (`VaultContents.activity`).
/// Show `activity_line(event)`, the time `at` and the device named by
/// `device`.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ActivityEvent {
    pub id: String,
    /// Unix seconds, from the clock of the device it happened on.
    pub at: u64,
    /// The device it happened on (1 to 3); 0 until it is recorded.
    pub device: u8,
    /// "unlock", "get", "get_none", "get_refused", "fill", "add", "edit",
    /// "device_added", "shared", "unshared", "saves_taken", "decoy",
    /// "renamed"; a newer app may add others.
    pub kind: String,
    pub site: String,
    pub name: String,
    pub count: u32,
    /// Only in the real vault: this happened inside its decoy vault.
    pub in_decoy: bool,
}

impl From<activity::Event> for ActivityEvent {
    fn from(e: activity::Event) -> Self {
        Self {
            id: e.id,
            at: e.at,
            device: e.device,
            kind: e.kind,
            site: e.site,
            name: e.name,
            count: e.count,
            in_decoy: e.in_decoy,
        }
    }
}

impl From<ActivityEvent> for activity::Event {
    fn from(e: ActivityEvent) -> Self {
        Self {
            id: e.id,
            at: e.at,
            device: e.device,
            kind: e.kind,
            site: e.site,
            name: e.name,
            count: e.count,
            in_decoy: e.in_decoy,
        }
    }
}

/// A new event (random id) for something that happened while unlocked;
/// record it with `UnlockedVault.add_activity`.
#[uniffi::export]
pub fn activity_event(
    kind: String,
    site: String,
    name: String,
    count: u32,
    at: u64,
) -> ActivityEvent {
    activity::Event::new(&kind, &site, &name, count, at, &mut OsRng).into()
}

/// The row text, without time or device: "Get for northbank.com.au",
/// "Unlocked with Test Phone", "In the decoy vault: ...".
#[uniffi::export]
pub fn activity_line(event: ActivityEvent) -> String {
    activity::Event::from(event).line()
}

/// The most events `VaultContents.activity` holds.
#[uniffi::export]
pub fn activity_max_shown() -> u32 {
    activity::MAX_SHOWN as u32
}

/// Result of `UnlockedVault.keep_decoy_activity`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DecoyActivity {
    /// The decoy vault's log changed: save the decoy slot.
    pub decoy_changed: bool,
    /// This vault's log changed: reconcile and save.
    pub real_changed: bool,
}

/// This device's locked events (docs/SPEC.md "Activity"): one file of a
/// fixed size beside the main vault's files, sealed to the main vault's
/// public key, so recording needs no key and no approval and only an
/// unlocked vault reads it. Persist `to_bytes()` after `record` and after
/// `set_activity_decoy` returns true; nothing else changes it.
#[derive(uniffi::Object)]
pub struct ActivityBox(Mutex<activity::ActivityBox>);

impl ActivityBox {
    fn lock(&self) -> std::sync::MutexGuard<'_, activity::ActivityBox> {
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

#[uniffi::export]
impl ActivityBox {
    /// A box of filler only, the size of any box.
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self(Mutex::new(activity::ActivityBox::new(&mut OsRng))))
    }

    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(Mutex::new(
            activity::ActivityBox::from_bytes(&bytes)?,
        ))))
    }

    /// Always `activity_box_size()` bytes.
    pub fn to_bytes(&self) -> Vec<u8> {
        self.lock().to_bytes()
    }

    /// Records a locked event for the main vault `vault`: `kind` as in
    /// `ActivityEvent`, `site` what was looked up or saved, `name` as in
    /// `ActivityEvent` (usually empty), `found` what a Get or AutoFill
    /// returned (as `FoundLogin`s; `site` of each is its site). The oldest
    /// cell is pushed out.
    pub fn record(
        &self,
        vault: &Vault,
        kind: String,
        site: String,
        name: String,
        found: Vec<FoundLogin>,
        now: u64,
    ) -> Result<()> {
        let event = activity::Event::new(&kind, &site, &name, 0, now, &mut OsRng);
        let logins: Vec<activity::Login> = found
            .into_iter()
            .map(|f| {
                (
                    if f.site.is_empty() {
                        site.clone()
                    } else {
                        f.site
                    },
                    f.username,
                    f.password,
                )
            })
            .collect();
        Ok(self.lock().record(&vault.0, &event, &logins, &mut OsRng)?)
    }
}

/// The size of every activity box file.
#[uniffi::export]
pub fn activity_box_size() -> u64 {
    activity::BOX_SIZE as u64
}

/// How many locked events a box keeps.
#[uniffi::export]
pub fn activity_box_cells() -> u32 {
    activity::BOX_CELLS as u32
}

// ------------------------------------------------------------------ sharing

const SHARED_ENTRY_ID: &str = "vulti-shared";
/// `vulti-share-status-<device id>`: one owner device's record of its members' status.
const SHARE_STATUS_PREFIX: &str = "vulti-share-status-";

fn status_device(id: &str) -> Option<u8> {
    id.strip_prefix(SHARE_STATUS_PREFIX)?.parse().ok()
}

/// What one owner device last knew of one member: the tracking fields of
/// `SharedMember`. Each device writes its own record of these, never the
/// sharing record, so two devices noting the same member at once cannot
/// undo a change to what is shared that the other made.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct MemberStatus {
    pub member: String,
    #[serde(default)]
    pub last_seen: u64,
    #[serde(default)]
    pub synced: String,
    #[serde(default)]
    pub sent: String,
    #[serde(default)]
    pub sent_seq: u64,
    #[serde(default)]
    pub synced_version: u64,
}

/// One owner device's record of its members' status.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ShareStatus {
    pub device: u8,
    pub members: Vec<MemberStatus>,
    pub created_at: u64,
    pub updated_at: u64,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct StatusNote {
    #[serde(default)]
    members: Vec<MemberStatus>,
}

/// The record that stores `status` in the vault: save it like any edited
/// entry (seal with a newer `updated_at`, add, reconcile).
#[uniffi::export]
pub fn share_status_entry(status: ShareStatus) -> Result<Entry> {
    let notes = serde_json::to_string(&StatusNote {
        members: status.members,
    })
    .map_err(|e| VultiError::Malformed {
        reason: e.to_string(),
    })?;
    let mut e = Entry::from(bare_status_entry(
        &format!("{SHARE_STATUS_PREFIX}{}", status.device),
        notes,
    ));
    e.created_at = status.created_at;
    e.updated_at = status.updated_at;
    Ok(e)
}

fn bare_status_entry(id: &str, notes: String) -> vault::Entry {
    // Built from JSON, so fields added to Entry later take their defaults.
    serde_json::from_value(serde_json::json!({
        "id": id, "host": "", "username": "", "password": "", "notes": notes,
        "quick": false, "created_at": 0, "updated_at": 0,
    }))
    .expect("a status record is a valid entry")
}

/// `m` with what every device recorded: the latest `last_seen`; the
/// `synced` of the highest `synced_version`, then of the latest
/// `last_seen`; the `sent` of the highest `sent_seq`; between equal ones,
/// the record written last. The sharing record's own values (an older app's
/// tracking, or a copy of the merged values) count as one more record that
/// loses every tie: a device's own record is what it last decided.
fn merge_status(m: &mut SharedMember, all: &[ShareStatus]) {
    let mut synced = (m.synced_version, m.last_seen, 0, m.synced.clone());
    let mut sent = (m.sent_seq, 0, m.sent.clone());
    for d in all {
        for s in d.members.iter().filter(|s| s.member == m.id) {
            m.last_seen = m.last_seen.max(s.last_seen);
            synced = synced.max((
                s.synced_version,
                s.last_seen,
                d.updated_at,
                s.synced.clone(),
            ));
            sent = sent.max((s.sent_seq, d.updated_at, s.sent.clone()));
        }
    }
    (m.synced_version, _, _, m.synced) = synced;
    (m.sent_seq, _, m.sent) = sent;
}
/// Largest share package before sealing. Keeps a package inside one
/// protocol frame after it has been sealed and base64-encoded twice.
const MAX_SHARE_PACKAGE: usize = 384 * 1024;

/// The sharing record's notes. Several of the owner's devices write this
/// record, sometimes at once, so every part of it carries the time it was
/// last changed (`all_at`, `codes_at`, `marks`, `kinds`, `gone`, a member's `at`) and two
/// versions merge part by part (`SharedNote::join`): a login shared on one
/// device and a member added on another both survive. `all`, `ids` and
/// `members` are what the parts add up to. A member's status is not kept
/// here but in each device's own record (`ShareStatus`).
#[derive(Clone, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct SharedNote {
    #[serde(default)]
    all: bool,
    #[serde(default)]
    ids: Vec<String>,
    #[serde(default)]
    members: Vec<MemberNote>,
    /// When `all` was last switched.
    #[serde(default)]
    all_at: u64,
    /// Share 2FA codes is off. Stored this way round so that a record from
    /// before the switch reads as on, as it was.
    #[serde(default)]
    codes_off: bool,
    /// When Share 2FA codes was last switched.
    #[serde(default)]
    codes_at: u64,
    /// Every entry id ever marked: shared or not, and since when.
    #[serde(default)]
    marks: BTreeMap<String, Mark>,
    /// Removed members: id -> when. A member is there while its `at` is
    /// later than this.
    #[serde(default)]
    gone: BTreeMap<String, u64>,
    /// Every kind ever shared whole (`SharedState.kinds`): on or off, and
    /// since when. Absent on a record from before kinds, and left out while
    /// empty, so such a record is written as it was.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    kinds: BTreeMap<String, Mark>,
}

#[derive(Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct Mark {
    on: bool,
    at: u64,
}

/// `marks` made to say `want` is on and nothing else is, each change timed `at`.
fn set_marks(marks: &mut BTreeMap<String, Mark>, want: &[String], at: u64) {
    for (key, mark) in marks.iter_mut() {
        if mark.on && !want.contains(key) {
            *mark = Mark { on: false, at };
        }
    }
    for key in want {
        if !marks.get(key).is_some_and(|m| m.on) {
            marks.insert(key.clone(), Mark { on: true, at });
        }
    }
}

/// For each key the later mark, whichever side it is on. A tie goes to off.
fn join_marks(ours: &mut BTreeMap<String, Mark>, theirs: &BTreeMap<String, Mark>) {
    for (key, t) in theirs {
        let o = ours.entry(key.clone()).or_insert(*t);
        if (t.at, !t.on) > (o.at, !o.on) {
            *o = *t;
        }
    }
}

/// The keys whose mark is on, sorted.
fn marked_on(marks: &BTreeMap<String, Mark>) -> Vec<String> {
    marks
        .iter()
        .filter(|(_, m)| m.on)
        .map(|(k, _)| k.clone())
        .collect()
}

/// A member's own choice of what it gets, instead of the default
/// (`SharedMember.own`). Every part carries the time it last changed, as the
/// default's do, so two of the owner's devices' changes merge. The choice
/// is kept while `on` is off, so switching it back on finds it as it was
/// left only if nothing else changed it; the apps copy the default in
/// (`share_own_choice`). Left out of the record while empty, so a member
/// that never had one is written as before.
#[derive(Clone, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct OwnNote {
    #[serde(default)]
    on: bool,
    #[serde(default)]
    on_at: u64,
    #[serde(default)]
    all: bool,
    #[serde(default)]
    all_at: u64,
    #[serde(default)]
    marks: BTreeMap<String, Mark>,
    #[serde(default)]
    kinds: BTreeMap<String, Mark>,
}

impl OwnNote {
    fn is_empty(&self) -> bool {
        *self == Self::default()
    }

    fn latest(&self) -> u64 {
        self.marks
            .values()
            .chain(self.kinds.values())
            .map(|m| m.at)
            .fold(self.on_at.max(self.all_at), u64::max)
    }

    /// `self` with what `m`'s own fields changed, each change timed `at`.
    fn changed_to(mut self, m: &SharedMember, at: u64) -> Self {
        if m.own != self.on {
            self.on = m.own;
            self.on_at = at;
        }
        if m.own_all != self.all {
            self.all = m.own_all;
            self.all_at = at;
        }
        set_marks(&mut self.marks, &m.own_ids, at);
        set_marks(&mut self.kinds, &m.own_kinds, at);
        self
    }

    /// Part by part, the later change. Ties go to not shared (and to no own choice).
    fn join(mut self, other: &Self) -> Self {
        if (other.on_at, !other.on) > (self.on_at, !self.on) {
            self.on = other.on;
            self.on_at = other.on_at;
        }
        if (other.all_at, !other.all) > (self.all_at, !self.all) {
            self.all = other.all;
            self.all_at = other.all_at;
        }
        join_marks(&mut self.marks, &other.marks);
        join_marks(&mut self.kinds, &other.kinds);
        self
    }
}

/// A bot's Ask first (`SharedMember.ask`) and its Always available logins,
/// each part timed so two of the owner's devices' changes merge, as
/// `OwnNote`'s are. Left out of the record while empty.
#[derive(Clone, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct AskNote {
    #[serde(default)]
    on: bool,
    #[serde(default)]
    on_at: u64,
    #[serde(default)]
    open: BTreeMap<String, Mark>,
    /// What the owner allowed it (`SharedMember.grants`), by ask id, until
    /// each one's end. A grant never changes but to end.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    grants: BTreeMap<String, MemberGrant>,
}

impl AskNote {
    fn is_empty(&self) -> bool {
        *self == Self::default()
    }

    fn latest(&self) -> u64 {
        let grants = self.grants.values().map(|g| g.at);
        let open = self.open.values().map(|m| m.at);
        open.chain(grants).fold(self.on_at, u64::max)
    }

    fn changed_to(mut self, m: &SharedMember, at: u64) -> Self {
        if m.ask != self.on {
            self.on = m.ask;
            self.on_at = at;
        }
        set_marks(&mut self.open, &m.open_ids, at);
        for g in &m.grants {
            self.take_grant(g);
        }
        self.grants.retain(|_, g| g.until > at);
        self
    }

    /// A new grant, or the end of one: once ended it stays ended.
    fn take_grant(&mut self, g: &MemberGrant) {
        let ours = self.grants.entry(g.id.clone()).or_insert_with(|| g.clone());
        ours.ended |= g.ended;
    }

    /// Part by part, the later change. A tie goes to Ask first, and to not
    /// always available: the side that holds less. An ended grant is ended.
    fn join(mut self, other: &Self) -> Self {
        if (other.on_at, other.on) > (self.on_at, self.on) {
            self.on = other.on;
            self.on_at = other.on_at;
        }
        join_marks(&mut self.open, &other.open);
        for g in other.grants.values() {
            self.take_grant(g);
        }
        self
    }
}

impl SharedNote {
    /// The note of a sharing record; `None` if it does not parse. A record
    /// from before the parts were timed reads as all of them at time 0.
    fn read(notes: &str) -> Option<Self> {
        let mut note: Self = serde_json::from_str(notes).ok()?;
        for id in &note.ids {
            note.marks
                .entry(id.clone())
                .or_insert(Mark { on: true, at: 0 });
        }
        Some(note.settled())
    }

    /// `ids` and `members` made to agree with `marks` and `gone`.
    fn settled(mut self) -> Self {
        let on = |id: &String| self.marks.get(id).is_some_and(|m| m.on);
        let mut ids: Vec<String> = Vec::new();
        for id in &self.ids {
            if on(id) && !ids.contains(id) {
                ids.push(id.clone());
            }
        }
        let rest: Vec<String> = self
            .marks
            .iter()
            .filter(|(id, m)| m.on && !ids.contains(id))
            .map(|(id, _)| id.clone())
            .collect();
        ids.extend(rest);
        self.ids = ids;
        let gone = &self.gone;
        self.members
            .retain(|m| gone.get(&m.id).is_none_or(|at| m.at > *at));
        self
    }

    /// The kinds shared whole, sorted.
    fn shared_kinds(&self) -> Vec<String> {
        self.kinds
            .iter()
            .filter(|(_, m)| m.on)
            .map(|(k, _)| k.clone())
            .collect()
    }

    /// The latest time any part changed.
    fn latest(&self) -> u64 {
        let marks = self.marks.values().chain(self.kinds.values()).map(|m| m.at);
        let gone = self.gone.values().copied();
        let members = self
            .members
            .iter()
            .map(|m| m.at.max(m.own.latest()).max(m.ask.latest()));
        marks
            .chain(gone)
            .chain(members)
            .fold(self.all_at.max(self.codes_at), u64::max)
    }

    /// `self` with what `state` changed, each change timed `at`.
    fn changed_to(mut self, state: SharedState, at: u64) -> Self {
        if state.all != self.all {
            self.all = state.all;
            self.all_at = at;
        }
        if state.codes == self.codes_off {
            self.codes_off = !state.codes;
            self.codes_at = at;
        }
        for (id, mark) in self.marks.iter_mut() {
            if mark.on && !state.ids.contains(id) {
                *mark = Mark { on: false, at };
            }
        }
        for id in &state.ids {
            if !self.marks.get(id).is_some_and(|m| m.on) {
                self.marks.insert(id.clone(), Mark { on: true, at });
            }
        }
        self.ids = state.ids;
        set_marks(&mut self.kinds, &state.kinds, at);
        let old = std::mem::take(&mut self.members);
        for m in &old {
            if !state.members.iter().any(|n| n.id == m.id) {
                self.gone.insert(m.id.clone(), at);
            }
        }
        self.members = state
            .members
            .into_iter()
            .map(|m| {
                let prev = old.iter().find(|o| o.id == m.id);
                // Its own choice, each part timed as the default's are.
                let own = prev
                    .map(|o| o.own.clone())
                    .unwrap_or_default()
                    .changed_to(&m, at);
                let ask = prev
                    .map(|o| o.ask.clone())
                    .unwrap_or_default()
                    .changed_to(&m, at);
                let mut new = MemberNote::from(m);
                new.own = own;
                new.ask = ask;
                // Once a bot, always: it is what the member said when it joined.
                new.agent |= prev.is_some_and(|o| o.agent);
                // Unchanged: its old time. A new key or name is a change made
                // now, so it wins over another device's copy of the member.
                new.at = match prev {
                    Some(o) if o.key == new.key && o.name == new.name => o.at,
                    _ => at,
                };
                new
            })
            .collect();
        self.settled()
    }

    /// Both versions in one: for each part the later change, whichever
    /// version it is in. Ties go to not shared, so every device agrees.
    fn join(mut self, other: &Self) -> Self {
        if (other.all_at, !other.all) > (self.all_at, !self.all) {
            self.all = other.all;
            self.all_at = other.all_at;
        }
        if (other.codes_at, other.codes_off) > (self.codes_at, self.codes_off) {
            self.codes_off = other.codes_off;
            self.codes_at = other.codes_at;
        }
        join_marks(&mut self.marks, &other.marks);
        join_marks(&mut self.kinds, &other.kinds);
        for (id, at) in &other.gone {
            let ours = self.gone.entry(id.clone()).or_insert(*at);
            *ours = (*ours).max(*at);
        }
        for theirs in &other.members {
            match self.members.iter_mut().find(|m| m.id == theirs.id) {
                None => self.members.push(theirs.clone()),
                Some(ours) => {
                    let mut kept = if (theirs.at, &theirs.name, &theirs.key)
                        > (ours.at, &ours.name, &ours.key)
                    {
                        theirs.clone()
                    } else {
                        ours.clone()
                    };
                    kept.take_status(ours);
                    kept.take_status(theirs);
                    kept.own = ours.own.clone().join(&theirs.own);
                    kept.ask = ours.ask.clone().join(&theirs.ask);
                    kept.agent = ours.agent || theirs.agent;
                    *ours = kept;
                }
            }
        }
        // A grant past its end is not brought back by an older copy.
        let latest = self.latest();
        for m in &mut self.members {
            m.ask.grants.retain(|_, g| g.until > latest);
        }
        self.settled().sorted()
    }

    /// One order for `ids` and `members`, so equal notes compare equal.
    fn sorted(mut self) -> Self {
        self.ids.sort();
        self.members
            .sort_by(|a, b| (a.added_at, &a.id).cmp(&(b.added_at, &b.id)));
        self
    }
}

/// `reconcile`'s merge of the sharing record's versions: see `SharedNote`.
fn merge_shared(newest: &vault::Entry, others: &[vault::Entry]) -> Option<vault::Entry> {
    let ours = SharedNote::read(&newest.notes)?;
    let mut merged = ours.clone();
    let mut created_at = newest.created_at;
    for other in others {
        if let Some(theirs) = SharedNote::read(&other.notes) {
            merged = merged.join(&theirs);
            if other.created_at != 0 && (created_at == 0 || other.created_at < created_at) {
                created_at = other.created_at;
            }
        }
    }
    let merged = merged.sorted();
    if merged == ours.sorted() {
        return None;
    }
    Some(vault::Entry {
        notes: serde_json::to_string(&merged).ok()?,
        created_at,
        ..newest.clone()
    })
}

#[derive(Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct MemberNote {
    id: String,
    name: String,
    kind: String,
    #[serde(with = "hex_bytes")]
    key: Vec<u8>,
    #[serde(with = "hex_bytes", default)]
    identity: Vec<u8>,
    #[serde(default)]
    uid: u32,
    #[serde(default)]
    added_at: u64,
    #[serde(default)]
    last_seen: u64,
    #[serde(default)]
    synced: String,
    #[serde(default)]
    sent: String,
    #[serde(default)]
    sent_seq: u64,
    #[serde(default, skip_serializing_if = "is_zero")]
    synced_version: u64,
    /// When the member was added.
    #[serde(default)]
    at: u64,
    /// What it gets instead of the default, if anything (`OwnNote`).
    #[serde(default, skip_serializing_if = "OwnNote::is_empty")]
    own: OwnNote,
    /// A bot (`SharedMember.agent`).
    #[serde(default, skip_serializing_if = "is_false")]
    agent: bool,
    /// Its Ask first, if ever set (`AskNote`).
    #[serde(default, skip_serializing_if = "AskNote::is_empty")]
    ask: AskNote,
}

fn is_false(v: &bool) -> bool {
    !*v
}

impl MemberNote {
    /// The record's own copy of the member's status. Each device keeps the
    /// real one in its own record (`ShareStatus`); of two copies, the
    /// further along is kept, as `merge_status` would.
    fn take_status(&mut self, other: &Self) {
        self.last_seen = self.last_seen.max(other.last_seen);
        if (other.synced_version, &other.synced) > (self.synced_version, &self.synced) {
            self.synced_version = other.synced_version;
            self.synced = other.synced.clone();
        }
        if (other.sent_seq, &other.sent) > (self.sent_seq, &self.sent) {
            self.sent_seq = other.sent_seq;
            self.sent = other.sent.clone();
        }
    }
}

/// Someone the vault's logins are shared with: one device (a phone) or one
/// account on the owner's Mac.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SharedMember {
    /// Random, 32 hex characters. Chosen when the member is added.
    pub id: String,
    /// What to show: the phone's device name, or the Mac account's name.
    pub name: String,
    /// "phone" or "mac".
    pub kind: String,
    /// The member's device key, public half (X9.63): packages are sealed to it.
    pub key: Vec<u8>,
    /// A phone's identity key (X9.63), pinned for later sessions. Empty for
    /// a Mac account.
    pub identity: Vec<u8>,
    /// A Mac account's numeric user id. 0 for a phone.
    pub uid: u32,
    pub added_at: u64,
    /// Unix seconds when this member's device last took a package from one
    /// of the owner's devices. 0 = never.
    #[uniffi(default = 0)]
    pub last_seen: u64,
    /// `shared_digest` of the logins the member's device is known to hold.
    /// Empty = it has nothing yet. The member is up to date exactly when
    /// this equals the current `shared_digest`.
    #[uniffi(default = "")]
    pub synced: String,
    /// Mac accounts only: `shared_digest` of the package last written for
    /// this member, and that package's `seq`.
    #[uniffi(default = "")]
    pub sent: String,
    #[uniffi(default = 0)]
    pub sent_seq: u64,
    /// The `version` of the package behind `synced` (0: not known). Between
    /// devices' records, the highest one says what the member holds: a
    /// member keeps the newest content, whoever sent last.
    #[uniffi(default = 0)]
    pub synced_version: u64,
    /// This member gets its own choice (`own_all`, `own_ids`, `own_kinds`)
    /// instead of the default (`SharedState.all`, `ids`, `kinds`). Read what
    /// a member gets with `member_share`; switch it with `share_own_choice`
    /// and change it with `set_member_share`.
    #[uniffi(default = false)]
    pub own: bool,
    /// Its own choice, as `SharedState.all`, `ids` and `kinds` are for the
    /// default. Kept while `own` is off, and then unused.
    #[uniffi(default = false)]
    pub own_all: bool,
    #[uniffi(default = [])]
    pub own_ids: Vec<String>,
    #[uniffi(default = [])]
    pub own_kinds: Vec<String>,
    /// A bot: a member that joined with vulti-agent (its `share_hello` said
    /// `"agent":true`). Only a bot can be on Ask first (SPEC.md 6.33).
    #[uniffi(default = false)]
    pub agent: bool,
    /// Ask first: the logins it gets reach it without password or notes
    /// (`member_logins`), but those in `open_ids`, until the owner allows
    /// them for a time (`seal_login_grant`).
    #[uniffi(default = false)]
    pub ask: bool,
    /// Under Ask first, the logins that stay Always available.
    #[uniffi(default = [])]
    pub open_ids: Vec<String>,
    /// A bot's grants, running or ended early, until each one's end: every
    /// device of the owner knows them, after a restart too. Add one, or set
    /// `ended`; one left out of a change is kept, one past its end goes.
    #[uniffi(default = [])]
    pub grants: Vec<MemberGrant>,
}

impl From<MemberNote> for SharedMember {
    fn from(m: MemberNote) -> Self {
        Self {
            agent: m.agent,
            ask: m.ask.on,
            open_ids: marked_on(&m.ask.open),
            grants: m.ask.grants.values().cloned().collect(),
            own: m.own.on,
            own_all: m.own.all,
            own_ids: marked_on(&m.own.marks),
            own_kinds: marked_on(&m.own.kinds),
            id: m.id,
            name: m.name,
            kind: m.kind,
            key: m.key,
            identity: m.identity,
            uid: m.uid,
            added_at: m.added_at,
            last_seen: m.last_seen,
            synced: m.synced,
            sent: m.sent,
            sent_seq: m.sent_seq,
            synced_version: m.synced_version,
        }
    }
}

impl From<SharedMember> for MemberNote {
    fn from(m: SharedMember) -> Self {
        Self {
            id: m.id,
            name: m.name,
            kind: m.kind,
            key: m.key,
            identity: m.identity,
            uid: m.uid,
            added_at: m.added_at,
            last_seen: m.last_seen,
            synced: m.synced,
            sent: m.sent,
            sent_seq: m.sent_seq,
            synced_version: m.synced_version,
            at: 0,
            own: OwnNote::default(),
            agent: m.agent,
            ask: AskNote::default(),
        }
    }
}

/// What a vault shares and with whom. Kept inside the vault (as a record
/// the apps never see as an entry), so it syncs between the owner's devices.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SharedState {
    /// Share every login, now and later, whatever `ids` says: the switch
    /// for the kind "login" (`share_kinds()`).
    pub all: bool,
    /// Ids of the entries marked as shared. May name entries that do not
    /// exist (deleted, or a member's save that has not been accepted yet).
    pub ids: Vec<String>,
    pub members: Vec<SharedMember>,
    pub created_at: u64,
    pub updated_at: u64,
    /// The record this state was read from. Not for the app to read or
    /// change: copy the state from `VaultContents.shared`, change `all`,
    /// `kinds`, `ids` or `members`, and give it to `shared_entry`, which works out
    /// from this what changed. Empty for a vault that never shared.
    #[uniffi(default = "")]
    pub base: String,
    /// The old "Share 2FA codes" switch, kept so records still read. It no
    /// longer does anything: members never get codes (`shared_logins`).
    /// Last, so positional constructors keep working.
    #[uniffi(default = true)]
    pub codes: bool,
    /// The kinds shared whole, now and later, whatever `ids` says: any of
    /// "note", "card", "identity", "wifi", "ssh", "file" (`share_kinds()`
    /// but "login", whose switch is `all`). Any order; a kind this version
    /// does not know is kept and shares nothing. Empty on a vault that
    /// never switched one on.
    #[uniffi(default = [])]
    pub kinds: Vec<String>,
}

/// What member `member_id` gets: `state` with its `all`, `ids` and `kinds`
/// replaced by the member's own choice when it has one (`SharedMember.own`),
/// else `state` as it is (the default). Give the answer, not `state`, to
/// `shared_logins`, `shared_blobs` and `shared_digest` for anything about
/// one member: its package, its files, whether it is up to date. A member
/// not in `state` gets the default.
#[uniffi::export]
pub fn member_share(state: SharedState, member_id: String) -> SharedState {
    let Some(m) = state.members.iter().find(|m| m.id == member_id && m.own) else {
        return state;
    };
    let (all, ids, kinds) = (m.own_all, m.own_ids.clone(), m.own_kinds.clone());
    SharedState {
        all,
        ids,
        kinds,
        ..state
    }
}

/// `state` with member `member_id` given its own choice (`on`), starting as
/// a copy of the default, or back on the default (`!on`). Unchanged when
/// the member is not in `state` or already is as asked. Save it with
/// `shared_entry`.
#[uniffi::export]
pub fn share_own_choice(mut state: SharedState, member_id: String, on: bool) -> SharedState {
    let (all, ids, kinds) = (state.all, state.ids.clone(), state.kinds.clone());
    if let Some(m) = state.members.iter_mut().find(|m| m.id == member_id) {
        if m.own != on {
            m.own = on;
            if on {
                m.own_all = all;
                m.own_ids = ids;
                m.own_kinds = kinds;
            }
        }
    }
    state
}

/// `state` with member `member_id`'s own choice set to `share`'s `all`,
/// `ids` and `kinds`: take `member_share`, change it as the default is
/// changed, and give it back here. Gives the member its own choice if it
/// had none. Unchanged when the member is not in `state`. Save it with
/// `shared_entry`.
#[uniffi::export]
pub fn set_member_share(
    mut state: SharedState,
    member_id: String,
    share: SharedState,
) -> SharedState {
    if let Some(m) = state.members.iter_mut().find(|m| m.id == member_id) {
        m.own = true;
        m.own_all = share.all;
        m.own_ids = share.ids;
        m.own_kinds = share.kinds;
    }
    state
}

/// `state` with a member's taken saves shared with it: their accepted ids
/// (`accepted_entry_id`) join the member's own choice when it has one (unless
/// it gets every login), else the default (unless every login is shared).
/// `member_id` empty or not a member: the default. Unchanged state means
/// nothing to save.
#[uniffi::export]
pub fn share_member_saves(
    mut state: SharedState,
    member_id: String,
    accepted: Vec<String>,
) -> SharedState {
    let add = |all: bool, ids: &mut Vec<String>| {
        if !all {
            for id in &accepted {
                if !ids.contains(id) {
                    ids.push(id.clone());
                }
            }
        }
    };
    match state
        .members
        .iter_mut()
        .find(|m| m.id == member_id && m.own)
    {
        Some(m) => add(m.own_all, &mut m.own_ids),
        None => add(state.all, &mut state.ids),
    }
    state
}

/// One row of the Sharing pane's "What they get" (`share_kinds()`).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ShareKind {
    /// "login", "note", "card", "identity", "wifi", "secret", "ssh" or "file": what
    /// `shareable_kinds` gives an entry, and (but "login") what goes into
    /// `SharedState.kinds`.
    pub kind: String,
    /// "Login", "Secure note", "Card", "ID", "Wi-Fi", "Secret key", "SSH key", "File".
    pub name: String,
    /// The row's words: "Logins", "Notes", "Cards", "IDs", "Wi-Fi",
    /// "Secret keys", "SSH keys", "Files".
    pub plural: String,
}

/// The kinds of entry that can be shared, in the Sharing pane's order:
/// logins, then notes, cards, IDs, Wi-Fi, secret keys and SSH keys (named
/// as `item_kinds()` names them), then files. A secret key goes to a bot
/// only, always as ask first (`member_logins`), and never to a person.
#[uniffi::export]
pub fn share_kinds() -> Vec<ShareKind> {
    let kind = |kind: &str, name: &str, plural: &str| ShareKind {
        kind: kind.into(),
        name: name.into(),
        plural: plural.into(),
    };
    let item = |k: &str| {
        let known = vulti_core::item::kind(k);
        kind(
            k,
            known.map_or(k, |i| i.name),
            known.map_or(k, |i| i.plural),
        )
    };
    vec![
        kind("login", "Login", "Logins"),
        item("note"),
        item("card"),
        item("identity"),
        item("wifi"),
        item("secret"),
        item("ssh"),
        kind("file", "File", "Files"),
    ]
}

/// The folder every platform keeps the photos of cards and IDs in.
const SCANS_FOLDER: &str = "Scans";

/// The entry ids named in some live item's photos: files that are a photo
/// of a card or an ID. They belong to that item and are never shared.
pub(crate) fn photo_ids(entries: &[Entry]) -> std::collections::BTreeSet<String> {
    entries
        .iter()
        .filter(|e| !e.deleted)
        .filter_map(|e| e.item.as_ref())
        .flat_map(|i| vulti_core::item::Item::from(i.clone()).photos())
        .collect()
}

/// The share kind of an entry that is not deleted (`share_kinds()`), or
/// `None` when it can never be shared: a login without a password (a
/// passkey or a code alone), an item of a kind this version does not know,
/// a photo of a card or an ID (`photos`: `photo_ids`), any file in the
/// "Scans" folder.
pub(crate) fn share_kind(
    e: &Entry,
    photos: &std::collections::BTreeSet<String>,
) -> Option<&'static str> {
    if e.deleted {
        return None;
    }
    if let Some(it) = &e.item {
        return ["note", "card", "identity", "wifi", "secret", "ssh"]
            .into_iter()
            .find(|k| *k == it.kind);
    }
    if let Some(f) = &e.file {
        // Every platform saves a photo into "Scans" before the item that
        // names it, and a failed save can leave one behind: nothing in that
        // folder is ever shared, named by an item yet or not.
        let scan = f.folder == SCANS_FOLDER
            || f.folder
                .strip_prefix(SCANS_FOLDER)
                .is_some_and(|r| r.starts_with('/'));
        return (!scan && !photos.contains(&e.id)).then_some("file");
    }
    (!e.password.is_empty()).then_some("login")
}

/// For every entry that can be shared, its share kind by entry id: "login",
/// "note", "card", "identity", "wifi", "ssh" or "file" (`share_kinds()`).
/// An entry that is not in the answer can never be shared, so it gets no
/// Share control and counts in no kind: a deleted or retired entry, a login
/// without a password (a passkey or a one-time code alone), an item of a
/// kind this version does not know, and a file that is a photo of a card or
/// an ID (named in an item's photos). Give it the vault's entries
/// (`VaultContents.entries`): a photo is known only from its item.
#[uniffi::export]
pub fn shareable_kinds(entries: Vec<Entry>) -> HashMap<String, String> {
    let photos = photo_ids(&entries);
    entries
        .iter()
        .filter(|e| e.retired_at == 0)
        .filter_map(|e| Some((e.id.clone(), share_kind(e, &photos)?.to_owned())))
        .collect()
}

/// The record that stores `state` in the vault. Take the state from
/// `VaultContents.shared` (keeping its `base`), change it, set `updated_at`
/// to `max(now, old updated_at + 1)`, then save the record like any edited
/// entry (seal, add, reconcile).
///
/// Only what differs from the state as it was read is recorded as changed,
/// at `updated_at`. When another of the owner's devices changed the record
/// at the same time, `reconcile` keeps both changes: the later one wins
/// for each entry's mark, each kind, each member and `all`.
#[uniffi::export]
pub fn shared_entry(state: SharedState) -> Result<Entry> {
    let base = SharedNote::read(&state.base).unwrap_or_default();
    let at = state.updated_at.max(base.latest() + 1);
    let created_at = state.created_at;
    let notes =
        serde_json::to_string(&base.changed_to(state, at)).map_err(|e| VultiError::Malformed {
            reason: e.to_string(),
        })?;
    Ok(Entry {
        id: SHARED_ENTRY_ID.to_owned(),
        notes,
        created_at,
        updated_at: at,
        ..Entry::default()
    })
}

/// What goes to members (SPEC.md 6.11), sorted by id. An entry goes when it
/// is in `state.ids` or its kind is shared whole (`state.all` for logins,
/// `state.kinds` for the rest), as:
///
/// - a login (never one without a password): site, username, password and
///   notes; never a one-time code (`owner_code` says it has one), the login
///   page or the password history;
/// - a secure note: its title and text only;
/// - a card: `item` with its title and only `cardholder`, `number` and
///   `expiry`. Never the CVV or the PIN;
/// - an ID, a Wi-Fi network, an SSH key: `item` with its title and only the
///   fields a locked Get shows (an SSH key is its public key only);
/// - a file: `file` with its label, name, type, size, blob id and key, and
///   nothing else. Never a photo of a card or an ID.
///
/// An item goes without its entry's notes (a note's text is its notes), its
/// folder and its photos. Nothing deleted goes, and nothing retired: a
/// retired login, item or file is not for a member or a bot. Every platform
/// must use this.
#[uniffi::export]
pub fn shared_logins(state: SharedState, entries: Vec<Entry>) -> Vec<Entry> {
    let ids: std::collections::BTreeSet<&str> = state.ids.iter().map(String::as_str).collect();
    let photos = photo_ids(&entries);
    let mut out: Vec<Entry> = Vec::new();
    for e in entries {
        if e.retired_at != 0 {
            continue;
        }
        let Some(kind) = share_kind(&e, &photos) else {
            continue;
        };
        let whole = match kind {
            "login" => state.all,
            k => state.kinds.iter().any(|s| s == k),
        };
        if !(whole || ids.contains(e.id.as_str())) {
            continue;
        }
        if kind == "login" {
            // Members get the current password only: no login page, and never
            // a one-time code. A code shows only with two of the owner's own
            // devices (SPEC.md 6.23), so a member's one device cannot have both
            // factors; a code-only login is not shared at all.
            // Only that it has one goes: the member shows "a code is needed".
            out.push(Entry {
                password_history: Vec::new(),
                login_url: None,
                owner_code: e.totp.is_some(),
                totp: None,
                ..e
            });
            continue;
        }
        let base = Entry {
            id: e.id.clone(),
            created_at: e.created_at,
            updated_at: e.updated_at,
            ..Entry::default()
        };
        if kind == "file" {
            out.push(Entry {
                file: e.file.map(|f| FileRef {
                    folder: String::new(),
                    ..f
                }),
                ..base
            });
            continue;
        }
        let Some(item) = e
            .item
            .map(vulti_core::item::Item::from)
            .and_then(|i| vulti_core::quick::shared_item(&i))
        else {
            continue;
        };
        out.push(Entry {
            notes: if kind == "note" {
                e.notes
            } else {
                String::new()
            },
            item: Some(item.into()),
            ..base
        });
    }
    out.sort_by(|a, b| a.id.cmp(&b.id));
    out
}

/// The blob ids of the files members are given (`shared_logins`), sorted,
/// each once. The only blobs an owner device may give a member, and only
/// while unlocked (APP-PROTOCOL.md "Sharing", "Files for a member").
#[uniffi::export]
pub fn shared_blobs(state: SharedState, entries: Vec<Entry>) -> Vec<String> {
    let blobs: std::collections::BTreeSet<String> = shared_logins(state, entries)
        .into_iter()
        .filter_map(|e| e.file.map(|f| f.blob))
        .collect();
    blobs.into_iter().collect()
}

/// A fingerprint of exactly what members are given: it changes when a
/// shared entry is added, removed or changed, and at no other time. Compare
/// it with `SharedMember.synced` to say whether a member is up to date.
/// 64 lowercase hex characters. A vault that shares only logins and notes
/// has the digest it had before the other kinds could be shared.
#[uniffi::export]
pub fn shared_digest(state: SharedState, entries: Vec<Entry>) -> String {
    let mut parts: Vec<Vec<u8>> = Vec::new();
    let (state_for_secrets, entries_for_secrets) = (state.clone(), entries.clone());
    for e in shared_logins(state, entries) {
        if let Some(f) = e.file {
            parts.push(e.id.into_bytes());
            parts.push(b"file".to_vec());
            parts.push(f.label.into_bytes());
            parts.push(f.name.into_bytes());
            parts.push(f.mime.into_bytes());
            parts.push(f.size.to_string().into_bytes());
            parts.push(f.blob.into_bytes());
            parts.push(f.key.into_bytes());
            continue;
        }
        // A note: its title and text. Another item: its kind, its title and
        // its fields in key order. A login never has an item.
        if let Some(it) = e.item {
            parts.push(e.id.into_bytes());
            if it.kind == "note" {
                parts.push(b"note".to_vec());
                parts.push(it.title.into_bytes());
                parts.push(e.notes.into_bytes());
                continue;
            }
            parts.push(it.kind.into_bytes());
            parts.push(it.title.into_bytes());
            let fields: BTreeMap<String, String> = it.fields.into_iter().collect();
            for (k, v) in fields {
                parts.push(k.into_bytes());
                parts.push(v.into_bytes());
            }
            continue;
        }
        parts.push(e.id.into_bytes());
        parts.push(e.host.into_bytes());
        parts.push(e.username.into_bytes());
        parts.push(e.password.into_bytes());
        let totp = e
            .totp
            .map(|t| serde_json::to_vec(&vulti_core::totp::Totp::from(t)).unwrap_or_default());
        parts.push(totp.unwrap_or_default());
        // Adding or removing a code changes what members show.
        parts.push(vec![u8::from(e.owner_code)]);
        // Notes go to members too; a login without them keeps the digest it had.
        if !e.notes.is_empty() {
            parts.push(b"notes".to_vec());
            parts.push(e.notes.into_bytes());
        }
    }
    // A secret key goes to a bot as ask first: its name, never its secret.
    // A vault that shares none keeps the digest it had.
    for (id, title, kind) in ask_first::shared_secret_names(state_for_secrets, entries_for_secrets)
    {
        parts.push(id.into_bytes());
        parts.push(b"secret".to_vec());
        parts.push(title.into_bytes());
        parts.push(kind.into_bytes());
    }
    vulti_core::share::digest(&parts)
}

/// What a locked device keeps beside a queued save to list its unsynced
/// changes (docs/SPEC.md 6.7): never a password.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct UnsyncedNote {
    pub site: String,
    pub username: String,
    /// "add", "edit" or "passkey".
    pub kind: String,
    /// Unix seconds when it was saved.
    pub at: u64,
    /// The name of the device it happened on; empty when not said.
    #[uniffi(default = "")]
    pub by: String,
}

/// Seal a note to this device's own quick key (`device_key`: its public
/// half, X9.63). Needs no user check.
#[uniffi::export]
pub fn seal_unsynced_note(device_key: Vec<u8>, note: UnsyncedNote) -> Result<Vec<u8>> {
    let recipient = PublicKey::from_sec1_bytes(&device_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    let note = vulti_core::share::UnsyncedNote {
        site: note.site,
        username: note.username,
        kind: note.kind,
        at: note.at,
        by: note.by,
    };
    Ok(note.seal(&recipient, &mut OsRng)?)
}

/// Open a note sealed with `seal_unsynced_note`. One device-key operation,
/// so call it under a user check. Fails for anything that is not a note.
#[uniffi::export]
pub fn open_unsynced_note(
    key: Arc<dyn DeviceKeyProvider>,
    own_key: Vec<u8>,
    sealed: Vec<u8>,
) -> Result<UnsyncedNote> {
    let own = PublicKey::from_sec1_bytes(&own_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    let n = vulti_core::share::UnsyncedNote::open(&Adapter(key.as_ref()), &own, &sealed)?;
    Ok(UnsyncedNote {
        site: n.site,
        username: n.username,
        kind: n.kind,
        at: n.at,
        by: n.by,
    })
}

/// The id an entry will have if `sealed` (a login a member or a locked
/// device saved with `Vault.seal_entry`) is accepted as a new entry. Add it
/// to `SharedState.ids` when taking in a member's save, so the login is
/// shared as soon as it exists.
#[uniffi::export]
pub fn accepted_entry_id(sealed: Vec<u8>) -> String {
    vulti_core::sync::accepted_entry_id(&sealed)
}

/// The id `entry`, a locked save sealed as `sealed`, will have if it is
/// accepted as a new entry: a new login's comes from its site and username
/// (so two devices taking in different saves for one new login make one
/// entry), anything else's from `accepted_entry_id`. For a device's own
/// locked saves, where the entry is known.
#[uniffi::export]
pub fn accepted_save_id(entry: Entry, sealed: Vec<u8>) -> String {
    vulti_core::sync::accepted_save_id(&entry.into(), &sealed)
}

/// What a member receives: enough to look the shared logins up and to save
/// new ones, and nothing that can unlock.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SharePackage {
    /// `Vault.to_bytes()` of the owner's vault: public. The member seals
    /// its own saves with it.
    pub vault: Vec<u8>,
    /// Identity keys (X9.63) of the owner's three devices, by device id. A
    /// phone member pins them for later `share` sessions.
    pub roster: HashMap<u8, Vec<u8>>,
    /// What to show as "Shared by": the owner's device or account name.
    pub from: String,
    /// The receiving member's id.
    pub member: String,
    /// Unix seconds when the package was made: the tie-break between two
    /// packages of the same `version`.
    pub seq: u64,
    /// What is shared (`shared_logins`). Of a login `id`, `host`,
    /// `username`, `password`, `notes` and `owner_code` are carried; of a
    /// note its `id`, title and text; of a card, ID, Wi-Fi network or SSH
    /// key its `id` and `item`; of a file its `id` and `file` (with the
    /// key). Everything else is blank. Opened, every entry has `quick`
    /// true: give them as they are to `QuickStore.rebuild` and
    /// `quick_find_in_entries`, which keep a file's key only for entries
    /// like these, and never to a vault log.
    pub logins: Vec<Entry>,
    /// `VaultLog.version()` of the owner's copy it was made from (0: an
    /// older owner app). A member keeps the package with the highest
    /// `(version, seq)`, so a device that has not yet synced a change
    /// cannot replace what another device already sent.
    #[uniffi(default = 0)]
    pub version: u64,
    /// The quick keys (X9.63) of the owner's devices: the member seals a
    /// note to each with every locked save, so a locked owner device can
    /// say what it is (site, username, add or edit). Empty from an older
    /// owner app.
    #[uniffi(default = [])]
    pub note_keys: Vec<Vec<u8>>,
    /// A bot on Ask first: the logins it may ask for, without password or
    /// notes (`member_logins`; SPEC.md 6.33). Not in `logins`, so a member
    /// app from before this never sees them.
    #[uniffi(default = [])]
    pub ask_first: Vec<AskFirstLogin>,
}

/// How many owner keys a package carries at most (`SharePackage.note_keys`).
const MAX_NOTE_KEYS: usize = 8;

#[derive(serde::Serialize, serde::Deserialize)]
struct PackageNote {
    v: u8,
    #[serde(with = "hex_bytes")]
    vault: Vec<u8>,
    roster: BTreeMap<u8, String>,
    from: String,
    member: String,
    seq: u64,
    logins: Vec<LoginNote>,
    #[serde(default, skip_serializing_if = "is_zero")]
    version: u64,
    /// Hex X9.63 quick keys of the owner's devices.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    note_keys: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    ask_first: Vec<AskFirstLogin>,
}

/// A P-256 public key in X9.63 form, as a quick key is.
fn is_quick_key(k: &[u8]) -> bool {
    k.len() == 65 && k[0] == 4 && PublicKey::from_sec1_bytes(k).is_ok()
}

fn is_zero(v: &u64) -> bool {
    *v == 0
}

#[derive(serde::Serialize, serde::Deserialize)]
struct LoginNote {
    id: String,
    host: String,
    username: String,
    password: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    totp: Option<vulti_core::totp::Totp>,
    /// The login has a one-time code; the owner keeps it (`Entry.owner_code`).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    owner_code: bool,
    /// The login's notes. A member from before notes ignores them.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    notes: String,
    /// Set for a shared secure note: its title (its text is `notes`). Then
    /// host, username and password are empty, so a member from before
    /// notes, which keeps only logins with a password, leaves it out.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    title: Option<String>,
    /// Set for a shared card, ID, Wi-Fi network or SSH key. Then host,
    /// username, password and notes are empty and there is no `title` (a
    /// member from before these turns any `title` into a note), so that
    /// member, which keeps what has a password and lists what has a site,
    /// leaves it out.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    item: Option<PackageItem>,
    /// Set for a shared file; the rest as for `item`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    file: Option<PackageFile>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct PackageItem {
    kind: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    title: String,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    fields: BTreeMap<String, String>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct PackageFile {
    label: String,
    name: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    mime: String,
    size: u64,
    blob: String,
    key: String,
}

fn hex_of(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn parse_hex(text: &str) -> std::result::Result<Vec<u8>, String> {
    if !text.len().is_multiple_of(2) || !text.is_ascii() {
        return Err("bad hex".into());
    }
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).map_err(|e| e.to_string()))
        .collect()
}

fn unhex(text: &str) -> Result<Vec<u8>> {
    parse_hex(text).map_err(|_| VultiError::Malformed {
        reason: "bad hex".into(),
    })
}

/// Seal a package to a member's device key (`SharedMember.key`). Fails if
/// the package is too large to send in one piece.
#[uniffi::export]
pub fn seal_share_package(member_key: Vec<u8>, package: SharePackage) -> Result<Vec<u8>> {
    let recipient = PublicKey::from_sec1_bytes(&member_key).map_err(|_| VultiError::Malformed {
        reason: "bad member key".into(),
    })?;
    let note = PackageNote {
        v: 1,
        vault: package.vault,
        roster: package
            .roster
            .iter()
            .map(|(id, key)| (*id, hex_of(key)))
            .collect(),
        from: package.from,
        member: package.member,
        seq: package.seq,
        version: package.version,
        ask_first: package.ask_first,
        note_keys: {
            let mut keys: Vec<String> = Vec::new();
            for k in package.note_keys.iter().filter(|k| is_quick_key(k)) {
                let h = hex_of(k);
                if !keys.contains(&h) && keys.len() < MAX_NOTE_KEYS {
                    keys.push(h);
                }
            }
            keys
        },
        logins: package
            .logins
            .into_iter()
            .map(|e| {
                // A card, ID, Wi-Fi network, SSH key or file: that alone.
                let item = e.item.as_ref().filter(|i| i.kind != "note");
                if item.is_some() || e.file.is_some() {
                    return LoginNote {
                        id: e.id,
                        host: String::new(),
                        username: String::new(),
                        password: String::new(),
                        totp: None,
                        owner_code: false,
                        notes: String::new(),
                        title: None,
                        item: item.map(|i| PackageItem {
                            kind: i.kind.clone(),
                            title: i.title.clone(),
                            fields: i
                                .fields
                                .iter()
                                .filter(|(_, v)| !v.is_empty())
                                .map(|(k, v)| (k.clone(), v.clone()))
                                .collect(),
                        }),
                        file: match (item, e.file) {
                            (None, Some(f)) => Some(PackageFile {
                                label: f.label,
                                name: f.name,
                                mime: f.mime,
                                size: f.size,
                                blob: f.blob,
                                key: f.key,
                            }),
                            _ => None,
                        },
                    };
                }
                LoginNote {
                    id: e.id,
                    host: e.host,
                    username: e.username,
                    password: e.password,
                    totp: e.totp.map(Into::into),
                    owner_code: e.owner_code,
                    notes: e.notes,
                    title: e.item.map(|i| i.title),
                    item: None,
                    file: None,
                }
            })
            .collect(),
    };
    let mut plain = to_blob(&note)?;
    // Notes go with the logins; when they would make the package too big,
    // the logins go without them rather than not at all. A secure note is
    // its text, so it goes whole or not at all: then the shared notes stay
    // behind too. Cards, IDs, Wi-Fi, SSH keys and files (a file is only its
    // reference here) are small and always go.
    let mut note = note;
    if plain.len() > MAX_SHARE_PACKAGE {
        note.logins
            .iter_mut()
            .filter(|l| l.title.is_none())
            .for_each(|l| l.notes.clear());
        plain = to_blob(&note)?;
    }
    if plain.len() > MAX_SHARE_PACKAGE {
        note.logins.retain(|l| l.title.is_none());
        plain = to_blob(&note)?;
    }
    if plain.len() > MAX_SHARE_PACKAGE {
        return Err(VultiError::Other {
            reason: "too many shared logins".into(),
        });
    }
    Ok(vulti_core::share::seal_to_device(
        &recipient, &plain, &mut OsRng,
    )?)
}

/// Open a package sealed to this device's key. One device-key operation,
/// so call it under a user check. `own_key` is that key's public half, as
/// the member gave it when it joined.
#[uniffi::export]
pub fn open_share_package(
    key: Arc<dyn DeviceKeyProvider>,
    own_key: Vec<u8>,
    sealed: Vec<u8>,
) -> Result<SharePackage> {
    let own = PublicKey::from_sec1_bytes(&own_key).map_err(|_| VultiError::Malformed {
        reason: "bad member key".into(),
    })?;
    let plain = vulti_core::share::open_with_device(&Adapter(key.as_ref()), &own, &sealed)?;
    let note: PackageNote = from_blob(&plain)?;
    if note.v != 1 {
        return Err(VultiError::Malformed {
            reason: "unknown share package".into(),
        });
    }
    // The vault must parse: the member seals its saves with it.
    let _: vault::VaultPublic = from_blob(&note.vault)?;
    Ok(SharePackage {
        vault: note.vault,
        roster: note
            .roster
            .iter()
            .map(|(id, key)| Ok((*id, unhex(key)?)))
            .collect::<Result<_>>()?,
        from: note.from,
        member: note.member,
        seq: note.seq,
        version: note.version,
        ask_first: note
            .ask_first
            .into_iter()
            .take(ask_first::MAX_ASK_FIRST)
            .collect(),
        note_keys: note
            .note_keys
            .iter()
            .filter_map(|k| parse_hex(k).ok())
            .filter(|k| is_quick_key(k))
            .take(MAX_NOTE_KEYS)
            .collect(),
        logins: note
            .logins
            .into_iter()
            // A file whose blob id is not one names no blob: left out.
            .filter(|l| {
                l.file
                    .as_ref()
                    .is_none_or(|f| vulti_core::blob::is_blob_id(&f.blob))
            })
            .map(|l| Entry {
                id: l.id,
                host: l.host,
                username: l.username,
                password: l.password,
                // On an item or a file this is also what says it came from
                // a share package: `QuickStore.rebuild` then keeps its id,
                // and a file's key (`FoundLogin.file_ref`).
                quick: true,
                created_at: note.seq,
                updated_at: note.seq,
                totp: l.totp.map(Into::into),
                owner_code: l.owner_code,
                notes: l.notes,
                item: match (l.title, l.item) {
                    (Some(title), _) => Some(Item {
                        kind: "note".to_owned(),
                        title,
                        fields: HashMap::new(),
                        folder: String::new(),
                    }),
                    (None, Some(i)) => Some(Item {
                        kind: i.kind,
                        title: i.title,
                        fields: i.fields.into_iter().collect(),
                        folder: String::new(),
                    }),
                    (None, None) => None,
                },
                file: l.file.map(|f| FileRef {
                    label: f.label,
                    name: f.name,
                    mime: f.mime,
                    size: f.size,
                    blob: f.blob,
                    key: f.key,
                    folder: String::new(),
                }),
                ..Entry::default()
            })
            .collect(),
    })
}

// ---------------------------------------------------------- device packages

/// Largest device package before sealing: 512 KiB. A `device_package`
/// frame base64-encodes the sealed package (+49 bytes), wraps it in its
/// inner JSON, seals that in the session (+16) and base64-encodes it again
/// in the outer JSON: about 4/3 * 4/3 of this, 932 KB at the cap, inside
/// the 1 MiB frame with room for the envelopes.
const MAX_DEVICE_PACKAGE: usize = 512 * 1024;
/// What sealing adds: the ephemeral key (33) and the tag (16).
const DEVICE_SEAL_OVERHEAD: usize = 33 + 16;

/// What an unlocked device of a vault sends a locked device of the same
/// vault (automatic sync), so the locked device can rebuild its quick store
/// with `QuickStore.rebuild` at its next Get.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DevicePackage {
    /// The vault mark of the vault the entries come from (16 lowercase hex
    /// characters). A device drops a package whose mark is not its main
    /// vault's.
    pub mark: String,
    /// Unix seconds when the package was made, above the `seq` the guest
    /// said it holds. A device drops a package that is not newer than the
    /// last one it used.
    pub seq: u64,
    /// What the sender's own quick store is rebuilt from (the reconciled
    /// entries). Sealing keeps only what `QuickStore.rebuild` reads: for a
    /// live quick login `host`, `username`, `password`, `notes`, `totp` and
    /// `passkey`; for a live file its `label` and `name`. Opened entries have
    /// an empty `id` (one in `recent`: its own), zero dates, and a `file` with only `label` and `name`.
    /// Pass them straight to `QuickStore.rebuild`, never to a vault log.
    /// In the sender's Recent order, so a locked Get lists them that way.
    pub entries: Vec<Entry>,
    /// The entries in the sender's Recent (the vault's merged Recent), by
    /// id. Sealing marks each login in it; an opened package gives those
    /// entries an id of their own (`recent-<n>`) and lists them here, to
    /// pass as `recent` to `QuickStore.rebuild`. A package from an older
    /// version has none.
    #[uniffi(default = [])]
    pub recent: Vec<String>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct DevicePackageNote {
    v: u8,
    mark: String,
    seq: u64,
    entries: Vec<DeviceEntryNote>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct DeviceEntryNote {
    #[serde(default)]
    quick: bool,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    host: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    username: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    password: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    notes: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    totp: Option<vulti_core::totp::Totp>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    passkey: Option<vulti_core::passkey::Passkey>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    file: Option<DeviceFileNote>,
    /// A card: title, holder, number and expiry only (`quick_view`); its
    /// CVV is `totp`, the receiving device's piece.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    card: Option<vulti_core::item::Item>,
    /// In the sender's Recent.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    recent: bool,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct DeviceFileNote {
    label: String,
    name: String,
}

/// Seal a device package to another device of the same vault: its quick
/// device key (X9.63), as it gave it in `device_hello`. Fails if the
/// package is too large to send in one frame.
#[uniffi::export]
pub fn seal_device_package(device_key: Vec<u8>, package: DevicePackage) -> Result<Vec<u8>> {
    let recipient = PublicKey::from_sec1_bytes(&device_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    let recent: std::collections::HashSet<String> = package.recent.into_iter().collect();
    let entries: Vec<vault::Entry> = package.entries.into_iter().map(Into::into).collect();
    let note = DevicePackageNote {
        v: 1,
        mark: package.mark,
        seq: package.seq,
        // One at a time, so each kept entry's Recent mark comes with it
        // (`quick_view` drops ids).
        entries: entries
            .iter()
            .flat_map(|e| {
                let mark = recent.contains(&e.id);
                vulti_core::device::quick_view(std::slice::from_ref(e))
                    .into_iter()
                    .map(move |v| (v, mark))
            })
            .map(|(e, mark)| DeviceEntryNote {
                quick: e.quick,
                host: e.host.clone(),
                username: e.username.clone(),
                password: e.password.clone(),
                notes: e.notes.clone(),
                totp: e.totp.clone(),
                passkey: e.passkey.clone(),
                file: e.file.as_ref().map(|f| DeviceFileNote {
                    label: f.label.clone(),
                    name: f.name.clone(),
                }),
                card: e.item.clone(),
                recent: mark && e.file.is_none(),
            })
            .collect(),
    };
    let plain = to_blob(&note)?;
    if plain.len() > MAX_DEVICE_PACKAGE {
        return Err(VultiError::Other {
            reason: "too many logins for one device package".into(),
        });
    }
    Ok(vulti_core::device::seal_to_own_device(
        &recipient, &plain, &mut OsRng,
    )?)
}

/// Open a device package sealed to this device's key. One device-key
/// operation, so call it under a user check (the Get it is opened for).
/// `own_key` is that key's public half. A share package does not open here.
#[uniffi::export]
pub fn open_device_package(
    key: Arc<dyn DeviceKeyProvider>,
    own_key: Vec<u8>,
    sealed: Vec<u8>,
) -> Result<DevicePackage> {
    let own = PublicKey::from_sec1_bytes(&own_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    // Refuse what could never have been sealed, before using the key.
    if sealed.len() > MAX_DEVICE_PACKAGE + DEVICE_SEAL_OVERHEAD {
        return Err(VultiError::Malformed {
            reason: "device package too large".into(),
        });
    }
    let plain = vulti_core::device::open_on_own_device(&Adapter(key.as_ref()), &own, &sealed)?;
    let note: DevicePackageNote = from_blob(&plain)?;
    if note.v != 1 {
        return Err(VultiError::Malformed {
            reason: "unknown device package".into(),
        });
    }
    let mut recent = Vec::new();
    Ok(DevicePackage {
        mark: note.mark,
        seq: note.seq,
        entries: note
            .entries
            .into_iter()
            .enumerate()
            .map(|(i, n)| Entry {
                id: if n.recent {
                    let id = format!("recent-{i}");
                    recent.push(id.clone());
                    id
                } else {
                    String::new()
                },
                host: n.host,
                username: n.username,
                password: n.password,
                notes: n.notes,
                quick: n.quick,
                file: n.file.map(|f| FileRef {
                    label: f.label,
                    name: f.name,
                    ..FileRef::default()
                }),
                totp: n.totp.map(Into::into),
                passkey: n.passkey.map(Into::into),
                item: n.card.map(Into::into),
                ..Entry::default()
            })
            .collect(),
        recent,
    })
}

/// Result of `UnlockedVault.reconcile`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct VaultContents {
    /// Every live entry, sorted by host then username.
    pub entries: Vec<Entry>,
    /// Locked saves waiting for the user to accept or reject.
    pub pending: Vec<PendingSave>,
    /// Locked saves for new logins that became entries in this call.
    pub accepted: u32,
    /// Records dropped as unreadable, forged or not allowed.
    pub dropped: u32,
    /// This vault's decoy vault and which entries show in it. `None` in a
    /// vault that has no decoy yet, and always in the decoy vault itself.
    #[uniffi(default = None)]
    pub decoy: Option<DecoyState>,
    /// When each device last synced, by id; a device that never wrote one
    /// is missing.
    #[uniffi(default = [])]
    pub devices: Vec<DeviceSeen>,
    /// The newest change in the vault, a deletion included (Unix seconds): what a device records
    /// as its watermark when it syncs (`DeviceSeen.watermark`).
    #[uniffi(default = 0)]
    pub watermark: u64,
    /// What each device with a sync record is missing, by id (SPEC.md 6.36):
    /// pass it to `unseen_devices`.
    #[uniffi(default = [])]
    pub behind: Vec<DeviceBehind>,
    /// Recent across the vault's devices (`recent_entry`): live entries by
    /// their newest open on any device, newest first, at most 20.
    #[uniffi(default = [])]
    pub recent: Vec<RecentUse>,
    /// Each live entry's last use (detail opened, login copied or filled) on
    /// any device of the vault, newest first; the first 20 are `recent`. An
    /// entry never used, or not among any device's last 500 uses, is not here.
    #[uniffi(default = [])]
    pub last_used: Vec<RecentUse>,
    /// Every device's use history record (SPEC.md 6.28), for `entry_usage`,
    /// `uses_entry` and `password_health`. Opaque.
    #[uniffi(default = [])]
    pub usage: Vec<UsageRecord>,
    /// What this vault shares and with whom. `None` until something is
    /// shared for the first time.
    #[uniffi(default = None)]
    pub shared: Option<SharedState>,
    /// Each owner device's record of its members' status (`share_status_entry`),
    /// by device id. `shared.members` already shows them merged; a device
    /// updates only its own.
    #[uniffi(default = [])]
    pub share_status: Vec<ShareStatus>,
    /// What happened with this vault on every device, newest first, at most
    /// `activity_max_shown()` events (`ActivityEvent`).
    #[uniffi(default = [])]
    pub activity: Vec<ActivityEvent>,
    /// Blob ids of the files of live entries: what this device should hold.
    /// Ask a linked device for the ones that are missing.
    #[uniffi(default = [])]
    pub blobs: Vec<String>,
    /// Blob ids of deleted files that no live entry uses: remove them from
    /// this device.
    #[uniffi(default = [])]
    pub gone_blobs: Vec<String>,
    /// The number of these entries' list (`entry_index`); 0 for contents no
    /// vault gave. The same while nothing the list shows changes.
    #[uniffi(default = 0)]
    pub list: u64,
}

/// Result of `VaultLog.apply`.
#[derive(Clone, Copy, Debug, uniffi::Record)]
pub struct SyncResult {
    pub records_added: u32,
    pub records_retired: u32,
}

/// This device's copy of the vault: ciphertext only, safe to store in a
/// plain file and to send to any paired device. Persist `to_bytes()` after
/// every change.
///
/// To sync with a peer over a `SecureSession`, both sides do:
/// send `summary()` → receive the peer's `delta_for(summary)` → `apply` it.
/// This works while locked.
#[derive(uniffi::Object)]
pub struct VaultLog(Mutex<vulti_core::sync::VaultLog>);

impl VaultLog {
    fn lock(&self) -> std::sync::MutexGuard<'_, vulti_core::sync::VaultLog> {
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

#[uniffi::export]
impl VaultLog {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self(Mutex::default()))
    }

    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(Mutex::new(from_blob(&bytes)?))))
    }

    pub fn to_bytes(&self) -> Result<Vec<u8>> {
        to_blob(&*self.lock())
    }

    pub fn count(&self) -> u64 {
        self.lock().len() as u64
    }

    /// Records held plus records known retired: only grows, and equal on
    /// two copies that hold the same records. A share package's `version`.
    pub fn version(&self) -> u64 {
        self.lock().version()
    }

    /// Add a record from `Vault.seal_entry` (locked) or
    /// `UnlockedVault.seal_entry` (unlocked).
    pub fn add(&self, sealed: Vec<u8>) {
        self.lock().add(&sealed);
    }

    pub fn summary(&self) -> Result<Vec<u8>> {
        to_blob(&self.lock().summary())
    }

    /// What the peer with `their_summary` is missing.
    pub fn delta_for(&self, their_summary: Vec<u8>) -> Result<Vec<u8>> {
        to_blob(&self.lock().delta_for(&from_blob(&their_summary)?))
    }

    /// `delta_for(their_summary)` cut into deltas of at most about
    /// `max_bytes` each, to send as one `delta` message apiece: a big vault's
    /// delta does not fit one frame. Each part is applied on its own.
    pub fn delta_parts_for(&self, their_summary: Vec<u8>, max_bytes: u64) -> Result<Vec<Vec<u8>>> {
        let delta = self.lock().delta_for(&from_blob(&their_summary)?);
        delta
            .split(max_bytes as usize)
            .iter()
            .map(to_blob)
            .collect()
    }

    /// What this log holds, small (docs/APP-PROTOCOL.md "Sketches"): sent
    /// in place of `summary()` to a device that said it reads sketches.
    /// Each has a new random salt.
    pub fn sketch(&self) -> Vec<u8> {
        let mut salt = [0u8; 16];
        rand_core::Rng::fill_bytes(&mut OsRng, &mut salt);
        self.lock().sketch(salt).pack()
    }

    /// The whole log in 32 bytes: the same on two devices exactly when they
    /// hold the same records and retirements.
    pub fn fingerprint(&self) -> Vec<u8> {
        self.lock().fingerprint().to_vec()
    }

    /// What the device whose `sketch()` this is surely lacks, in parts as
    /// `delta_parts_for`. Throws for a malformed sketch.
    pub fn delta_parts_for_sketch(&self, sketch: Vec<u8>, max_bytes: u64) -> Result<Vec<Vec<u8>>> {
        let sketch = vulti_core::sync::Sketch::unpack(&sketch)?;
        let delta = self.lock().delta_for_sketch(&sketch);
        delta
            .split(max_bytes as usize)
            .iter()
            .map(to_blob)
            .collect()
    }

    /// Merge a peer's delta. Removals are only honoured if signed by an
    /// unlocked session of this vault; otherwise nothing changes and this
    /// throws.
    pub fn apply(&self, vault: &Vault, delta: Vec<u8>) -> Result<SyncResult> {
        let applied = self.lock().apply(&vault.0, &from_blob(&delta)?)?;
        Ok(SyncResult {
            records_added: applied.records_added as u32,
            records_retired: applied.records_retired as u32,
        })
    }
}

/// `VaultLog.summary()` packed for the wire (docs/APP-PROTOCOL.md "Packed
/// summaries and deltas"): about half the size. Sent only to a device that
/// said it reads packed ones. Anything that cannot be packed comes back as
/// it is.
#[uniffi::export]
pub fn pack_summary(summary: Vec<u8>) -> Vec<u8> {
    from_blob::<vulti_core::sync::Summary>(&summary)
        .ok()
        .and_then(|s| s.pack())
        .unwrap_or(summary)
}

/// The fingerprint of the log a sketch was made from (`VaultLog.fingerprint`).
/// Throws for a malformed sketch.
#[uniffi::export]
pub fn sketch_fingerprint(sketch: Vec<u8>) -> Result<Vec<u8>> {
    Ok(vulti_core::sync::Sketch::unpack(&sketch)?
        .fingerprint()
        .to_vec())
}

/// The records and retirements in a delta (or a part of one), packed or
/// not: what a receiver counts towards a big sync's progress. 0 for one that
/// does not parse.
#[uniffi::export]
pub fn delta_changes(delta: Vec<u8>) -> u32 {
    let json = match unpack_sync(delta) {
        Ok(j) => j,
        Err(_) => return 0,
    };
    from_blob::<vulti_core::sync::Delta>(&json)
        .map_or(0, |d| (d.records.len() + d.retired.len()) as u32)
}

/// A delta (`VaultLog.delta_for`, or one part of `delta_parts_for`) packed
/// for the wire, as `pack_summary`.
#[uniffi::export]
pub fn pack_delta(delta: Vec<u8>) -> Vec<u8> {
    from_blob::<vulti_core::sync::Delta>(&delta)
        .ok()
        .and_then(|d| d.pack())
        .unwrap_or(delta)
}

/// A received summary or delta as `VaultLog` takes it: a packed one
/// unpacked, anything else as it is. Throws for a packed one that is
/// malformed.
#[uniffi::export]
pub fn unpack_sync(bytes: Vec<u8>) -> Result<Vec<u8>> {
    match bytes.first() {
        Some(&vulti_core::sync::PACKED_SUMMARY) => {
            to_blob(&vulti_core::sync::Summary::unpack(&bytes)?)
        }
        Some(&vulti_core::sync::PACKED_DELTA) => to_blob(&vulti_core::sync::Delta::unpack(&bytes)?),
        _ => Ok(bytes),
    }
}

// --------------------------------------------------------------- quick tier

/// Implemented by the app on top of the Secure Enclave (Apple) or the
/// hardware Keystore (Android).
///
/// The key must be a P-256 key-agreement key that never leaves hardware and
/// needs biometrics or the device passcode. One approval has to cover several
/// operations (a quick-store rebuild needs one per site name), so "one site
/// per approval" is kept by the app: it counts the operations it asks for
/// under each approval (docs/SPEC.md 10.1).
#[uniffi::export(with_foreign)]
pub trait DeviceKeyProvider: Send + Sync {
    /// ECDH with `peer_public_key` (X9.63 uncompressed, 65 bytes). Return the
    /// raw 32-byte shared secret (the x-coordinate), with no KDF applied.
    fn ecdh(&self, peer_public_key: Vec<u8>) -> Result<Vec<u8>>;
}

struct Adapter<'a>(&'a dyn DeviceKeyProvider);

impl DeviceKey for Adapter<'_> {
    fn ecdh(&self, peer: &PublicKey) -> vulti_core::Result<[u8; 32]> {
        let out = self
            .0
            .ecdh(x963(peer))
            .map_err(|e| vulti_core::Error::DeviceKey(e.to_string()))?;
        out.try_into()
            .map_err(|_| vulti_core::Error::DeviceKey("shared secret must be 32 bytes".into()))
    }
}

/// The device key's answers during one unlocked session, for
/// `QuickStore.rebuild_with`: a site's key operation always gives the same
/// result, so a rebuild after a save asks the key only for sites it has not
/// seen (with a big vault a full rebuild is thousands of hardware
/// operations). Holds secrets (each site's slot secret): keep one per
/// unlocked session, for one device key, and `clear` it at lock. Between
/// sessions it is kept only sealed to the vault (`seal`, `open`), so the next
/// unlock rebuilds without the key for every site it already knows.
#[derive(uniffi::Object, Default)]
pub struct QuickKeyMemo(Mutex<HashMap<Vec<u8>, [u8; 32]>>);

#[uniffi::export]
impl QuickKeyMemo {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    /// A separate memo with the same answers. A rebuild keeps only the
    /// answers it used, so a rebuild of part of the sites (the decoy's
    /// store) is given a copy, and this memo still answers every site.
    pub fn copy(&self) -> Arc<Self> {
        Arc::new(Self(Mutex::new(self.lock().clone())))
    }
    /// Answers remembered (tests).
    pub fn count(&self) -> u64 {
        self.lock().len() as u64
    }

    pub fn clear(&self) {
        let mut m = self.lock();
        m.values_mut()
            .for_each(|v| *v = std::hint::black_box([0; 32]));
        m.clear();
    }

    /// The memo sealed to `unlocked`'s vault for this device's disk, for the
    /// device key whose public key (X9.63) is `device_public`. Only an
    /// unlocked session of the same vault opens it: it holds every site's
    /// slot secret, which is no more than that session can read anyway.
    pub fn seal(&self, unlocked: &UnlockedVault, device_public: Vec<u8>) -> Vec<u8> {
        let m = self.lock();
        let mut plain = Vec::with_capacity(4 + device_public.len() + m.len() * 97);
        plain.extend_from_slice(&(device_public.len() as u32).to_be_bytes());
        plain.extend_from_slice(&device_public);
        for (point, z) in m.iter() {
            if point.len() == 65 {
                plain.extend_from_slice(point);
                plain.extend_from_slice(z);
            }
        }
        let sealed = unlocked.0.seal_local(MEMO_LABEL, &plain, &mut OsRng);
        plain.iter_mut().for_each(|b| *b = std::hint::black_box(0));
        sealed
    }

    /// What `seal` wrote, if `unlocked` is its vault and `device_public` its
    /// device key. Anything else (another vault, a new device key, a damaged
    /// file) gives an empty memo: the next rebuild then asks the key for
    /// every site, as without a memo.
    #[uniffi::constructor]
    pub fn open(unlocked: &UnlockedVault, device_public: Vec<u8>, sealed: Vec<u8>) -> Arc<Self> {
        let memo = Self::default();
        let Ok(mut plain) = unlocked.0.open_local(MEMO_LABEL, &sealed) else {
            return Arc::new(memo);
        };
        let read = |plain: &[u8]| -> Option<HashMap<Vec<u8>, [u8; 32]>> {
            let n = u32::from_be_bytes(plain.get(..4)?.try_into().ok()?) as usize;
            let rest = plain.get(4..)?;
            if rest.get(..n)? != device_public.as_slice() || !(rest.len() - n).is_multiple_of(97) {
                return None;
            }
            Some(
                rest[n..]
                    .chunks(97)
                    .map(|c| (c[..65].to_vec(), c[65..].try_into().expect("32 bytes")))
                    .collect(),
            )
        };
        if let Some(m) = read(&plain) {
            *memo.lock() = m;
        }
        plain.iter_mut().for_each(|b| *b = std::hint::black_box(0));
        Arc::new(memo)
    }
}

/// `seal_local` label of a sealed `QuickKeyMemo`.
const MEMO_LABEL: &[u8] = b"quick-key-memo";

impl QuickKeyMemo {
    fn lock(&self) -> std::sync::MutexGuard<'_, HashMap<Vec<u8>, [u8; 32]>> {
        self.0.lock().unwrap_or_else(|p| p.into_inner())
    }
}

impl Drop for QuickKeyMemo {
    fn drop(&mut self) {
        self.clear();
    }
}

/// The key through a memo; `used` collects the points asked for, so the
/// memo can be trimmed to the sites the store still holds.
struct Memoized<'a>(
    &'a dyn DeviceKeyProvider,
    &'a QuickKeyMemo,
    Mutex<std::collections::HashSet<Vec<u8>>>,
);

impl DeviceKey for Memoized<'_> {
    fn ecdh(&self, peer: &PublicKey) -> vulti_core::Result<[u8; 32]> {
        let point = x963(peer);
        self.2
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(point.clone());
        if let Some(z) = self.1.lock().get(&point) {
            return Ok(*z);
        }
        let z = Adapter(self.0).ecdh(peer)?;
        self.1.lock().insert(point, z);
        Ok(z)
    }
}

/// This device's quick store. Never synced: it only works with this
/// device's hardware key. Persist `to_bytes()` after every change.
#[derive(uniffi::Object)]
pub struct QuickStore(Mutex<vulti_core::quick::QuickStore>);

impl QuickStore {
    fn lock(&self) -> std::sync::MutexGuard<'_, vulti_core::quick::QuickStore> {
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

#[uniffi::export]
impl QuickStore {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self(Mutex::default()))
    }

    #[uniffi::constructor]
    pub fn from_bytes(bytes: Vec<u8>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(Mutex::new(from_blob(&bytes)?))))
    }

    /// Build a fresh store from `UnlockedVault.reconcile` output: every live
    /// entry marked `quick`. Run after each full unlock and replace the old
    /// store with the result. Costs one key operation per site, so have the
    /// key cover the whole rebuild with a single approval (on Apple, one
    /// authenticated `LAContext`), and go back to one approval per lookup
    /// afterwards.
    #[uniffi::constructor]
    pub fn rebuild(
        key: Arc<dyn DeviceKeyProvider>,
        entries: Vec<Entry>,
        decoys: u32,
    ) -> Result<Arc<Self>> {
        let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
        let store = vulti_core::quick::QuickStore::rebuild(
            &Adapter(key.as_ref()),
            &entries,
            decoys as usize,
            &mut OsRng,
        )?;
        Ok(Arc::new(Self(Mutex::new(store))))
    }

    /// `rebuild`, asking `key` only for the sites `memo` has no answer for
    /// yet: after the first rebuild of a session, a save costs a key
    /// operation only for a new site. The store is the same as `rebuild`'s.
    #[uniffi::constructor]
    pub fn rebuild_with(
        key: Arc<dyn DeviceKeyProvider>,
        memo: Arc<QuickKeyMemo>,
        entries: Vec<Entry>,
        decoys: u32,
    ) -> Result<Arc<Self>> {
        Self::rebuild_ranked(key, memo, entries, Vec::new(), decoys)
    }

    /// `rebuild_with`, each login whose entry id is in `recent` (this
    /// device's Recent) marked, so a locked Get lists it first with its mark.
    #[uniffi::constructor]
    pub fn rebuild_ranked(
        key: Arc<dyn DeviceKeyProvider>,
        memo: Arc<QuickKeyMemo>,
        entries: Vec<Entry>,
        recent: Vec<String>,
        decoys: u32,
    ) -> Result<Arc<Self>> {
        let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
        let memoized = Memoized(key.as_ref(), &memo, Mutex::default());
        let store = vulti_core::quick::QuickStore::rebuild_ranked(
            &memoized,
            &entries,
            &recent,
            decoys as usize,
            &mut OsRng,
        )?;
        // Forget deleted sites: the memo holds only what the store does.
        let used = memoized.2.into_inner().unwrap_or_else(|p| p.into_inner());
        memo.lock().retain(|point, _| used.contains(point));
        Ok(Arc::new(Self(Mutex::new(store))))
    }

    pub fn to_bytes(&self) -> Result<Vec<u8>> {
        to_blob(&*self.lock())
    }

    /// Number of slots, decoys included.
    pub fn count(&self) -> u64 {
        self.lock().len() as u64
    }

    /// Logins for exactly this host; empty if there are none. One approval.
    /// Logins only: a passkey on its own is left out, and no passkey is
    /// returned here (use `passkeys`), so password fill never sees one.
    pub fn get(&self, key: Arc<dyn DeviceKeyProvider>, host: String) -> Result<Vec<Credential>> {
        // Clone so the store isn't locked while the user is looking at a
        // biometric prompt.
        let snapshot = self.lock().clone();
        let found = snapshot
            .get(&Adapter(key.as_ref()), &host)?
            .unwrap_or_default();
        Ok(found
            .into_iter()
            .filter(|c| !c.password.is_empty() || c.totp.is_some())
            .map(|c| Credential {
                username: c.username,
                password: c.password,
                totp: c.totp.map(Into::into),
                notes: c.notes,
                passkey: None,
                recent: c.recent,
                home: c.home,
            })
            .collect())
    }

    /// The passkeys for a sign-in to exactly `rp_id`; with a non-empty
    /// `allow` (the site's allow list), only those credential ids. One
    /// approval. Then answer with `passkey_assert`.
    pub fn passkeys(
        &self,
        key: Arc<dyn DeviceKeyProvider>,
        rp_id: String,
        allow: Vec<Vec<u8>>,
    ) -> Result<Vec<Passkey>> {
        let snapshot = self.lock().clone();
        Ok(snapshot
            .passkeys(&Adapter(key.as_ref()), &rp_id, &allow)?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    /// For what a person types on the locked home screen: a host
    /// (`github.com`) behaves like `get`; a bare name (`github`) returns every
    /// login whose site has that name. One approval. Browsers and autofill
    /// must use `get`.
    pub fn find(&self, key: Arc<dyn DeviceKeyProvider>, query: String) -> Result<Vec<FoundLogin>> {
        let snapshot = self.lock().clone();
        let found = snapshot.find(&Adapter(key.as_ref()), &query)?;
        Ok(found.into_iter().map(found_out).collect())
    }

    /// The locked home screen's Get: `find`, plus files whose label is the
    /// typed name (`Tax return`), as names only. One approval. Not for
    /// autofill.
    pub fn find_with_files(
        &self,
        key: Arc<dyn DeviceKeyProvider>,
        query: String,
    ) -> Result<Vec<FoundLogin>> {
        let snapshot = self.lock().clone();
        let found = snapshot.find_with_files(&Adapter(key.as_ref()), &query)?;
        Ok(found.into_iter().map(found_out).collect())
    }

    /// Replace all logins for this host; an empty list removes it. One approval.
    pub fn put(
        &self,
        key: Arc<dyn DeviceKeyProvider>,
        host: String,
        credentials: Vec<Credential>,
    ) -> Result<()> {
        Ok(self.lock().put(
            &Adapter(key.as_ref()),
            &host,
            &credentials.into_iter().map(cred_in).collect::<Vec<_>>(),
            &mut OsRng,
        )?)
    }

    /// Add a login, or update the password if the username exists. Two key
    /// operations (host slot and name slot) under one approval.
    pub fn upsert(
        &self,
        key: Arc<dyn DeviceKeyProvider>,
        host: String,
        credential: Credential,
    ) -> Result<()> {
        Ok(self.lock().upsert(
            &Adapter(key.as_ref()),
            &host,
            cred_in(credential),
            &mut OsRng,
        )?)
    }

    /// A locked Edit: the login saved as `was_username` becomes
    /// `credential` (username, password, notes and code). Two key
    /// operations under one approval, like `upsert`.
    pub fn upsert_edit(
        &self,
        key: Arc<dyn DeviceKeyProvider>,
        host: String,
        was_username: String,
        credential: Credential,
    ) -> Result<()> {
        Ok(self.lock().upsert_edit(
            &Adapter(key.as_ref()),
            &host,
            &was_username,
            cred_in(credential),
            &mut OsRng,
        )?)
    }

    /// Add random slots to hide how many sites are stored.
    pub fn add_decoys(&self, count: u32) {
        self.lock().add_decoys(count as usize, &mut OsRng)
    }
}

// ------------------------------------------------------------------ pairing

/// Implemented by the app on top of a hardware signing key (Secure Enclave
/// `P256.Signing`, or an Android Keystore EC key). Unlike the quick-tier key
/// it should NOT require biometrics per use: approval is asked by the app
/// before it answers a session, not by the key.
///
/// The post-quantum half (ML-DSA-65, docs/PQ-HYBRID.md 4) is a software key:
/// the app keeps its 32-byte seed (`new_pq_identity_seed`) wrapped beside
/// the hardware key, with the same access policy, and hands it over here.
#[uniffi::export(with_foreign)]
pub trait IdentityKeyProvider: Send + Sync {
    /// X9.63 uncompressed public key, 65 bytes.
    fn public_key(&self) -> Result<Vec<u8>>;
    /// ECDSA P-256 over SHA-256 of `message`, DER-encoded.
    fn sign(&self, message: Vec<u8>) -> Result<Vec<u8>>;
    /// The ML-DSA seed, 32 bytes. An error when the device has none: it
    /// cannot pair or link without it.
    fn pq_seed(&self) -> Result<Vec<u8>>;
}

/// A device identity as pins, rosters and `peer_identity` carry it: the
/// P-256 key (X9.63, 65 bytes), then the ML-DSA-65 key (1952 bytes).
fn identity_bytes(pin: &pairing::Pin) -> Vec<u8> {
    let mut out = x963(&pin.ec);
    out.extend_from_slice(&pin.pq.0);
    out
}

fn parse_identity(bytes: &[u8]) -> Result<pairing::Pin> {
    let bad = || VultiError::Malformed {
        reason: "bad identity key".into(),
    };
    if bytes.len() != 65 + vulti_core::pq_identity::PUBLIC_LEN {
        return Err(bad());
    }
    let (ec, pq) = bytes.split_at(65);
    Ok(pairing::Pin {
        ec: PublicKey::from_sec1_bytes(ec).map_err(|_| bad())?,
        pq: vulti_core::pq_identity::PqPublic::from_bytes(pq).map_err(|_| bad())?,
    })
}

/// A fresh ML-DSA seed for this device's identity, made once and kept
/// wrapped by the app (`IdentityKeyProvider::pq_seed`).
#[uniffi::export]
pub fn new_pq_identity_seed() -> Vec<u8> {
    vulti_core::pq_identity::PqIdentity::generate(&mut OsRng)
        .seed()
        .to_vec()
}

/// This device's own identity as its peers pin it (see `identity_bytes`).
#[uniffi::export]
pub fn own_identity(identity: Arc<dyn IdentityKeyProvider>) -> Result<Vec<u8>> {
    Ok(identity_bytes(&pairing::Pin::from_identity(
        &IdentityAdapter(identity.as_ref()),
    )?))
}

struct IdentityAdapter<'a>(&'a dyn IdentityKeyProvider);

impl IdentityKey for IdentityAdapter<'_> {
    fn public_key(&self) -> vulti_core::Result<PublicKey> {
        let bytes = self
            .0
            .public_key()
            .map_err(|e| vulti_core::Error::DeviceKey(e.to_string()))?;
        PublicKey::from_sec1_bytes(&bytes).map_err(|_| vulti_core::Error::BadPoint)
    }
    fn sign(&self, message: &[u8]) -> vulti_core::Result<Vec<u8>> {
        self.0
            .sign(message.to_vec())
            .map_err(|e| vulti_core::Error::DeviceKey(e.to_string()))
    }
    fn pq(&self) -> vulti_core::Result<vulti_core::pq_identity::PqIdentity> {
        let seed = self
            .0
            .pq_seed()
            .map_err(|e| vulti_core::Error::DeviceKey(e.to_string()))?;
        vulti_core::pq_identity::PqIdentity::from_slice(&seed)
    }
}

/// Pinned identities (`identity_bytes`): 2017 bytes each.
fn parse_keys(keys: Option<Vec<Vec<u8>>>) -> Result<Option<Vec<pairing::Pin>>> {
    keys.map(|list| list.iter().map(|k| parse_identity(k)).collect())
        .transpose()
}

fn consumed() -> VultiError {
    VultiError::Other {
        reason: "this handshake step was already used".into(),
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SessionPurpose {
    /// First contact: exchange and pin identity keys, run vault setup.
    Pair,
    /// Full unlock of the vault.
    Unlock,
    /// Replace a lost device.
    Reshare,
    /// Hand shared logins to someone else's device, or refresh them.
    Share,
    /// Automatic sync on the local network (no QR). The host sends the QR
    /// text in a plain `offer` frame; both sides always pin.
    Sync,
    /// Add a co-signer (SPEC.md 6.35): the scanning device gets a key
    /// share and never the vault.
    Cosign,
}

impl From<SessionPurpose> for pairing::Purpose {
    fn from(p: SessionPurpose) -> Self {
        match p {
            SessionPurpose::Pair => Self::Pair,
            SessionPurpose::Unlock => Self::Unlock,
            SessionPurpose::Reshare => Self::Reshare,
            SessionPurpose::Share => Self::Share,
            SessionPurpose::Sync => Self::Sync,
            SessionPurpose::Cosign => Self::Cosign,
        }
    }
}

impl From<pairing::Purpose> for SessionPurpose {
    fn from(p: pairing::Purpose) -> Self {
        match p {
            pairing::Purpose::Pair => Self::Pair,
            pairing::Purpose::Unlock => Self::Unlock,
            pairing::Purpose::Reshare => Self::Reshare,
            pairing::Purpose::Share => Self::Share,
            pairing::Purpose::Sync => Self::Sync,
            pairing::Purpose::Cosign => Self::Cosign,
        }
    }
}

/// What a scanned QR says, for the approval screen ("Mac wants to unlock").
#[derive(Clone, Debug, uniffi::Record)]
pub struct OfferInfo {
    pub purpose: SessionPurpose,
    /// P-256 identity key (X9.63, 65 bytes) of the device showing the QR.
    /// Its ML-DSA key comes in the handshake: pin `peer_identity()`, not
    /// this.
    pub identity: Vec<u8>,
    pub session_id: Vec<u8>,
}

/// Inspect a scanned QR before deciding to answer it.
#[uniffi::export]
pub fn read_offer(qr: String) -> Result<OfferInfo> {
    let offer = pairing::Offer::from_qr(&qr)?;
    Ok(OfferInfo {
        purpose: offer.purpose.into(),
        identity: x963(&offer.identity),
        session_id: offer.session_id.to_vec(),
    })
}

/// The device that shows the QR.
#[derive(uniffi::Object)]
pub struct SessionInitiator {
    identity: Arc<dyn IdentityKeyProvider>,
    qr: String,
    inner: Mutex<Option<pairing::Initiator>>,
}

/// Result of [`SessionInitiator::finish`].
#[derive(uniffi::Record)]
pub struct InitiatorResult {
    /// Send this to the other device to complete its side.
    pub finish_message: Vec<u8>,
    pub session: Arc<SecureSession>,
}

#[uniffi::export]
impl SessionInitiator {
    #[uniffi::constructor]
    pub fn new(
        purpose: SessionPurpose,
        identity: Arc<dyn IdentityKeyProvider>,
    ) -> Result<Arc<Self>> {
        let inner = pairing::Initiator::new(
            purpose.into(),
            &IdentityAdapter(identity.as_ref()),
            &mut OsRng,
        )?;
        Ok(Arc::new(Self {
            identity,
            qr: inner.offer().to_qr(),
            inner: Mutex::new(Some(inner)),
        }))
    }

    /// Text to render as a QR code. Show it once and discard it.
    pub fn qr(&self) -> String {
        self.qr.clone()
    }

    /// Process the other device's response. `allowed_peers` is the pinned
    /// identity keys of this vault's other devices; pass `nil`/`null` ONLY
    /// during first pairing, and then confirm `confirmation_code()` with the
    /// user before pinning the peer.
    pub fn finish(
        &self,
        response: Vec<u8>,
        allowed_peers: Option<Vec<Vec<u8>>>,
    ) -> Result<InitiatorResult> {
        let allowed = parse_keys(allowed_peers)?;
        let inner = self
            .inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .take()
            .ok_or_else(consumed)?;
        let (finish_message, session) = inner.finish(
            &IdentityAdapter(self.identity.as_ref()),
            &response,
            allowed.as_deref(),
            &mut OsRng,
        )?;
        Ok(InitiatorResult {
            finish_message,
            session: SecureSession::wrap(session),
        })
    }
}

/// The device that scanned the QR.
#[derive(uniffi::Object)]
pub struct SessionResponder {
    response: Vec<u8>,
    inner: Mutex<Option<pairing::Responder>>,
}

#[uniffi::export]
impl SessionResponder {
    /// Answer a scanned QR. Same `allowed_peers` rule as
    /// `SessionInitiator.finish`. Get the user's approval first.
    #[uniffi::constructor]
    pub fn new(
        qr: String,
        identity: Arc<dyn IdentityKeyProvider>,
        allowed_peers: Option<Vec<Vec<u8>>>,
    ) -> Result<Arc<Self>> {
        let offer = pairing::Offer::from_qr(&qr)?;
        let allowed = parse_keys(allowed_peers)?;
        let (response, inner) = pairing::Responder::respond(
            &offer,
            &IdentityAdapter(identity.as_ref()),
            allowed.as_deref(),
            &mut OsRng,
        )?;
        Ok(Arc::new(Self {
            response,
            inner: Mutex::new(Some(inner)),
        }))
    }

    /// Send this to the device showing the QR.
    pub fn response(&self) -> Vec<u8> {
        self.response.clone()
    }

    /// Verify the initiator's finish message and open the session.
    pub fn complete(&self, finish_message: Vec<u8>) -> Result<Arc<SecureSession>> {
        let inner = self
            .inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .take()
            .ok_or_else(consumed)?;
        Ok(SecureSession::wrap(inner.complete(&finish_message)?))
    }
}

/// An encrypted, mutually authenticated session with one other device.
/// Messages must be delivered in order.
#[derive(uniffi::Object)]
pub struct SecureSession {
    purpose: SessionPurpose,
    peer: Vec<u8>,
    code: String,
    inner: Mutex<pairing::Session>,
}

impl SecureSession {
    fn wrap(session: pairing::Session) -> Arc<Self> {
        Arc::new(Self {
            purpose: session.purpose.into(),
            peer: identity_bytes(&pairing::Pin::of(&session)),
            code: session.code.clone(),
            inner: Mutex::new(session),
        })
    }
}

#[uniffi::export]
impl SecureSession {
    pub fn purpose(&self) -> SessionPurpose {
        self.purpose
    }

    /// The other device's identity (65 bytes of P-256, then its 1952-byte
    /// ML-DSA key). Pin it after first pairing.
    pub fn peer_identity(&self) -> Vec<u8> {
        self.peer.clone()
    }

    /// Six digits, identical on both devices. During first pairing show it
    /// on both screens and have the user confirm they match.
    pub fn confirmation_code(&self) -> String {
        self.code.clone()
    }

    pub fn seal(&self, plaintext: Vec<u8>) -> Result<Vec<u8>> {
        Ok(self
            .inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .seal(&plaintext)?)
    }

    pub fn open(&self, ciphertext: Vec<u8>) -> Result<Vec<u8>> {
        Ok(self
            .inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .open(&ciphertext)?)
    }
}

/// Eight digits covering every device identity and the vault key. Show on
/// all three devices at the end of setup and after a reshare; the user
/// checks that they match.
#[uniffi::export]
pub fn roster_fingerprint(
    devices: HashMap<u8, Vec<u8>>,
    vault_public_key: Vec<u8>,
) -> Result<String> {
    let devices = devices
        .into_iter()
        .map(|(id, key)| Ok((id, parse_identity(&key)?)))
        .collect::<Result<BTreeMap<_, _>>>()?;
    // P-384, X9.63 uncompressed (97 bytes).
    if vault_public_key.len() != 97 {
        return Err(VultiError::Malformed {
            reason: "bad vault key".into(),
        });
    }
    let vault =
        p384::PublicKey::from_sec1_bytes(&vault_public_key).map_err(|_| VultiError::Malformed {
            reason: "bad vault key".into(),
        })?;
    Ok(pairing::Roster { devices }.fingerprint(&vault))
}

// ---------------------------------------------------------------------------
// Blind vault slots: several vaults on one device, none of them listed.

/// The handle to one vault's storage on this device, found by the vault's
/// name. The device keeps no list of vaults and no names: each vault's state
/// (key share, roster, vault, log) is one blob stored under `tag()`, and
/// both the tag and the blob's key come from this device's hardware key and
/// the name. Deriving a slot is one key operation, so one user approval.
///
/// Keep the object only while that vault is being set up or is unlocked (it
/// is how the log is saved again), and drop it on lock.
#[derive(uniffi::Object)]
pub struct VaultSlot(vulti_core::vaults::VaultSlot);

#[uniffi::export]
impl VaultSlot {
    /// `name` is what the user typed; it is normalised here.
    #[uniffi::constructor]
    pub fn derive(key: Arc<dyn DeviceKeyProvider>, name: String) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(vulti_core::vaults::VaultSlot::derive(
            &Adapter(key.as_ref()),
            &name,
        )?)))
    }

    /// The slot of this device's decoy vault: what opens when the typed
    /// name has no vault here. Not reachable by any name. One key operation.
    #[uniffi::constructor]
    pub fn decoy(key: Arc<dyn DeviceKeyProvider>) -> Result<Arc<Self>> {
        Ok(Arc::new(Self(vulti_core::vaults::VaultSlot::derive_decoy(
            &Adapter(key.as_ref()),
        )?)))
    }

    /// The storage key for the blob: 64 lowercase hex characters (usable as
    /// a file name). If nothing is stored under it, there is no vault with
    /// this name on this device.
    pub fn tag(&self) -> String {
        self.0.tag().to_owned()
    }

    /// Encrypt this vault's state for storage under `tag()`.
    pub fn seal(&self, plaintext: Vec<u8>) -> Result<Vec<u8>> {
        Ok(self.0.seal(&plaintext, &mut OsRng)?)
    }

    /// Decrypt what `seal` produced.
    pub fn open(&self, blob: Vec<u8>) -> Result<Vec<u8>> {
        Ok(self.0.open(&blob)?)
    }
}

/// A slot that belongs to no vault. Store `blob` under `tag` like a real one.
#[derive(uniffi::Record)]
pub struct DecoySlot {
    pub tag: String,
    pub blob: Vec<u8>,
}

/// Random filler that cannot be told from a real slot. Write some when the
/// storage is first created, and one whenever a real slot is deleted, so the
/// number of slots does not give the number of vaults.
#[uniffi::export]
pub fn decoy_vault_slot() -> DecoySlot {
    let (tag, blob) = vulti_core::vaults::decoy(&mut OsRng);
    DecoySlot { tag, blob }
}

/// A typed vault name as it is hashed and shown: trimmed, lowercase, single
/// spaces, at most 64 characters. Fails for an empty or unusable name.
#[uniffi::export]
pub fn normalize_vault_name(name: String) -> Result<String> {
    Ok(vulti_core::vaults::normalize_vault_name(&name)?)
}

/// The name offered when a vault is created ("main").
#[uniffi::export]
pub fn default_vault_name() -> String {
    vulti_core::vaults::DEFAULT_NAME.to_owned()
}

/// What to show as a QR: `SessionInitiator.qr()` plus the vault's name.
#[uniffi::export]
pub fn qr_with_vault(qr: String, vault_name: String) -> Result<String> {
    Ok(vulti_core::vaults::qr_with_vault(&qr, &vault_name)?)
}

/// A scanned QR, split into the part for `read_offer` / `SessionResponder`
/// and the vault it is for.
#[derive(Clone, Debug, uniffi::Record)]
pub struct ScannedQr {
    pub qr: String,
    pub vault_name: String,
    /// The host's tailcat address when the QR carries one
    /// (`qr_with_tailcat`), else empty.
    #[uniffi(default = "")]
    pub tailcat: String,
}

#[uniffi::export]
pub fn split_qr(text: String) -> Result<ScannedQr> {
    let (qr, vault_name, route) = vulti_core::vaults::split_qr_route(&text)?;
    Ok(ScannedQr {
        qr,
        vault_name,
        tailcat: route.unwrap_or_default(),
    })
}

/// The text to draw in a QR: a Vulti code (`VULTI1:`) under
/// `https://vulti.org/c#`, so the phone's Camera app opens Vulti with it;
/// any other text as it is. Scanning takes either form.
#[uniffi::export]
pub fn qr_link(text: String) -> String {
    vulti_core::pairing::qr_link(&text)
}

/// The Vulti code in a `https://vulti.org/c#…` link (from the Camera app
/// or a scanned QR), or nil when `url` is not one.
#[uniffi::export]
pub fn code_from_link(url: String) -> Option<String> {
    let code = vulti_core::pairing::unlink_qr(&url);
    (code.len() != url.trim().len() && code.starts_with("VULTI1:")).then(|| code.to_owned())
}

/// `qr_with_vault`, with the host's tailcat address added: for a QR that a
/// device which does not know the host yet scans (setup, Add vault, Add
/// device). `tailcat` is at most 600 bytes and not empty.
#[uniffi::export]
pub fn qr_with_tailcat(qr: String, vault_name: String, tailcat: String) -> Result<String> {
    Ok(vulti_core::vaults::qr_with_route(
        &qr,
        &vault_name,
        &tailcat,
    )?)
}

// ---------------------------------------------------------------------------
// Export: encrypted backups and the plain CSV (docs/SPEC.md 6.17).

/// One blob of a backup file, in the order they follow the header.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct BackupBlob {
    pub id: String,
    pub size: u64,
}

impl From<BackupBlob> for vulti_core::backup::BackupBlob {
    fn from(b: BackupBlob) -> Self {
        Self {
            id: b.id,
            size: b.size,
        }
    }
}

impl From<vulti_core::backup::BackupBlob> for BackupBlob {
    fn from(b: vulti_core::backup::BackupBlob) -> Self {
        Self {
            id: b.id,
            size: b.size,
        }
    }
}

/// Restore on a new device (docs/SPEC.md 6.27): a one-device vault from a
/// backup's head (preamble and head, as for `open_backup`) and its code and key,
/// in either order. The keys become shares 4 and 5; with them the entry
/// key opens and the vault's public material is rebuilt. Then open the
/// head with `unlocked.open_backup(vault, head)`, and reshare locally from
/// `[4, 5]` to `[1, 4, 5]` (`ReshareSession` for each key,
/// `new_keys_finalize` for 1, 4 and 5). Errors (`Other`): "these keys
/// weren't made together" (different epochs), "this backup is from another
/// vault, or it was changed" (the keys don't open it), "this backup is from
/// a version of Vulti this one can't read", "this file is not a Vulti
/// backup".
#[derive(uniffi::Record)]
pub struct RestoredPair {
    /// The QR code's share (4) and the picture key's (5), whichever was which.
    pub key: Arc<KeyShare>,
    pub spare: Arc<KeyShare>,
    pub vault: Arc<Vault>,
    pub unlocked: Arc<UnlockedVault>,
}

#[uniffi::export]
pub fn restore_unlock(head: Vec<u8>, a: &EmergencyKey, b: &EmergencyKey) -> Result<RestoredPair> {
    let public = vulti_core::backup::backup_public(&head)?;
    // A hidden picture opens share 5, which the code carries sealed.
    let spare;
    let (a, b) = match (&a.0, &b.0) {
        (Opened::Share(x), Opened::Share(y)) => (x, y),
        (Opened::Share(code), Opened::Hidden(k)) | (Opened::Hidden(k), Opened::Share(code)) => {
            spare = k.spare_from(code)?;
            (code, &spare)
        }
        (Opened::Hidden(_), Opened::Hidden(_)) => return Err(vulti_core::Error::NotAPair.into()),
    };
    let (key, spare) = vulti_core::emergency::restore_pair(a, b, &public.p3)?;
    let (vault, unlocked) =
        vault::VaultPublic::restore(&key, &spare, &public.wrapped_m, &mut OsRng)?;
    Ok(RestoredPair {
        key: KeyShare::of(key),
        spare: KeyShare::of(spare),
        vault: Arc::new(Vault(vault)),
        unlocked: Arc::new(UnlockedVault::new(unlocked)),
    })
}

/// An opened backup header (`UnlockedVault.open_backup`).
#[derive(uniffi::Record)]
pub struct OpenedBackup {
    /// When it was made, Unix seconds.
    pub created_at: u64,
    /// False when files were left out when it was made.
    pub with_files: bool,
    /// The blobs that follow the header in the file, in order: read each
    /// (`size` bytes), check `file_blob_id`, keep the ones the vault wants.
    pub blobs: Vec<BackupBlob>,
    /// The vault log the backup holds. Merge it like a peer's log:
    /// `log.apply(vault, backup.delta_for(log.summary()))`, then reconcile.
    pub log: Arc<VaultLog>,
}

/// How many bytes a backup starts with before its header.
#[uniffi::export]
pub fn backup_preamble_length() -> u64 {
    vulti_core::backup::PREAMBLE_LEN as u64
}

/// The length of the sealed header that follows the preamble (the first
/// `backup_preamble_length()` bytes of the file). Throws for a file that
/// is not a Vulti backup, or one from a newer version.
#[uniffi::export]
pub fn backup_header_length(preamble: Vec<u8>) -> Result<u64> {
    Ok(vulti_core::backup::header_len(&preamble)? as u64)
}

/// The logins of `entries` (from `reconcile`) as a CSV other password
/// managers import: Title, URL, Username, Password, Notes, OTPAuth. Files,
/// typed items and deleted entries are left out. Plain text: every password is
/// readable in it.
#[uniffi::export]
pub fn logins_csv(entries: Vec<Entry>) -> String {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    vulti_core::csv::logins_csv(&entries)
}

#[uniffi::export]
impl UnlockedVault {
    /// The start of a backup file of `vault` and `log`: write it, then each
    /// blob of `blobs` unchanged and in that order. `blobs` are the blobs
    /// this device holds of `VaultContents.blobs`, or none with
    /// `with_files = false`. `now` is Unix seconds.
    ///
    /// `share` is this device's share: the file carries the vault's public
    /// part (its threshold key and wrapped vault secret), for a
    /// restore on a new device with a code and a key (`restore_unlock`).
    #[allow(clippy::too_many_arguments)]
    pub fn backup_header(
        &self,
        vault: &Vault,
        share: &KeyShare,
        log: &VaultLog,
        blobs: Vec<BackupBlob>,
        with_files: bool,
        now: u64,
    ) -> Result<Vec<u8>> {
        let blobs: Vec<vulti_core::backup::BackupBlob> =
            blobs.into_iter().map(Into::into).collect();
        let log = log.lock().clone();
        Ok(self.0.backup_header(
            &vault.0,
            share.group(),
            &log,
            &blobs,
            with_files,
            now,
            &mut OsRng,
        )?)
    }

    /// Open the start of a backup file: its preamble and header, exactly
    /// `backup_preamble_length() + backup_header_length(..)` bytes. Throws
    /// unless an unlocked session of this same vault wrote it and nothing in
    /// it was changed (a backup of another vault is refused).
    pub fn open_backup(&self, vault: &Vault, head: Vec<u8>) -> Result<OpenedBackup> {
        let b = self.0.open_backup(&vault.0, &head)?;
        Ok(OpenedBackup {
            created_at: b.created_at,
            with_files: b.with_files,
            blobs: b.blobs.into_iter().map(Into::into).collect(),
            log: Arc::new(VaultLog(Mutex::new(b.log))),
        })
    }
}

#[cfg(test)]
mod recent_record_tests {
    use super::*;

    fn uses(e: &Entry) -> Vec<(String, u64)> {
        serde_json::from_str(&e.notes).unwrap()
    }

    #[test]
    fn a_record_keeps_each_entry_once_at_its_newest_use() {
        let u = |id: &str, t| RecentUse {
            id: id.into(),
            used_at: t,
        };
        let e = recent_entry(2, vec![u("a", 5), u("b", 9), u("a", 7)], 10).unwrap();
        assert_eq!(e.id, "vulti-recent-2");
        assert_eq!(uses(&e), vec![("b".into(), 9), ("a".into(), 7)]);
    }

    #[test]
    fn a_record_keeps_the_newest_500_uses() {
        let all = (0..600)
            .map(|i| RecentUse {
                id: format!("e{i}"),
                used_at: i,
            })
            .collect();
        let kept = uses(&recent_entry(1, all, 1000).unwrap());
        assert_eq!(kept.len(), USES_KEPT);
        assert_eq!(kept.first().unwrap().1, 599);
        assert_eq!(kept.last().unwrap().1, 100);
    }
}

#[cfg(test)]
mod share_status_tests {
    use super::*;

    fn member(id: &str) -> SharedMember {
        SharedMember {
            own: false,
            own_all: false,
            own_ids: vec![],
            own_kinds: vec![],
            agent: false,
            ask: false,
            open_ids: vec![],
            grants: vec![],
            id: id.into(),
            name: "M".into(),
            kind: "phone".into(),
            key: vec![],
            identity: vec![],
            uid: 0,
            added_at: 1,
            last_seen: 0,
            synced: String::new(),
            sent: String::new(),
            sent_seq: 0,
            synced_version: 0,
        }
    }

    fn status(device: u8, members: Vec<MemberStatus>) -> ShareStatus {
        ShareStatus {
            device,
            members,
            created_at: 1,
            updated_at: 2,
        }
    }

    fn seen(member: &str, last_seen: u64, synced: &str) -> MemberStatus {
        MemberStatus {
            member: member.into(),
            last_seen,
            synced: synced.into(),
            sent: String::new(),
            sent_seq: 0,
            synced_version: 0,
        }
    }

    #[test]
    fn each_devices_status_merges_newest_first() {
        let all = vec![
            status(2, vec![seen("m", 10, "old")]),
            status(3, vec![seen("m", 20, "new"), seen("x", 5, "x")]),
        ];
        let mut m = member("m");
        merge_status(&mut m, &all);
        assert_eq!((m.last_seen, m.synced.as_str()), (20, "new"));
        // In any order.
        let mut m2 = member("m");
        merge_status(&mut m2, &all.iter().rev().cloned().collect::<Vec<_>>());
        assert_eq!(m, m2);
        // The sharing record's own values (an older app) count too.
        let mut legacy = SharedMember {
            own: false,
            own_all: false,
            own_ids: vec![],
            own_kinds: vec![],
            last_seen: 30,
            synced: "legacy".into(),
            ..member("m")
        };
        merge_status(&mut legacy, &all);
        assert_eq!((legacy.last_seen, legacy.synced.as_str()), (30, "legacy"));
        // A member no device has seen keeps nothing.
        let mut none = member("n");
        merge_status(&mut none, &all);
        assert_eq!(none, member("n"));
    }

    #[test]
    fn between_equal_times_the_record_written_last_wins() {
        let older = ShareStatus {
            updated_at: 5,
            ..status(2, vec![seen("m", 10, "zzz")])
        };
        let newer = ShareStatus {
            updated_at: 9,
            ..status(3, vec![seen("m", 10, "aaa")])
        };
        let mut m = member("m");
        merge_status(&mut m, &[older, newer]);
        assert_eq!(m.synced, "aaa");
    }

    #[test]
    fn synced_comes_from_the_newest_content_not_the_last_contact() {
        // Device 3 saw the member last, but sent older content the member kept away.
        let newest = MemberStatus {
            synced_version: 9,
            ..seen("m", 10, "new")
        };
        let stale = MemberStatus {
            synced_version: 7,
            ..seen("m", 20, "old")
        };
        let mut m = member("m");
        merge_status(&mut m, &[status(2, vec![newest]), status(3, vec![stale])]);
        assert_eq!(
            (m.last_seen, m.synced.as_str(), m.synced_version),
            (20, "new", 9)
        );
    }

    #[test]
    fn a_devices_record_beats_the_sharing_records_copy_on_a_tie() {
        // The sharing record still says "old" at the same time a device recorded "new".
        let mut m = SharedMember {
            own: false,
            own_all: false,
            own_ids: vec![],
            own_kinds: vec![],
            last_seen: 10,
            synced: "zzz-old".into(),
            ..member("m")
        };
        merge_status(
            &mut m,
            &[ShareStatus {
                updated_at: 1,
                ..status(2, vec![seen("m", 10, "aaa-new")])
            }],
        );
        assert_eq!(m.synced, "aaa-new");
    }

    #[test]
    fn sent_comes_from_the_highest_seq() {
        let a = MemberStatus {
            sent: "a".into(),
            sent_seq: 5,
            ..seen("m", 0, "")
        };
        let b = MemberStatus {
            sent: "b".into(),
            sent_seq: 9,
            ..seen("m", 0, "")
        };
        let mut m = member("m");
        merge_status(&mut m, &[status(1, vec![b]), status(2, vec![a])]);
        assert_eq!((m.sent.as_str(), m.sent_seq), ("b", 9));
    }

    #[test]
    fn a_status_record_round_trips_and_is_not_an_entry_id_of_the_apps() {
        let e = share_status_entry(status(3, vec![seen("m", 7, "d")])).unwrap();
        assert_eq!(e.id, "vulti-share-status-3");
        assert_eq!(status_device(&e.id), Some(3));
        assert_eq!(status_device("vulti-shared"), None);
        let note: StatusNote = serde_json::from_str(&e.notes).unwrap();
        assert_eq!(note.members, vec![seen("m", 7, "d")]);
        assert_eq!((e.created_at, e.updated_at), (1, 2));
    }
}

#[cfg(test)]
mod pending_password_tests {
    use super::*;

    fn save(password: &str, saved_at: u64) -> PendingSave {
        PendingSave {
            record: "r".into(),
            host: "bank.com".into(),
            username: "alice".into(),
            password: password.into(),
            notes: String::new(),
            edit_of: None,
            second_factor: None,
            keeps_password: false,
            changes: Vec::new(),
            note_line: String::new(),
            saved_at,
            retire: false,
            matches: vec!["a".into()],
            item: None,
            agent_change: false,
        }
    }

    #[test]
    fn says_new_only_for_a_password_the_login_never_had() {
        let mut current: Entry = vault::Entry {
            id: "a".into(),
            host: "bank.com".into(),
            username: "alice".into(),
            password: "three".into(),
            created_at: 1,
            updated_at: 300,
            ..Default::default()
        }
        .into();
        current.password_history = vec![
            PastPassword {
                password: "two".into(),
                replaced_at: 200,
            },
            PastPassword {
                password: "one".into(),
                replaced_at: 100,
            },
        ];
        assert_eq!(
            pending_password(save("three", 250), current.clone()),
            PendingPassword::Same
        );
        assert_eq!(
            pending_password(save("one", 400), current.clone()),
            PendingPassword::Earlier { until: 100 }
        );
        assert_eq!(
            pending_password(save("four", 150), current.clone()),
            PendingPassword::Older { changed: 200 }
        );
        assert_eq!(
            pending_password(save("four", 250), current.clone()),
            PendingPassword::New
        );
        current.password_history.clear();
        assert_eq!(
            pending_password(save("four", 0), current),
            PendingPassword::New
        );
    }
}
#[cfg(test)]
mod big_vault_tests;
#[cfg(test)]
mod shared_tests;
#[cfg(test)]
mod ssh_tests;
#[cfg(test)]
mod v3_tests;

#[cfg(test)]
mod decoy_note_tests {
    use super::*;

    fn note(e: &Entry) -> DecoyNote {
        serde_json::from_str(&e.notes).unwrap()
    }

    fn state(retired: bool) -> DecoyState {
        DecoyState {
            vault: vec![1, 2],
            ids: vec!["a".into()],
            retired,
            shown: vec!["a".into(), "r".into()],
            created_at: 1,
            updated_at: 2,
        }
    }

    #[test]
    fn use_retired_logins_as_decoy_is_on_by_default_kept_in_the_record_and_shown_is_not() {
        let on = decoy_entry(state(true)).unwrap();
        assert!(note(&on).retired);
        assert_eq!(note(&on).ids, vec!["a".to_string()]);
        assert!(!on.notes.contains("\"r\""));
        // On is the default: written as before the setting existed.
        assert!(!on.notes.contains("retired"));
        // Off is written out, and reads back as off.
        let off = decoy_entry(state(false)).unwrap();
        assert!(off.notes.contains("\"retired\":false") && !note(&off).retired);
        // A record from before the setting reads as on.
        let old: DecoyNote = serde_json::from_str(r#"{"vault":"0102","ids":["a"]}"#).unwrap();
        assert!(old.retired);
    }
}
