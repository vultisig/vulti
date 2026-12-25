//! Which identities of a vault's roster may change (docs/APP-PROTOCOL.md
//! "Refreshing a device's key"), and the check of a device's own identity at
//! launch. Identities are public keys: compared here, never used.
//!
//! A pinned identity is the P-256 key (X9.63, 65 bytes) and the ML-DSA-65 key
//! after it. The P-256 key names the device. One whose ML-DSA key alone
//! changed is pinned again at an unlock, once its share has opened the vault;
//! one with a new P-256 key is added again with Add device.

use crate::pq_identity::PUBLIC_LEN;
use std::collections::BTreeMap;

/// Length of the half that names the device.
const EC_LEN: usize = 65;
/// Length of both.
const IDENTITY_LEN: usize = EC_LEN + PUBLIC_LEN;

/// A vault's devices: each one's identity by its id.
pub type Roster<P> = BTreeMap<u8, P>;

/// A whole identity: both halves, an uncompressed P-256 point first.
pub fn is_whole(pin: &[u8]) -> bool {
    pin.len() == IDENTITY_LEN && pin[0] == 4
}

/// The same device: the same P-256 key, whatever comes after it.
pub fn same_device(a: &[u8], b: &[u8]) -> bool {
    a.len() >= EC_LEN && b.len() >= EC_LEN && a[..EC_LEN] == b[..EC_LEN]
}

/// Whether `pin` is `kept` with another ML-DSA key, and whole.
pub fn refreshed(kept: &[u8], pin: &[u8]) -> bool {
    is_whole(pin) && kept != pin && same_device(kept, pin)
}

/// Why an identity may not take a device's place in the roster.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refused {
    /// There is no such device.
    NotThisVault,
    /// Not a whole identity.
    Malformed,
    /// Another P-256 key than the device has: Add device's.
    NewKey,
    /// Another device of the vault has this P-256 key.
    AnotherDevice,
}

/// Whether device `id` may be pinned as `pin`.
pub fn may_pin<P: AsRef<[u8]>>(roster: &Roster<P>, id: u8, pin: &[u8]) -> Result<(), Refused> {
    let kept = roster.get(&id).ok_or(Refused::NotThisVault)?;
    if !is_whole(pin) {
        return Err(Refused::Malformed);
    }
    if !same_device(kept.as_ref(), pin) {
        return Err(Refused::NewKey);
    }
    let another = |(k, p): (&u8, &P)| *k != id && same_device(p.as_ref(), pin);
    if roster.iter().any(another) {
        return Err(Refused::AnotherDevice);
    }
    Ok(())
}

/// Whether device `id` is to be pinned again as `pin`, now that the vault has
/// opened with it: only its ML-DSA key is another.
pub fn to_refresh<P: AsRef<[u8]>>(roster: &Roster<P>, id: u8, pin: &[u8]) -> bool {
    let changed = |kept: &P| refreshed(kept.as_ref(), pin);
    roster.get(&id).is_some_and(changed) && may_pin(roster, id, pin).is_ok()
}

/// What the check at launch finds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OwnIdentity {
    /// As pinned, or there is nothing to compare with.
    Same,
    /// Another P-256 key: every pairing fails until Add device.
    KeyChanged,
    /// The same P-256 key and another ML-DSA key: an unlock refreshes it.
    PqChanged,
}

/// This device's identity against what the roster it keeps has for it: its own
/// entry, or every entry where the app does not know which is its own.
pub fn check_own<P: AsRef<[u8]>>(own: &[u8], pinned: &[P]) -> OwnIdentity {
    let any = |is: &dyn Fn(&[u8]) -> bool| pinned.iter().any(|p| is(p.as_ref()));
    if pinned.is_empty() || any(&|p| p == own) {
        OwnIdentity::Same
    } else if any(&|p| same_device(own, p)) {
        OwnIdentity::PqChanged
    } else {
        OwnIdentity::KeyChanged
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pin(ec: u8, pq: u8) -> Vec<u8> {
        let mut p = vec![pq; IDENTITY_LEN];
        p[..EC_LEN].fill(ec);
        p[0] = 4;
        p
    }

    #[test]
    fn only_the_ml_dsa_half_is_refreshed() {
        let roster = Roster::from([(1, pin(1, 1)), (3, pin(3, 3))]);
        assert!(to_refresh(&roster, 1, &pin(1, 9)));
        assert!(!to_refresh(&roster, 1, &pin(1, 1)), "unchanged");
        assert_eq!(may_pin(&roster, 1, &pin(1, 1)), Ok(()));
        assert_eq!(may_pin(&roster, 2, &pin(1, 9)), Err(Refused::NotThisVault));
        assert_eq!(may_pin(&roster, 1, &pin(8, 8)), Err(Refused::NewKey));
        assert_eq!(may_pin(&roster, 1, &pin(3, 3)), Err(Refused::NewKey));
        assert_eq!(
            may_pin(&roster, 1, &pin(1, 9)[..65]),
            Err(Refused::Malformed)
        );
        let mut tag = pin(1, 9);
        tag[0] = 2;
        assert_eq!(may_pin(&roster, 1, &tag), Err(Refused::Malformed));
        for (id, p) in [
            (2, pin(1, 9)),
            (1, pin(8, 8)),
            (1, pin(1, 9)[..65].to_vec()),
            (1, tag),
        ] {
            assert!(!to_refresh(&roster, id, &p));
        }
    }

    #[test]
    fn never_a_key_two_devices_would_have() {
        let twice = Roster::from([(1, pin(1, 1)), (2, pin(1, 2))]);
        assert_eq!(may_pin(&twice, 1, &pin(1, 9)), Err(Refused::AnotherDevice));
        assert!(!to_refresh(&twice, 1, &pin(1, 9)));
    }

    #[test]
    fn the_check_at_launch_finds_what_changed() {
        let own = pin(1, 1);
        let check = |pinned: &[Vec<u8>]| check_own(&own, pinned);
        assert_eq!(check(&[]), OwnIdentity::Same);
        assert_eq!(check(std::slice::from_ref(&own)), OwnIdentity::Same);
        assert_eq!(check(&[pin(1, 2)]), OwnIdentity::PqChanged);
        assert_eq!(check(&[own[..65].to_vec()]), OwnIdentity::PqChanged);
        assert_eq!(check(&[pin(2, 1)]), OwnIdentity::KeyChanged);
        assert_eq!(check(&[vec![]]), OwnIdentity::KeyChanged);
        assert_eq!(check(&[pin(2, 1), pin(1, 2)]), OwnIdentity::PqChanged);
        assert_eq!(check(&[pin(2, 1), own.clone()]), OwnIdentity::Same);
    }
}
