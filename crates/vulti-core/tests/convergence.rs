//! Many devices, random edits, random merges: every device ends with the
//! same vault, and nothing a device wrote is lost or doubled.
//!
//! Guards the bugs found by hand on real devices where devices that edited
//! on their own and synced in some order disagreed, ended with two entries
//! for one login, or lost notes (net-vault-bugs b1-34, b3-02, b5-17, b3-12,
//! b3-13, b3-06/b5-22 for the 1500-login import).
//!
//! The simulation is seeded and deterministic in what it does; only the
//! ciphertexts (and so record ids, which break ties) differ from run to run.

mod common;

use common::{login, CTX, MEMBERS};
use std::cell::Cell;
use std::collections::{BTreeMap, BTreeSet, HashMap};
use vulti_core::pq_share;
use vulti_core::quick::normalize_host;
use vulti_core::sharing::{dkg_deal, dkg_finalize, KeyShare};
use vulti_core::sync::{Delta, PendingSave, Resolution, VaultLog};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

/// SplitMix64: a seeded generator, so a failure replays.
struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }
    fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
    fn chance(&mut self, percent: u64) -> bool {
        self.next() % 100 < percent
    }
    fn pick<'a, T>(&mut self, v: &'a [T]) -> Option<&'a T> {
        (!v.is_empty()).then(|| &v[self.below(v.len())])
    }
}

thread_local! {
    static SEED: Cell<u64> = const { Cell::new(0) };
}

/// The crypto randomness of a test thread, seeded too ([`seed_crypto`]):
/// keys, ciphertexts and so record ids, the order records travel in, are
/// the same on every run, so a failing seed replays exactly. Test only.
#[derive(Clone, Copy)]
struct Det;

fn seed_crypto(seed: u64) {
    SEED.with(|s| s.set(seed ^ 0x5EED_5EED_5EED_5EED));
}

impl rand_core::TryRng for Det {
    type Error = core::convert::Infallible;
    fn try_next_u32(&mut self) -> Result<u32, Self::Error> {
        Ok(self.try_next_u64()? as u32)
    }
    fn try_next_u64(&mut self) -> Result<u64, Self::Error> {
        Ok(SEED.with(|s| {
            let mut r = Rng(s.get());
            let v = r.next();
            s.set(r.0);
            v
        }))
    }
    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Self::Error> {
        for chunk in dst.chunks_mut(8) {
            let v = self.try_next_u64()?.to_le_bytes();
            chunk.copy_from_slice(&v[..chunk.len()]);
        }
        Ok(())
    }
}

impl rand_core::TryCryptoRng for Det {}

/// A vault of three devices, from [`Det`]: `common::dkg_k` and `create`.
fn seeded_vault(seed: u64) -> (VaultPublic, Vec<KeyShare>) {
    seed_crypto(seed);
    let dealt: Vec<_> = MEMBERS
        .iter()
        .map(|&m| dkg_deal(m, 2, CTX, &mut Det).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut Det);
    let ks = pq_share::deal(&k, 2, &MEMBERS, &mut Det).unwrap();
    let shares: Vec<KeyShare> = MEMBERS
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, p384::Scalar> = dealt
                .iter()
                .zip(MEMBERS)
                .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            dkg_finalize(me, 2, &MEMBERS, CTX, &dealings, &shares)
                .unwrap()
                .with_pq(ks[&me])
        })
        .collect();
    let vault = VaultPublic::create(&shares[0].public.group_public, &k, &mut Det)
        .unwrap()
        .0;
    (vault, shares)
}

fn unlock(vault: &VaultPublic, a: &KeyShare, b: &KeyShare) -> UnlockedVault {
    let ch = vault.challenge().unwrap();
    let partials = [
        partial_unlock(a, &ch, &mut Det).unwrap(),
        partial_unlock(b, &ch, &mut Det).unwrap(),
    ];
    vault
        .unlock(
            &a.public,
            &partials,
            &[(a.id, a.pq.unwrap()), (b.id, b.pq.unwrap())],
        )
        .unwrap()
}

fn locked_save(vault: &VaultPublic, log: &mut VaultLog, e: &Entry) {
    assert!(log.add(&vault.seal_entry(e, &mut Det).unwrap()));
}

