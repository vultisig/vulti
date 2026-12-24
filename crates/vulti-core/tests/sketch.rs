//! Sketches (docs/APP-PROTOCOL.md "Sketches"): what a device holds in about
//! 14 bits a record, in place of a summary's 32 bytes, at the start of every
//! connection. The other side sends what the sketch surely lacks; the
//! fingerprints say when the two copies are the same, and a sketch with a new
//! salt finds the rare record the last one hid.

mod common;

use common::{login, save, setup};
use vulti_core::rng::OsRng;
use vulti_core::sync::{Delta, Sketch, VaultLog};
use vulti_core::Error;

const NOW: u64 = 1000;

fn salt(i: u8) -> [u8; 16] {
    [i; 16]
}

/// One side's round: `to` sketches, `from` sends what that lacks.
fn round(
    vault: &vulti_core::vault::VaultPublic,
    from: &VaultLog,
    to: &mut VaultLog,
    s: [u8; 16],
) -> usize {
    let sketch = Sketch::unpack(&to.sketch(s).pack()).unwrap();
    let delta = from.delta_for_sketch(&sketch);
    let n = delta.records.len() + delta.retired.len();
    let wire = serde_json::to_vec(&delta).unwrap();
    to.apply(vault, &serde_json::from_slice(&wire).unwrap())
        .unwrap();
    n
}

/// Two devices: shared logins, then each with its own, edits and deletes
/// (so retirements, which reconcile signs) on both.
fn two_copies(
    shared: usize,
    only_a: usize,
    only_b: usize,
) -> (vulti_core::vault::VaultPublic, VaultLog, VaultLog) {
    let (vault, u) = setup();
    let (mut a, mut b) = (VaultLog::default(), VaultLog::default());
    for i in 0..shared {
        save(
            &vault,
            &u,
            &mut a,
            &login(&format!("s{i}"), &format!("s{i}.com"), "u", "pw", 10),
        );
    }
    common::sync(&vault, &mut a, &mut b);
    for i in 0..only_a {
        save(
            &vault,
            &u,
            &mut a,
            &login(&format!("a{i}"), &format!("a{i}.com"), "u", "pw", 20),
        );
    }
    for i in 0..only_b {
        save(
            &vault,
            &u,
            &mut b,
            &login(&format!("b{i}"), &format!("b{i}.com"), "u", "pw", 20),
        );
    }
    // Edits of shared logins: each reconcile retires the version it replaces.
    for i in 0..shared.min(5) {
        save(
            &vault,
            &u,
            &mut a,
            &login(&format!("s{i}"), &format!("s{i}.com"), "u", "pw-a", 30),
        );
    }
    for i in 5..shared.min(10) {
        save(
            &vault,
            &u,
            &mut b,
            &login(&format!("s{i}"), &format!("s{i}.com"), "u", "pw-b", 30),
        );
    }
    u.reconcile(&vault, &mut a, NOW, &mut OsRng).unwrap();
    u.reconcile(&vault, &mut b, NOW, &mut OsRng).unwrap();
    (vault, a, b)
}

#[test]
fn a_sketch_is_about_14_bits_a_record_and_packs_without_loss() {
    let (_, a, _) = two_copies(600, 0, 0);
    let s = a.sketch(salt(1));
    let packed = s.pack();
    let items = a.summary().records.len() + a.summary().retired.len();
    assert!(
        packed.len() < 53 + items * 15 / 8 + 8,
        "{} bytes for {items} items",
        packed.len()
    );
    // The summary it stands in for: 32 bytes an item, packed.
    assert!(
        packed.len() * 15 < a.summary().pack().unwrap().len(),
        "{} vs {}",
        packed.len(),
        a.summary().pack().unwrap().len()
    );
    assert_eq!(Sketch::unpack(&packed).unwrap(), s);
    assert_eq!(s.fingerprint(), a.fingerprint());
}

#[test]
fn an_empty_log_sketches_and_lacks_everything() {
    let (vault, a, _) = two_copies(20, 0, 0);
    let mut empty = VaultLog::default();
    let s = Sketch::unpack(&empty.sketch(salt(2)).pack()).unwrap();
    let delta = a.delta_for_sketch(&s);
    assert_eq!(
        delta.records.len() + delta.retired.len(),
        a.summary().records.len() + a.summary().retired.len()
    );
    empty.apply(&vault, &delta).unwrap();
    assert_eq!(empty.fingerprint(), a.fingerprint());
}

