//! An import's secrets, as they cross the binding, stay in no memory that this
//! side gives back: an allocator that looks at every block on its way out.
//! (Alone in this file: the allocator is the whole test binary's.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use uniffi::{Lift, Lower, LowerReturn, RustBuffer};
use vulti_ffi::*;

const SECRET: &str = "WIPEMEWIPEME";

static ON: AtomicBool = AtomicBool::new(false);
static LEFT: AtomicUsize = AtomicUsize::new(0);

struct Looking;

// `realloc` is the default one: alloc, copy, dealloc.
unsafe impl GlobalAlloc for Looking {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        System.alloc_zeroed(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if ON.load(SeqCst) {
            let block = std::slice::from_raw_parts(p, l.size());
            let is = |w: &[u8]| w.eq_ignore_ascii_case(SECRET.as_bytes());
            if block.windows(SECRET.len()).any(is) {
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

/// An argument as an app's side of the binding hands it over.
fn sent<T: Lower<UniFfiTag, FfiType = RustBuffer>>(v: T) -> RustBuffer {
    T::lower(v)
}

fn taken<T: Lift<UniFfiTag, FfiType = RustBuffer>>(b: RustBuffer) -> T {
    T::try_lift(b).unwrap()
}

#[test]
fn nothing_secret_is_left_on_this_side() {
    // UniFFI's own way is seen to leave a copy.
    let b = sent(SECRET.as_bytes().to_vec());
    assert_ne!(left_by(|| drop(taken::<Vec<u8>>(b))).0, 0);

    let row = |i: usize| {
        let link = format!("otpauth://totp/a:b?secret={SECRET}");
        format!("s{i}.com,{SECRET}{i},{SECRET}{i},\"{SECRET}\n\",{link}\n")
    };
    let csv: String = (0..300).map(row).collect();
    let csv = format!("url,username,password,notes,otp\n{csv}").into_bytes();
    let known = plan_password_import(Wiped(csv.clone()), Wiped(vec![]), 0).unwrap();
    let known = known.to_save(Wiped(vec![])).unwrap().0[..100].to_vec();
    assert_eq!(known.len(), 100);

    let (data, existing) = (sent(csv), sent(known.clone()));
    let (left, plan) = left_by(|| plan_password_import(taken(data), taken(existing), 0).unwrap());
    assert_eq!(left, 0, "planned");
    assert_eq!((plan.counts().new, plan.counts().duplicates), (200, 100));

    // The answer's last buffer is the app's to free.
    let existing = sent(known.clone());
    let (left, out) = left_by(|| {
        let saved = plan.to_save(taken(existing));
        <_ as LowerReturn<UniFfiTag>>::lower_return(saved).unwrap_or_else(|_| panic!())
    });
    assert_eq!(left, 0, "to save");
    let fresh: Vec<Entry> = taken(out);
    assert_eq!(fresh.len(), 200);
    assert_eq!(fresh[0].password, format!("{SECRET}100"));

    let (a, b) = (sent(known), sent(fresh));
    let (left, new) = left_by(|| import_not_in(taken(a), taken(b)));
    assert_eq!((left, new.len()), (0, 200), "not in");
    assert_eq!(left_by(|| plan.wipe()).0, 0, "wiped");

    let s = |s: &str| sent(s.to_string());
    let page = format!("https://me:{SECRET}@a.com/x?t={SECRET}");
    let args = [s(&page), s(SECRET), s(SECRET), s(SECRET), s(&page)];
    let (left, _) = left_by(|| {
        let [site, user, password, notes, page] = args.map(taken::<String>);
        <_ as LowerReturn<UniFfiTag>>::lower_return(new_login(
            site, user, password, notes, true, None, page, 0,
        ))
        .unwrap_or_else(|_| panic!())
    });
    assert_eq!(left, 0, "a new login");

    let row = LoginImportRow {
        title: SECRET.into(),
        url: page,
        username: SECRET.into(),
        password: SECRET.into(),
        notes: SECRET.into(),
        otp: SECRET.into(),
    };
    let rows = sent(vec![row]);
    let none = sent(Vec::<Entry>::new());
    let (left, _) = left_by(|| drop(plan_import_rows(taken(rows), taken(none), 0)));
    assert_eq!(left, 0, "an exchange");
}