/// Sites as people save them: the same domain under several spellings.
const DOMAINS: &[&str] = &[
    "southbank.com.au",
    "kiln.com",
    "google.com",
    "google.de",
    "northbank.com.au",
    "github.com",
    "github.io",
    "harbour.com",
    "bank.co.uk",
    "example.org",
];

fn spelled(rng: &mut Rng, domain: &str) -> String {
    match rng.below(5) {
        0 => format!("www.{domain}"),
        1 => format!("login.{domain}"),
        2 => domain.to_ascii_uppercase(),
        _ => domain.to_owned(),
    }
}

/// One device's copy and its unlocked session (each device its own, as in
/// the apps: a session's cache of opened records is per device).
struct Device {
    log: VaultLog,
    u: UnlockedVault,
    /// The live entries as this device last read them.
    view: Vec<Entry>,
    pending: Vec<PendingSave>,
}

/// Every authenticated version ever written, anywhere: per entry id the one
/// that must win, by the core's own rule (newest, then the greater record
/// id). Whatever order records travel in, that one is what every device
/// must end with.
#[derive(Default)]
struct Archive {
    best: HashMap<String, (u64, String, Entry)>,
    seen: BTreeSet<String>,
}

impl Archive {
    fn note(&mut self, u: &UnlockedVault, sealed_hex: &str) {
        let sealed = hex::decode(sealed_hex).unwrap();
        let record = hex::encode(<sha2::Sha256 as sha2::Digest>::digest(&sealed));
        if !self.seen.insert(record.clone()) {
            return;
        }
        let (mut e, authenticated) = u.open_record(&sealed).unwrap();
        // Reconcile hands entries out without their change times.
        e.stamps.clear();
        if !authenticated {
            return;
        }
        let rank = (e.updated_at, record.clone());
        match self.best.get(&e.id) {
            Some((at, r, _)) if (*at, r.clone()) >= rank => {}
            _ => {
                self.best.insert(e.id.clone(), (rank.0, rank.1, e));
            }
        }
    }

    /// The live entries every device must end with.
    fn expected(&self) -> BTreeMap<String, Entry> {
        self.best
            .iter()
            .filter(|(_, (_, _, e))| !e.deleted)
            .map(|(id, (_, _, e))| (id.clone(), e.clone()))
            .collect()
    }
}

/// Reconcile `d` at `now`, noting every record the reconcile wrote.
fn reconcile(vault: &VaultPublic, d: &mut Device, now: u64, archive: &mut Archive) {
    let before = d.log.summary();
    let got = d.u.reconcile(vault, &mut d.log, now, &mut Det).unwrap();
    for r in d.log.delta_for(&before).records {
        archive.note(&d.u, &r);
    }
    assert!(
        got.dropped == 0,
        "nothing a device wrote is invalid: {got:?}"
    );
    d.view = got.entries;
    d.pending = got.pending;
}

/// An unlocked save on `d`, then the reconcile the apps run after it.
fn write(vault: &VaultPublic, d: &mut Device, e: &Entry, now: u64, archive: &mut Archive) {
    let sealed = d.u.seal_entry(vault, e, &mut Det).unwrap();
    assert!(d.log.add(&sealed));
    archive.note(&d.u, &hex::encode(&sealed));
    reconcile(vault, d, now, archive);
}

/// What `from` sends `to`, over the wire as JSON.
fn delta(from: &VaultLog, to: &VaultLog) -> Delta {
    let d = from.delta_for(&to.summary());
    serde_json::from_slice(&serde_json::to_vec(&d).unwrap()).unwrap()
}

/// Two copies hold the same vault: the same records and the same retired
/// ids. (Which signed batch retired an id may differ: two devices that each
/// retire a superseded record sign their own batch, and neither sends its
/// own for an id the other already has retired. Sync compares ids only.)
fn same(a: &VaultLog, b: &VaultLog) -> bool {
    let (x, y) = (a.summary(), b.summary());
    x.records == y.records && x.retired == y.retired
}

fn two<T>(v: &mut [T], a: usize, b: usize) -> (&mut T, &mut T) {
    assert_ne!(a, b);
    if a < b {
        let (x, y) = v.split_at_mut(b);
        (&mut x[a], &mut y[0])
    } else {
        let (x, y) = v.split_at_mut(a);
        (&mut y[0], &mut x[b])
    }
}

