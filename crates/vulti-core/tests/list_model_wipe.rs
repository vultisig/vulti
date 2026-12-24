//! The list leaves no copy of what it reads of a vault in memory it gives
//! back: an allocator that looks at every block on its way out. (Alone in
//! this file: the allocator is the whole test binary's.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use std::sync::Arc;
use vulti_core::blob::FileRef;
use vulti_core::item::Item;
use vulti_core::list_model::{Ask, Index, Kind, Rows, Sort};
use vulti_core::vault::{Entry, SecondFactor};

/// In every text of the test's vault, in any case, and in its number.
const MARKS: [&[u8]; 2] = [b"WIPEMEWIPEME", b"5550142377"];

static ON: AtomicBool = AtomicBool::new(false);
static LEFT: AtomicUsize = AtomicUsize::new(0);

struct Looking;

// `realloc` is the default one: alloc, copy, dealloc, so a buffer that grows
// is seen too.
unsafe impl GlobalAlloc for Looking {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if ON.load(SeqCst) {
            let block = std::slice::from_raw_parts(p, l.size());
            let has = |m: &[u8]| block.windows(m.len()).any(|w| w.eq_ignore_ascii_case(m));
            if MARKS.iter().any(|m| has(m)) {
                LEFT.fetch_add(1, SeqCst);
            }
        }
        System.dealloc(p, l)
    }
}

#[global_allocator]
static LOOKING: Looking = Looking;

fn left_by<T>(f: impl FnOnce() -> T) -> (usize, T) {
    LEFT.store(0, SeqCst);
    ON.store(true, SeqCst);
    let r = f();
    ON.store(false, SeqCst);
    (LEFT.load(SeqCst), r)
}

fn vault() -> Vec<Entry> {
    let secret = "WIPEMEWIPEME";
    let mut v = vec![];
    for i in 0..60 {
        let login = Entry {
            id: format!("{i:032x}"),
            host: format!("s{}.com", i / 2),
            username: format!("{secret}Σς{i}"),
            password: secret.into(),
            notes: secret.into(),
            ..Entry::default()
        };
        v.push(match i % 4 {
            0 => Entry {
                item: Some(Item {
                    kind: "note".into(),
                    title: format!("{secret} ς {i}"),
                    folder: format!("{secret}/{i}"),
                    fields: Default::default(),
                }),
                notes: format!("İ ς {secret}\n").repeat(i + 1),
                ..login
            },
            1 => Entry {
                file: Some(FileRef {
                    label: format!("{secret} {i}"),
                    name: format!("{secret}.pdf"),
                    folder: secret.into(),
                    ..FileRef::default()
                }),
                ..login
            },
            n => Entry {
                second_factor: Some(SecondFactor {
                    method: if n == 2 { "sms" } else { "email" }.into(),
                    detail: if n == 2 { "+5550142377" } else { secret }.into(),
                }),
                ..login
            },
        });
    }
    v
}

#[test]
fn nothing_of_the_vault_is_left_behind() {
    // The allocator sees a copy that is not wiped.
    assert_eq!(left_by(|| drop(MARKS[0].to_vec())).0, 1);

    let v = vault();
    let (left, rows) = left_by(|| Arc::new(Rows::of(&v)));
    assert_eq!(left, 0, "read");
    let (left, index) = left_by(|| Index::new(rows, &HashMap::new()));
    assert_eq!(left, 0, "the index");
    let ask = |query| Ask {
        query,
        sort: Sort::Name,
        kind: Kind::All,
        factor: None,
        pill: None,
        used: &[],
    };
    for q in ["", "w", "wipemewipeme", "555 014 2377", "wipemewipeme\0"] {
        let (left, view) = left_by(|| index.view(&ask(q), None));
        assert_eq!(left, 0, "asked");
        assert!(q.contains('\0') || !view.rows.is_empty());
        assert_eq!(left_by(|| index.files_found(q)).0, 0, "files");
    }
    assert_eq!(left_by(|| drop(index)).0, 0, "dropped");
}
