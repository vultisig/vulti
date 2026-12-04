//! A version 3 (post-quantum) vault through the bindings: three-device
//! setup, unlock, a reshare, and the one-shot migration of a version 1
//! vault (docs/PQ-HYBRID.md 5, 8).

use super::*;

fn login(i: usize) -> Entry {
    Entry {
        id: format!("{i:032x}"),
        host: format!("site{i}.com"),
        username: format!("user{i}"),
        password: format!("pw-{i}"),
        notes: String::new(),
        quick: true,
        created_at: 100,
        updated_at: 100,
        deleted: false,
        file: None,
        totp: None,
        passkey: None,
        edit_of: None,
        password_history: vec![],
        item: None,
        login_url: None,
        owner_code: false,
        retired_at: 0,
        second_factor: None,
        keeps_password: false,
        label: String::new(),
    }
}

/// Devices 1, 2 and 3 set up a vault; shares by id.
fn setup(v3: bool) -> BTreeMap<u8, Arc<KeyShare>> {
    let context = b"setup".to_vec();
    let sessions: Vec<_> = MEMBERS
        .iter()
        .map(|&id| SetupSession::make(id, context.clone(), &MEMBERS, v3).unwrap())
        .collect();
    let dealings: Vec<_> = sessions.iter().map(|s| s.dealing().unwrap()).collect();
    sessions
        .iter()
        .map(|me| {
            let for_me = sessions
                .iter()
                .map(|s| (s.me, s.share_for(me.me).unwrap()))
                .collect();
            (me.me, me.finalize(dealings.clone(), for_me).unwrap())
        })
        .collect()
}

/// Its bytes, as a device saves and loads it.
fn saved(share: &KeyShare) -> Arc<KeyShare> {
    KeyShare::from_bytes(share.to_bytes().unwrap()).unwrap()
}

fn unlock(vault: &Vault, a: &KeyShare, b: &KeyShare) -> Result<Arc<UnlockedVault>> {
    let c = vault.unlock_challenge()?;
    vault.unlock(
        a.public_shares()?,
        vec![a.partial_unlock(c.clone())?, b.partial_unlock(c)?],
    )
}

fn hosts(u: &UnlockedVault, vault: &Vault, log: &VaultLog) -> Vec<String> {
    let mut h: Vec<_> = u
        .reconcile(vault, log, 200)
        .unwrap()
        .entries
        .into_iter()
        .filter(|e| e.host.starts_with("site"))
        .map(|e| e.host)
        .collect();
    h.sort();
    h
}

#[test]
fn a_new_three_device_vault_is_version_3_and_any_two_devices_open_it() {
    let shares = setup(true);
    assert!(shares.values().all(|s| s.is_v3()));
    assert_eq!(shares[&1].vault_public_key().len(), 97);
    assert_eq!(shares[&2].vault_public_key(), shares[&1].vault_public_key());
    // Only the device that dealt k creates the vault, before it saves its share.
    assert!(create_vault_unlocked(&shares[&2]).is_err());
    assert!(create_vault_unlocked(&saved(&shares[&1])).is_err());
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    assert!(made.vault.is_v3());
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(1)).unwrap());
    log.add(made.vault.seal_entry(login(2)).unwrap());

    let vault = Vault::from_bytes(made.vault.to_bytes().unwrap()).unwrap();
    for (a, b) in [(1, 2), (2, 3), (3, 1)] {
        let u = unlock(&vault, &saved(&shares[&a]), &saved(&shares[&b])).unwrap();
        assert_eq!(hosts(&u, &vault, &log), ["site1.com", "site2.com"]);
    }
    // The roster fingerprint takes the 97-byte key.
    assert!(roster_fingerprint(HashMap::new(), shares[&1].vault_public_key()).is_ok());
}

#[test]
fn a_reshare_replaces_a_device_and_keeps_the_vault() {
    let shares = setup(true);
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(7)).unwrap());

    // Devices 1 and 3 replace device 2.
    let participants = vec![1, 3];
    let sessions: Vec<_> = participants
        .iter()
        .map(|p| {
            (
                *p,
                ReshareSession::new(&shares[p], participants.clone()).unwrap(),
            )
        })
        .collect();
    let dealings: Vec<_> = sessions.iter().map(|(_, s)| s.dealing().unwrap()).collect();
    let old = shares[&1].public_shares().unwrap();
    let new: BTreeMap<u8, _> = MEMBERS
        .iter()
        .map(|&me| {
            let for_me = sessions
                .iter()
                .map(|(p, s)| (*p, s.share_for(me).unwrap()))
                .collect();
            let s = reshare_finalize(
                me,
                old.clone(),
                participants.clone(),
                dealings.clone(),
                for_me,
            )
            .unwrap();
            (me, saved(&s))
        })
        .collect();
    assert_eq!(new[&2].epoch(), shares[&2].epoch() + 1);
    assert_eq!(new[&2].vault_public_key(), shares[&2].vault_public_key());
    let u = unlock(&made.vault, &new[&2], &new[&3]).unwrap();
    assert_eq!(hosts(&u, &made.vault, &log), ["site7.com"]);
    // An old share no longer goes with a new one.
    assert!(unlock(&made.vault, &shares[&2], &new[&3]).is_err());
}

