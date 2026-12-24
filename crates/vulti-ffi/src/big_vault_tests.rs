//! A big vault (a password import): delta parts that fit a link frame, the
//! quick key memo, and reconcile opening only new records.

use super::*;
use vulti_core::quick::SoftwareDeviceKey;

struct Key(SoftwareDeviceKey, std::sync::atomic::AtomicU32);

impl DeviceKeyProvider for Key {
    fn ecdh(&self, p: Vec<u8>) -> Result<Vec<u8>> {
        self.1.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        let peer = p256::PublicKey::from_sec1_bytes(&p).unwrap();
        Ok(self.0.ecdh(&peer).unwrap().to_vec())
    }
}

impl Key {
    fn uses(&self) -> u32 {
        self.1.load(std::sync::atomic::Ordering::SeqCst)
    }
}

fn login(i: usize) -> Entry {
    Entry {
        id: format!("{i:032x}"),
        host: format!("site{i}.com"),
        username: format!("user{i}"),
        password: format!("pw-{i}"),
        notes: String::new(),
        quick: true,
        created_at: 100,
        updated_at: 100,
        deleted: false,
        file: None,
        totp: None,
        passkey: None,
        edit_of: None,
        password_history: vec![],
        item: None,
        login_url: None,
        owner_code: false,
        retired_at: 0,
        second_factor: None,
        keeps_password: false,
        changes: Vec::new(),
        note_line: String::new(),
        label: String::new(),
        alt_hosts: Vec::new(),
        agent_change: false,
    }
}

fn vault() -> (Vault, UnlockedVault) {
    let group = <p384::SecretKey as p384::elliptic_curve::Generate>::generate_from_rng(&mut OsRng)
        .public_key();
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
    let (vault, unlocked) = vault::VaultPublic::create(&group, &k, &mut OsRng).unwrap();
    (Vault(vault), UnlockedVault::new(unlocked))
}

#[test]
fn delta_parts_fit_and_each_applies_on_its_own() {
    let (vault, unlocked) = vault();
    let (a, b) = (VaultLog::new(), VaultLog::new());
    for i in 0..300 {
        a.add(unlocked.seal_entry(&vault, login(i)).unwrap());
    }
    // An edit, so there are retirements too.
    let mut edited = login(7);
    edited.updated_at = 200;
    a.add(unlocked.seal_entry(&vault, edited).unwrap());
    unlocked.reconcile(&vault, &a, 300).unwrap();

    let max = 32 * 1024;
    let parts = a.delta_parts_for(b.summary().unwrap(), max).unwrap();
    assert!(parts.len() > 2, "{} parts", parts.len());
    assert!(parts.iter().all(|p| p.len() as u64 <= max));
    let whole = a.delta_for(b.summary().unwrap()).unwrap();
    assert!(whole.len() as u64 > max);
    // Applied one by one, in any order, they add up to the whole delta.
    for p in parts.into_iter().rev() {
        b.apply(&vault, p).unwrap();
    }
    assert_eq!(a.summary().unwrap(), b.summary().unwrap());
    // Nothing left: one empty part, so the other side still gets a `delta`.
    let rest = b.delta_parts_for(a.summary().unwrap(), max).unwrap();
    assert_eq!(rest.len(), 1);
    let applied = b.apply(&vault, rest[0].clone()).unwrap();
    assert_eq!((applied.records_added, applied.records_retired), (0, 0));
}

#[test]
fn a_record_bigger_than_a_part_gets_one_to_itself() {
    let (vault, unlocked) = vault();
    let log = VaultLog::new();
    let mut big = login(1);
    big.notes = "n".repeat(4000);
    log.add(unlocked.seal_entry(&vault, big).unwrap());
    log.add(unlocked.seal_entry(&vault, login(2)).unwrap());
    let parts = log
        .delta_parts_for(VaultLog::new().summary().unwrap(), 1024)
        .unwrap();
    assert_eq!(parts.len(), 2);
}

