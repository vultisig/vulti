use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::pairing::{Initiator, Offer, Purpose, SoftwareIdentity};
use vulti_core::quick::SoftwareDeviceKey;
use vulti_core::share::{open_with_device, seal_to_device, UnsyncedNote};
use vulti_core::sharing::{dkg_deal, dkg_finalize};
use vulti_core::sync::{accepted_entry_id, VaultLog};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, VaultPublic};
use vulti_core::{Error, Scalar};

#[test]
fn only_the_member_device_opens_what_was_sealed_to_it() {
    // Many keys, so both signs of the shared point's y are met.
    for i in 0..24u8 {
        let member = SoftwareDeviceKey::generate(&mut OsRng);
        let public = member.public_key().unwrap();
        let text = vec![i; 300 + i as usize];
        let sealed = seal_to_device(&public, &text, &mut OsRng).unwrap();
        assert!(!sealed.windows(16).any(|w| w == &text[..16]), "ciphertext");
        assert_eq!(open_with_device(&member, &public, &sealed).unwrap(), text);

        let other = SoftwareDeviceKey::generate(&mut OsRng);
        assert_eq!(open_with_device(&other, &other.public_key().unwrap(), &sealed), Err(Error::Decrypt));
        // The right key but the wrong public half named as recipient.
        assert_eq!(open_with_device(&member, &other.public_key().unwrap(), &sealed), Err(Error::Decrypt));
        let mut bad = sealed.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert_eq!(open_with_device(&member, &public, &bad), Err(Error::Decrypt));
        assert!(open_with_device(&member, &public, &sealed[..20]).is_err());
    }
}

#[test]
fn an_unsynced_note_opens_only_on_its_device_and_is_nothing_else() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let public = device.public_key().unwrap();
    let note = UnsyncedNote { site: "bank.example".into(), username: "alice".into(), kind: "edit".into(), at: 1234 };
    let sealed = note.seal(&public, &mut OsRng).unwrap();
    assert!(!sealed.windows(12).any(|w| w == b"bank.example"), "ciphertext");
    assert_eq!(UnsyncedNote::open(&device, &public, &sealed).unwrap(), note);

    // The length says nothing about the site's name.
    let long = UnsyncedNote { site: "a-much-longer-name.bank.example".into(), username: String::new(), ..note.clone() };
    assert_eq!(long.seal(&public, &mut OsRng).unwrap().len(), sealed.len());
    let huge = UnsyncedNote { site: "s".repeat(700), ..note.clone() };
    let sealed_huge = huge.seal(&public, &mut OsRng).unwrap();
    assert_eq!(UnsyncedNote::open(&device, &public, &sealed_huge).unwrap(), huge);

    let other = SoftwareDeviceKey::generate(&mut OsRng);
    assert_eq!(UnsyncedNote::open(&other, &other.public_key().unwrap(), &sealed), Err(Error::Decrypt));
    let mut bad = sealed.clone();
    *bad.last_mut().unwrap() ^= 1;
    assert_eq!(UnsyncedNote::open(&device, &public, &bad), Err(Error::Decrypt));

    // Something else sealed to the same key (a share package is JSON too)
    // is not a note, and a note without its tag or of a later version is refused.
    for plain in [
        r#"{"v":1,"vault":"00","roster":{},"from":"Mac","member":"m1","seq":5,"logins":[]}"#,
        r#"{"v":1,"site":"bank.example","username":"alice","kind":"edit","at":1234}"#,
        r#"{"t":"vulti/other","v":1,"site":"bank.example","username":"alice","kind":"edit","at":1234}"#,
        r#"{"t":"vulti/unsynced","v":2,"site":"bank.example","username":"alice","kind":"edit","at":1234}"#,
    ] {
        let sealed = seal_to_device(&public, plain.as_bytes(), &mut OsRng).unwrap();
        assert_eq!(UnsyncedNote::open(&device, &public, &sealed), Err(Error::Malformed), "{plain}");
    }
}

#[test]
fn a_share_offer_keeps_its_purpose() {
    let id = SoftwareIdentity::generate(&mut OsRng);
    let offer = Initiator::new(Purpose::Share, &id, &mut OsRng).unwrap().offer().clone();
    let back = Offer::from_qr(&offer.to_qr()).unwrap();
    assert_eq!(back.purpose, Purpose::Share);
    assert_ne!(back.purpose, Purpose::Pair);
}

#[test]
fn the_id_of_an_accepted_proposal_is_known_before_it_is_accepted() {
    let m = [1u8, 2, 3];
    let dealt: Vec<_> = m.iter().map(|&i| dkg_deal(i, 2, b"t", &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let shares: Vec<_> = m
        .iter()
        .map(|&me| {
            let s: BTreeMap<u8, Scalar> =
                dealt.iter().zip(m).map(|((sec, _), d)| (d, sec.share_for(me).unwrap())).collect();
            dkg_finalize(me, 2, &m, b"t", &dealings, &s).unwrap()
        })
        .collect();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let partials =
        [partial_unlock(&shares[0], &ch, &mut OsRng).unwrap(), partial_unlock(&shares[1], &ch, &mut OsRng).unwrap()];
    let unlocked = vault.unlock(&shares[0].public, &partials).unwrap();

    // A member saves a login the way any locked device does.
    let entry = Entry {
        login_url: None,
        id: "whatever-the-member-chose".into(),
        host: "shop.example".into(),
        username: "kim".into(),
        password: "pw".into(),
        notes: String::new(),
        quick: true,
        created_at: 5,
        updated_at: 5,
        deleted: false,
        file: None,
        totp: None,
        edit_of: None,
        passkey: None,
        password_history: Vec::new(),
        item: None,
    };
    let sealed = vault.seal_entry(&entry, &mut OsRng).unwrap();
    let expected = accepted_entry_id(&sealed);
    let mut log = VaultLog::default();
    assert!(log.add(&sealed));
    let got = unlocked.reconcile(&vault, &mut log, 1000, &mut OsRng).unwrap();
    assert_eq!(got.accepted, 1);
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].id, expected);
    assert_eq!(got.entries[0].host, "shop.example");
}
