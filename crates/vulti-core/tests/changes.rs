//! "2 changes from your other devices" (SPEC.md 6.26): what a locked device
//! has not seen, counted for it by an unlocked one.

use vulti_core::device::changed_since;
use vulti_core::vault::Entry;

fn entry(id: &str, updated_at: u64) -> Entry {
    Entry {
        id: id.into(),
        host: "a.example".into(),
        username: id.into(),
        updated_at,
        ..Entry::default()
    }
}

#[test]
fn counts_what_changed_after_the_device_last_saved_its_vault_except_its_own_saves() {
    let entries = vec![
        entry("old", 100),       // seen before the device locked
        entry("seen-edge", 200), // saved at the very moment: seen
        entry("wifi", 250),      // added on the Mac since: news
        entry("edited", 300),    // edited on the iPhone since: news
        entry("mine", 260),      // the locked device's own save, now joined: not news
        Entry {
            deleted: true,
            ..entry("gone", 400)
        }, // a deletion leaves no live entry
        Entry {
            retired_at: 410,
            ..entry("retired", 410)
        }, // nor does a retirement
    ];
    assert_eq!(changed_since(&entries, 200, &["mine".to_owned()]), 2);
    assert_eq!(changed_since(&entries, 0, &[]), 5);
    assert_eq!(changed_since(&entries, 1_000, &[]), 0);
}
