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
