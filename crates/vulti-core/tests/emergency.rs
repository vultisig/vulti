//! The emergency key (docs/SPEC.md 6.18): a fourth share made by a reshare
//! of all three devices, kept offline under a passphrase.

mod common;

use common::{dkg_k, login, reshare, MEMBERS};
use std::collections::BTreeMap;
use vulti_core::emergency::{
    decoy_emergency_key, export_members, is_emergency_key, open_emergency_key, seal_emergency_key,
    EMERGENCY_ID, EXPORT_MEMBERS,
};
use vulti_core::rng::OsRng;
use vulti_core::sharing::KeyShare;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};
use vulti_core::Error;

const PASS: &str = "  tulip harbour 1987  ";

/// Export: all three devices deal, to 1, 2, 3 and the emergency key.
fn export(devices: &[KeyShare]) -> (Vec<KeyShare>, KeyShare) {
    let mut all = reshare(&devices.iter().collect::<Vec<_>>(), &EXPORT_MEMBERS);
    let key = all.remove(&EMERGENCY_ID).unwrap();
    (all.into_values().collect(), key)
}

fn entry() -> Entry {
    login("e1", "bank.com", "alice", "pw", 1)
}

fn opens(
    vault: &VaultPublic,
    a: &KeyShare,
    b: &KeyShare,
    sealed: &[u8],
) -> vulti_core::Result<Entry> {
    common::try_unlock(vault, a, b)?.open_entry(sealed)
}

/// The shares of a DKG among `members`, by id, and their vault.
fn dealt(members: &[u8]) -> (BTreeMap<u8, KeyShare>, VaultPublic, UnlockedVault) {
    let (shares, k) = dkg_k(members);
    let (vault, u) = common::create(&shares, &k);
    (shares.into_iter().map(|s| (s.id, s)).collect(), vault, u)
}

/// Three devices' shares and their vault.
fn three() -> (Vec<KeyShare>, VaultPublic) {
    let (shares, vault, _) = dealt(&MEMBERS);
    (shares.into_values().collect(), vault)
}

#[test]
fn the_key_and_any_one_device_open_the_vault_and_the_key_alone_does_not() {
    let (old, vault) = three();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (devices, key) = export(&old);
    assert!(devices
        .iter()
        .all(|d| d.public.epoch == 1 && d.public.verification_shares.len() == 4));
    assert_eq!(devices[0].public.group_public, old[0].public.group_public);

    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    assert!(
        qr.starts_with("VULTIK1:") && qr.len() == 332,
        "fits an alphanumeric QR: {} characters",
        qr.len()
    );
    assert!(qr[8..]
        .chars()
        .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_lowercase()));
    assert!(
        is_emergency_key(&qr) && !is_emergency_key("VULTI1:00") && !is_emergency_key(&qr[..100])
    );
    let json = serde_json::to_vec(&key).unwrap();
    assert!(
        json.len() > 3 * qr.len(),
        "a whole KeyShare ({} bytes) would not be what the QR holds",
        json.len()
    );

    // The passphrase is needed (trimmed), and nothing in the QR is in the clear.
    assert_eq!(
        open_emergency_key(&qr, "tulip harbour 1986").err(),
        Some(Error::Decrypt)
    );
    let opened = open_emergency_key(&qr, "tulip harbour 1987").unwrap();

    // With each one device: the vault opens.
    for d in &devices {
        let k = opened.share_for(d).unwrap();
        assert_eq!(k.id, EMERGENCY_ID);
        assert_eq!(opens(&vault, d, &k, &sealed).unwrap().password, "pw");
    }
    // The key alone is one share: not enough.
    let k = opened.share_for(&devices[0]).unwrap();
    let r = vault.challenge().unwrap();
    let k_j = (k.id, k.pq.unwrap());
    let alone = [partial_unlock(&k, &r, &mut OsRng).unwrap()];
    assert!(matches!(
        vault.unlock(&k.public, &alone, &[k_j]).err(),
        Some(Error::NotEnoughDevices { .. })
    ));
    // Nor twice over.
    let twice = [
        alone[0].clone(),
        partial_unlock(&k, &r, &mut OsRng).unwrap(),
    ];
    assert_eq!(
        vault.unlock(&k.public, &twice, &[k_j, k_j]).err(),
        Some(Error::BadDeviceId)
    );
    // Too short a passphrase is refused when sealing.
    assert_eq!(
        seal_emergency_key(&key, " short  ", &mut OsRng).err(),
        Some(Error::BadPassphrase)
    );
    // Only the emergency share can be exported.
    assert_eq!(
        seal_emergency_key(&devices[0], PASS, &mut OsRng).err(),
        Some(Error::BadDeviceId)
    );
}

