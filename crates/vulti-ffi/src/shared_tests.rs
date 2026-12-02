//! The sharing record when two of the owner's devices write it at once.

use super::*;

/// Two devices of one vault, each with its own log.
struct Pair {
    vault: Vault,
    unlocked: UnlockedVault,
    a: Arc<VaultLog>,
    b: Arc<VaultLog>,
}

impl Pair {
    fn new() -> Self {
        let group = p256::SecretKey::random(&mut OsRng).public_key();
        let (vault, unlocked) = vault::VaultPublic::create_unlocked(&group, &mut OsRng).unwrap();
        Self {
            vault: Vault(vault),
            unlocked: UnlockedVault::new(unlocked),
            a: VaultLog::new(),
            b: VaultLog::new(),
        }
    }

    fn read(&self, log: &VaultLog, now: u64) -> SharedState {
        let got = self.unlocked.reconcile(&self.vault, log, now).unwrap();
        got.shared.unwrap_or(SharedState {
            all: false,
            codes: true,
            ids: vec![],
            members: vec![],
            created_at: now,
            updated_at: 0,
            base: String::new(),
        })
    }

    /// One device changes the state it has read, as the apps do.
    fn change(&self, log: &VaultLog, now: u64, change: impl FnOnce(&mut SharedState)) {
        let mut state = self.read(log, now);
        change(&mut state);
        state.updated_at = now.max(state.updated_at + 1);
        let sealed = self
            .unlocked
            .seal_entry(&self.vault, shared_entry(state).unwrap())
            .unwrap();
        log.add(sealed);
        self.unlocked.reconcile(&self.vault, log, now).unwrap();
    }

    /// Both ways, then each device reconciles; twice, as two rounds of
    /// automatic sync would.
    fn sync(&self, now: u64) {
        for _ in 0..2 {
            for (from, to) in [(&self.a, &self.b), (&self.b, &self.a)] {
                let delta = from.delta_for(to.summary().unwrap()).unwrap();
                to.apply(&self.vault, delta).unwrap();
            }
            self.read(&self.a, now);
            self.read(&self.b, now);
        }
    }

    /// Both devices hold the same state, which is returned.
    fn settled(&self, now: u64) -> SharedState {
        let (a, b) = (self.read(&self.a, now), self.read(&self.b, now));
        assert_eq!(
            (a.all, a.codes, &a.ids, &a.members),
            (b.all, b.codes, &b.ids, &b.members)
        );
        assert_eq!(self.a.summary().unwrap(), self.b.summary().unwrap());
        a
    }
}

fn member(id: &str) -> SharedMember {
    SharedMember {
        id: id.into(),
        name: format!("phone {id}"),
        kind: "phone".into(),
        key: vec![4; 65],
        identity: id.as_bytes().to_vec(),
        uid: 0,
        added_at: 100,
        last_seen: 0,
        synced: String::new(),
        sent: String::new(),
        sent_seq: 0,
        synced_version: 0,
    }
}

#[test]
fn a_share_and_a_new_member_written_in_the_same_second_both_survive() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| s.members.push(member("m1")));
    p.sync(100);

    // Device A shares a login; device B, which has not seen that, adds a
    // member and takes in a member's save. Same second.
    p.change(&p.a, 200, |s| s.ids.push("login-1".into()));
    p.change(&p.b, 200, |s| {
        s.members.push(member("m2"));
        s.ids.push("saved-by-member".into());
    });
    p.sync(201);

    let s = p.settled(202);
    assert_eq!(s.ids, ["login-1", "saved-by-member"]);
    assert_eq!(
        s.members.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
        ["m1", "m2"]
    );
}

#[test]
fn the_later_change_wins_whichever_record_is_newer() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| {
        s.ids = vec!["x".into(), "y".into()];
        s.members = vec![member("m1"), member("m2")];
    });
    p.sync(100);

    // A, earlier: stops sharing x, removes m1. B, later and without A's
    // change: shares z, switches Share all on, and still lists m1.
    p.change(&p.a, 200, |s| {
        s.ids.retain(|id| id != "x");
        s.members.retain(|m| m.id != "m1");
    });
    p.change(&p.b, 300, |s| {
        s.ids.push("z".into());
        s.all = true;
    });
    p.sync(301);

    let s = p.settled(302);
    assert!(s.all);
    assert_eq!(s.ids, ["y", "z"], "x stays unshared, z is shared");
    assert_eq!(
        s.members.len(),
        1,
        "m1 stays removed though B wrote it later"
    );
    assert_eq!(s.members[0].id, "m2");

    // A removed member can be added again.
    p.change(&p.a, 400, |s| s.members.push(member("m1")));
    p.sync(401);
    assert_eq!(p.settled(402).members.len(), 2);
}

#[test]
fn opposite_changes_to_one_login_at_once_end_not_shared_on_both() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| s.ids.push("x".into()));
    p.sync(100);
    p.change(&p.a, 200, |s| s.ids.clear());
    p.sync(200);

    // Same second: A shares x again, B (which saw it unshared) shares and
    // unshares it. The tie goes to not shared.
    p.change(&p.a, 300, |s| s.ids.push("x".into()));
    p.change(&p.b, 299, |s| s.ids.push("x".into()));
    p.change(&p.b, 300, |s| s.ids.clear());
    p.sync(301);
    assert!(p.settled(302).ids.is_empty());
}

