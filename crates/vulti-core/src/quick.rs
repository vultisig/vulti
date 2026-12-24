//! Quick tier: blind lookups on a single device.
//!
//! For a site name `n` (`google` for `google.com`) the device computes
//! `z = ECDH(device_key, HashToCurve("name:" + n))` using the platform's
//! device key after approval. From
//! `z` it derives the name slot's lookup tag and key, and, with the host in
//! the HKDF label, each of that name's host slots (`google.com`,
//! `google.de`): one hardware operation per site name, not two per site.
//! Consequences:
//!
//! * the app gates each Get. A name can match several domains and an
//!   item search can match several items of a kind;
//! * without an approval the store is random tags and ciphertext, so nobody
//!   holding the file can test "is bank.com in here?" offline;
//! * the store is bound to one device's key and is never synced.
//!
//! Remaining leakage: the number of slots, to the next multiple of 16 when
//! the app asks for decoys, and one or two more for a login saved since. Blob
//! sizes are padded to 256-byte buckets; every decoy has one bucket, so a slot
//! of more is no decoy.

use crate::blob::FileRef;
use crate::error::{Error, Result};
use crate::group::pk;
use crate::passkey::Passkey;
use crate::totp::Totp;
use crate::vault::{Credential, Entry};
use chacha20poly1305::aead::{Aead, KeyInit};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use hkdf::Hkdf;
use p256::elliptic_curve::point::AffineCoordinates;
use p256::elliptic_curve::{Field, PrimeField};
use p256::hash2curve::GroupDigest;
use p256::{NistP256, PublicKey, Scalar};
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::BTreeMap;
use std::mem::take;
use zeroize::{Zeroize, Zeroizing};

/// Login-like entries for quick lookup. The store indexes cards, other
/// typed items and file labels separately.
pub(crate) fn in_quick(e: &Entry) -> bool {
    e.item.is_none()
        && (!e.password.is_empty() || quick_code(e.totp.as_ref()).is_some() || e.passkey.is_some())
}

/// An entry a share package opened to (`open_share_package` marks them all
/// `quick`) that is not a login: a shared card, ID, Wi-Fi network, note, SSH
/// key or file. In a vault such an entry is never `quick`, so a vault's own
/// store, and a device package (which carries no file key and no id), never
/// get what this lets through: an entry's id, and a file's key.
fn from_share(e: &Entry) -> bool {
    e.quick && !in_quick(e)
}

/// The code a quick store may hold: a device's piece, or a whole code the
/// user keeps on one device alone. Never a whole code otherwise, so a quick
/// store that was not given pieces has no codes rather than whole ones
/// (SPEC.md 6.23).
pub(crate) fn quick_code(t: Option<&Totp>) -> Option<Totp> {
    t.filter(|t| t.piece != 0 || t.alone).cloned()
}

/// Take out a code a quick store may not hold ([`quick_code`]).
fn keep_quick_code(t: &mut Option<Totp>) {
    if quick_code(t.as_ref()).is_none() {
        if let Some(mut whole) = t.take() {
            whole.secret.zeroize();
        }
    }
}

/// Put `cred`'s password and code in the place of these, which are wiped.
fn set_secret(password: &mut String, totp: &mut Option<Totp>, cred: &Credential) {
    password.zeroize();
    *password = cred.password.clone();
    if let Some(old) = totp {
        old.secret.zeroize();
    }
    *totp = cred.totp.clone();
}

/// Logins of a slot, wiped when dropped.
#[derive(Default)]
struct Creds(Vec<Credential>);

fn wipe(c: &mut Credential) {
    c.username.zeroize();
    c.password.zeroize();
    c.notes.zeroize();
    if let Some(t) = &mut c.totp {
        t.secret.zeroize();
    }
    // A passkey wipes its own key.
}

impl Drop for Creds {
    fn drop(&mut self) {
        self.0.iter_mut().for_each(wipe);
    }
}

/// What goes into a name slot (read on the home screen) and what `find` and
/// fill return: something with a password or a code. A passkey alone is
/// only for sign-in ([`QuickStore::passkeys`]).
fn in_name_slot(c: &Credential) -> bool {
    !c.password.is_empty() || c.totp.is_some()
}

const H2C_DST: &[u8] = b"vulti/quick/v1/P256_XMD:SHA-256_SSWU_RO_";
const BUCKET: usize = 256;
const NONCE_LEN: usize = 24;
/// A store built with decoys has a multiple of this many slots.
const SLOT_STEP: usize = 16;

/// Platform P-256 key for ECDH. Implementations use hardware where
/// available (see docs/SPEC.md 5.1 for software fallbacks).
///
/// Require fresh approval for each lookup. The app enforces this rule
/// because the platform may authorize multiple operations at once, as
/// needed for a rebuild. Return the raw 32-byte x-coordinate of the
/// shared point.
pub trait DeviceKey {
    fn ecdh(&self, peer: &PublicKey) -> Result<[u8; 32]>;
}

/// In-memory device key. For tests and development only: it has no user
/// presence check and no hardware protection.
pub struct SoftwareDeviceKey(Scalar);

