//! What the password generator leaves in memory: its result and nothing
//! else. This test's allocator watches one thread at a time: it counts the
//! blocks taken, and keeps what was in each block given back.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::{Cell, RefCell};
use vulti_core::genpass::{crack_times, generate_password, password_bits, PasswordStyle};
use vulti_core::rng::OsRng;

thread_local! {
    static WATCHING: Cell<bool> = const { Cell::new(false) };
    static TAKEN: Cell<usize> = const { Cell::new(0) };
    static GIVEN_BACK: RefCell<Vec<Vec<u8>>> = const { RefCell::new(Vec::new()) };
}

struct Watch;

// `realloc` is the trait's own: a new block, a copy, the old given back.
unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        if WATCHING.get() {
            TAKEN.set(TAKEN.get() + 1);
        }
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

/// `f`'s result, the blocks it took, and what was in those it gave back.
fn watch<T>(f: impl FnOnce() -> T) -> (T, usize, Vec<Vec<u8>>) {
    TAKEN.set(0);
    WATCHING.set(true);
    let r = f();
    WATCHING.set(false);
    (r, TAKEN.get(), GIVEN_BACK.take())
}

#[test]
fn the_strength_of_a_style_takes_no_memory() {
    let style = PasswordStyle::default();
    let (_, taken, _) = watch(|| (password_bits(style), crack_times(style)));
    assert_eq!(taken, 0);
}

#[test]
fn a_new_password_is_the_only_copy() {
    for words in 2..=5 {
        for (digits, special) in [(false, false), (true, false), (false, true), (true, true)] {
            let style = PasswordStyle {
                words,
                digits,
                special,
            };
            for _ in 0..200 {
                let (p, taken, given_back) =
                    watch(|| generate_password(style, &mut OsRng).unwrap());
                // One block, never moved: no part of it in a freed one.
                assert_eq!((taken, given_back.len()), (1, 0));
                assert!(p.capacity() >= p.len());
            }
        }
    }
}