#[test]
fn a_second_export_revokes_the_first() {
    let (old, vault) = three();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (first, key1) = export(&old);
    let qr1 = seal_emergency_key(&key1, PASS, &mut OsRng).unwrap();
    let (second, key2) = export(&first);
    let qr2 = seal_emergency_key(&key2, PASS, &mut OsRng).unwrap();
    assert_ne!(qr1, qr2);

    let old_key = open_emergency_key(&qr1, PASS).unwrap();
    for d in &second {
        assert_eq!(old_key.share_for(d).err(), Some(Error::EpochMismatch));
    }
    // Forced together anyway, the old share does not combine with a new one.
    let forced = KeyShare::clone(&key1);
    assert!(opens(&vault, &second[0], &forced, &sealed).is_err());
    // The new key works with every device.
    let new_key = open_emergency_key(&qr2, PASS).unwrap();
    for d in &second {
        assert!(opens(&vault, d, &new_key.share_for(d).unwrap(), &sealed).is_ok());
    }
}

#[test]
fn recovery_from_one_device_adds_a_new_one_and_spends_the_key() {
    let (old, vault) = three();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (devices, key) = export(&old);
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    // Devices 1 and 3 are lost. Device 2 and the key reshare to 1, 2, 3; the
    // new device takes id 1, id 3's new share is dropped.
    let survivor = &devices[1];
    let k = open_emergency_key(&qr, PASS)
        .unwrap()
        .share_for(survivor)
        .unwrap();
    let new = reshare(&[survivor, &k], &MEMBERS);
    assert!(new
        .values()
        .all(|s| s.public.epoch == 2 && s.public.verification_shares.len() == 3));
    assert!(opens(&vault, &new[&2], &new[&1], &sealed).is_ok());
    // The key is spent, and the lost devices' shares are dead.
    assert_eq!(
        open_emergency_key(&qr, PASS)
            .unwrap()
            .share_for(&new[&2])
            .err(),
        Some(Error::EpochMismatch)
    );
    assert!(opens(&vault, &new[&2], &devices[0], &sealed).is_err());
    assert!(opens(&vault, &new[&1], &devices[2], &sealed).is_err());
}

#[test]
fn add_device_revokes_the_key() {
    let (old, _) = three();
    let (devices, key) = export(&old);
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let after = reshare(&[&devices[0], &devices[1]], &MEMBERS);
    let opened = open_emergency_key(&qr, PASS).unwrap();
    assert!(after
        .values()
        .all(|d| opened.share_for(d).err() == Some(Error::EpochMismatch)));
}

#[test]
fn the_decoy_key_looks_the_same_and_opens_nothing() {
    let (old, _) = three();
    let (devices, key) = export(&old);
    let real = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let fake = decoy_emergency_key(devices[0].public.epoch, PASS, &mut OsRng).unwrap();
    assert_eq!(real.len(), fake.len());
    assert!(is_emergency_key(&fake));
    assert_eq!(
        open_emergency_key(&fake, "wrong passphrase").err(),
        Some(Error::Decrypt)
    );
    let opened = open_emergency_key(&fake, PASS).unwrap();
    assert_eq!(opened.epoch, devices[0].public.epoch);
    assert_eq!(
        opened.share_for(&devices[0]).err(),
        Some(Error::EpochMismatch)
    );
    // A vault that never exported has no share 4 to match.
    let k = open_emergency_key(&real, PASS).unwrap();
    assert_eq!(k.share_for(&old[0]).err(), Some(Error::EpochMismatch));
}