impl Drop for SoftwareDeviceKey {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

impl SoftwareDeviceKey {
    pub fn generate(rng: &mut impl CryptoRng) -> Self {
        Self(Scalar::random(rng))
    }
    pub fn from_bytes(bytes: [u8; 32]) -> Result<Self> {
        Option::<Scalar>::from(Scalar::from_repr(bytes.into()))
            .filter(|s| !bool::from(s.is_zero()))
            .map(Self)
            .ok_or(Error::Malformed)
    }
    pub fn to_bytes(&self) -> [u8; 32] {
        self.0.to_repr().into()
    }
    /// The public half: what others seal to (see [`crate::share`]).
    pub fn public_key(&self) -> Result<PublicKey> {
        pk(p256::ProjectivePoint::GENERATOR * self.0)
    }
}

impl DeviceKey for SoftwareDeviceKey {
    fn ecdh(&self, peer: &PublicKey) -> Result<[u8; 32]> {
        let shared = pk(peer.to_projective() * self.0)?;
        Ok(shared.as_affine().x().into())
    }
}

/// Reduce a host name to the string that is hashed. A blind lookup cannot
/// fuzzy-match, so every platform must normalise identically: lowercase,
/// without the one trailing dot of a full name (`bank.com..` is no host),
/// then the registrable domain per the Public Suffix List
/// (`login.bank.co.uk` → `bank.co.uk`). Hosts with no registrable domain
/// (`localhost`, IP addresses) are kept whole, and so is a customer's name
/// under a domain of [`SHARED_HOSTING`]. Internationalised names must
/// already be in punycode, which is what browsers report.
///
/// A name of several labels whose last one is a number is an IPv4 address,
/// read as browsers read it (`10.0.0.01`, `127.1` and `0x7f.0.0.1` are
/// `10.0.0.1` and `127.0.0.1`). When it is none (`256.1.1.1`, `nas.01`) no
/// browser opens it: it is kept whole, so it is never another host's site.
/// A number alone (`163`) stays as it is: it is a name a person types, and
/// a browser reports such a host as four numbers.
pub fn normalize_host(host: &str) -> Result<String> {
    let h = host.trim();
    let h = h.strip_suffix('.').unwrap_or(h).to_ascii_lowercase();
    // IP literals have no registrable domain and must never go through the
    // suffix list, or 10.0.1.10 and 192.168.1.10 would share a slot.
    let bare = h
        .strip_prefix('[')
        .and_then(|s| s.strip_suffix(']'))
        .unwrap_or(&h);
    if let Ok(ip) = bare.parse::<std::net::IpAddr>() {
        return Ok(ip.to_string());
    }
    let valid = !h.is_empty()
        && h.len() <= 253
        && h.split('.').all(|label| {
            !label.is_empty()
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        });
    if !valid {
        return Err(Error::BadHost);
    }
    if h.contains('.') && ends_in_number(&h) {
        return Ok(ipv4(&h).map_or(h, |ip| ip.to_string()));
    }
    let Some(site) = psl::domain_str(&h) else {
        return Ok(h);
    };
    // The list knows no deeper suffix here, so a customer's name is whole.
    let whole = SHARED_HOSTING.contains(&site) && h.strip_suffix(site) != Some("www.");
    Ok(if whole { h } else { site.to_owned() })
}

/// Domains that give each customer a name of their own (`acme.okta.com`) and
/// that the Public Suffix List (`psl` 2.1.265) does not have, or has only
/// some deeper names of (`amazonaws.com`, `windows.net`). Every host under
/// one is a site of its own, whole: some have two owners' names more than one
/// label deep (`acme.eu.auth0.com`). The domain itself, with or without
/// `www.`, is one site too: people sign in there.
///
/// Every device must have the same table, like the list: it decides where a
/// login is kept. Take a domain out once the list has it (a test says so).
pub const SHARED_HOSTING: &[&str] = &[
    "amazonaws.com",
    "atlassian.net",
    "auth0.com",
    "glitch.me",
    "okta.com",
    "sharepoint.com",
    "squarespace.com",
    "tumblr.com",
    "weebly.com",
    "windows.net",
    "wordpress.com",
    "zendesk.com",
];

/// The site of `host` as versions released before [`SHARED_HOSTING`] read it
/// (`acme.okta.com` was `okta.com`). Never for finding a login: only to know
/// which login a locked Edit from such a version is for, since it can name
/// its login's site this way. `None` for what they took for no host.
pub fn released_site(host: &str) -> Option<String> {
    let h = host.trim().trim_end_matches('.').to_ascii_lowercase();
    let bare = h.strip_prefix('[').and_then(|s| s.strip_suffix(']'));
    if let Ok(ip) = bare.unwrap_or(&h).parse::<std::net::IpAddr>() {
        return Some(ip.to_string());
    }
    let label =
        |l: &str| !l.is_empty() && l.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    (h.len() <= 253 && h.split('.').all(label))
        .then(|| psl::domain_str(&h).map_or_else(|| h.clone(), str::to_owned))
}

/// Whether browsers take `host` (lowercase, no trailing dot) for an IPv4
/// address or for nothing at all: the WHATWG URL standard's "ends in a
/// number" check.
pub(crate) fn ends_in_number(host: &str) -> bool {
    let last = host.rsplit('.').next().unwrap_or(host);
    !last.is_empty() && (last.bytes().all(|b| b.is_ascii_digit()) || ipv4_number(last).is_some())
}

/// The WHATWG IPv4 parser: one to four numbers, the last of them filling
/// the bytes that are left.
fn ipv4(host: &str) -> Option<std::net::Ipv4Addr> {
    let numbers: Vec<u64> = host.split('.').map(ipv4_number).collect::<Option<_>>()?;
    let (last, front) = numbers.split_last()?;
    if front.len() > 3 || front.iter().any(|n| *n > 255) || *last >= 1 << (32 - 8 * front.len()) {
        return None;
    }
    let ip = front
        .iter()
        .enumerate()
        .fold(*last, |ip, (i, n)| ip | n << (24 - 8 * i));
    u32::try_from(ip).ok().map(Into::into)
}

/// One number of an IPv4 address: hex after `0x` (`0x` alone is 0), octal
/// after `0`, otherwise decimal. One too large for 64 bits is too large.
fn ipv4_number(s: &str) -> Option<u64> {
    let (digits, radix) = match (s.strip_prefix("0x"), s.strip_prefix('0')) {
        (Some(hex), _) => (hex, 16),
        (None, Some(octal)) if !octal.is_empty() => (octal, 8),
        _ if s.is_empty() => return None,
        _ => (s, 10),
    };
    digits.chars().try_fold(0u64, |n, c| {
        let d = c.to_digit(radix)?;
        Some(n.saturating_mul(radix.into()).saturating_add(d.into()))
    })
}

/// What a rebuild writes, before any key operation: logins by site, and
/// name slots (logins by site name, files by label). Wiped when dropped.
type Slots = (BTreeMap<String, Creds>, BTreeMap<String, Vec<NamedCred>>);

fn group(entries: &[Entry], recent: &[String]) -> Slots {
    let mut by_host: BTreeMap<String, Creds> = BTreeMap::new();
    // A standalone code or passkey has an empty password, so keep
    // entries that have either even without one.
    for e in entries
        .iter()
        .filter(|e| e.quick && e.is_live() && in_quick(e))
    {
        // A passkey's slot is its rpId's site, whatever the entry's host.
        let site = e
            .passkey
            .as_ref()
            .map_or(e.host.as_str(), |p| p.rp_id.as_str());
        if let Ok(host) = normalize_host(site) {
            by_host.entry(host).or_default().0.push(Credential {
                username: e.username.clone(),
                password: e.password.clone(),
                totp: quick_code(e.totp.as_ref()),
                notes: e.notes.clone(),
                passkey: e.passkey.clone(),
                recent: recent.contains(&e.id),
                home: String::new(),
            });
        }
    }
    // Alternate sites: the login again in each one's slot, marked with the
    // site it is saved for. Never its passkey, which is for its rpId only.
    for e in entries
        .iter()
        .filter(|e| e.quick && e.is_live() && in_quick(e) && !e.alt_hosts.is_empty())
    {
        let Ok(home) = normalize_host(&e.host) else {
            continue;
        };
        let c = Creds(vec![Credential {
            username: e.username.clone(),
            password: e.password.clone(),
            totp: quick_code(e.totp.as_ref()),
            notes: e.notes.clone(),
            passkey: None,
            recent: recent.contains(&e.id),
            home: home.clone(),
        }]);
        if !in_name_slot(&c.0[0]) {
            continue;
        }
        for alt in crate::vault::clean_alt_hosts(&e.host, &e.alt_hosts) {
            by_host.entry(alt).or_default().0.push(c.0[0].clone());
        }
    }
    let mut by_name: BTreeMap<String, Vec<NamedCred>> = BTreeMap::new();
    for (host, creds) in &by_host {
        if let Some(name) = site_name(host) {
            // An alternate site's name finds the login too, under the site
            // it is saved for; not where that site has the same name
            // (`google.de` beside `google.com`), which lists it already.
            by_name.entry(name.clone()).or_default().extend(
                creds
                    .0
                    .iter()
                    .filter(|c| in_name_slot(c))
                    .filter(|c| c.home.is_empty() || site_name(&c.home).as_ref() != Some(&name))
                    .map(|c| {
                        NamedCred::login(
                            if c.home.is_empty() {
                                host.clone()
                            } else {
                                c.home.clone()
                            },
                            c,
                        )
                    }),
            );
        }
    }
    // Files by label, names only, so Get can say "Unlock to open". A file
    // shared with this device (`from_share`) keeps its whole reference, key
    // included: the member opens it with that.
    for e in entries.iter().filter(|e| e.is_live()) {
        let Some(f) = &e.file else { continue };
        let key = name_key(&f.label);
        if key.is_empty() || key.contains('.') {
            continue;
        }
        let shared = from_share(e) && !f.key.is_empty();
        by_name.entry(key).or_default().push(NamedCred {
            host: f.label.trim().to_owned(),
            username: String::new(),
            password: String::new(),
            totp: None,
            file: Some(f.name.clone()),
            notes: String::new(),
            recent: false,
            card: None,
            item: None,
            id: if shared { e.id.clone() } else { String::new() },
            file_ref: shared.then(|| FileRef {
                folder: String::new(),
                ..f.clone()
            }),
        });
    }
    // Cards by title, and every card under "card": the number, holder and
    // expiry, and the CVV only as this device's piece (from `code_pieces`).
    for e in entries.iter().filter(|e| e.is_live()) {
        let Some(item) = e.item.as_ref().filter(|i| i.kind == crate::item::CARD) else {
            continue;
        };
        let field = |k: &str| {
            item.fields
                .get(k)
                .map(|v| v.trim().to_owned())
                .unwrap_or_default()
        };
        let card = QuickCard {
            holder: field("cardholder"),
            number: field("number"),
            expiry: field("expiry"),
        };
        if card.number.is_empty() {
            continue;
        }
        // "ANZ Visa •• 4242" when the user gave it no name.
        let title = item.display_title();
        let cvv = e.totp.as_ref().filter(|t| t.fixed && t.piece != 0).cloned();
        let named = NamedCred {
            host: title.clone(),
            username: card.holder.clone(),
            password: String::new(),
            totp: cvv,
            file: None,
            notes: String::new(),
            recent: recent.contains(&e.id),
            card: Some(card),
            item: None,
            id: if from_share(e) {
                e.id.clone()
            } else {
                String::new()
            },
            file_ref: None,
        };
        let mut keys = vec![name_key(&title), "card".to_owned()];
        keys.extend(title_words(&title));
        keys.sort();
        keys.dedup();
        for key in keys {
            if key.is_empty() || key.contains('.') {
                continue;
            }
            by_name.entry(key).or_default().push(named.clone());
        }
    }
    // IDs, Wi-Fi networks, secure notes and SSH keys by title, and by their
    // kind's word ("id", "wifi", "note", "ssh"); an ID also by its kind of
    // document ("passport").
    for e in entries.iter().filter(|e| e.is_live()) {
        let Some(it) = e.item.as_ref() else { continue };
        let Some(q) = quick_item(it) else { continue };
        let title = it.display_title();
        let mut keys = vec![name_key(&title), item_kind_word(&it.kind).to_owned()];
        keys.extend(title_words(&title));
        if let Some(doc) = q.fields.get("document") {
            keys.push(name_key(doc));
        }
        keys.sort();
        keys.dedup();
        let named = NamedCred {
            host: title.clone(),
            username: String::new(),
            password: String::new(),
            totp: None,
            file: None,
            notes: if it.kind == crate::item::NOTE {
                e.notes.clone()
            } else {
                String::new()
            },
            recent: recent.contains(&e.id),
            card: None,
            item: Some(q),
            id: if it.kind == crate::item::NOTE || from_share(e) {
                e.id.clone()
            } else {
                String::new()
            },
            file_ref: None,
        };
        for key in keys {
            if key.is_empty() || key.contains('.') {
                continue;
            }
            by_name.entry(key).or_default().push(named.clone());
        }
    }
    (by_host, by_name)
}

struct Slot {
    tag: String,
    key: [u8; 32],
}

impl Drop for Slot {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

/// The bare site name of a normalised host: `github.com` → `github`,
/// `bank.co.uk` → `bank`, `localhost` → `localhost`. `None` for IP addresses.
/// A person types this instead of the full domain; see [`QuickStore::find`].
pub(crate) fn site_name(normalized: &str) -> Option<String> {
    if normalized.parse::<std::net::IpAddr>().is_ok() {
        return None;
    }
    normalized
        .split('.')
        .next()
        .filter(|l| !l.is_empty())
        .map(str::to_owned)
}

/// The hardware-key operations [`QuickStore::rebuild`] needs for `entries`:
/// one per site name, IP address, and file label that is no site's name.
/// For a progress bar; the platforms' memos count the same answers.
pub fn key_operations(entries: &[Entry]) -> usize {
    let (by_host, by_name) = group(entries, &[]);
    let mut inputs: std::collections::BTreeSet<String> = std::collections::BTreeSet::new();
    for host in by_host.keys() {
        inputs.insert(match site_name(host) {
            Some(name) => format!("name:{name}"),
            None => host.clone(),
        });
    }
    for name in by_name.keys() {
        inputs.insert(format!("name:{name}"));
    }
    inputs.len()
}

/// One login in a name slot, which can hold several sites (`google.com`,
/// `google.de`). A name slot can also hold files with that name: then `host`
/// is the file's label, `file` its file name, and there is no secret. Only
/// the name is kept; the file itself needs a full unlock. The one exception
/// is a file shared with this device (`file_ref`).
#[derive(Clone, Serialize, Deserialize)]
struct NamedCred {
    host: String,
    username: String,
    password: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    totp: Option<Totp>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    file: Option<String>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    notes: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    recent: bool,
    /// A card (`host` is its title): what Get shows of it. Its CVV is
    /// `totp`, this device's piece of it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    card: Option<QuickCard>,
    /// An ID, Wi-Fi network, secure note or SSH key (`host` is its title):
    /// what Get shows of it (`quick_item`). A note's text is `notes`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    item: Option<QuickItem>,
    /// A secure note's entry id, when the entries it was built from have
    /// one (a member's shared notes): a locked Edit names the note by it.
    /// Also the id of any other item or file shared with this device.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    id: String,
    /// A file shared with this device: its whole reference, with the key
    /// (`from_share`). Never set in a vault's own store.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    file_ref: Option<FileRef>,
}

/// What a quick store keeps of an item other than a card (SPEC.md 6.25):
/// an ID's fields, a Wi-Fi network's name, password and security, and an
/// SSH key's public key. Never an SSH private key or its passphrase.
/// `Debug` shows the kind only.
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct QuickItem {
    pub kind: String,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub fields: BTreeMap<String, String>,
}

/// The fields of an item that a quick store and a device package keep;
/// None for a kind they do not keep.
pub(crate) fn quick_item_fields(kind: &str) -> Option<&'static [&'static str]> {
    match kind {
        crate::item::IDENTITY => {
            Some(&["document", "name", "number", "issuer", "issued", "expires"])
        }
        crate::item::WIFI => Some(&["ssid", "password"]),
        crate::item::NOTE => Some(&[]),
        // A key Vulti signs with keeps what says which key it is and who
        // signs (docs/SPEC.md 6.31); neither is secret.
        crate::item::SSH => Some(&["public_key", crate::ssh::KEY_ID, crate::ssh::SIGNER]),
        _ => None,
    }
}

/// An item of a kind Get finds (not a card), with only its kept fields.
pub(crate) fn quick_item(item: &crate::item::Item) -> Option<QuickItem> {
    let keep = quick_item_fields(&item.kind)?;
    let fields = keep
        .iter()
        .filter_map(|k| {
            let v = item.fields.get(*k)?.trim();
            (!v.is_empty()).then(|| ((*k).to_owned(), v.to_owned()))
        })
        .collect();
    Some(QuickItem {
        kind: item.kind.clone(),
        fields,
    })
}

/// What a member is given of a shared item (SPEC.md 6.11): what a quick
/// store keeps of it and no more. A card: holder, number and expiry (as
/// [`QuickCard`]; never its CVV or PIN), under the name its row has, since
/// the bank and network that name an untitled card stay behind. An ID,
/// Wi-Fi network or SSH key: its [`quick_item_fields`] (an SSH key is its
/// public key only). A note: its title (its text is the entry's notes).
/// Never the folder or the photos. `None` for a kind this version does not
/// know.
pub fn shared_item(item: &crate::item::Item) -> Option<crate::item::Item> {
    let (title, fields) = if item.kind == crate::item::CARD {
        let fields = ["cardholder", "number", "expiry"]
            .iter()
            .filter_map(|k| {
                let v = item.fields.get(*k)?.trim();
                (!v.is_empty()).then(|| ((*k).to_owned(), v.to_owned()))
            })
            .collect();
        (item.display_title(), fields)
    } else {
        (item.title.clone(), quick_item(item)?.fields)
    };
    Some(crate::item::Item {
        kind: item.kind.clone(),
        title,
        fields,
        folder: String::new(),
    })
}

/// The words that find an item kind besides its title: "id", "wifi",
/// "note", "ssh".
fn item_kind_word(kind: &str) -> &'static str {
    match kind {
        crate::item::IDENTITY => "id",
        crate::item::WIFI => "wifi",
        crate::item::NOTE => "note",
        _ => "ssh",
    }
}

