//! Vulti crypto core.
//!
//! * [`sharing`] — distributed key generation and resharing among members.
//! * [`unlock`] — threshold ECDH combines contributions without assembling `x`.
//! * [`pq_share`] — shares of the separate key `k` dealt by the setup host.
//! * [`vault`] — two matching contributions recover `k` and open the vault
//!   secret `m`. Each fully unlocked session holds `m` and its derived keys.
//! * [`quick`] — device-key-protected lookups that may return several matches.
//! * [`sync`] — the vault log: add-only sync while locked, merge on unlock.
//! * [`totp`] — time-based one-time codes carried as an entry field;
//!   [`code_import`] — codes from authenticator apps' exports.
//! * [`passkey`] — passkeys (WebAuthn) carried as an entry field.
//! * [`pairing`] — device identities, QR handshake, encrypted sessions.
//! * [`item`] — typed items (cards, IDs, Wi-Fi, notes, SSH keys) on an entry.
//! * [`login_page`] — a login's optional login page, cut down to the page itself.
//! * [`activity`] — what happened with the vault, sealed so only an unlocked vault reads it.
//! * [`blob`] — files: encrypted blobs named by their hash.
//! * [`backup`] — encrypted backups of a whole vault; [`csv`] — plain export.
//! * [`password_import`] — logins from another password manager's export.
//! * [`vaults`] — blind vault slots: several vaults on one device, none listed.
//! * [`emergency`] — recovery shares for one-, two- and three-device vaults.
//! * [`share`] — sharing chosen logins with other people's devices.
//! * [`device`] — device packages: a locked device's quick store, from an
//!   unlocked device of the same vault (automatic sync).
//! * [`health`] — password health: reused, weak, old, no code, breached.
//! * [`sites`] — which site an address belongs to.
//! * [`list_model`] — the vault's list: its order, sections, search and folders.
//! * [`get_limit`] — the limit on locked lookups.
//! * [`join_steps`] — the steps of a joining run, and the names sent in it.
//! * [`card_scan`] — what a payment card's front says.
//! * [`roster`] — when a device's pinned identity may change.
//! * [`frost`] — the signing root: SSH keys that two devices sign with
//!   together; [`ssh`] — the SSH formats, and what may be signed.
//! * [`seal`] — the public-key sealing primitive the tiers build on.
//!
//! This code has NOT been independently audited.

pub mod activity;
pub mod backup;
pub mod blob;
pub mod card_scan;
pub mod code_import;
pub mod cosign;
pub mod csv;
pub mod device;
pub mod emergency;
pub mod error;
pub mod frost;
pub mod genpass;
pub mod get_limit;
mod group;
pub mod health;
pub mod idscan;
pub mod item;
pub mod join_steps;
pub mod list_model;
pub mod login_page;
pub mod merge;
pub mod pairing;
pub mod passkey;
pub mod password_import;
mod picture;
pub mod pq_identity;
pub mod pq_share;
pub mod quick;
pub mod rng;
pub mod roster;
pub mod seal;
pub mod seal3;
pub mod share;
pub mod sharing;
pub mod sites;
pub mod ssh;
pub mod sync;
pub mod totp;
pub mod unlock;
pub mod usage;
pub mod vault;
pub mod vault3;
pub mod vaults;

pub use error::{Error, Result};
pub use group::{DeviceId, Ed25519, EdPublic};
pub use p256::{PublicKey, Scalar};
