//! The emergency key (docs/SPEC.md 6.18): a fourth share made by a reshare
//! of all three devices, kept offline under a passphrase.

use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::emergency::{
    decoy_emergency_key, export_members, is_emergency_key, open_emergency_key, seal_emergency_key, EMERGENCY_ID,
    EXPORT_MEMBERS,
};
use vulti_core::sharing::{dkg_deal, dkg_finalize, reshare_deal, reshare_finalize, KeyShare};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, VaultPublic};
use vulti_core::{Error, Scalar};

const MEMBERS: [u8; 3] = [1, 2, 3];
const PASS: &str = "  tulip harbour 1987  ";

fn run_dkg() -> Vec<KeyShare> {
    let dealt: Vec<_> = MEMBERS.iter().map(|&m| dkg_deal(m, 2, b"ctx", &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    MEMBERS
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> =
                dealt.iter().zip(MEMBERS).map(|((s, _), d)| (d, s.share_for(me).unwrap())).collect();
            dkg_finalize(me, 2, &MEMBERS, b"ctx", &dealings, &shares).unwrap()
        })
        .collect()
}

/// A reshare by `dealers` (current shares) to `members`; returns the new
/// share of every member, by id.
fn reshare(dealers: &[&KeyShare], members: &[u8]) -> BTreeMap<u8, KeyShare> {
    let ids: Vec<u8> = dealers.iter().map(|s| s.id).collect();
    let dealt: Vec<_> = dealers.iter().map(|s| reshare_deal(s, &ids, 2, &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> =
                dealt.iter().zip(&ids).map(|((s, _), d)| (*d, s.share_for(me).unwrap())).collect();
            (me, reshare_finalize(me, &dealers[0].public, &ids, 2, members, &dealings, &shares).unwrap())
        })
        .collect()
}

/// Export: all three devices deal, to 1, 2, 3 and the emergency key.
fn export(devices: &[KeyShare]) -> (Vec<KeyShare>, KeyShare) {
    let mut all = reshare(&devices.iter().collect::<Vec<_>>(), &EXPORT_MEMBERS);
    let key = all.remove(&EMERGENCY_ID).unwrap();
    (all.into_values().collect(), key)
}

fn entry() -> Entry {
    Entry {
        login_url: None,
        password_history: Vec::new(),
        passkey: None,
        item: None,
        id: "e1".into(),
        host: "bank.com".into(),
        username: "alice".into(),
        password: "pw".into(),
        notes: String::new(),
        quick: true,
        created_at: 1,
        updated_at: 1,
        deleted: false,
        file: None,
        totp: None,
        edit_of: None,
    }
}

fn opens(vault: &VaultPublic, a: &KeyShare, b: &KeyShare, sealed: &[u8]) -> vulti_core::Result<Entry> {
    let r = vault.unlock_challenge()?;
    let parts = [partial_unlock(a, &r, &mut OsRng)?, partial_unlock(b, &r, &mut OsRng)?];
    vault.unlock(&a.public, &parts)?.open_entry(sealed)
}

#[test]
fn the_key_and_any_one_device_open_the_vault_and_the_key_alone_does_not() {
    let old = run_dkg();
    let vault = VaultPublic::create(&old[0].public.group_public, &mut OsRng).unwrap();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (devices, key) = export(&old);
    assert!(devices.iter().all(|d| d.public.epoch == 1 && d.public.verification_shares.len() == 4));
    assert_eq!(devices[0].public.group_public, old[0].public.group_public);

    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    assert!(qr.starts_with("VULTIK1:") && qr.len() == 172, "fits an alphanumeric QR: {} characters", qr.len());
    assert!(qr[8..].chars().all(|c| c.is_ascii_hexdigit() && !c.is_ascii_lowercase()));
    assert!(is_emergency_key(&qr) && !is_emergency_key("VULTI1:00") && !is_emergency_key(&qr[..100]));
    let json = serde_json::to_vec(&key).unwrap();
    assert!(json.len() > 3 * qr.len(), "a whole KeyShare ({} bytes) would not be what the QR holds", json.len());

    // The passphrase is needed (trimmed), and nothing in the QR is in the clear.
    assert_eq!(open_emergency_key(&qr, "tulip harbour 1986").err(), Some(Error::Decrypt));
    let opened = open_emergency_key(&qr, "tulip harbour 1987").unwrap();

    // With each one device: the vault opens.
    for d in &devices {
        let k = opened.share_for(d).unwrap();
        assert_eq!(k.id, EMERGENCY_ID);
        assert_eq!(opens(&vault, d, &k, &sealed).unwrap().password, "pw");
    }
    // The key alone is one share: not enough.
    let k = opened.share_for(&devices[0]).unwrap();
    let r = vault.unlock_challenge().unwrap();
    let alone = [partial_unlock(&k, &r, &mut OsRng).unwrap()];
    assert!(matches!(vault.unlock(&k.public, &alone).err(), Some(Error::NotEnoughDevices { .. })));
    // Nor twice over.
    let twice = [alone[0].clone(), partial_unlock(&k, &r, &mut OsRng).unwrap()];
    assert_eq!(vault.unlock(&k.public, &twice).err(), Some(Error::BadDeviceId));
    // Too short a passphrase is refused when sealing.
    assert_eq!(seal_emergency_key(&key, " short  ", &mut OsRng).err(), Some(Error::BadPassphrase));
    // Only the emergency share can be exported.
    assert_eq!(seal_emergency_key(&devices[0], PASS, &mut OsRng).err(), Some(Error::BadDeviceId));
}