/// What a quick store keeps of a card (SPEC.md 6.24): never its PIN, and
/// its CVV only as this device's piece (the credential's `totp`).
/// `Debug` shows nothing of it.
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct QuickCard {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub holder: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub number: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub expiry: String,
}

impl core::fmt::Debug for QuickItem {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("QuickItem")
            .field("kind", &self.kind)
            .finish_non_exhaustive()
    }
}

impl core::fmt::Debug for QuickCard {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("QuickCard").finish_non_exhaustive()
    }
}

impl core::fmt::Debug for Found {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("Found")
            .field("file", &self.file.is_some())
            .field("card", &self.card.is_some())
            .field("item", &self.item)
            .finish_non_exhaustive()
    }
}

impl Drop for NamedCred {
    fn drop(&mut self) {
        self.username.zeroize();
        self.password.zeroize();
        self.notes.zeroize();
        if let Some(t) = &mut self.totp {
            t.secret.zeroize();
        }
        if let Some(c) = &mut self.card {
            c.holder.zeroize();
            c.number.zeroize();
            c.expiry.zeroize();
        }
        if let Some(i) = &mut self.item {
            i.fields.values_mut().for_each(Zeroize::zeroize);
        }
        if let Some(f) = &mut self.file_ref {
            f.key.zeroize();
        }
    }
}

