//! Apps with different merges on one vault (SPEC.md 6.34): this one, the
//! released one (`old`, 336499a) and one from before change times. However
//! they sync, they settle on one state, and what this merge kept an older
//! one it reaches does not undo.
//!
//! A model of `UnlockedVault::reconcile` for authenticated records, with
//! the merge as a parameter: the newest version by (date, record id), the
//! rest merged into it and retired, then logins added twice made one.

#[path = "old/merge.rs"]
#[allow(dead_code)]
mod old;

use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use vulti_core::merge;
use vulti_core::vault::Entry;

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
    fn chance(&mut self, percent: usize) -> bool {
        self.below(100) < percent
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum App {
    /// This merge.
    New,
    /// The merge released apps have.
    Old,
    /// From before change times: the newest version wins whole.
    Before,
}
use App::*;

#[derive(Clone)]
struct Device {
    app: App,
    log: BTreeMap<String, Entry>,
    retired: BTreeSet<String>,
}

impl Device {
    fn new(app: App) -> Device {
        Device {
            app,
            log: BTreeMap::new(),
            retired: BTreeSet::new(),
        }
    }

    /// Seal `e` (the same entry never gives the same record twice) and add
    /// it to the log.
    fn seal(&mut self, rng: &mut Rng, e: Entry) -> String {
        let mut e = merge::compact(e);
        if self.app == Before {
            e.stamps.clear();
        }
        if e.deleted {
            e.password_history.clear();
        }
        let sealed = format!("{}{}", rng.next(), serde_json::to_string(&e).unwrap());
        let id = hex::encode(Sha256::digest(sealed.as_bytes()));
        self.log.insert(id.clone(), e);
        id
    }

    fn newest(&self, id: &str) -> Option<&Entry> {
        let of = self.log.iter().filter(|(_, e)| e.id == id);
        of.max_by_key(|(r, e)| (e.updated_at, *r)).map(|(_, e)| e)
    }

    /// An unlocked edit of what this device shows, at `at`.
    fn edit(&mut self, rng: &mut Rng, id: &str, at: u64, f: impl FnOnce(&mut Entry)) {
        let base = self.newest(id).unwrap().clone();
        let mut e = Entry {
            updated_at: at.max(base.updated_at + 1),
            ..base.clone()
        };
        f(&mut e);
        e.carry_password_history(&base, at);
        let e = merge::stamped(&e, Some(&base));
        self.seal(rng, e);
        self.reconcile(rng);
    }

    fn reconcile(&mut self, rng: &mut Rng) {
        let ids: BTreeSet<String> = self.log.values().map(|e| e.id.clone()).collect();
        let mut drop: Vec<String> = Vec::new();
        for id in &ids {
            let of = self.log.iter().filter(|(_, e)| e.id == *id);
            let mut of: Vec<(String, Entry)> = of.map(|(r, e)| (r.clone(), e.clone())).collect();
            of.sort_by(|a, b| (a.1.updated_at, &a.0).cmp(&(b.1.updated_at, &b.0)));
            let (record, newest) = of.pop().unwrap();
            if of.is_empty() {
                continue;
            }
            // In the order of their record ids, as `scan` meets them.
            of.sort_by(|a, b| a.0.cmp(&b.0));
            let others: Vec<Entry> = of.iter().map(|(_, e)| e.clone()).collect();
            drop.extend(of.into_iter().map(|(r, _)| r));
            let merged = match self.app {
                New => merge::merge_versions(&newest, &others).map(|e| (e, merge::LATER)),
                Old => old::merge_versions(&newest, &others).map(|e| (e, 1)),
                Before => None,
            };
            if let Some((e, later)) = merged {
                let updated_at = newest.updated_at + later;
                self.seal(rng, Entry { updated_at, ..e });
                drop.push(record);
            }
        }
        for r in drop {
            self.log.remove(&r);
            self.retired.insert(r);
        }
        let live: Vec<Entry> = self.log.values().filter(|e| !e.deleted).cloned().collect();
        if live.len() > 1 && live.iter().all(|e| e.password == live[0].password) {
            let newest = live.iter().map(|e| e.updated_at).max().unwrap();
            let (one, later) = match self.app {
                New => (merge::combine(&live).unwrap(), merge::LATER),
                Old => (old::combine(&live), 1),
                Before => return,
            };
            for e in live.iter().filter(|e| e.id != one.id) {
                let gone = Entry {
                    id: e.id.clone(),
                    created_at: e.created_at,
                    updated_at: newest + 1,
                    deleted: true,
                    ..Entry::default()
                };
                self.seal(rng, gone);
            }
            let updated_at = newest + later;
            self.seal(rng, Entry { updated_at, ..one });
        }
    }

    /// What `from` holds that this one lacks, as `VaultLog::apply` takes it.
    fn take(&mut self, from: &Device) {
        for r in &from.retired {
            self.log.remove(r);
            self.retired.insert(r.clone());
        }
        for (r, e) in &from.log {
            if !self.retired.contains(r) {
                self.log.insert(r.clone(), e.clone());
            }
        }
    }

    fn holds(&self) -> (&BTreeMap<String, Entry>, &BTreeSet<String>) {
        (&self.log, &self.retired)
    }
}

/// Records travel both ways between devices `a` and `b`.
fn exchange(devs: &mut [Device], a: usize, b: usize) {
    let (x, y) = (devs[a].clone(), devs[b].clone());
    devs[a].take(&y);
    devs[b].take(&x);
}

fn sync(rng: &mut Rng, devs: &mut [Device], a: usize, b: usize) {
    exchange(devs, a, b);
    devs[a].reconcile(rng);
    devs[b].reconcile(rng);
}

/// Every pair syncs until nothing changes: how many rounds that took.
/// Every device then holds the same records and retirements.
fn settle(rng: &mut Rng, devs: &mut [Device], what: &str) -> usize {
    for round in 0..12 {
        let before = devs.to_vec();
        for a in 0..devs.len() {
            for b in a + 1..devs.len() {
                sync(rng, devs, a, b);
            }
        }
        let still = devs
            .iter()
            .zip(&before)
            .all(|(d, b)| d.holds() == b.holds());
        if still && devs.windows(2).all(|w| w[0].holds() == w[1].holds()) {
            for id in ["a", "b"] {
                let n = devs[0].log.values().filter(|e| e.id == id).count();
                assert!(n <= 1, "{what}: {n} versions of {id}");
            }
            return round;
        }
    }
    let apps: Vec<App> = devs.iter().map(|d| d.app).collect();
    panic!("{what}: {apps:?} never settle");
}

fn change(rng: &mut Rng, e: &mut Entry) {
    let n = rng.below(4);
    match rng.below(6) {
        0 | 1 => e.password = format!("pw{n}"),
        2 => e.notes = ["", "note", "note\n\nmore", "zz"][n].into(),
        3 => e.label = ["", "work", "home", "bank"][n].into(),
        4 => e.username = format!("user{n}"),
        _ => e.quick = !e.quick,
    }
}

fn login(id: &str, at: u64) -> Entry {
    Entry {
        id: id.into(),
        host: "bank.com".into(),
        username: "alice".into(),
        password: "first".into(),
        created_at: at,
        updated_at: at,
        ..Entry::default()
    }
}

const FLEETS: [[App; 3]; 8] = [
    [New, New, New],
    [New, New, Old],
    [New, Old, Old],
    [Old, New, Old],
    [New, New, Before],
    [New, Before, Before],
    [New, Old, Before],
    [Before, Old, New],
];

const PAIRS: [(usize, usize); 3] = [(0, 1), (0, 2), (1, 2)];

/// The passwords an entry has or had, with nothing of when.
fn passwords(e: &Entry) -> BTreeSet<String> {
    let past = e.password_history.iter().map(|p| p.password.clone());
    past.chain([e.password.clone()])
        .filter(|p| !p.is_empty())
        .collect()
}

/// Each device edits one login apart; then they sync in every order of four
/// meetings. Every fleet settles on one state, and it is the same state whatever the
/// order where every device has this merge.
#[test]
fn every_fleet_settles_whatever_the_order() {
    let mut most = 0;
    for seed in 0..40 {
        for fleet in FLEETS {
            let mut rng = Rng(seed);
            let mut devs = fleet.map(Device::new);
            devs[0].seal(&mut rng, login("a", 10));
            settle(&mut rng, &mut devs, "at first");
            for d in &mut devs {
                for _ in 0..1 + rng.below(2) {
                    let at = 20 + rng.below(12) as u64;
                    let mut r = Rng(rng.next());
                    d.edit(&mut rng, "a", at, |e| change(&mut r, e));
                }
            }
            let mut ends: BTreeSet<String> = BTreeSet::new();
            for order in 0..81usize {
                let mut devs = devs.clone();
                for k in 0..4 {
                    let (a, b) = PAIRS[order / 3usize.pow(k) % 3];
                    sync(&mut rng, &mut devs, a, b);
                }
                let what = format!("seed {seed}, {fleet:?}, order {order}");
                most = most.max(settle(&mut rng, &mut devs, &what));
                let mut e = merge::normal(devs[0].log.values().next().unwrap());
                e.updated_at = 0;
                ends.insert(serde_json::to_string(&e).unwrap());
            }
            if fleet == [New; 3] {
                assert_eq!(ends.len(), 1, "seed {seed}: the order decides");
            }
        }
    }
    println!("at most {most} rounds to settle");
}

/// What a merge keeps, without the times of the past passwords (an older
/// app dates one lost to a merge by the merge) and the version's own.
fn kept(e: &Entry) -> (Entry, BTreeSet<String>, Vec<u64>) {
    let at = merge::FIELDS.iter().map(|f| merge::stamp(e, f)).collect();
    let plain = Entry {
        updated_at: 0,
        stamps: BTreeMap::new(),
        password_history: Vec::new(),
        ..e.clone()
    };
    (plain, passwords(e), at)
}

/// Every device holds the same versions and a device with this merge
/// unlocks before it hears that another retired one. The end is this
/// merge's whole result, whatever the older apps made of the versions
/// meanwhile and whichever way results then travel.
#[test]
fn an_older_app_undoes_nothing_this_merge_kept() {
    for seed in 0..60 {
        for fleet in FLEETS {
            let mut rng = Rng(seed);
            let mut devs = [New; 3].map(Device::new);
            devs[0].seal(&mut rng, login("a", 10));
            settle(&mut rng, &mut devs, "at first");
            for d in &mut devs {
                let at = 20 + rng.below(3) as u64;
                let mut r = Rng(rng.next());
                d.edit(&mut rng, "a", at, |e| change(&mut r, e));
            }
            for _ in 0..2 {
                for (a, b) in PAIRS {
                    exchange(&mut devs, a, b);
                }
            }
            for (d, app) in devs.iter_mut().zip(fleet) {
                d.app = app;
            }
            let new = fleet.iter().position(|a| *a == New).unwrap();
            let mut one = devs[new].clone();
            one.reconcile(&mut rng);
            let want = kept(one.log.values().next().unwrap());
            for order in 0..216usize {
                let mut devs = devs.clone();
                devs[new].reconcile(&mut rng);
                // The others unlock before they hear of it, or after.
                for (k, d) in devs.iter_mut().enumerate() {
                    if k != new && order / 27 >> (k % 2) & 1 == 1 {
                        d.reconcile(&mut rng);
                    }
                }
                for k in 0..3 {
                    let (a, b) = PAIRS[order / 3usize.pow(k) % 3];
                    if order >= 108 {
                        // The older app unlocks first, and what it retired
                        // is here before this device looks.
                        exchange(&mut devs, a, b);
                        for d in [a, b] {
                            if devs[d].app != New {
                                devs[d].reconcile(&mut rng);
                            }
                        }
                    }
                    sync(&mut rng, &mut devs, a, b);
                }
                let what = format!("seed {seed}, {fleet:?}, order {order}");
                settle(&mut rng, &mut devs, &what);
                let got = kept(devs[0].log.values().next().unwrap());
                assert_eq!(got, want, "{what}");
            }
        }
    }
}

/// Both merge the same two versions, and settle a tie differently. The
/// older app then hears of this merge, and what it retired is gone here
/// before this app looks: this merge's result must be the one it kept.
#[test]
fn a_tie_ends_as_this_merge_settles_it() {
    for seed in 0..200 {
        let mut rng = Rng(seed);
        let mut devs = [Old, New].map(Device::new);
        devs[0].seal(&mut rng, login("a", 10));
        settle(&mut rng, &mut devs, "at first");
        // The notes in the same second; the older app keeps the newer
        // version's. The username from one and the label from the other, so
        // that both write a merge.
        devs[0].edit(&mut rng, "a", 20, |e| e.notes = "zz".into());
        devs[0].edit(&mut rng, "a", 31, |e| e.label = "bank".into());
        devs[1].edit(&mut rng, "a", 20, |e| e.notes = "longer".into());
        devs[1].edit(&mut rng, "a", 30, |e| e.username = "kim".into());
        exchange(&mut devs, 0, 1);
        devs[1].reconcile(&mut rng);
        devs[0].reconcile(&mut rng);
        let there = devs[1].clone();
        devs[0].take(&there);
        devs[0].reconcile(&mut rng);
        let there = devs[0].clone();
        devs[1].take(&there);
        settle(&mut rng, &mut devs, "after");
        let e = devs[1].newest("a").unwrap();
        let got = (&*e.notes, &*e.label, &*e.username);
        assert_eq!(got, ("longer", "bank", "kim"), "seed {seed}");
    }
}

/// What no newer app can mend: an older one that merges first retires what
/// it does not keep, before this merge has seen it. As before this merge.
#[test]
fn an_older_app_that_merges_alone_still_loses_a_password() {
    let mut rng = Rng(1);
    let mut devs = [Old, New].map(Device::new);
    devs[0].seal(&mut rng, login("a", 10));
    settle(&mut rng, &mut devs, "at first");
    devs[1].edit(&mut rng, "a", 20, |e| e.password = "theirs".into());
    devs[0].edit(&mut rng, "a", 30, |e| e.password = "mine".into());
    let there = devs[1].clone();
    devs[0].take(&there);
    devs[0].reconcile(&mut rng);
    settle(&mut rng, &mut devs, "after");
    let got = passwords(devs[1].newest("a").unwrap());
    assert_eq!(got, ["first", "mine"].map(String::from).into());
}

/// Many edits, deletions and meetings in any order, with a login added
/// twice: every fleet settles.
#[test]
fn long_use_settles_in_every_fleet() {
    let mut most = 0;
    for seed in 0..500 {
        for fleet in FLEETS {
            let mut rng = Rng(seed);
            let mut devs = fleet.map(Device::new);
            devs[0].seal(&mut rng, login("a", 10));
            if rng.chance(50) {
                let mut twin = login("b", 11);
                twin.notes = "from the other import".into();
                devs[1].seal(&mut rng, twin);
            }
            let mut now = 20;
            for _ in 0..20 {
                now += rng.below(4) as u64;
                let at = rng.below(3);
                let ids: BTreeSet<String> = devs[at].log.values().map(|e| e.id.clone()).collect();
                let ids: Vec<String> = ids.into_iter().collect();
                if ids.is_empty() || rng.chance(35) {
                    let (a, b) = PAIRS[rng.below(3)];
                    exchange(&mut devs, a, b);
                    if rng.chance(70) {
                        devs[a].reconcile(&mut rng);
                    }
                    if rng.chance(70) {
                        devs[b].reconcile(&mut rng);
                    }
                    continue;
                }
                let id = ids[rng.below(ids.len())].clone();
                let gone = rng.chance(6);
                let mut r = Rng(rng.next());
                devs[at].edit(&mut rng, &id, now, |e| {
                    e.deleted = gone;
                    if !gone {
                        change(&mut r, e)
                    }
                });
            }
            let what = format!("seed {seed}, {fleet:?}");
            most = most.max(settle(&mut rng, &mut devs, &what));
        }
    }
    println!("at most {most} rounds to settle");
}