#[test]
fn the_memo_asks_the_key_only_for_new_sites() {
    let entries: Vec<Entry> = (0..200).map(login).collect();
    let key = Arc::new(Key(
        SoftwareDeviceKey::generate(&mut OsRng),
        Default::default(),
    ));
    let memo = QuickKeyMemo::new();
    let first = QuickStore::rebuild_with(key.clone(), memo.clone(), entries.clone(), 0).unwrap();
    let full = key.uses();
    // One per site name (each site here has its own): its host slot and name slot come from one answer.
    assert_eq!(full, 200);
    let mut more = entries.clone();
    more.push(login(999));
    let second = QuickStore::rebuild_with(key.clone(), memo.clone(), more, 0).unwrap();
    // The new site's name: one answer for its slot and its bare-name slot.
    assert_eq!(key.uses() - full, 1);
    assert_eq!(first.count() + 2, second.count());
    // The same store a plain rebuild makes: every login is found.
    let plain = QuickStore::rebuild(key.clone(), entries, 0).unwrap();
    assert_eq!(first.count(), plain.count());
    let got = second.get(key.clone(), "site999.com".into()).unwrap();
    assert_eq!(got[0].password, "pw-999");
    assert_eq!(
        second.get(key.clone(), "site3.com".into()).unwrap()[0].password,
        "pw-3"
    );
    // Cleared at lock: the next rebuild asks the key for everything again.
    memo.clear();
    assert_eq!(memo.count(), 0);
    let before = key.uses();
    QuickStore::rebuild_with(key.clone(), memo, (0..200).map(login).collect(), 0).unwrap();
    assert_eq!(key.uses() - before, full);
}

#[test]
fn reconcile_after_a_save_reads_the_save_and_every_other_entry() {
    let (vault, unlocked) = vault();
    let log = VaultLog::new();
    for i in 0..50 {
        log.add(unlocked.seal_entry(&vault, login(i)).unwrap());
    }
    unlocked.reconcile(&vault, &log, 300).unwrap();
    let mut edited = login(4);
    edited.password = "new".into();
    edited.updated_at = 200;
    log.add(unlocked.seal_entry(&vault, edited).unwrap());
    let cached = unlocked.reconcile(&vault, &log, 300).unwrap();
    // The same log read back from its bytes gives the same entries.
    let bytes = log.to_bytes().unwrap();
    let again = unlocked
        .reconcile(&vault, &VaultLog::from_bytes(bytes).unwrap(), 300)
        .unwrap();
    assert_eq!(cached.entries, again.entries);
    assert_eq!(
        cached
            .entries
            .iter()
            .find(|e| e.id == login(4).id)
            .unwrap()
            .password,
        "new"
    );
    assert_eq!(cached.entries.len(), 50);
}

#[test]
fn the_memo_sealed_to_the_vault_makes_the_next_unlock_need_no_key() {
    let (_, unlocked) = vault();
    let entries: Vec<Entry> = (0..100).map(login).collect();
    let key = Arc::new(Key(
        SoftwareDeviceKey::generate(&mut OsRng),
        Default::default(),
    ));
    let public = vec![4u8; 65];
    let memo = QuickKeyMemo::new();
    QuickStore::rebuild_with(key.clone(), memo.clone(), entries.clone(), 0).unwrap();
    let sealed = memo.seal(&unlocked, public.clone());
    // Nothing readable on disk: no host, no secret.
    assert!(!String::from_utf8_lossy(&sealed).contains("site"));

    // The next session: opened, it rebuilds without the key.
    let next = QuickKeyMemo::open(&unlocked, public.clone(), sealed.clone());
    assert_eq!(next.count(), memo.count());
    let before = key.uses();
    let store = QuickStore::rebuild_with(key.clone(), next.clone(), entries.clone(), 0).unwrap();
    assert_eq!(key.uses(), before);
    assert_eq!(
        store.get(key.clone(), "site42.com".into()).unwrap()[0].password,
        "pw-42"
    );

    // Another device key, another vault, or a damaged file: an empty memo.
    assert_eq!(
        QuickKeyMemo::open(&unlocked, vec![5u8; 65], sealed.clone()).count(),
        0
    );
    let (_, other) = vault();
    assert_eq!(
        QuickKeyMemo::open(&other, public.clone(), sealed.clone()).count(),
        0
    );
    let mut damaged = sealed;
    let last = damaged.len() - 1;
    damaged[last] ^= 1;
    assert_eq!(QuickKeyMemo::open(&unlocked, public, damaged).count(), 0);
}

#[test]
fn the_memo_keeps_only_the_sites_the_store_holds() {
    let key = Arc::new(Key(
        SoftwareDeviceKey::generate(&mut OsRng),
        Default::default(),
    ));
    let memo = QuickKeyMemo::new();
    QuickStore::rebuild_with(key.clone(), memo.clone(), (0..50).map(login).collect(), 0).unwrap();
    let all = memo.count();
    QuickStore::rebuild_with(key.clone(), memo.clone(), (0..10).map(login).collect(), 0).unwrap();
    assert!(memo.count() < all / 3, "{} of {all}", memo.count());
}