// ------------------------------------------------------------ two devices (6.21)

#[test]
fn export_members_are_the_devices_and_the_key() {
    assert_eq!(export_members(&[1, 2, 3]), EXPORT_MEMBERS.to_vec());
    assert_eq!(export_members(&[2, 1]), vec![1, 2, 4]);
    assert_eq!(export_members(&[1, 3, 4]), vec![1, 3, 4]);
}

#[test]
fn a_two_device_vault_opens_with_both_devices_or_either_one_and_its_key() {
    // Two-device setup: the host deals for itself and for the key; members
    // 1, 2 and 4.
    let (mut all, vault, _) = dealt(&[1, 2, EMERGENCY_ID]);
    let key = all.remove(&EMERGENCY_ID).unwrap();
    let (a, b) = (&all[&1], &all[&2]);
    assert_eq!(
        a.public
            .verification_shares
            .keys()
            .copied()
            .collect::<Vec<_>>(),
        vec![1, 2, 4]
    );
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    assert!(opens(&vault, a, b, &sealed).is_ok());

    // The key, as made at setup (epoch 0), opens with either device.
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let opened = open_emergency_key(&qr, PASS).unwrap();
    for d in [a, b] {
        assert_eq!(
            opens(&vault, d, &opened.share_for(d).unwrap(), &sealed)
                .unwrap()
                .password,
            "pw"
        );
    }

    // A new export with both devices deals to 1, 2 and 4 and revokes the first key.
    let mut next = reshare(&[a, b], &export_members(&[1, 2]));
    let key2 = next.remove(&EMERGENCY_ID).unwrap();
    assert!(next
        .values()
        .all(|d| d.public.epoch == 1 && d.public.verification_shares.len() == 3));
    assert!(next
        .values()
        .all(|d| opened.share_for(d).err() == Some(Error::EpochMismatch)));
    let qr2 = seal_emergency_key(&key2, PASS, &mut OsRng).unwrap();
    let opened2 = open_emergency_key(&qr2, PASS).unwrap();
    assert!(opens(
        &vault,
        &next[&2],
        &opened2.share_for(&next[&2]).unwrap(),
        &sealed
    )
    .is_ok());

    // Device 2 is lost: device 1 and the key bring in a new phone (Add
    // device with the key, to 1, 2 and 3); then a new export with the two
    // makes it a two-device vault with a key again.
    let k = opened2.share_for(&next[&1]).unwrap();
    let recovered = reshare(&[&next[&1], &k], &MEMBERS);
    assert!(opens(&vault, &recovered[&1], &recovered[&2], &sealed).is_ok());
    assert!(recovered
        .values()
        .all(|d| opened2.share_for(d).err() == Some(Error::EpochMismatch)));
    let mut again = reshare(&[&recovered[&1], &recovered[&2]], &export_members(&[1, 2]));
    let key3 = again.remove(&EMERGENCY_ID).unwrap();
    assert_eq!(
        again[&1]
            .public
            .verification_shares
            .keys()
            .copied()
            .collect::<Vec<_>>(),
        vec![1, 2, 4]
    );
    assert!(opens(&vault, &again[&1], &key3, &sealed).is_ok());

    // Adding a third device (the two to 1, 2, 3) makes it a three-device
    // vault and revokes the key.
    let three = reshare(&[&again[&1], &again[&2]], &MEMBERS);
    assert!(opens(&vault, &three[&3], &three[&1], &sealed).is_ok());
    let opened3 =
        open_emergency_key(&seal_emergency_key(&key3, PASS, &mut OsRng).unwrap(), PASS).unwrap();
    assert!(three
        .values()
        .all(|d| opened3.share_for(d).err() == Some(Error::EpochMismatch)));
}

