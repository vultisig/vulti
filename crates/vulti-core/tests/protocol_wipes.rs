//! What the pairing and share code leaves in memory it gives back. This
//! binary's allocator looks through every block as it is freed, before
//! anything else can write there, for a secret that a test names.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::{Cell, UnsafeCell};
mod common;

use vulti_core::cosign::{enroll_part, seal_part};
use vulti_core::pairing::{Initiator, Offer, Purpose, Responder, SoftwareIdentity};
use vulti_core::pq_share::{self, Poly};
use vulti_core::quick::SoftwareDeviceKey;
use vulti_core::rng::OsRng;
use vulti_core::sharing::reshare_deal;

struct Looking;

#[global_allocator]
static ALLOCATOR: Looking = Looking;

const ROOM: usize = 256;

// Per thread, as the tests run side by side; no destructor and no
// allocation, so the allocator may read them.
thread_local! {
    static SECRET: UnsafeCell<[u8; ROOM]> = const { UnsafeCell::new([0; ROOM]) };
    static LEN: Cell<usize> = const { Cell::new(0) };
    static FOUND: Cell<usize> = const { Cell::new(0) };
}

unsafe fn look(block: *const u8, size: usize) {
    let _ = LEN.try_with(|len| {
        let n = len.get();
        if n == 0 || size < n {
            return;
        }
        let _ = SECRET.try_with(|s| {
            let secret = s.get() as *const u8;
            for at in 0..=size - n {
                // A block's unused end was never written: read it as is.
                if (0..n).all(|i| block.add(at + i).read_volatile() == *secret.add(i)) {
                    let _ = FOUND.try_with(|f| f.set(f.get() + 1));
                    return;
                }
            }
        });
    });
}

unsafe impl GlobalAlloc for Looking {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        System.alloc(layout)
    }
    unsafe fn dealloc(&self, block: *mut u8, layout: Layout) {
        look(block, layout.size());
        System.dealloc(block, layout)
    }
    /// Always moves, as growing in place would hide what a move leaves.
    unsafe fn realloc(&self, block: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        let new = System.alloc(Layout::from_size_align_unchecked(size, layout.align()));
        if !new.is_null() {
            std::ptr::copy_nonoverlapping(block, new, layout.size().min(size));
            self.dealloc(block, layout);
        }
        new
    }
}

/// How many blocks `run` frees with `secret` still in them.
fn freed_with<T>(secret: &[u8], run: impl FnOnce() -> T) -> usize {
    assert!((8..=ROOM).contains(&secret.len()));
    SECRET.with(|s| unsafe { (&mut *s.get())[..secret.len()].copy_from_slice(secret) });
    FOUND.with(|f| f.set(0));
    LEN.with(|l| l.set(secret.len()));
    drop(run());
    LEN.with(|l| l.set(0));
    FOUND.with(|f| f.get())
}

/// A scalar as it lies in memory.
fn in_memory<T: Copy>(value: &T) -> Vec<u8> {
    let at = value as *const T as *const u8;
    unsafe { std::slice::from_raw_parts(at, std::mem::size_of::<T>()) }.to_vec()
}

#[test]
fn the_allocator_sees_a_secret_that_is_freed_and_one_that_is_wiped() {
    use zeroize::Zeroize;
    let secret = [0xA7u8; 24];
    assert_eq!(freed_with(&secret, || secret.to_vec()), 1);
    assert_eq!(freed_with(&secret, || secret.to_vec().zeroize()), 0);
}

#[test]
fn a_code_leaves_no_copy_of_its_secret() {
    let me = SoftwareIdentity::generate(&mut OsRng);
    let init = Initiator::new(Purpose::Pair, &me, &mut OsRng).unwrap();
    let secret = init.offer().secret;
    let text = hex::encode_upper(secret);
    let qr = init.offer().to_qr();

    let read = || Offer::from_qr(&qr).unwrap();
    assert_eq!(freed_with(&secret, read), 0, "reading");
    // The code itself is the caller's to show and to wipe: it is kept here.
    let mut kept = Vec::with_capacity(2);
    let n = freed_with(&secret, || kept.push(init.offer().to_qr()));
    assert_eq!(n, 0, "writing, bytes");
    let n = freed_with(text.as_bytes(), || kept.push(init.offer().to_qr()));
    assert_eq!(n, 0, "writing, text");

    // The transcript is hashed over the offer's bytes.
    let phone = SoftwareIdentity::generate(&mut OsRng);
    let mut answer = None;
    let n = freed_with(&secret, || {
        answer = Some(Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap());
    });
    assert_eq!(n, 0, "answering");
}

