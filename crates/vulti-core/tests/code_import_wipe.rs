//! No memory that `code_import` gives back still holds a one-time code's
//! secret: an allocator that looks at every block as it is freed. (Alone in
//! this file: the allocator is the whole test binary's.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use vulti_core::code_import::{parse_export, parse_migration, plan};
use vulti_core::vault::Entry;
use vulti_core::Error;
use zeroize::Zeroize;

/// Eight bytes to know the secret by, in upper case: as bytes, as text, as
/// text someone put spaces in, and in a transfer code.
static NEEDLES: [&[u8; 8]; 4] = [b"12345678", b"GEZDGNBV", b"GEZD GNB", b"MZQ1NJC4"];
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
            let has = |n: &[u8; 8]| block.windows(8).any(|w| w.eq_ignore_ascii_case(n));
            if NEEDLES.iter().any(|n| has(n)) {
                LEFT_BEHIND.fetch_add(1, Ordering::Relaxed);
            }
        }
        System.dealloc(p, l);
    }
}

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

const TEXT: &str = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

#[test]
fn nothing_freed_still_holds_a_secret() {
    // The watch itself works.
    assert_eq!(left_behind(|| drop(TEXT.to_string())), 1);

    let aegis = |secret: &str, more: &str| {
        format!(
            r#"{{"header":{{}},"db":{{"entries":[{{"type":"totp","name":"bob","issuer":"Shop","info":{{"secret":"{secret}","digits":6}}}}{more}]}}}}"#
        )
    };
    let two_fas = |secret: &str| {
        format!(
            r#"{{"services":[{{"name":"Shop","secret":"{secret}","otp":{{"account":"bob"}}}}]}}"#
        )
    };
    let spaced = "gezd gnbv gy3t qojq gezd gnbv gy3t qojq";
    let one = |uri: &str| format!("otpauth://totp/Shop:bob?secret={uri}");
    let read = [
        aegis(TEXT, ""),
        aegis(spaced, ""),
        // As Gson writes "=".
        aegis(&format!("{TEXT}\\u003d\\u003d"), ""),
        two_fas(TEXT),
        one(TEXT),
        one(&spaced.replace(' ', "%20")),
        // A letter that counts for nothing.
        one(&format!("{TEXT}-G")),
        // Skipped, for one reason or another.
        one(&format!("{TEXT}&digits=9")),
        one(&format!("{TEXT}&secret={TEXT}")),
        one(&format!("{TEXT}1")),
        one(&format!("%ff{TEXT}")),
        format!("otpauth://totp/Shop:bob&secret={TEXT}"),
        format!("otpauth://totp/{TEXT}?secret={TEXT}&digits=9"),
        // Twice, so one is dropped.
        format!("{0}\n{0}", one(TEXT)),
    ];
    for file in &read {
        let left = left_behind(|| parse_export(file.as_bytes()).unwrap().zeroize());
        assert_eq!(left, 0, "{file}");
    }
    let refused = [
        // Damaged after the secret, and one with more codes than are read.
        aegis(TEXT, ",[}"),
        format!("{}\n{}", one(TEXT), "otpauth://\n".repeat(5_001)),
    ];
    for file in &refused {
        let left = left_behind(|| {
            assert_eq!(parse_export(file.as_bytes()), Err(Error::NotCodeExport));
        });
        assert_eq!(left, 0, "{}", &file[..100]);
    }

    // {secret: "12345678901234567890", name: "Shop:bob"}, whole and then cut.
    let link =
        "otpauth-migration://offline?data=CiAKFDEyMzQ1Njc4OTAxMjM0NTY3ODkwEghTaG9wOmJvYg%3D%3D";
    assert_eq!(parse_migration(link).unwrap().codes[0].secret, TEXT);
    let left = left_behind(|| parse_migration(link).unwrap().zeroize());
    assert_eq!(left, 0, "a transfer code");
    let left = left_behind(|| parse_export(link.as_bytes()).unwrap().zeroize());
    assert_eq!(left, 0, "a transfer code in a file");
    let cut = &link[..link.len() - 10];
    assert_eq!(
        left_behind(|| assert!(parse_migration(cut).is_err())),
        0,
        "cut"
    );

    let codes = parse_migration(link).unwrap().codes;
    let entries = [Entry {
        id: "a".into(),
        host: "shop.com".into(),
        totp: Some(codes[0].clone()),
        ..Entry::default()
    }];
    let left = left_behind(|| assert_eq!(plan(&entries, &codes).len(), 1));
    assert_eq!(left, 0, "plan");
}