/// The live logins that share a site and username: none may.
fn duplicates(entries: &[Entry]) -> Vec<(String, String)> {
    let mut seen = BTreeMap::<(String, String), usize>::new();
    for e in entries
        .iter()
        .filter(|e| e.item.is_none() && e.file.is_none())
    {
        let host = normalize_host(&e.host).unwrap_or_else(|_| e.host.clone());
        *seen.entry((host, e.username.clone())).or_default() += 1;
    }
    seen.into_iter()
        .filter(|(_, n)| *n > 1)
        .map(|(k, _)| k)
        .collect()
}

fn devices(vault: &VaultPublic, s: &[KeyShare], n: usize) -> Vec<Device> {
    (0..n)
        .map(|i| Device {
            log: VaultLog::default(),
            u: unlock(vault, &s[i % s.len()], &s[(i + 1) % s.len()]),
            view: Vec::new(),
            pending: Vec::new(),
        })
        .collect()
}

/// Sync every pair both ways and reconcile, until nothing changes.
fn settle(vault: &VaultPublic, devs: &mut [Device], clock: &mut u64, archive: &mut Archive) {
    for round in 0.. {
        assert!(round < 8, "devices never settle");
        for a in 0..devs.len() {
            for b in a + 1..devs.len() {
                let (x, y) = two(devs, a, b);
                let (to_x, to_y) = (delta(&y.log, &x.log), delta(&x.log, &y.log));
                x.log.apply(vault, &to_x).unwrap();
                y.log.apply(vault, &to_y).unwrap();
            }
        }
        let before: Vec<VaultLog> = devs.iter().map(|d| d.log.clone()).collect();
        for d in devs.iter_mut() {
            *clock += 1;
            reconcile(vault, d, *clock, archive);
        }
        let all_same = devs.windows(2).all(|w| same(&w[0].log, &w[1].log));
        let still = devs.iter().zip(&before).all(|(d, b)| same(&d.log, b));
        if all_same && still {
            return;
        }
    }
}

fn assert_converged(devs: &[Device], archive: &Archive, when: &str) {
    for d in &devs[1..] {
        assert!(
            same(&d.log, &devs[0].log),
            "{when}: every device holds the same log"
        );
        assert_eq!(
            d.view, devs[0].view,
            "{when}: every device reads the same vault"
        );
        assert_eq!(
            d.pending, devs[0].pending,
            "{when}: and the same pending saves"
        );
    }
    let dups = duplicates(&devs[0].view);
    assert!(
        dups.is_empty(),
        "{when}: two entries for one login: {dups:?}"
    );
    let got: BTreeMap<String, Entry> = devs[0]
        .view
        .iter()
        .map(|e| (e.id.clone(), e.clone()))
        .collect();
    let want = archive.expected();
    let lost: Vec<_> = want
        .iter()
        .filter(|(id, e)| got.get(*id) != Some(e))
        .map(|(id, e)| (id, got.get(id).map(|g| g.updated_at), e.updated_at))
        .take(5)
        .collect();
    assert!(
        lost.is_empty(),
        "{when}: the newest version of each entry wins: {lost:?}"
    );
    assert_eq!(
        got.len(),
        want.len(),
        "{when}: no entry appears from nowhere"
    );
}

/// The 1500-login file of b2-03/b3-06: the same domain under several
/// usernames, subdomains and `www.`, as a password manager exports it.
fn import_file(rng: &mut Rng, n: usize) -> Vec<(String, String, String, String)> {
    (0..n)
        .map(|i| {
            let host = if i % 3 == 0 {
                let d = DOMAINS[rng.below(DOMAINS.len())];
                spelled(rng, d)
            } else {
                format!("site{}.example.com", i / 2)
            };
            let notes = if i % 4 == 0 {
                format!("imported note {i}")
            } else {
                String::new()
            };
            (host, format!("imp{i}"), format!("imp-pw-{i}"), notes)
        })
        .collect()
}

