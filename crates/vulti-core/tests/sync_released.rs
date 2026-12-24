//! A vault shared with a device that still runs a released version: what that
//! version does with two entries for one login, this one must do too.

mod common;

use common::{locked_save, login, save, sync};
use serde_json::Value;
use vulti_core::rng::OsRng;
use vulti_core::sharing::KeyShare;
use vulti_core::sync::{accepted_save_id, VaultLog};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

const NOW: u64 = 1_800_000_000;

/// A vault, and its log on a released device before and after that device
/// read it: a login saved while locked, and the same one added unlocked
/// later. Written by the released core itself (336499a).
fn released() -> (VaultPublic, UnlockedVault, VaultLog, VaultLog) {
    let f: Value = serde_json::from_str(include_str!("fixtures/sync/released-fold.json")).unwrap();
    let get = |k: &str| f[k].clone();
    let v: VaultPublic = serde_json::from_value(get("vault")).unwrap();
    let s: Vec<KeyShare> = serde_json::from_value(get("shares")).unwrap();
    let ch = v.challenge().unwrap();
    let parts = [0, 1].map(|i| partial_unlock(&s[i], &ch, &mut OsRng).unwrap());
    let pq = [0, 1].map(|i| (s[i].id, s[i].pq.unwrap()));
    let u = v.unlock(&s[0].public, &parts, &pq).unwrap();
    let log = |k: &str| {
        let mut log = VaultLog::default();
        log.apply(&v, &serde_json::from_value(get(k)).unwrap())
            .unwrap();
        log
    };
    let (before, after) = (log("before"), log("after"));
    (v, u, before, after)
}

/// The released version deletes the entry a locked save became as soon as
/// the login is there again; keeping that one and deleting the other left
/// no device with the login.
#[test]
fn a_login_is_not_deleted_twice_over_by_two_versions() {
    let (v, u, mut mine, mut theirs) = released();
    let read = |log: &mut VaultLog| {
        let got = u.reconcile(&v, log, NOW + 2, &mut OsRng).unwrap();
        let all = got.entries.iter();
        all.map(|e| (e.id.clone(), e.password.clone()))
            .collect::<Vec<_>>()
    };
    let kept = vec![("typed".to_owned(), "pw".to_owned())];
    let _ = read(&mut mine);
    sync(&v, &mut mine, &mut theirs);
    assert_eq!(read(&mut mine), kept);
    assert_eq!(read(&mut theirs), kept);
}

/// With a third entry for the login, the one added first stays, by its own
/// date: a date taken from the early copy would change which one that is.
#[test]
fn the_early_copy_lends_the_login_no_date() {
    let (v, u, mut log, _) = released();
    save(
        &v,
        &u,
        &mut log,
        &login("third", "bank.com", "al", "pw", 25),
    );
    let got = u.reconcile(&v, &mut log, NOW + 2, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 1);
    let one = &got.entries[0];
    assert_eq!((one.id.as_str(), one.created_at), ("third", 25));
}

/// A released device takes a save for acme.okta.com in as okta.com's early
/// copy, and deletes it for any other login there: so must this one, though
/// to it the two sites differ.
#[test]
fn a_released_early_copy_on_a_shared_host_never_stays() {
    let (v, u, _, _) = released();
    let mut log = VaultLog::default();
    let id = accepted_save_id(&login("x", "okta.com", "al", "pw", 20), &[]);
    save(
        &v,
        &u,
        &mut log,
        &login(&id, "acme.okta.com", "al", "pw", 20),
    );
    save(
        &v,
        &u,
        &mut log,
        &login("typed", "acme.okta.com", "al", "pw", 30),
    );
    let got = u.reconcile(&v, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].id, "typed");
}

/// A released device deletes the login on one name of a shared host for the
/// one on another, and leaves an Edit with its password. Nobody deleted that
/// login, so the Edit is not dropped with it.
#[test]
fn a_shared_host_login_folded_by_a_released_device_keeps_its_password() {
    let (v, u, _, _) = released();
    let mut log = VaultLog::default();
    let copy = login("copy", "acme.okta.com", "al", "only here", 20);
    save(
        &v,
        &u,
        &mut log,
        &login("other", "evil.okta.com", "al", "pw", 10),
    );
    save(&v, &u, &mut log, &copy);
    u.reconcile(&v, &mut log, NOW, &mut OsRng).unwrap();
    let edit = Entry {
        id: "edit".into(),
        edit_of: Some("al".into()),
        changes: vec!["password".into()],
        ..copy.clone()
    };
    locked_save(&v, &mut log, &edit);
    let gone = Entry {
        id: copy.id,
        deleted: true,
        created_at: 20,
        updated_at: NOW,
        ..Entry::default()
    };
    save(&v, &u, &mut log, &gone);
    for i in 1..4 {
        let got = u.reconcile(&v, &mut log, NOW + i, &mut OsRng).unwrap();
        let entries = got.entries.iter().map(|e| &e.password);
        let mut all = entries.chain(got.pending.iter().map(|p| &p.password));
        assert!(all.any(|p| p == "only here"));
    }
}
