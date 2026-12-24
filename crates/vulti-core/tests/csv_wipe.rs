//! The CSV export leaves no copy of a secret in memory it gives back: an
//! allocator that looks at every block on its way out.

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};

use vulti_core::totp::Totp;
use vulti_core::vault::Entry;

/// Inside every secret of the test's entries.
const MARK: &[u8] = b"WIPEMEWIPEME";

static ON: AtomicBool = AtomicBool::new(false);
static LEFT: AtomicUsize = AtomicUsize::new(0);

struct Looking;

// `realloc` is the default one: alloc, copy, dealloc, so a buffer that grows
// is seen too.
unsafe impl GlobalAlloc for Looking {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // Zeroed, so that a block is never found to hold an earlier owner's bytes.
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if ON.load(SeqCst) {
            let block = std::slice::from_raw_parts(p, l.size());
            if block
                .windows(MARK.len())
                .any(|w| w.eq_ignore_ascii_case(MARK))
            {
                LEFT.fetch_add(1, SeqCst);
            }
        }
        System.dealloc(p, l)
    }
}

#[global_allocator]
static LOOKING: Looking = Looking;

fn left_by<T>(f: impl FnOnce() -> T) -> usize {
    LEFT.store(0, SeqCst);
    ON.store(true, SeqCst);
    let r = f();
    ON.store(false, SeqCst);
    drop(r);
    LEFT.load(SeqCst)
}

#[test]
fn nothing_secret_is_left_behind() {
    // The allocator sees a copy that is not wiped.
    assert_eq!(left_by(|| drop(MARK.to_vec())), 1);

    let entries: Vec<Entry> = (0..300)
        .map(|i| Entry {
            host: format!("site{i}.com"),
            username: format!("user{i} WIPEMEWIPEME"),
            password: format!("pass\"{i}\0 WIPEMEWIPEME"),
            notes: "note, WIPEMEWIPEME\n".repeat(i % 7),
            totp: Some(
                Totp::from_secret(
                    "wipe mewi peme WIPEMEWIPEME",
                    "WIPEMEWIPEME",
                    "a:WIPEMEWIPEME",
                )
                .unwrap(),
            ),
            login_url: (i % 2 == 0).then(|| "https://site.com/x".to_string()),
            ..Entry::default()
        })
        .collect();
    let mut text = String::new();
    // The text itself is the caller's to wipe.
    assert_eq!(left_by(|| text = vulti_core::csv::logins_csv(&entries)), 0);
    // Long enough to have grown many times.
    assert!(text.len() > 50_000, "{}", text.len());
    // Dropping the export wipes its text.
    let export = vulti_core::csv::export_logins(&entries);
    assert_eq!(export.logins, 300);
    assert_eq!(left_by(move || drop(export)), 0);
}
