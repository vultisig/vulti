use rand_core::OsRng;
use std::collections::BTreeMap;
use vulti_core::quick::{normalize_host, DeviceKey, QuickStore, SoftwareDeviceKey};
use vulti_core::sharing::{dkg_deal, dkg_finalize, reshare_deal, reshare_finalize, KeyShare};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Credential, Entry, VaultPublic};
use vulti_core::{Error, Scalar};

const MEMBERS: [u8; 3] = [1, 2, 3];
const CTX: &[u8] = b"test-session";

fn run_dkg() -> Vec<KeyShare> {
    let dealt: Vec<_> = MEMBERS.iter().map(|&m| dkg_deal(m, 2, CTX, &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    MEMBERS
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(MEMBERS)
                .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            dkg_finalize(me, 2, &MEMBERS, CTX, &dealings, &shares).unwrap()
        })
        .collect()
}

fn entry(host: &str) -> Entry {
    Entry {
        login_url: None,
        id: "e1".into(),
        host: host.into(),
        username: "alice".into(),
        password: "correct horse".into(),
        notes: "recovery: 1234".into(),
        quick: true,
        created_at: 1_800_000_000,
        updated_at: 1_800_000_000,
        deleted: false,
        file: None,
        totp: None,
        edit_of: None,
        passkey: None,
        password_history: Vec::new(),
        item: None,
    }
}

fn unlock_with(vault: &VaultPublic, a: &KeyShare, b: &KeyShare) -> vulti_core::Result<Entry> {
    let ch = vault.unlock_challenge()?;
    let partials = [partial_unlock(a, &ch, &mut OsRng)?, partial_unlock(b, &ch, &mut OsRng)?];
    let sealed = vault.seal_entry(&entry("bank.com"), &mut OsRng)?;
    vault.unlock(&a.public, &partials)?.open_entry(&sealed)
}

#[test]
fn dkg_agrees_on_one_vault_key() {
    let shares = run_dkg();
    assert_eq!(shares[0].public.group_public, shares[1].public.group_public);
    assert_eq!(shares[1].public.group_public, shares[2].public.group_public);
    assert_eq!(shares[0].public.verification_shares, shares[2].public.verification_shares);
}

#[test]
fn any_two_devices_unlock_everything() {
    let shares = run_dkg();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    for (a, b) in [(0, 1), (0, 2), (1, 2), (2, 0)] {
        assert_eq!(unlock_with(&vault, &shares[a], &shares[b]).unwrap(), entry("bank.com"));
    }
}

#[test]
fn one_device_cannot_unlock() {
    let shares = run_dkg();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let one = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(&shares[0].public, &[one.clone()]),
        Err(Error::NotEnoughDevices { need: 2, have: 1 })
    ));
    // Submitting the same device twice doesn't count as two.
    assert!(matches!(vault.unlock(&shares[0].public, &[one.clone(), one]), Err(Error::BadDeviceId)));
}

#[test]
fn a_locked_device_can_add_but_not_read() {
    let shares = run_dkg();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    // Sealing uses only public material.
    let sealed = vault.seal_entry(&entry("shop.example"), &mut OsRng).unwrap();
    assert!(!sealed.windows(5).any(|w| w == b"alice"));
    let ch = vault.unlock_challenge().unwrap();
    let partials = [
        partial_unlock(&shares[1], &ch, &mut OsRng).unwrap(),
        partial_unlock(&shares[2], &ch, &mut OsRng).unwrap(),
    ];
    let open = vault.unlock(&shares[1].public, &partials).unwrap();
    assert_eq!(open.open_entry(&sealed).unwrap().host, "shop.example");
}

#[test]
fn forged_partial_is_rejected() {
    let shares = run_dkg();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let good = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    // Device 2 answers for a different challenge (e.g. a replayed response).
    let other = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let bad = partial_unlock(&shares[1], &other.unlock_challenge().unwrap(), &mut OsRng).unwrap();
    assert!(matches!(vault.unlock(&shares[0].public, &[good, bad]), Err(Error::BadPartial(2))));
}

