//! Every parser of what another device, a relay or a file gives sync and the
//! activity log, on made and damaged input: no panic, no input that takes
//! more than its size, and what is taken in reads back the same.
//!
//! Seeded, so a failure replays. `FUZZ_N` sets how many inputs each gets
//! (20,000 without it).

mod common;

use common::{locked_save, login, save, setup, sync};
use std::time::Instant;
use vulti_core::activity::{self, kind, ActivityBox, Event};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Delta, Sketch, Summary, VaultLog};
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

/// Whether two messages say the same.
fn same<T: serde::Serialize>(a: &T, b: &T) -> bool {
    serde_json::to_string(a).unwrap() == serde_json::to_string(b).unwrap()
}

/// SplitMix64.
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
        (self.next() % n.max(1) as u64) as usize
    }
}

/// `seed` damaged in a few places: bits, bytes, lengths, pieces cut, put in
/// twice or moved; now and then nothing but noise behind the first byte.
fn damage(r: &mut Rng, seed: &[u8]) -> Vec<u8> {
    if r.below(16) == 0 {
        let mut b: Vec<u8> = (0..r.below(200)).map(|_| r.next() as u8).collect();
        if let (Some(x), Some(y)) = (b.first_mut(), seed.first()) {
            *x = *y;
        }
        return b;
    }
    let mut b = seed.to_vec();
    for _ in 0..1 + r.below(4) {
        if b.is_empty() {
            break;
        }
        let at = r.below(b.len());
        let to = (at + r.below(80)).min(b.len());
        match r.below(8) {
            0 => b[at] ^= 1 << r.below(8),
            1 => b[at] = r.next() as u8,
            2 => b.truncate(at),
            3 => drop(b.drain(at..to)),
            4 => {
                let piece = b[at..to].to_vec();
                b.splice(at..at, piece);
            }
            5 => {
                let n = [0, 1, 255, 1 << 16, u32::MAX, u32::MAX / 32][r.below(6)];
                let end = (at + 4).min(b.len());
                b.splice(at..end, n.to_be_bytes());
            }
            6 => b.push(r.next() as u8),
            _ => {
                // What JSON trips over.
                let bits: [&[u8]; 8] = [
                    b"\"",
                    b"{",
                    b"[[[[[[[[",
                    b"null",
                    b"-1",
                    b"1e999",
                    b"\\ud800",
                    b"18446744073709551615",
                ];
                b.splice(at..to.min(at + 2), bits[r.below(8)].iter().copied());
            }
        }
    }
    b
}

/// Runs `f` on damaged copies of `seeds`; `f` says whether it was taken.
fn fuzz(name: &str, seeds: &[Vec<u8>], mut f: impl FnMut(&mut Rng, &[u8]) -> bool) {
    let n: usize = std::env::var("FUZZ_N").map_or(20_000, |n| n.parse().unwrap());
    let mut r = Rng(0x5EED);
    let (mut taken, mut bytes, mut slowest) = (0, 0, std::time::Duration::ZERO);
    let start = Instant::now();
    for _ in 0..n {
        let seed = &seeds[r.below(seeds.len())];
        let input = damage(&mut r, seed);
        bytes += input.len();
        let t = Instant::now();
        taken += f(&mut r, &input) as usize;
        slowest = slowest.max(t.elapsed());
    }
    let s = start.elapsed().as_secs_f64();
    println!(
        "{name}: {n} inputs, {bytes} bytes, {taken} taken, {s:.1} s, {:.0} a second, slowest {slowest:?}",
        n as f64 / s
    );
}

/// A log with records, waiting saves, and retirements in several batches.
fn log(v: &VaultPublic, u: &UnlockedVault) -> VaultLog {
    let mut log = VaultLog::default();
    for i in 0..4 {
        let e = login("a", "bank.com", "al", &format!("pw{i}"), 10 + i);
        save(v, u, &mut log, &e);
        u.reconcile(v, &mut log, 100 + i, &mut OsRng).unwrap();
    }
    locked_save(v, &mut log, &login("x", "bank.com", "al", "new", 50));
    log
}

#[test]
fn packed_messages() {
    let (v, u) = setup();
    let log = log(&v, &u);
    let summary = log.summary();
    let delta = log.delta_for(&Summary::default());
    fuzz("Summary::unpack", &[summary.pack().unwrap()], |_, b| {
        let Ok(s) = Summary::unpack(b) else {
            return false;
        };
        assert!(same(&Summary::unpack(&s.pack().unwrap()).unwrap(), &s));
        log.delta_for(&s);
        true
    });
    fuzz(
        "Delta::unpack and apply",
        &[delta.pack().unwrap()],
        |_, b| {
            let Ok(d) = Delta::unpack(b) else {
                return false;
            };
            assert!(same(&Delta::unpack(&d.pack().unwrap()).unwrap(), &d));
            let mut other = log.clone();
            if other.apply(&v, &d).is_err() {
                assert!(other == log, "a refused delta changes nothing");
            }
            true
        },
    );
    let mut big = VaultLog::default();
    for i in 0..300u32 {
        big.add(&i.to_be_bytes());
    }
    let sketches = [&log, &big, &VaultLog::default()].map(|l| l.sketch([7; 16]).pack());
    fuzz("Sketch::unpack", &sketches, |_, b| {
        let Ok(s) = Sketch::unpack(b) else {
            return false;
        };
        assert!(s.pack() == b, "one way to write a sketch");
        log.delta_for_sketch(&s);
        true
    });
}

