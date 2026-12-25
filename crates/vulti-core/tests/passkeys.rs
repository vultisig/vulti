//! Passkeys through the vault: sealed in entries, carried into the quick
//! tier, made while locked, merged at unlock, listed with the system.

mod common;

use common::{cred, setup, Counting};
use p256::ecdsa::{signature::Verifier, Signature, VerifyingKey};
use vulti_core::passkey::{folds, identities, pick, Fold, Passkey};
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::{Credential, Entry};

fn login(id: &str, host: &str, user: &str, pw: &str) -> Entry {
    common::login(id, host, user, pw, 10)
}

/// How the apps store a passkey: its own entry, username = its user name.
fn passkey_entry(id: &str, pk: Passkey) -> Entry {
    Entry {
        host: pk.rp_id.clone(),
        username: pk.user_name.clone(),
        passkey: Some(pk),
        ..login(id, "", "", "")
    }
}

fn new_key(rp: &str, user: &str) -> Passkey {
    Passkey::create(rp, user.as_bytes(), user, "", 10, &mut OsRng).unwrap()
}

fn public_key(pk: &Passkey) -> VerifyingKey {
    let spki = pk.register(&[0u8; 32]).unwrap().public_key_spki;
    VerifyingKey::from_sec1_bytes(&spki[26..]).unwrap()
}

fn signs_in(found: &Passkey, original: &Passkey) -> bool {
    let a = found.assert(&[9u8; 32]).unwrap();
    let mut msg = a.authenticator_data.clone();
    msg.extend_from_slice(&[9u8; 32]);
    public_key(original)
        .verify(&msg, &Signature::from_der(&a.signature).unwrap())
        .is_ok()
}

#[test]
fn a_locked_device_signs_in_with_one_approval() {
    let device = Counting::new();
    let jo = new_key("login.example.com", "jo");
    let entries = [
        login("l", "example.com", "jo", "pw"),
        passkey_entry("p", jo.clone()),
        passkey_entry("q", new_key("other.example", "jo")),
    ];
    let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();

    let before = device.count();
    let found = store.passkeys(&device, "login.example.com", &[]).unwrap();
    assert_eq!(
        device.count(),
        before + 1,
        "one key operation, one approval"
    );
    assert_eq!(found.len(), 1);
    assert!(
        signs_in(&found[0], &jo),
        "the quick-tier copy signs like the original"
    );

    // Exactly its rpId: the parent domain shares the slot but not the passkey.
    assert!(store
        .passkeys(&device, "example.com", &[])
        .unwrap()
        .is_empty());
    assert!(store
        .passkeys(&device, "login.example.com", &[vec![1, 2, 3]])
        .unwrap()
        .is_empty());
    assert_eq!(
        store
            .passkeys(
                &device,
                "login.example.com",
                std::slice::from_ref(&jo.credential_id)
            )
            .unwrap()
            .len(),
        1
    );

    // The login next to it is unchanged, and a passkey alone is not a login
    // on the home screen.
    let creds = store.get(&device, "example.com").unwrap().unwrap();
    assert!(creds
        .iter()
        .any(|c| c.username == "jo" && c.password == "pw" && c.passkey.is_none()));
    let named = store.find(&device, "example").unwrap();
    assert_eq!(named.len(), 1);
    assert_eq!(named[0].password, "pw");
    // Nor does fill's exact lookup return the passkey as an empty login.
    let exact = store.find(&device, "login.example.com").unwrap();
    assert_eq!(
        exact
            .iter()
            .map(|f| f.password.as_str())
            .collect::<Vec<_>>(),
        ["pw"]
    );
}

#[test]
fn a_new_passkey_never_overwrites_a_login_with_the_same_username() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::rebuild(
        &device,
        &[login("l", "example.com", "jo", "pw")],
        0,
        &mut OsRng,
    )
    .unwrap();
    let pk = new_key("example.com", "jo");
    let with_key = Credential {
        passkey: Some(pk.clone()),
        ..cred("jo", "")
    };
    store
        .upsert(&device, "example.com", with_key.clone(), &mut OsRng)
        .unwrap();
    // Saving the same passkey again replaces it, it is not added twice.
    store
        .upsert(&device, "example.com", with_key, &mut OsRng)
        .unwrap();

    let creds = store.get(&device, "example.com").unwrap().unwrap();
    assert_eq!(creds.len(), 2);
    assert!(
        creds
            .iter()
            .any(|c| c.password == "pw" && c.passkey.is_none()),
        "the password is kept"
    );
    assert_eq!(
        store.passkeys(&device, "example.com", &[]).unwrap(),
        vec![pk]
    );
    // A password upsert for "jo" does not touch the passkey either.
    store
        .upsert(&device, "example.com", cred("jo", "pw2"), &mut OsRng)
        .unwrap();
    assert_eq!(
        store.passkeys(&device, "example.com", &[]).unwrap().len(),
        1
    );
    assert!(store
        .get(&device, "example.com")
        .unwrap()
        .unwrap()
        .iter()
        .any(|c| c.password == "pw2"));
}

