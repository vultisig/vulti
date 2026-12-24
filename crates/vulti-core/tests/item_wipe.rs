//! An item's text is wiped before its memory is given back: this binary's
//! allocator looks into every block that is freed, or left behind by one
//! that grows, for the marker the test's secrets hold.

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering};
use vulti_core::item::Item;

/// Digits, so that it can be a card number too.
const MARK: &[u8] = b"4929713370424243";

struct Looking;
static FOUND: AtomicUsize = AtomicUsize::new(0);

// `realloc` is the trait's own: a new block, a copy, and `dealloc`.
unsafe impl GlobalAlloc for Looking {
    // Zeroed, so what is found was written by the block's owner.
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        let block = std::slice::from_raw_parts(p, l.size());
        if block.windows(MARK.len()).any(|w| w == MARK) {
            FOUND.fetch_add(1, Ordering::SeqCst);
        }
        System.dealloc(p, l)
    }
}

#[global_allocator]
static LOOKING: Looking = Looking;

/// How many blocks `f` freed with the marker in them.
fn left(f: impl FnOnce()) -> usize {
    let before = FOUND.load(Ordering::SeqCst);
    f();
    FOUND.load(Ordering::SeqCst) - before
}

// One test: the count is the whole process's.
#[test]
fn an_item_leaves_no_secret_in_freed_memory() {
    let json = |kind: &str| {
        format!(
            r#"{{"kind":"{kind}","fields":{{"number":"{m}","password":"{m}","ssid":"Home","notes":"{m}"}}}}"#,
            m = "4929713370424243"
        )
    };
    let (card, wifi) = (json("card"), json("wifi"));
    let qr = r"WIFI:T:WPA;S:Home;P:\;4929713370424243\;;;";
    // The allocator does see one that is not wiped.
    assert_eq!(left(|| drop(std::hint::black_box(card.clone()))), 1);

    let read = |text: &str| serde_json::from_str::<Item>(text).unwrap();
    assert_eq!(left(|| drop(read(&card))), 0, "read and dropped");
    assert_eq!(left(|| drop(read(&card).clone())), 0, "a clone");
    assert_eq!(left(|| drop(read(&card).with_photos(&["a".into()]))), 0);
    assert_eq!(left(|| drop(read(&card).display_title())), 0, "its title");
    assert_eq!(
        left(|| drop(read(&card).search_text())),
        0,
        "its search text"
    );
    assert_eq!(left(|| drop(Item::from_wifi_qr(qr))), 0, "a scanned code");
    // One refused half-way, and a value a repeated key replaces.
    let refused = card.replace("}}", r#","x":1}}"#);
    let read_refused = || assert!(serde_json::from_str::<Item>(&refused).is_err());
    assert_eq!(left(read_refused), 0, "a refused item");
    let twice = card.replace("}}", r#","notes":"b"}}"#);
    assert_eq!(left(|| drop(read(&twice))), 0, "a repeated key");
    // The code's own text is the one copy left, the caller's.
    let mut made = None;
    assert_eq!(left(|| made = read(&wifi).wifi_qr()), 0, "a code made");
    assert!(made.unwrap().contains("4929713370424243"));
}