#[test]
fn a_second_export_revokes_the_first() {
    let old = run_dkg();
    let vault = VaultPublic::create(&old[0].public.group_public, &mut OsRng).unwrap();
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
    let old = run_dkg();
    let vault = VaultPublic::create(&old[0].public.group_public, &mut OsRng).unwrap();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (devices, key) = export(&old);
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    // Devices 1 and 3 are lost. Device 2 and the key reshare to 1, 2, 3; the
    // new device takes id 1, id 3's new share is dropped.
    let survivor = &devices[1];
    let k = open_emergency_key(&qr, PASS).unwrap().share_for(survivor).unwrap();
    let new = reshare(&[survivor, &k], &MEMBERS);
    assert!(new.values().all(|s| s.public.epoch == 2 && s.public.verification_shares.len() == 3));
    assert!(opens(&vault, &new[&2], &new[&1], &sealed).is_ok());
    // The key is spent, and the lost devices' shares are dead.
    assert_eq!(open_emergency_key(&qr, PASS).unwrap().share_for(&new[&2]).err(), Some(Error::EpochMismatch));
    assert!(opens(&vault, &new[&2], &devices[0], &sealed).is_err());
    assert!(opens(&vault, &new[&1], &devices[2], &sealed).is_err());
}

#[test]
fn add_device_revokes_the_key() {
    let old = run_dkg();
    let (devices, key) = export(&old);
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let after = reshare(&[&devices[0], &devices[1]], &MEMBERS);
    let opened = open_emergency_key(&qr, PASS).unwrap();
    assert!(after.values().all(|d| opened.share_for(d).err() == Some(Error::EpochMismatch)));
}

#[test]
fn the_decoy_key_looks_the_same_and_opens_nothing() {
    let old = run_dkg();
    let (devices, key) = export(&old);
    let real = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let fake = decoy_emergency_key(devices[0].public.epoch, PASS, &mut OsRng).unwrap();
    assert_eq!(real.len(), fake.len());
    assert!(is_emergency_key(&fake));
    assert_eq!(open_emergency_key(&fake, "wrong passphrase").err(), Some(Error::Decrypt));
    let opened = open_emergency_key(&fake, PASS).unwrap();
    assert_eq!(opened.epoch, devices[0].public.epoch);
    assert_eq!(opened.share_for(&devices[0]).err(), Some(Error::EpochMismatch));
    // A vault that never exported has no share 4 to match.
    let k = open_emergency_key(&real, PASS).unwrap();
    assert_eq!(k.share_for(&old[0]).err(), Some(Error::EpochMismatch));
}

// ------------------------------------------------------------ two devices (6.21)

/// Two-device setup: the host deals for itself and for the key; members 1, 2 and 4.
fn run_two_device_dkg() -> BTreeMap<u8, KeyShare> {
    const TWO: [u8; 3] = [1, 2, EMERGENCY_ID];
    let dealt: Vec<_> = TWO.iter().map(|&m| dkg_deal(m, 2, b"ctx2", &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    TWO.iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> =
                dealt.iter().zip(TWO).map(|((s, _), d)| (d, s.share_for(me).unwrap())).collect();
            (me, dkg_finalize(me, 2, &TWO, b"ctx2", &dealings, &shares).unwrap())
        })
        .collect()
}

#[test]
fn export_members_are_the_devices_and_the_key() {
    assert_eq!(export_members(&[1, 2, 3]), EXPORT_MEMBERS.to_vec());
    assert_eq!(export_members(&[2, 1]), vec![1, 2, 4]);
    assert_eq!(export_members(&[1, 3, 4]), vec![1, 3, 4]);
}