#[test]
fn devices_editing_on_their_own_converge_in_any_merge_order() {
    // Seeds run side by side: each thread seeds its own randomness.
    std::thread::scope(|s| {
        for (seed, import) in [(1u64, 1500), (7, 300), (11, 300)] {
            s.spawn(move || simulate(seed, 3, 200, import));
        }
    });
}

/// The simulation over more seeds, smaller vaults. Before the early copy of
/// a login was folded into it (`fold_early_logins`), about 4 seeds in 10 ended
/// with two entries for one login.
#[test]
#[ignore = "slow (about a minute): cargo test -p vulti-core --test convergence -- --ignored devices_converge"]
fn devices_converge_without_duplicates_over_many_seeds() {
    let bad: Vec<u64> = (1..=30u64)
        .filter(|&seed| std::panic::catch_unwind(|| simulate(seed, 3, 200, 100)).is_err())
        .collect();
    assert!(bad.is_empty(), "failing seeds: {bad:?}");
}

/// Device A has a login and edits it while locked (the quick store's Edit,
/// or an agent's). The edit reaches unlocked device C before the login
/// itself does (a sync cut off part way, or relayed by a device that had
/// only the edit). C finds no such login and keeps the edit as a new login;
/// once the login arrives, that early copy is folded into it: one entry,
/// and the edit waits for review as it would have had it come in order.
#[test]
fn a_locked_edit_that_arrives_before_its_login_does_not_duplicate_it() {
    let (vault, s) = seeded_vault(9);
    let mut devs = devices(&vault, &s, 3);
    let mut archive = Archive::default();
    let mut e = login("a", "bank.com", "alice", "pw1", 10);
    e.notes = "security question: blue".into();
    write(&vault, &mut devs[0], &e, 10, &mut archive);

    // Device 0 (now locked) edits the notes from its quick store.
    let edit = Entry {
        id: "z".into(),
        notes: "security question: blue\nPIN 1234".into(),
        edit_of: Some("alice".into()),
        changes: vec!["notes".into()],
        updated_at: 20,
        ..e.clone()
    };
    let sealed = vault.seal_entry(&edit, &mut Det).unwrap();
    assert!(devs[0].log.add(&sealed));
    // Only the edit reaches device 2, which is unlocked and reads it.
    assert!(devs[2].log.add(&sealed));
    reconcile(&vault, &mut devs[2], 30, &mut archive);
    // Then everything syncs.
    let mut clock = 40;
    settle(&vault, &mut devs, &mut clock, &mut archive);
    let alices: Vec<_> = devs[0]
        .view
        .iter()
        .filter(|e| e.username == "alice")
        .collect();
    assert_eq!(alices.len(), 1, "one login: {alices:#?}");
    // Not applied behind the user's back: the login is as it was, and the
    // edit waits for review on every device.
    assert_eq!(alices[0].notes, "security question: blue");
    for d in &devs {
        assert!(
            d.pending
                .iter()
                .any(|p| p.notes.contains("PIN 1234") && p.edit_of.as_deref() == Some("alice")),
            "the edit waits for review: {:?}",
            d.pending
        );
    }
}

/// The same with a new password: the early copy never puts its password on
/// the login; it waits for review, naming only the password.
#[test]
fn an_early_copy_never_changes_the_login_without_review() {
    let (vault, s) = seeded_vault(4);
    let mut devs = devices(&vault, &s, 3);
    let mut archive = Archive::default();
    let e = login("a", "shop.com", "bo", "pw-real", 10);
    write(&vault, &mut devs[0], &e, 10, &mut archive);
    let edit = Entry {
        id: "z".into(),
        password: "pw-locked".into(),
        edit_of: Some("bo".into()),
        changes: vec!["password".into()],
        updated_at: 20,
        ..e.clone()
    };
    let sealed = vault.seal_entry(&edit, &mut Det).unwrap();
    assert!(devs[2].log.add(&sealed));
    reconcile(&vault, &mut devs[2], 30, &mut archive);
    assert!(
        devs[2]
            .view
            .iter()
            .any(|x| x.username == "bo" && x.password == "pw-locked"),
        "(device 2, without the login, keeps the edit as a login of its own)"
    );
    let mut clock = 40;
    settle(&vault, &mut devs, &mut clock, &mut archive);
    for d in &devs {
        let bos: Vec<_> = d.view.iter().filter(|x| x.username == "bo").collect();
        assert_eq!(bos.len(), 1, "one login");
        assert_eq!(bos[0].password, "pw-real", "the login keeps its password");
        let p = d
            .pending
            .iter()
            .find(|p| p.password == "pw-locked")
            .expect("the new password waits for review");
        assert!(
            p.changes.password && !p.changes.notes,
            "naming only the password"
        );
    }
}

