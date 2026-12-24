//! Device packages (automatic sync to a locked device of the vault) and the
//! `sync` session purpose.

mod common;

use vulti_core::blob::FileRef;
use vulti_core::device::{open_on_own_device, quick_view, seal_to_own_device};
use vulti_core::pairing::{Initiator, Offer, Pin, Purpose, Responder, SoftwareIdentity};
use vulti_core::passkey::Passkey;
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::share::{open_with_device, seal_to_device};
use vulti_core::totp::Totp;
use vulti_core::vault::Entry;
use vulti_core::Error;

fn entry(id: &str, host: &str, user: &str, pw: &str) -> Entry {
    Entry {
        created_at: 100,
        ..common::login(id, host, user, pw, 200)
    }
}

fn file(id: &str, label: &str, name: &str) -> Entry {
    Entry {
        quick: false,
        file: Some(FileRef {
            label: label.into(),
            name: name.into(),
            mime: "application/pdf".into(),
            size: 1234,
            blob: "ab".repeat(32),
            key: "secret-blob-key".into(),
            folder: String::new(),
        }),
        ..entry(id, "", "", "")
    }
}

/// A vault's worth of entries touching every field `QuickStore::rebuild` reads.
fn vault_entries() -> Vec<Entry> {
    let pk = Passkey::create(
        "login.example.com",
        b"jo-handle",
        "jo",
        "Jo",
        10,
        &mut OsRng,
    )
    .unwrap();
    vec![
        Entry {
            notes: "pin 1234".into(),
            ..entry("a", "github.com", "jo", "pw1")
        },
        entry("b", "github.io", "jo2", "pw2"),
        Entry {
            // The receiving device's piece, as `code_pieces` gives it.
            totp: Some(
                Totp::from_secret("JBSWY3DPEHPK3PXP", "Bank", "jo")
                    .unwrap()
                    .piece_for(2, &[3u8; 32])
                    .unwrap(),
            ),
            ..entry("c", "bank.co.uk", "jo", "")
        },
        Entry {
            host: pk.rp_id.clone(),
            username: pk.user_name.clone(),
            passkey: Some(pk),
            ..entry("d", "", "", "")
        },
        Entry {
            quick: false,
            ..entry("e", "private.example", "jo", "not-quick")
        },
        Entry {
            deleted: true,
            ..entry("f", "gone.example", "jo", "deleted")
        },
        entry("g", "empty.example", "jo", ""),
        file("h", "Tax return", "tax-2025.pdf"),
        Entry {
            deleted: true,
            ..file("i", "Old file", "old.pdf")
        },
    ]
}

#[test]
fn quick_view_keeps_exactly_what_rebuild_reads() {
    let all = vault_entries();
    let view = quick_view(&all);
    // Not quick, deleted, and quick with nothing to show are dropped.
    assert_eq!(view.len(), 5);
    // A whole code is never carried: only the receiving device's piece.
    let whole = Entry {
        totp: Some(Totp::from_secret("JBSWY3DPEHPK3PXP", "Bank", "jo").unwrap()),
        ..all[0].clone()
    };
    assert_eq!(quick_view(&[whole])[0].totp, None);
    assert!(view
        .iter()
        .all(|e| e.id.is_empty() && e.created_at == 0 && e.updated_at == 0 && !e.deleted));
    assert!(!view.iter().any(|e| e.password == "not-quick"
        || e.password == "deleted"
        || e.host == "empty.example"));
    let f = view.iter().find_map(|e| e.file.as_ref()).unwrap();
    assert_eq!(
        (f.label.as_str(), f.name.as_str()),
        ("Tax return", "tax-2025.pdf")
    );
    assert!(
        f.blob.is_empty() && f.key.is_empty() && f.mime.is_empty() && f.size == 0,
        "no blob id or key"
    );
    assert_eq!(
        view.iter().find(|e| e.host == "github.com").unwrap().notes,
        "pin 1234"
    );

    // Rebuilding from the view gives the same answers as from the vault.
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let a = QuickStore::rebuild(&device, &all, 0, &mut OsRng).unwrap();
    let b = QuickStore::rebuild(&device, &view, 0, &mut OsRng).unwrap();
    assert_eq!(a.len(), b.len());
    for host in [
        "github.com",
        "github.io",
        "bank.co.uk",
        "login.example.com",
        "private.example",
        "gone.example",
    ] {
        assert_eq!(
            a.get(&device, host).unwrap(),
            b.get(&device, host).unwrap(),
            "{host}"
        );
    }
    for q in [
        "github",
        "bank",
        "example",
        "tax return",
        "Old file",
        "github.com",
    ] {
        assert_eq!(
            a.find_with_files(&device, q).unwrap(),
            b.find_with_files(&device, q).unwrap(),
            "{q}"
        );
    }
    assert_eq!(
        a.passkeys(&device, "login.example.com", &[]).unwrap(),
        b.passkeys(&device, "login.example.com", &[]).unwrap()
    );
    assert_eq!(
        b.passkeys(&device, "login.example.com", &[]).unwrap().len(),
        1
    );
}

