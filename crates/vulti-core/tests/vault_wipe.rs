//! What a session reads, saves and holds leaves no password, note, code or
//! card behind: this binary's allocator looks into every block the test's
//! thread frees, or leaves behind when it grows, for the marker the test's
//! secrets hold. What a call hands out is the caller's to wipe.

mod common;

use common::{dkg, setup};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use vulti_core::emergency::{open_emergency_key, seal_emergency_code, HiddenKey};
use vulti_core::item::{Item, CARD};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::totp::Totp;
use vulti_core::vault::{Entry, PastPassword};
use zeroize::Zeroize;

/// Digits, so that it can be a card's number, and letters of base32.
/// Through [`mark`], or the compiler keeps it in a register, and so on the
/// stack, from where it gets into the unused part of a value on the heap.
const MARK: &str = "2345672345672345";

fn mark() -> &'static str {
    std::hint::black_box(MARK)
}

/// Whether a secret is in `block`; never inlined, for the same reason.
#[inline(never)]
fn found(block: &[u8]) -> bool {
    let (mark, other) = (mark().as_bytes(), OTHER.with(Cell::get));
    let is = |w: &[u8], s: &[u8]| w.iter().zip(s).all(|(a, b)| a == b);
    block
        .windows(16)
        .any(|w| is(w, mark) || (other[0] != 0 && is(w, &other)))
}

thread_local! {
    static LOOK: Cell<bool> = const { Cell::new(false) };
    static LEFT: Cell<usize> = const { Cell::new(0) };
    static OTHER: Cell<[u8; 16]> = const { Cell::new([0; 16]) };
}

struct Watch;

// `realloc` is the trait's own: a new block, a copy, and `dealloc`.
unsafe impl GlobalAlloc for Watch {
    // Zeroed, so what is found was written by the block's owner.
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        unsafe { System.alloc_zeroed(l) }
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if LOOK.try_with(Cell::get).unwrap_or(false) {
            let block = unsafe { std::slice::from_raw_parts(p, l.size()) };
            if found(block) {
                LEFT.with(|n| n.set(n.get() + 1));
            }
        }
        unsafe { System.dealloc(p, l) }
    }
}

#[global_allocator]
static WATCH: Watch = Watch;

/// How many blocks `f` freed with a secret in them; what it gives back is
/// handed on, not counted.
fn left<T>(f: impl FnOnce() -> T) -> (usize, T) {
    LEFT.with(|n| n.set(0));
    LOOK.with(|l| l.set(true));
    let out = f();
    LOOK.with(|l| l.set(false));
    (LEFT.with(Cell::get), out)
}

/// A one-time code with this secret.
fn code(secret: &str) -> Totp {
    let mut t = Totp::fixed_value("123").unwrap();
    t.fixed = false;
    t.secret = secret.into();
    t
}

/// A login with a secret in every place one can be, and one that has
/// escapes in its JSON when `escaped`.
fn entry(id: &str, escaped: bool) -> Entry {
    let mark = mark();
    let text = |what: &str| match escaped {
        true => format!("{what} \"{mark}\"\n\\{mark}\u{1}é"),
        false => format!("{what} {mark}"),
    };
    Entry {
        id: id.into(),
        host: "example.com".into(),
        username: text("user"),
        password: text("password"),
        notes: text("notes"),
        note_line: text("line"),
        totp: Some(code(mark)),
        item: Some(Item {
            kind: CARD.into(),
            title: text("title"),
            fields: ["number", "cvv", "pin"]
                .map(|k| (k.to_string(), text(k)))
                .into(),
            folder: String::new(),
        }),
        password_history: (0..3)
            .map(|i| PastPassword {
                password: format!("{} {i}", text("past")),
                replaced_at: i,
            })
            .collect(),
        created_at: 10,
        updated_at: 20,
        ..Entry::default()
    }
}

#[test]
fn it_would_be_seen() {
    assert!(left(|| drop(entry("a", false))).0 > 0);
    let mut e = entry("a", true);
    let (n, ()) = left(|| {
        e.zeroize();
        drop(e)
    });
    assert_eq!(n, 0, "an entry that is wiped");
}

#[test]
fn locking_wipes_every_entry_the_session_read() {
    let (vault, session) = setup();
    let mut log = VaultLog::default();
    for id in ["a", "b"] {
        let r = session.seal_entry(&vault, &entry(id, false), &mut OsRng);
        log.add(&r.unwrap());
    }
    let read = session
        .reconcile(&vault, &mut log, 100, &mut OsRng)
        .unwrap();
    assert_eq!(read.entries.len(), 2);
    std::mem::forget(read);
    assert_eq!(left(|| drop(session)).0, 0);
}

