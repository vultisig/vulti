//! `{:?}` of what holds a password or opens a vault shows none of it: a log
//! line or a failed assertion is no place for one.

mod common;

use common::{create, dkg_k, MEMBERS};
use vulti_core::item::Item;
use vulti_core::rng::OsRng;
use vulti_core::totp::Totp;
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Credential, Entry, PastPassword};

#[test]
fn an_entry_shows_no_secret() {
    let past = PastPassword {
        password: "secret-1".into(),
        replaced_at: 7,
    };
    let entry = Entry {
        id: "entry-id".into(),
        username: "secret-2".into(),
        password: "secret-3".into(),
        notes: "secret-4".into(),
        totp: Totp::fixed_value("987654"),
        item: Some(Item {
            title: "secret-5".into(),
            kind: String::new(),
            fields: Default::default(),
            folder: String::new(),
        }),
        password_history: vec![past.clone()],
        updated_at: 99,
        ..Entry::default()
    };
    let credential = Credential {
        username: "secret-6".into(),
        password: "secret-7".into(),
        notes: "secret-8".into(),
        ..Credential::default()
    };
    let shown = format!("{entry:?} {past:?} {credential:?}");
    assert!(!shown.contains("secret-") && !shown.contains("987654"));
    assert!(shown.contains("entry-id") && shown.contains("99"));
}

#[test]
fn a_partial_unlock_shows_only_whose_it_is() {
    let (shares, k) = dkg_k(&MEMBERS);
    let challenge = create(&shares, &k).0.challenge().unwrap();
    let partial = partial_unlock(&shares[1], &challenge, &mut OsRng).unwrap();
    // Not `assert_eq`, which would print it.
    let shown = format!("{partial:?} {:?}", partial.proof);
    assert!(shown == "PartialUnlock { id: 2, epoch: 0, .. } DleqProof { .. }");
}
