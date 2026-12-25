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
        let group =
            <p384::SecretKey as p384::elliptic_curve::Generate>::generate_from_rng(&mut OsRng)
                .public_key();
        let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
        let (vault, unlocked) = vault::VaultPublic::create(&group, &k, &mut OsRng).unwrap();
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
            kinds: vec![],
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
        own: false,
        own_all: false,
        own_ids: vec![],
        own_kinds: vec![],
        agent: false,
        ask: false,
        open_ids: vec![],
        grants: vec![],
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

/// The decoy shows what the real vault has now. A password the real one
/// replaced is in no copy's history: not where it was replaced, not on a
/// device that writes its own copy, not once the two decoys meet.
#[test]
fn a_decoy_copy_never_holds_a_replaced_password() {
    // When each device writes the first copy, then the changed one.
    for at in [[10, 10, 20, 20], [10, 12, 20, 23], [10, 11, 23, 20]] {
        for sync_between in [false, true] {
            let p = Pair::new();
            let copy = |password: &str, updated_at| -> Vec<Entry> {
                let e = vault::Entry {
                    id: "e".into(),
                    host: "news.example".into(),
                    username: "reader".into(),
                    password: password.into(),
                    created_at: 5,
                    updated_at,
                    ..Default::default()
                };
                vec![e.into()]
            };
            let mirror = |log: &VaultLog, password: &str, now| {
                p.unlocked
                    .mirror(&p.vault, log, copy(password, now), now)
                    .unwrap()
            };
            let history = |log: &VaultLog, now| {
                let got = p.unlocked.reconcile(&p.vault, log, now).unwrap();
                assert_eq!(got.entries[0].password, "second");
                got.entries[0].password_history.len()
            };
            mirror(&p.a, "first", at[0]);
            mirror(&p.b, "first", at[1]);
            if sync_between {
                p.sync(15);
            }
            assert!(mirror(&p.a, "second", at[2]));
            assert!(mirror(&p.b, "second", at[3]));
            assert_eq!((history(&p.a, 30), history(&p.b, 30)), (0, 0));
            p.sync(40);
            assert_eq!((history(&p.a, 50), history(&p.b, 50)), (0, 0));
            assert!(!mirror(&p.a, "second", 60));
        }
    }
}