impl NamedCred {
    /// A login, not a file, card or other item with that title.
    fn is_login(&self) -> bool {
        self.file.is_none() && self.card.is_none() && self.item.is_none()
    }

    fn login(host: String, c: &Credential) -> Self {
        Self {
            host,
            username: c.username.clone(),
            password: c.password.clone(),
            totp: c.totp.clone(),
            file: None,
            notes: c.notes.clone(),
            recent: c.recent,
            card: None,
            item: None,
            id: String::new(),
            file_ref: None,
        }
    }
}

/// The name-slot key for something a person types without a dot: a site
/// name (`github`, keyed as `find` keys it) or a file's label (`Tax return`,
/// lowercase with runs of spaces as one).
/// Each word of a card's or item's title of several words, so Get finds
/// "Harbour Farm" by "harbour" or "farm" too (beside the whole title).
/// Lowercased, trimmed of punctuation at its ends; a word shorter than two
/// letters, or one with a dot (a site name, kept to its own slot), is left out.
fn title_words(title: &str) -> Vec<String> {
    let words: Vec<String> = title
        .split_whitespace()
        .map(|w| {
            w.trim_matches(|c: char| !c.is_alphanumeric())
                .to_lowercase()
        })
        .filter(|w| w.chars().count() >= 2 && !w.contains('.'))
        .collect();
    if words.len() < 2 {
        return Vec::new();
    }
    words
}