// ------------------------------------------------------------ one device (6.27)

#[test]
fn a_one_device_vault_opens_with_its_device_and_either_key() {
    use vulti_core::emergency::{ONE_DEVICE_MEMBERS, SPARE_ID};
    // The device runs all three setup sessions itself: members 1, 4 and 5.
    let (mut all, vault, _) = dealt(&ONE_DEVICE_MEMBERS);
    let spare = all.remove(&SPARE_ID).unwrap();
    let key = all.remove(&EMERGENCY_ID).unwrap();
    let device = all.remove(&1).unwrap();
    assert_eq!(
        device
            .public
            .verification_shares
            .keys()
            .copied()
            .collect::<Vec<_>>(),
        ONE_DEVICE_MEMBERS.to_vec()
    );
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();

    // The QR code (4) and the second key (5) each open it with the device,
    // and each reads back as its own id.
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let from_qr = open_emergency_key(&qr, PASS)
        .unwrap()
        .share_for(&device)
        .unwrap();
    assert_eq!(from_qr.id, EMERGENCY_ID);
    let qr5 = seal_emergency_key(&spare, PASS, &mut OsRng).unwrap();
    let from_picture = open_emergency_key(&qr5, PASS)
        .unwrap()
        .share_for(&device)
        .unwrap();
    assert_eq!(from_picture.id, SPARE_ID);
    for k in [&from_qr, &from_picture] {
        assert_eq!(opens(&vault, &device, k, &sealed).unwrap().password, "pw");
    }
    // A key alone is one share; the code and the key are two.
    assert!(opens(&vault, &from_qr, &from_picture, &sealed).is_ok());

    // Add device with the second key: the device and key 5 deal to 1, 2
    // and 3; the new device takes 2. Both keys stop working.
    let up = reshare(&[&device, &from_picture], &MEMBERS);
    assert!(opens(&vault, &up[&1], &up[&2], &sealed).is_ok());
    let k4 = open_emergency_key(&qr, PASS).unwrap();
    let k5 = open_emergency_key(&qr5, PASS).unwrap();
    assert!(up
        .values()
        .all(|d| k4.share_for(d).err() == Some(Error::EpochMismatch)
            && k5.share_for(d).err() == Some(Error::EpochMismatch)));

    // Another vault's key matches neither id.
    let other = common::dkg(&ONE_DEVICE_MEMBERS);
    assert_eq!(k4.share_for(&other[0]).err(), Some(Error::EpochMismatch));
}

#[test]
fn new_keys_on_one_device_replace_both_old_keys() {
    use vulti_core::emergency::{ONE_DEVICE_MEMBERS, SPARE_ID};
    let (mut all, vault, _) = dealt(&ONE_DEVICE_MEMBERS);
    let device = all.remove(&1).unwrap();
    let qr = seal_emergency_key(&all[&EMERGENCY_ID], PASS, &mut OsRng).unwrap();
    let spare = seal_emergency_key(&all[&SPARE_ID], PASS, &mut OsRng).unwrap();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();

    // The QR code is lost: the device and the picture key deal to 1, 4 and 5.
    let k5 = open_emergency_key(&spare, PASS)
        .unwrap()
        .share_for(&device)
        .unwrap();
    let new = reshare(&[&device, &k5], &ONE_DEVICE_MEMBERS);
    assert!(new.values().all(|s| s.public.epoch == 1));
    assert_eq!(
        new[&1]
            .public
            .verification_shares
            .keys()
            .copied()
            .collect::<Vec<_>>(),
        ONE_DEVICE_MEMBERS.to_vec()
    );
    for k in [&new[&EMERGENCY_ID], &new[&SPARE_ID]] {
        assert!(opens(&vault, &new[&1], k, &sealed).is_ok());
    }
    for old in [&qr, &spare] {
        assert_eq!(
            open_emergency_key(old, PASS)
                .unwrap()
                .share_for(&new[&1])
                .err(),
            Some(Error::EpochMismatch)
        );
    }
}