#[test]
fn a_two_device_vault_opens_with_both_devices_or_either_one_and_its_key() {
    let mut all = run_two_device_dkg();
    let key = all.remove(&EMERGENCY_ID).unwrap();
    let (a, b) = (&all[&1], &all[&2]);
    assert_eq!(a.public.verification_shares.keys().copied().collect::<Vec<_>>(), vec![1, 2, 4]);
    let vault = VaultPublic::create(&a.public.group_public, &mut OsRng).unwrap();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    assert!(opens(&vault, a, b, &sealed).is_ok());

    // The key, as made at setup (epoch 0), opens with either device.
    let qr = seal_emergency_key(&key, PASS, &mut OsRng).unwrap();
    let opened = open_emergency_key(&qr, PASS).unwrap();
    for d in [a, b] {
        assert_eq!(opens(&vault, d, &opened.share_for(d).unwrap(), &sealed).unwrap().password, "pw");
    }

    // A new export with both devices deals to 1, 2 and 4 and revokes the first key.
    let mut next = reshare(&[a, b], &export_members(&[1, 2]));
    let key2 = next.remove(&EMERGENCY_ID).unwrap();
    assert!(next.values().all(|d| d.public.epoch == 1 && d.public.verification_shares.len() == 3));
    assert!(next.values().all(|d| opened.share_for(d).err() == Some(Error::EpochMismatch)));
    let qr2 = seal_emergency_key(&key2, PASS, &mut OsRng).unwrap();
    let opened2 = open_emergency_key(&qr2, PASS).unwrap();
    assert!(opens(&vault, &next[&2], &opened2.share_for(&next[&2]).unwrap(), &sealed).is_ok());

    // Device 2 is lost: device 1 and the key bring in a new phone (Add
    // device with the key, to 1, 2 and 3); then a new export with the two
    // makes it a two-device vault with a key again.
    let k = opened2.share_for(&next[&1]).unwrap();
    let recovered = reshare(&[&next[&1], &k], &MEMBERS);
    assert!(opens(&vault, &recovered[&1], &recovered[&2], &sealed).is_ok());
    assert!(recovered.values().all(|d| opened2.share_for(d).err() == Some(Error::EpochMismatch)));
    let mut again = reshare(&[&recovered[&1], &recovered[&2]], &export_members(&[1, 2]));
    let key3 = again.remove(&EMERGENCY_ID).unwrap();
    assert_eq!(again[&1].public.verification_shares.keys().copied().collect::<Vec<_>>(), vec![1, 2, 4]);
    assert!(opens(&vault, &again[&1], &key3, &sealed).is_ok());

    // Adding a third device (the two to 1, 2, 3) makes it a three-device
    // vault and revokes the key.
    let three = reshare(&[&again[&1], &again[&2]], &MEMBERS);
    assert!(opens(&vault, &three[&3], &three[&1], &sealed).is_ok());
    let opened3 = open_emergency_key(&seal_emergency_key(&key3, PASS, &mut OsRng).unwrap(), PASS).unwrap();
    assert!(three.values().all(|d| opened3.share_for(d).err() == Some(Error::EpochMismatch)));
}

// ------------------------------------------------------------ the picture

#[test]
fn the_picture_and_one_device_open_the_vault_with_no_passphrase() {
    use rand_core::RngCore;
    use vulti_core::emergency::{open_picture, PictureKey};
    let old = run_dkg();
    let vault = VaultPublic::create(&old[0].public.group_public, &mut OsRng).unwrap();
    let sealed = vault.seal_entry(&entry(), &mut OsRng).unwrap();
    let (devices, key) = export(&old);
    let picture = PictureKey::from_share(&key).unwrap();
    let px = picture.render(OsRng.next_u64(), 900);
    let opened = open_picture(&px, 900, 900).expect("the picture holds the key");
    for d in &devices {
        let k = opened.share_for(d).unwrap();
        assert_eq!(opens(&vault, d, &k, &sealed).unwrap().password, "pw");
    }
    // Another picture of the same key ("Another") opens the same way.
    let again = picture.render(OsRng.next_u64(), 900);
    assert_ne!(px, again);
    assert!(open_picture(&again, 900, 900).unwrap().share_for(&devices[1]).is_ok());
    // Only the emergency share can be drawn.
    assert_eq!(PictureKey::from_share(&devices[0]).err(), Some(Error::BadDeviceId));

    // A second export revokes the first picture.
    let (second, key2) = export(&devices);
    for d in &second {
        assert_eq!(opened.share_for(d).err(), Some(Error::EpochMismatch));
    }
    let px2 = PictureKey::from_share(&key2).unwrap().render(OsRng.next_u64(), 900);
    let new = open_picture(&px2, 900, 900).unwrap();
    assert!(opens(&vault, &second[2], &new.share_for(&second[2]).unwrap(), &sealed).is_ok());

    // The decoy's picture reads as a key of the same kind and opens nothing.
    let decoy = PictureKey::decoy(second[0].public.epoch, &mut OsRng).render(OsRng.next_u64(), 900);
    let d = open_picture(&decoy, 900, 900).expect("reads like any picture");
    for s in &second {
        assert_eq!(d.share_for(s).err(), Some(Error::EpochMismatch));
    }
    // An image with no key in it: nothing.
    assert!(open_picture(&vec![200u8; 900 * 900 * 4], 900, 900).is_none());
}