fn name_key(input: &str) -> String {
    let collapsed = input
        .trim()
        .to_lowercase()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if collapsed.contains(' ') {
        return collapsed;
    }
    normalize_host(collapsed.trim_end_matches('.')).unwrap_or(collapsed)
}

/// One login returned by [`QuickStore::find`], with the site it belongs to.
/// From [`QuickStore::find_with_files`] it can also be a file: then `site` is
/// the file's label, `file` its file name, and username and password are
/// empty. `Debug` shows what kind of thing was found, and nothing of it.
#[derive(Clone, PartialEq, Eq)]
pub struct Found {
    pub site: String,
    pub username: String,
    pub password: String,
    pub totp: Option<Totp>,
    pub file: Option<String>,
    /// The login's notes (empty for a file).
    pub notes: String,
    /// In this device's Recent when the store was built.
    pub recent: bool,
    /// A card: `site` is its title, `username` its holder, and `totp` this
    /// device's piece of its CVV.
    pub card: Option<QuickCard>,
    /// An ID, Wi-Fi network, secure note or SSH key: `site` is its title
    /// (a note's text is `notes`).
    pub item: Option<QuickItem>,
    /// A secure note's entry id, when the store has it (a member's shared
    /// notes), and the id of any other item or file shared with this
    /// device; empty otherwise.
    pub id: String,
    /// A file shared with this device (a member's store): its whole
    /// reference, key included, so the member can open the blob. `None` for
    /// a vault's own file, which needs a full unlock.
    pub file_ref: Option<FileRef>,
}

/// A row of a name slot, as what is found.
fn found(mut c: NamedCred) -> Found {
    Found {
        site: take(&mut c.host),
        username: take(&mut c.username),
        password: take(&mut c.password),
        totp: c.totp.take(),
        file: c.file.take(),
        notes: take(&mut c.notes),
        recent: c.recent,
        card: c.card.take(),
        item: c.item.take(),
        id: take(&mut c.id),
        file_ref: c.file_ref.take(),
    }
}

/// The slot for a bare site name. ':' cannot appear in a host name, so a name
/// slot can never be the slot of a host.
fn derive_name(device: &dyn DeviceKey, name: &str) -> Result<Slot> {
    derive_input(device, format!("name:{name}").as_bytes())
}

/// A name's key answer: its name slot and its hosts' slots.
fn name_z(device: &dyn DeviceKey, name: &str) -> Result<Secret> {
    blind_z(
        device,
        format!("name:{name}").as_bytes(),
        H2C_DST,
        Error::BadHost,
    )
}

fn name_slot(z: &Secret) -> Slot {
    let (tag, key) = expand(z, b"vulti/quick/tag/v1", b"vulti/quick/key/v1");
    Slot { tag, key }
}

/// A host slot: from its name's key answer, the (normalised) host in the labels.
fn host_slot(z: &Secret, host: &str) -> Slot {
    let (tag, key) = expand(
        z,
        format!("vulti/quick/host-tag/v2:{host}").as_bytes(),
        format!("vulti/quick/host-key/v2:{host}").as_bytes(),
    );
    Slot { tag, key }
}

/// The store layout: host slots from their name's key answer. Always
/// written; never read (a store from before it was rebuilt long ago).
const V2: u32 = 2;

fn v2() -> u32 {
    V2
}

fn derive_input(device: &dyn DeviceKey, input: &[u8]) -> Result<Slot> {
    let (tag, key) = blind_slot(
        device,
        input,
        H2C_DST,
        b"vulti/quick/tag/v1",
        b"vulti/quick/key/v1",
        Error::BadHost,
    )?;
    Ok(Slot { tag, key })
}

/// `z = ECDH(device, HashToCurve(input))` (one hardware operation), expanded
/// into a lookup tag (hex) and a key under the caller's labels. The quick
/// tier and the vault slots ([`crate::vaults`]) both find things this way.
pub(crate) fn blind_slot(
    device: &dyn DeviceKey,
    input: &[u8],
    dst: &[u8],
    tag_info: &[u8],
    key_info: &[u8],
    bad_input: Error,
) -> Result<(String, [u8; 32])> {
    let z = blind_z(device, input, dst, bad_input)?;
    Ok(expand(&z, tag_info, key_info))
}

/// The key's answer for `input`: one hardware operation.
fn blind_z(device: &dyn DeviceKey, input: &[u8], dst: &[u8], bad_input: Error) -> Result<Secret> {
    let point = NistP256::hash_from_bytes(&[input], &[dst]).map_err(|_| bad_input)?;
    Ok(Secret(device.ecdh(&pk(point)?)?))
}

/// A key answer, wiped when dropped.
struct Secret([u8; 32]);

