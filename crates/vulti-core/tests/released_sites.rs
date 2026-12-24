//! Locked saves in a fleet where one device still reads sites as released
//! versions do (`acme.okta.com` is `okta.com`): both must end with one vault.

mod common;

use common::{locked_save, login, save, setup};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::Entry;

const NOW: u64 = 1000;

fn edit(host: &str, pw: &str) -> Entry {
    Entry {
        edit_of: Some("jo".into()),
        changes: vec!["password".into()],
        ..login("z", host, "jo", pw, 20)
    }
}

/// A released version names the login's site its own way in a locked Edit.
/// Taken in as a new login, it would be folded back into an Edit there,
/// taken in here again, and so on at every unlock.
#[test]
fn an_edit_that_names_the_released_site_waits_for_its_login() {
    let (vault, u) = setup();
    for (host, released) in [("acme.okta.com", "okta.com"), ("10.0.0.01", "0.01")] {
        let mut log = VaultLog::default();
        save(&vault, &u, &mut log, &login("a", host, "jo", "old", 10));
        locked_save(&vault, &mut log, &edit(released, "new"));
        let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
        assert_eq!((got.entries.len(), got.accepted), (1, 0), "{released}");
        assert_eq!(got.pending.len(), 1);
        assert_eq!(got.pending[0].matches, ["a"]);
        let before = log.clone();
        u.reconcile(&vault, &mut log, NOW + 1, &mut OsRng).unwrap();
        assert!(log == before);
    }
}

/// Only then: a login on the domain itself is the one meant, a full host is
/// one customer's, and with no login at all the Edit is kept as a new one.
#[test]
fn an_edit_for_one_customer_is_never_put_on_another() {
    let (vault, u) = setup();
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "acme.okta.com", "jo", "old", 10),
    );
    locked_save(&vault, &mut log, &edit("evil.okta.com", "new"));
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((got.accepted, got.pending.len()), (1, 0));

    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "acme.okta.com", "jo", "old", 10),
    );
    save(
        &vault,
        &u,
        &mut log,
        &login("p", "okta.com", "jo", "old", 9),
    );
    locked_save(&vault, &mut log, &edit("okta.com", "new"));
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!(got.pending[0].matches, ["p"]);

    let mut log = VaultLog::default();
    locked_save(&vault, &mut log, &edit("okta.com", "new"));
    let got = u.reconcile(&vault, &mut log, NOW, &mut OsRng).unwrap();
    assert_eq!((got.accepted, got.entries.len()), (1, 1));
}