#[test]
fn a_one_device_vault_restores_on_a_new_device_from_a_backup_and_both_keys() {
    use vulti_core::backup::{self, backup_public};
    use vulti_core::emergency::{restore_pair, ONE_DEVICE_MEMBERS, SPARE_ID};
    use vulti_core::sync::VaultLog;
    let (mut all, vault, u) = dealt(&ONE_DEVICE_MEMBERS);
    let (spare, key, device) = (
        all.remove(&SPARE_ID).unwrap(),
        all.remove(&EMERGENCY_ID).unwrap(),
        all.remove(&1).unwrap(),
    );
    let p = device.public.group_public;
    let mut log = VaultLog::default();
    common::save(&vault, &u, &mut log, &entry());
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let file = u
        .backup_header(&vault, &p, &log, &[], true, 12, &mut OsRng)
        .unwrap();
    let (head, _) = backup::split(&file).unwrap();
    // The vault opens as usual from its own backup.
    assert!(u.open_backup(&vault, head).is_ok());

    // The device is lost: the file and the code and the key are all there is.
    let public = backup_public(head).unwrap();
    assert_eq!(
        (public.p3, hex::encode(&public.wrapped_m)),
        (p, vault.wrapped_m.clone())
    );
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let qr5 = seal_emergency_key(&spare, PASS, &mut OsRng).unwrap();
    let a = open_emergency_key(&qr, PASS).unwrap();
    let b = open_emergency_key(&qr5, PASS).unwrap();
    for (x, y) in [(&a, &b), (&b, &a)] {
        let (k4, k5) = restore_pair(x, y, &p).unwrap();
        assert_eq!(
            (k4.id, k5.id),
            (EMERGENCY_ID, SPARE_ID),
            "either order gives 4 and 5"
        );
        assert_eq!(
            k4.public.verification_shares,
            device.public.verification_shares
        );
        let (v2, u2) = VaultPublic::restore(&k4, &k5, &public.wrapped_m, &mut OsRng).unwrap();
        assert_eq!(
            (&v2.entry3, &v2.retire_ec, &v2.retire_pq),
            (&vault.entry3, &vault.retire_ec, &vault.retire_pq)
        );
        let opened = u2.open_backup(&v2, head).unwrap();
        let mut fresh = VaultLog::default();
        u2.restore_backup(&v2, &mut fresh, &opened).unwrap();
        let got = u2
            .reconcile(&v2, &mut fresh, 20, &mut OsRng)
            .unwrap()
            .entries;
        assert_eq!(got.len(), 1);
        assert_eq!(got[0].password, "pw");
    }

    // Saved as id 1 after a local reshare from the keys to 1, 4 and 5: the
    // new shares open the vault, and the old keys stop working.
    let (k4, k5) = restore_pair(&a, &b, &p).unwrap();
    let up = reshare(&[&k4, &k5], &ONE_DEVICE_MEMBERS);
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    assert!(opens(&vault, &up[&1], &up[&4], &sealed).is_ok());
    assert_eq!(a.share_for(&up[&1]).err(), Some(Error::EpochMismatch));
    assert_eq!(b.share_for(&up[&1]).err(), Some(Error::EpochMismatch));

    // A new key with an old one: not a pair.
    let new4 = open_emergency_key(
        &seal_emergency_key(&up[&4], PASS, &mut OsRng).unwrap(),
        PASS,
    )
    .unwrap();
    assert_eq!(restore_pair(&new4, &b, &p).err(), Some(Error::NotAPair));
    // Another vault's keys, or this vault's keys with another's backup.
    let (other, ok) = dkg_k(&ONE_DEVICE_MEMBERS);
    let o4 = open_emergency_key(
        &seal_emergency_key(&other[1], PASS, &mut OsRng).unwrap(),
        PASS,
    )
    .unwrap();
    let o5 = open_emergency_key(
        &seal_emergency_key(&other[2], PASS, &mut OsRng).unwrap(),
        PASS,
    )
    .unwrap();
    assert_eq!(restore_pair(&o4, &o5, &p).err(), Some(Error::OtherVault));
    assert_eq!(
        restore_pair(&a, &b, &other[0].public.group_public).err(),
        Some(Error::OtherVault)
    );
    // Pairs of this vault's keys open only this vault's entry key.
    let (ov, _) = common::create(&other, &ok);
    assert_eq!(
        VaultPublic::restore(&k4, &k5, &hex::decode(&ov.wrapped_m).unwrap(), &mut OsRng).err(),
        Some(Error::OtherVault)
    );

    // The decoy's backup has the same threshold key and its own entry key,
    // and restores the same way (to the decoy's contents).
    let decoy = u.create_decoy(&p, &mut OsRng).unwrap();
    let du = u.open_decoy(&decoy).unwrap();
    let dfile = du
        .backup_header(&decoy, &p, &VaultLog::default(), &[], true, 12, &mut OsRng)
        .unwrap();
    let dhead = backup::split(&dfile).unwrap().0;
    assert_eq!(backup_public(dhead).unwrap().p3, p);
    assert_eq!(dhead.len(), head.len() - (file.len() - dfile.len()));
    let (dv, _) = VaultPublic::restore(
        &k4,
        &k5,
        &backup_public(dhead).unwrap().wrapped_m,
        &mut OsRng,
    )
    .unwrap();
    assert_eq!(dv.entry3, decoy.entry3);

    // The public part is bound to the header: swapping in the decoy's
    // wrapped secret makes the header refuse.
    let (h, d) = (vault.wrapped_m.clone(), decoy.wrapped_m.clone());
    let mut tampered = head.to_vec();
    let at = head
        .windows(h.len())
        .position(|w| w == h.as_bytes())
        .unwrap();
    tampered[at..at + h.len()].copy_from_slice(d.as_bytes());
    assert_eq!(
        u.open_backup(&vault, &tampered).err(),
        Some(Error::OtherVault)
    );

    // A version 1 backup (of a P-256 vault) is not read.
    let mut v1 = b"VULTIBAK".to_vec();
    v1.extend_from_slice(&1u32.to_be_bytes());
    v1.extend_from_slice(&64u32.to_be_bytes());
    v1.extend_from_slice(&[0u8; 64]);
    assert_eq!(backup_public(&v1).err(), Some(Error::BackupVersion));
}

