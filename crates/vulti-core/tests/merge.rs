//! The merge of an entry's versions (SPEC.md 6.34): nothing any version
//! held is lost, whatever is merged first, and an app from before a change
//! of the merge (`old`) settles with this one on the same vault.

#[path = "old/merge.rs"]
#[allow(dead_code)]
mod old;

use vulti_core::blob::FileRef;
use vulti_core::item::Item;
use vulti_core::merge::{combine, compact, merge_versions, normal, stamp, stamped, FIELDS};
use vulti_core::passkey::Passkey;
use vulti_core::totp::{Algorithm, Totp};
use vulti_core::vault::{Entry, PastPassword, SecondFactor};

/// A login first saved at 100.
fn login() -> Entry {
    let e = Entry {
        id: "a".into(),
        host: "bank.com".into(),
        username: "alice".into(),
        password: "pw1".into(),
        created_at: 100,
        updated_at: 100,
        ..Entry::default()
    };
    compact(stamped(&e, None))
}

/// An unlocked edit of `base` at `at`, as the apps make and seal one.
fn edit(base: &Entry, at: u64, f: impl FnOnce(&mut Entry)) -> Entry {
    let mut e = Entry {
        updated_at: at,
        ..base.clone()
    };
    f(&mut e);
    e.carry_password_history(base, at);
    compact(stamped(&e, Some(base)))
}

/// What a device holding `versions` ends with.
fn merged(versions: &[&Entry]) -> Entry {
    let mut all: Vec<&Entry> = versions.to_vec();
    all.sort_by_key(|e| std::cmp::Reverse(e.updated_at));
    let others: Vec<Entry> = all[1..].iter().map(|e| (*e).clone()).collect();
    merge_versions(all[0], &others).unwrap_or_else(|| all[0].clone())
}

fn past(e: &Entry) -> Vec<&str> {
    e.password_history
        .iter()
        .map(|p| p.password.as_str())
        .collect()
}

/// Two devices each change only the password: one wins, and the other is
/// in the history, though every field of the winner is the newest.
#[test]
fn a_password_changed_on_two_devices_is_in_the_history() {
    let base = login();
    let a = edit(&base, 400, |e| e.password = "pw2".into());
    let b = edit(&base, 300, |e| e.password = "pw3".into());
    let got = merged(&[&a, &b]);
    assert_eq!(got.password, "pw2");
    assert_eq!(past(&got), ["pw1", "pw3"]);
}

/// Two devices make the same change at different times, a third another
/// between them: the last change wins, whichever two merge first.
#[test]
fn the_last_change_counts_though_it_set_the_same_value() {
    let base = login();
    let a = edit(&base, 400, |e| e.notes = "n".into());
    let b = edit(&base, 243, |e| e.label = "home".into());
    let c = edit(&base, 304, |e| e.label = "home".into());
    let d = edit(&base, 270, |e| e.label = "work".into());
    let ab = merged(&[&a, &b]);
    let abc = merged(&[&ab, &c]);
    assert_eq!(stamp(&abc, "label"), 304);
    assert_eq!(merged(&[&abc, &d]).label, "home");
    assert_eq!(merged(&[&a, &b, &c, &d]).label, "home");
}

/// The winner was made without the date the login was added: by an app
/// from before it, or from another locked save of the same new login.
#[test]
fn the_earliest_date_added_is_kept_when_nothing_else_differs() {
    let base = login();
    let without = edit(&base, 300, |e| e.created_at = 0);
    assert_eq!(merged(&[&without, &base]).created_at, 100);
    let later = edit(&base, 300, |e| e.created_at = 200);
    let got = merged(&[&later, &base]);
    assert_eq!(got.created_at, 100);
    assert_eq!(merge_versions(&got, &[base, later]), None, "only once");
}

/// Edits one after another on one device are never merged again, nor are
/// the app's own records, written anew each time, `created_at` too.
#[test]
fn ordinary_saves_write_no_merge() {
    let one = login();
    let mut all = vec![one.clone()];
    for i in 0..14u64 {
        let next = edit(&all[0], 200 + i, |e| match i % 3 {
            0 => e.notes = format!("note {i}"),
            // Back to an earlier password now and then.
            _ => e.password = format!("pw{}", i % 8),
        });
        assert_eq!(merge_versions(&next, &all), None, "edit {i}");
        all.insert(0, next);
    }
    let uses = |at: u64| Entry {
        id: "vulti-uses-2".into(),
        notes: format!("[{at}]"),
        created_at: at,
        updated_at: at,
        ..Entry::default()
    };
    assert_eq!(merge_versions(&uses(20), &[uses(10)]), None);
}