fn simulate(seed: u64, n_devices: usize, ops: usize, import_size: usize) {
    let mut rng = Rng(seed);
    let (vault, s) = seeded_vault(seed);
    let mut devs = devices(&vault, &s, n_devices);
    let mut archive = Archive::default();
    let mut clock: u64 = 1_000;
    let mut next = 0usize;
    let import_at = rng.below(ops / 4).max(1);

    for op in 0..ops {
        clock += 10;
        let now = clock;
        next += 1;
        let di = rng.below(n_devices);
        if op == import_at {
            // A big import on one device, saved in one go then read.
            let d = &mut devs[di];
            for (i, (host, user, pw, notes)) in
                import_file(&mut rng, import_size).into_iter().enumerate()
            {
                let mut e = login(&format!("imp-{seed}-{i}"), &host, &user, &pw, now);
                e.notes = notes;
                let sealed = d.u.seal_entry(&vault, &e, &mut Det).unwrap();
                assert!(d.log.add(&sealed));
                archive.note(&d.u, &hex::encode(&sealed));
            }
            reconcile(&vault, d, now, &mut archive);
            continue;
        }
        match rng.below(100) {
            // Unlocked Add: a new login (its own username, so never a
            // second entry for a login that exists).
            0..=11 => {
                let d = DOMAINS[rng.below(DOMAINS.len())];
                let host = spelled(&mut rng, d);
                let mut e = login(
                    &format!("e{next}"),
                    &host,
                    &format!("user{next}"),
                    &format!("pw{next}"),
                    now,
                );
                if rng.chance(50) {
                    e.notes = format!("notes {next}");
                }
                write(&vault, &mut devs[di], &e, now, &mut archive);
            }
            // Unlocked edits of what this device sees: password, notes,
            // label, or a delete.
            12..=39 => {
                let d = &mut devs[di];
                let Some(old) = rng.pick(&d.view).cloned() else {
                    continue;
                };
                let mut e = Entry {
                    updated_at: now,
                    ..old.clone()
                };
                match rng.below(10) {
                    0..=3 => {
                        e.password = format!("pw{next}");
                        e.carry_password_history(&old, now);
                    }
                    4..=6 => e.notes = format!("{}\nmore {next}", old.notes),
                    7..=8 => {
                        e.label = vulti_core::vault::LABELS[rng.below(11)].to_owned();
                    }
                    _ => {
                        e.deleted = true;
                        e.password_history.clear();
                        e.login_url = None;
                    }
                }
                write(&vault, d, &e, now, &mut archive);
            }
            // Locked Add of a new login: a small pool, so several devices
            // save the same new login, each with its own password.
            40..=49 => {
                let e = login(
                    &format!("x{next}"),
                    &format!("locked{}.example", rng.below(15)),
                    "lk",
                    &format!("lpw{next}"),
                    now,
                );
                locked_save(&vault, &mut devs[di].log, &e);
            }
            // Locked Edit (the quick store's Edit, an agent's label): it
            // names what it changes, and carries the device's own copy of
            // the rest, possibly out of date.
            50..=59 => {
                let d = &mut devs[di];
                let Some(old) = rng.pick(&d.view).cloned() else {
                    continue;
                };
                let mut changes = Vec::new();
                let mut e = Entry {
                    id: format!("z{next}"),
                    updated_at: now,
                    edit_of: Some(old.username.clone()),
                    password_history: Vec::new(),
                    login_url: None,
                    alt_hosts: Vec::new(),
                    agent_change: false,
                    ..old.clone()
                };
                if rng.chance(40) {
                    e.password = format!("lockpw{next}");
                    changes.push("password".to_owned());
                }
                if rng.chance(40) {
                    e.notes = format!("{}\nlocked {next}", old.notes);
                    changes.push("notes".to_owned());
                }
                if changes.is_empty() || rng.chance(30) {
                    e.label = vulti_core::vault::LABELS[rng.below(11)].to_owned();
                    changes.push("label".to_owned());
                }
                e.changes = changes;
                locked_save(&vault, &mut d.log, &e);
            }
            // Merges: two-way, one-way, or cut off part way.
            _ => {
                let mut b = rng.below(n_devices - 1);
                if b >= di {
                    b += 1;
                }
                let (x, y) = two(&mut devs, di, b);
                match rng.below(3) {
                    0 => {
                        let (to_x, to_y) = (delta(&y.log, &x.log), delta(&x.log, &y.log));
                        x.log.apply(&vault, &to_x).unwrap();
                        y.log.apply(&vault, &to_y).unwrap();
                    }
                    1 => {
                        let to_x = delta(&y.log, &x.log);
                        x.log.apply(&vault, &to_x).unwrap();
                    }
                    _ => {
                        // The link drops after some frames.
                        let parts = delta(&y.log, &x.log).split(4096);
                        let keep = rng.below(parts.len() + 1);
                        for p in parts.into_iter().take(keep) {
                            x.log.apply(&vault, &p).unwrap();
                        }
                    }
                }
                if rng.chance(60) {
                    reconcile(&vault, x, now, &mut archive);
                }
                if rng.chance(40) {
                    reconcile(&vault, y, now + 1, &mut archive);
                }
            }
        }
    }

    // Merging is a set union: commutative, idempotent, associative.
    for a in 0..n_devices {
        for b in a + 1..n_devices {
            let (x, y) = (&devs[a].log, &devs[b].log);
            let mut xy = x.clone();
            xy.merge_from(&vault, y).unwrap();
            let mut yx = y.clone();
            yx.merge_from(&vault, x).unwrap();
            assert!(
                same(&xy, &yx),
                "seed {seed}: merge {a}<-{b} equals {b}<-{a}"
            );
            let again = xy.clone();
            let applied = xy.merge_from(&vault, y).unwrap();
            assert!(
                same(&xy, &again) && applied == Default::default(),
                "seed {seed}: merging twice changes nothing"
            );
        }
    }
    if n_devices >= 3 {
        let mut l = devs[0].log.clone();
        l.merge_from(&vault, &devs[1].log).unwrap();
        l.merge_from(&vault, &devs[2].log).unwrap();
        let mut r = devs[1].log.clone();
        r.merge_from(&vault, &devs[2].log).unwrap();
        let mut r2 = devs[0].log.clone();
        r2.merge_from(&vault, &r).unwrap();
        assert!(same(&l, &r2), "seed {seed}: merge order does not matter");
    }

    settle(&vault, &mut devs, &mut clock, &mut archive);
    assert_converged(&devs, &archive, &format!("seed {seed}"));
    assert!(
        devs[0].view.len() >= import_size,
        "seed {seed}: the import is all there ({} entries)",
        devs[0].view.len()
    );

    // A reconcile of a settled vault writes nothing.
    for d in devs.iter_mut() {
        let before = d.log.clone();
        clock += 1;
        reconcile(&vault, d, clock, &mut archive);
        assert!(d.log == before, "seed {seed}: reconcile is idempotent");
    }

    // Every pending save names the entry it is for, which exists.
    let ids: BTreeSet<&str> = devs[0].view.iter().map(|e| e.id.as_str()).collect();
    for p in &devs[0].pending {
        assert!(!p.matches.is_empty() && p.matches.iter().all(|m| ids.contains(m.as_str())));
        assert!(
            !p.changes.label || p.changes.password || p.changes.notes,
            "seed {seed}: a label-only edit is applied, never held: {p:?}"
        );
    }

    // The user reviews every pending save on one device and presses
    // Update: each sets only what it names, the login keeps the rest
    // (b1-30, b1-34: "Update would wipe notes").
    let d0 = &mut devs[0];
    for _ in 0..500 {
        let Some(p) = d0.pending.first().cloned() else {
            break;
        };
        let target = p.matches[0].clone();
        let before = d0.view.iter().find(|e| e.id == target).unwrap().clone();
        clock += 1;
        let written = d0.log.summary();
        d0.u.resolve(
            &vault,
            &mut d0.log,
            &p.record,
            Resolution::Update {
                entry_id: target.clone(),
            },
            clock,
            &mut Det,
        )
        .unwrap();
        for r in d0.log.delta_for(&written).records {
            archive.note(&d0.u, &r);
        }
        reconcile(&vault, d0, clock, &mut archive);
        let after = d0.view.iter().find(|e| e.id == target).unwrap();
        let c = p.changes;
        assert_eq!(
            &after.password,
            if c.password {
                &p.password
            } else {
                &before.password
            }
        );
        assert_eq!(
            &after.notes,
            if c.notes { &p.notes } else { &before.notes },
            "seed {seed}: notes change only when the save names them"
        );
        assert_eq!(after.username, before.username);
        if !c.label {
            assert_eq!(after.label, before.label, "seed {seed}: the label stays");
        }
        assert_eq!(after.host, before.host);
        assert_eq!(after.created_at, before.created_at);
    }
    assert!(
        devs[0].pending.is_empty(),
        "seed {seed}: every save was reviewed"
    );

    settle(&vault, &mut devs, &mut clock, &mut archive);
    assert_converged(&devs, &archive, &format!("seed {seed}, after review"));
}

