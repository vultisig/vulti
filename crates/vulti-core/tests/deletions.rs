//! Three devices, each offline, edit, delete or save one login again, and
//! then meet two at a time in every order: they end with one vault, the
//! latest of what was done stands, and nothing of a deleted login is left.

mod common;

use common::{create, dkg_k, locked_save, login, save, sync, unlock, MEMBERS};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::{Entry, UnlockedVault, VaultPublic};

/// What a device does with the login, and how long after its time the last
/// of it is.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Did {
    Nothing,
    Edit,
    Note,
    Delete,
    DeleteAndSaveAgain,
    LockedAdd,
}
use Did::*;

const ALL: [Did; 6] = [Nothing, Edit, Note, Delete, DeleteAndSaveAgain, LockedAdd];
const PAIRS: [(usize, usize); 3] = [(0, 1), (0, 2), (1, 2)];

fn first() -> Entry {
    Entry {
        notes: "secret note".into(),
        totp: Some(
            vulti_core::totp::parse_otpauth("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP").unwrap(),
        ),
        ..login("a", "bank.com", "al", "secret-0", 10)
    }
}

/// The marker as the apps write it: it keeps what they do not clear.
fn marker(e: &Entry, at: u64) -> Entry {
    Entry {
        deleted: true,
        host: String::new(),
        username: String::new(),
        password: String::new(),
        notes: String::new(),
        quick: false,
        updated_at: at,
        ..e.clone()
    }
}

fn act(v: &VaultPublic, u: &UnlockedVault, log: &mut VaultLog, i: usize, did: Did, at: u64) {
    let new = format!("secret-{}", i + 1);
    let edit = |change: &dyn Fn(&mut Entry)| {
        let mut e = first();
        e.updated_at = at;
        change(&mut e);
        e
    };
    match did {
        Nothing => {}
        Edit => save(v, u, log, &edit(&|e| e.password = new.clone())),
        Note => save(v, u, log, &edit(&|e| e.notes = format!("secret note {i}"))),
        Delete => save(v, u, log, &marker(&first(), at)),
        DeleteAndSaveAgain => {
            save(v, u, log, &marker(&first(), at));
            u.reconcile(v, log, at + 1, &mut OsRng).unwrap();
            save(v, u, log, &login("a", "bank.com", "al", &new, at + 50));
        }
        LockedAdd => locked_save(v, log, &login("x", "bank.com", "al", &new, at)),
    }
}

fn swap(v: &VaultPublic, logs: &mut [VaultLog; 3], (a, b): (usize, usize)) {
    let (left, right) = logs.split_at_mut(b);
    sync(v, &mut left[a], &mut right[0]);
}

#[test]
fn three_devices_agree_on_a_deletion_in_every_order() {
    let (s, k) = dkg_k(&MEMBERS);
    let v = create(&s, &k).0;
    // Every choice of three, each with its own times and order of meeting.
    for n in 0..ALL.len().pow(3) {
        let did = [n, n / 6, n / 36].map(|x| ALL[x % 6]);
        let order = n % 27;
        let mut at = [100, 200, 300];
        at.rotate_left(n / 7 % 3);
        let what = format!("{did:?} at {at:?}, order {order}");
        let us = PAIRS.map(|(x, y)| unlock(&v, &s[x], &s[y]));
        let mut start = VaultLog::default();
        save(&v, &us[0], &mut start, &first());
        let mut logs = [start.clone(), start.clone(), start];
        let mut now = 1_000;
        for i in 0..3 {
            us[i].reconcile(&v, &mut logs[i], 20, &mut OsRng).unwrap();
            act(&v, &us[i], &mut logs[i], i, did[i], at[i]);
        }
        let mut read = |logs: &mut [VaultLog; 3]| {
            now += 10;
            [0, 1, 2].map(|i| us[i].reconcile(&v, &mut logs[i], now, &mut OsRng).unwrap())
        };
        for m in [order % 3, order / 3 % 3, order / 9] {
            swap(&v, &mut logs, PAIRS[m]);
            if n % 2 == 0 {
                read(&mut logs);
            }
        }
        for _ in 0..4 {
            PAIRS.iter().for_each(|&p| swap(&v, &mut logs, p));
            read(&mut logs);
        }
        // They agree, and have nothing more to say.
        let got = read(&mut logs);
        assert!(got[0] == got[1] && got[1] == got[2], "{what}");
        // (Each may have signed a retirement itself: the ids say it.)
        let [a, b, c] = [0, 1, 2].map(|i| serde_json::to_string(&logs[i].summary()).unwrap());
        assert!(a == b && b == c, "{what}");
        if did.contains(&LockedAdd) {
            // A login saved while locked is there, whatever was deleted.
            let there = got[0].entries.len() + got[0].pending.len();
            assert!(there > 0, "{what}");
            continue;
        }
        let end = |i: &usize| at[*i] + if did[*i] == DeleteAndSaveAgain { 50 } else { 0 };
        let last = (0..3).filter(|&i| did[i] != Nothing).max_by_key(end);
        if last.is_some_and(|i| did[i] == Delete) {
            assert!(got[0].entries.is_empty(), "{what}");
            for record in logs[0].delta_for(&Default::default()).records {
                let e = us[0].open_entry(&hex::decode(record).unwrap()).unwrap();
                let left = serde_json::to_string(&e).unwrap();
                assert!(!left.contains("secret"), "left in the log: {what}");
            }
        } else {
            assert_eq!(got[0].entries.len(), 1, "{what}");
            let e = &got[0].entries[0];
            let kept = |i| e.password == format!("secret-{}", i + 1);
            let kept = |i: usize| match did[i] {
                Note => e.notes == format!("secret note {i}"),
                _ => kept(i),
            };
            assert!(last.is_none_or(kept), "the last change stands: {what}");
        }
    }
}