/// Opened by its own password after a sync, the decoy reads two copies of a
/// login as edits (it cannot know what it is), and the replaced password goes
/// into a history. The real vault's next unlock takes it out.
#[test]
fn a_mirror_empties_the_history_of_a_copy() {
    let p = Pair::new();
    let mirror = |log: &VaultLog, password: &str, now| {
        let e = vault::Entry {
            id: "e".into(),
            host: "news.example".into(),
            username: "reader".into(),
            password: password.into(),
            created_at: 5,
            updated_at: 10,
            ..Default::default()
        };
        p.unlocked
            .mirror(&p.vault, log, vec![e.into()], now)
            .unwrap()
    };
    let history = |log: &VaultLog, now| {
        let got = p.unlocked.reconcile(&p.vault, log, now).unwrap();
        assert_eq!(got.entries[0].password, "second");
        got.entries[0].password_history.len()
    };
    mirror(&p.a, "first", 10);
    mirror(&p.b, "first", 12);
    mirror(&p.a, "second", 20);
    let delta = p.a.delta_for(p.b.summary().unwrap()).unwrap();
    p.b.apply(&p.vault, delta).unwrap();
    history(&p.b, 30);
    assert!(mirror(&p.b, "second", 40));
    assert_eq!(history(&p.b, 50), 0);
    assert!(!mirror(&p.b, "second", 60));
    p.sync(70);
    assert_eq!((history(&p.a, 80), history(&p.b, 80)), (0, 0));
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
fn members_never_get_codes() {
    let code = Totp {
        secret: "JBSWY3DPEHPK3PXP".into(),
        issuer: String::new(),
        account: String::new(),
        digits: 6,
        period: 30,
        algorithm: TotpAlgorithm::Sha1,
        piece: 0,
        alone: false,
        fixed: false,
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
    // Whatever the old "Share 2FA codes" switch says: a code shows only with
    // two of the owner's devices, so a member gets the password alone.
    for codes in [true, false] {
        let state = SharedState {
            all: true,
            codes,
            ids: vec![],
            members: vec![],
            created_at: 0,
            updated_at: 0,
            base: String::new(),
            kinds: vec![],
        };
        let got = shared_logins(state, entries.clone());
        assert_eq!(got.len(), 1, "a login with only a code is not shared");
        assert_eq!(
            (got[0].id.as_str(), got[0].password.as_str(), &got[0].totp),
            ("both", "pw", &None)
        );
        assert!(got[0].owner_code, "the member is told a code is needed");
    }
}

/// A member sees that a shared login needs a code, never the code: through
/// the package, its store and Get. Adding a code changes the digest, so
/// members are sent it.
#[test]
fn a_member_sees_a_code_is_needed_but_never_the_code() {
    let state = SharedState {
        all: true,
        codes: false,
        ids: vec![],
        members: vec![],
        created_at: 0,
        updated_at: 0,
        base: String::new(),
        kinds: vec![],
    };
    let plain = Entry {
        id: "a".into(),
        host: "bank.com".into(),
        username: "me".into(),
        password: "pw".into(),
        quick: true,
        ..Entry::default()
    };
    let with_code = Entry {
        totp: Some(Totp {
            secret: "JBSWY3DPEHPK3PXP".into(),
            issuer: String::new(),
            account: String::new(),
            digits: 6,
            period: 30,
            algorithm: TotpAlgorithm::Sha1,
            piece: 0,
            alone: false,
            fixed: false,
        }),
        ..plain.clone()
    };
    assert_ne!(
        shared_digest(state.clone(), vec![plain]),
        shared_digest(state.clone(), vec![with_code.clone()]),
        "adding a code is a change for members"
    );

    // As the member's device has it after opening the package.
    let mut got = shared_logins(state, vec![with_code]);
    got[0].quick = true;
    let found = quick_find_in_entries(got.clone(), "bank.com".into()).unwrap();
    assert_eq!(found.len(), 1);
    assert!(found[0].owner_code);
    assert_eq!(found[0].totp, None);
    // A round trip through the vault's own type keeps it.
    let back: Entry = vault::Entry::from(got[0].clone()).into();
    assert!(back.owner_code && back.totp.is_none());
    // The marker can never make a code.
    assert!(vulti_core::totp::Totp::owner_marker().code_at(59).is_err());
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

struct MemberKey(vulti_core::quick::SoftwareDeviceKey);

impl DeviceKeyProvider for MemberKey {
    fn ecdh(&self, p: Vec<u8>) -> Result<Vec<u8>> {
        use vulti_core::quick::DeviceKey;
        let peer = p256::PublicKey::from_sec1_bytes(&p).unwrap();
        Ok(self.0.ecdh(&peer).unwrap().to_vec())
    }
}

#[test]
fn notes_go_to_members_unless_the_package_would_be_too_big() {
    let p = Pair::new();
    let key = vulti_core::quick::SoftwareDeviceKey::generate(&mut OsRng);
    let public = key.public_key().unwrap().to_sec1_bytes().to_vec();
    let member = Arc::new(MemberKey(key));
    let login = |i: usize, notes: String| Entry {
        id: format!("{i:032x}"),
        host: format!("site{i}.com"),
        username: format!("user{i}"),
        password: format!("pw-{i}"),
        notes,
        quick: true,
        ..Entry::default()
    };
    let package = |logins: Vec<Entry>| SharePackage {
        vault: p.vault.to_bytes().unwrap(),
        roster: HashMap::new(),
        from: "Mac".into(),
        member: "m".into(),
        seq: 1,
        version: 1,
        note_keys: vec![],
        ask_first: vec![],
        logins,
    };
    let state = SharedState {
        all: true,
        codes: true,
        ids: vec![],
        members: vec![],
        created_at: 1,
        updated_at: 1,
        base: String::new(),
        kinds: vec![],
    };

    // The notes reach the member, and a change to them is a change for members.
    let noted = vec![
        login(1, "Recovery: the blue notebook".into()),
        login(2, String::new()),
    ];
    let sealed = seal_share_package(
        public.clone(),
        package(shared_logins(state.clone(), noted.clone())),
    )
    .unwrap();
    let got = open_share_package(member.clone(), public.clone(), sealed).unwrap();
    assert_eq!(got.logins[0].notes, "Recovery: the blue notebook");
    assert_eq!(got.logins[1].notes, "");
    assert_ne!(
        shared_digest(state.clone(), noted.clone()),
        shared_digest(
            state.clone(),
            vec![login(1, "changed".into()), login(2, String::new())]
        ),
    );
    // A login without notes keeps the digest it had before notes went.
    let mut old = Vec::new();
    for e in shared_logins(state.clone(), vec![login(2, String::new())]) {
        old.push(e.id.into_bytes());
        old.push(e.host.into_bytes());
        old.push(e.username.into_bytes());
        old.push(e.password.into_bytes());
        old.push(Vec::new());
        old.push(vec![0]);
    }
    assert_eq!(
        shared_digest(state.clone(), vec![login(2, String::new())]),
        vulti_core::share::digest(&old)
    );

    // Too big with its notes: the logins still go, without them.
    let big: Vec<Entry> = (0..400).map(|i| login(i, "n".repeat(1000))).collect();
    let sealed = seal_share_package(public.clone(), package(shared_logins(state, big))).unwrap();
    let got = open_share_package(member, public, sealed).unwrap();
    assert_eq!(got.logins.len(), 400);
    assert!(got.logins.iter().all(|l| l.notes.is_empty()));
}

/// A secure note shared one by one (SPEC.md 6.11): it goes to the member as
/// its title and text, never by the Logins switch; the member's Get finds
/// it by title with its id; changing it is a change for members.
#[test]
fn a_note_shared_one_by_one_reaches_the_member_and_get_finds_it() {
    let p = Pair::new();
    let key = vulti_core::quick::SoftwareDeviceKey::generate(&mut OsRng);
    let public = key.public_key().unwrap().to_sec1_bytes().to_vec();
    let member = Arc::new(MemberKey(key));
    let note = Entry {
        id: "0123456789abcdef0123456789abcdef".into(),
        notes: "Gate code 4512 (example)".into(),
        item: Some(Item {
            kind: "note".into(),
            title: "Holiday house".into(),
            fields: HashMap::new(),
            folder: "Home".into(),
        }),
        ..Entry::default()
    };
    let card = Entry {
        id: "card".into(),
        item: Some(Item {
            kind: "card".into(),
            title: "Visa".into(),
            fields: HashMap::from([("number".to_owned(), "4111111111111111".to_owned())]),
            folder: String::new(),
        }),
        ..Entry::default()
    };
    let state = |all: bool, ids: Vec<String>| SharedState {
        all,
        codes: false,
        ids,
        members: vec![],
        created_at: 1,
        updated_at: 1,
        base: String::new(),
        kinds: vec![],
    };
    let entries = vec![note.clone(), card.clone()];
    assert!(
        shared_logins(state(true, vec![]), entries.clone()).is_empty(),
        "never by Share all"
    );
    assert_eq!(
        shared_logins(state(false, vec!["card".into()]), entries.clone()).len(),
        1,
        "a card goes when it is marked"
    );
    let ids = vec![note.id.clone()];
    let shared = shared_logins(state(false, ids.clone()), entries.clone());
    assert_eq!(shared.len(), 1);
    assert_eq!(
        shared[0].item.as_ref().unwrap().folder,
        "",
        "the folder stays with the owner"
    );

    let sealed = seal_share_package(
        public.clone(),
        SharePackage {
            vault: p.vault.to_bytes().unwrap(),
            roster: HashMap::new(),
            from: "Mac".into(),
            member: "m".into(),
            seq: 1,
            version: 1,
            note_keys: vec![],
            ask_first: vec![],
            logins: shared,
        },
    )
    .unwrap();
    let got = open_share_package(member, public, sealed).unwrap();
    assert_eq!(got.logins.len(), 1);
    let it = got.logins[0].item.as_ref().unwrap();
    assert_eq!(
        (it.kind.as_str(), it.title.as_str()),
        ("note", "Holiday house")
    );
    assert_eq!(got.logins[0].notes, "Gate code 4512 (example)");

    let found = quick_find_in_entries(got.logins.clone(), "holiday".into()).unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].site, "Holiday house");
    assert_eq!(
        found[0].id, note.id,
        "a locked Edit names the note by its id"
    );
    assert_eq!(found[0].notes, "Gate code 4512 (example)");

    let changed = Entry {
        notes: "Gate code 9000".into(),
        ..note.clone()
    };
    assert_ne!(
        shared_digest(state(false, ids.clone()), entries.clone()),
        shared_digest(state(false, ids.clone()), vec![changed, card.clone()])
    );
    assert_ne!(
        shared_digest(state(false, ids), entries.clone()),
        shared_digest(state(false, vec![]), entries),
        "sharing a note is a change for members"
    );
}

/// A member's Edit of a shared note: taken in only while that note is
/// shared, it waits for review, and Update sets the title and text it names.
#[test]
fn a_members_note_edit_waits_for_review_and_update_sets_it() {
    let p = Pair::new();
    let note = Entry {
        id: "0123456789abcdef0123456789abcdef".into(),
        notes: "Old text".into(),
        created_at: 10,
        updated_at: 10,
        item: Some(Item {
            kind: "note".into(),
            title: "Holiday house".into(),
            fields: HashMap::new(),
            folder: "Home".into(),
        }),
        ..Entry::default()
    };
    p.a.add(p.unlocked.seal_entry(&p.vault, note.clone()).unwrap());
    let entries = p.unlocked.reconcile(&p.vault, &p.a, 20).unwrap().entries;

    // What the member's device seals with the shared vault.
    let edit = Entry {
        id: "fresh".into(),
        notes: "New text".into(),
        edit_of: Some(note.id.clone()),
        changes: vec!["title".into(), "notes".into()],
        created_at: 30,
        updated_at: 30,
        item: Some(Item {
            kind: "note".into(),
            title: "Beach house".into(),
            fields: HashMap::new(),
            folder: String::new(),
        }),
        ..Entry::default()
    };
    let sealed = p.vault.seal_entry(edit).unwrap();
    let shared = |ids: Vec<String>| SharedState {
        all: true,
        codes: false,
        ids,
        members: vec![],
        created_at: 1,
        updated_at: 1,
        base: String::new(),
        kinds: vec![],
    };
    assert!(
        !p.unlocked
            .member_save_allowed(sealed.clone(), entries.clone(), shared(vec![])),
        "not shared: Share all logins does not cover notes"
    );
    assert!(p
        .unlocked
        .member_save_allowed(sealed.clone(), entries, shared(vec![note.id.clone()])));

    p.a.add(sealed);
    let got = p.unlocked.reconcile(&p.vault, &p.a, 40).unwrap();
    assert_eq!(got.pending.len(), 1, "{:?}", got.pending);
    let pending = &got.pending[0];
    assert_eq!(pending.matches, std::slice::from_ref(&note.id));
    assert_eq!(pending.item.as_ref().unwrap().title, "Beach house");
    assert_eq!(pending.changes, ["notes", "title"]);
    assert_eq!(
        got.entries[0].notes, "Old text",
        "nothing changes before review"
    );

    p.unlocked
        .resolve(
            &p.vault,
            &p.a,
            pending.record.clone(),
            SaveResolution::Update {
                entry_id: note.id.clone(),
            },
            50,
        )
        .unwrap();
    let got = p.unlocked.reconcile(&p.vault, &p.a, 50).unwrap();
    assert!(got.pending.is_empty());
    let it = got.entries[0].item.as_ref().unwrap();
    assert_eq!(
        (it.title.as_str(), it.folder.as_str()),
        ("Beach house", "Home")
    );
    assert_eq!(got.entries[0].notes, "New text");
    assert_eq!(got.entries[0].id, note.id);
}

// ------------------------------------------------- sharing anything (6.11)

fn item_entry(id: &str, kind: &str, title: &str, fields: &[(&str, &str)]) -> Entry {
    Entry {
        id: id.into(),
        notes: format!("{id} notes"),
        created_at: 5,
        updated_at: 6,
        item: Some(Item {
            kind: kind.into(),
            title: title.into(),
            fields: fields
                .iter()
                .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
                .collect(),
            folder: "Home".into(),
        }),
        ..Entry::default()
    }
}

fn file_entry(id: &str, label: &str, blob: char) -> Entry {
    Entry {
        id: id.into(),
        notes: "about the file".into(),
        file: Some(FileRef {
            label: label.into(),
            name: format!("{label}.pdf"),
            mime: "application/pdf".into(),
            size: 1234,
            blob: blob.to_string().repeat(64),
            key: "ab".repeat(32),
            folder: "Taxes/2025".into(),
        }),
        ..Entry::default()
    }
}

fn login_entry(id: &str, host: &str) -> Entry {
    Entry {
        id: id.into(),
        host: host.into(),
        username: "amy".into(),
        password: "pw".into(),
        quick: true,
        ..Entry::default()
    }
}

/// One of everything: a login, a passkey-only login, a note, a card with a
/// photo, an ID, a Wi-Fi network, an SSH key, an item of an unknown kind,
/// a file, the card's photo (a file), a deleted file and a retired card.
fn everything() -> Vec<Entry> {
    let mut card = item_entry(
        "card",
        "card",
        "",
        &[
            ("issuer", "ANZ"),
            ("network", "Visa"),
            ("cardholder", "A Person"),
            ("number", "4111111111111111"),
            ("expiry", "12/30"),
            ("cvv", "737"),
            ("pin", "9876"),
        ],
    );
    card.item = Some(item_with_photos(
        card.item.clone().unwrap(),
        vec!["photo".into()],
    ));
    // The CVV as the vault keeps it on a device: a fixed code piece.
    card.totp = Some(Totp {
        secret: "PIECE737".into(),
        issuer: String::new(),
        account: String::new(),
        digits: 3,
        period: 30,
        algorithm: TotpAlgorithm::Sha1,
        piece: 2,
        alone: false,
        fixed: true,
    });
    vec![
        login_entry("login", "bank.com"),
        Entry {
            password: String::new(),
            ..login_entry("passkey", "key.com")
        },
        item_entry("note", "note", "Holiday house", &[]),
        card,
        item_entry(
            "id",
            "identity",
            "Passport",
            &[("document", "Passport"), ("number", "X123")],
        ),
        item_entry(
            "wifi",
            "wifi",
            "Home",
            &[("ssid", "Farm"), ("password", "hunter2")],
        ),
        item_entry(
            "ssh",
            "ssh",
            "Laptop",
            &[
                ("private_key", "-----BEGIN PRIVATE-----"),
                ("public_key", "ssh-ed25519 AAAA me@laptop"),
                ("passphrase", "secret words"),
            ],
        ),
        item_entry("odd", "passport-v9", "Odd", &[("x", "y")]),
        file_entry("file", "Tax return", 'a'),
        file_entry("photo", "Card photo", 'b'),
        Entry {
            deleted: true,
            ..file_entry("gone", "Gone", 'c')
        },
        Entry {
            retired_at: 9,
            ..item_entry("oldcard", "card", "Old", &[("number", "4000000000000002")])
        },
        Entry {
            retired_at: 9,
            ..login_entry("oldlogin", "old.example")
        },
    ]
}

fn sharing(all: bool, ids: &[&str], kinds: &[&str]) -> SharedState {
    SharedState {
        all,
        codes: true,
        ids: ids.iter().map(|s| (*s).to_owned()).collect(),
        members: vec![],
        created_at: 1,
        updated_at: 1,
        base: String::new(),
        kinds: kinds.iter().map(|s| (*s).to_owned()).collect(),
    }
}

fn ids_of(entries: &[Entry]) -> Vec<&str> {
    entries.iter().map(|e| e.id.as_str()).collect()
}

#[test]
fn share_kinds_are_the_panes_rows_and_every_entry_has_one_or_none() {
    let rows: Vec<(String, String, String)> = share_kinds()
        .into_iter()
        .map(|k| (k.kind, k.name, k.plural))
        .collect();
    let want = [
        ("login", "Login", "Logins"),
        ("note", "Secure note", "Notes"),
        ("card", "Card", "Cards"),
        ("identity", "ID", "IDs"),
        ("wifi", "Wi-Fi", "Wi-Fi"),
        ("secret", "Secret key", "Secret keys"),
        ("ssh", "SSH key", "SSH keys"),
        ("file", "File", "Files"),
    ];
    assert_eq!(rows.len(), want.len());
    for (got, want) in rows.iter().zip(want) {
        assert_eq!((got.0.as_str(), got.1.as_str(), got.2.as_str()), want);
    }

    let mut kinds: Vec<(String, String)> = shareable_kinds(everything()).into_iter().collect();
    kinds.sort();
    let kinds: Vec<(&str, &str)> = kinds
        .iter()
        .map(|(id, k)| (id.as_str(), k.as_str()))
        .collect();
    // Not the passkey-only login, the unknown kind, the card's photo, the
    // deleted file or the retired card.
    assert_eq!(
        kinds,
        [
            ("card", "card"),
            ("file", "file"),
            ("id", "identity"),
            ("login", "login"),
            ("note", "note"),
            ("ssh", "ssh"),
            ("wifi", "wifi"),
        ]
    );
}

#[test]
fn each_kind_is_shared_by_id_and_by_its_switch() {
    let all = everything();
    assert!(shared_logins(sharing(false, &[], &[]), all.clone()).is_empty());
    for (id, kind) in [
        ("note", "note"),
        ("card", "card"),
        ("id", "identity"),
        ("wifi", "wifi"),
        ("ssh", "ssh"),
        ("file", "file"),
    ] {
        let by_id = shared_logins(sharing(false, &[id], &[]), all.clone());
        assert_eq!(ids_of(&by_id), [id], "{kind} by id");
        let by_kind = shared_logins(sharing(false, &[], &[kind]), all.clone());
        assert_eq!(by_kind, by_id, "{kind} by its switch");
        // The Logins switch covers logins only.
        assert_eq!(
            ids_of(&shared_logins(sharing(true, &[], &[]), all.clone())),
            ["login"]
        );
    }
    // What can never be shared is not, however it is named.
    let never = ["passkey", "odd", "photo", "gone", "oldcard", "oldlogin"];
    assert!(shared_logins(sharing(false, &never, &[]), all.clone()).is_empty());
    assert!(
        shared_logins(sharing(true, &[], &EVERY_KIND), all.clone())
            .iter()
            .all(|e| e.id != "oldlogin" && e.id != "oldcard"),
        "a retired login or card is not shared"
    );
    // Everything on: one of each, sorted by id; an unknown kind is ignored.
    let kinds = [
        "note", "card", "identity", "wifi", "ssh", "file", "hologram",
    ];
    assert_eq!(
        ids_of(&shared_logins(sharing(true, &[], &kinds), all)),
        ["card", "file", "id", "login", "note", "ssh", "wifi"]
    );
}

#[test]
fn a_member_gets_only_what_a_locked_get_shows_of_an_item() {
    let shared = shared_logins(
        sharing(
            true,
            &[],
            &["note", "card", "identity", "wifi", "ssh", "file"],
        ),
        everything(),
    );
    let of = |id: &str| shared.iter().find(|e| e.id == id).unwrap().clone();
    let fields = |id: &str| {
        let mut f: Vec<(String, String)> = of(id).item.unwrap().fields.into_iter().collect();
        f.sort();
        f
    };
    let pair = |k: &str, v: &str| (k.to_owned(), v.to_owned());

    // A card: holder, number and expiry, under the name its row has. No
    // CVV, no PIN, no CVV piece, no photos, no notes, no folder.
    let card = of("card");
    assert_eq!(
        fields("card"),
        [
            pair("cardholder", "A Person"),
            pair("expiry", "12/30"),
            pair("number", "4111111111111111"),
        ]
    );
    let item = card.item.clone().unwrap();
    assert_eq!(item.title, "ANZ Visa •• 1111");
    assert_eq!(item.folder, "");
    assert!(card.totp.is_none() && card.notes.is_empty() && !card.owner_code);
    let text = format!("{shared:?}");
    for secret in [
        "737",
        "9876",
        "photo",
        "PRIVATE",
        "secret words",
        "cvv",
        "\"pin\"",
        "private_key",
        "passphrase",
        "ANZ\"",
    ] {
        assert!(!text.contains(secret), "{secret}");
    }

    // An SSH key is its public key only.
    assert_eq!(
        fields("ssh"),
        [pair("public_key", "ssh-ed25519 AAAA me@laptop")]
    );
    assert_eq!(
        fields("wifi"),
        [pair("password", "hunter2"), pair("ssid", "Farm")]
    );
    assert_eq!(
        fields("id"),
        [pair("document", "Passport"), pair("number", "X123")]
    );
    for id in ["card", "id", "wifi", "ssh"] {
        let e = of(id);
        assert!(e.notes.is_empty(), "{id}: an item's notes stay");
        assert_eq!(e.item.unwrap().folder, "");
        assert!(e.file.is_none() && e.host.is_empty() && e.password.is_empty());
    }
    // A note: title and text, as before.
    let note = of("note");
    assert_eq!(note.notes, "note notes");
    assert!(note.item.unwrap().fields.is_empty());

    // A file: its whole reference with the key, and nothing else.
    let file = of("file");
    assert_eq!(
        file,
        Entry {
            id: "file".into(),
            file: Some(FileRef {
                folder: String::new(),
                ..file_entry("file", "Tax return", 'a').file.unwrap()
            }),
            ..Entry::default()
        }
    );
    assert_eq!(file.file.unwrap().key, "ab".repeat(32));
}

#[test]
fn shared_blobs_are_the_shared_files_and_never_a_photo() {
    let mut all = everything();
    // A second file with the same blob, and one more.
    all.push(file_entry("file2", "Copy", 'a'));
    all.push(file_entry("file3", "Deed", '0'));
    assert!(shared_blobs(sharing(true, &[], &["card"]), all.clone()).is_empty());
    assert_eq!(
        shared_blobs(sharing(false, &["file", "photo", "gone"], &[]), all.clone()),
        ["a".repeat(64)]
    );
    // By the switch: every file but the card's photo and the deleted one,
    // sorted, each blob once.
    assert_eq!(
        shared_blobs(sharing(false, &[], &["file"]), all.clone()),
        ["0".repeat(64), "a".repeat(64)]
    );
    // The photo stays even when its card is shared.
    let shared = shared_logins(sharing(false, &["card", "photo"], &["file"]), all);
    assert!(shared.iter().all(|e| e.id != "photo"));
    assert!(!format!("{shared:?}").contains(&"b".repeat(64)));
}

#[test]
fn the_digest_is_unchanged_for_logins_and_notes_and_counts_items_and_files() {
    let all = everything();
    let state = sharing(true, &["note"], &[]);
    // As it was computed before the other kinds could be shared.
    let mut old = Vec::new();
    for e in shared_logins(state.clone(), all.clone()) {
        old.push(e.id.clone().into_bytes());
        match e.item {
            Some(it) => {
                old.push(b"note".to_vec());
                old.push(it.title.into_bytes());
                old.push(e.notes.into_bytes());
            }
            None => {
                old.push(e.host.into_bytes());
                old.push(e.username.into_bytes());
                old.push(e.password.into_bytes());
                old.push(Vec::new());
                old.push(vec![0]);
            }
        }
    }
    let before = shared_digest(state.clone(), all.clone());
    assert_eq!(before, vulti_core::share::digest(&old));
    assert_eq!(
        before, "e7f832f30b5442cce71b96848e0f8d3437b90908b8387b562114e43a6fdb305d",
        "the value the version before gave for this login and note"
    );
    // A kind switched on with nothing of it changes nothing.
    let none_yet: Vec<Entry> = all
        .iter()
        .filter(|e| e.id == "login" || e.id == "note")
        .cloned()
        .collect();
    assert_eq!(
        shared_digest(state.clone(), none_yet.clone()),
        shared_digest(sharing(true, &["note"], &["card", "file"]), none_yet)
    );

    // Each item or file shared is a change, and so is a change to one.
    let mut seen = vec![before];
    for id in ["card", "id", "wifi", "ssh", "file"] {
        let d = shared_digest(sharing(true, &["note", id], &[]), all.clone());
        assert!(!seen.contains(&d), "{id}");
        seen.push(d);
    }
    let with_card = sharing(true, &["note", "card"], &[]);
    let mut changed = all.clone();
    let card = changed.iter_mut().find(|e| e.id == "card").unwrap();
    let it = card.item.as_mut().unwrap();
    it.fields.insert("expiry".into(), "01/33".into());
    assert_ne!(
        shared_digest(with_card.clone(), all.clone()),
        shared_digest(with_card.clone(), changed.clone())
    );
    // What a member is not given is no change for members.
    let mut same = all.clone();
    let card = same.iter_mut().find(|e| e.id == "card").unwrap();
    card.item
        .as_mut()
        .unwrap()
        .fields
        .insert("cvv".into(), "999".into());
    card.notes = "other notes".into();
    assert_eq!(
        shared_digest(with_card.clone(), all.clone()),
        shared_digest(with_card, same)
    );
    let with_file = sharing(true, &["file"], &[]);
    let mut relabelled = all.clone();
    let f = relabelled.iter_mut().find(|e| e.id == "file").unwrap();
    f.file.as_mut().unwrap().label = "Tax 2025".into();
    assert_ne!(
        shared_digest(with_file.clone(), all.clone()),
        shared_digest(with_file, relabelled)
    );
}

#[test]
fn kinds_merge_between_two_devices_the_later_change_winning() {
    let p = Pair::new();
    // An old record reads as no kinds.
    p.change(&p.a, 100, |s| s.ids.push("login-1".into()));
    p.sync(100);
    assert!(p.settled(101).kinds.is_empty());

    // Each device switches a different kind on: both survive, with the id.
    p.change(&p.a, 200, |s| s.kinds.push("card".into()));
    p.change(&p.b, 210, |s| s.kinds.push("file".into()));
    p.sync(211);
    let s = p.settled(212);
    assert_eq!(s.kinds, ["card", "file"]);
    assert_eq!(s.ids, ["login-1"]);

    // A turns cards off, B (later, not knowing) changes something else:
    // cards stay off. Then B turns files off and A, later, on again: on.
    p.change(&p.a, 300, |s| s.kinds.retain(|k| k != "card"));
    p.change(&p.b, 310, |s| s.ids.push("login-2".into()));
    p.sync(311);
    assert_eq!(p.settled(312).kinds, ["file"]);
    p.change(&p.b, 400, |s| s.kinds.clear());
    p.sync(401);
    assert!(p.settled(402).kinds.is_empty());
    p.change(&p.a, 500, |s| s.kinds.push("file".into()));
    p.change(&p.b, 490, |s| s.ids.clear());
    p.sync(501);
    assert_eq!(p.settled(502).kinds, ["file"]);

    // Opposite changes in the same second: not shared, on both.
    p.change(&p.a, 600, |s| s.kinds.retain(|k| k != "file"));
    p.sync(601);
    p.change(&p.a, 700, |s| s.kinds.push("wifi".into()));
    p.sync(701);
    let at = p.read(&p.a, 702).updated_at + 10;
    p.change(&p.a, at, |s| s.kinds.retain(|k| k != "wifi"));
    p.change(&p.b, at, |s| s.kinds.push("ssh".into()));
    p.sync(at + 1);
    assert_eq!(p.settled(at + 2).kinds, ["ssh"]);
    p.change(&p.a, at + 10, |s| s.kinds.push("note".into()));
    p.sync(at + 11);
    p.change(&p.a, at + 20, |s| s.kinds.retain(|k| k != "note"));
    p.change(&p.b, at + 20, |s| {
        // B's own view: on (it changes nothing), while A turns it off.
        s.kinds.retain(|k| k != "ssh");
    });
    p.sync(at + 21);
    assert!(p.settled(at + 22).kinds.is_empty());

    // A kind this version does not know is kept and shares nothing.
    p.change(&p.a, at + 30, |s| s.kinds.push("hologram".into()));
    p.sync(at + 31);
    let s = p.settled(at + 32);
    assert_eq!(s.kinds, ["hologram"]);
    assert!(shared_logins(s, everything()).is_empty());
}

#[test]
fn a_tie_between_a_kind_on_and_off_goes_to_not_shared() {
    let on = SharedNote {
        kinds: BTreeMap::from([("card".to_owned(), Mark { on: true, at: 50 })]),
        ..SharedNote::default()
    };
    let off = SharedNote {
        kinds: BTreeMap::from([("card".to_owned(), Mark { on: false, at: 50 })]),
        ..SharedNote::default()
    };
    assert!(on.clone().join(&off).shared_kinds().is_empty());
    assert!(off.clone().join(&on).shared_kinds().is_empty());
    let later = SharedNote {
        kinds: BTreeMap::from([("card".to_owned(), Mark { on: true, at: 51 })]),
        ..SharedNote::default()
    };
    assert_eq!(off.clone().join(&later).shared_kinds(), ["card"]);
    assert_eq!(later.join(&off).shared_kinds(), ["card"]);
    // A record from before kinds: none, and it is written as it was.
    let old = r#"{"all":true,"ids":["a"],"members":[]}"#;
    let read = SharedNote::read(old).unwrap();
    assert!(read.kinds.is_empty());
    assert!(!serde_json::to_string(&read).unwrap().contains("kinds"));
}

/// A member's device, and what an owner seals for it.
struct Member {
    key: Arc<MemberKey>,
    public: Vec<u8>,
    vault: Vec<u8>,
}

impl Member {
    fn new() -> Self {
        let key = vulti_core::quick::SoftwareDeviceKey::generate(&mut OsRng);
        Self {
            public: key.public_key().unwrap().to_sec1_bytes().to_vec(),
            key: Arc::new(MemberKey(key)),
            vault: Pair::new().vault.to_bytes().unwrap(),
        }
    }

    fn seal(&self, logins: Vec<Entry>) -> Vec<u8> {
        seal_share_package(
            self.public.clone(),
            SharePackage {
                vault: self.vault.clone(),
                roster: HashMap::new(),
                from: "Mac".into(),
                member: "m".into(),
                seq: 7,
                version: 1,
                note_keys: vec![],
                ask_first: vec![],
                logins,
            },
        )
        .unwrap()
    }

    fn open(&self, sealed: Vec<u8>) -> Vec<Entry> {
        open_share_package(self.key.clone(), self.public.clone(), sealed)
            .unwrap()
            .logins
    }
}

const EVERY_KIND: [&str; 6] = ["note", "card", "identity", "wifi", "ssh", "file"];

#[test]
fn a_package_carries_items_and_files_and_an_older_member_leaves_them_out() {
    let m = Member::new();
    let shared = shared_logins(sharing(true, &[], &EVERY_KIND), everything());
    let sealed = m.seal(shared.clone());
    let got = m.open(sealed.clone());
    assert_eq!(ids_of(&got), ids_of(&shared));
    for (sent, got) in shared.iter().zip(&got) {
        // As sent, but marked quick and dated by the package.
        assert_eq!(
            *got,
            Entry {
                quick: true,
                created_at: 7,
                updated_at: 7,
                ..sent.clone()
            },
            "{}",
            sent.id
        );
    }
    let file = got.iter().find(|e| e.id == "file").unwrap();
    assert_eq!(file.file.as_ref().unwrap().key, "ab".repeat(32));

    // What a member app from before this reads: the same bytes with the
    // login note it knew. An item or a file has no site, no password and no
    // title, so its store (a password) and its lists (a site, or a note's
    // title) leave it out.
    #[derive(serde::Deserialize)]
    struct OldLogin {
        id: String,
        host: String,
        password: String,
        #[serde(default)]
        title: Option<String>,
    }
    #[derive(serde::Deserialize)]
    struct OldPackage {
        v: u8,
        logins: Vec<OldLogin>,
    }
    let own = p256::PublicKey::from_sec1_bytes(&m.public).unwrap();
    let plain = vulti_core::share::open_with_device(&m.key.0, &own, &sealed).unwrap();
    let old: OldPackage = serde_json::from_slice(&plain).unwrap();
    assert_eq!(old.v, 1);
    assert_eq!(old.logins.len(), shared.len());
    let kept: Vec<&str> = old
        .logins
        .iter()
        .filter(|l| !l.password.is_empty() || !l.host.is_empty() || l.title.is_some())
        .map(|l| l.id.as_str())
        .collect();
    assert_eq!(kept, ["login", "note"]);
    // And the store an older member builds from them finds none of them.
    let as_old: Vec<Entry> = got
        .iter()
        .filter(|e| !kept.contains(&e.id.as_str()))
        .map(|e| Entry {
            id: e.id.clone(),
            quick: true,
            ..Entry::default()
        })
        .collect();
    assert_eq!(as_old.len(), 5);
    for q in ["card", "id", "wifi", "ssh", "tax return", "passport"] {
        assert!(quick_find_in_entries(as_old.clone(), q.into())
            .unwrap()
            .is_empty());
    }

    // A file whose blob id is not one is left out when opening.
    let mut bad = file_entry("bad", "Bad", 'a');
    bad.file.as_mut().unwrap().blob = "../../etc".into();
    assert!(m.open(m.seal(vec![bad])).is_empty());
}

#[test]
fn over_the_cap_notes_give_way_and_items_and_files_still_go() {
    let m = Member::new();
    let mut all = everything();
    for i in 0..400 {
        all.push(Entry {
            notes: "n".repeat(1000),
            ..login_entry(&format!("l{i:03}"), &format!("site{i}.com"))
        });
    }
    let got = m.open(m.seal(shared_logins(sharing(true, &[], &EVERY_KIND), all)));
    assert_eq!(got.len(), 407);
    assert!(got
        .iter()
        .all(|e| e.item.is_some() || e.file.is_some() || e.notes.is_empty()));
    assert!(got.iter().any(|e| e.id == "card"));
    assert!(got.iter().any(|e| e.id == "file"));
    assert!(got.iter().any(|e| e.id == "note"));
}

#[test]
fn a_members_get_finds_each_kind_and_a_file_with_its_key() {
    let m = Member::new();
    let got = m.open(m.seal(shared_logins(sharing(true, &[], &EVERY_KIND), everything())));
    let store = QuickStore::rebuild(m.key.clone(), got.clone(), 0).unwrap();
    // The store on disk and the entries just opened answer alike.
    let find = |q: &str| {
        let a = quick_find_in_entries(got.clone(), q.into()).unwrap();
        let b = store.find_with_files(m.key.clone(), q.into()).unwrap();
        assert_eq!(a, b, "{q}");
        a
    };

    let card = find("card");
    assert_eq!(card.len(), 1);
    assert_eq!(card[0].site, "ANZ Visa •• 1111");
    assert_eq!(
        card[0].card,
        Some(FoundCard {
            holder: "A Person".into(),
            number: "4111111111111111".into(),
            expiry: "12/30".into(),
        })
    );
    assert!(
        card[0].totp.is_none(),
        "no piece of the CVV reaches a member"
    );
    assert_eq!(card[0].id, "card");

    for (q, id, kind) in [
        ("passport", "id", "identity"),
        ("wifi", "wifi", "wifi"),
        ("laptop", "ssh", "ssh"),
        ("holiday house", "note", "note"),
    ] {
        let found = find(q);
        assert_eq!(found.len(), 1, "{q}");
        assert_eq!(found[0].item.as_ref().unwrap().kind, kind);
        assert_eq!(found[0].id, id, "every shared item carries its id");
        assert!(found[0].file_ref.is_none());
    }
    let ssh = find("ssh");
    let fields = &ssh[0].item.as_ref().unwrap().fields;
    assert_eq!(fields.len(), 1);
    assert!(fields.contains_key("public_key"));

    let file = find("tax return");
    assert_eq!(file.len(), 1);
    assert_eq!(file[0].site, "Tax return");
    assert_eq!(file[0].file.as_deref(), Some("Tax return.pdf"));
    assert_eq!(file[0].id, "file");
    let fr = file[0].file_ref.clone().unwrap();
    assert_eq!(
        fr,
        FileRef {
            folder: String::new(),
            ..file_entry("file", "Tax return", 'a').file.unwrap()
        }
    );

    // The member opens the blob it was sent with that reference.
    let sealed = seal_file(b"the file".to_vec()).unwrap();
    let mut real = file_entry("real", "Deed", 'a');
    let f = real.file.as_mut().unwrap();
    f.blob = sealed.blob_id.clone();
    f.key = sealed.key.clone();
    f.size = 8;
    let got = m.open(m.seal(shared_logins(sharing(false, &["real"], &[]), vec![real])));
    let found = quick_find_in_entries(got, "deed".into()).unwrap();
    assert_eq!(
        open_file(found[0].file_ref.clone().unwrap(), sealed.blob).unwrap(),
        b"the file"
    );
    // The login is found as ever, with no id.
    let login = find("bank");
    assert_eq!((login.len(), login[0].id.as_str()), (1, ""));
}

#[test]
fn an_owners_own_store_and_a_device_package_never_give_a_files_key() {
    let m = Member::new();
    let all = everything();
    let key = "ab".repeat(32);

    // The owner's own store, built from its unlocked entries (which carry
    // the key): the file by name only, and no ids but a note's.
    let store = QuickStore::rebuild(m.key.clone(), all.clone(), 0).unwrap();
    let stored = String::from_utf8(store.to_bytes().unwrap()).unwrap();
    for (found, how) in [
        (
            store
                .find_with_files(m.key.clone(), "tax return".into())
                .unwrap(),
            "store",
        ),
        (
            quick_find_in_entries(all.clone(), "tax return".into()).unwrap(),
            "entries",
        ),
    ] {
        assert_eq!(found.len(), 1, "{how}");
        assert_eq!(found[0].file.as_deref(), Some("Tax return.pdf"));
        assert!(found[0].file_ref.is_none(), "{how}");
        assert_eq!(found[0].id, "", "{how}");
    }
    assert!(!stored.contains(&key));
    let card = quick_find_in_entries(all.clone(), "card".into()).unwrap();
    assert_eq!(card[0].id, "", "an owner's card has no id in its store");

    // A device package: label and name only, so neither does a locked
    // device of the vault.
    let sealed = seal_device_package(
        m.public.clone(),
        DevicePackage {
            mark: "0".repeat(16),
            seq: 1,
            entries: all,
            recent: vec![],
        },
    )
    .unwrap();
    let opened = open_device_package(m.key.clone(), m.public.clone(), sealed).unwrap();
    assert!(!format!("{opened:?}").contains(&key));
    let found = quick_find_in_entries(opened.entries.clone(), "tax return".into()).unwrap();
    assert_eq!(found.len(), 1);
    assert!(found[0].file_ref.is_none());
    let store = QuickStore::rebuild(m.key.clone(), opened.entries, 0).unwrap();
    let found = store
        .find_with_files(m.key.clone(), "tax return".into())
        .unwrap();
    assert!(found[0].file_ref.is_none());
}

#[test]
fn a_members_note_edit_is_taken_in_when_notes_are_shared_whole() {
    let p = Pair::new();
    let note = item_entry("0123456789abcdef0123456789abcdef", "note", "House", &[]);
    let card = item_entry("fedcba9876543210fedcba9876543210", "card", "Visa", &[]);
    let edit = |of: &Entry| {
        p.vault
            .seal_entry(Entry {
                id: "fresh".into(),
                notes: "New text".into(),
                edit_of: Some(of.id.clone()),
                changes: vec!["notes".into()],
                created_at: 30,
                updated_at: 30,
                item: Some(Item {
                    kind: "note".into(),
                    title: "House".into(),
                    fields: HashMap::new(),
                    folder: String::new(),
                }),
                ..Entry::default()
            })
            .unwrap()
    };
    let entries = vec![note.clone(), card.clone()];
    let allowed = |of: &Entry, state: SharedState| {
        p.unlocked
            .member_save_allowed(edit(of), entries.clone(), state)
    };
    assert!(!allowed(&note, sharing(true, &[], &[])));
    assert!(!allowed(&note, sharing(true, &[], &["card", "file"])));
    assert!(allowed(&note, sharing(false, &[], &["note"])));
    assert!(allowed(&note, sharing(false, &[&note.id], &[])));
    // Never an edit of anything that is not a note, shared or not.
    assert!(!allowed(
        &card,
        sharing(true, &[&card.id], &["note", "card"])
    ));
}

#[test]
fn a_file_in_scans_is_never_shared_even_before_an_item_names_it() {
    // A photo is saved before its card or ID: for a moment no item names it.
    let mut photo = file_entry("early", "Card photo", 'e');
    photo.file.as_mut().unwrap().folder = "Scans".into();
    let mut nested = file_entry("deep", "ID photo", 'f');
    nested.file.as_mut().unwrap().folder = "Scans/Old".into();
    // Only a name that starts the same way: an ordinary folder.
    let mut near = file_entry("near", "Flatbed", 'a');
    near.file.as_mut().unwrap().folder = "Scans 2025".into();
    let all = vec![photo, nested, near];

    let kinds = shareable_kinds(all.clone());
    assert_eq!(kinds.keys().collect::<Vec<_>>(), ["near"]);
    let by_switch = sharing(false, &[], &["file"]);
    assert_eq!(
        ids_of(&shared_logins(by_switch.clone(), all.clone())),
        ["near"]
    );
    assert_eq!(shared_blobs(by_switch, all.clone()), ["a".repeat(64)]);
    // Not one by one either.
    let by_id = sharing(false, &["early", "deep"], &[]);
    assert!(shared_logins(by_id.clone(), all.clone()).is_empty());
    assert!(shared_blobs(by_id, all).is_empty());
}

#[test]
fn a_member_never_adds_a_file_or_an_item() {
    let p = Pair::new();
    let everything = sharing(
        true,
        &[],
        &["note", "card", "identity", "wifi", "ssh", "file"],
    );
    let allowed = |e: Entry| {
        p.unlocked
            .member_save_allowed(p.vault.seal_entry(e).unwrap(), vec![], everything.clone())
    };
    for kind in ["note", "card", "identity", "wifi", "ssh"] {
        let mut new = item_entry("fresh", kind, "Mine", &[]);
        new.created_at = 30;
        new.updated_at = 30;
        assert!(!allowed(new), "a new {kind}");
    }
    assert!(!allowed(file_entry("fresh", "Mine", 'c')));
    // A new login still goes to the owner for review.
    assert!(allowed(login_entry("fresh", "example.com")));
}

fn own_of(s: &SharedState, id: &str) -> (bool, bool, Vec<String>, Vec<String>) {
    let m = s.members.iter().find(|m| m.id == id).unwrap();
    (m.own, m.own_all, m.own_ids.clone(), m.own_kinds.clone())
}

#[test]
fn a_member_gets_the_default_until_it_has_its_own_choice() {
    let mut state = sharing(true, &["note"], &["card"]);
    state.members = vec![member("m1"), member("m2")];
    let all = everything();
    // The default, for both.
    let m1 = member_share(state.clone(), "m1".into());
    assert_eq!(
        (m1.all, &m1.ids, &m1.kinds),
        (true, &state.ids, &state.kinds)
    );
    assert_eq!(
        shared_digest(member_share(state.clone(), "m1".into()), all.clone()),
        shared_digest(state.clone(), all.clone())
    );

    // m1 gets its own: a copy of the default first, the same digest.
    let state = share_own_choice(state, "m1".into(), true);
    assert_eq!(
        own_of(&state, "m1"),
        (true, true, vec!["note".into()], vec!["card".into()])
    );
    assert_eq!(
        shared_digest(member_share(state.clone(), "m1".into()), all.clone()),
        shared_digest(state.clone(), all.clone())
    );

    // Then only the note: m1 gets that, m2 still the default.
    let mut mine = member_share(state.clone(), "m1".into());
    mine.all = false;
    mine.kinds.clear();
    let state = set_member_share(state, "m1".into(), mine);
    assert_eq!(
        ids_of(&shared_logins(
            member_share(state.clone(), "m1".into()),
            all.clone()
        )),
        ["note"]
    );
    let m2 = shared_logins(member_share(state.clone(), "m2".into()), all.clone());
    assert!(m2.len() > 1 && ids_of(&m2).contains(&"note"));
    assert_eq!(m2, shared_logins(state.clone(), all.clone()));
    assert_ne!(
        shared_digest(member_share(state.clone(), "m1".into()), all.clone()),
        shared_digest(state.clone(), all.clone())
    );
    // An unknown member, and m1 back on the default: the default.
    assert_eq!(member_share(state.clone(), "nobody".into()), state);
    let back = share_own_choice(state, "m1".into(), false);
    assert_eq!(member_share(back.clone(), "m1".into()).ids, back.ids);
}

#[test]
fn own_choices_are_kept_in_the_record_and_merge_between_two_devices() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| {
        s.all = true;
        s.members = vec![member("m1"), member("m2")];
    });
    p.sync(101);
    // A record whose members never had an own choice is written as before.
    let raw = p.read(&p.a, 102).base;
    assert!(!raw.contains("\"own\""));

    // A gives m1 only login-1; B, later, turns m2's on with cards.
    p.change(&p.a, 200, |s| {
        *s = set_member_share(s.clone(), "m1".into(), sharing(false, &["login-1"], &[]));
    });
    p.change(&p.b, 210, |s| {
        *s = share_own_choice(s.clone(), "m2".into(), true);
        let mut m = member_share(s.clone(), "m2".into());
        m.kinds.push("card".into());
        *s = set_member_share(s.clone(), "m2".into(), m);
    });
    p.sync(211);
    let s = p.settled(212);
    assert_eq!(
        own_of(&s, "m1"),
        (true, false, vec!["login-1".into()], vec![])
    );
    assert_eq!(own_of(&s, "m2"), (true, true, vec![], vec!["card".into()]));
    assert!(s.all, "the default is untouched");

    // Both change m1 at once: A adds login-2, B (later) turns it off.
    p.change(&p.a, 300, |s| {
        let mut m = member_share(s.clone(), "m1".into());
        m.ids.push("login-2".into());
        *s = set_member_share(s.clone(), "m1".into(), m);
    });
    p.change(&p.b, 310, |s| {
        *s = share_own_choice(s.clone(), "m1".into(), false)
    });
    p.sync(311);
    let s = p.settled(312);
    let (on, _, ids, _) = own_of(&s, "m1");
    assert!(!on, "the later switch wins");
    assert_eq!(
        ids,
        ["login-1", "login-2"],
        "and the earlier change to its choice is kept"
    );
    assert_eq!(member_share(s.clone(), "m1".into()).ids, s.ids);

    // A removed member's choice goes with it.
    p.change(&p.a, 400, |s| s.members.retain(|m| m.id != "m2"));
    p.sync(401);
    assert!(p.settled(402).members.iter().all(|m| m.id != "m2"));
}

