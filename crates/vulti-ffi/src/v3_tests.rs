//! The (post-quantum) vault through the bindings: three-device setup,
//! unlock, a reshare and the emergency key (docs/PQ-HYBRID.md 5).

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
        changes: Vec::new(),
        note_line: String::new(),
        label: String::new(),
        alt_hosts: Vec::new(),
        agent_change: false,
    }
}

/// Devices 1, 2 and 3 set up a vault; shares by id.
fn setup() -> BTreeMap<u8, Arc<KeyShare>> {
    let context = b"setup".to_vec();
    let sessions: Vec<_> = MEMBERS
        .iter()
        .map(|&id| SetupSession::make(id, context.clone(), &MEMBERS).unwrap())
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
    let shares = setup();
    assert_eq!(shares[&1].vault_public_key().len(), 97);
    assert_eq!(shares[&2].vault_public_key(), shares[&1].vault_public_key());
    // Only the device that dealt k creates the vault, before it saves its share.
    assert!(create_vault_unlocked(&shares[&2]).is_err());
    assert!(create_vault_unlocked(&saved(&shares[&1])).is_err());
    let made = create_vault_unlocked(&shares[&1]).unwrap();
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
    let shares = setup();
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
    let shares = setup();
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(3)).unwrap());
    let new = export(&shares);
    assert_eq!(new.keys().copied().collect::<Vec<_>>(), [1, 2, 3, 4]);

    // The QR, under a passphrase.
    let qr = seal_emergency_key(&new[&4], "lantern 42 river".into(), "main".into()).unwrap();
    assert!(is_emergency_key(qr.clone()));
    assert_eq!(qr.len(), 332);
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
    let decoy = decoy_emergency_key(5, "lantern 42 river".into(), "main".into()).unwrap();
    assert_eq!(decoy.len(), 332);
    assert!(EmergencyKey::open(decoy, "lantern 42 river".into()).is_ok());
}

// ---- two-device and one-device vaults (docs/SPEC.md 6.21, 6.27)

type Finalize =
    fn(u8, Vec<u8>, Vec<u8>, Vec<Vec<u8>>, HashMap<u8, Vec<u8>>) -> Result<Arc<KeyShare>>;