#[test]
fn bad_share_is_caught_during_dkg() {
    let dealt: Vec<_> = MEMBERS.iter().map(|&m| dkg_deal(m, 2, CTX, &mut OsRng).unwrap()).collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let mut shares: BTreeMap<u8, Scalar> =
        dealt.iter().zip(MEMBERS).map(|((s, _), d)| (d, s.share_for(1).unwrap())).collect();
    *shares.get_mut(&3).unwrap() += Scalar::ONE;
    assert!(matches!(dkg_finalize(1, 2, &MEMBERS, CTX, &dealings, &shares), Err(Error::BadShare(3))));
    // A dealing replayed under another session's context fails its proof.
    let shares: BTreeMap<u8, Scalar> =
        dealt.iter().zip(MEMBERS).map(|((s, _), d)| (d, s.share_for(1).unwrap())).collect();
    assert!(matches!(
        dkg_finalize(1, 2, &MEMBERS, b"other-session", &dealings, &shares),
        Err(Error::BadDealing(_))
    ));
}

/// Device 3 is lost. Devices 1 and 2 reshare; a replacement takes id 3.
fn reshare_after_losing_3(old: &[KeyShare]) -> Vec<KeyShare> {
    let participants = [1u8, 2];
    let dealt: Vec<_> = participants
        .iter()
        .map(|&p| reshare_deal(&old[p as usize - 1], &participants, 2, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    MEMBERS
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(participants)
                .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            reshare_finalize(me, &old[0].public, &participants, 2, &MEMBERS, &dealings, &shares).unwrap()
        })
        .collect()
}

#[test]
fn reshare_keeps_the_vault_and_kills_the_lost_share() {
    let old = run_dkg();
    let vault = VaultPublic::create(&old[0].public.group_public, &mut OsRng).unwrap();
    let new = reshare_after_losing_3(&old);

    // Same vault key, no re-encryption, and every new pair works.
    assert_eq!(new[0].public.group_public, old[0].public.group_public);
    assert_eq!(new[2].public.epoch, 1);
    for (a, b) in [(0, 1), (0, 2), (1, 2)] {
        assert_eq!(unlock_with(&vault, &new[a], &new[b]).unwrap(), entry("bank.com"));
    }

    // The lost device's old share cannot pair with a new share.
    let ch = vault.unlock_challenge().unwrap();
    let stale = partial_unlock(&old[2], &ch, &mut OsRng).unwrap();
    let fresh = partial_unlock(&new[0], &ch, &mut OsRng).unwrap();
    assert!(matches!(
        vault.unlock(&new[0].public, &[fresh.clone(), stale.clone()]),
        Err(Error::EpochMismatch)
    ));
    // Even if it lies about its epoch, its proof no longer verifies.
    let mut lying = stale;
    lying.epoch = 1;
    assert!(matches!(vault.unlock(&new[0].public, &[fresh, lying]), Err(Error::BadPartial(3))));
}

#[test]
fn reshare_rejects_a_dealer_using_the_wrong_secret() {
    let old = run_dkg();
    let participants = [1u8, 2];
    let (s1, d1) = reshare_deal(&old[0], &participants, 2, &mut OsRng).unwrap();
    // Device 2 deals a fresh random secret instead of its real share.
    let (s2, mut d2) = dkg_deal(2, 2, CTX, &mut OsRng).unwrap();
    d2.proof = None;
    let shares: BTreeMap<u8, Scalar> =
        [(1, s1.share_for(3).unwrap()), (2, s2.share_for(3).unwrap())].into();
    assert!(matches!(
        reshare_finalize(3, &old[0].public, &participants, 2, &MEMBERS, &[d1, d2], &shares),
        Err(Error::BadDealing(2))
    ));
}

#[test]
fn key_share_round_trips_through_storage() {
    let shares = run_dkg();
    let vault = VaultPublic::create(&shares[0].public.group_public, &mut OsRng).unwrap();
    let json = serde_json::to_string(&shares[0]).unwrap();
    let restored: KeyShare = serde_json::from_str(&json).unwrap();
    let vault_json = serde_json::to_string(&vault).unwrap();
    let vault: VaultPublic = serde_json::from_str(&vault_json).unwrap();
    assert_eq!(unlock_with(&vault, &restored, &shares[1]).unwrap(), entry("bank.com"));
}