impl Drop for Secret {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

/// A lookup tag (hex) and a key from a key answer, under the caller's labels.
fn expand(z: &Secret, tag_info: &[u8], key_info: &[u8]) -> (String, [u8; 32]) {
    let hk = Hkdf::<Sha256>::new(None, &z.0);
    let mut tag = [0u8; 32];
    let mut key = [0u8; 32];
    hk.expand(tag_info, &mut tag)
        .expect("32 bytes is a valid HKDF length");
    hk.expand(key_info, &mut key)
        .expect("32 bytes is a valid HKDF length");
    (hex::encode(tag), key)
}

/// `data` as JSON after its length, with zeros to a multiple of [`BUCKET`].
/// Counted first and written once: a buffer that grows leaves its old copy
/// behind.
fn padded<T: Serialize>(data: &[T]) -> Result<Zeroizing<Vec<u8>>> {
    struct Count(usize);
    impl std::io::Write for Count {
        fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
            self.0 += b.len();
            Ok(b.len())
        }
        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }
    let mut count = Count(0);
    serde_json::to_writer(&mut count, data).map_err(|_| Error::Malformed)?;
    let len = u32::try_from(count.0).map_err(|_| Error::Malformed)?;
    let size = (4 + count.0).div_ceil(BUCKET) * BUCKET;
    let mut out = Zeroizing::new(Vec::with_capacity(size));
    out.extend_from_slice(&len.to_be_bytes());
    serde_json::to_writer(&mut *out, data).map_err(|_| Error::Malformed)?;
    out.resize(size, 0);
    Ok(out)
}

fn unpad(data: &[u8]) -> Result<&[u8]> {
    let (len, rest) = data.split_first_chunk::<4>().ok_or(Error::Malformed)?;
    rest.get(..u32::from_be_bytes(*len) as usize)
        .ok_or(Error::Malformed)
}

/// The on-disk quick store for one device. Serialises to JSON of opaque hex.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct QuickStore {
    slots: BTreeMap<String, String>,
    /// How host slots are keyed: 2, from their name's key answer.
    #[serde(default = "v2")]
    v: u32,
}

impl Default for QuickStore {
    fn default() -> Self {
        Self {
            slots: BTreeMap::new(),
            v: V2,
        }
    }
}

impl QuickStore {
    /// A host's slot: one key operation, on its name or, for an IP
    /// address, on the host.
    fn slot_for(&self, device: &dyn DeviceKey, host: &str) -> Result<Slot> {
        let host = normalize_host(host)?;
        match site_name(&host) {
            Some(name) => Ok(host_slot(&name_z(device, &name)?, &host)),
            _ => derive_input(device, host.as_bytes()),
        }
    }

    pub fn len(&self) -> usize {
        self.slots.len()
    }

    pub fn is_empty(&self) -> bool {
        self.slots.is_empty()
    }

    fn read<T: serde::de::DeserializeOwned>(&self, slot: &Slot) -> Result<Option<Vec<T>>> {
        let Some(blob) = self.slots.get(&slot.tag) else {
            return Ok(None);
        };
        let blob = hex::decode(blob).map_err(|_| Error::Malformed)?;
        if blob.len() < NONCE_LEN {
            return Err(Error::Malformed);
        }
        let (nonce, ct) = blob.split_at(NONCE_LEN);
        let plain = Zeroizing::new(
            XChaCha20Poly1305::new((&slot.key).into())
                .decrypt(XNonce::from_slice(nonce), ct)
                .map_err(|_| Error::Decrypt)?,
        );
        serde_json::from_slice(unpad(&plain)?)
            .map(Some)
            .map_err(|_| Error::Malformed)
    }

    fn write<T: Serialize>(
        &mut self,
        slot: &Slot,
        creds: &[T],
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        if creds.is_empty() {
            self.slots.remove(&slot.tag);
            return Ok(());
        }
        let plain = padded(creds)?;
        let mut nonce = [0u8; NONCE_LEN];
        rng.fill_bytes(&mut nonce);
        let ct = XChaCha20Poly1305::new((&slot.key).into())
            .encrypt(XNonce::from_slice(&nonce), plain.as_slice())
            .map_err(|_| Error::Malformed)?;
        let mut blob = nonce.to_vec();
        blob.extend_from_slice(&ct);
        self.slots.insert(slot.tag.clone(), hex::encode(blob));
        Ok(())
    }

    /// Logins for exactly this host, or `None`. One user approval.
    /// A whole code not kept on one device is left out, so a store written
    /// before codes needed two devices gives none until its next rebuild
    /// (SPEC.md 6.23).
    pub fn get(&self, device: &dyn DeviceKey, host: &str) -> Result<Option<Vec<Credential>>> {
        let mut found: Option<Vec<Credential>> = self.read(&self.slot_for(device, host)?)?;
        for c in found.iter_mut().flatten() {
            keep_quick_code(&mut c.totp);
        }
        Ok(found)
    }

    /// What a person types on the locked home screen. With a dot (or an IP
    /// address) it is a host and this is [`QuickStore::get`]. Without one it
    /// is a bare site name: `github` returns every login saved for
    /// `github.com`, `github.io`, and so on. One user approval either way.
    ///
    /// Browsers and autofill must use `get`, never this: a page on a host
    /// called `paypal` must not be handed the logins for `paypal.com`.
    pub fn find(&self, device: &dyn DeviceKey, query: &str) -> Result<Vec<Found>> {
        let q = query.trim().trim_end_matches('.').to_ascii_lowercase();
        if q.contains('.') || q.contains(':') {
            let site = normalize_host(&q)?;
            let mut found = Creds(self.get(device, &q)?.unwrap_or_default());
            return Ok(found
                .0
                .iter_mut()
                .filter(|c| in_name_slot(c))
                .map(|c| Found {
                    site: if c.home.is_empty() {
                        site.clone()
                    } else {
                        c.home.clone()
                    },
                    username: take(&mut c.username),
                    password: take(&mut c.password),
                    totp: c.totp.take(),
                    file: None,
                    notes: take(&mut c.notes),
                    recent: c.recent,
                    card: None,
                    item: None,
                    id: String::new(),
                    file_ref: None,
                })
                .collect());
        }
        let name = normalize_host(&q)?;
        Ok(self
            .read_name(device, &name)?
            .into_iter()
            .filter(|c| c.is_login())
            .map(found)
            .collect())
    }

    /// The locked home screen's Get: [`QuickStore::find`], plus, for a query
    /// without a dot, files whose label is that name (`Tax return`). A file
    /// comes back as its name only; opening it needs a full unlock. One
    /// user approval. Not for autofill.
    pub fn find_with_files(&self, device: &dyn DeviceKey, query: &str) -> Result<Vec<Found>> {
        let q = query.trim().trim_end_matches('.');
        if q.is_empty() {
            return Ok(Vec::new());
        }
        if q.contains('.') || q.contains(':') {
            return self.find(device, q);
        }
        Ok(self
            .read_name(device, &name_key(q))?
            .into_iter()
            .map(found)
            .collect())
    }