// ------------------------------------------------------- hidden picture (6.18)

#[test]
fn the_hidden_key_opens_the_share_its_devices_keep() {
    use vulti_core::emergency::HiddenKey;
    let (old, vault) = three();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (mut devices, key) = export(&old);
    let k = HiddenKey::random(&mut OsRng);
    let locked = k.seal(&key, &mut OsRng).unwrap();
    assert_eq!(locked.len(), 145);
    // A device keeps nothing yet: the key opens nothing.
    assert_eq!(k.share_for(&devices[0]).err(), Some(Error::EpochMismatch));
    for d in devices.iter_mut() {
        d.sealed_key = Some(locked.clone());
    }
    for d in &devices {
        let share = k.share_for(d).unwrap();
        assert_eq!(opens(&vault, d, &share, &sealed).unwrap().password, "pw");
    }
    // Saved and read back, the sealed share stays; a share without one
    // saves as before.
    let back: KeyShare = serde_json::from_slice(&serde_json::to_vec(&devices[1]).unwrap()).unwrap();
    assert_eq!(back.sealed_key.as_deref(), Some(&locked[..]));
    assert!(!serde_json::to_string(&old[0])
        .unwrap()
        .contains("sealed_key"));
    // Another key (another picture, a decoy) opens nothing.
    let other = HiddenKey::random(&mut OsRng);
    assert_eq!(
        other.share_for(&devices[0]).err(),
        Some(Error::EpochMismatch)
    );
    // Only a key's share is sealed.
    assert_eq!(
        k.seal(&devices[0], &mut OsRng).err(),
        Some(Error::BadDeviceId)
    );
    // A second export makes shares with nothing sealed: the old picture is revoked.
    let (second, _) = export(&devices);
    assert!(second.iter().all(|d| d.sealed_key.is_none()));
    assert_eq!(k.share_for(&second[0]).err(), Some(Error::EpochMismatch));
}

