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

use crate::error::Result;
use crate::quick::DeviceKey;
use crate::seal;
use crate::vault::Entry;
use p256::PublicKey;
use rand_core::CryptoRngCore;
use zeroize::Zeroize;

const DEVICE_PACKAGE_AAD: &[u8] = b"vulti/device-package/v1";

/// Seal `plaintext` to a device key of the same vault.
pub fn seal_to_own_device(recipient: &PublicKey, plaintext: &[u8], rng: &mut impl CryptoRngCore) -> Result<Vec<u8>> {
    seal::seal(recipient, plaintext, DEVICE_PACKAGE_AAD, rng)
}

/// Open what [`seal_to_own_device`] sealed to this device's key. One
/// hardware-key operation (one user approval). `own_public` is that key's
/// public half.
pub fn open_on_own_device(device: &dyn DeviceKey, own_public: &PublicKey, sealed: &[u8]) -> Result<Vec<u8>> {
    let ephemeral = seal::ephemeral_of(sealed)?;
    let mut x = device.ecdh(&ephemeral)?;
    let opened = seal::open_with_x(&x, own_public, sealed, DEVICE_PACKAGE_AAD);
    x.zeroize();
    opened
}

/// The same test `QuickStore::rebuild` applies to a login (`quick`, and a
/// password, a code or a passkey). Kept in step with `quick.rs`; the
/// `device` tests check that rebuilding from [`quick_view`] gives the same
/// store.
fn in_quick(e: &Entry) -> bool {
    e.quick && e.item.is_none() && (!e.password.is_empty() || e.totp.is_some() || e.passkey.is_some())
}

/// The entries a device package carries, cut down to what
/// [`crate::quick::QuickStore::rebuild`] reads, so that rebuilding from the
/// result gives the same store as rebuilding from `entries`:
///
/// * a live entry marked `quick`: `host`, `username`, `password`, `totp`,
///   `notes` and `passkey`;
/// * a live file entry: the file's `label` and `name` only (no blob id, no
///   key, no size or type);
///
/// and nothing else: no id, no dates, no deleted entries, no entries that
/// are not in the quick tier. An entry that is both keeps both parts.
pub fn quick_view(entries: &[Entry]) -> Vec<Entry> {
    entries
        .iter()
        .filter(|e| !e.deleted && (in_quick(e) || e.file.is_some()))
        .map(|e| {
            let login = in_quick(e);
            Entry {
                id: String::new(),
                host: if login { e.host.clone() } else { String::new() },
                username: if login { e.username.clone() } else { String::new() },
                password: if login { e.password.clone() } else { String::new() },
                notes: if login { e.notes.clone() } else { String::new() },
                quick: login,
                created_at: 0,
                updated_at: 0,
                deleted: false,
                file: e.file.as_ref().map(|f| crate::blob::FileRef {
                    label: f.label.clone(),
                    name: f.name.clone(),
                    mime: String::new(),
                    size: 0,
                    blob: String::new(),
                    key: String::new(),
                }),
                totp: if login { e.totp.clone() } else { None },
                passkey: if login { e.passkey.clone() } else { None },
                edit_of: None,
                password_history: Vec::new(),
                item: None,
                login_url: None,
            }
        })
        .collect()
}
