//! Version 3 vaults (docs/PQ-HYBRID.md 5): a P-384 threshold key with the
//! Shamir key `k` beside it, the vault secret `m`, hybrid records,
//! retirement batches, the decoy, the activity box, backups, and the
//! one-shot migration of a version 1 vault.

mod common;

use common::{login, save};
use p384::NistP384;
use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::activity::{ActivityBox, Event, BOX_SIZE};
use vulti_core::backup::{self, backup_public, BackupPublic};
use vulti_core::migrate::{migrate, MEMBERS};
use vulti_core::sharing::{dkg_deal_on, dkg_finalize, KeyShare};
use vulti_core::sync::VaultLog;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{GroupPublic, UnlockedVault, VaultPublic};
use vulti_core::{pq_share, Error};

const CTX: &[u8] = b"v3-test";

/// A setup of devices 1, 2 and 3 as the apps run it: a DKG of `x` on P-384,
/// and `k` dealt by device 1, which keeps `k` to create the vault.
fn setup() -> (Vec<KeyShare<NistP384>>, p256::Scalar) {
    let dealt: Vec<_> = MEMBERS
        .iter()
        .map(|&m| dkg_deal_on::<NistP384>(m, 2, CTX, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
    let ks = pq_share::deal(&k, 2, &MEMBERS, &mut OsRng).unwrap();
    let shares = MEMBERS
        .iter()
        .map(|&me| {
            let mine: BTreeMap<u8, p384::Scalar> = dealt
                .iter()
                .zip(MEMBERS)
                .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            dkg_finalize(me, 2, &MEMBERS, CTX, &dealings, &mine)
                .unwrap()
                .with_pq(ks[&me])
        })
        .collect();
    (shares, k)
}

fn unlock(
    vault: &VaultPublic,
    a: &KeyShare<NistP384>,
    b: &KeyShare<NistP384>,
) -> vulti_core::Result<UnlockedVault> {
    let r = match vault.challenge()? {
        vulti_core::vault::Challenge::V3(r) => r,
        _ => panic!("a version 3 challenge"),
    };
    let partials = [
        partial_unlock(a, &r, &mut OsRng)?,
        partial_unlock(b, &r, &mut OsRng)?,
    ];
    vault.unlock_v3(
        &a.public,
        &partials,
        &[(a.id, a.pq.unwrap()), (b.id, b.pq.unwrap())],
    )
}

#[test]
fn any_two_devices_open_what_the_creator_sealed() {
    let (shares, k) = setup();
    let (vault, creator) =
        VaultPublic::create_v3(&shares[0].public.group_public, &k, &mut OsRng).unwrap();
    assert!(vault.is_v3());
    let mut log = VaultLog::default();
    save(
        &vault,
        &creator,
        &mut log,
        &login("a", "bank.com", "alice", "pw1", 10),
    );
    for (a, b) in [(0, 1), (0, 2), (1, 2)] {
        let u = unlock(&vault, &shares[a], &shares[b]).unwrap();
        let r = u.reconcile(&vault, &mut log, 20, &mut OsRng).unwrap();
        assert_eq!(r.entries.len(), 1);
        assert_eq!(r.entries[0].password, "pw1");
    }
    // A wrong k_j makes the wrap refuse, whatever x·R says.
    let mut bad = shares[1].clone();
    bad.pq = Some(bad.pq.unwrap() + p256::Scalar::ONE);
    assert_eq!(unlock(&vault, &shares[0], &bad).err(), Some(Error::Decrypt));
    // The vault survives JSON as the apps store it, and is not a version 1 one.
    let json = serde_json::to_string(&vault).unwrap();
    let back: VaultPublic = serde_json::from_str(&json).unwrap();
    assert!(back.is_v3() && back.v1().is_err());
    assert!(unlock(&back, &shares[1], &shares[2]).is_ok());
}

#[test]
fn retirements_go_in_signed_batches_and_sync() {
    let (shares, k) = setup();
    let (vault, u) =
        VaultPublic::create_v3(&shares[0].public.group_public, &k, &mut OsRng).unwrap();
    let mut mine = VaultLog::default();
    let mut theirs = VaultLog::default();
    save(
        &vault,
        &u,
        &mut mine,
        &login("a", "bank.com", "alice", "pw1", 10),
    );
    save(
        &vault,
        &u,
        &mut mine,
        &login("b", "mail.com", "bob", "pw2", 10),
    );
    common::sync(&vault, &mut mine, &mut theirs);
    // Two edits: one reconcile retires both old versions in one batch.
    save(
        &vault,
        &u,
        &mut mine,
        &login("a", "bank.com", "alice", "pw1b", 20),
    );
    save(
        &vault,
        &u,
        &mut mine,
        &login("b", "mail.com", "bob", "pw2b", 20),
    );
    u.reconcile(&vault, &mut mine, 30, &mut OsRng).unwrap();
    let json = serde_json::to_value(&mine).unwrap();
    assert_eq!(json["batches"].as_object().unwrap().len(), 1);
    assert_eq!(json["retired"].as_object().unwrap().len(), 2);

    // The other device takes the batch, checks it, and drops both records.
    let delta = mine.delta_for(&theirs.summary());
    assert_eq!(delta.batches.len(), 1);
    let applied = theirs.apply(&vault, &delta).unwrap();
    assert_eq!(applied.records_retired, 2);
    assert_eq!(theirs.summary().records, mine.summary().records);

    // Split for a small link: every part carries the batch it names.
    for part in mine.delta_for(&VaultLog::default().summary()).split(300) {
        let mut fresh = VaultLog::default();
        fresh.apply(&vault, &part).unwrap();
    }

    // A forged batch, a batch that does not list the record, a batch of
    // another vault: refused, and nothing changes.
    let fresh = VaultLog::default();
    let mut forged = mine.delta_for(&fresh.summary());
    let (bid, batch) = forged.batches.iter_mut().next().unwrap();
    let bid = bid.clone();
    let mut sig = hex::decode(&batch.pq).unwrap();
    sig[10] ^= 1;
    batch.pq = hex::encode(sig);
    let mut f = fresh.clone();
    assert_eq!(f.apply(&vault, &forged).err(), Some(Error::BadRetirement));
    assert_eq!(f, fresh);

    let mut unlisted = mine.delta_for(&fresh.summary());
    unlisted.retired.insert("00".repeat(32), format!("b:{bid}"));
    assert_eq!(
        fresh.clone().apply(&vault, &unlisted).err(),
        Some(Error::BadRetirement)
    );

    let (other, _) =
        VaultPublic::create_v3(&setup().0[0].public.group_public, &k, &mut OsRng).unwrap();
    assert_eq!(
        fresh
            .clone()
            .apply(&other, &mine.delta_for(&fresh.summary()))
            .err(),
        Some(Error::BadRetirement)
    );
}

#[test]
fn the_decoy_is_a_vault_of_its_own_under_the_same_keys() {
    let (shares, k) = setup();
    let group = shares[0].public.group_public;
    let (real, u) = VaultPublic::create_v3(&group, &k, &mut OsRng).unwrap();
    let decoy = u.create_decoy_v3(&group, &k, &mut OsRng).unwrap();
    assert!(u.open_decoy(&decoy).is_ok());
    // Any two devices unlock the decoy like the real vault.
    assert!(unlock(&decoy, &shares[1], &shares[2]).is_ok());
    // Another vault's decoy does not open.
    let (_, u2) = VaultPublic::create_v3(&group, &k, &mut OsRng).unwrap();
    assert!(u2.open_decoy(&decoy).is_err());
    assert!(u.open_decoy(&real).is_err());
}

#[test]
fn the_activity_box_seals_to_the_hybrid_key() {
    let (shares, k) = setup();
    let group = shares[0].public.group_public;
    let (real, u) = VaultPublic::create_v3(&group, &k, &mut OsRng).unwrap();
    let decoy = u.create_decoy_v3(&group, &k, &mut OsRng).unwrap();
    let mut b = ActivityBox::new(&mut OsRng);
    assert_eq!(b.to_bytes().len(), BOX_SIZE);
    b.set_decoy(&u, &decoy, &[]).unwrap();
    let ev = Event::new("get_none", "", "", 0, 77, &mut OsRng);
    b.record(&real, &ev, &[], &mut OsRng).unwrap();
    let b = ActivityBox::from_bytes(&b.to_bytes()).unwrap();
    let got = b.open(&u, 2);
    assert_eq!(got.len(), 1);
    assert_eq!(got[0].at, 77);
    // The decoy sees a Get that found nothing too.
    assert_eq!(b.open(&u.open_decoy(&decoy).unwrap(), 2).len(), 1);
}

#[test]
fn a_backup_restores_on_a_new_device_from_two_shares() {
    let (shares, k) = setup();
    let group = shares[0].public.group_public;
    let (vault, u) = VaultPublic::create_v3(&group, &k, &mut OsRng).unwrap();
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "bank.com", "alice", "pw1", 10),
    );
    let file = u
        .backup_header(
            &vault,
            &GroupPublic::V3(group),
            &log,
            &[],
            true,
            5,
            &mut OsRng,
        )
        .unwrap();
    let (head, _) = backup::split(&file).unwrap();
    let BackupPublic::V3(public) = backup_public(head).unwrap() else {
        panic!("a version 3 public part")
    };
    assert_eq!(public.p3, group);
    let (v2, u2) =
        VaultPublic::restore_v3(&shares[1], &shares[2], &public.wrapped_m, &mut OsRng).unwrap();
    let opened = u2.open_backup(&v2, head).unwrap();
    assert_eq!(opened.log, log);
}