#[test]
fn a_handshake_held_on_the_heap_is_wiped_when_dropped() {
    // The bindings keep each side of a handshake in a heap object between
    // its messages.
    let me = SoftwareIdentity::generate(&mut OsRng);
    let phone = SoftwareIdentity::generate(&mut OsRng);
    let init = Box::new(Initiator::new(Purpose::Pair, &me, &mut OsRng).unwrap());
    let secret = init.offer().secret;
    let (_, waiting) = Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
    let waiting = Box::new(waiting);
    assert_eq!(freed_with(&secret, || drop(waiting)), 0, "responder");
    assert_eq!(freed_with(&secret, || drop(init)), 0, "initiator");
    let offer = Box::new(Offer::from_qr(&qr_of(&me)).unwrap());
    let secret = offer.secret;
    assert_eq!(freed_with(&secret, || drop(offer)), 0, "offer");
}

fn qr_of(me: &SoftwareIdentity) -> String {
    Initiator::new(Purpose::Unlock, me, &mut OsRng)
        .unwrap()
        .offer()
        .to_qr()
}

#[test]
fn dealing_k_leaves_no_copy_of_it() {
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
    let secret = in_memory(&k);
    let n = freed_with(&secret, || Poly::new(k, 2, &mut OsRng).unwrap());
    assert_eq!(n, 0, "Poly::new");
    let n = freed_with(&secret, || {
        pq_share::deal(&k, 2, &[1, 2, 3], &mut OsRng).unwrap()
    });
    assert_eq!(n, 0, "deal");
}

#[test]
fn a_reshare_leaves_no_copy_of_the_weighted_share() {
    let shares = common::shares();
    let blob = serde_json::to_value(&shares[0]).unwrap();
    let share: p384::Scalar = serde_json::from_value(blob["secret"].clone()).unwrap();
    // Device 1's weight among 1 and 2, at zero: 2 / (2 - 1).
    let weighted = share + share;
    let n = freed_with(&in_memory(&weighted), || {
        reshare_deal(&shares[0], &[1, 2], 2, &mut OsRng).unwrap()
    });
    assert_eq!(n, 0);
}

#[test]
fn sealing_an_enrollment_part_leaves_no_copy_of_it() {
    let shares = common::shares();
    let part = enroll_part(&shares[0], &[1, 2], 6, &[7; 32]).unwrap();
    let blob = serde_json::to_value(&part).unwrap();
    let to = SoftwareDeviceKey::generate(&mut OsRng)
        .public_key()
        .unwrap();
    for half in ["x", "k"] {
        let text = blob[half].as_str().unwrap();
        let n = freed_with(text.as_bytes(), || {
            seal_part(&part, &to, &mut OsRng).unwrap()
        });
        assert_eq!(n, 0, "{half}");
    }
}

/// Not fixed here: frost-core 3.0.0 (`round1.rs`,
/// `nonce_generate_from_random_bytes`) hashes the random bytes and the
/// signing share from a `Vec` it frees without wiping. Run with
/// `--ignored` to see it; see reports/hardening/cproto.md in vulti-blood.
#[test]
#[ignore = "upstream: frost-core frees the nonce input unwiped"]
fn a_commitment_leaves_no_copy_of_the_signing_share() {
    use sha2::{Digest, Sha512};
    let ids = [1u8, 2, 3];
    let dealt = ids.map(|d| {
        vulti_core::sharing::dkg_deal_on::<vulti_core::Ed25519>(d, 2, b"w", &mut OsRng).unwrap()
    });
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let mine: std::collections::BTreeMap<u8, curve25519_dalek::Scalar> = dealt
        .iter()
        .map(|(s, d)| (d.dealer, s.share_for(1).unwrap()))
        .collect();
    let share = vulti_core::sharing::dkg_finalize(1, 2, &ids, b"w", &dealings, &mine).unwrap();
    let key_id = [9u8; 16];
    // The share of this key as frost-core holds it: the root share plus the
    // key's tweak (frost.rs `tweak`, group.rs `hash_to_scalar`).
    let mut h = Sha512::new();
    for part in [
        &b"vulti/ssh-key/v1"[..],
        &share.public.group_public.to_bytes(),
        &key_id,
    ] {
        h.update((part.len() as u32).to_be_bytes());
        h.update(part);
    }
    let t = curve25519_dalek::Scalar::from_bytes_mod_order_wide(&h.finalize().into());
    let blob = serde_json::to_value(&share).unwrap();
    let root: curve25519_dalek::Scalar = serde_json::from_value(blob["secret"].clone()).unwrap();
    let signing = (root + t).to_bytes();
    let n = freed_with(&signing, || {
        vulti_core::frost::commit(&share, &key_id).unwrap()
    });
    assert_eq!(n, 0);
}
