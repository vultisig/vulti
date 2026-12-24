//! The merge frees no memory that still has a password, a note, a code's
//! secret or a card's number in it: what it hands back is the caller's.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use vulti_core::item::Item;
use vulti_core::merge::{combine, compact, merge_versions, normal, stamped};
use vulti_core::totp::{Algorithm, Totp};
use vulti_core::vault::{Entry, PastPassword};

const SECRET: &[u8] = b"SECRET";

thread_local! {
    static LOOK: Cell<bool> = const { Cell::new(false) };
    static LEFT: Cell<usize> = const { Cell::new(0) };
}

/// The system's allocator, counting blocks freed with [`SECRET`] in them.
struct Watch;

unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // Zeroed, so that a block never shows what an earlier one held.
        unsafe { System.alloc_zeroed(l) }
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if LOOK.try_with(Cell::get).unwrap_or(false) {
            let block = unsafe { std::slice::from_raw_parts(p, l.size()) };
            if block.windows(SECRET.len()).any(|w| w == SECRET) {
                LEFT.with(|n| n.set(n.get() + 1));
            }
        }
        unsafe { System.dealloc(p, l) }
    }
}

#[global_allocator]
static WATCH: Watch = Watch;

/// How many blocks `f` freed with a secret in them; what it returns is
/// dropped after.
fn left<T>(f: impl FnOnce() -> T) -> usize {
    LEFT.with(|n| n.set(0));
    LOOK.with(|l| l.set(true));
    let out = f();
    LOOK.with(|l| l.set(false));
    drop(out);
    LEFT.with(Cell::get)
}

fn version(n: u64, at: u64) -> Entry {
    Entry {
        id: "a".into(),
        host: "bank.com".into(),
        username: "alice".into(),
        password: format!("SECRET password {n}"),
        notes: format!("SECRET note {n}"),
        totp: Some(Totp {
            secret: format!("SECRET{n}"),
            issuer: String::new(),
            account: String::new(),
            digits: 6,
            period: 30,
            algorithm: Algorithm::Sha1,
            piece: 0,
            alone: false,
            fixed: false,
        }),
        item: Some(Item {
            kind: "card".into(),
            title: String::new(),
            fields: [("number".to_string(), format!("SECRET {n}"))].into(),
            folder: String::new(),
        }),
        password_history: (0..9)
            .map(|i| PastPassword {
                password: format!("SECRET past {n} {i}"),
                replaced_at: i,
            })
            .collect(),
        created_at: 10,
        updated_at: at,
        ..Entry::default()
    }
}

#[test]
fn a_merge_leaves_no_secret_in_freed_memory() {
    assert!(left(|| drop(version(1, 1))) > 0, "it would be seen");
    let (a, b, c) = (version(1, 30), version(2, 20), version(3, 25));
    // Every field of the newest is replaced, then none.
    let mut new = a.clone();
    new.stamps = vulti_core::merge::FIELDS
        .iter()
        .map(|f| (f.to_string(), 5))
        .collect();
    let others = [b.clone(), c.clone()];
    assert!(merge_versions(&new, &others).is_some());
    assert_eq!(left(|| merge_versions(&new, &others)), 0);
    let done = merge_versions(&new, &others).unwrap();
    assert_eq!(left(|| merge_versions(&done, &others)), 0);
    let logins = [new, b, c];
    assert_eq!(left(|| combine(&logins)), 0);
    assert_eq!(left(|| normal(&a)), 0);
    assert_eq!(left(|| stamped(&a, Some(&done))), 0);
    let moved = a.clone();
    assert_eq!(left(|| compact(moved)), 0);
}