#[test]
fn a_version_1_vault_migrates_as_it_is() {
    let old_shares = common::shares();
    let (old, old_u) =
        VaultPublic::create_unlocked(&old_shares[0].public.group_public, &mut OsRng).unwrap();
    let mut log = VaultLog::default();
    save(
        &old,
        &old_u,
        &mut log,
        &login("a", "bank.com", "alice", "pw1", 10),
    );
    save(
        &old,
        &old_u,
        &mut log,
        &login("b", "mail.com", "bob", "pw2", 10),
    );
    // A locked save of a new password waits for the owner.
    common::locked_save(
        &old,
        &mut log,
        &login("x", "bank.com", "alice", "pw1-new", 15),
    );
    old_u.reconcile(&old, &mut log, 20, &mut OsRng).unwrap();
    let old_decoy = old_u
        .create_decoy(&old_shares[0].public.group_public, &mut OsRng)
        .unwrap();
    let mut decoy_log = VaultLog::default();
    let du = old_u.open_decoy(&old_decoy).unwrap();
    save(
        &old_decoy,
        &du,
        &mut decoy_log,
        &login("d", "news.com", "carol", "dpw", 10),
    );

    let before = old_u
        .reconcile(&old, &mut log.clone(), 30, &mut OsRng)
        .unwrap();
    let m = migrate(
        &old_u,
        &old,
        &log,
        Some((&old_decoy, &decoy_log)),
        7,
        &mut OsRng,
    )
    .unwrap();
    assert_eq!(m.dropped, 0);
    assert!(m.vault.is_v3());
    assert_eq!(
        m.shares
            .iter()
            .map(|s| (s.id, s.public.epoch))
            .collect::<Vec<_>>(),
        [(1, 7), (2, 7), (3, 7)]
    );
    assert!(m.shares.iter().all(|s| s.pq.is_some()));

    // Any two of the new shares open the new vault, with the same contents
    // and the same pending save.
    for (a, b) in [(0, 1), (0, 2), (1, 2)] {
        let u = unlock(&m.vault, &m.shares[a], &m.shares[b]).unwrap();
        let after = u
            .reconcile(&m.vault, &mut m.log.clone(), 30, &mut OsRng)
            .unwrap();
        assert_eq!(after.entries, before.entries);
        assert_eq!(after.pending.len(), 1);
        assert_eq!(after.pending[0].password, "pw1-new");
    }
    // The decoy came along, under the same new keys.
    let (decoy, dlog) = m.decoy.as_ref().unwrap();
    let du2 = m.unlocked.open_decoy(decoy).unwrap();
    let d = du2
        .reconcile(decoy, &mut dlog.clone(), 30, &mut OsRng)
        .unwrap();
    assert_eq!(
        d.entries
            .iter()
            .map(|e| e.password.as_str())
            .collect::<Vec<_>>(),
        ["dpw"]
    );
    // The old keys open nothing of the new vault: no record, no wrap.
    for sealed in serde_json::from_value::<BTreeMap<String, String>>(
        serde_json::to_value(&m.log).unwrap()["records"].clone(),
    )
    .unwrap()
    .values()
    {
        assert!(old_u.open_record(&hex::decode(sealed).unwrap()).is_err());
    }
    // A version 3 vault is not migrated again.
    assert!(migrate(&m.unlocked, &m.vault, &m.log, None, 8, &mut OsRng).is_err());
}