/// A setup the way the apps run it: one session per member.
fn set_up(sessions: Vec<Arc<SetupSession>>) -> BTreeMap<u8, Arc<KeyShare>> {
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

/// `participants` (holding `shares`) reshare to `members`.
fn reshare_to(
    shares: &[&Arc<KeyShare>],
    members: &[u8],
    finalize: Finalize,
) -> BTreeMap<u8, Arc<KeyShare>> {
    let participants: Vec<u8> = shares.iter().map(|s| s.device_id()).collect();
    let sessions: Vec<_> = shares
        .iter()
        .map(|s| {
            (
                s.device_id(),
                ReshareSession::new(s, participants.clone()).unwrap(),
            )
        })
        .collect();
    let dealings: Vec<_> = sessions.iter().map(|(_, s)| s.dealing().unwrap()).collect();
    let old = shares[0].public_shares().unwrap();
    members
        .iter()
        .map(|&me| {
            let for_me = sessions
                .iter()
                .map(|(p, s)| (*p, s.share_for(me).unwrap()))
                .collect();
            let s = finalize(
                me,
                old.clone(),
                participants.clone(),
                dealings.clone(),
                for_me,
            )
            .unwrap();
            (me, saved(&s))
        })
        .collect()
}

fn hidden(picture: &HiddenPicture) -> Arc<EmergencyKey> {
    Arc::new(EmergencyKey(Opened::Hidden(
        vulti_core::emergency::HiddenKey::from_bytes(&picture.bytes()).unwrap(),
    )))
}

const PASS: &str = "lantern 42 river";

#[test]
fn a_new_two_device_vault_is_version_3_and_opens_with_a_device_and_its_key() {
    let context = b"two".to_vec();
    let shares = set_up(
        [1, 2, 4]
            .iter()
            .map(|&id| SetupSession::two_devices(id, context.clone()).unwrap())
            .collect(),
    );
    assert_eq!(shares[&1].members(), [1, 2, 4]);
    assert_eq!(shares[&1].vault_public_key().len(), 97);
    // Only the host's own session (1) dealt k: it creates the vault.
    assert!(create_vault_unlocked(&shares[&2]).is_err());
    assert!(create_vault_unlocked(&shares[&4]).is_err());
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(1)).unwrap());
    let (one, two) = (saved(&shares[&1]), saved(&shares[&2]));
    assert_eq!(
        hosts(&unlock(&made.vault, &one, &two).unwrap(), &made.vault, &log),
        ["site1.com"]
    );

    // The code, with either device.
    let qr = seal_emergency_key(&shares[&4], PASS.into(), "main".into()).unwrap();
    assert_eq!(qr.len(), 332);
    let key = EmergencyKey::open(qr, PASS.into()).unwrap();
    for device in [&one, &two] {
        let four = key.share_for(device).unwrap();
        assert_eq!(four.device_id(), 4);
        assert!(unlock(&made.vault, device, &four).is_ok());
    }
    // The picture key, with a device that keeps the sealed share.
    let picture = HiddenPicture::new();
    let two = saved(&two.with_sealed_key(picture.seal(&shares[&4]).unwrap()));
    let four = hidden(&picture).share_for(&two).unwrap();
    assert!(unlock(&made.vault, &two, &four).is_ok());
    // One share alone, twice, opens nothing.
    assert!(unlock(&made.vault, &two, &two).is_err());

    // Add device: 1 and 2 reshare to 1, 2 and 3, which voids the key.
    let three = reshare_to(&[&one, &two], &MEMBERS, reshare_finalize);
    let u = unlock(&made.vault, &three[&2], &three[&3]).unwrap();
    assert_eq!(hosts(&u, &made.vault, &log), ["site1.com"]);
    assert!(key.share_for(&three[&1]).is_err());

    // A lost device: the other and the key bring in a replacement.
    let four = key.share_for(&one).unwrap();
    let back = reshare_to(&[&one, &four], &MEMBERS, reshare_finalize);
    assert!(unlock(&made.vault, &back[&2], &back[&3]).is_ok());
}

