//! IDs, Wi-Fi networks, secure notes and SSH keys in a locked Get
//! (SPEC.md 6.25): found by title and by their kind's word, from the
//! quick store and from a device package; never an SSH private key or
//! passphrase.

mod common;

use common::setup;
use std::collections::BTreeMap;
use vulti_core::device::quick_view;
use vulti_core::item::{Item, IDENTITY, NOTE, SSH, WIFI};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::vault::Entry;

fn item(id: &str, kind: &str, title: &str, fields: &[(&str, &str)], notes: &str) -> Entry {
    let fields: BTreeMap<String, String> = fields
        .iter()
        .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
        .collect();
    Entry {
        id: id.into(),
        notes: notes.into(),
        item: Some(Item {
            kind: kind.into(),
            title: title.into(),
            folder: String::new(),
            fields,
        }),
        created_at: 10,
        updated_at: 10,
        ..Entry::default()
    }
}

fn entries() -> Vec<Entry> {
    vec![
        item(
            "i",
            IDENTITY,
            "My passport",
            &[
                ("document", "Passport"),
                ("name", "Jo Smith"),
                ("number", "PA123"),
            ],
            "",
        ),
        item(
            "w",
            WIFI,
            "Home",
            &[
                ("ssid", "HomeNet"),
                ("password", "w1f1-pass"),
                ("security", "WPA"),
            ],
            "",
        ),
        item("n", NOTE, "Alarm code", &[], "1234 then #"),
        item(
            "s",
            SSH,
            "Server",
            &[
                ("private_key", "-----BEGIN OPENSSH PRIVATE KEY-----x"),
                ("public_key", "ssh-ed25519 AAAA jo"),
                ("passphrase", "pp"),
            ],
            "",
        ),
    ]
}

#[test]
fn a_locked_get_finds_ids_wifi_notes_and_ssh_keys() {
    let (_, unlocked) = setup();
    let d1 = SoftwareDeviceKey::generate(&mut OsRng);
    let d2 = SoftwareDeviceKey::generate(&mut OsRng);
    let es = entries();
    let s1 =
        QuickStore::rebuild(&d1, &unlocked.code_pieces(&es, 1).unwrap(), 0, &mut OsRng).unwrap();
    // A locked device of the vault, from its device package.
    let s2 = QuickStore::rebuild(
        &d2,
        &quick_view(&unlocked.code_pieces(&es, 2).unwrap()),
        0,
        &mut OsRng,
    )
    .unwrap();
    for (store, d) in [(&s1, &d1), (&s2, &d2)] {
        let get = |q: &str| store.find_with_files(d, q).unwrap();
        let id = get("passport");
        assert_eq!(id.len(), 1);
        assert_eq!(id[0].site, "My passport");
        assert_eq!(id[0].item.as_ref().unwrap().fields["number"], "PA123");
        assert_eq!(get("id").len(), 1);
        assert_eq!(get("my passport").len(), 1);

        let w = get("wifi");
        assert_eq!(w[0].item.as_ref().unwrap().fields["password"], "w1f1-pass");
        assert_eq!(
            get("home")[0].item.as_ref().unwrap().fields["ssid"],
            "HomeNet"
        );

        let n = get("alarm code");
        assert_eq!(
            (
                n[0].notes.as_str(),
                n[0].item.as_ref().unwrap().kind.as_str()
            ),
            ("1234 then #", NOTE)
        );
        assert_eq!(get("note").len(), 1);

        let s = get("ssh");
        let f = &s[0].item.as_ref().unwrap().fields;
        assert_eq!(
            f.get("public_key").map(String::as_str),
            Some("ssh-ed25519 AAAA jo")
        );
        assert!(
            !f.contains_key("private_key") && !f.contains_key("passphrase"),
            "never the private key"
        );
        assert_eq!(get("server").len(), 1);

        // Browsers and autofill use `find`: never an item.
        assert!(store.find(d, "home").unwrap().is_empty());
    }
    // The package itself holds no private key.
    let view = quick_view(&es);
    let ssh = view
        .iter()
        .find(|e| e.item.as_ref().is_some_and(|i| i.kind == SSH))
        .unwrap();
    assert!(!ssh
        .item
        .as_ref()
        .unwrap()
        .fields
        .contains_key("private_key"));
}

#[test]
fn a_locked_get_finds_an_item_by_any_word_of_its_title() {
    let (_, unlocked) = setup();
    let d = SoftwareDeviceKey::generate(&mut OsRng);
    let login = Entry {
        id: "l".into(),
        host: "starlink.com".into(),
        username: "jo".into(),
        password: "pw".into(),
        quick: true,
        created_at: 10,
        updated_at: 10,
        ..Entry::default()
    };
    let es = vec![
        login,
        item(
            "w",
            WIFI,
            "Starlink Farm",
            &[
                ("ssid", "Starlink Farm"),
                ("password", "dish-pass"),
                ("security", "WPA"),
            ],
            "",
        ),
        item("x", NOTE, "A b", &[], "short words"),
    ];
    let store =
        QuickStore::rebuild(&d, &unlocked.code_pieces(&es, 1).unwrap(), 0, &mut OsRng).unwrap();
    let get = |q: &str| store.find_with_files(&d, q).unwrap();
    // "starlink": the site's login and the network, in one list.
    let both = get("starlink");
    assert_eq!(both.len(), 2, "{both:?}");
    assert!(both
        .iter()
        .any(|f| f.item.is_some() && f.site == "Starlink Farm"));
    assert!(both.iter().any(|f| f.item.is_none() && f.username == "jo"));
    assert_eq!(get("farm").len(), 1);
    assert_eq!(get("Starlink Farm").len(), 1);
    assert_eq!(get("FARM").len(), 1);
    // One-letter words are not keys of their own.
    assert!(get("a").is_empty() && get("b").is_empty());
    assert_eq!(get("a b").len(), 1);
}