#[test]
fn a_members_saves_join_its_own_choice_or_else_the_default() {
    let mut state = sharing(false, &["a"], &[]);
    state.members = vec![member("m1"), member("m2")];
    let state = set_member_share(state, "m1".into(), sharing(false, &["b"], &[]));
    let s = share_member_saves(state.clone(), "m1".into(), vec!["new".into()]);
    assert_eq!(own_of(&s, "m1").2, ["b", "new"]);
    assert_eq!(s.ids, ["a"], "not the default");
    let s = share_member_saves(state.clone(), "m2".into(), vec!["new".into()]);
    assert_eq!(s.ids, ["a", "new"]);
    let s = share_member_saves(state.clone(), String::new(), vec!["new".into(), "a".into()]);
    assert_eq!(s.ids, ["a", "new"]);
    let all = set_member_share(state.clone(), "m1".into(), sharing(true, &[], &[]));
    assert_eq!(
        share_member_saves(all.clone(), "m1".into(), vec!["new".into()]),
        all
    );
}

// ---- Ask first (SPEC.md 6.33) ----

fn bot(id: &str, ask: bool, open: &[&str]) -> SharedMember {
    SharedMember {
        agent: true,
        ask,
        open_ids: open.iter().map(|s| (*s).to_owned()).collect(),
        ..member(id)
    }
}