#[test]
fn a_new_one_device_vault_is_version_3_and_restores_from_its_code_and_key() {
    let context = b"one".to_vec();
    let shares = set_up(
        vulti_core::emergency::ONE_DEVICE_MEMBERS
            .iter()
            .map(|&id| SetupSession::one_device(id, context.clone()).unwrap())
            .collect(),
    );
    assert!(shares[&1].is_one_device());
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(5)).unwrap());

    // The picture key opens share 5, which the device and the code keep sealed.
    let picture = HiddenPicture::new();
    let sealed = picture.seal(&shares[&5]).unwrap();
    let device = saved(&shares[&1].with_sealed_key(sealed.clone()));
    let code =
        seal_emergency_code(&shares[&4], sealed.clone(), PASS.into(), "main".into()).unwrap();
    assert!(is_emergency_key(code.clone()));
    let decoy = decoy_emergency_code(1, PASS.into(), "main".into()).unwrap();
    assert_eq!(decoy.len(), code.len());
    assert!(EmergencyKey::open(decoy, PASS.into()).is_ok());
    // Only share 4 goes in a code, with a whole sealed share.
    assert!(seal_emergency_code(&shares[&5], sealed, PASS.into(), "main".into()).is_err());
    assert!(seal_emergency_code(
        &shares[&4],
        emergency_decoy_sealed()[..40].to_vec(),
        PASS.into(),
        "main".into()
    )
    .is_err());

    // Every day: the device and the key. Its backup: the device and the code.
    let key = hidden(&picture);
    let five = key.share_for(&device).unwrap();
    assert_eq!(five.device_id(), 5);
    let u = unlock(&made.vault, &device, &five).unwrap();
    assert_eq!(hosts(&u, &made.vault, &log), ["site5.com"]);
    let opened = EmergencyKey::open(code.clone(), PASS.into()).unwrap();
    assert!(EmergencyKey::open(code, "another passphrase".into()).is_err());
    let four = opened.share_for(&device).unwrap();
    assert_eq!(four.device_id(), 4);
    assert!(unlock(&made.vault, &device, &four).is_ok());

    // The device is lost: a backup, the code and the key, in either order.
    let head = u
        .backup_header(&made.vault, &device, &log, vec![], true, 12)
        .unwrap();
    for (a, b) in [(&opened, &key), (&key, &opened)] {
        let Ok(r) = restore_unlock(head.clone(), a, b) else {
            panic!("the code and the key restore the backup");
        };
        assert_eq!((r.key.device_id(), r.spare.device_id()), (4, 5));
        assert_eq!(r.vault.to_bytes().unwrap(), made.vault.to_bytes().unwrap());
        let backup = r.unlocked.open_backup(&r.vault, head.clone()).unwrap();
        assert_eq!(hosts(&r.unlocked, &r.vault, &backup.log), ["site5.com"]);
    }
    // Two pictures are not a pair; another picture does not open the code's share.
    assert!(restore_unlock(head.clone(), &key, &key).is_err());
    assert!(restore_unlock(head.clone(), &opened, &hidden(&HiddenPicture::new())).is_err());

    // The new device takes id 1: the keys reshare to 1, 4 and 5, and the old
    // code and key stop working with it.
    let Ok(r) = restore_unlock(head, &opened, &key) else {
        panic!("restores");
    };
    let new = reshare_to(
        &[&r.key, &r.spare],
        &vulti_core::emergency::ONE_DEVICE_MEMBERS,
        new_keys_finalize,
    );
    assert!(new[&1].is_one_device());
    let u = unlock(&r.vault, &new[&1], &new[&4]).unwrap();
    assert_eq!(hosts(&u, &r.vault, &log), ["site5.com"]);
    assert!(opened.share_for(&new[&1]).is_err());

    // Add device: the device and one key reshare to a two-device vault's
    // members, 1, 2 and a new 4.
    let two = reshare_to(
        &[&new[&1], &new[&5]],
        &TWO_DEVICE_MEMBERS,
        add_device_finalize,
    );
    assert_eq!(two[&1].members(), [1, 2, 4]);
    assert!(unlock(&r.vault, &two[&1], &two[&2]).is_ok());
    assert!(unlock(&r.vault, &two[&2], &two[&4]).is_ok());
}

#[test]
fn another_vaults_keys_do_not_restore_a_backup() {
    let context = b"mixed".to_vec();
    let one_device = || {
        set_up(
            vulti_core::emergency::ONE_DEVICE_MEMBERS
                .iter()
                .map(|&id| {
                    SetupSession::make(
                        id,
                        context.clone(),
                        &vulti_core::emergency::ONE_DEVICE_MEMBERS,
                    )
                    .unwrap()
                })
                .collect(),
        )
    };
    let (new, old) = (one_device(), one_device());
    let made = create_vault_unlocked(&new[&1]).unwrap();
    let head = made
        .unlocked
        .backup_header(&made.vault, &new[&1], &VaultLog::new(), vec![], true, 1)
        .unwrap();
    let key = |shares: &BTreeMap<u8, Arc<KeyShare>>, id: u8| {
        let qr = seal_emergency_key(&shares[&id], PASS.into(), "main".into()).unwrap();
        EmergencyKey::open(qr, PASS.into()).unwrap()
    };
    assert!(restore_unlock(head.clone(), &key(&new, 4), &key(&new, 5)).is_ok());
    assert!(restore_unlock(head.clone(), &key(&old, 4), &key(&old, 5)).is_err());
    assert!(restore_unlock(head, &key(&new, 4), &key(&old, 5)).is_err());
}

