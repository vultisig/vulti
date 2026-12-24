//! Device packages: what an unlocked device of a vault sends a locked device
//! of the same vault during automatic sync, so the locked device can rebuild
//! its quick store without being unlocked.
//!
//! The sealing is the same as for share packages ([`crate::share`]): sealed
//! to the receiving device's hardware key-agreement key, opened with one
//! hardware-key operation (one user approval). It uses its own label, so a
//! share package never opens as a device package, nor the reverse.
//!
//! A device package carries only what [`crate::quick::QuickStore::rebuild`]
//! reads ([`quick_view`]): nothing that the locked device's quick store
//! would not hold after its own unlock.

use crate::blob::FileRef;
use crate::error::Result;
use crate::quick::{in_quick, quick_code, DeviceKey};
use crate::seal;
use crate::vault::Entry;
use p256::PublicKey;
use rand_core::CryptoRng;

const DEVICE_PACKAGE_AAD: &[u8] = b"vulti/device-package/v1";

/// Seal `plaintext` to a device key of the same vault.
pub fn seal_to_own_device(
    recipient: &PublicKey,
    plaintext: &[u8],
    rng: &mut impl CryptoRng,
) -> Result<Vec<u8>> {
    seal::seal(recipient, plaintext, DEVICE_PACKAGE_AAD, rng)
}

/// Open what [`seal_to_own_device`] sealed to this device's key. One
/// hardware-key operation (one user approval). `own_public` is that key's
/// public half.
pub fn open_on_own_device(
    device: &dyn DeviceKey,
    own_public: &PublicKey,
    sealed: &[u8],
) -> Result<Vec<u8>> {
    crate::share::open_with_key(device, own_public, sealed, DEVICE_PACKAGE_AAD)
}

/// The entries a device package carries, cut down to what
/// [`crate::quick::QuickStore::rebuild`] reads, so that rebuilding from the
/// result gives the same store as rebuilding from `entries`:
///
/// * a live entry marked `quick`: `host`, `username`, `password`, `totp`,
///   `notes` and `passkey`;
/// * a live file entry: the file's `label` and `name` only (no blob id, no
///   key, no size or type);
/// * a live card with a number: its title, holder, number and expiry, and as `totp` the
///   receiving device's piece of its CVV (never the PIN; SPEC.md 6.24);
///
/// and nothing else: no id, no dates, no deleted entries, no entries that
/// are not in the quick tier. An entry that is both keeps both parts.
pub fn quick_view(entries: &[Entry]) -> Vec<Entry> {
    entries
        .iter()
        .filter(|e| {
            e.is_live()
                && ((e.quick && in_quick(e))
                    || e.file.is_some()
                    || card_of(e).is_some()
                    || e.item.as_ref().and_then(crate::quick::quick_item).is_some())
        })
        .map(|e| {
            let file = e.file.as_ref().map(|f| FileRef {
                label: f.label.clone(),
                name: f.name.clone(),
                folder: f.folder.clone(),
                ..FileRef::default()
            });
            // An ID, Wi-Fi network, secure note or SSH key: its kept fields
            // only (never an SSH private key or passphrase), and a note's text.
            if let Some(it) = e.item.as_ref().filter(|i| i.kind != crate::item::CARD) {
                if let Some(q) = crate::quick::quick_item(it) {
                    return Entry {
                        notes: if it.kind == crate::item::NOTE {
                            e.notes.clone()
                        } else {
                            String::new()
                        },
                        item: Some(crate::item::Item {
                            kind: q.kind,
                            title: it.title.clone(),
                            fields: q.fields,
                            folder: String::new(),
                        }),
                        file,
                        ..Entry::default()
                    };
                }
            }
            if let Some(item) = card_of(e) {
                let mut fields = std::collections::BTreeMap::new();
                for k in ["issuer", "network", "cardholder", "number", "expiry"] {
                    if let Some(v) = item.fields.get(k) {
                        fields.insert(k.to_owned(), v.clone());
                    }
                }
                return Entry {
                    item: Some(crate::item::Item {
                        kind: crate::item::CARD.to_owned(),
                        title: item.title.clone(),
                        fields,
                        folder: String::new(),
                    }),
                    totp: e.totp.clone().filter(|t| t.fixed && t.piece != 0),
                    file,
                    ..Entry::default()
                };
            }
            let login = e.quick && in_quick(e);
            if login {
                Entry {
                    host: e.host.clone(),
                    username: e.username.clone(),
                    password: e.password.clone(),
                    notes: e.notes.clone(),
                    quick: true,
                    // The receiving device's piece, never a whole code
                    // unless kept on one device alone (SPEC.md 6.23).
                    totp: quick_code(e.totp.as_ref()),
                    passkey: e.passkey.clone(),
                    file,
                    // Its alternate sites, so the device's store finds it on them.
                    alt_hosts: crate::vault::clean_alt_hosts(&e.host, &e.alt_hosts),
                    ..Entry::default()
                }
            } else {
                Entry {
                    file,
                    ..Entry::default()
                }
            }
        })
        .collect()
}

/// How many live entries changed after `seen` (unix seconds) other than
/// `mine`: what a locked device has not seen yet, counted for it by an
/// unlocked one ("2 changes from your other devices", SPEC.md 6.26).
/// `seen` is when the locked device last saved its vault; `mine` the entry
/// ids its own locked saves will have (`accepted_entry_id`), which are
/// changes it made, not news. New and edited entries count, logins, files
/// and items alike; a deletion or a retirement does not (it leaves no live
/// entry).
pub fn changed_since(entries: &[Entry], seen: u64, mine: &[String]) -> u32 {
    let mine: std::collections::HashSet<&str> = mine.iter().map(String::as_str).collect();
    let n = entries
        .iter()
        .filter(|e| e.is_live() && e.updated_at > seen && !mine.contains(e.id.as_str()))
        .count();
    u32::try_from(n).unwrap_or(u32::MAX)
}

/// The card an entry is, when it has a number: a quick store has no other.
fn card_of(e: &Entry) -> Option<&crate::item::Item> {
    e.item.as_ref().filter(|i| {
        i.kind == crate::item::CARD && i.fields.get("number").is_some_and(|n| !n.trim().is_empty())
    })
}
