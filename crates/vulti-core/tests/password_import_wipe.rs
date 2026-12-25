//! An import leaves no copy of a secret in memory it gives back: an allocator
//! that looks at every block on its way out. (Alone in this file: the
//! allocator is the whole test binary's.)

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use vulti_core::password_import::{not_in, plan_file, plan_rows, ImportError, Row};
use vulti_core::rng::OsRng;
use zeroize::Zeroizing;

/// Inside every secret of the test's files, in any case; the second is it as
/// a code's bytes.
const MARKS: [&[u8]; 2] = [b"WIPEMEWIPEME", b"\xB2\x1E\x46\x12\xC8"];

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

fn left_by(f: impl FnOnce()) -> usize {
    LEFT.store(0, SeqCst);
    ON.store(true, SeqCst);
    f();
    ON.store(false, SeqCst);
    LEFT.load(SeqCst)
}

#[test]
fn nothing_secret_is_left_behind() {
    // The allocator sees a copy that is not wiped.
    assert_eq!(left_by(|| drop(MARKS[0].to_vec())), 1);

    let secret = "WIPEMEWIPEME";
    let link = format!("otpauth://totp/a:b?secret={secret}");
    // The page an address names is kept and is no secret; a token in it is.
    let row = |i: usize| {
        format!(
            "Site {i},https://me:{secret}@site{i}.com/{secret}1a2b3c4d5e?t={secret},user{i},\"pass \"\"{secret}{i}\",\"{}\",\"{link}\n{link}\n{secret}!\",{secret} two\r\n",
            format!("{secret}\n").repeat(i % 5)
        )
    };
    let header = "Title,URL,Username,Password,Notes,OTPAuth,username2\r\n".to_string();
    let rows: String = (0..200).map(row).collect();
    let twice = format!(
        "{header}{rows}{rows},,,,,,\r\n,,{secret}İ,,,\r\n,,,,{secret},\r\n,,,{secret},,\r\n"
    );
    let keeper: String = (0..50)
        .map(|i| format!("f,Site {i},ẞ{secret},{secret},site{i}.com,{secret},,TFC:Keeper,{link},PIN,{secret}\n"))
        .collect();
    let file = |s: &str| Zeroizing::new(s.as_bytes().to_vec());

    let plan = |s: &str| plan_file(file(s), &[], 0, &mut OsRng);
    assert_eq!(plan(&twice).unwrap_or_else(|_| panic!()).repeated, 200);
    // Each login four times, with other notes and codes: they are put together.
    let more = |i: usize| {
        let (site, turn) = (i % 50, i / 50);
        format!("Site,site{site}.com,me,{secret},\"{secret} {turn}\n{secret} {i}\",\"{link}&digits={}\n{secret}!{turn}\",\r\n", 6 + turn % 3)
    };
    let merged = header + &(0..200).map(more).collect::<String>();
    assert_eq!(plan(&merged).unwrap_or_else(|_| panic!()).added, 150);
    for (what, s) in [("apple", &twice), ("keeper", &keeper), ("merged", &merged)] {
        let known = plan(s).unwrap_or_else(|_| panic!("{what}"));
        assert!(known.entries.len() >= 50, "{what}");
        let entries = || known.entries.iter().map(|e| &**e);
        // Planned and dropped, new and known already.
        assert_eq!(left_by(|| drop(plan(s))), 0, "{what}, new");
        let again = || plan_file(file(s), entries(), 0, &mut OsRng);
        assert_eq!(left_by(|| drop(again())), 0, "{what}, known");
        assert_eq!(left_by(|| drop(not_in(entries(), entries()))), 0, "{what}");
        assert_eq!(left_by(move || drop(known)), 0, "{what}, the plan");
    }
    // Refused, for each reason.
    for (s, e) in [
        (format!("a,b\n{secret},{secret}\n"), ImportError::NoColumns),
        (format!("url,password\nx{secret}"), ImportError::Empty),
        ("x".repeat(32 << 20) + secret, ImportError::TooLarge),
    ] {
        let s = if e == ImportError::Empty {
            format!("url,x{secret}\n,{secret}\n")
        } else {
            s
        };
        assert_eq!(left_by(|| assert_eq!(plan(&s).err(), Some(e))), 0, "{e:?}");
    }
    let mut bad = file(&twice);
    bad.push(0xFF);
    let refused = left_by(|| assert!(plan_file(bad, &[], 0, &mut OsRng).is_err()));
    assert_eq!(refused, 0, "not text");
    // An exchange's rows, which the caller holds.
    let one = Row {
        title: secret,
        url: "https://a.com",
        username: secret,
        password: secret,
        notes: secret,
        otp: &link,
    };
    let rows = || plan_rows([one, one], &[], 0, &mut OsRng);
    assert_eq!(left_by(|| drop(rows())), 0, "rows");
}