#[test]
fn merging_settles_and_changes_nothing_when_one_device_wrote() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| s.ids.push("x".into()));
    p.sync(100);
    let before = p.a.summary().unwrap();
    p.sync(500);
    assert_eq!(
        p.a.summary().unwrap(),
        before,
        "no new record without a second writer"
    );

    p.change(&p.a, 600, |s| s.ids.push("y".into()));
    p.change(&p.b, 600, |s| s.ids.push("z".into()));
    p.sync(601);
    let settled = p.a.summary().unwrap();
    p.sync(900);
    assert_eq!(p.a.summary().unwrap(), settled, "merged once, then quiet");
    assert_eq!(p.settled(901).ids, ["x", "y", "z"]);
}

#[test]
fn a_record_from_before_the_parts_were_timed_still_reads_and_merges() {
    let p = Pair::new();
    let old = |ids: &[&str], at: u64| {
        let notes = serde_json::json!({ "all": false, "ids": ids, "members": [] }).to_string();
        let entry = Entry {
            id: SHARED_ENTRY_ID.into(),
            notes,
            created_at: 50,
            updated_at: at,
            ..Entry::default()
        };
        p.unlocked.seal_entry(&p.vault, entry).unwrap()
    };
    p.a.add(old(&["x"], 100));
    assert_eq!(p.read(&p.a, 100).ids, ["x"]);
    p.b.add(old(&["y"], 101));
    p.sync(102);
    assert_eq!(p.settled(103).ids, ["x", "y"]);

    // A change made now beats it.
    p.change(&p.b, 200, |s| s.ids.retain(|id| id != "x"));
    p.sync(201);
    assert_eq!(p.settled(202).ids, ["y"]);
}

#[test]
fn share_2fa_codes_is_on_for_an_old_record_and_the_later_switch_wins() {
    let p = Pair::new();
    let old = serde_json::json!({ "all": false, "ids": ["x"], "members": [] }).to_string();
    let entry = Entry {
        id: SHARED_ENTRY_ID.into(),
        notes: old,
        created_at: 50,
        updated_at: 100,
        ..Entry::default()
    };
    p.a.add(p.unlocked.seal_entry(&p.vault, entry).unwrap());
    assert!(
        p.read(&p.a, 100).codes,
        "a record from before the switch shares codes"
    );
    p.sync(101);

    // A switches it off; B, later and without seeing that, shares y.
    p.change(&p.a, 200, |s| s.codes = false);
    p.change(&p.b, 300, |s| s.ids.push("y".into()));
    p.sync(301);
    let s = p.settled(302);
    assert!(!s.codes, "B's later record did not switch codes back on");
    assert_eq!(s.ids, ["x", "y"]);

    // On again, from B.
    p.change(&p.b, 400, |s| s.codes = true);
    p.sync(401);
    assert!(p.settled(402).codes);
}

#[test]
fn without_share_2fa_codes_members_get_no_codes() {
    let code = Totp {
        secret: "JBSWY3DPEHPK3PXP".into(),
        issuer: String::new(),
        account: String::new(),
        digits: 6,
        period: 30,
        algorithm: TotpAlgorithm::Sha1,
    };
    let entries = vec![
        Entry {
            id: "both".into(),
            host: "bank.com".into(),
            password: "pw".into(),
            totp: Some(code.clone()),
            ..Entry::default()
        },
        Entry {
            id: "code-only".into(),
            host: "mail.com".into(),
            totp: Some(code),
            ..Entry::default()
        },
    ];
    let mut state = SharedState {
        all: true,
        codes: true,
        ids: vec![],
        members: vec![],
        created_at: 0,
        updated_at: 0,
        base: String::new(),
    };
    let with = shared_logins(state.clone(), entries.clone());
    assert_eq!(with.len(), 2);
    assert!(with.iter().all(|e| e.totp.is_some()));
    let digest_with = shared_digest(state.clone(), entries.clone());

    state.codes = false;
    let without = shared_logins(state.clone(), entries.clone());
    assert_eq!(without.len(), 1, "a login with only a code is not shared");
    assert_eq!(without[0].id, "both");
    assert_eq!(
        (without[0].password.as_str(), &without[0].totp),
        ("pw", &None)
    );
    assert_ne!(
        shared_digest(state, entries),
        digest_with,
        "members show Update waiting until they get the change"
    );
}

#[test]
fn a_members_new_key_wins_over_the_other_devices_copy() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| s.members.push(member("m1")));
    p.sync(100);

    // A records the member's new key (smaller bytes than the old one, so a
    // tie would keep the old); B, later and without A's change, shares a login.
    p.change(&p.a, 200, |s| s.members[0].key = vec![1; 65]);
    p.change(&p.b, 300, |s| s.ids.push("login-1".into()));
    p.sync(301);

    let s = p.settled(302);
    assert_eq!(s.members[0].key, vec![1; 65], "the new key is kept on both");
    assert_eq!(s.ids, ["login-1"]);
}
