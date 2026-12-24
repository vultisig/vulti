//! Vaults (docs/PQ-HYBRID.md 5): a P-384 threshold key with the
//! Shamir key `k` beside it, the vault secret `m`, hybrid records,
//! retirement batches, the decoy, the activity box and backups.

mod common;

use common::{login, save};
use p384::NistP384;
use std::collections::BTreeMap;
use vulti_core::activity::{ActivityBox, Event, BOX_SIZE};
use vulti_core::backup::{self, backup_public};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{dkg_deal_on, dkg_finalize, KeyShare};
use vulti_core::sync::{Delta, VaultLog};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{UnlockedVault, VaultPublic};
use vulti_core::{pq_share, Error};

const CTX: &[u8] = b"v3-test";
const MEMBERS: [u8; 3] = [1, 2, 3];

/// A setup of devices 1, 2 and 3 as the apps run it: a DKG of `x` on P-384,
/// and `k` dealt by device 1, which keeps `k` to create the vault.
fn setup() -> (Vec<KeyShare<NistP384>>, p256::Scalar) {
    setup_of(&MEMBERS)
}

/// The same for any three members: a two-device vault's (1, 2 and the
/// emergency key 4) or a one-device vault's (1, 4 and 5).
fn setup_of(members: &[u8; 3]) -> (Vec<KeyShare<NistP384>>, p256::Scalar) {
    let dealt: Vec<_> = members
        .iter()
        .map(|&m| dkg_deal_on::<NistP384>(m, 2, CTX, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
    let ks = pq_share::deal(&k, 2, members, &mut OsRng).unwrap();
    let shares = members
        .iter()
        .map(|&me| {
            let mine: BTreeMap<u8, p384::Scalar> = dealt
                .iter()
                .zip(*members)
                .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            dkg_finalize(me, 2, members, CTX, &dealings, &mine)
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
    let r = vault.challenge()?;
    let partials = [
        partial_unlock(a, &r, &mut OsRng)?,
        partial_unlock(b, &r, &mut OsRng)?,
    ];
    vault.unlock(
        &a.public,
        &partials,
        &[(a.id, a.pq.unwrap()), (b.id, b.pq.unwrap())],
    )
}

#[test]
fn any_two_devices_open_what_the_creator_sealed() {
    let (shares, k) = setup();
    let (vault, creator) =
        VaultPublic::create(&shares[0].public.group_public, &k, &mut OsRng).unwrap();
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
    // The vault survives JSON as the apps store it.
    let json = serde_json::to_string(&vault).unwrap();
    let back: VaultPublic = serde_json::from_str(&json).unwrap();
    assert!(unlock(&back, &shares[1], &shares[2]).is_ok());
}

#[test]
fn many_batches_merge_into_one_and_the_other_devices_follow() {
    use vulti_core::sync::MERGE_BATCHES;
    let (shares, k) = setup();
    let (vault, u) = VaultPublic::create(&shares[0].public.group_public, &k, &mut OsRng).unwrap();
    let mut mine = VaultLog::default();
    let mut theirs = VaultLog::default();
    let mut late = VaultLog::default();
    // One edit and one reconcile at a time: a batch for each.
    let edits = MERGE_BATCHES as u64 + 1;
    for i in 0..=edits {
        save(
            &vault,
            &u,
            &mut mine,
            &login("a", "bank.com", "alice", &format!("pw{i}"), 10 + i),
        );
        u.reconcile(&vault, &mut mine, 100 + i, &mut OsRng).unwrap();
        if i == 3 {
            // A device that was last here early on.
            common::sync(&vault, &mut mine, &mut late);
        }
    }
    assert_eq!(mine.batch_count(), MERGE_BATCHES + 1);
    common::sync(&vault, &mut mine, &mut theirs);
    assert_eq!(theirs.batch_count(), MERGE_BATCHES + 1);
    let before = serde_json::to_vec(&mine).unwrap().len();
    let retired = |log: &VaultLog| {
        serde_json::to_value(log).unwrap()["retired"]
            .as_object()
            .unwrap()
            .len()
    };
    assert_eq!(retired(&mine), edits as usize);

    // The next reconcile, with nothing new to retire, signs them all once.
    let out = u.reconcile(&vault, &mut mine, 500, &mut OsRng).unwrap();
    assert_eq!(out.entries.len(), 1);
    assert_eq!(out.entries[0].password, format!("pw{edits}"));
    assert_eq!(mine.batch_count(), 1);
    assert_eq!(retired(&mine), edits as usize);
    let after = serde_json::to_vec(&mine).unwrap().len();
    assert!(after * 10 < before, "{before} -> {after}");
    // And again changes nothing.
    let same = serde_json::to_vec(&mine).unwrap();
    u.reconcile(&vault, &mut mine, 501, &mut OsRng).unwrap();
    assert_eq!(serde_json::to_vec(&mine).unwrap(), same);

    // A device that has every retirement is sent nothing, and makes the
    // same batch at its own reconcile.
    assert!(mine.delta_for(&theirs.summary()).batches.is_empty());
    u.reconcile(&vault, &mut theirs, 502, &mut OsRng).unwrap();
    assert_eq!(theirs.batch_count(), 1);
    assert_eq!(
        serde_json::to_value(&theirs).unwrap()["retired"],
        serde_json::to_value(&mine).unwrap()["retired"]
    );

    // A device that lacks some takes the merged batch with them, and its
    // older batches go under it.
    assert_eq!(late.batch_count(), 3);
    let delta = mine.delta_for(&late.summary());
    assert_eq!(delta.batches.len(), 1);
    // Packed and back, in parts, as a link sends it.
    for part in delta.split(4096) {
        late.apply(&vault, &Delta::unpack(&part.pack().unwrap()).unwrap())
            .unwrap();
    }
    assert_eq!(late.batch_count(), 1);
    assert_eq!(retired(&late), edits as usize);
    assert_eq!(
        u.reconcile(&vault, &mut late, 503, &mut OsRng)
            .unwrap()
            .entries[0]
            .password,
        format!("pw{edits}")
    );

    // A new device takes the whole log: one batch.
    let mut new = VaultLog::default();
    new.apply(&vault, &mine.delta_for(&new.summary())).unwrap();
    assert_eq!(new.batch_count(), 1);
}

#[test]
fn a_retirement_written_into_the_file_is_not_signed_again() {
    use vulti_core::sync::MERGE_BATCHES;
    let (shares, k) = setup();
    let (vault, u) = VaultPublic::create(&shares[0].public.group_public, &k, &mut OsRng).unwrap();
    let mut mine = VaultLog::default();
    save(
        &vault,
        &u,
        &mut mine,
        &login("keep", "mail.com", "bob", "kept", 5),
    );
    for i in 0..=(MERGE_BATCHES as u64 + 1) {
        save(
            &vault,
            &u,
            &mut mine,
            &login("a", "bank.com", "alice", &format!("pw{i}"), 10 + i),
        );
        u.reconcile(&vault, &mut mine, 100 + i, &mut OsRng).unwrap();
    }
    // Someone with the file marks a record retired under a batch of their own making.
    let mut json = serde_json::to_value(&mine).unwrap();
    let forged = "ab".repeat(32);
    let (b, batch) = {
        let (b, batch) = json["batches"].as_object().unwrap().iter().next().unwrap();
        (b.clone(), batch.clone())
    };
    json["retired"][&forged] = serde_json::Value::String(format!("b:{b}"));
    let mut bad = batch.clone();
    bad["ids"]
        .as_array_mut()
        .unwrap()
        .push(serde_json::Value::String(forged.clone()));
    json["batches"][&b] = bad;
    let mut tampered: VaultLog = serde_json::from_value(json).unwrap();
    u.reconcile(&vault, &mut tampered, 600, &mut OsRng).unwrap();
    // The merged batch does not list it: no other device will take it.
    let out = serde_json::to_value(&tampered).unwrap();
    let merged = out["batches"]
        .as_object()
        .unwrap()
        .values()
        .max_by_key(|x| x["ids"].as_array().unwrap().len())
        .unwrap();
    assert!(!merged["ids"]
        .as_array()
        .unwrap()
        .iter()
        .any(|i| i == &serde_json::Value::String(forged.clone())));
    let mut other = VaultLog::default();
    assert!(
        other
            .apply(&vault, &tampered.delta_for(&other.summary()))
            .is_err()
            || !serde_json::to_value(&other).unwrap()["retired"]
                .as_object()
                .unwrap()
                .contains_key(&forged)
    );
}

#[test]
fn retirements_go_in_signed_batches_and_sync() {
    let (shares, k) = setup();
    let (vault, u) = VaultPublic::create(&shares[0].public.group_public, &k, &mut OsRng).unwrap();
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

    // Many retirements under one batch bigger than a part: the batch goes
    // with as many of them as fit, not once for each (a merged batch is
    // every retired record's), and no part is empty.
    let mut many = VaultLog::default();
    for i in 0..40 {
        save(
            &vault,
            &u,
            &mut many,
            &login(&format!("m{i}"), "many.com", "m", "pw", 10),
        );
    }
    for i in 0..40 {
        save(
            &vault,
            &u,
            &mut many,
            &login(&format!("m{i}"), "many.com", "m", "pw2", 20),
        );
    }
    u.reconcile(&vault, &mut many, 30, &mut OsRng).unwrap();
    let all = many.delta_for(&VaultLog::default().summary());
    assert_eq!((all.batches.len(), all.retired.len()), (1, 40));
    let batch = serde_json::to_string(all.batches.values().next().unwrap())
        .unwrap()
        .len();
    let max = 2_000;
    assert!(
        batch > max,
        "the batch alone is bigger than a part: {batch}"
    );
    let parts = all.clone().split(max);
    let retiring = parts.iter().filter(|p| !p.retired.is_empty()).count();
    assert!(
        retiring <= 4,
        "40 retirements of ~140 bytes in parts of 2,000: {retiring} parts"
    );
    assert!(
        parts
            .iter()
            .all(|p| !p.retired.is_empty() || !p.records.is_empty()),
        "no empty part"
    );
    let mut fresh = VaultLog::default();
    for part in &parts {
        VaultLog::default().apply(&vault, part).unwrap();
        fresh.apply(&vault, part).unwrap();
    }
    assert_eq!(fresh.summary().retired, many.summary().retired);
    assert_eq!(fresh.summary().records, many.summary().records);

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
        VaultPublic::create(&setup().0[0].public.group_public, &k, &mut OsRng).unwrap();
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
    let (real, u) = VaultPublic::create(&group, &k, &mut OsRng).unwrap();
    let decoy = u.create_decoy(&group, &mut OsRng).unwrap();
    assert!(u.open_decoy(&decoy).is_ok());
    // Any two devices unlock the decoy like the real vault.
    assert!(unlock(&decoy, &shares[1], &shares[2]).is_ok());
    // Another vault's decoy does not open.
    let (_, u2) = VaultPublic::create(&group, &k, &mut OsRng).unwrap();
    assert!(u2.open_decoy(&decoy).is_err());
    assert!(u.open_decoy(&real).is_err());
}

#[test]
fn the_activity_box_seals_to_the_hybrid_key() {
    let (shares, k) = setup();
    let group = shares[0].public.group_public;
    let (real, u) = VaultPublic::create(&group, &k, &mut OsRng).unwrap();
    let decoy = u.create_decoy(&group, &mut OsRng).unwrap();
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
    let (vault, u) = VaultPublic::create(&group, &k, &mut OsRng).unwrap();
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "bank.com", "alice", "pw1", 10),
    );
    let file = u
        .backup_header(&vault, &group, &log, &[], true, 5, &mut OsRng)
        .unwrap();
    let (head, _) = backup::split(&file).unwrap();
    let public = backup_public(head).unwrap();
    assert_eq!(public.p3, group);
    let (v2, u2) =
        VaultPublic::restore(&shares[1], &shares[2], &public.wrapped_m, &mut OsRng).unwrap();
    let opened = u2.open_backup(&v2, head).unwrap();
    assert_eq!(opened.log, log);
}

fn wrapped(vault: &VaultPublic) -> Vec<u8> {
    hex::decode(&vault.wrapped_m).unwrap()
}

#[test]
fn a_one_device_code_and_its_picture_key_restore_the_vault() {
    use vulti_core::emergency::{
        decoy_emergency_code, is_emergency_key, open_emergency_key, restore_pair,
        seal_emergency_code, seal_emergency_key, HiddenKey, EMERGENCY_ID, ONE_DEVICE_MEMBERS,
        SPARE_ID,
    };
    const PASS: &str = "lantern 42 river";
    let (shares, k) = setup_of(&ONE_DEVICE_MEMBERS);
    let (device, key, spare) = (&shares[0], &shares[1], &shares[2]);
    let group = device.public.group_public;
    let (vault, u) = VaultPublic::create(&group, &k, &mut OsRng).unwrap();
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "bank.com", "alice", "pw1", 10),
    );

    // The code: share 4 with its share of k, and share 5 sealed under the
    // picture's key.
    let picture = HiddenKey::random(&mut OsRng);
    let sealed = picture.seal(spare, &mut OsRng).unwrap();
    let code = seal_emergency_code(key, &sealed, PASS, &mut OsRng).unwrap();
    // version, iterations, salt, nonce, body (116), sealed share (145), tag:
    // each carries a share of the signing root (32, docs/SPEC.md 6.31).
    assert_eq!(code.len(), 8 + 2 * (2 + 16 + 12 + 116 + 145 + 16));
    assert!(is_emergency_key(&code));
    assert_eq!(
        decoy_emergency_code(1, PASS, &mut OsRng).unwrap().len(),
        code.len()
    );
    // Only share 4, and only with a whole sealed share.
    assert!(seal_emergency_code(spare, &sealed, PASS, &mut OsRng).is_err());
    assert!(seal_emergency_code(key, &sealed[..65], PASS, &mut OsRng).is_err());

    let opened = open_emergency_key(&code, PASS).unwrap();
    assert_eq!(opened.spare.as_deref(), Some(&sealed[..]));
    assert_eq!(
        open_emergency_key(&code, "another passphrase").err(),
        Some(Error::Decrypt)
    );
    let five = picture.spare_from(&opened).unwrap();
    // Either order gives 4 and 5, with the device's verification share.
    for (a, b) in [(&opened, &five), (&five, &opened)] {
        let (k4, k5) = restore_pair(a, b, &group).unwrap();
        assert_eq!((k4.id, k5.id), (EMERGENCY_ID, SPARE_ID));
        assert_eq!(
            k4.public.verification_shares,
            device.public.verification_shares
        );
        // The pair opens the vault with no device.
        let (v2, u2) = VaultPublic::restore(&k4, &k5, &wrapped(&vault), &mut OsRng).unwrap();
        assert_eq!(wrapped(&v2), wrapped(&vault));
        let mut copy = log.clone();
        assert_eq!(
            u2.reconcile(&v2, &mut copy, 20, &mut OsRng)
                .unwrap()
                .entries[0]
                .password,
            "pw1"
        );
        // And either key opens it with the device, as every day.
        assert!(unlock(&vault, device, &k5).is_ok());
        assert!(unlock(&vault, device, &k4).is_ok());
    }

    // Another vault's threshold key: not this pair's vault.
    let (other, _) = setup_of(&ONE_DEVICE_MEMBERS);
    assert_eq!(
        restore_pair(&opened, &five, &other[0].public.group_public).err(),
        Some(Error::OtherVault)
    );
    // The same key twice is no pair of this vault's.
    assert_eq!(
        restore_pair(&opened, &opened, &group).err(),
        Some(Error::OtherVault)
    );
    // A code of another epoch with this key: not made together.
    let mut later = key.clone();
    later.public.epoch += 1;
    let later =
        open_emergency_key(&seal_emergency_key(&later, PASS, &mut OsRng).unwrap(), PASS).unwrap();
    assert_eq!(
        restore_pair(&later, &five, &group).err(),
        Some(Error::NotAPair)
    );
}