#[test]
fn a_sketch_never_brings_more_than_a_summary_would() {
    let (_, a, b) = two_copies(300, 120, 80);
    // What the sketches made of `b` have found, all together.
    let mut found = Delta::default();
    for i in 0..5 {
        let by_sketch = a.delta_for_sketch(&b.sketch(salt(10 + i)));
        let by_summary = a.delta_for(&b.summary());
        assert!(by_sketch
            .records
            .iter()
            .all(|r| by_summary.records.contains(r)));
        assert!(by_sketch
            .retired
            .keys()
            .all(|id| by_summary.retired.contains_key(id)));
        // And very nearly all of it: one in 4,096 is hidden, a retirement
        // as often as a record.
        let (got, all) = (size(&by_sketch), size(&by_summary));
        assert!(got + 5 >= all, "{got} of {all}");
        found.records.extend(by_sketch.records);
        found.retired.extend(by_sketch.retired);
    }
    // What one salt hides another shows.
    let by_summary = a.delta_for(&b.summary());
    assert!(!by_summary.retired.is_empty());
    assert!(by_summary.records.iter().all(|r| found.records.contains(r)));
    assert_eq!(found.retired, by_summary.retired);
}

fn size(d: &Delta) -> usize {
    d.records.len() + d.retired.len()
}

#[test]
fn rounds_with_new_salts_end_with_the_same_log_on_both() {
    let (vault, mut a, mut b) = two_copies(400, 1500, 300);
    let mut rounds = 0;
    while a.fingerprint() != b.fingerprint() {
        rounds += 1;
        assert!(rounds <= 4, "still different after {rounds} rounds");
        let snap_a = a.clone();
        round(&vault, &b, &mut a, salt(20 + rounds));
        round(&vault, &snap_a, &mut b, salt(40 + rounds));
    }
    assert_eq!(a, b);
}

#[test]
fn the_same_logs_have_the_same_fingerprint_and_send_nothing() {
    let (vault, mut a, mut b) = two_copies(200, 30, 40);
    common::sync(&vault, &mut a, &mut b);
    assert_eq!(a.fingerprint(), b.fingerprint());
    let d = a.delta_for_sketch(&b.sketch(salt(3)));
    assert!(d.records.is_empty() && d.retired.is_empty());
    // One record more on one side, and they differ.
    let lone = two_copies(1, 0, 0).1;
    let mut c = a.clone();
    assert!(c.add(&hex_record(&lone)));
    assert_ne!(c.fingerprint(), a.fingerprint());
}

/// A record of `log`, as its sealed bytes.
fn hex_record(log: &VaultLog) -> Vec<u8> {
    let d = log.delta_for(&VaultLog::default().summary());
    hex::decode(&d.records[0]).unwrap()
}

#[test]
fn a_malformed_sketch_is_refused() {
    let (_, a, _) = two_copies(50, 0, 0);
    let good = a.sketch(salt(4)).pack();
    let bad = |b: &[u8]| matches!(Sketch::unpack(b), Err(Error::Malformed));
    assert!(bad(&good[..good.len() - 1]), "cut short");
    assert!(bad(&[good.clone(), vec![0]].concat()), "a byte too many");
    assert!(bad(&[&[0xb1u8][..], &good[1..]].concat()), "another kind");
    let mut big = good.clone();
    big[49..53].copy_from_slice(&u32::MAX.to_be_bytes());
    assert!(bad(&big), "a count beyond the bytes");
    // A single item always takes 13 bits, leaving three real padding bits.
    // With many items the last byte can be full and the low bit already set.
    let mut one = VaultLog::default();
    assert!(one.add(&hex_record(&a)));
    let mut pad = one.sketch(salt(4)).pack();
    assert!(Sketch::unpack(&pad).is_ok());
    *pad.last_mut().unwrap() |= 1;
    assert!(bad(&pad), "nonzero padding");
    assert!(bad(&[]));
}

/// A vault of thousands of records: some pairs share a hash (about one in two
/// sketches at 4,500), and the sketch must still read back as it was made.
#[test]
fn a_big_sketch_reads_back_under_every_salt() {
    let (_, a, b) = two_copies(2500, 2000, 0);
    let items = a.summary().records.len() + a.summary().retired.len();
    assert!(items > 4500, "{items}");
    for i in 0..40u8 {
        let s = a.sketch([i; 16]);
        assert_eq!(Sketch::unpack(&s.pack()).unwrap(), s, "salt {i}");
        // b lacks the 2,000: very nearly all are found, and nothing b holds is sent.
        let by_sketch = a.delta_for_sketch(&Sketch::unpack(&b.sketch([i; 16]).pack()).unwrap());
        let want = a.delta_for(&b.summary()).records.len();
        assert!(
            by_sketch.records.len() + 10 >= want && by_sketch.records.len() <= want,
            "salt {i}: {} of {want}",
            by_sketch.records.len()
        );
    }
}
