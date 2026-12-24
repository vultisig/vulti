//! What a call that handles keys leaves on the stack below its caller: no
//! private key, no `k`, nothing made of a passphrase. Read back as the dead
//! memory it is, so on 64-bit ARM only, where the sizes were measured.
#![cfg(target_arch = "aarch64")]

mod common;

use common::{create, dkg_k, try_unlock, MEMBERS};
use p256::elliptic_curve::PrimeField;
use vulti_core::emergency::open_emergency_key;
use vulti_core::rng::OsRng;
use vulti_core::seal3::{self, HybridSecret};

const DEPTH: usize = 512 * 1024;

/// The stack from here down, overwritten.
#[inline(never)]
fn clear() {
    std::hint::black_box(&mut [0u8; DEPTH]);
}

/// How often `needle` is in the stack from here down.
#[inline(never)]
fn count(needle: &[u8]) -> usize {
    let below = std::mem::MaybeUninit::<[u8; DEPTH]>::uninit();
    let start = std::hint::black_box(below.as_ptr().cast::<u8>());
    let at = |i: usize| unsafe { start.add(i).read_volatile() };
    (0..DEPTH - needle.len())
        .filter(|&i| needle.iter().enumerate().all(|(j, b)| at(i + j) == *b))
        .count()
}

/// How often each needle is left by `call`, on a thread with room to look.
fn left(needles: Vec<Vec<u8>>, call: impl Fn() + Send + 'static) -> Vec<usize> {
    let look = move || {
        let found = |n: &Vec<u8>| {
            clear();
            call();
            count(n)
        };
        needles.iter().map(found).collect()
    };
    std::thread::Builder::new()
        .stack_size(16 << 20)
        .spawn(look)
        .unwrap()
        .join()
        .unwrap()
}

/// A hybrid secret, and pieces of its ML-KEM private key.
fn secret() -> (HybridSecret, Vec<Vec<u8>>) {
    let seed: [u8; 64] = std::array::from_fn(|i| (i * 91 + 5) as u8);
    let pair = libcrux_ml_kem::mlkem768::generate_key_pair(seed);
    let pieces = [0, 600, 1136].map(|i| pair.sk()[i..i + 16].to_vec());
    (
        HybridSecret::from_parts([1; 48], seed).unwrap(),
        pieces.into(),
    )
}

#[test]
fn it_would_be_seen() {
    let (_, pieces) = secret();
    let seed: [u8; 64] = std::array::from_fn(|i| (i * 91 + 5) as u8);
    let found = left(pieces, move || {
        std::hint::black_box(libcrux_ml_kem::mlkem768::generate_key_pair(seed));
    });
    assert!(found.iter().all(|n| *n > 0), "{found:?}");
}

#[test]
fn a_hybrid_open_leaves_no_private_key() {
    let (s, pieces) = secret();
    let sealed = seal3::seal(&s.public(), b"hello", b"", &mut OsRng).unwrap();
    let own = s.clone();
    let opened = left(pieces.clone(), move || {
        std::hint::black_box(seal3::open(&own, &sealed, b"").unwrap());
    });
    let public = left(pieces, move || {
        std::hint::black_box(s.public());
    });
    assert_eq!((opened, public), (vec![0; 3], vec![0; 3]));
}

#[test]
fn an_unlock_leaves_no_k_once_locked() {
    let (shares, k) = dkg_k(&MEMBERS);
    let vault = create(&shares, &k).0;
    let mut limbs = k.to_repr().to_vec();
    limbs.reverse();
    let found = left(vec![limbs], move || {
        drop(try_unlock(&vault, &shares[0], &shares[1]).unwrap())
    });
    assert_eq!(found, [0]);
}

/// The two states PBKDF2 runs on, which do for the passphrase.
#[test]
fn a_passphrase_leaves_no_state_that_stands_for_it() {
    let states = [INNER, OUTER].map(|s| s.map(u32::to_ne_bytes).concat());
    let code = format!("VULTIK1:050A{}", "00".repeat(16 + 12 + 116 + 16));
    let found = left(states.into(), move || {
        assert!(open_emergency_key(&code, "a long passphrase").is_err())
    });
    assert_eq!(found, [0, 0]);
}

/// SHA-256's state after the block of "a long passphrase" ^ 0x36, and ^ 0x5c.
const INNER: [u32; 8] = [
    0xb93bff2e, 0xbc80b1b3, 0x948397a3, 0xe0351314, 0xfbb6c559, 0x1dc46a4c, 0xa1f8c401, 0x2f0393ee,
];
const OUTER: [u32; 8] = [
    0xb7c31868, 0xa3e4a5c8, 0x57a79d5f, 0x10732a00, 0x57041fa2, 0x8b486119, 0x8423e74d, 0x1b95b82e,
];