#[test]
fn stored_logs_and_json_messages() {
    let (v, u) = setup();
    let log = log(&v, &u);
    let delta = log.delta_for(&Summary::default());
    let json = [serde_json::to_vec(&log).unwrap()];
    fuzz("VaultLog JSON, sent on", &json, |r, b| {
        let Ok(mut l) = serde_json::from_slice::<VaultLog>(b) else {
            return false;
        };
        l.sketch([1; 16]);
        l.delta_for(&Summary::default()).pack();
        // Reading it opens and signs: a part of them.
        if r.below(200) == 0 {
            u.reconcile(&v, &mut l, 1_000, &mut OsRng).unwrap();
            // It only ever says what another device can take in.
            let mut other = log.clone();
            sync(&v, &mut l, &mut other);
            assert!(same(&l.summary(), &other.summary()));
        }
        true
    });
    let json = [serde_json::to_vec(&delta).unwrap()];
    fuzz("Delta JSON and apply", &json, |_, b| {
        let Ok(d) = serde_json::from_slice::<Delta>(b) else {
            return false;
        };
        let mut other = log.clone();
        if other.apply(&v, &d).is_err() {
            assert!(other == log);
        }
        true
    });
    let json = [serde_json::to_vec(&log.summary()).unwrap()];
    fuzz("Summary JSON", &json, |_, b| {
        serde_json::from_slice::<Summary>(b).is_ok_and(|s| log.delta_for(&s).pack().is_some())
    });
}

/// Every part applies on its own, all of them are the whole, and a part is
/// over the size asked for only when one record or batch alone is.
#[test]
fn split_deltas() {
    let mut r = Rng(9);
    let n: usize = std::env::var("FUZZ_N").map_or(2_000, |n| n.parse().unwrap());
    let hex = |r: &mut Rng, n: usize| -> String {
        (0..n)
            .map(|_| char::from_digit(r.below(16) as u32, 16).unwrap())
            .collect()
    };
    let start = Instant::now();
    for _ in 0..n {
        let (mut retired, mut batches) = (serde_json::Map::new(), serde_json::Map::new());
        for _ in 0..r.below(4) {
            let b = hex(&mut r, 64);
            let ids: Vec<String> = (0..1 + r.below(12)).map(|_| hex(&mut r, 64)).collect();
            for id in ids.iter().filter(|_| r.below(4) > 0) {
                retired.insert(id.clone(), format!("b:{b}").into());
            }
            let sig = hex(&mut r, 80);
            batches.insert(b, serde_json::json!({"ids": ids, "ec": sig, "pq": sig}));
        }
        batches.retain(|b, _| retired.values().any(|x| x.as_str().unwrap()[2..] == **b));
        let records: Vec<String> = (0..r.below(8))
            .map(|_| {
                let n = r.below(600);
                hex(&mut r, n)
            })
            .collect();
        let whole = serde_json::json!({"records": records, "retired": retired, "batches": batches});
        let whole: Delta = serde_json::from_value(whole).unwrap();
        let max = r.below(4_000);
        let mut all = Delta::default();
        for part in whole.clone().split(max) {
            for b in part.retired.values() {
                assert!(part.batches.contains_key(&b[2..]), "it applies on its own");
            }
            let json = serde_json::to_string(&part).unwrap().len();
            let alone = part.records.len() + part.retired.len() <= 1;
            let biggest = part
                .batches
                .values()
                .map(|b| serde_json::to_string(b).unwrap().len());
            assert!(
                alone || json <= max + biggest.max().unwrap_or(0) + 200,
                "{json} for {max}"
            );
            all.records.extend(part.records);
            all.retired.extend(part.retired);
            all.batches.extend(part.batches);
        }
        assert!(same(&all, &whole));
    }
    let s = start.elapsed().as_secs_f64();
    println!(
        "Delta::split: {n} deltas, {s:.1} s, {:.0} a second",
        n as f64 / s
    );
}

#[test]
fn activity_boxes_and_records() {
    let (v, u) = setup();
    let event = |i: u64| Event::new(kind::GET, "bank.com", "al", 2, 1_000 + i, &mut OsRng);
    let mut b = ActivityBox::new(&mut OsRng);
    for i in 0..5 {
        b.record(&v, &event(i), &[], &mut OsRng).unwrap();
    }
    fuzz("ActivityBox::from_bytes", &[b.to_bytes()], |r, bytes| {
        // Mostly the right length, which is all it checks before the cells.
        let mut whole = bytes.to_vec();
        if r.below(8) > 0 {
            whole.resize(b.to_bytes().len(), 0);
        }
        let Ok(got) = ActivityBox::from_bytes(&whole) else {
            return false;
        };
        assert!(got.to_bytes() == whole);
        // Opening one tries a key on each cell: a part of them.
        if r.below(2_000) == 0 {
            assert!(got.open(&u, 1).len() <= activity::BOX_CELLS);
        }
        true
    });
    let events: Vec<Event> = (0..30).map(event).collect();
    let record = activity::record_entry(1, &events, 2_000);
    fuzz(
        "activity records",
        &[record.notes.clone().into_bytes()],
        |_, bytes| {
            let e = Entry {
                notes: String::from_utf8_lossy(bytes).into_owned(),
                ..record.clone()
            };
            let Some((_, read)) = activity::read_record(&e) else {
                return false;
            };
            let again = activity::record_entry(1, &read, 2_000);
            assert!(again.notes.len() <= record.notes.len().max(8_192));
            let shown = activity::events_of(&[e, again]);
            assert!(shown.len() <= read.len().max(1));
            true
        },
    );
}