/// Two devices edit different fields of one login without seeing each
/// other's edit. With a whole-entry newest-wins merge one edit is lost.
#[test]
fn edits_of_different_fields_on_two_devices_both_survive() {
    let (vault, s) = seeded_vault(5);
    let mut devs = devices(&vault, &s, 2);
    let mut archive = Archive::default();
    let mut e = login("a", "bank.com", "alice", "pw1", 10);
    e.notes = "security question: blue".into();
    write(&vault, &mut devs[0], &e, 10, &mut archive);
    let mut clock = 20;
    settle(&vault, &mut devs, &mut clock, &mut archive);

    let base = devs[0].view[0].clone();
    let notes = Entry {
        notes: "security question: blue\nPIN 1234".into(),
        updated_at: 100,
        ..base.clone()
    };
    let mut pw = Entry {
        password: "pw2".into(),
        updated_at: 101,
        ..base.clone()
    };
    pw.carry_password_history(&base, 101);
    write(&vault, &mut devs[0], &notes, 100, &mut archive);
    write(&vault, &mut devs[1], &pw, 101, &mut archive);
    settle(&vault, &mut devs, &mut clock, &mut archive);
    let got = &devs[0].view[0];
    assert_eq!(got.password, "pw2");
    assert_eq!(got.notes, "security question: blue\nPIN 1234");
}