fn login_with(id: &str, host: &str, password: &str) -> Entry {
    Entry {
        password: password.into(),
        updated_at: 1_000,
        ..login_entry(id, host)
    }
}

#[test]
fn a_bot_on_ask_first_gets_its_logins_without_passwords_and_with_their_health() {
    let mut entries = vec![
        login_with("l1", "bank.com", "same-old-1"),
        login_with("l2", "mail.example", "same-old-1"),
        login_with("l3", "shop.example", "a"),
        login_with("l4", "cron.example", "k9#Lq!vZ2@wP7^rT"),
        login_with("l5", "fine.example", "Correct-Horse-Battery-Staple-42!"),
    ];
    entries.push(item_entry("n1", "note", "a note", &[]));
    let mut state = sharing(true, &[], &["note"]);
    state.members = vec![
        member("phone"),
        bot("old", false, &[]),
        bot("bot", true, &["l4"]),
    ];
    let now = 1_000 + 400 * 86_400;

    // A person's phone and a bot from before Ask first get everything, as before.
    for id in ["phone", "old"] {
        let got = member_logins(
            state.clone(),
            entries.clone(),
            id.into(),
            now,
            HashMap::new(),
        );
        assert!(got.ask_first.is_empty());
        assert_eq!(got.logins, shared_logins(state.clone(), entries.clone()));
    }

    let got = member_logins(
        state.clone(),
        entries.clone(),
        "bot".into(),
        now,
        HashMap::new(),
    );
    assert_eq!(
        ids_of(&got.logins),
        ["l4", "n1"],
        "Always available and the note stay whole"
    );
    assert_eq!(got.logins[0].password, "k9#Lq!vZ2@wP7^rT");
    let asked: Vec<&str> = got.ask_first.iter().map(|a| a.id.as_str()).collect();
    assert_eq!(asked, ["l1", "l2", "l3", "l5"]);
    let by = |id: &str| got.ask_first.iter().find(|a| a.id == id).unwrap().clone();
    assert_eq!(
        (by("l1").host.as_str(), by("l1").username.as_str()),
        ("bank.com", "amy")
    );
    let (h1, h2) = (by("l1").health.unwrap(), by("l2").health.unwrap());
    assert!(h1.why.contains(&"reused".to_owned()) && h1.why.contains(&"old".to_owned()));
    assert_eq!((h1.reused, h2.reused), (1, 1), "one other login has it");
    assert!(
        h1.group > 0 && h1.group == h2.group,
        "the two that share it are one group"
    );
    assert_eq!(h1.changed, 1_000);
    let h3 = by("l3").health.unwrap();
    assert!(h3.why.contains(&"weak".to_owned()) && !h3.weak.is_empty() && h3.group == 0);
    // Nothing in the package says the password.
    let sealed_text = serde_json::to_string(&got.ask_first).unwrap();
    for pw in ["same-old-1", "Correct-Horse"] {
        assert!(!sealed_text.contains(pw));
    }
}