/// A co-signer through the bindings (SPEC.md 6.35): devices 1 and 2 enroll
/// it, it is saved and loaded as a device would, it answers only for the
/// vault's own challenge, device 3 opens with it, and its code piece
/// joins device 3's.
#[test]
fn a_cosigner_is_enrolled_and_helps_a_device_unlock_and_show_a_code() {
    let shares = setup();
    let made = create_vault_unlocked(&shares[&1]).unwrap();
    let log = VaultLog::new();
    log.add(made.unlocked.seal_entry(&made.vault, login(1)).unwrap());
    let vault = Vault::from_bytes(made.vault.to_bytes().unwrap()).unwrap();
    let decoy = made.unlocked.create_decoy(&shares[&1]).unwrap();

    let id = next_cosigner_id(&shares[&1]).unwrap();
    assert_eq!(id, cosigner_first_id());
    let seed = new_enroll_seed();
    let parts = vec![
        enroll_part(&saved(&shares[&1]), vec![1, 2], id, seed.clone()).unwrap(),
        enroll_part(&saved(&shares[&2]), vec![1, 2], id, seed).unwrap(),
    ];
    let watch = enroll_cosigner(id, shares[&1].public_shares().unwrap(), parts).unwrap();
    assert_eq!(watch.vault_public_key(), shares[&1].vault_public_key());
    assert_eq!(watch.members(), vec![1, 2, 3], "a co-signer is no member");
    let watch = saved(&watch);
    assert_eq!(watch.device_id(), 6);

    // The co-signer answers the real and the decoy challenge, nothing else.
    let allowed = vec![
        vault.unlock_challenge().unwrap(),
        decoy.unlock_challenge().unwrap(),
    ];
    assert!(cosign_unlock(&watch, decoy.unlock_challenge().unwrap(), allowed.clone()).is_ok());
    let stranger = create_vault_unlocked(&setup()[&1]).unwrap().vault;
    assert!(cosign_unlock(
        &watch,
        stranger.unlock_challenge().unwrap(),
        allowed.clone()
    )
    .is_err());
    // A member's share is not a co-signer's.
    assert!(cosign_unlock(
        &shares[&3],
        vault.unlock_challenge().unwrap(),
        allowed.clone()
    )
    .is_err());

    // Device 3 learns of it and opens the vault with its answer alone.
    let three = saved(&share_with_cosigner(&shares[&3], id).unwrap());
    assert_eq!(share_cosigners(&three), vec![6]);
    let c = vault.unlock_challenge().unwrap();
    let answer = cosign_unlock(&watch, c.clone(), allowed).unwrap();
    let u = vault
        .unlock(
            three.public_shares().unwrap(),
            vec![three.partial_unlock(c.clone()).unwrap(), answer.clone()],
        )
        .unwrap();
    assert_eq!(hosts(&u, &vault, &log), ["site1.com"]);
    // Without it in its shares, a device refuses the same answer.
    let plain = share_without_cosigner(&three, id);
    assert!(vault
        .unlock(
            plain.public_shares().unwrap(),
            vec![plain.partial_unlock(c.clone()).unwrap(), answer],
        )
        .is_err());

    // Only an open session of this vault makes the proof, for that request alone.
    let proof = u.cosign_proof(b"request".to_vec());
    assert!(u.cosign_proof_ok(b"request".to_vec(), proof.clone()));
    assert!(!u.cosign_proof_ok(b"another".to_vec(), proof.clone()));
    assert!(!u.cosign_proof_ok(b"request".to_vec(), vec![]));
    let elsewhere = create_vault_unlocked(&setup()[&1]).unwrap().unlocked;
    assert!(!elsewhere.cosign_proof_ok(b"request".to_vec(), proof));

    // A code: the co-signer's piece and device 3's give the whole code.
    let mut e = login(2);
    e.totp = Some(totp_from_secret("JBSWY3DPEHPK3PXP".into(), "Bank".into(), "al".into()).unwrap());
    let pieces = u.cosigner_pieces(vec![e.clone()], id).unwrap();
    assert_eq!(pieces.len(), 1);
    assert_eq!(pieces[0].entry_id, e.id);
    assert!(pieces[0].piece.issuer.is_empty() && pieces[0].piece.account.is_empty());
    let mine = u.code_pieces(vec![e.clone()], 3).unwrap()[0]
        .totp
        .clone()
        .unwrap();
    let joined = totp_join(mine, pieces[0].piece.clone()).unwrap();
    assert_eq!(joined.secret, e.totp.unwrap().secret);
}