#[test]
fn opening_a_record_leaves_no_copy() {
    let (vault, session) = setup();
    for escaped in [false, true] {
        let e = entry("a", escaped);
        let locked = vault.seal_entry(&e, &mut OsRng).unwrap();
        let sealed = session.seal_entry(&vault, &e, &mut OsRng).unwrap();
        for (r, authenticated) in [(locked, false), (sealed, true)] {
            let (n, opened) = left(|| session.open_record(&r).unwrap());
            assert_eq!(opened.1, authenticated);
            assert!(opened.0.password == e.password && opened.0.item == e.item);
            assert_eq!(n, 0, "escaped {escaped}, authenticated {authenticated}");
        }
    }
}

#[test]
fn saving_an_entry_leaves_no_copy() {
    let (vault, session) = setup();
    for escaped in [false, true] {
        let e = entry("a", escaped);
        let (n, _) = left(|| vault.seal_entry(&e, &mut OsRng).unwrap());
        assert_eq!(n, 0, "a locked save, escaped {escaped}");
        let (n, _) = left(|| session.seal_entry(&vault, &e, &mut OsRng).unwrap());
        assert_eq!(n, 0, "a save, escaped {escaped}");
        let gone = Entry {
            deleted: true,
            ..entry("a", escaped)
        };
        let (n, r) = left(|| session.seal_entry(&vault, &gone, &mut OsRng).unwrap());
        assert_eq!(n, 0, "a deletion, escaped {escaped}");
        assert!(session.open_entry(&r).unwrap().password_history.is_empty());
    }
}

#[test]
fn a_quick_store_s_pieces_leave_no_code_cvv_or_pin() {
    let (_, session) = setup();
    let card = |cvv: &str, pin: &str| Entry {
        item: Some(Item {
            kind: CARD.into(),
            fields: [("cvv", cvv), ("pin", pin)]
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .into(),
            title: String::new(),
            folder: String::new(),
        }),
        ..Entry::default()
    };
    let login = Entry {
        totp: Some(code(mark())),
        ..Entry::default()
    };
    // What `totp` itself leaves is not this module's: made here the same
    // way, wiping what `vault` holds of it.
    let own = |mut whole: Totp| {
        left(|| {
            let piece = whole.piece_for(2, &[7; 32]).unwrap();
            whole.secret.zeroize();
            piece
        })
        .0
    };
    let cvv = own(Totp::fixed_value(mark()).unwrap());
    let secret = own(code(mark()));
    for (what, e, others) in [
        ("a pin", card("123", mark()), 0),
        ("a cvv", card(mark(), "1234"), cvv),
        ("a code", login, secret),
    ] {
        let entries = [e];
        let (n, pieces) = left(|| session.code_pieces(&entries, 2).unwrap());
        assert!(pieces[0].totp.as_ref().is_some_and(|t| t.piece == 2));
        assert_eq!(n, others, "{what}");
    }
}

#[test]
fn carrying_a_history_leaves_no_earlier_password() {
    let previous = entry("a", false);
    let mut next = Entry {
        password: "new".into(),
        ..previous.clone()
    };
    let (n, ()) = left(|| next.carry_password_history(&previous, 99));
    assert_eq!(next.password_history.len(), 4);
    assert_eq!(n, 0);
}

/// A one-device code: the body with the shares grows by the picture's
/// sealed share before it is sealed.
#[test]
fn making_a_one_device_code_leaves_no_share() {
    use p256::elliptic_curve::PrimeField;
    let members = [1u8, 4, 5];
    let shares = dkg(&members);
    let spare = HiddenKey::random(&mut OsRng)
        .seal(&shares[2], &mut OsRng)
        .unwrap();
    let k: [u8; 32] = shares[1].pq.unwrap().to_repr().into();
    OTHER.with(|o| o.set(k[..16].try_into().unwrap()));
    let (n, code) =
        left(|| seal_emergency_code(&shares[1], &spare, "a long passphrase", &mut OsRng).unwrap());
    let (m, opened) = left(|| open_emergency_key(&code, "a long passphrase").unwrap());
    OTHER.with(|o| o.set([0; 16]));
    assert!(opened.spare.is_some());
    assert_eq!((n, m), (0, 0), "made, opened");
}