#[test]
fn ask_first_and_always_available_merge_between_two_devices() {
    let p = Pair::new();
    p.change(&p.a, 100, |s| s.members.push(bot("b", true, &[])));
    p.sync(100);
    // A makes l1 always available; B, not knowing, makes l2 always available. Later A turns Ask first off.
    p.change(&p.a, 200, |s| s.members[0].open_ids = vec!["l1".into()]);
    p.change(&p.b, 200, |s| s.members[0].open_ids = vec!["l2".into()]);
    p.sync(201);
    let s = p.settled(202);
    assert!(s.members[0].agent && s.members[0].ask);
    assert_eq!(s.members[0].open_ids, ["l1", "l2"]);
    p.change(&p.a, 300, |s| s.members[0].ask = false);
    p.change(&p.b, 250, |s| s.members[0].name = "renamed".into());
    p.sync(301);
    let s = p.settled(302);
    assert!(
        !s.members[0].ask && s.members[0].agent,
        "the later switch wins; still a bot"
    );
}

#[test]
fn a_grant_opens_only_on_its_bot_and_a_package_is_never_a_grant() {
    let m = Member::new();
    let grant = LoginGrant {
        id: "ask-1".into(),
        member: "b".into(),
        until: 99,
        purpose: "use".into(),
        logins: vec![GrantLogin {
            id: "l1".into(),
            host: "bank.com".into(),
            username: "amy".into(),
            password: "pw".into(),
            notes: "n".into(),
            kind: String::new(),
            title: String::new(),
            key_type: String::new(),
            passphrase: String::new(),
            public: String::new(),
        }],
    };
    let sealed = seal_login_grant(m.public.clone(), grant.clone()).unwrap();
    assert_eq!(
        open_login_grant(m.key.clone(), m.public.clone(), sealed.clone()).unwrap(),
        grant
    );
    let other = Member::new();
    assert!(open_login_grant(other.key.clone(), other.public.clone(), sealed).is_err());
    let package = m.seal(vec![login_entry("l1", "bank.com")]);
    assert!(open_login_grant(m.key.clone(), m.public.clone(), package).is_err());
    let empty = LoginGrant {
        logins: vec![],
        ..grant.clone()
    };
    assert!(seal_login_grant(m.public.clone(), empty).is_err());
    let too_many = LoginGrant {
        logins: vec![grant.logins[0].clone(); 51],
        ..grant
    };
    assert!(seal_login_grant(m.public.clone(), too_many).is_err());
}