/// Nothing to put together is no login, not a crash.
#[test]
fn combining_no_logins_gives_none() {
    assert_eq!(combine(&[]), None);
    assert_eq!(combine(&[login()]).map(|e| e.id), Some("a".into()));
}

/// SplitMix64: a seeded generator, so a failure replays.
struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }
    fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
    fn pick<T: Clone>(&mut self, of: &[T]) -> T {
        of[self.below(of.len())].clone()
    }
    /// Few times, so that they often tie, some at the end of the range.
    fn time(&mut self) -> u64 {
        self.pick(&[0, 1, 5, 10, 11, 20, 30, 31, u64::MAX - 1, u64::MAX])
    }
}

fn change(r: &mut Rng, e: &mut Entry, field: &str) {
    let text = r.pick(&["", "a", "b", "a\n\nb", "zz", "é"]).to_string();
    let some = r.below(3) > 0;
    match field {
        "host" => e.host = text,
        "username" => e.username = text,
        "password" => {
            e.password = match r.below(4) {
                0 => String::new(),
                _ => format!("pw{}", r.below(14)),
            }
        }
        "notes" => e.notes = text,
        "quick" => e.quick = !e.quick,
        "totp" => {
            e.totp = some.then(|| Totp {
                secret: r.pick(&["JBSWY3DP", "GEZDGNBV"]).into(),
                issuer: text,
                account: String::new(),
                digits: r.pick(&[6, 8]),
                period: r.pick(&[30, 60]),
                algorithm: r.pick(&[Algorithm::Sha1, Algorithm::Sha256, Algorithm::Sha512]),
                piece: 0,
                alone: r.below(2) == 0,
                fixed: false,
            })
        }
        "passkey" => {
            e.passkey = some.then(|| Passkey {
                rp_id: text,
                credential_id: vec![r.below(3) as u8; 1 + r.below(2)],
                user_handle: vec![1],
                user_name: "kim".into(),
                user_display_name: String::new(),
                private_key: vec![r.below(3) as u8; 32],
                created_at: r.time(),
            })
        }
        "item" => {
            e.item = some.then(|| Item {
                kind: r.pick(&["note", "card"]).into(),
                title: text.clone(),
                fields: (0..r.below(3))
                    .map(|_| (r.pick(&["number", "cvv", "a"]).into(), text.clone()))
                    .collect(),
                folder: String::new(),
            })
        }
        "file" => {
            e.file = some.then(|| FileRef {
                name: text,
                size: r.time(),
                ..FileRef::default()
            })
        }
        "login_url" => e.login_url = some.then_some(text),
        "retired_at" => e.retired_at = r.time(),
        "second_factor" => {
            e.second_factor = some.then(|| SecondFactor {
                method: r.pick(&["sms", "email"]).into(),
                detail: text,
            })
        }
        "label" => e.label = text,
        "alt_hosts" => {
            e.alt_hosts = (0..r.below(4))
                .map(|_| r.pick(&["a.org", "b.org", "c.org"]).into())
                .collect()
        }
        _ => unreachable!("not a field"),
    }
}

/// Another version made from `from`, sealed as some app or other might.
fn version(r: &mut Rng, from: &Entry) -> Entry {
    let mut e = Entry {
        updated_at: r.time(),
        ..from.clone()
    };
    for _ in 0..r.below(5) {
        let f = r.pick(FIELDS);
        change(r, &mut e, f);
    }
    if r.below(4) == 0 {
        e.created_at = r.time();
    }
    if r.below(3) == 0 {
        e.password_history = (0..r.below(13))
            .map(|_| PastPassword {
                password: r
                    .pick(&["", "pw1", "pw2", "pw3", "x1", "x2", "x3", "x4", "x5", "x6"])
                    .into(),
                replaced_at: r.time(),
            })
            .collect();
    }
    match r.below(6) {
        0 => e.stamps.clear(),
        // Change times from nowhere, some past the version's own date.
        1 => {
            e.stamps = FIELDS.iter().map(|f| (f.to_string(), r.time())).collect();
        }
        _ => e = stamped(&e, Some(from)),
    }
    e
}

