//! Vulti crypto core.
//!
//! * [`sharing`] — 2-of-3 distributed key generation and resharing.
//! * [`unlock`] — threshold unlock (two devices cooperate, key never assembled).
//! * [`vault`] — full tier: vault key hierarchy and sealed entries.
//! * [`quick`] — quick tier: single-device blind lookups, one site per approval.
//! * [`sync`] — the vault log: add-only sync while locked, merge on unlock.
//! * [`totp`] — time-based one-time codes carried as an entry field.
//! * [`passkey`] — passkeys (WebAuthn) carried as an entry field.
//! * [`pairing`] — device identities, QR handshake, encrypted sessions.
//! * [`blob`] — files: encrypted blobs named by their hash.
//! * [`vaults`] — blind vault slots: several vaults on one device, none listed.
//! * [`share`] — sharing chosen logins with other people's devices.
//! * [`device`] — device packages: a locked device's quick store, from an
//!   unlocked device of the same vault (automatic sync).
//! * [`seal`] — the public-key sealing primitive the tiers build on.
//!
//! This code has NOT been independently audited.

pub mod blob;
pub mod device;
pub mod error;
pub mod genpass;
mod group;
pub mod pairing;
pub mod passkey;
pub mod quick;
pub mod seal;
pub mod share;
pub mod sharing;
pub mod sync;
pub mod totp;
pub mod unlock;
pub mod vault;
pub mod vaults;

pub use error::{Error, Result};
pub use group::DeviceId;
pub use p256::{PublicKey, Scalar};