#[test]
fn find_in_entries_answers_as_the_rebuilt_store_does() {
    let all = vault_entries();
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let store = QuickStore::rebuild(&device, &all, 0, &mut OsRng).unwrap();
    for q in [
        "github",
        "GitHub",
        " github ",
        "bank",
        "example",
        "tax return",
        "Tax   Return",
        "Old file",
        "github.com",
        "GITHUB.COM.",
        "www.github.com",
        "bank.co.uk",
        "login.example.com",
        "private.example",
        "gone.example",
        "empty.example",
        "nothing",
        "",
    ] {
        assert_eq!(
            QuickStore::find_in_entries(&all, q).unwrap(),
            store.find_with_files(&device, q).unwrap(),
            "{q}"
        );
    }
    assert!(!QuickStore::find_in_entries(&all, "github")
        .unwrap()
        .is_empty());
}

#[test]
fn only_the_device_opens_its_package() {
    // Many keys, so both signs of the shared point's y are met.
    for i in 0..24u8 {
        let device = SoftwareDeviceKey::generate(&mut OsRng);
        let public = device.public_key().unwrap();
        let text = vec![i; 200 + i as usize];
        let sealed = seal_to_own_device(&public, &text, &mut OsRng).unwrap();
        assert_eq!(open_on_own_device(&device, &public, &sealed).unwrap(), text);

        let other = SoftwareDeviceKey::generate(&mut OsRng);
        assert_eq!(
            open_on_own_device(&other, &other.public_key().unwrap(), &sealed),
            Err(Error::Decrypt)
        );
        assert_eq!(
            open_on_own_device(&device, &other.public_key().unwrap(), &sealed),
            Err(Error::Decrypt)
        );
        let mut bad = sealed.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert_eq!(
            open_on_own_device(&device, &public, &bad),
            Err(Error::Decrypt)
        );
        assert!(open_on_own_device(&device, &public, &sealed[..20]).is_err());
    }
}

#[test]
fn a_share_package_is_never_a_device_package_nor_the_reverse() {
    for _ in 0..8 {
        let device = SoftwareDeviceKey::generate(&mut OsRng);
        let public = device.public_key().unwrap();
        let share = seal_to_device(&public, b"same bytes", &mut OsRng).unwrap();
        let own = seal_to_own_device(&public, b"same bytes", &mut OsRng).unwrap();
        assert_eq!(
            open_on_own_device(&device, &public, &share),
            Err(Error::Decrypt)
        );
        assert_eq!(
            open_with_device(&device, &public, &own),
            Err(Error::Decrypt)
        );
        assert_eq!(
            open_with_device(&device, &public, &share).unwrap(),
            b"same bytes"
        );
        assert_eq!(
            open_on_own_device(&device, &public, &own).unwrap(),
            b"same bytes"
        );
    }
}

#[test]
fn a_sync_session_keeps_its_purpose_and_both_sides_pin() {
    let (host, guest, stranger) = (
        SoftwareIdentity::generate(&mut OsRng),
        SoftwareIdentity::generate(&mut OsRng),
        SoftwareIdentity::generate(&mut OsRng),
    );
    let (host_pk, guest_pk) = (
        Pin::from_identity(&host).unwrap(),
        Pin::from_identity(&guest).unwrap(),
    );

    let init = Initiator::new(Purpose::Sync, &host, &mut OsRng).unwrap();
    let offer = Offer::from_qr(&init.offer().to_qr()).unwrap();
    assert_eq!(offer.purpose, Purpose::Sync);
    assert_eq!(offer.to_bytes()[1], 5, "sync is purpose byte 5");
    let (response, pending) = Responder::respond(
        &offer,
        &guest,
        Some(std::slice::from_ref(&host_pk)),
        &mut OsRng,
    )
    .unwrap();
    let (finish, mut h) = init
        .finish(
            &host,
            &response,
            Some(std::slice::from_ref(&guest_pk)),
            &mut OsRng,
        )
        .unwrap();
    let mut g = pending.complete(&finish).unwrap();
    assert_eq!((h.purpose, g.purpose), (Purpose::Sync, Purpose::Sync));
    let sealed = g.seal(b"{\"t\":\"sync_hello\"}").unwrap();
    assert_eq!(h.open(&sealed).unwrap(), b"{\"t\":\"sync_hello\"}");

    // A guest pinned to its roster refuses a host that is not in it, and the
    // host refuses a guest that is not in its list.
    let other = Initiator::new(Purpose::Sync, &stranger, &mut OsRng).unwrap();
    assert!(matches!(
        Responder::respond(
            other.offer(),
            &guest,
            Some(std::slice::from_ref(&host_pk)),
            &mut OsRng
        ),
        Err(Error::UnknownDevice)
    ));
    let init = Initiator::new(Purpose::Sync, &host, &mut OsRng).unwrap();
    let (response, _) = Responder::respond(
        init.offer(),
        &stranger,
        Some(std::slice::from_ref(&host_pk)),
        &mut OsRng,
    )
    .unwrap();
    assert!(matches!(
        init.finish(
            &host,
            &response,
            Some(std::slice::from_ref(&guest_pk)),
            &mut OsRng
        ),
        Err(Error::UnknownDevice)
    ));
}