#[test]
fn a_package_carries_the_ask_first_list_and_an_older_reader_ignores_it() {
    let m = Member::new();
    let entries = vec![login_with("l1", "bank.com", "a")];
    let mut state = sharing(true, &[], &[]);
    state.members = vec![bot("m", true, &[])];
    let got = member_logins(state, entries, "m".into(), 2_000, HashMap::new());
    let sealed = seal_share_package(
        m.public.clone(),
        SharePackage {
            vault: m.vault.clone(),
            roster: HashMap::new(),
            from: "Mac".into(),
            member: "m".into(),
            seq: 7,
            version: 1,
            note_keys: vec![],
            ask_first: got.ask_first.clone(),
            logins: got.logins,
        },
    )
    .unwrap();
    let opened = open_share_package(m.key.clone(), m.public.clone(), sealed).unwrap();
    assert!(opened.logins.is_empty());
    assert_eq!(opened.ask_first, got.ask_first);
}

#[test]
fn a_shared_secret_key_reaches_a_bot_as_ask_first_and_never_a_person() {
    let key = item_entry(
        "k1",
        "secret",
        "OpenAI",
        &[
            ("type", "API key"),
            ("secret", "sk-live-123"),
            ("passphrase", "pp"),
        ],
    );
    let entries = vec![login_with("l1", "bank.com", "a"), key.clone()];
    let mut state = sharing(true, &[], &["secret"]);
    state.members = vec![
        member("phone"),
        bot("open", false, &[]),
        bot("bot", true, &[]),
    ];
    assert_eq!(
        shareable_kinds(entries.clone())
            .get("k1")
            .map(String::as_str),
        Some("secret")
    );
    assert!(share_kinds()
        .iter()
        .any(|k| k.kind == "secret" && k.plural == "Secret keys"));
    // Never whole in any package.
    assert!(!ids_of(&shared_logins(state.clone(), entries.clone())).contains(&"k1"));

    let phone = member_logins(
        state.clone(),
        entries.clone(),
        "phone".into(),
        2_000,
        HashMap::new(),
    );
    assert!(phone.ask_first.is_empty() && !ids_of(&phone.logins).contains(&"k1"));
    for id in ["open", "bot"] {
        let got = member_logins(
            state.clone(),
            entries.clone(),
            id.into(),
            2_000,
            HashMap::new(),
        );
        let k = got
            .ask_first
            .iter()
            .find(|a| a.id == "k1")
            .expect("the key is ask first");
        assert_eq!(
            (
                k.kind.as_str(),
                k.title.as_str(),
                k.key_type.as_str(),
                k.host.as_str()
            ),
            ("secret", "OpenAI", "API key", "")
        );
        assert!(!serde_json::to_string(&got.ask_first)
            .unwrap()
            .contains("sk-live"));
        assert!(!ids_of(&got.logins).contains(&"k1"));
    }

    assert!(shared_ids(state.clone(), entries.clone()).contains(&"k1".to_owned()));
    // Not shared: no ask; shared by id alone: there.
    let none = sharing(true, &[], &[]);
    let mut by_id = sharing(true, &["k1"], &[]);
    by_id.members = vec![bot("bot", true, &[])];
    let mut off = none.clone();
    off.members = vec![bot("bot", true, &[])];
    assert!(member_logins(
        off.clone(),
        entries.clone(),
        "bot".into(),
        2_000,
        HashMap::new()
    )
    .ask_first
    .iter()
    .all(|a| a.id != "k1"));
    assert!(member_logins(
        by_id.clone(),
        entries.clone(),
        "bot".into(),
        2_000,
        HashMap::new()
    )
    .ask_first
    .iter()
    .any(|a| a.id == "k1"));
    // Sharing a key changes the digest (so the bot gets a new package); its secret does not.
    assert_ne!(
        shared_digest(off.clone(), entries.clone()),
        shared_digest(by_id.clone(), entries.clone())
    );
    let mut changed = entries.clone();
    changed[1] = item_entry(
        "k1",
        "secret",
        "OpenAI",
        &[
            ("type", "API key"),
            ("secret", "sk-live-456"),
            ("passphrase", "pp"),
        ],
    );
    assert_eq!(
        shared_digest(by_id.clone(), entries.clone()),
        shared_digest(by_id, changed)
    );

    // A grant carries the key's fields.
    let g = grant_item(key).unwrap();
    assert_eq!(
        (
            g.kind.as_str(),
            g.title.as_str(),
            g.key_type.as_str(),
            g.password.as_str(),
            g.passphrase.as_str()
        ),
        ("secret", "OpenAI", "API key", "sk-live-123", "pp")
    );
    assert_eq!(
        grant_item(login_with("l1", "bank.com", "a"))
            .unwrap()
            .password,
        "a"
    );
    assert!(grant_item(item_entry("n1", "note", "x", &[])).is_none());
}