#[test]
fn a_one_device_code_and_its_picture_restore_with_no_device() {
    use vulti_core::emergency::{
        decoy_emergency_code, restore_pair, seal_emergency_code, HiddenKey, ONE_DEVICE_MEMBERS,
        SPARE_ID,
    };
    let (mut all, vault, _) = dealt(&ONE_DEVICE_MEMBERS);
    let (spare, key, mut device) = (
        all.remove(&SPARE_ID).unwrap(),
        all.remove(&EMERGENCY_ID).unwrap(),
        all.remove(&1).unwrap(),
    );
    let p = device.public.group_public;
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let k = HiddenKey::random(&mut OsRng);
    let locked = k.seal(&spare, &mut OsRng).unwrap();
    device.sealed_key = Some(locked.clone());

    let code = seal_emergency_code(&key, &locked, PASS, &mut OsRng).unwrap();
    assert!(
        code.starts_with("VULTIK1:") && code.len() == 8 + 2 * (2 + 16 + 12 + 116 + 145 + 16),
        "{}",
        code.len()
    );
    assert!(is_emergency_key(&code));
    let decoy = decoy_emergency_code(1, PASS, &mut OsRng).unwrap();
    assert_eq!(decoy.len(), code.len());
    // With its passphrase the code gives share 4 and carries 5, sealed.
    let opened = open_emergency_key(&code, PASS).unwrap();
    assert_eq!(opened.spare.as_deref(), Some(&locked[..]));
    // Code and picture, no device.
    let five = k.spare_from(&opened).unwrap();
    let (k4, k5) = restore_pair(&opened, &five, &p).unwrap();
    assert_eq!((k4.id, k5.id), (EMERGENCY_ID, SPARE_ID));
    assert_eq!(opens(&vault, &k4, &k5, &sealed).unwrap().password, "pw");
    // Device and picture.
    let s5 = k.share_for(&device).unwrap();
    assert_eq!(s5.id, SPARE_ID);
    assert!(opens(&vault, &device, &s5, &sealed).is_ok());
    // Device and code, as before.
    let s4 = opened.share_for(&device).unwrap();
    assert!(opens(&vault, &device, &s4, &sealed).is_ok());
    // Another picture opens nothing in the code.
    let other = HiddenKey::random(&mut OsRng);
    assert_eq!(other.spare_from(&opened).err(), Some(Error::NotAPair));
    // An old code (no sealed share) has nothing for the picture.
    let old =
        open_emergency_key(&seal_emergency_key(&key, PASS, &mut OsRng).unwrap(), PASS).unwrap();
    assert!(old.spare.is_none());
    assert_eq!(k.spare_from(&old).err(), Some(Error::NotAPair));
    // Only share 4 goes in a code, with a well-formed sealed share.
    assert!(seal_emergency_code(&spare, &locked, PASS, &mut OsRng).is_err());
    assert!(seal_emergency_code(&key, &locked[..10], PASS, &mut OsRng).is_err());
}
