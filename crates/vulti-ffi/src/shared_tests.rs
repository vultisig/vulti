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
/// its title and text, never by "Share all logins"; the member's Get finds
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
    };
    let entries = vec![note.clone(), card.clone()];
    assert!(
        shared_logins(state(true, vec![]), entries.clone()).is_empty(),
        "never by Share all"
    );
    assert!(
        shared_logins(state(false, vec!["card".into()]), entries.clone()).is_empty(),
        "never a card"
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