#[test]
fn a_passkey_made_while_locked_is_added_at_unlock_and_cannot_carry_a_password() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    log.add(
        &unlocked
            .seal_entry(&vault, &login("l", "example.com", "jo", "pw"), &mut OsRng)
            .unwrap(),
    );
    let pk = new_key("example.com", "jo");
    // Locked: a new passkey for the same site and username as a login.
    log.add(
        &vault
            .seal_entry(&passkey_entry("p", pk.clone()), &mut OsRng)
            .unwrap(),
    );
    // Locked: a "passkey" entry that also tries to change jo's password.
    let sneaky = Entry {
        password: "stolen".into(),
        ..passkey_entry("s", new_key("example.com", "jo"))
    };
    log.add(&vault.seal_entry(&sneaky, &mut OsRng).unwrap());

    let got = unlocked
        .reconcile(&vault, &mut log, 1000, &mut OsRng)
        .unwrap();
    assert_eq!((got.accepted, got.pending.len(), got.dropped), (1, 0, 1));
    assert_eq!(got.entries.len(), 2);
    let pw = got.entries.iter().find(|e| e.passkey.is_none()).unwrap();
    assert_eq!(pw.password, "pw", "the login is untouched");
    let added = got.entries.iter().find(|e| e.passkey.is_some()).unwrap();
    assert_eq!(added.passkey.as_ref(), Some(&pk));
    assert!(added.password.is_empty());

    // It syncs sealed: nothing readable on disk.
    let disk = serde_json::to_string(&log).unwrap();
    assert!(!disk.contains("example.com") && !disk.contains(&hex::encode(&pk.private_key)));
}

#[test]
fn a_locked_password_save_next_to_a_passkey_is_a_new_login_not_a_change_to_it() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    let pk = new_key("login.example.com", "jo");
    log.add(
        &unlocked
            .seal_entry(&vault, &passkey_entry("p", pk.clone()), &mut OsRng)
            .unwrap(),
    );
    // Locked: a password for the same site and username, and an edit naming it.
    log.add(
        &vault
            .seal_entry(&login("n", "example.com", "jo", "pw"), &mut OsRng)
            .unwrap(),
    );
    log.add(
        &vault
            .seal_entry(
                &Entry {
                    edit_of: Some("jo".into()),
                    updated_at: 20,
                    ..login("e", "login.example.com", "jo", "pw2")
                },
                &mut OsRng,
            )
            .unwrap(),
    );

    let got = unlocked
        .reconcile(&vault, &mut log, 1000, &mut OsRng)
        .unwrap();
    assert!(
        got.pending.is_empty(),
        "nothing waits for a choice: the passkey is not a login"
    );
    let logins: Vec<_> = got.entries.iter().filter(|e| e.passkey.is_none()).collect();
    assert_eq!(logins.len(), 1, "the two saves are one new login");
    assert_eq!(logins[0].password, "pw2");
    let kept = got.entries.iter().find(|e| e.passkey.is_some()).unwrap();
    assert!(
        kept.password.is_empty() && kept.passkey.as_ref() == Some(&pk),
        "the passkey is untouched"
    );
}

#[test]
fn only_quick_live_passkeys_are_listed_with_the_system_and_never_their_keys() {
    let a = new_key("b.example", "zed");
    let b = new_key("a.example", "amy");
    let entries = [
        passkey_entry("1", a.clone()),
        passkey_entry("2", b.clone()),
        Entry {
            quick: false,
            ..passkey_entry("3", new_key("hidden.example", "x"))
        },
        Entry {
            deleted: true,
            ..passkey_entry("4", new_key("gone.example", "y"))
        },
        login("5", "c.example", "pw-user", "pw"),
    ];
    let ids = identities(&entries);
    assert_eq!(
        ids.iter().map(|i| i.rp_id.as_str()).collect::<Vec<_>>(),
        ["a.example", "b.example"]
    );
    assert_eq!(ids[0].credential_id, b.credential_id);
    assert_eq!(ids[0].user_name, "amy");
    assert_eq!(ids[1].user_handle, a.user_handle);
}

