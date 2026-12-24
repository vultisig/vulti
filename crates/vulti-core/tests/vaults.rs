mod common;

use common::{cred, Counting};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::vaults::{
    decoy, normalize_vault_name, qr_with_route, qr_with_vault, split_qr, split_qr_route, VaultSlot,
};
use vulti_core::Error;

#[test]
fn a_slot_is_found_only_by_its_name_on_its_device() {
    let device = Counting::new();
    let main = VaultSlot::derive(&device, "main").unwrap();
    assert_eq!(device.count(), 1, "one approval");
    let state = b"key share, roster, vault, log".to_vec();
    let blob = main.seal(&state, &mut OsRng).unwrap();

    // The same name, however it is typed, is the same slot.
    let again = VaultSlot::derive(&device, "  MAIN ").unwrap();
    assert_eq!(again.tag(), main.tag());
    assert_eq!(again.open(&blob).unwrap(), state);

    // Another name is another tag and cannot open the blob.
    let other = VaultSlot::derive(&device, "second").unwrap();
    assert_ne!(other.tag(), main.tag());
    assert_eq!(other.open(&blob), Err(Error::Decrypt));

    // Another device's key gives an unrelated tag for the same name.
    let thief = SoftwareDeviceKey::generate(&mut OsRng);
    let theirs = VaultSlot::derive(&thief, "main").unwrap();
    assert_ne!(theirs.tag(), main.tag());
    assert_eq!(theirs.open(&blob), Err(Error::Decrypt));

    // A blob moved under another tag does not open (the tag is bound in).
    let moved = VaultSlot::derive(&device, "main ").unwrap();
    let mut tampered = blob.clone();
    *tampered.last_mut().unwrap() ^= 1;
    assert_eq!(moved.open(&tampered), Err(Error::Decrypt));
    assert_eq!(moved.open(&blob[..10]), Err(Error::Malformed));
}

#[test]
fn blobs_are_padded_and_decoys_have_the_same_shape() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let slot = VaultSlot::derive(&device, "main").unwrap();
    let small = slot.seal(b"x", &mut OsRng).unwrap();
    let also_small = slot.seal(&[7u8; 3000], &mut OsRng).unwrap();
    let larger = slot.seal(&[7u8; 5000], &mut OsRng).unwrap();
    assert_eq!(small.len(), 40 + 4096);
    assert_eq!(also_small.len(), small.len());
    assert_eq!(larger.len(), 40 + 2 * 4096);
    assert_ne!(
        small,
        slot.seal(b"x", &mut OsRng).unwrap(),
        "fresh nonce every time"
    );
    assert_eq!(slot.open(&larger).unwrap(), vec![7u8; 5000]);
    assert_eq!(
        slot.open(&slot.seal(b"", &mut OsRng).unwrap()).unwrap(),
        b""
    );

    let mut sizes = std::collections::BTreeSet::new();
    for _ in 0..200 {
        let (tag, blob) = decoy(&mut OsRng);
        assert_eq!(tag.len(), slot.tag().len());
        assert!(tag
            .bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase()));
        assert_eq!((blob.len() - 40) % 4096, 0);
        assert!(blob.len() >= small.len());
        assert_eq!(slot.open(&blob), Err(Error::Decrypt));
        sizes.insert(blob.len());
    }
    assert!(sizes.len() > 3, "decoys vary in size like real vaults");
}

#[test]
fn a_vault_name_never_collides_with_a_quick_tier_host() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut quick = QuickStore::default();
    quick
        .upsert(&device, "localhost", cred("u", "p"), &mut OsRng)
        .unwrap();
    let slot = VaultSlot::derive(&device, "localhost").unwrap();
    let stored = serde_json::to_string(&quick).unwrap();
    assert!(!stored.contains(slot.tag()));
}