fn found(site: &str, u: &str, p: &str) -> vulti_core::quick::Found {
    vulti_core::quick::Found { site: site.into(), username: u.into(), password: p.into(), totp: None, file: None, notes: String::new() }
}

/// A Get result for a login built by `rebuild` from `entry()`, which has notes.
fn noted(site: &str, u: &str, p: &str) -> vulti_core::quick::Found {
    vulti_core::quick::Found { notes: "recovery: 1234".into(), ..found(site, u, p) }
}

fn cred(u: &str, p: &str) -> Credential {
    Credential { username: u.into(), password: p.into(), totp: None, notes: String::new(), passkey: None }
}

#[test]
fn quick_lookup_returns_only_the_asked_site() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::default();
    store.put(&device, "bank.com", &[cred("alice", "pw1")], &mut OsRng).unwrap();
    store.put(&device, "mail.example", &[cred("alice@mail", "pw2")], &mut OsRng).unwrap();

    assert_eq!(store.get(&device, "bank.com").unwrap(), Some(vec![cred("alice", "pw1")]));
    assert_eq!(store.get(&device, "https-not-saved.org").unwrap(), None);
    // Subdomains resolve to the registrable domain; lookalikes do not.
    assert_eq!(store.get(&device, "Login.Bank.com.").unwrap(), Some(vec![cred("alice", "pw1")]));
    assert_eq!(store.get(&device, "bank.com.evil.net").unwrap(), None);
}

#[test]
fn quick_tier_carries_one_time_codes_including_standalone() {
    use vulti_core::totp::Totp;
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let totp = Totp::from_secret("GEZDGNBVGY3TQOJQ", "Westpac", "jo").unwrap();
    // A login that also has a code, and a standalone code (empty password).
    let login = Entry { totp: Some(totp.clone()), ..entry("westpac.com.au") };
    let standalone = Entry {
        id: "s1".into(),
        username: String::new(),
        password: String::new(),
        totp: Some(totp.clone()),
        ..entry("standalone.example")
    };
    let store = QuickStore::rebuild(&device, &[login, standalone], 0, &mut OsRng).unwrap();

    // The login carries its code into the locked tier.
    let got = store.get(&device, "westpac.com.au").unwrap().unwrap();
    assert_eq!(got[0].totp, Some(totp.clone()));
    // The standalone code survives rebuild despite its empty password.
    let solo = store.get(&device, "standalone.example").unwrap().unwrap();
    assert!(solo[0].password.is_empty());
    assert_eq!(solo[0].totp, Some(totp.clone()));
    // A bare-name lookup carries it too.
    assert_eq!(store.find(&device, "westpac").unwrap()[0].totp, Some(totp));
}

#[test]
fn quick_store_is_blind_and_device_bound() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let mut store = QuickStore::default();
    store.put(&device, "bank.com", &[cred("alice", "hunter2")], &mut OsRng).unwrap();
    store.add_decoys(5, &mut OsRng);
    assert_eq!(store.len(), 6);

    let on_disk = serde_json::to_string(&store).unwrap();
    for needle in ["bank", "alice", "hunter2", &hex::encode("bank.com"), &hex::encode("alice")] {
        assert!(!on_disk.contains(needle), "store leaks {needle}");
    }
    // Another device's key finds nothing, even for the right host.
    let thief = SoftwareDeviceKey::generate(&mut OsRng);
    let copied: QuickStore = serde_json::from_str(&on_disk).unwrap();
    assert_eq!(copied.get(&thief, "bank.com").unwrap(), None);
    assert_eq!(copied.get(&device, "bank.com").unwrap(), Some(vec![cred("alice", "hunter2")]));
}

/// Counts hardware operations, i.e. biometric prompts the user would see.
struct Counting(SoftwareDeviceKey, std::cell::Cell<u32>);
impl DeviceKey for Counting {
    fn ecdh(&self, peer: &vulti_core::PublicKey) -> vulti_core::Result<[u8; 32]> {
        self.1.set(self.1.get() + 1);
        self.0.ecdh(peer)
    }
}