/// A label-only locked edit (an agent's) applied on a device that has not
/// yet seen a newer notes edit: the reconcile writes the whole login from
/// its own copy, dated `now`, so the notes edit is lost.
#[test]
fn a_locked_label_edit_never_undoes_a_notes_edit_it_has_not_seen() {
    let (vault, s) = seeded_vault(5);
    let mut devs = devices(&vault, &s, 2);
    let mut archive = Archive::default();
    write(
        &vault,
        &mut devs[0],
        &login("a", "bank.com", "alice", "pw1", 10),
        10,
        &mut archive,
    );
    let mut clock = 20;
    settle(&vault, &mut devs, &mut clock, &mut archive);
    let base = devs[0].view[0].clone();

    // Device 0 edits the notes at 100.
    let notes = Entry {
        notes: "keep me".into(),
        updated_at: 100,
        ..base.clone()
    };
    write(&vault, &mut devs[0], &notes, 100, &mut archive);
    // An agent's label edit reaches device 1, which has not seen it yet,
    // and device 1 reconciles later (its clock: 200).
    let label = Entry {
        id: "z".into(),
        label: "finance".into(),
        edit_of: Some("alice".into()),
        changes: vec!["label".into()],
        updated_at: 90,
        ..base.clone()
    };
    locked_save(&vault, &mut devs[1].log, &label);
    reconcile(&vault, &mut devs[1], 200, &mut archive);
    settle(&vault, &mut devs, &mut clock, &mut archive);
    let got = &devs[0].view[0];
    assert_eq!(got.label, "finance");
    assert_eq!(got.notes, "keep me");
}