#[test]
fn a_sync_offer_cannot_pass_as_another_purpose() {
    let (host, guest) = (
        SoftwareIdentity::generate(&mut OsRng),
        SoftwareIdentity::generate(&mut OsRng),
    );
    // The purpose is in the transcript: a sync offer relabelled as share (or
    // the reverse) on the way breaks the handshake.
    for (real, claimed) in [
        (Purpose::Sync, Purpose::Share),
        (Purpose::Share, Purpose::Sync),
        (Purpose::Sync, Purpose::Cosign),
        (Purpose::Cosign, Purpose::Sync),
        (Purpose::Cosign, Purpose::Unlock),
    ] {
        let init = Initiator::new(real, &host, &mut OsRng).unwrap();
        let mut altered = init.offer().clone();
        altered.purpose = claimed;
        let (response, _) = Responder::respond(&altered, &guest, None, &mut OsRng).unwrap();
        assert!(matches!(
            init.finish(&host, &response, None, &mut OsRng),
            Err(Error::HandshakeFailed)
        ));
    }
    // A purpose this build does not know is refused when the offer is read,
    // before anything is answered. An app from before `sync` sees byte 5
    // exactly as this one sees byte 7.
    let init = Initiator::new(Purpose::Sync, &host, &mut OsRng).unwrap();
    let mut bytes = init.offer().to_bytes();
    for unknown in [0u8, 7, 0xff] {
        bytes[1] = unknown;
        assert_eq!(Offer::from_bytes(&bytes), Err(Error::Malformed));
        let qr = format!("VULTI1:{}", hex::encode_upper(&bytes));
        assert_eq!(Offer::from_qr(&qr), Err(Error::Malformed));
    }
}

fn card(id: &str, number: &str) -> Entry {
    let mut e = Entry {
        quick: false,
        item: Some(vulti_core::item::Item {
            kind: "card".into(),
            title: "Travel".into(),
            fields: Default::default(),
            folder: String::new(),
        }),
        ..entry(id, "", "", "")
    };
    let fields = &mut e.item.as_mut().unwrap().fields;
    fields.insert("cardholder".into(), "J DOE".into());
    fields.insert("number".into(), number.into());
    e
}

#[test]
fn a_card_without_a_number_stays_home() {
    // The quick store has no card without a number, so its holder and title
    // are not sent either.
    assert!(quick_view(&[card("a", ""), card("b", " \t")]).is_empty());
    assert_eq!(quick_view(&[card("c", "4242")]).len(), 1);
}

#[test]
fn an_item_with_a_file_keeps_both() {
    let with_file = |e: Entry| Entry {
        file: file("x", "Scan", "scan.pdf").file,
        ..e
    };
    let mut wifi = card("w", "");
    wifi.item.as_mut().unwrap().kind = "wifi".into();
    let all = [with_file(card("a", "4242")), with_file(wifi)];
    let view = quick_view(&all);
    assert_eq!(
        QuickStore::find_in_entries(&view, "scan").unwrap(),
        QuickStore::find_in_entries(&all, "scan").unwrap()
    );
    for (e, kind) in view.iter().zip(["card", "wifi"]) {
        assert_eq!(e.item.as_ref().unwrap().kind, kind);
        let f = e.file.as_ref().expect("its file");
        assert_eq!((f.label.as_str(), f.name.as_str()), ("Scan", "scan.pdf"));
        assert!(f.key.is_empty() && f.blob.is_empty());
    }
}

#[test]
fn a_files_folder_stays_home() {
    let mut e = file("h", "Tax return", "tax-2025.pdf");
    e.file.as_mut().unwrap().folder = "Taxes/2025".into();
    assert_eq!(quick_view(&[e])[0].file.as_ref().unwrap().folder, "");
}