#[test]
fn every_quick_operation_costs_exactly_one_approval() {
    let device = Counting(SoftwareDeviceKey::generate(&mut OsRng), Default::default());
    let mut store = QuickStore::default();
    store.upsert(&device, "bank.com", cred("alice", "old"), &mut OsRng).unwrap();
    store.upsert(&device, "bank.com", cred("alice", "new"), &mut OsRng).unwrap();
    store.upsert(&device, "bank.com", cred("bob", "pw"), &mut OsRng).unwrap();
    // Each save writes the host slot and the name slot.
    assert_eq!(device.1.get(), 6);
    let got = store.get(&device, "bank.com").unwrap().unwrap();
    assert_eq!(device.1.get(), 7);
    assert_eq!(got, vec![cred("alice", "new"), cred("bob", "pw")]);
    assert_eq!(store.find(&device, "bank").unwrap(), vec![found("bank.com", "alice", "new"), found("bank.com", "bob", "pw")]);
    assert_eq!(device.1.get(), 8);
    assert_eq!(store.len(), 2);
}

#[test]
fn find_matches_a_bare_site_name_across_domains() {
    let device = Counting(SoftwareDeviceKey::generate(&mut OsRng), Default::default());
    let entries = vec![
        Entry { id: "1".into(), username: "alice".into(), password: "pw-com".into(), ..entry("accounts.google.com") },
        Entry { id: "2".into(), username: "alice".into(), password: "pw-de".into(), ..entry("google.de") },
        Entry { id: "3".into(), username: "bob".into(), password: "pw-gh".into(), ..entry("github.com") },
        Entry { id: "4".into(), username: "admin".into(), password: "pw-ip".into(), ..entry("192.168.1.10") },
    ];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    // 4 host slots + 2 name slots (google, github); the IP has no name.
    assert_eq!(store.len(), 6);

    let before = device.1.get();
    let hits = store.find(&device, " Google ").unwrap();
    assert_eq!(device.1.get(), before + 1, "one approval");
    assert_eq!(hits, vec![noted("google.com", "alice", "pw-com"), noted("google.de", "alice", "pw-de")]);
    // With a dot it is an exact host lookup.
    assert_eq!(store.find(&device, "google.de").unwrap(), vec![noted("google.de", "alice", "pw-de")]);
    assert_eq!(store.find(&device, "192.168.1.10").unwrap(), vec![noted("192.168.1.10", "admin", "pw-ip")]);
    assert_eq!(store.find(&device, "goog").unwrap(), vec![]);
    assert_eq!(store.find(&device, "nothing").unwrap(), vec![]);
    // The exact lookup browsers use never falls back to a name.
    assert_eq!(store.get(&device, "google").unwrap(), None);

    // A locked save shows up under the name at once, keyed by site and user.
    store.upsert(&device, "google.de", cred("alice", "pw-de2"), &mut OsRng).unwrap();
    store.upsert(&device, "github.io", cred("bob", "pw-io"), &mut OsRng).unwrap();
    assert_eq!(store.find(&device, "google").unwrap(), vec![noted("google.com", "alice", "pw-com"), noted("google.de", "alice", "pw-de2")]);
    assert_eq!(store.find(&device, "github").unwrap(), vec![noted("github.com", "bob", "pw-gh"), found("github.io", "bob", "pw-io")]);
}

