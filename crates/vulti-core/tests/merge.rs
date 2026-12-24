//! The merge of an entry's versions (SPEC.md 6.34): nothing any version
//! held is lost, whatever is merged first, and an app from before a change
//! of the merge (`old`) settles with this one on the same vault.

#[path = "old/merge.rs"]
#[allow(dead_code)]
mod old;

use vulti_core::merge::{compact, merge_versions, stamp, stamped};
use vulti_core::vault::Entry;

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
