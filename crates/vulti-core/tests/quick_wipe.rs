//! No memory that the quick tier or a passkey gives back still holds a
//! password, a note or a private key: an allocator that looks at every block
//! as it is freed. (Alone in this file: the allocator is the whole test
//! binary's.)

mod common;

use common::cred;
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::sync::OnceLock;
use vulti_core::blob::FileRef;
use vulti_core::passkey::Passkey;
use vulti_core::quick::{key_operations, QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::vault::{Credential, Entry};

const PASSWORD: &str = "PW-needle-0001";
const NOTES: &str = "NT-needle-0002";
const FILE_KEY: &str = "FK-needle-0003";
/// The passkey's private key, as bytes and as hex.
static KEY: OnceLock<([u8; 12], [u8; 12])> = OnceLock::new();

thread_local! {
    static WATCHING: Cell<bool> = const { Cell::new(false) };
    static LEFT_BEHIND: Cell<usize> = const { Cell::new(0) };
}

struct Watch;

// `realloc` is GlobalAlloc's own: a new block, a copy, and `dealloc` of the old.
unsafe impl GlobalAlloc for Watch {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        // Zeroed, so that a block holds nothing its owner did not write.
        System.alloc_zeroed(l)
    }

    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        if WATCHING.with(Cell::get) {
            let block = std::slice::from_raw_parts(p, l.size());
            let has = |n: &[u8]| block.windows(n.len()).any(|w| w == n);
            if [PASSWORD, NOTES, FILE_KEY]
                .iter()
                .any(|n| has(n.as_bytes()))
                || KEY.get().is_some_and(|(b, h)| has(b) || has(h))
            {
                LEFT_BEHIND.with(|n| n.set(n.get() + 1));
            }
        }
        System.dealloc(p, l);
    }
}

#[global_allocator]
static ALLOCATOR: Watch = Watch;

/// How many blocks with a secret in them were freed while `f` ran.
fn left_behind<T>(f: impl FnOnce() -> T) -> (usize, T) {
    LEFT_BEHIND.with(|n| n.set(0));
    WATCHING.with(|w| w.set(true));
    let out = f();
    WATCHING.with(|w| w.set(false));
    (LEFT_BEHIND.with(Cell::get), out)
}

fn secret(user: &str) -> Credential {
    Credential {
        notes: NOTES.into(),
        ..cred(user, PASSWORD)
    }
}

#[test]
fn nothing_freed_still_holds_a_secret() {
    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let pk = Passkey::create("bank.com", b"u", "jo", "", 0, &mut OsRng).unwrap();
    let hexed = hex::encode(&pk.private_key);
    KEY.set((
        pk.private_key[..12].try_into().unwrap(),
        hexed.as_bytes()[..12].try_into().unwrap(),
    ))
    .unwrap();

    // The watch itself works.
    assert_eq!(left_behind(|| drop(PASSWORD.to_string())).0, 1);
    assert_eq!(left_behind(|| drop(hexed)).0, 1);

    let login = Entry {
        id: "a".into(),
        host: "bank.com".into(),
        username: "jo".into(),
        password: PASSWORD.into(),
        notes: NOTES.into(),
        quick: true,
        alt_hosts: vec!["bank.example".into()],
        ..Entry::default()
    };
    let entries = [
        login.clone(),
        Entry {
            id: "b".into(),
            password: String::new(),
            alt_hosts: vec![],
            passkey: Some(pk.clone()),
            ..login.clone()
        },
        Entry {
            id: "c".into(),
            host: String::new(),
            password: String::new(),
            alt_hosts: vec![],
            file: Some(FileRef {
                label: "deed".into(),
                key: FILE_KEY.into(),
                ..FileRef::default()
            }),
            ..login.clone()
        },
    ];
    assert_eq!(left_behind(|| key_operations(&entries)).0, 0, "count");
    let (left, store) =
        left_behind(|| QuickStore::rebuild(&device, &entries, 3, &mut OsRng).unwrap());
    assert_eq!(left, 0, "rebuild");
    let mut store = store;

    // What a caller is given is the caller's to wipe: kept until the watch is over.
    let (left, got) = left_behind(|| store.get(&device, "bank.com").unwrap());
    assert_eq!((left, got.unwrap().len()), (0, 2), "get");
    let (left, got) = left_behind(|| store.find(&device, "bank").unwrap());
    assert_eq!((left, got.len()), (0, 1), "find by name");
    let (left, got) = left_behind(|| store.find(&device, "bank.com").unwrap());
    assert_eq!((left, got.len()), (0, 1), "find by site");
    let (left, got) = left_behind(|| QuickStore::find_in_entries(&entries, "bank").unwrap());
    assert_eq!((left, got.len()), (0, 1), "find in the vault");
    let (left, got) = left_behind(|| store.passkeys(&device, "bank.com", &[]).unwrap());
    assert_eq!((left, got.len()), (0, 1), "passkeys");

    let added = secret("new");
    let (left, _) = left_behind(|| {
        store
            .upsert(&device, "bank.com", added, &mut OsRng)
            .unwrap()
    });
    assert_eq!(left, 0, "a locked save");
    let changed = Credential {
        password: "another".into(),
        ..cred("new", "")
    };
    let (left, _) = left_behind(|| {
        store
            .upsert_edit(&device, "bank.com", "new", changed, &mut OsRng)
            .unwrap()
    });
    assert_eq!(left, 0, "a locked edit");

    let (left, _) = left_behind(|| {
        (
            pk.register(&[1; 32]).unwrap(),
            pk.assert(&[1; 32]).unwrap(),
            pk.public_key_cose().unwrap(),
        )
    });
    assert_eq!(left, 0, "a sign-in");
    let mut json = serde_json::to_string(&pk).unwrap();
    let (left, back) = left_behind(|| serde_json::from_str::<Passkey>(&json).unwrap());
    assert!(back == pk);
    assert_eq!(left, 0, "reading a passkey");
    zeroize::Zeroize::zeroize(&mut json);
}