#[test]
fn a_grant_syncs_stays_ended_and_gives_the_vaults_values_of_now() {
    let grant = |id: &str, ids: &[&str], until: u64| MemberGrant {
        id: id.into(),
        ids: ids.iter().map(|s| (*s).to_owned()).collect(),
        keys: 0,
        purpose: "use".into(),
        at: 100,
        until,
        ended: false,
    };
    let p = Pair::new();
    p.change(&p.a, 100, |s| s.members.push(bot("b", true, &[])));
    p.sync(100);
    // Allowed on A while B, not knowing, allows another: both are kept.
    p.change(&p.a, 200, |s| {
        s.members[0].grants.push(grant("g1", &["l1"], 90_000))
    });
    p.change(&p.b, 200, |s| {
        s.members[0].grants.push(grant("g2", &["l2"], 300))
    });
    p.sync(201);
    assert_eq!(p.settled(202).members[0].grants.len(), 2);
    // Ended on B; A renames the member later, still holding it as running: it stays ended.
    p.change(&p.b, 210, |s| s.members[0].grants[0].ended = true);
    p.change(&p.a, 250, |s| s.members[0].name = "renamed".into());
    p.sync(251);
    let m = p.settled(252).members[0].clone();
    assert!(m.name == "renamed" && m.grants[0].id == "g1" && m.grants[0].ended);
    // One past its end goes with the next change.
    p.change(&p.a, 400, |s| s.members[0].name = "again".into());
    p.sync(401);
    let ids: Vec<String> = p.settled(402).members[0]
        .grants
        .iter()
        .map(|g| g.id.clone())
        .collect();
    assert_eq!(ids, ["g1"]);

    let key = item_entry("k1", "secret", "API", &[("secret", "sk-1")]);
    let entries = vec![
        login_with("l1", "bank.com", "new-pw"),
        login_with("l2", "open.example", "x"),
        login_with("l3", "other.example", "y"),
        key,
    ];
    let mut state = sharing(true, &[], &["secret"]);
    let mut b = bot("b", true, &["l2"]);
    b.grants = vec![grant("g", &["l1", "l2", "k1", "gone"], 90_000)];
    state.members = vec![b];
    let run = |s: &SharedState, now| running_grants(s.clone(), entries.clone(), "b".into(), now);
    let got = run(&state, 500);
    let ids: Vec<&str> = got[0].logins.iter().map(|l| l.id.as_str()).collect();
    assert_eq!(
        ids,
        ["l1", "k1"],
        "not one always available, nor one that is gone"
    );
    assert_eq!(got[0].logins[0].password, "new-pw");
    assert!(run(&state, 90_000).is_empty(), "past its end");
    let mut unshared = state.clone();
    unshared.all = false;
    unshared.kinds.clear();
    assert!(run(&unshared, 500).is_empty(), "no longer shared");
    state.members[0].grants[0].ended = true;
    assert!(run(&state, 500).is_empty(), "ended");
}

