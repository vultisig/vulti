mod common;

use common::{login, setup};
use vulti_core::pairing::{Initiator, Offer, Purpose, SoftwareIdentity};
use vulti_core::quick::SoftwareDeviceKey;
use vulti_core::rng::OsRng;
use vulti_core::share::{open_with_device, seal_to_device, UnsyncedNote};
use vulti_core::sync::{accepted_save_id, VaultLog};
use vulti_core::Error;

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
        assert_eq!(
            open_with_device(&other, &other.public_key().unwrap(), &sealed),
            Err(Error::Decrypt)
        );
        // The right key but the wrong public half named as recipient.
        assert_eq!(
            open_with_device(&member, &other.public_key().unwrap(), &sealed),
            Err(Error::Decrypt)
        );
        let mut bad = sealed.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert_eq!(
            open_with_device(&member, &public, &bad),
            Err(Error::Decrypt)
        );
        assert!(open_with_device(&member, &public, &sealed[..20]).is_err());
    }
}

#[test]
fn an_unsynced_note_opens_only_on_its_device_and_is_nothing_else() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let public = device.public_key().unwrap();
    let note = UnsyncedNote {
        site: "bank.example".into(),
        username: "alice".into(),
        kind: "edit".into(),
        at: 1234,
        by: String::new(),
    };
    let sealed = note.seal(&public, &mut OsRng).unwrap();
    assert!(
        !sealed.windows(12).any(|w| w == b"bank.example"),
        "ciphertext"
    );
    assert_eq!(UnsyncedNote::open(&device, &public, &sealed).unwrap(), note);

    // The length says nothing about the site's name.
    let long = UnsyncedNote {
        site: "a-much-longer-name.bank.example".into(),
        username: String::new(),
        ..note.clone()
    };
    assert_eq!(long.seal(&public, &mut OsRng).unwrap().len(), sealed.len());
    let huge = UnsyncedNote {
        site: "s".repeat(700),
        ..note.clone()
    };
    let sealed_huge = huge.seal(&public, &mut OsRng).unwrap();
    assert_eq!(
        UnsyncedNote::open(&device, &public, &sealed_huge).unwrap(),
        huge
    );

    let other = SoftwareDeviceKey::generate(&mut OsRng);
    assert_eq!(
        UnsyncedNote::open(&other, &other.public_key().unwrap(), &sealed),
        Err(Error::Decrypt)
    );
    let mut bad = sealed.clone();
    *bad.last_mut().unwrap() ^= 1;
    assert_eq!(
        UnsyncedNote::open(&device, &public, &bad),
        Err(Error::Decrypt)
    );

    // Something else sealed to the same key (a share package is JSON too)
    // is not a note, and a note without its tag or of a later version is refused.
    for plain in [
        r#"{"v":1,"vault":"00","roster":{},"from":"Mac","member":"m1","seq":5,"logins":[]}"#,
        r#"{"v":1,"site":"bank.example","username":"alice","kind":"edit","at":1234}"#,
        r#"{"t":"vulti/other","v":1,"site":"bank.example","username":"alice","kind":"edit","at":1234}"#,
        r#"{"t":"vulti/unsynced","v":2,"site":"bank.example","username":"alice","kind":"edit","at":1234}"#,
    ] {
        let sealed = seal_to_device(&public, plain.as_bytes(), &mut OsRng).unwrap();
        assert_eq!(
            UnsyncedNote::open(&device, &public, &sealed),
            Err(Error::Malformed),
            "{plain}"
        );
    }
}

#[test]
fn a_file_note_round_trips_and_notes_of_any_kind_still_open() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let public = device.public_key().unwrap();
    // A file saved while locked: its label as the site, its file name as the username.
    let file = UnsyncedNote {
        site: "Passport scan".into(),
        username: "passport scan.pdf".into(),
        kind: "file".into(),
        at: 1_700_000_000,
        by: String::new(),
    };
    let sealed = file.seal(&public, &mut OsRng).unwrap();
    assert!(!sealed.windows(8).any(|w| w == b"assport "), "ciphertext");
    assert_eq!(UnsyncedNote::open(&device, &public, &sealed).unwrap(), file);
    // Still a version-1 note, as long as a login's: an earlier version
    // reads it (and lists its unknown kind as a saved change).
    let login = UnsyncedNote {
        site: "bank.example".into(),
        username: "alice".into(),
        kind: "add".into(),
        at: 1,
        by: String::new(),
    };
    assert_eq!(login.seal(&public, &mut OsRng).unwrap().len(), sealed.len());
    // With the device it happened on: it comes back, and a note without one is unchanged.
    let used = UnsyncedNote {
        kind: "used".into(),
        by: "Kitchen Mac".into(),
        ..login.clone()
    };
    let sealed_used = used.seal(&public, &mut OsRng).unwrap();
    assert_eq!(
        UnsyncedNote::open(&device, &public, &sealed_used).unwrap(),
        used
    );

    // A note as an earlier version sealed it opens unchanged, and so does
    // one of a kind this version does not know.
    for (plain, kind) in [
        (
            r#"{"t":"vulti/unsynced","v":1,"site":"bank.example","username":"alice","kind":"add","at":7}"#,
            "add",
        ),
        (
            r#"{"t":"vulti/unsynced","v":1,"site":"bank.example","username":"alice","kind":"passkey","at":7}"#,
            "passkey",
        ),
        (
            r#"{"t":"vulti/unsynced","v":1,"site":"bank.example","username":"alice","kind":"later","at":7}"#,
            "later",
        ),
    ] {
        let sealed = seal_to_device(&public, plain.as_bytes(), &mut OsRng).unwrap();
        let n = UnsyncedNote::open(&device, &public, &sealed).unwrap();
        assert_eq!(
            (n.site.as_str(), n.username.as_str(), n.kind.as_str(), n.at),
            ("bank.example", "alice", kind, 7)
        );
    }
}

#[test]
fn a_share_offer_keeps_its_purpose() {
    let id = SoftwareIdentity::generate(&mut OsRng);
    let offer = Initiator::new(Purpose::Share, &id, &mut OsRng)
        .unwrap()
        .offer()
        .clone();
    let back = Offer::from_qr(&offer.to_qr()).unwrap();
    assert_eq!(back.purpose, Purpose::Share);
}

#[test]
fn the_id_of_an_accepted_proposal_is_known_before_it_is_accepted() {
    let (vault, unlocked) = setup();

    // A member saves a login the way any locked device does.
    let entry = login("whatever-the-member-chose", "shop.example", "kim", "pw", 5);
    let sealed = vault.seal_entry(&entry, &mut OsRng).unwrap();
    let expected = accepted_save_id(&entry, &sealed);
    let mut log = VaultLog::default();
    assert!(log.add(&sealed));
    let got = unlocked
        .reconcile(&vault, &mut log, 1000, &mut OsRng)
        .unwrap();
    assert_eq!(got.accepted, 1);
    assert_eq!(got.entries.len(), 1);
    assert_eq!(got.entries[0].id, expected);
    assert_eq!(got.entries[0].host, "shop.example");
}

#[test]
fn a_printed_note_does_not_show_whose_login_it_is() {
    let note = UnsyncedNote {
        site: "bank.example".into(),
        username: "alice".into(),
        kind: "edit".into(),
        at: 1234,
        by: "Kitchen Mac".into(),
    };
    let shown = format!("{note:?}");
    assert!(shown.contains("edit") && shown.contains("1234"));
    for hidden in ["bank", "alice", "Kitchen"] {
        assert!(!shown.contains(hidden));
    }
}
