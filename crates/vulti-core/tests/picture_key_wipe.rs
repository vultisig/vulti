//! Hiding and reading a picture key leave no copy of it behind: every block
//! of memory is looked at as it is freed. (Copies on the stack, and the
//! picture itself, which is the caller's, are not seen here.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use std::sync::OnceLock;
use vulti_core::emergency::{gallery_picture, HiddenKey};

const KEY: [u8; 16] = *b"\x91\x3c\x07\xe2\x5a\xb8\x64\x1f\xd3\x20\x8e\x75\xc9\x46\xfb\x1a";

struct Secrets {
    /// The key's 128 bits, a byte each.
    bits: Vec<u8>,
    /// Those, coded.
    coded: Vec<u8>,
}

static SECRETS: OnceLock<Secrets> = OnceLock::new();
static ON: AtomicBool = AtomicBool::new(false);
/// Blocks freed with: the key, its bits, its coded bits, the tile, soft values.
static LEFT: [AtomicUsize; 5] = [const { AtomicUsize::new(0) }; 5];
const NAMES: [&str; 5] = ["key", "bits", "coded bits", "tile", "soft values"];

/// Whether `b` is a tile: every cell plus or minus sqrt(0.7), plus or minus
/// sqrt(0.3).
fn is_tile(b: &[u8]) -> bool {
    b.len() == 4096
        && b.chunks_exact(4).all(|c| {
            let v = f32::from_le_bytes(c.try_into().expect("4")).abs();
            (v - 1.384_38).abs() < 1e-3 || (v - 0.288_94).abs() < 1e-3
        })
}

fn look(b: &[u8]) {
    let s = SECRETS.get().expect("set");
    let has = |p: &[u8]| b.len() >= p.len() && b.windows(p.len()).any(|w| w == p);
    let found = [
        // The key's first half, in blocks a key could be in.
        b.len() <= 4096 && has(&KEY[..8]),
        b.len() <= 4096 && has(&s.bits),
        b.len() <= 4096 && has(&s.coded[..64]),
        is_tile(b),
        // 498 f32.
        b.len() == 1992 && b.iter().any(|&v| v != 0),
    ];
    for (n, f) in LEFT.iter().zip(found) {
        n.fetch_add(f as usize, SeqCst);
    }
}

struct Watch;

unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if ON.load(SeqCst) && l.size() <= 4096 {
            look(std::slice::from_raw_parts(p, l.size()));
        }
        System.dealloc(p, l)
    }
}

#[global_allocator]
static ALLOC: Watch = Watch;

/// The code of docs/SPEC.md 6.18, for the first bits of the message.
fn encode(bits: &[u8]) -> Vec<u8> {
    let mut reg = 0u32;
    let mut out = vec![];
    for &b in bits {
        reg = ((reg << 1) | b as u32) & 0x7f;
        out.extend([0o133u32, 0o171, 0o165].map(|g| ((reg & g).count_ones() & 1) as u8));
    }
    out
}

#[test]
#[cfg_attr(debug_assertions, ignore)]
fn no_copy_of_a_picture_key_is_left() {
    let bits: Vec<u8> = KEY
        .iter()
        .flat_map(|b| (0..8).rev().map(move |i| (b >> i) & 1))
        .collect();
    let coded = encode(&bits);
    SECRETS.set(Secrets { bits, coded }).ok().expect("once");
    let key = HiddenKey::from_bytes(&KEY).expect("a key");
    let (w, h) = (900, 600);
    let pic = gallery_picture(1, w, h);
    ON.store(true, SeqCst);
    let m = key.hide(&pic, w, h).expect("holds a key");
    let back = HiddenKey::find(&m.rgba, m.width, m.height);
    ON.store(false, SeqCst);
    assert!(back.expect("reads") == key);
    let left: Vec<(&str, usize)> = NAMES
        .into_iter()
        .zip(LEFT.iter().map(|n| n.load(SeqCst)))
        .collect();
    assert!(left.iter().all(|&(_, n)| n == 0), "blocks left: {left:?}");
}
