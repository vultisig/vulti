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
            &[("ssid", "HomeNet"), ("password", "w1f1-pass")],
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
            &[("ssid", "Starlink Farm"), ("password", "dish-pass")],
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

/// What a member is given of an item (SPEC.md 6.11) is what a quick store
/// keeps of it: a card without its CVV, PIN, bank and photos, under the
/// name its row has; an SSH key as its public key.
#[test]
fn a_shared_item_is_what_a_locked_get_shows() {
    use vulti_core::quick::shared_item;
    let card = item(
        "c",
        "card",
        "",
        &[
            ("issuer", "ANZ"),
            ("network", "Visa"),
            ("cardholder", " Jo Smith "),
            ("number", "4111111111111111"),
            ("expiry", "12/30"),
            ("cvv", "737"),
            ("pin", "9876"),
            ("photos", "p1,p2"),
        ],
        "",
    );
    let got = shared_item(card.item.as_ref().unwrap()).unwrap();
    assert_eq!(got.title, "ANZ Visa •• 1111");
    assert_eq!(
        got.fields.keys().collect::<Vec<_>>(),
        ["cardholder", "expiry", "number"]
    );
    assert_eq!(got.fields["cardholder"], "Jo Smith");
    for e in entries() {
        let it = e.item.as_ref().unwrap();
        let got = shared_item(it).unwrap();
        assert_eq!((&got.kind, &got.title), (&it.kind, &it.title));
        assert_eq!(got.folder, "");
        assert!(!got.fields.contains_key("private_key"));
        assert!(!got.fields.contains_key("passphrase"));
    }
    let odd = item("o", "hologram", "Odd", &[("x", "y")], "");
    assert!(shared_item(odd.item.as_ref().unwrap()).is_none());
}

/// A file's key reaches a store only from an entry a share package opened
/// to (marked `quick`), never from a vault's own file entry.
#[test]
fn only_a_shared_file_keeps_its_key_in_a_store() {
    let file = |quick: bool| Entry {
        id: "f".into(),
        quick,
        file: Some(vulti_core::blob::FileRef {
            label: "Tax return".into(),
            name: "tax.pdf".into(),
            mime: "application/pdf".into(),
            size: 9,
            blob: "a".repeat(64),
            key: "cd".repeat(32),
            folder: "Taxes".into(),
            chunk: 0,
        }),
        ..Entry::default()
    };
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    for (quick, how) in [(false, "a vault's own"), (true, "shared")] {
        let entries = [file(quick)];
        let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
        let found = store.find_with_files(&device, "tax return").unwrap();
        assert_eq!(
            found,
            QuickStore::find_in_entries(&entries, "tax return").unwrap()
        );
        assert_eq!(found[0].file.as_deref(), Some("tax.pdf"), "{how}");
        assert_eq!(found[0].file_ref.is_some(), quick, "{how}");
        assert_eq!(found[0].id.is_empty(), !quick, "{how}");
        let on_disk = serde_json::to_string(&store).unwrap();
        assert!(!on_disk.contains(&"cd".repeat(32)));
        if let Some(f) = &found[0].file_ref {
            assert_eq!((f.key.as_str(), f.folder.as_str()), (&*"cd".repeat(32), ""));
        }
        // Autofill's lookup never returns a file.
        assert!(store
            .find(&device, "tax return")
            .unwrap_or_default()
            .is_empty());
    }
}
