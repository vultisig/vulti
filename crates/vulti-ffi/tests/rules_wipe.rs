//! What the small rules are sent, a card's number and one-time-code secrets
//! among it, stays in no memory that this side gives back, and in no answer.
//! (Alone in this file: the allocator is the whole test binary's.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use uniffi::{Lift, Lower, LowerReturn, RustBuffer};
use vulti_ffi::*;

const NUMBER: &str = "4111 1111 1111 1111";
const SECRET: &str = "JBSWY3DPEHPK3PXP";

static ON: AtomicBool = AtomicBool::new(false);
static LEFT: AtomicUsize = AtomicUsize::new(0);

fn holds_one(block: &[u8]) -> bool {
    [NUMBER, "4111111111111111", SECRET].iter().any(|s| {
        block
            .windows(s.len())
            .any(|w| w.eq_ignore_ascii_case(s.as_bytes()))
    })
}

struct Looking;

// `realloc` is the default one: alloc, copy, dealloc.
unsafe impl GlobalAlloc for Looking {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if ON.load(SeqCst) && holds_one(std::slice::from_raw_parts(p, l.size())) {
            LEFT.fetch_add(1, SeqCst);
        }
        System.dealloc(p, l)
    }
}

#[global_allocator]
static LOOKING: Looking = Looking;

fn sent<T: Lower<UniFfiTag, FfiType = RustBuffer>>(v: T) -> RustBuffer {
    T::lower(v)
}

fn taken<T: Lift<UniFfiTag, FfiType = RustBuffer>>(b: RustBuffer) -> T {
    T::try_lift(b).unwrap()
}

/// How many blocks a call gave back with a secret in them, and its answer, whose
/// buffer holds none.
fn left_by<T: LowerReturn<UniFfiTag, ReturnType = RustBuffer>>(f: impl FnOnce() -> T) -> usize {
    LEFT.store(0, SeqCst);
    ON.store(true, SeqCst);
    let out = T::lower_return(f()).unwrap_or_else(|_| panic!());
    ON.store(false, SeqCst);
    assert!(!holds_one(&out.destroy_into_vec()), "in the answer");
    LEFT.load(SeqCst)
}

#[test]
fn nothing_secret_is_left_or_answered() {
    let b = sent(NUMBER.to_string());
    assert_ne!(
        left_by(|| taken::<String>(b).is_empty().to_string()),
        0,
        "the watch sees one"
    );

    let lines = [
        "MY BANK",
        NUMBER,
        "x 4111 1111",
        "1111 1111",
        "JANE SMITH 12/27",
    ];
    let lines = sent(lines.map(str::to_owned).to_vec());
    assert_eq!(
        left_by(|| read_card_front(taken(lines))),
        0,
        "a card's front"
    );
    let number = sent(NUMBER.to_string());
    assert_eq!(left_by(|| card_last_four(taken(number))), 0, "last four");
    let card = sent(Item {
        kind: "card".into(),
        title: String::new(),
        fields: HashMap::from([("number".into(), NUMBER.into())]),
        folder: String::new(),
    });
    assert_eq!(left_by(|| item_name(taken(card))), 0, "a card's name");

    let link = format!("otpauth://totp/GitHub:jo?secret={SECRET}&issuer=GitHub");
    let codes = read_scanned_code(link).unwrap().codes;
    let twice = [codes.clone(), codes.clone()].concat();
    let (held, fresh) = (sent(codes.clone()), sent(twice.clone()));
    assert_eq!(
        left_by(|| codes_not_held(taken(held), taken(fresh))),
        0,
        "gathered"
    );
    let mut login = new_login(
        "github.com".into(),
        "al".into(),
        SECRET.into(),
        SECRET.into(),
        false,
        None,
        String::new(),
        0,
    )
    .0;
    let entries = [login.clone(), {
        login.totp = Some(codes[0].clone());
        login
    }];
    let (entries, codes) = (sent(entries.to_vec()), sent(twice));
    let left = left_by(|| code_import_actions(taken(entries), taken(codes), HashMap::new(), true));
    assert_eq!(left, 0, "placed");
}