    /// [`QuickStore::find_with_files`] on the store `rebuild` would make
    /// from `entries`, without building it: no key operation. For a Get
    /// that has just opened what sync delivered, so it can answer before
    /// the slower rebuild.
    pub fn find_in_entries(entries: &[Entry], query: &str) -> Result<Vec<Found>> {
        Self::find_in_entries_ranked(entries, &[], query)
    }

    /// [`QuickStore::find_in_entries`], the logins in `recent` marked.
    pub fn find_in_entries_ranked(
        entries: &[Entry],
        recent: &[String],
        query: &str,
    ) -> Result<Vec<Found>> {
        let q = query.trim().trim_end_matches('.');
        if q.is_empty() {
            return Ok(Vec::new());
        }
        let (by_host, by_name) = group(entries, recent);
        if q.contains('.') || q.contains(':') {
            let site = normalize_host(&q.to_ascii_lowercase())?;
            return Ok(by_host
                .get(&site)
                .into_iter()
                .flat_map(|c| &c.0)
                .filter(|c| in_name_slot(c))
                .map(|c| Found {
                    site: if c.home.is_empty() {
                        site.clone()
                    } else {
                        c.home.clone()
                    },
                    username: c.username.clone(),
                    password: c.password.clone(),
                    totp: c.totp.clone(),
                    file: None,
                    notes: c.notes.clone(),
                    recent: c.recent,
                    card: None,
                    item: None,
                    id: String::new(),
                    file_ref: None,
                })
                .collect());
        }
        Ok(by_name
            .get(&name_key(q))
            .into_iter()
            .flatten()
            .cloned()
            .map(found)
            .collect())
    }

    fn read_name(&self, device: &dyn DeviceKey, name: &str) -> Result<Vec<NamedCred>> {
        let mut named: Vec<NamedCred> = self.read(&derive_name(device, name)?)?.unwrap_or_default();
        for c in &mut named {
            keep_quick_code(&mut c.totp);
        }
        Ok(named)
    }

    /// Replace all logins for this host (empty list removes it). One approval.
    /// Does not touch the name slot; `upsert` and `rebuild` do.
    pub fn put(
        &mut self,
        device: &dyn DeviceKey,
        host: &str,
        creds: &[Credential],
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        let slot = self.slot_for(device, host)?;
        self.write(&slot, creds, rng)
    }

    /// Add a login for this host, or update the password if the username
    /// already exists (keeping its notes). Two key operations (the host slot
    /// and the name slot; one for an IP address), which the platform covers
    /// with one approval.
    pub fn upsert(
        &mut self,
        device: &dyn DeviceKey,
        host: &str,
        cred: Credential,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        let replacing = cred.username.clone();
        self.save(device, host, &replacing, cred, false, rng)
    }

    /// A locked Edit: the login saved as `was_username` becomes `cred`
    /// (username, password, notes and code), or is added if it is not here.
    /// Two key operations, like `upsert`.
    pub fn upsert_edit(
        &mut self,
        device: &dyn DeviceKey,
        host: &str,
        was_username: &str,
        cred: Credential,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        self.save(device, host, was_username, cred, true, rng)
    }

    fn save(
        &mut self,
        device: &dyn DeviceKey,
        host: &str,
        replacing: &str,
        mut cred: Credential,
        whole: bool,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        // A whole code goes into a quick store only when the user keeps it
        // on one device alone. One saved while locked waits for the next
        // unlock, which puts this device's piece in (SPEC.md 6.23).
        keep_quick_code(&mut cred.totp);
        let cred = Creds(vec![cred]);
        let cred = &cred.0[0];
        // A passkey's slot is its rpId's site, as in a rebuild (`group`).
        let rp_id = cred.passkey.as_ref().map(|p| p.rp_id.clone());
        let host = rp_id.as_deref().unwrap_or(host);
        let slot = self.slot_for(device, host)?;
        let mut creds = Creds(self.read(&slot)?.unwrap_or_default());
        if let Some(pk) = &cred.passkey {
            // A passkey is its own credential: matched by its id, never
            // merged into a login with the same username. Name slots are for
            // what a person reads on the home screen, so a passkey-only
            // credential is not put there.
            match creds
                .0
                .iter_mut()
                .find(|c| c.passkey.as_ref().map(|p| &p.credential_id) == Some(&pk.credential_id))
            {
                Some(existing) => {
                    wipe(existing);
                    *existing = cred.clone();
                }
                None => creds.0.push(cred.clone()),
            }
            self.write(&slot, &creds.0, rng)?;
            if !in_name_slot(cred) {
                return Ok(());
            }
            return self.save_name(device, host, replacing, cred, whole, rng);
        }
        match creds
            .0
            .iter_mut()
            .find(|c| c.username == replacing && c.passkey.is_none())
        {
            Some(existing) if whole => {
                wipe(existing);
                *existing = cred.clone();
            }
            Some(existing) => set_secret(&mut existing.password, &mut existing.totp, cred),
            None => creds.0.push(cred.clone()),
        }
        self.write(&slot, &creds.0, rng)?;
        self.save_name(device, host, replacing, cred, whole, rng)
    }

    fn save_name(
        &mut self,
        device: &dyn DeviceKey,
        host: &str,
        replacing: &str,
        cred: &Credential,
        whole: bool,
        rng: &mut impl CryptoRng,
    ) -> Result<()> {
        let host = normalize_host(host)?;
        let Some(name) = site_name(&host) else {
            return Ok(());
        };
        let slot = derive_name(device, &name)?;
        let mut named: Vec<NamedCred> = self.read(&slot)?.unwrap_or_default();
        match named
            .iter_mut()
            .find(|c| c.is_login() && c.host == host && c.username == replacing)
        {
            Some(existing) => {
                existing.username = if whole {
                    cred.username.clone()
                } else {
                    existing.username.clone()
                };
                set_secret(&mut existing.password, &mut existing.totp, cred);
                if whole {
                    existing.notes.zeroize();
                    existing.notes.clone_from(&cred.notes);
                }
            }
            None => named.push(NamedCred::login(host, cred)),
        }
        self.write(&slot, &named, rng)
    }