/// The merge of versions as one version, dated by the newest: the date is
/// reconcile's to set. As it reads, whatever its spelling: [`normal`].
fn join(versions: &[&Entry]) -> Entry {
    let mut all = versions.to_vec();
    all.sort_by_cached_key(|e| {
        std::cmp::Reverse((e.updated_at, serde_json::to_string(e).unwrap()))
    });
    let others: Vec<Entry> = all[1..].iter().map(|e| (*e).clone()).collect();
    normal(&merge_versions(all[0], &others).unwrap_or_else(|| all[0].clone()))
}

/// What is merged first, or twice, changes nothing. None of the versions
/// is a deletion marker: see SPEC.md 6.34.
#[test]
fn the_order_of_merging_never_matters() {
    let mut r = Rng(1);
    for n in 0..20_000 {
        let first = version(&mut r, &login());
        let a = version(&mut r, &first);
        let from = r.pick(&[first.clone(), a.clone()]);
        let b = version(&mut r, &from);
        let from = r.pick(&[first, a.clone(), b.clone()]);
        let c = version(&mut r, &from);
        let all = join(&[&a, &b, &c]);
        assert_eq!(join(&[&join(&[&a, &b]), &c]), all, "triple {n}: ab first");
        assert_eq!(join(&[&a, &join(&[&b, &c])]), all, "triple {n}: bc first");
        assert_eq!(join(&[&b, &join(&[&c, &a])]), all, "triple {n}: ca first");
        assert_eq!(join(&[&a, &b]), join(&[&b, &a]), "triple {n}");
        assert_eq!(join(&[&a, &a]), normal(&a), "triple {n}");
        assert_eq!(join(&[&all, &a]), all, "triple {n}: a is in it");
    }
}

/// A login whose password was cleared, with a full history, and one of its
/// past passwords in use again on another device: the oldest is remembered
/// or not whichever two merge first.
#[test]
fn the_passwords_remembered_do_not_depend_on_the_order() {
    let mut full = login();
    full.password_history = (0..12u64)
        .map(|i| PastPassword {
            password: format!("old{i}"),
            replaced_at: 90 - i,
        })
        .collect();
    let (mut a, mut b) = (full.clone(), full.clone());
    a.password_history.truncate(6);
    b.password_history.drain(..6);
    let a = Entry {
        password: String::new(),
        ..a
    };
    b.password = String::new();
    b.updated_at = 99;
    let c = Entry {
        password: "old0".into(),
        password_history: Vec::new(),
        updated_at: 200,
        ..login()
    };
    let all = join(&[&a, &b, &c]);
    assert_eq!(all.password_history.len(), 10);
    assert_eq!(join(&[&join(&[&a, &b]), &c]), all);
    assert_eq!(join(&[&a, &join(&[&b, &c])]), all);
}

/// Two changes of one field in one second: the longer text stays, so notes
/// two logins had, put together by an older app under the time of one of
/// them, are not taken apart again.
#[test]
fn a_tie_keeps_the_notes_that_hold_the_other() {
    let base = Entry {
        notes: "theirs".into(),
        ..login()
    };
    let twin = Entry {
        id: "b".into(),
        created_at: 90,
        notes: "ours".into(),
        ..login()
    };
    let one = old::combine(&[base.clone(), twin.clone()]);
    let one = compact(Entry {
        updated_at: 101,
        ..one
    });
    assert_eq!(one.notes, "ours\n\ntheirs");
    let got = merged(&[
        &one,
        &Entry {
            id: "b".into(),
            ..base
        },
    ]);
    assert_eq!(got.notes, "ours\n\ntheirs");
    assert_eq!(merged(&[&one, &twin]).notes, "ours\n\ntheirs");
}

/// A tie never puts a login in a device's quick tier.
#[test]
fn a_tie_keeps_a_login_out_of_the_quick_tier() {
    let base = login();
    let at = |updated_at, quick| Entry {
        quick,
        stamps: [("quick".to_string(), 300)].into(),
        updated_at,
        ..base.clone()
    };
    let (a, b) = (at(302, true), at(301, false));
    assert!(!merged(&[&a, &b]).quick);
}
