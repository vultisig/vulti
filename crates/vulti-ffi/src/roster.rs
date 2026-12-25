//! When a device's pinned identity may change, and the check of a device's own
//! (`vulti_core::roster`). Identities are public keys.

use std::collections::HashMap;
use vulti_core::roster::{self, OwnIdentity, Refused};

/// Why an identity may not take a device's place in the roster.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum PinRefused {
    #[error("not one of this vault's devices")]
    NotThisVault,
    #[error("malformed identity")]
    Malformed,
    /// Another P-256 key than the device has: Add device's.
    #[error("that device has a new key")]
    NewKey,
    #[error("that key is another device's")]
    AnotherDevice,
}

/// Whether device `id` of `roster` may be pinned as `pin`: a whole identity
/// with the P-256 key it has, which no other device has.
#[uniffi::export]
pub fn pin_allowed(roster: HashMap<u8, Vec<u8>>, id: u8, pin: Vec<u8>) -> Result<(), PinRefused> {
    let roster = roster.into_iter().collect();
    roster::may_pin(&roster, id, &pin).map_err(|e| match e {
        Refused::NotThisVault => PinRefused::NotThisVault,
        Refused::Malformed => PinRefused::Malformed,
        Refused::NewKey => PinRefused::NewKey,
        Refused::AnotherDevice => PinRefused::AnotherDevice,
    })
}

/// Whether `pin` is whole and differs from `kept`, the device's identity in
/// the roster, only in its ML-DSA key.
#[uniffi::export]
pub fn pin_refreshed(kept: Vec<u8>, pin: Vec<u8>) -> bool {
    roster::refreshed(&kept, &pin)
}

/// The same, for the time the vault has opened with that device: whether it
/// is to be pinned again as `pin`. False too for a key another device has.
#[uniffi::export]
pub fn pin_to_refresh(roster: HashMap<u8, Vec<u8>>, id: u8, pin: Vec<u8>) -> bool {
    roster::to_refresh(&roster.into_iter().collect(), id, &pin)
}

/// What the check of a device's own identity finds at launch.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum OwnIdentityCheck {
    /// As pinned, or there is nothing to compare with.
    Same,
    /// Another P-256 key: every pairing fails until Add device.
    KeyChanged,
    /// The same P-256 key and another ML-DSA key: an unlock refreshes it.
    PqChanged,
}

/// This device's identity against `pinned`, what the roster it keeps has for
/// it: its own entry, or every entry where the app does not know which is its
/// own.
#[uniffi::export]
pub fn check_own_identity(own: Vec<u8>, pinned: Vec<Vec<u8>>) -> OwnIdentityCheck {
    match roster::check_own(&own, &pinned) {
        OwnIdentity::Same => OwnIdentityCheck::Same,
        OwnIdentity::KeyChanged => OwnIdentityCheck::KeyChanged,
        OwnIdentity::PqChanged => OwnIdentityCheck::PqChanged,
    }
}