    /// Build a fresh store from the unlocked vault: every live entry marked
    /// `quick`, grouped by site. Run after each full unlock. Starting from
    /// empty is what removes sites that were deleted or un-marked, since a
    /// blind store cannot be searched for them.
    ///
    /// Costs one hardware-key operation per site name (its name slot and
    /// every host slot under it), one per IP address and one per file label
    /// that is no site's name: [`key_operations`]. See the note on
    /// `DeviceKey` about how platforms batch the approval for this.
    ///
    /// `decoys` is the least number of random slots to add; more follow, to
    /// a multiple of 16 slots in all, so their number does not say how many
    /// names, words of titles and alternate sites the caller did not count.
    /// 0 adds none.
    pub fn rebuild(
        device: &dyn DeviceKey,
        entries: &[Entry],
        decoys: usize,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        Self::rebuild_ranked(device, entries, &[], decoys, rng)
    }

    /// [`rebuild`](Self::rebuild), each login whose entry id is in
    /// `recent` (this device's Recent) marked, so a locked Get can show it.
    pub fn rebuild_ranked(
        device: &dyn DeviceKey,
        entries: &[Entry],
        recent: &[String],
        decoys: usize,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        let (by_host, by_name) = group(entries, recent);
        let mut store = Self::default();
        // Hosts by name: one key answer each, for the name slot and its hosts.
        let mut hosts_of: BTreeMap<String, Vec<&String>> = BTreeMap::new();
        for host in by_host.keys() {
            match site_name(host) {
                Some(name) => hosts_of.entry(name).or_default().push(host),
                None => {
                    let slot = derive_input(device, host.as_bytes())?;
                    store.write(&slot, &by_host[host].0, rng)?;
                }
            }
        }
        for (name, hosts) in &hosts_of {
            let z = name_z(device, name)?;
            for host in hosts {
                store.write(&host_slot(&z, host), &by_host[*host].0, rng)?;
            }
            if let Some(creds) = by_name.get(name) {
                store.write(&name_slot(&z), creds, rng)?;
            }
        }
        // Names that are only file labels.
        for (name, creds) in by_name.iter().filter(|(n, _)| !hosts_of.contains_key(*n)) {
            store.write(&derive_name(device, name)?, creds, rng)?;
        }
        if decoys > 0 {
            let all = (store.len() + decoys).next_multiple_of(SLOT_STEP);
            store.add_decoys(all - store.len(), rng);
        }
        Ok(store)
    }

    /// The passkeys this device may use for a sign-in to `rp_id`: exactly
    /// that rpId, and only the ids in `allow` if the site sent any. One user
    /// approval, like `get`.
    pub fn passkeys(
        &self,
        device: &dyn DeviceKey,
        rp_id: &str,
        allow: &[Vec<u8>],
    ) -> Result<Vec<Passkey>> {
        let rp_id = crate::passkey::check_rp_id(rp_id)?;
        let creds = Creds(self.get(device, &rp_id)?.unwrap_or_default());
        Ok(crate::passkey::pick(
            creds.0.iter().filter_map(|c| c.passkey.as_ref()),
            &rp_id,
            allow,
        ))
    }

    /// Insert `n` random slots that look like single-bucket entries, to hide
    /// how many real sites are stored.
    pub fn add_decoys(&mut self, n: usize, rng: &mut impl CryptoRng) {
        for _ in 0..n {
            let mut tag = [0u8; 32];
            let mut blob = [0u8; NONCE_LEN + BUCKET + 16];
            rng.fill_bytes(&mut tag);
            rng.fill_bytes(&mut blob);
            self.slots.insert(hex::encode(tag), hex::encode(blob));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rng::OsRng;

    /// A slot whose key is known but whose content is damaged, before it is
    /// sealed and after: an error, never a panic. `VULTI_FUZZ` sets how many.
    #[test]
    fn a_damaged_slot_is_an_error() {
        let cases: u64 = std::env::var("VULTI_FUZZ")
            .ok()
            .and_then(|n| n.parse().ok())
            .unwrap_or(20_000);
        let slot = Slot {
            tag: "00".repeat(32),
            key: [7; 32],
        };
        let cred = |n: usize| Credential {
            username: "u".repeat(n),
            password: "pw".into(),
            ..Credential::default()
        };
        let mut store = QuickStore::default();
        let mut state = 5u64;
        let mut next = move || {
            state = state
                .wrapping_mul(6_364_136_223_846_793_005)
                .wrapping_add(1);
            (state >> 33) as usize
        };
        let mut read = 0;
        for i in 0..cases {
            let creds = vec![cred(next() % 400), cred(3)];
            let mut plain = padded(&creds).unwrap().to_vec();
            assert_eq!(plain.len() % BUCKET, 0);
            for _ in 0..next() % 3 {
                match next() % 4 {
                    0 => plain.truncate(next() % (plain.len() + 1)),
                    1 if plain.len() >= 4 => {
                        let n = [0, u32::MAX, u32::MAX - 3, plain.len() as u32 - 3][next() % 4];
                        plain[..4].copy_from_slice(&n.to_be_bytes());
                    }
                    _ if !plain.is_empty() => {
                        let at = next() % plain.len();
                        plain[at] ^= 1 << (next() % 8);
                    }
                    _ => {}
                }
            }
            let nonce = [i as u8; NONCE_LEN];
            let ct = XChaCha20Poly1305::new((&slot.key).into())
                .encrypt(XNonce::from_slice(&nonce), plain.as_slice())
                .unwrap();
            let blob = hex::encode([nonce.as_slice(), &ct].concat());
            store.slots.insert(slot.tag.clone(), blob.clone());
            read += u64::from(store.read::<Credential>(&slot).is_ok());
            let _ = store.read::<NamedCred>(&slot);

            // After it is sealed, any change is refused.
            let mut bad = blob.into_bytes();
            match next() % 3 {
                0 => bad.truncate(next() % bad.len()),
                1 => bad.push(b'0'),
                _ => {
                    let at = next() % bad.len();
                    bad[at] = if bad[at] == b'0' { b'1' } else { b'0' };
                }
            }
            store
                .slots
                .insert(slot.tag.clone(), String::from_utf8(bad).unwrap());
            assert!(store.read::<Credential>(&slot).is_err());
        }
        assert!(read > cases / 4);
        store.write(&slot, &[cred(1)], &mut OsRng).unwrap();
        assert_eq!(
            store.read::<Credential>(&slot).unwrap(),
            Some(vec![cred(1)])
        );
    }
}