#[test]
fn vault_names_are_normalised() {
    assert_eq!(normalize_vault_name("  My   Vault ").unwrap(), "my vault");
    assert_eq!(normalize_vault_name("MAIN").unwrap(), "main");
    assert_eq!(normalize_vault_name("Größe").unwrap(), "größe");
    assert_eq!(normalize_vault_name("   "), Err(Error::BadVaultName));
    assert_eq!(normalize_vault_name(""), Err(Error::BadVaultName));
    assert_eq!(normalize_vault_name("a\u{0}b"), Err(Error::BadVaultName));
    assert_eq!(normalize_vault_name(&"x".repeat(64)).unwrap().len(), 64);
    assert_eq!(
        normalize_vault_name(&"x".repeat(65)),
        Err(Error::BadVaultName)
    );
}

#[test]
fn the_vault_name_rides_in_the_qr() {
    let offer = "VULTI1:01020A0B";
    let qr = qr_with_vault(offer, " Größe 2 ").unwrap();
    assert!(qr.starts_with("VULTI1:01020A0B."));
    // Alphanumeric QR mode: digits, upper-case letters and a few symbols.
    assert!(qr
        .chars()
        .all(|c| c.is_ascii_digit() || c.is_ascii_uppercase() || ":.".contains(c)));
    assert_eq!(
        split_qr(&qr).unwrap(),
        (offer.to_owned(), "größe 2".to_owned())
    );

    assert_eq!(split_qr(offer), Err(Error::Malformed), "no name");
    assert_eq!(split_qr("VULTI1:01.ZZ"), Err(Error::Malformed));
    assert_eq!(split_qr("VULTI1:01."), Err(Error::BadVaultName));
    // "MAIN" is not what normalisation produces, so it is not accepted.
    assert_eq!(
        split_qr(&format!("VULTI1:01.{}", hex::encode_upper("MAIN"))),
        Err(Error::BadVaultName)
    );
    assert_eq!(qr_with_vault("a.b", "main"), Err(Error::Malformed));
    // Under the vulti.org link, as drawn, it splits the same.
    assert_eq!(
        split_qr(&vulti_core::pairing::qr_link(&qr)).unwrap(),
        (offer.to_owned(), "größe 2".to_owned())
    );
}

#[test]
fn the_decoy_slot_is_not_reachable_by_any_name() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let decoy = VaultSlot::derive_decoy(&device).unwrap();
    assert_eq!(decoy.tag(), VaultSlot::derive_decoy(&device).unwrap().tag());
    for name in ["decoy", "\u{0}decoy", " decoy ", "main"] {
        if let Ok(slot) = VaultSlot::derive(&device, name) {
            assert_ne!(slot.tag(), decoy.tag(), "{name:?}");
        }
    }
    assert_eq!(
        VaultSlot::derive(&device, "\u{0}decoy").err(),
        Some(Error::BadVaultName)
    );
}

#[test]
fn a_route_rides_in_the_qr_after_the_name() {
    let offer = "VULTI1:01020A0B";
    let route = "tcpGFw-abc_DEF-0123456789";
    let qr = qr_with_route(offer, "main", route).unwrap();
    assert!(qr.starts_with(&qr_with_vault(offer, "main").unwrap()));
    assert!(qr
        .chars()
        .all(|c| c.is_ascii_digit() || c.is_ascii_uppercase() || ":.".contains(c)));
    assert_eq!(
        split_qr_route(&qr).unwrap(),
        (offer.to_owned(), "main".to_owned(), Some(route.to_owned()))
    );
    // A reader that only wants the name still gets it; a QR without a
    // route has none.
    assert_eq!(
        split_qr(&qr).unwrap(),
        (offer.to_owned(), "main".to_owned())
    );
    let plain = qr_with_vault(offer, "main").unwrap();
    assert_eq!(split_qr_route(&plain).unwrap().2, None);

    assert_eq!(qr_with_route(offer, "main", ""), Err(Error::Malformed));
    assert_eq!(
        qr_with_route(offer, "main", &"a".repeat(601)),
        Err(Error::Malformed)
    );
    assert_eq!(split_qr_route(&format!("{plain}.")), Err(Error::Malformed));
    assert_eq!(
        split_qr_route(&format!("{plain}.!!")),
        Err(Error::Malformed)
    );
}
