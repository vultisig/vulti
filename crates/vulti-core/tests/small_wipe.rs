//! Files, notes and vault slots free no memory that still has what they
//! hold in it: what they hand back is the caller's.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use vulti_core::blob::{open_file, seal_file, FileRef};
use vulti_core::quick::SoftwareDeviceKey;
use vulti_core::rng::OsRng;
use vulti_core::share::{seal_to_device, UnsyncedNote};
use vulti_core::vaults::VaultSlot;
use vulti_core::Error;

const SECRET: &[u8] = b"SECRET";

thread_local! {
    static LOOK: Cell<bool> = const { Cell::new(false) };
    static LEFT: Cell<usize> = const { Cell::new(0) };
}

/// The system's allocator, counting blocks freed with [`SECRET`] in them.
struct Watch;

unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // Zeroed, so that a block never shows what an earlier one held.
        unsafe { System.alloc_zeroed(l) }
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if LOOK.try_with(Cell::get).unwrap_or(false) {
            let block = unsafe { std::slice::from_raw_parts(p, l.size()) };
            if block.windows(SECRET.len()).any(|w| w == SECRET) {
                LEFT.with(|n| n.set(n.get() + 1));
            }
        }
        unsafe { System.dealloc(p, l) }
    }
}

#[global_allocator]
static WATCH: Watch = Watch;

/// How many blocks `f` freed with a secret in them; what it returns is
/// dropped after.
fn left<T>(f: impl FnOnce() -> T) -> usize {
    LEFT.with(|n| n.set(0));
    LOOK.with(|l| l.set(true));
    let out = f();
    LOOK.with(|l| l.set(false));
    drop(out);
    LEFT.with(Cell::get)
}

#[test]
fn a_file_of_another_length_is_not_left_decrypted() {
    let plain = [SECRET, &[7; 5000]].concat();
    assert!(left(|| drop(plain.clone())) > 0, "it would be seen");
    let (blob, id, key) = seal_file(&plain, &mut OsRng).unwrap();
    let file = FileRef {
        size: plain.len() as u64,
        blob: id,
        key,
        ..FileRef::default()
    };
    assert_eq!(left(|| open_file(&file, &blob).unwrap()), 0);
    let other = FileRef { size: 1, ..file };
    assert_eq!(
        left(|| assert_eq!(open_file(&other, &blob), Err(Error::Decrypt))),
        0
    );
}

#[test]
fn a_saved_changes_note_is_not_left_behind() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let own = device.public_key().unwrap();
    // Short and long, and with letters JSON escapes: its text then grows.
    // (Reading an escape, serde_json keeps the text in a buffer of its own,
    // which nothing here can reach: only sealing is looked at with those.)
    for more in ["", "\"\n\u{1}", &"\"x".repeat(400)] {
        let note = UnsyncedNote {
            site: format!("SECRET site{more}"),
            username: format!("SECRET{more} name"),
            kind: "add".into(),
            at: 7,
            by: format!("SECRET Mac{more}"),
        };
        let mut sealed = Vec::new();
        assert_eq!(
            left(|| sealed = note.seal(&own, &mut OsRng).unwrap()),
            0,
            "sealing"
        );
        assert_eq!(UnsyncedNote::open(&device, &own, &sealed).unwrap(), note);
        if !more.contains('"') {
            assert_eq!(
                left(|| UnsyncedNote::open(&device, &own, &sealed).unwrap()),
                0,
                "opening"
            );
        }
    }
    // One of a later version, which is refused after it is read.
    let later =
        br#"{"t":"vulti/unsynced","v":2,"site":"SECRET","username":"","kind":"add","at":1}"#;
    let sealed = seal_to_device(&own, later, &mut OsRng).unwrap();
    assert_eq!(
        left(|| assert!(UnsyncedNote::open(&device, &own, &sealed).is_err())),
        0
    );
}

#[test]
fn a_vaults_state_is_not_left_behind() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let slot = VaultSlot::derive(&device, "main").unwrap();
    let state = [SECRET, &[7; 9000]].concat();
    let mut blob = Vec::new();
    assert_eq!(left(|| blob = slot.seal(&state, &mut OsRng).unwrap()), 0);
    assert_eq!(left(|| slot.open(&blob).unwrap()), 0);
}