/// A passkey's own entry is shown with the login for the same site and
/// username; without one, or once that login is retired, it stays its own.
#[test]
fn a_passkey_is_shown_with_its_login() {
    let fold = |pk: &str, login: &str| Fold {
        passkey: pk.into(),
        login: login.into(),
    };
    let pk = passkey_entry("pk", new_key("example.com", "Alex@Example.com"));
    let other = passkey_entry("pk2", new_key("example.com", "sam"));
    let sub = login(
        "b-sub",
        "login.example.com",
        "alex@example.com",
        "fake-password-1",
    );
    let exact = Entry {
        created_at: 99,
        ..login(
            "z-exact",
            "example.com",
            "alex@example.com",
            "fake-password-2",
        )
    };
    let elsewhere = login(
        "a-else",
        "example.org",
        "alex@example.com",
        "fake-password-3",
    );

    // The same site and username, letter case aside; another site or user is not it.
    let all = vec![pk.clone(), other.clone(), sub.clone(), elsewhere.clone()];
    assert_eq!(folds(&all), vec![fold("pk", "b-sub")]);
    // The login on the rpId itself comes before an older one on a subdomain.
    let all = vec![pk.clone(), sub.clone(), exact.clone()];
    assert_eq!(folds(&all), vec![fold("pk", "z-exact")]);
    // No login: its own entry. Nor with a retired or deleted login.
    assert!(folds(&[pk.clone(), elsewhere]).is_empty());
    let retired = Entry {
        retired_at: 5,
        ..exact.clone()
    };
    let deleted = Entry {
        deleted: true,
        ..sub.clone()
    };
    assert!(folds(&[pk.clone(), retired, deleted]).is_empty());
    // A login that holds a passkey itself takes no other; a deleted passkey is none.
    let holds = Entry {
        passkey: Some(new_key("example.com", "alex@example.com")),
        ..exact.clone()
    };
    assert!(folds(&[pk.clone(), holds]).is_empty());
    let gone = Entry {
        deleted: true,
        ..pk
    };
    assert!(folds(&[gone, exact]).is_empty());
}

/// WebAuthn takes a domain name for an rpId, never an address, however a
/// browser would let it be written.
#[test]
fn an_address_in_any_form_is_no_rp_id() {
    for bad in ["127.1", "10.0.0.01", "0x7f.1", "2130706433", "site.123"] {
        assert!(
            Passkey::create(bad, b"u", "jo", "", 0, &mut OsRng).is_err(),
            "{bad}"
        );
    }
    assert!(Passkey::create("163.com", b"u", "jo", "", 0, &mut OsRng).is_ok());
}

/// White space before the last dot is in no domain name: it neither hides an
/// address nor is stored with the name.
#[test]
fn an_rp_id_with_a_space_before_its_last_dot_is_refused() {
    let taken =
        |rp: &str| Passkey::create(rp, b"u", "jo", "", 0, &mut OsRng).map(|p| p.rp_id.clone());
    for bad in [
        "10.0.0.1 .",
        "127.1 .",
        "::1 .",
        "example.com .",
        "example.com\t..",
        "example.com\u{a0}. ",
        "example.com . .",
    ] {
        assert!(taken(bad).is_err(), "{bad:?} is taken as {:?}", taken(bad));
    }
    // Around the whole of it, as before.
    assert_eq!(taken(" Example.com. ").unwrap(), "example.com");
}

/// Earlier versions stored such a name with its space. That passkey is still
/// read from the vault, found as they found it, and signs.
#[test]
fn a_passkey_stored_with_a_space_in_its_rp_id_is_still_found() {
    let (vault, unlocked) = setup();
    for (stored, asked) in [
        ("example.com ", "example.com ."),
        ("10.0.0.1 ", "10.0.0.1 ."),
    ] {
        let mut old = new_key("example.com", "jo");
        old.rp_id = stored.into();
        let mut log = VaultLog::default();
        common::save(
            &vault,
            &unlocked,
            &mut log,
            &passkey_entry("p", old.clone()),
        );
        let read = unlocked.reconcile(&vault, &mut log, 20, &mut OsRng);
        let entries = read.unwrap().entries;
        assert_eq!(entries[0].passkey.as_ref(), Some(&old));

        let picked = pick(entries[0].passkey.as_ref(), asked, &[]);
        assert!(signs_in(&picked[0], &old), "{asked:?}");
        assert_eq!(identities(&entries), [old.identity()]);
    }
}

/// A rebuild puts a passkey in its rpId's slot; so does a locked save.
#[test]
fn a_locked_save_puts_a_passkey_where_a_sign_in_looks() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::default();
    let pk = new_key("example.com", "jo");
    let with_key = Credential {
        passkey: Some(pk.clone()),
        ..cred("jo", "")
    };
    store
        .upsert(&device, "other.example", with_key, &mut OsRng)
        .unwrap();
    assert_eq!(
        store.passkeys(&device, "example.com", &[]).unwrap(),
        vec![pk]
    );
    assert_eq!(store.get(&device, "other.example").unwrap(), None);
}

/// A retired passkey is not in the quick store, so the system must not
/// offer it.
#[test]
fn a_retired_passkey_is_not_listed_with_the_system() {
    let kept = passkey_entry("1", new_key("a.example", "jo"));
    let retired = Entry {
        retired_at: 5,
        ..passkey_entry("2", new_key("b.example", "jo"))
    };
    let ids = identities(&[kept, retired]);
    assert_eq!(ids.len(), 1);
    assert_eq!(ids[0].rp_id, "a.example");
}

/// The length of a credential id has two bytes in a registration, and
/// WebAuthn allows 1,023: a stored one beyond that made a broken answer.
#[test]
fn a_credential_id_of_no_valid_length_is_never_registered() {
    let mut pk = new_key("example.com", "jo");
    pk.credential_id = vec![7; 1023];
    assert!(pk.register(&[0; 32]).is_ok());
    for len in [0, 1024, 65_536, 65_540] {
        pk.credential_id = vec![7; len];
        assert!(pk.register(&[0; 32]).is_err(), "{len}");
    }
}
