//! Cards in a locked Get (SPEC.md 6.24): the quick store has a card's
//! title, holder, number and expiry; its CVV only as each device's piece,
//! joined with a second device's like a one-time code; never its PIN.

mod common;

use common::setup;
use std::collections::BTreeMap;
use vulti_core::device::quick_view;
use vulti_core::item::{Item, CARD};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::totp::Totp;
use vulti_core::vault::Entry;

fn card() -> Entry {
    let fields: BTreeMap<String, String> = [
        ("cardholder", "JO SMITH"),
        ("number", "4111 1111 1111 1111"),
        ("expiry", "04/29"),
        ("cvv", "321"),
        ("pin", "9999"),
    ]
    .into_iter()
    .map(|(k, v)| (k.to_owned(), v.to_owned()))
    .collect();
    Entry {
        id: "c".into(),
        item: Some(Item {
            kind: CARD.into(),
            title: "Visa Gold".into(),
            folder: String::new(),
            fields,
        }),
        created_at: 10,
        updated_at: 10,
        ..Entry::default()
    }
}

#[test]
fn a_cards_cvv_shows_only_with_two_devices_and_its_pin_never() {
    let (_, unlocked) = setup();
    let entries = [card()];
    let (d1, d2) = (
        SoftwareDeviceKey::generate(&mut OsRng),
        SoftwareDeviceKey::generate(&mut OsRng),
    );
    let pieces1 = unlocked.code_pieces(&entries, 1).unwrap();
    let fields = &pieces1[0].item.as_ref().unwrap().fields;
    assert!(
        !fields.contains_key("cvv") && !fields.contains_key("pin"),
        "no whole CVV, no PIN"
    );
    let s1 = QuickStore::rebuild(&d1, &pieces1, 0, &mut OsRng).unwrap();
    // A locked device of the vault, from its device package.
    let s2 = QuickStore::rebuild(
        &d2,
        &quick_view(&unlocked.code_pieces(&entries, 2).unwrap()),
        0,
        &mut OsRng,
    )
    .unwrap();

    for q in ["visa gold", "card", "Card"] {
        let found = s1.find_with_files(&d1, q).unwrap();
        assert_eq!(found.len(), 1, "Get {q}");
        let c = found[0].card.clone().unwrap();
        assert_eq!(
            (
                found[0].site.as_str(),
                c.holder.as_str(),
                c.number.as_str(),
                c.expiry.as_str()
            ),
            ("Visa Gold", "JO SMITH", "4111 1111 1111 1111", "04/29")
        );
    }
    let p1 = s1.find_with_files(&d1, "card").unwrap()[0]
        .totp
        .clone()
        .unwrap();
    let p2 = s2.find_with_files(&d2, "visa gold").unwrap()[0]
        .totp
        .clone()
        .unwrap();
    assert!(p1.fixed && p1.piece == 1 && p2.piece == 2);
    assert!(p1.code_at(0).is_err(), "one device: no CVV");
    assert_eq!(
        Totp::join(&p1, &p2).unwrap().code_at(0).unwrap(),
        ("321".to_owned(), 0),
        "two: the CVV"
    );
    // Browsers and autofill use `find`/`get`: never a card.
    assert!(s1.find(&d1, "card").unwrap().is_empty());
}
