//! The FFI's device packages and `SessionPurpose::Sync`, as the apps call them.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;
use vulti_core::quick::{DeviceKey, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_ffi::*;

struct Key(SoftwareDeviceKey, AtomicU32);

impl Key {
    fn new() -> Arc<Self> {
        Arc::new(Self(
            SoftwareDeviceKey::generate(&mut OsRng),
            AtomicU32::new(0),
        ))
    }
    fn public(&self) -> Vec<u8> {
        use p256::elliptic_curve::sec1::ToSec1Point;
        self.0
            .public_key()
            .unwrap()
            .to_sec1_point(false)
            .as_bytes()
            .to_vec()
    }
    fn uses(&self) -> u32 {
        self.1.load(Ordering::SeqCst)
    }
}

impl DeviceKeyProvider for Key {
    fn ecdh(&self, peer_public_key: Vec<u8>) -> Result<Vec<u8>, VultiError> {
        self.1.fetch_add(1, Ordering::SeqCst);
        let peer = p256::PublicKey::from_sec1_bytes(&peer_public_key).unwrap();
        Ok(self.0.ecdh(&peer).unwrap().to_vec())
    }
}

struct Identity(p256::ecdsa::SigningKey, Vec<u8>);

impl IdentityKeyProvider for Identity {
    fn public_key(&self) -> Result<Vec<u8>, VultiError> {
        use p256::elliptic_curve::sec1::ToSec1Point;
        Ok(p256::PublicKey::from(self.0.verifying_key())
            .to_sec1_point(false)
            .as_bytes()
            .to_vec())
    }
    fn sign(&self, message: Vec<u8>) -> Result<Vec<u8>, VultiError> {
        use p256::ecdsa::signature::Signer;
        let sig: p256::ecdsa::Signature = self.0.sign(&message);
        Ok(sig.to_der().as_bytes().to_vec())
    }
    fn pq_seed(&self) -> Result<Vec<u8>, VultiError> {
        Ok(self.1.clone())
    }
}

fn identity() -> Arc<Identity> {
    Arc::new(Identity(
        <p256::ecdsa::SigningKey as p256::elliptic_curve::Generate>::generate_from_rng(&mut OsRng),
        new_pq_identity_seed(),
    ))
}

fn entry(id: &str, host: &str, user: &str, pw: &str) -> Entry {
    Entry {
        id: id.into(),
        host: host.into(),
        username: user.into(),
        password: pw.into(),
        quick: true,
        created_at: 100,
        updated_at: 200,
        ..Entry::default()
    }
}

fn entries() -> Vec<Entry> {
    let pk = Passkey {
        rp_id: "login.example.com".into(),
        credential_id: vec![7; 16],
        user_handle: b"jo-handle".to_vec(),
        user_name: "jo".into(),
        user_display_name: "Jo".into(),
        private_key: vec![0x42; 32],
        created_at: 10,
    };
    vec![
        Entry {
            notes: "pin 1234".into(),
            ..entry("a", "github.com", "jo", "pw1")
        },
        // A package carries the device's piece of a code, never the whole
        // code (SPEC.md 6.23): a code alone, with no password, still goes.
        Entry {
            totp: Some(Totp {
                piece: 1,
                ..totp_from_secret("JBSWY3DPEHPK3PXP".into(), "Bank".into(), "jo".into()).unwrap()
            }),
            ..entry("c", "bank.co.uk", "jo", "")
        },
        Entry {
            host: pk.rp_id.clone(),
            username: "jo".into(),
            passkey: Some(pk),
            ..entry("d", "", "", "")
        },
        Entry {
            quick: false,
            ..entry("e", "private.example", "jo", "not-quick")
        },
        Entry {
            deleted: true,
            ..entry("f", "gone.example", "jo", "deleted")
        },
        Entry {
            quick: false,
            file: Some(FileRef {
                label: "Tax return".into(),
                name: "tax-2025.pdf".into(),
                mime: "application/pdf".into(),
                size: 1234,
                blob: "ab".repeat(32),
                key: "secret-blob-key".into(),
                folder: String::new(),
            }),
            ..entry("h", "", "", "")
        },
    ]
}

#[test]
fn a_device_package_round_trips_what_the_quick_store_needs() {
    let key = Key::new();
    let package = DevicePackage {
        mark: "0123456789abcdef".into(),
        seq: 1_800_000_000,
        entries: entries(),
        recent: vec![],
    };
    let sealed = seal_device_package(key.public(), package.clone()).unwrap();
    let before = key.uses();
    let opened = open_device_package(key.clone(), key.public(), sealed).unwrap();
    assert_eq!(key.uses() - before, 1, "one key operation, so one approval");
    assert_eq!(opened.mark, package.mark);
    assert_eq!(opened.seq, package.seq);

    // Every field rebuild reads, and nothing else.
    assert_eq!(opened.entries.len(), 4);
    let gh = opened
        .entries
        .iter()
        .find(|e| e.host == "github.com")
        .unwrap();
    assert_eq!(
        (
            gh.username.as_str(),
            gh.password.as_str(),
            gh.notes.as_str()
        ),
        ("jo", "pw1", "pin 1234")
    );
    assert!(gh.quick && gh.id.is_empty() && gh.created_at == 0 && gh.updated_at == 0);
    let bank = opened
        .entries
        .iter()
        .find(|e| e.host == "bank.co.uk")
        .unwrap();
    assert_eq!(bank.totp, package.entries[1].totp);
    let pk = opened.entries.iter().find(|e| e.passkey.is_some()).unwrap();
    assert_eq!(pk.passkey, package.entries[2].passkey);
    let file = opened.entries.iter().find_map(|e| e.file.clone()).unwrap();
    assert_eq!(
        (file.label.as_str(), file.name.as_str()),
        ("Tax return", "tax-2025.pdf")
    );
    assert!(file.blob.is_empty() && file.key.is_empty() && file.mime.is_empty() && file.size == 0);
    assert!(!opened
        .entries
        .iter()
        .any(|e| e.password == "not-quick" || e.password == "deleted"));

    // The store built from the package answers as the sender's does.
    let a = QuickStore::rebuild(key.clone(), package.entries.clone(), 0).unwrap();
    let b = QuickStore::rebuild(key.clone(), opened.entries.clone(), 0).unwrap();
    assert_eq!(a.count(), b.count());
    for q in [
        "github",
        "github.com",
        "bank",
        "login.example.com",
        "tax return",
        "private.example",
    ] {
        assert_eq!(
            a.find_with_files(key.clone(), q.into()).unwrap(),
            b.find_with_files(key.clone(), q.into()).unwrap()
        );
    }
    let pks = b
        .passkeys(key.clone(), "login.example.com".into(), vec![])
        .unwrap();
    assert_eq!(
        pks,
        a.passkeys(key.clone(), "login.example.com".into(), vec![])
            .unwrap()
    );
    assert_eq!(pks.len(), 1);
}

#[test]
fn only_the_receiving_device_opens_it() {
    let (key, other) = (Key::new(), Key::new());
    let sealed = seal_device_package(
        key.public(),
        DevicePackage {
            mark: "m".into(),
            seq: 1,
            entries: entries(),
            recent: vec![],
        },
    )
    .unwrap();
    assert!(open_device_package(other.clone(), other.public(), sealed.clone()).is_err());
    assert!(open_device_package(key.clone(), other.public(), sealed.clone()).is_err());
    let mut bad = sealed.clone();
    *bad.last_mut().unwrap() ^= 1;
    assert!(open_device_package(key.clone(), key.public(), bad).is_err());
    assert!(seal_device_package(
        vec![1, 2, 3],
        DevicePackage {
            mark: "m".into(),
            seq: 1,
            entries: vec![],
            recent: vec![],
        }
    )
    .is_err());
}

#[test]
fn share_and_device_packages_do_not_open_as_each_other() {
    let key = Key::new();
    let share = SharePackage {
        vault: b"{}".to_vec(),
        roster: HashMap::new(),
        from: "Mac".into(),
        member: "m".into(),
        seq: 1,
        logins: vec![entry("a", "github.com", "jo", "pw")],
        version: 7,
        note_keys: vec![key.public()],
        ask_first: vec![],
    };
    let sealed_share = seal_share_package(key.public(), share).unwrap();
    assert!(matches!(
        open_device_package(key.clone(), key.public(), sealed_share),
        Err(VultiError::Other { .. })
    ));

    let sealed_device = seal_device_package(
        key.public(),
        DevicePackage {
            mark: "m".into(),
            seq: 1,
            entries: entries(),
            recent: vec![],
        },
    )
    .unwrap();
    assert!(matches!(
        open_share_package(key.clone(), key.public(), sealed_device),
        Err(VultiError::Other { .. })
    ));
}

fn b64_len(n: usize) -> usize {
    n.div_ceil(3) * 4
}

#[test]
fn a_package_that_would_not_fit_one_frame_is_refused() {
    let key = Key::new();
    let big = |n: usize| DevicePackage {
        mark: "0123456789abcdef".into(),
        seq: u64::MAX,
        entries: (0..n)
            .map(|i| {
                entry(
                    &i.to_string(),
                    &format!("site{i}.example"),
                    "someone@example.com",
                    &"p".repeat(64),
                )
            })
            .collect(),
        recent: vec![],
    };
    // Each entry is about 150 bytes of JSON: 3,000 fit, 4,000 do not.
    let sealed = seal_device_package(key.public(), big(3_000)).unwrap();
    assert!(seal_device_package(key.public(), big(4_000)).is_err());

    // The largest package allowed still fits a 1 MiB frame:
    // {"t":"s","c":"<b64 session.seal({"t":"device_package","package":"<b64>"})>"}.
    let largest_sealed = 512 * 1024 + 33 + 16;
    let inner = r#"{"t":"device_package","package":""}"#.len() + b64_len(largest_sealed);
    let frame = r#"{"t":"s","c":""}"#.len() + b64_len(inner + 16);
    assert!(frame < 1024 * 1024, "{frame}");
    assert!(sealed.len() <= largest_sealed);

    // Something too large to have been sealed is refused without using the key.
    let before = key.uses();
    assert!(open_device_package(key.clone(), key.public(), vec![0u8; largest_sealed + 1]).is_err());
    assert_eq!(key.uses(), before);
}

#[test]
fn sync_purpose_survives_the_offer_and_the_handshake() {
    let (host, guest) = (identity(), identity());
    let (host_pk, guest_pk) = (
        own_identity(host.clone()).unwrap(),
        own_identity(guest.clone()).unwrap(),
    );
    // P-256, then ML-DSA-65.
    assert_eq!(host_pk.len(), 65 + 1952);
    let init = SessionInitiator::new(SessionPurpose::Sync, host.clone()).unwrap();
    let qr = init.qr();
    let info = read_offer(qr.clone()).unwrap();
    assert_eq!(info.purpose, SessionPurpose::Sync);
    assert_eq!(info.identity, host.public_key().unwrap());
    assert_eq!(info.identity, host_pk[..65]);

    let responder = SessionResponder::new(qr, guest.clone(), Some(vec![host_pk.clone()])).unwrap();
    let done = init
        .finish(responder.response(), Some(vec![guest_pk]))
        .unwrap();
    let g = responder.complete(done.finish_message).unwrap();
    assert_eq!(done.session.purpose(), SessionPurpose::Sync);
    assert_eq!(g.purpose(), SessionPurpose::Sync);
    assert_eq!(g.peer_identity(), host_pk);
    let c = g.seal(b"hi".to_vec()).unwrap();
    assert_eq!(done.session.open(c).unwrap(), b"hi");

    // An unknown purpose byte in the offer fails to read, cleanly.
    let init = SessionInitiator::new(SessionPurpose::Sync, host).unwrap();
    let qr = init.qr();
    let body = qr.strip_prefix("VULTI1:").unwrap();
    let unknown = format!("VULTI1:{}07{}", &body[..2], &body[4..]);
    assert!(matches!(
        read_offer(unknown.clone()),
        Err(VultiError::Malformed { .. })
    ));
    assert!(SessionResponder::new(unknown, guest, None).is_err());
}

#[test]
fn a_device_package_carries_the_senders_recent() {
    let key = Key::new();
    let all = entries();
    // github.com's login and the file are in the sender's Recent; a file is never marked.
    let file_id = all.iter().find(|e| e.file.is_some()).unwrap().id.clone();
    let gh_id = all
        .iter()
        .find(|e| e.host == "github.com")
        .unwrap()
        .id
        .clone();
    let package = DevicePackage {
        mark: "0123456789abcdef".into(),
        seq: 1_800_000_000,
        entries: all,
        recent: vec![gh_id, file_id, "gone".into()],
    };
    let sealed = seal_device_package(key.public(), package.clone()).unwrap();
    let opened = open_device_package(key.clone(), key.public(), sealed).unwrap();
    assert_eq!(
        opened.recent.len(),
        1,
        "only the login: {:?}",
        opened.recent
    );
    let marked: Vec<&Entry> = opened.entries.iter().filter(|e| !e.id.is_empty()).collect();
    assert_eq!(marked.len(), 1);
    assert_eq!(
        (marked[0].host.as_str(), marked[0].id.clone()),
        ("github.com", opened.recent[0].clone())
    );

    // Rebuilt with them, the locked Get marks it as the sender's store does.
    let memo = QuickKeyMemo::new();
    let b = QuickStore::rebuild_ranked(
        key.clone(),
        memo,
        opened.entries.clone(),
        opened.recent.clone(),
        0,
    )
    .unwrap();
    let got = b.get(key.clone(), "github.com".into()).unwrap();
    assert!(got.iter().all(|c| c.recent), "{got:?}");

    // Without Recent, nothing is marked and no entry gets an id.
    let plain = DevicePackage {
        recent: vec![],
        ..package
    };
    let opened = open_device_package(
        key.clone(),
        key.public(),
        seal_device_package(key.public(), plain).unwrap(),
    )
    .unwrap();
    assert!(opened.recent.is_empty() && opened.entries.iter().all(|e| e.id.is_empty()));
}

#[test]
fn a_pin_holds_both_keys_and_a_p256_key_alone_is_refused() {
    let (host, guest) = (identity(), identity());
    let host_ec = host.public_key().unwrap();
    let init = SessionInitiator::new(SessionPurpose::Unlock, host.clone()).unwrap();
    // The 65-byte P-256 key alone is not a pin.
    assert!(SessionResponder::new(init.qr(), guest.clone(), Some(vec![host_ec.clone()])).is_err());
    let (host_pin, guest_pin) = (
        own_identity(host.clone()).unwrap(),
        own_identity(guest.clone()).unwrap(),
    );
    assert_eq!(host_pin.len(), 65 + 1952);
    let responder =
        SessionResponder::new(init.qr(), guest.clone(), Some(vec![host_pin.clone()])).unwrap();
    let done = init
        .finish(responder.response(), Some(vec![guest_pin.clone()]))
        .unwrap();
    let g = responder.complete(done.finish_message).unwrap();
    assert_eq!(g.peer_identity(), host_pin);
    assert_eq!(done.session.peer_identity(), guest_pin);
    assert_eq!(g.peer_identity()[..65], host_ec[..]);

    // Someone with the host's P-256 key but another ML-DSA key is refused
    // at the finish, where its ML-DSA signature arrives.
    let impostor = Arc::new(Identity(host.0.clone(), new_pq_identity_seed()));
    let init = SessionInitiator::new(SessionPurpose::Unlock, impostor).unwrap();
    let r = SessionResponder::new(init.qr(), guest.clone(), Some(vec![g.peer_identity()])).unwrap();
    let done = init.finish(r.response(), None).unwrap();
    assert!(r.complete(done.finish_message).is_err());

    // A malformed identity is refused.
    assert!(roster_fingerprint(HashMap::from([(1, vec![4u8; 70])]), host_ec).is_err());
}

#[test]
fn a_rebuild_of_part_of_the_sites_on_a_copy_leaves_the_memo_whole() {
    let key = Key::new();
    let all = vec![
        entry("a", "github.com", "sam", "pw1"),
        entry("b", "example.org", "sam", "pw2"),
    ];
    let memo = QuickKeyMemo::new();
    QuickStore::rebuild_ranked(key.clone(), memo.clone(), all.clone(), vec![], 0).unwrap();
    let full = memo.count();
    assert!(full >= 2, "{full}");

    // The decoy's store, from a copy: the memo still answers every site.
    let part = memo.copy();
    QuickStore::rebuild_ranked(key.clone(), part.clone(), all[..1].to_vec(), vec![], 0).unwrap();
    assert!(part.count() < full);
    assert_eq!(memo.count(), full);

    // So the next rebuild of them all needs no key operation.
    let before = key.uses();
    QuickStore::rebuild_ranked(key.clone(), memo.clone(), all, vec![], 0).unwrap();
    assert_eq!(key.uses(), before);
}
