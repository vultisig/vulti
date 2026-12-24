//! Reading an ID leaves none of it behind (`SPEC.md` 6.16): what `idscan`
//! allocates on the way is wiped before it is given back. An allocator looks
//! at every block freed (or moved) during a call for the holder's details.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use vulti_core::idscan;
use vulti_core::item::Item;

thread_local! {
    static WATCHED: Cell<bool> = const { Cell::new(false) };
    static LEFT: Cell<usize> = const { Cell::new(0) };
}

/// Pieces of the details in the inputs below, in capitals.
const DETAILS: [&[u8]; 10] = [
    b"ERIKS", b"MARIA", b"898902", b"740812", b"1974-", b"2030-", b"SMITH", b"AMPLE", b"234567",
    b"56789",
];

struct Watch;

unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        // Zeroed, so that a block holds only what its user wrote.
        unsafe { System.alloc_zeroed(layout) }
    }
    // `realloc` is the default: a new block, and the old one through here.
    unsafe fn dealloc(&self, at: *mut u8, layout: Layout) {
        if WATCHED.try_with(Cell::get).unwrap_or(false) {
            let block = unsafe { std::slice::from_raw_parts(at, layout.size()) };
            let left = DETAILS
                .iter()
                .any(|d| block.windows(d.len()).any(|w| w.eq_ignore_ascii_case(d)));
            LEFT.with(|n| n.set(n.get() + usize::from(left)));
        }
        unsafe { System.dealloc(at, layout) }
    }
}

#[global_allocator]
static WATCH: Watch = Watch;

/// How many blocks a call gave back with a detail in them.
fn left_by(read: impl FnOnce() -> Option<Item>) -> (usize, Option<Item>) {
    LEFT.set(0);
    WATCHED.set(true);
    let item = read();
    WATCHED.set(false);
    (LEFT.get(), item)
}

#[test]
fn the_watch_sees_what_is_left() {
    let (left, _) = left_by(|| {
        drop("Eriksson".to_owned());
        None
    });
    assert_eq!(left, 1);
}

#[test]
fn nothing_read_is_left_behind() {
    let good = "L898902C36UTO7408122F3004157ZE184226B<<<<<16";
    let zone = |second: &str| {
        vec![
            "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<".to_owned(),
            second.to_owned(),
        ]
    };
    let mrz = [
        (true, zone(good)),
        // A filler lost, so that several lines are tried.
        (true, zone(&good.replace("<<<<<", "<<<"))),
        // Mended from the page; contradicted by it; a wrong digit.
        (
            true,
            [
                zone(&good.replace("8902", "89O2")),
                vec!["Nr L898902C3".into()],
            ]
            .concat(),
        ),
        (false, [zone(good), vec!["1898902C3".into()]].concat()),
        (false, zone(&good.replace("16", "17"))),
    ];
    for (some, lines) in &mrz {
        let (left, item) = left_by(|| idscan::from_mrz_lines_at(lines, 0));
        assert_eq!((left, item.is_some()), (0, *some), "{lines:?}");
    }
    for text in [
        "@\n\u{1e}\rANSI 636014090102DL00410288DLDAQ1234567\nDCSSMITH\nDACMARIA,ANNA\nDBB08121974\nDBA08122030\nDAJCA\nDCGUSA",
        "ANSI 636014DLDAQ1234567\nDAASMITH,MARIA,É\nDBA20300812",
    ] {
        let (left, item) = left_by(|| idscan::from_aamva(text));
        assert_eq!((left, item.is_some()), (0, true), "{text}");
    }
    let printed: [(bool, &[&str], &[&str]); 5] = [
        (
            true,
            &[
                "Driver  Licence",
                "Maria",
                "Smith",
                "12 Example St",
                "Licence No 1234567",
                "Expiry 12/08/2030",
                "12/08/1974",
            ],
            &["Licence No 1234567 É"],
        ),
        (
            true,
            &[
                "LICENCE",
                "12/08/1974",
                "LICENDE NO",
                "SMITH",
                "1234567",
                "12/08/2030",
            ],
            &[],
        ),
        (
            true,
            &[
                "Medicare",
                "1234 56789 0",
                "1 Maria Smith",
                "Valid to 08/2030",
            ],
            &["ß 56789"],
        ),
        (
            true,
            &[
                "Health card",
                "Maria  Smith",
                "CRN 123 456 789A 234567",
                "VALID TO 08/30",
            ],
            &[],
        ),
        (
            false,
            &[
                "VISA",
                "4111 1111 1111 1111",
                "MARIA SMITH",
                "Number 4111111111111111 234567",
            ],
            &[],
        ),
    ];
    for (some, front, back) in printed {
        let (left, item) = left_by(|| idscan::from_printed_text(front, back));
        assert_eq!((left, item.is_some()), (0, some), "{front:?}");
    }
}
