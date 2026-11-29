//! Passkeys through the vault: sealed in entries, carried into the quick
//! tier, made while locked, merged at unlock, listed with the system.

use p256::ecdsa::{signature::Verifier, Signature, VerifyingKey};
use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::passkey::{identities, Passkey};
use vulti_core::quick::{DeviceKey, QuickStore, SoftwareDeviceKey};
use vulti_core::sharing::{dkg_deal, dkg_finalize, KeyShare};
use vulti_core::sync::VaultLog;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Credential, Entry, UnlockedVault, VaultPublic};
use vulti_core::{PublicKey, Scalar};


fn setup() -> (VaultPublic, UnlockedVault) {
    let m = [1u8, 2, 3];
    let dealt: Vec<_> = m.iter().map(|&i| dkg_deal(i, 2, b"t", &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let s: Vec<KeyShare> = m
        .iter()
        .map(|&me| {
            let sh: BTreeMap<u8, Scalar> =
                dealt.iter().zip(m).map(|((sec, _), d)| (d, sec.share_for(me).unwrap())).collect();
            dkg_finalize(me, 2, &m, b"t", &dealings, &sh).unwrap()
        })
        .collect();
    let vault = VaultPublic::create(&s[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let partials = [partial_unlock(&s[0], &ch, &mut OsRng).unwrap(), partial_unlock(&s[1], &ch, &mut OsRng).unwrap()];
    let unlocked = vault.unlock(&s[0].public, &partials).unwrap();
    (vault, unlocked)
}

fn login(id: &str, host: &str, user: &str, pw: &str) -> Entry {
    Entry {
        login_url: None,
        password_history: Vec::new(),
        item: None,
        id: id.into(),
        host: host.into(),
        username: user.into(),
        password: pw.into(),
        notes: String::new(),
        quick: true,
        created_at: 10,
        updated_at: 10,
        deleted: false,
        file: None,
        totp: None,
        passkey: None,
        edit_of: None,
    }
}

/// How the apps store a passkey: its own entry, username = its user name.
fn passkey_entry(id: &str, pk: Passkey) -> Entry {
    Entry { host: pk.rp_id.clone(), username: pk.user_name.clone(), passkey: Some(pk), ..login(id, "", "", "") }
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
    public_key(original).verify(&msg, &Signature::from_der(&a.signature).unwrap()).is_ok()
}

struct Counting(SoftwareDeviceKey, std::cell::Cell<u32>);
impl DeviceKey for Counting {
    fn ecdh(&self, peer: &PublicKey) -> vulti_core::Result<[u8; 32]> {
        self.1.set(self.1.get() + 1);
        self.0.ecdh(peer)
    }
}

#[test]
fn a_locked_device_signs_in_with_one_approval() {
    let device = Counting(SoftwareDeviceKey::generate(&mut OsRng), Default::default());
    let jo = new_key("login.example.com", "jo");
    let entries = [
        login("l", "example.com", "jo", "pw"),
        passkey_entry("p", jo.clone()),
        passkey_entry("q", new_key("other.example", "jo")),
    ];
    let store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();

    let before = device.1.get();
    let found = store.passkeys(&device, "login.example.com", &[]).unwrap();
    assert_eq!(device.1.get(), before + 1, "one key operation, one approval");
    assert_eq!(found.len(), 1);
    assert!(signs_in(&found[0], &jo), "the quick-tier copy signs like the original");

    // Exactly its rpId: the parent domain shares the slot but not the passkey.
    assert!(store.passkeys(&device, "example.com", &[]).unwrap().is_empty());
    assert!(store.passkeys(&device, "login.example.com", &[vec![1, 2, 3]]).unwrap().is_empty());
    assert_eq!(store.passkeys(&device, "login.example.com", &[jo.credential_id.clone()]).unwrap().len(), 1);

    // The login next to it is unchanged, and a passkey alone is not a login
    // on the home screen.
    let creds = store.get(&device, "example.com").unwrap().unwrap();
    assert!(creds.iter().any(|c| c.username == "jo" && c.password == "pw" && c.passkey.is_none()));
    let named = store.find(&device, "example").unwrap();
    assert_eq!(named.len(), 1);
    assert_eq!(named[0].password, "pw");
    // Nor does fill's exact lookup return the passkey as an empty login.
    let exact = store.find(&device, "login.example.com").unwrap();
    assert_eq!(exact.iter().map(|f| f.password.as_str()).collect::<Vec<_>>(), ["pw"]);
}

#[test]
fn a_new_passkey_never_overwrites_a_login_with_the_same_username() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::rebuild(&device, &[login("l", "example.com", "jo", "pw")], 0, &mut OsRng).unwrap();
    let pk = new_key("example.com", "jo");
    let cred = Credential { username: "jo".into(), password: String::new(), totp: None, notes: String::new(), passkey: Some(pk.clone()) };
    store.upsert(&device, "example.com", cred.clone(), &mut OsRng).unwrap();
    // Saving the same passkey again replaces it, it is not added twice.
    store.upsert(&device, "example.com", cred, &mut OsRng).unwrap();

    let creds = store.get(&device, "example.com").unwrap().unwrap();
    assert_eq!(creds.len(), 2);
    assert!(creds.iter().any(|c| c.password == "pw" && c.passkey.is_none()), "the password is kept");
    assert_eq!(store.passkeys(&device, "example.com", &[]).unwrap(), vec![pk]);
    // A password upsert for "jo" does not touch the passkey either.
    let pw = Credential { username: "jo".into(), password: "pw2".into(), totp: None, notes: String::new(), passkey: None };
    store.upsert(&device, "example.com", pw, &mut OsRng).unwrap();
    assert_eq!(store.passkeys(&device, "example.com", &[]).unwrap().len(), 1);
    assert!(store.get(&device, "example.com").unwrap().unwrap().iter().any(|c| c.password == "pw2"));
}

#[test]
fn a_passkey_made_while_locked_is_added_at_unlock_and_cannot_carry_a_password() {
    let (vault, unlocked) = setup();
    let mut log = VaultLog::default();
    log.add(&unlocked.seal_entry(&vault, &login("l", "example.com", "jo", "pw"), &mut OsRng).unwrap());
    let pk = new_key("example.com", "jo");
    // Locked: a new passkey for the same site and username as a login.
    log.add(&vault.seal_entry(&passkey_entry("p", pk.clone()), &mut OsRng).unwrap());
    // Locked: a "passkey" entry that also tries to change jo's password.
    let sneaky = Entry { password: "stolen".into(), ..passkey_entry("s", new_key("example.com", "jo")) };
    log.add(&vault.seal_entry(&sneaky, &mut OsRng).unwrap());

    let got = unlocked.reconcile(&vault, &mut log, 1000, &mut OsRng).unwrap();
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
    log.add(&unlocked.seal_entry(&vault, &passkey_entry("p", pk.clone()), &mut OsRng).unwrap());
    // Locked: a password for the same site and username, and an edit naming it.
    log.add(&vault.seal_entry(&login("n", "example.com", "jo", "pw"), &mut OsRng).unwrap());
    log.add(&vault.seal_entry(&Entry { edit_of: Some("jo".into()), updated_at: 20, ..login("e", "login.example.com", "jo", "pw2") }, &mut OsRng).unwrap());

    let got = unlocked.reconcile(&vault, &mut log, 1000, &mut OsRng).unwrap();
    assert!(got.pending.is_empty(), "nothing waits for a choice: the passkey is not a login");
    let logins: Vec<_> = got.entries.iter().filter(|e| e.passkey.is_none()).collect();
    assert_eq!(logins.len(), 1, "the two saves are one new login");
    assert_eq!(logins[0].password, "pw2");
    let kept = got.entries.iter().find(|e| e.passkey.is_some()).unwrap();
    assert!(kept.password.is_empty() && kept.passkey.as_ref() == Some(&pk), "the passkey is untouched");
}

#[test]
fn only_quick_live_passkeys_are_listed_with_the_system_and_never_their_keys() {
    let a = new_key("b.example", "zed");
    let b = new_key("a.example", "amy");
    let entries = [
        passkey_entry("1", a.clone()),
        passkey_entry("2", b.clone()),
        Entry { quick: false, ..passkey_entry("3", new_key("hidden.example", "x")) },
        Entry { deleted: true, ..passkey_entry("4", new_key("gone.example", "y")) },
        login("5", "c.example", "pw-user", "pw"),
    ];
    let ids = identities(&entries);
    assert_eq!(ids.iter().map(|i| i.rp_id.as_str()).collect::<Vec<_>>(), ["a.example", "b.example"]);
    assert_eq!(ids[0].credential_id, b.credential_id);
    assert_eq!(ids[0].user_name, "amy");
    assert_eq!(ids[1].user_handle, a.user_handle);
}
