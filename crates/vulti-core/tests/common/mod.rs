//! Setup shared by the integration tests: a dealt vault, unlocked sessions,
//! logins, saves and sync.

// Each test binary uses only some of these.
#![allow(dead_code)]

use std::cell::Cell;
use std::collections::BTreeMap;
use vulti_core::quick::{DeviceKey, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{dkg_deal, dkg_finalize, reshare_deal, reshare_finalize, KeyShare};
use vulti_core::sync::VaultLog;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Credential, Entry, UnlockedVault, VaultPublic};
use vulti_core::{PublicKey, Scalar};

pub const MEMBERS: [u8; 3] = [1, 2, 3];
pub const CTX: &[u8] = b"test-session";

/// A 2-of-n DKG among `members`, as their devices run it; shares in
/// `members` order.
pub fn dkg(members: &[u8]) -> Vec<KeyShare> {
    let dealt: Vec<_> = members
        .iter()
        .map(|&m| dkg_deal(m, 2, CTX, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(members)
                .map(|((secret, _), &dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            dkg_finalize(me, 2, members, CTX, &dealings, &shares).unwrap()
        })
        .collect()
}

/// The three devices' shares of a new vault key.
pub fn shares() -> Vec<KeyShare> {
    dkg(&MEMBERS)
}

/// `dealers` reshare to `members`; the new shares by id.
pub fn reshare(dealers: &[&KeyShare], members: &[u8]) -> BTreeMap<u8, KeyShare> {
    let participants: Vec<u8> = dealers.iter().map(|s| s.id).collect();
    let dealt: Vec<_> = dealers
        .iter()
        .map(|s| reshare_deal(s, &participants, 2, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(&participants)
                .map(|((secret, _), &d)| (d, secret.share_for(me).unwrap()))
                .collect();
            let share = reshare_finalize(
                me,
                &dealers[0].public,
                &participants,
                2,
                members,
                &dealings,
                &shares,
            )
            .unwrap();
            (me, share)
        })
        .collect()
}

/// A full unlock of `vault` by the devices holding `a` and `b`.
pub fn unlock(vault: &VaultPublic, a: &KeyShare, b: &KeyShare) -> UnlockedVault {
    let ch = vault.unlock_challenge().unwrap();
    let partials = [
        partial_unlock(a, &ch, &mut OsRng).unwrap(),
        partial_unlock(b, &ch, &mut OsRng).unwrap(),
    ];
    vault.unlock(&a.public, &partials).unwrap()
}

/// A new vault, unlocked by devices 1 and 2.
pub fn setup() -> (VaultPublic, UnlockedVault) {
    let s = shares();
    let vault = VaultPublic::create(&s[0].public.group_public, &mut OsRng).unwrap();
    let unlocked = unlock(&vault, &s[0], &s[1]);
    (vault, unlocked)
}

/// A login in the quick tier, created and last changed at `at`.
pub fn login(id: &str, host: &str, user: &str, pw: &str, at: u64) -> Entry {
    Entry {
        id: id.into(),
        host: host.into(),
        username: user.into(),
        password: pw.into(),
        quick: true,
        created_at: at,
        updated_at: at,
        ..Entry::default()
    }
}

pub fn cred(user: &str, pw: &str) -> Credential {
    Credential {
        username: user.into(),
        password: pw.into(),
        ..Credential::default()
    }
}

/// A save made by an unlocked session (authenticated).
pub fn save(vault: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&u.seal_entry(vault, e, &mut OsRng).unwrap()));
}

/// A save made by a single locked device (a proposal).
pub fn locked_save(vault: &VaultPublic, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&vault.seal_entry(e, &mut OsRng).unwrap()));
}

/// Sync both ways through the wire messages, as two devices would.
pub fn sync(vault: &VaultPublic, a: &mut VaultLog, b: &mut VaultLog) {
    let (sa, sb) = (a.summary(), b.summary());
    let to_a = serde_json::to_vec(&b.delta_for(&sa)).unwrap();
    let to_b = serde_json::to_vec(&a.delta_for(&sb)).unwrap();
    a.apply(vault, &serde_json::from_slice(&to_a).unwrap())
        .unwrap();
    b.apply(vault, &serde_json::from_slice(&to_b).unwrap())
        .unwrap();
}

/// A device key that counts its operations: the approvals a user would see.
pub struct Counting(pub SoftwareDeviceKey, pub Cell<u32>);

impl Counting {
    pub fn new() -> Self {
        Self(SoftwareDeviceKey::generate(&mut OsRng), Cell::new(0))
    }

    pub fn count(&self) -> u32 {
        self.1.get()
    }
}

impl DeviceKey for Counting {
    fn ecdh(&self, peer: &PublicKey) -> vulti_core::Result<[u8; 32]> {
        self.1.set(self.1.get() + 1);
        self.0.ecdh(peer)
    }
}