/// A member's released app names `acme.okta.com`'s login by `okta.com`: the
/// owner's unlock puts that Edit under the login, so it must be shared.
#[test]
fn a_members_edit_named_by_the_released_site_is_for_a_shared_login_only() {
    let p = Pair::new();
    let login = |id: &str, host: &str| Entry {
        id: id.into(),
        host: host.into(),
        username: "jo".into(),
        password: "old".into(),
        ..Entry::default()
    };
    let save = |edit_of: Option<String>| {
        let e = Entry {
            edit_of,
            password: "new".into(),
            changes: vec!["password".into()],
            ..login("fresh", "okta.com")
        };
        p.vault.seal_entry(e).unwrap()
    };
    let entries = vec![login("a", "acme.okta.com"), login("b", "bank.com")];
    let allowed = |edit_of: Option<&str>, ids: &[&str]| {
        let sealed = save(edit_of.map(str::to_owned));
        p.unlocked
            .member_save_allowed(sealed, entries.clone(), sharing(false, ids, &[]))
    };
    assert!(!allowed(Some("jo"), &["b"]));
    assert!(allowed(Some("jo"), &["a"]));
    // A new login for the domain itself changes none of them.
    assert!(allowed(None, &["b"]));
}

/// A login a released app stored as `bank.com..` is `bank.com`'s: a member's
/// save for that site changes it, so it must be shared.
#[test]
fn a_members_save_for_a_login_stored_with_dots_is_for_a_shared_login_only() {
    let p = Pair::new();
    let login = |host: &str, password: &str| Entry {
        id: "a".into(),
        host: host.into(),
        username: "jo".into(),
        password: password.into(),
        ..Entry::default()
    };
    for (stored, named) in [
        ("bank.com..", "bank.com"),
        ("bank.com", "bank.com.."),
        ("acme.okta.com..", "okta.com.."),
    ] {
        let save = Entry {
            edit_of: Some("jo".into()),
            changes: vec!["password".into()],
            ..login(named, "new")
        };
        let sealed = p.vault.seal_entry(save).unwrap();
        let allowed = |ids: &[&str]| {
            let entries = vec![login(stored, "old")];
            p.unlocked
                .member_save_allowed(sealed.clone(), entries, sharing(false, ids, &[]))
        };
        assert!(!allowed(&["b"]), "{named} for {stored}");
        assert!(allowed(&["a"]), "{named} for {stored}");
    }
}