#[test]
fn a_version_1_vault_migrates_with_its_records_and_decoy() {
    let old = setup(false);
    assert!(!old[&1].is_v3());
    let made = create_vault_unlocked(&old[&1]).unwrap();
    let (vault, u) = (made.vault, made.unlocked);
    let log = VaultLog::new();
    for i in 0..5 {
        log.add(u.seal_entry(&vault, login(i)).unwrap());
    }
    log.add(vault.seal_entry(login(9)).unwrap()); // a locked save
    let decoy = u.create_decoy(&old[&1]).unwrap();
    let decoy_u = u.open_decoy(&decoy).unwrap();
    let decoy_log = VaultLog::new();
    decoy_log.add(decoy_u.seal_entry(&decoy, login(42)).unwrap());

    // Device 2, unlocked with device 3, migrates.
    let u2 = unlock(&vault, &old[&2], &old[&3]).unwrap();
    let m = u2
        .migrate_to_v3(
            &vault,
            &log,
            Some(decoy.clone()),
            Some(Arc::new(VaultLog(Mutex::new(decoy_log.lock().clone())))),
            &old[&2],
        )
        .unwrap();
    assert_eq!(m.dropped, 0);
    assert!(m.vault.is_v3());
    let shares: BTreeMap<u8, _> = m.shares.iter().map(|(id, s)| (*id, saved(s))).collect();
    assert_eq!(shares.keys().copied().collect::<Vec<_>>(), MEMBERS);
    assert!(shares
        .values()
        .all(|s| s.is_v3() && s.epoch() == old[&1].epoch() + 1));

    let new_vault = Vault::from_bytes(m.vault.to_bytes().unwrap()).unwrap();
    let new_log = VaultLog::from_bytes(m.log.to_bytes().unwrap()).unwrap();
    let all = [
        "site0.com",
        "site1.com",
        "site2.com",
        "site3.com",
        "site4.com",
        "site9.com",
    ];
    assert_eq!(hosts(&m.unlocked, &new_vault, &new_log), all);
    let u13 = unlock(&new_vault, &shares[&1], &shares[&3]).unwrap();
    assert_eq!(hosts(&u13, &new_vault, &new_log), all);
    // The decoy came along, under the new vault.
    let new_decoy = m.decoy.unwrap();
    let d = u13.open_decoy(&new_decoy).unwrap();
    assert_eq!(hosts(&d, &new_decoy, &m.decoy_log.unwrap()), ["site42.com"]);
    // Old shares open nothing new; and it runs once.
    assert!(unlock(&new_vault, &old[&1], &old[&3]).is_err());
    assert!(u13
        .migrate_to_v3(&new_vault, &new_log, None, None, &shares[&1])
        .is_err());
}

/// Devices 1, 2 and 3 export an emergency key: shares for 1, 2, 3 and 4.
fn export(shares: &BTreeMap<u8, Arc<KeyShare>>) -> BTreeMap<u8, Arc<KeyShare>> {
    let all = vec![1, 2, 3];
    let sessions: Vec<_> = all
        .iter()
        .map(|p| (*p, ReshareSession::new(&shares[p], all.clone()).unwrap()))
        .collect();
    let dealings: Vec<_> = sessions.iter().map(|(_, s)| s.dealing().unwrap()).collect();
    let old = shares[&1].public_shares().unwrap();
    emergency_members(all.clone())
        .into_iter()
        .map(|me| {
            let for_me = sessions
                .iter()
                .map(|(p, s)| (*p, s.share_for(me).unwrap()))
                .collect();
            let s =
                emergency_finalize(me, old.clone(), all.clone(), dealings.clone(), for_me).unwrap();
            (me, saved(&s))
        })
        .collect()
}

#[test]
fn a_version_3_emergency_key_and_one_device_open_the_vault() {
    let shares = setup(true);
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(3)).unwrap());
    let new = export(&shares);
    assert_eq!(new.keys().copied().collect::<Vec<_>>(), [1, 2, 3, 4]);

    // The QR, under a passphrase.
    let qr = seal_emergency_key(&new[&4], "lantern 42 river".into(), "main".into()).unwrap();
    assert!(is_emergency_key(qr.clone()));
    assert_eq!(qr.len(), 268);
    let key = EmergencyKey::open(qr, "lantern 42 river".into()).unwrap();
    assert_eq!(key.epoch(), new[&2].epoch());
    let four = key.share_for(&new[&2]).unwrap();
    let u = unlock(&made.vault, &new[&2], &four).unwrap();
    assert_eq!(hosts(&u, &made.vault, &log), ["site3.com"]);
    // Not with a share of before the export.
    assert!(key.share_for(&shares[&2]).is_err());

    // The hidden picture: its key opens the share each device keeps.
    let picture = HiddenPicture::new();
    let sealed = picture.seal(&new[&4]).unwrap();
    let three = saved(&new[&3].with_sealed_key(sealed));
    let hidden = EmergencyKey(Opened::Hidden(
        vulti_core::emergency::HiddenKey::from_bytes(&picture.bytes()).unwrap(),
    ));
    let four = hidden.share_for(&three).unwrap();
    let u = unlock(&made.vault, &three, &four).unwrap();
    assert_eq!(hosts(&u, &made.vault, &log), ["site3.com"]);

    // The decoy vault's key looks the same.
    let decoy = decoy_emergency_key(5, "lantern 42 river".into(), "main".into(), true).unwrap();
    assert_eq!(decoy.len(), 268);
    assert!(EmergencyKey::open(decoy, "lantern 42 river".into()).is_ok());
}
