//! No memory that `totp` gives back still holds a one-time code's secret: an
//! allocator that looks at every block as it is freed. (Alone in this file:
//! the allocator is the whole test binary's.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use vulti_core::totp::{parse_otpauth, Totp};
use zeroize::Zeroize;

/// The secret, whole and as device 1's and 2's pieces, as bytes and as text:
/// eight bytes of each are enough to know it by.
static NEEDLES: [std::sync::OnceLock<[u8; 8]>; 7] = [const { std::sync::OnceLock::new() }; 7];
static WATCHING: AtomicBool = AtomicBool::new(false);
static LEFT_BEHIND: AtomicUsize = AtomicUsize::new(0);

struct Watch;

// `realloc` is GlobalAlloc's own: a new block, a copy, and `dealloc` of the old.
unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // Zeroed, so that a block holds nothing its owner did not write.
        System.alloc_zeroed(l)
    }

    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if WATCHING.load(Ordering::Relaxed) {
            let block = std::slice::from_raw_parts(p, l.size());
            let known = |w: &[u8]| {
                let w: Vec8 = std::array::from_fn(|i| w[i].to_ascii_uppercase());
                NEEDLES.iter().any(|n| n.get() == Some(&w))
            };
            if block.windows(8).any(known) {
                LEFT_BEHIND.fetch_add(1, Ordering::Relaxed);
            }
        }
        System.dealloc(p, l);
    }
}

type Vec8 = [u8; 8];

#[global_allocator]
static ALLOCATOR: Watch = Watch;

/// How many blocks with the secret in them were freed while `f` ran.
fn left_behind(f: impl FnOnce()) -> usize {
    LEFT_BEHIND.store(0, Ordering::Relaxed);
    WATCHING.store(true, Ordering::Relaxed);
    f();
    WATCHING.store(false, Ordering::Relaxed);
    LEFT_BEHIND.load(Ordering::Relaxed)
}

#[test]
fn nothing_freed_still_holds_the_secret() {
    // Twenty bytes of ASCII, none of it a lower-case letter: a needle is
    // compared in upper case, for the text people type in lower case.
    const BYTES: &[u8; 20] = b"12345678901234567890";
    const TEXT: &str = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    let key = [7u8; 32];
    let whole = Totp::from_secret(TEXT, "Shop", "bob").unwrap();
    let pieces = [1, 2].map(|x| whole.piece_for(x, &key).unwrap());
    let first8 = |b: &[u8]| -> Vec8 { b[..8].try_into().unwrap() };
    let bytes_of = |t: &Totp| -> Vec8 {
        let b = base32::decode(base32::Alphabet::Rfc4648 { padding: false }, &t.secret).unwrap();
        std::array::from_fn(|i| b[i].to_ascii_uppercase())
    };
    NEEDLES[0].set(first8(BYTES)).unwrap();
    NEEDLES[1].set(first8(TEXT.as_bytes())).unwrap();
    NEEDLES[2].set(first8(b"GEZD GNB")).unwrap();
    for (i, p) in pieces.iter().enumerate() {
        NEEDLES[3 + 2 * i].set(first8(p.secret.as_bytes())).unwrap();
        NEEDLES[4 + 2 * i].set(bytes_of(p)).unwrap();
    }

    // The watch itself works.
    assert_eq!(left_behind(|| drop(TEXT.to_string())), 1);

    let wipe = |mut t: Totp| t.zeroize();
    assert_eq!(left_behind(|| wipe(whole.clone())), 0, "zeroize");
    assert_eq!(
        left_behind(|| wipe(
            Totp::from_secret("gezd gnbvgy3tqojqgezdgnbvgy3tqojq=", "", "").unwrap()
        )),
        0,
        "from_secret"
    );
    let odd = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ-G";
    assert_eq!(
        left_behind(|| wipe(Totp::from_secret(odd, "", "").unwrap())),
        0,
        "{odd}"
    );
    for bad in [
        "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ8",
        "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQG!",
    ] {
        assert_eq!(
            left_behind(|| assert!(Totp::from_secret(bad, "", "").is_err())),
            0,
            "{bad}"
        );
    }
    let link = format!("otpauth://totp/Shop:bob?secret={TEXT}&issuer=Shop");
    assert_eq!(
        left_behind(|| wipe(parse_otpauth(&link).unwrap())),
        0,
        "parse_otpauth"
    );
    let bad = format!("{link}&digits=9");
    assert_eq!(
        left_behind(|| assert!(parse_otpauth(&bad).is_err())),
        0,
        "a refused link"
    );
    for algorithm in ["SHA1", "SHA256", "SHA512"] {
        let t = parse_otpauth(&format!("{link}&algorithm={algorithm}")).unwrap();
        assert_eq!(
            left_behind(|| t.code_at(59).unwrap().0.zeroize()),
            0,
            "{algorithm}"
        );
    }
    let fixed = Totp::fixed_value("12345678901234567890").unwrap();
    assert_eq!(
        left_behind(|| fixed.code_at(0).unwrap().0.zeroize()),
        0,
        "a fixed value"
    );
    assert_eq!(
        left_behind(|| wipe(Totp::fixed_value(" 12345678901234567890").unwrap())),
        0,
        "fixed_value"
    );
    assert_eq!(
        left_behind(|| wipe(whole.piece_for(1, &key).unwrap())),
        0,
        "piece_for"
    );
    assert_eq!(
        left_behind(|| wipe(Totp::join(&pieces[0], &pieces[1]).unwrap())),
        0,
        "join"
    );
}