#[test]
fn get_finds_files_by_label_but_autofill_does_not() {
    let device = Counting(SoftwareDeviceKey::generate(&mut OsRng), Default::default());
    let file = |id: &str, label: &str, name: &str| Entry {
        id: id.into(),
        file: Some(vulti_core::blob::FileRef {
            label: label.into(),
            name: name.into(),
            mime: String::new(),
            size: 1,
            blob: "00".repeat(32),
            key: "11".repeat(32),
        }),
        ..entry("")
    };
    let entries = vec![
        file("1", "slamdamm", "SPEC.md"),
        file("2", " Tax  Return ", "2025.pdf"),
        file("3", "GitHub", "keys.txt"),
        Entry { id: "4".into(), username: "bob".into(), password: "pw-gh".into(), ..entry("github.com") },
        Entry { deleted: true, ..file("5", "gone", "x.txt") },
    ];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    let as_file = |label: &str, name: &str| vulti_core::quick::Found {
        site: label.into(),
        username: String::new(),
        password: String::new(),
        totp: None,
        file: Some(name.into()),
        notes: String::new(),
    };

    let before = device.1.get();
    assert_eq!(store.find_with_files(&device, "SlamDamm").unwrap(), vec![as_file("slamdamm", "SPEC.md")]);
    assert_eq!(device.1.get(), before + 1, "one approval");
    assert_eq!(store.find_with_files(&device, "tax return").unwrap(), vec![as_file("Tax  Return", "2025.pdf")]);
    // A file and a login with the same name come back together.
    assert_eq!(
        store.find_with_files(&device, "github").unwrap(),
        vec![noted("github.com", "bob", "pw-gh"), as_file("GitHub", "keys.txt")]
    );
    assert_eq!(store.find_with_files(&device, "gone").unwrap(), vec![]);
    // Autofill's lookups never see files.
    assert_eq!(store.find(&device, "github").unwrap(), vec![noted("github.com", "bob", "pw-gh")]);
    assert_eq!(store.find(&device, "slamdamm").unwrap(), vec![]);
    // A locked save keeps the file in the shared name slot.
    store.upsert(&device, "github.io", cred("bob", "pw-io"), &mut OsRng).unwrap();
    assert_eq!(
        store.find_with_files(&device, "github").unwrap(),
        vec![noted("github.com", "bob", "pw-gh"), as_file("GitHub", "keys.txt"), found("github.io", "bob", "pw-io")]
    );
}

#[test]
fn a_locked_edit_renames_in_both_slots_and_sets_notes() {
    let device = Counting(SoftwareDeviceKey::generate(&mut OsRng), Default::default());
    let entries = vec![Entry { id: "1".into(), username: "alice".into(), password: "pw".into(), ..entry("bank.com") }];
    let mut store = QuickStore::rebuild(&device, &entries, 0, &mut OsRng).unwrap();
    let before = device.1.get();
    let edited = Credential { username: "alice.b".into(), password: "pw2".into(), totp: None, notes: "new notes".into(), passkey: None };
    store.upsert_edit(&device, "bank.com", "alice", edited.clone(), &mut OsRng).unwrap();
    assert_eq!(device.1.get(), before + 2, "host slot and name slot");
    assert_eq!(store.get(&device, "bank.com").unwrap(), Some(vec![edited]));
    let want = vulti_core::quick::Found { notes: "new notes".into(), ..found("bank.com", "alice.b", "pw2") };
    assert_eq!(store.find(&device, "bank").unwrap(), vec![want]);
    // A plain upsert keeps the notes.
    store.upsert(&device, "bank.com", cred("alice.b", "pw3"), &mut OsRng).unwrap();
    assert_eq!(store.find(&device, "bank").unwrap()[0].notes, "new notes");
}

#[test]
fn host_normalisation() {
    assert_eq!(normalize_host("WWW.Example.COM").unwrap(), "example.com");
    assert_eq!(normalize_host("a.b.bank.co.uk").unwrap(), "bank.co.uk");
    assert_eq!(normalize_host("alice.github.io").unwrap(), "alice.github.io");
    assert_eq!(normalize_host("localhost").unwrap(), "localhost");
    assert_eq!(normalize_host("192.168.1.10").unwrap(), "192.168.1.10");
    assert_eq!(normalize_host("10.0.1.10").unwrap(), "10.0.1.10");
    assert_eq!(normalize_host("[::1]").unwrap(), "::1");
    for bad in ["", "https://bank.com", "bank.com/login", "user@bank.com", "bank com", "bank.com:8443", "a..b"] {
        assert_eq!(normalize_host(bad), Err(Error::BadHost), "{bad}");
    }
}
