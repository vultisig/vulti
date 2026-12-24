//! What password health leaves in memory: no part of a password, nor of its
//! SHA-1, in a block it gave back, and none in what it prints. This test's
//! allocator keeps what was in each block given back on a watched thread.

use sha1::{Digest, Sha1};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use vulti_core::health::{analyze, breach_count, breach_prefix, breach_prefixes};
use vulti_core::vault::Entry;

thread_local! {
    static WATCHING: Cell<bool> = const { Cell::new(false) };
    static GIVEN_BACK: RefCell<Vec<Vec<u8>>> = const { RefCell::new(Vec::new()) };
}

struct Watch;

// `realloc` is the trait's own: a new block, a copy, the old given back.
unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // Zeroed, so that every byte of a block may be read at the end.
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if WATCHING.replace(false) {
            let was = std::slice::from_raw_parts(p, l.size()).to_vec();
            GIVEN_BACK.with_borrow_mut(|g| g.push(was));
            WATCHING.set(true);
        }
        System.dealloc(p, l)
    }
}

#[global_allocator]
static WATCH: Watch = Watch;

fn watch<T>(f: impl FnOnce() -> T) -> (T, Vec<Vec<u8>>) {
    WATCHING.set(true);
    let r = f();
    WATCHING.set(false);
    (r, GIVEN_BACK.take())
}

fn has(block: &[u8], part: &[u8]) -> bool {
    block.windows(part.len()).any(|w| w == part)
}

/// Whether four characters of `text` in a row, or their small letters, are
/// in `block`, as UTF-8 or as `char`s.
fn has_part_of(block: &[u8], text: &str) -> bool {
    [text.to_owned(), text.to_lowercase()].iter().any(|text| {
        let chars: Vec<char> = text.chars().collect();
        chars.windows(4).any(|w| {
            let utf8: String = w.iter().collect();
            let wide: Vec<u8> = w.iter().flat_map(|c| (*c as u32).to_ne_bytes()).collect();
            has(block, utf8.as_bytes()) || has(block, &wide)
        })
    })
}

/// In the generator's shape, weak, strong, with a common word, and long.
fn passwords() -> Vec<String> {
    vec![
        "BridgeOrbitTiger482!".into(),
        "BridgeOrbit".into(),
        "x7#Kp9!vQ2$mW".into(),
        "P@ssw0rd-Sunshine".into(),
        "Kv3!".repeat(200),
    ]
}

fn entries() -> Vec<Entry> {
    let login = |(i, password): (usize, String)| Entry {
        id: format!("id-{i}"),
        host: "example.com".into(),
        username: "someone".into(),
        password,
        ..Entry::default()
    };
    passwords().into_iter().enumerate().map(login).collect()
}

fn sha1_hex(password: &str) -> String {
    hex::encode_upper(Sha1::digest(password))
}

#[test]
fn no_password_or_hash_is_left_in_memory() {
    let entries = entries();
    let hashes: Vec<String> = passwords().iter().map(|p| sha1_hex(p)).collect();
    let ranges: HashMap<String, String> = hashes
        .iter()
        .map(|h| (h[..5].to_owned(), format!("{}:3\r\n", &h[5..])))
        .collect();
    let (report, mut given_back) = watch(|| analyze(&entries, 1_800_000_000, &ranges));
    assert_eq!(report.breached, 5);
    let (prefixes, more) = watch(|| breach_prefixes(&entries));
    assert_eq!(prefixes.len(), 5);
    given_back.extend(more);
    for (p, h) in passwords().iter().zip(&hashes) {
        let ((prefix, n), more) = watch(|| (breach_prefix(p), breach_count(p, &ranges[&h[..5]])));
        assert_eq!((prefix.as_str(), n), (&h[..5], 3));
        given_back.extend(more);
    }
    assert!(!given_back.is_empty());
    for block in &given_back {
        for (i, (p, h)) in passwords().iter().zip(&hashes).enumerate() {
            assert!(!has_part_of(block, p), "password {i}");
            // The five characters that are sent may stay; the rest not.
            assert!(!has(block, &h.as_bytes()[5..13]), "hash {i}");
            assert!(!has(block, &hex::decode(h).unwrap()[..8]), "hash {i}");
        }
    }
}

#[test]
fn a_printed_report_has_no_secret() {
    let entries = entries();
    let r = analyze(&entries, 1_800_000_000, &HashMap::new());
    assert_eq!(r.logins.len(), 5);
    let printed = format!("{r:?} {:?}", r.logins);
    for (e, h) in entries.iter().zip(passwords().iter().map(|p| sha1_hex(p))) {
        assert!(!has_part_of(printed.as_bytes(), &e.password));
        assert!(!printed.contains(&h[..5]));
        assert!(!printed.contains(&e.host) && !printed.contains(&e.username));
    }
}
