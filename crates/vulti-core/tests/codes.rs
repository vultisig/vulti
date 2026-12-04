//! One-time codes need two devices (SPEC.md 6.23): a quick store holds only
//! its device's piece of each code, a code shows only with a second
//! device's piece, and no piece ever reaches the vault or a new login.

mod common;

use common::{cred, locked_save, save, setup};
use vulti_core::rng::OsRng;
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::sync::VaultLog;
use vulti_core::totp::Totp;
use vulti_core::vault::{Credential, Entry};
use vulti_core::Error;

fn code() -> Totp {
    Totp::from_secret("JBSWY3DPEHPK3PXP", "Bank", "jo").unwrap()
}

fn with_code(id: &str, host: &str, user: &str, pw: &str, t: Totp) -> Entry {
    Entry {
        totp: Some(t),
        ..common::login(id, host, user, pw, 10)
    }
}

#[test]
fn a_code_shows_only_with_two_devices() {
    let (_, unlocked) = setup();
    let entries = [
        with_code("b", "bank.com", "jo", "pw", code()),
        with_code("m", "mail.com", "", "", code()), // a code alone, no password
        with_code(
            "k",
            "keep.com",
            "jo",
            "pw",
            Totp {
                alone: true,
                ..code()
            },
        ),
    ];
    let want = code().code_at(1000).unwrap();
    let (d1, d2) = (
        SoftwareDeviceKey::generate(&mut OsRng),
        SoftwareDeviceKey::generate(&mut OsRng),
    );
    let s1 = QuickStore::rebuild(
        &d1,
        &unlocked.code_pieces(&entries, 1).unwrap(),
        0,
        &mut OsRng,
    )
    .unwrap();
    let s2 = QuickStore::rebuild(
        &d2,
        &unlocked.code_pieces(&entries, 2).unwrap(),
        0,
        &mut OsRng,
    )
    .unwrap();

    let mine = s1.get(&d1, "bank.com").unwrap().unwrap()[0].clone();
    assert_eq!(mine.password, "pw", "the password is there as before");
    let p1 = mine.totp.unwrap();
    assert_eq!(p1.piece, 1);
    assert!(
        matches!(p1.code_at(1000), Err(Error::CodeNeedsTwoDevices)),
        "one device: no code"
    );
    let p2 = s2.find(&d2, "bank").unwrap()[0].totp.clone().unwrap();
    assert_eq!(p2.piece, 2);
    assert_eq!(
        Totp::join(&p2, &p1).unwrap().code_at(1000).unwrap(),
        want,
        "two devices: the code"
    );
    assert!(Totp::join(&p1, &p1).is_err());

    // A code alone (no password) is still found, as a piece.
    assert_eq!(
        s1.get(&d1, "mail.com").unwrap().unwrap()[0]
            .totp
            .as_ref()
            .unwrap()
            .piece,
        1
    );
    // One kept on one device alone stays whole and shows there.
    let kept = s1.get(&d1, "keep.com").unwrap().unwrap()[0]
        .totp
        .clone()
        .unwrap();
    assert_eq!((kept.piece, kept.code_at(1000).unwrap()), (0, want));
    assert!(unlocked.code_pieces(&entries, 0).is_err());
}

#[test]
fn a_quick_store_never_holds_a_whole_code_that_is_not_kept_alone() {
    let d = SoftwareDeviceKey::generate(&mut OsRng);
    // An app that forgot code_pieces: the codes are left out, not stored whole.
    let mut s = QuickStore::rebuild(
        &d,
        &[
            with_code("b", "bank.com", "jo", "pw", code()),
            with_code("m", "mail.com", "", "", code()),
        ],
        0,
        &mut OsRng,
    )
    .unwrap();
    assert_eq!(s.get(&d, "bank.com").unwrap().unwrap()[0].totp, None);
    assert!(
        s.get(&d, "mail.com").unwrap().is_none(),
        "a code-only login has nothing to hold"
    );
    // A code saved while locked waits for the next unlock.
    s.upsert(
        &d,
        "new.com",
        Credential {
            totp: Some(code()),
            ..cred("jo", "pw")
        },
        &mut OsRng,
    )
    .unwrap();
    assert_eq!(s.get(&d, "new.com").unwrap().unwrap()[0].totp, None);
    s.upsert(
        &d,
        "solo.com",
        Credential {
            totp: Some(Totp {
                alone: true,
                ..code()
            }),
            ..cred("jo", "pw")
        },
        &mut OsRng,
    )
    .unwrap();
    assert!(
        s.get(&d, "solo.com").unwrap().unwrap()[0]
            .totp
            .as_ref()
            .unwrap()
            .alone
    );
}

#[test]
fn a_piece_never_reaches_the_vault() {
    let (vault, unlocked) = setup();
    let piece = code().piece_for(1, &[1u8; 32]).unwrap();
    let mut log = VaultLog::default();
    // Unlocked: refused outright.
    assert!(unlocked
        .seal_entry(
            &vault,
            &with_code("b", "bank.com", "jo", "pw", piece.clone()),
            &mut OsRng
        )
        .is_err());
    save(
        &vault,
        &unlocked,
        &mut log,
        &with_code("b", "bank.com", "jo", "pw", code()),
    );
    // Locked: an edit carrying its quick store's piece keeps the real code;
    // a new login with a piece gets no code.
    locked_save(
        &vault,
        &mut log,
        &Entry {
            edit_of: Some("jo".into()),
            ..with_code("e", "bank.com", "jo", "pw2", piece.clone())
        },
    );
    locked_save(
        &vault,
        &mut log,
        &with_code("n", "new.com", "al", "pw", piece),
    );
    let got = unlocked
        .reconcile(&vault, &mut log, 1000, &mut OsRng)
        .unwrap();
    let new = got.entries.iter().find(|e| e.host == "new.com").unwrap();
    assert_eq!(new.totp, None);
    let bank = got.entries.iter().find(|e| e.host == "bank.com").unwrap();
    assert_eq!(bank.totp, Some(code()));
    assert_eq!(got.pending.len(), 1);
}

#[test]
fn a_store_from_before_gives_no_whole_code_until_rebuilt() {
    // A quick store written before codes needed two devices holds whole codes.
    let d = SoftwareDeviceKey::generate(&mut OsRng);
    let mut s = QuickStore::default();
    let old = Credential {
        totp: Some(code()),
        ..cred("jo", "pw")
    };
    let kept = Credential {
        totp: Some(Totp {
            alone: true,
            ..code()
        }),
        ..cred("al", "pw2")
    };
    s.put(&d, "bank.com", &[old, kept], &mut OsRng).unwrap();
    let got = s.get(&d, "bank.com").unwrap().unwrap();
    assert_eq!(
        got[0].totp, None,
        "a whole code not kept on one device is not given out"
    );
    assert_eq!(got[0].password, "pw", "the login itself is");
    assert!(
        got[1]
            .totp
            .as_ref()
            .is_some_and(|t| t.alone && t.piece == 0),
        "a code kept on one device still is"
    );
    let found = s.find(&d, "bank.com").unwrap();
    assert!(
        found[0].totp.is_none() && found[1].totp.is_some(),
        "Get on the home screen the same"
    );
}
