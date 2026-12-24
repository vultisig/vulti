//! SSH keys through the bindings (docs/SPEC.md 6.31): a key two devices
//! sign with together, across a device replacement and the emergency key,
//! and the agent's frames.

use super::*;
use ed25519_dalek::{Signature, VerifyingKey};

/// Devices 1, 2 and 3 set up a vault; shares by id, as each device saved
/// its own.
fn setup() -> BTreeMap<u8, Arc<KeyShare>> {
    let context = b"setup".to_vec();
    let sessions: Vec<_> = MEMBERS
        .iter()
        .map(|&id| SetupSession::make(id, context.clone(), &MEMBERS).unwrap())
        .collect();
    let dealings: Vec<_> = sessions.iter().map(|s| s.dealing().unwrap()).collect();
    sessions
        .iter()
        .map(|me| {
            let for_me = sessions
                .iter()
                .map(|s| (s.me, s.share_for(me.me).unwrap()))
                .collect();
            let share = me.finalize(dealings.clone(), for_me).unwrap();
            (
                me.me,
                KeyShare::from_bytes(share.to_bytes().unwrap()).unwrap(),
            )
        })
        .collect()
}

/// A reshare's last step: `reshare_finalize`, `emergency_finalize`.
type Finalize =
    fn(u8, Vec<u8>, Vec<u8>, Vec<Vec<u8>>, HashMap<u8, Vec<u8>>) -> Result<Arc<KeyShare>>;

/// `participants` reshare to `members`, each member finishing with
/// `finalize`.
fn reshare(
    shares: &BTreeMap<u8, Arc<KeyShare>>,
    participants: &[u8],
    members: &[u8],
    finalize: Finalize,
) -> BTreeMap<u8, Arc<KeyShare>> {
    let sessions: Vec<_> = participants
        .iter()
        .map(|p| {
            (
                *p,
                ReshareSession::new(&shares[p], participants.to_vec()).unwrap(),
            )
        })
        .collect();
    let dealings: Vec<_> = sessions.iter().map(|(_, s)| s.dealing().unwrap()).collect();
    let old = shares[&participants[0]].public_shares().unwrap();
    members
        .iter()
        .map(|&me| {
            let for_me = sessions
                .iter()
                .map(|(p, s)| (*p, s.share_for(me).unwrap()))
                .collect();
            let s = finalize(
                me,
                old.clone(),
                participants.to_vec(),
                dealings.clone(),
                for_me,
            )
            .unwrap();
            (me, KeyShare::from_bytes(s.to_bytes().unwrap()).unwrap())
        })
        .collect()
}

/// A share as a device from before the signing root saved it.
fn without_root(share: &KeyShare) -> Arc<KeyShare> {
    let mut blob: serde_json::Value = serde_json::from_slice(&share.to_bytes().unwrap()).unwrap();
    assert!(blob["v3"].as_object_mut().unwrap().remove("sign").is_some());
    KeyShare::from_bytes(serde_json::to_vec(&blob).unwrap()).unwrap()
}

fn put(out: &mut Vec<u8>, s: &[u8]) {
    out.extend_from_slice(&(s.len() as u32).to_be_bytes());
    out.extend_from_slice(s);
}

/// The data of a sign-in as `git` with the key `blob`.
fn login(blob: &[u8]) -> Vec<u8> {
    let mut d = Vec::new();
    put(&mut d, &[3u8; 32]);
    d.push(50);
    put(&mut d, b"git");
    put(&mut d, b"ssh-connection");
    put(&mut d, b"publickey");
    d.push(1);
    put(&mut d, b"ssh-ed25519");
    put(&mut d, blob);
    d
}

/// A signature of `data` by `asker` and `other`, as the agent answers it.
fn sign(asker: &KeyShare, other: &KeyShare, key_id: &[u8], data: &[u8]) -> Result<Vec<u8>> {
    let session = asker.ssh_sign(key_id.to_vec())?;
    let answer = other.ssh_cosign(
        key_id.to_vec(),
        data.to_vec(),
        asker.device_id(),
        session.commitment(),
    )?;
    session.finish(data.to_vec(), other.device_id(), answer)
}

/// Whether `signature` (an SSH signature blob) is a plain Ed25519
/// signature of `data` under the key `blob`.
fn verifies(blob: &[u8], data: &[u8], signature: &[u8]) -> bool {
    let head = [&[0, 0, 0, 11][..], b"ssh-ed25519"].concat();
    let key: [u8; 32] = blob[head.len() + 4..].try_into().unwrap();
    assert_eq!(&signature[..head.len()], head);
    assert_eq!(&signature[head.len()..head.len() + 4], [0, 0, 0, 64]);
    let sig: [u8; 64] = signature[head.len() + 4..].try_into().unwrap();
    VerifyingKey::from_bytes(&key)
        .unwrap()
        .verify_strict(data, &Signature::from_bytes(&sig))
        .is_ok()
}

#[test]
fn a_new_vault_makes_ssh_keys_that_any_two_devices_sign_with() {
    let shares = setup();
    assert!(shares.values().all(|s| s.has_signing_root()));
    assert_eq!(shares[&1].signing_epoch(), Some(0));
    let key = shares[&1].ssh_new_key().unwrap();
    assert_eq!(key.key_id.len(), 16);
    // Every device derives the same key from its id; a second key differs.
    for s in shares.values() {
        assert_eq!(
            s.ssh_public_key(key.key_id.clone()).unwrap(),
            key.public_key
        );
    }
    assert_ne!(shares[&1].ssh_new_key().unwrap().public_key, key.public_key);
    let line = ssh_authorized_key(key.public_key.clone(), "work".into()).unwrap();
    assert!(line.starts_with("ssh-ed25519 ") && line.ends_with(" work"));
    assert_eq!(ssh_key_blob(line).unwrap(), key.public_key);
    assert!(ssh_fingerprint(key.public_key.clone()).starts_with("SHA256:"));

    let data = login(&key.public_key);
    assert_eq!(
        ssh_describe(data.clone(), key.public_key.clone()).unwrap(),
        SshRequest::Login {
            user: "git".into(),
            host_key: None
        }
    );
    for (a, b) in [(1, 2), (3, 1), (2, 3)] {
        let signature = sign(&shares[&a], &shares[&b], &key.key_id, &data).unwrap();
        assert!(verifies(&key.public_key, &data, &signature));
    }
}

struct HardwareKey(vulti_core::quick::SoftwareDeviceKey);

impl DeviceKeyProvider for HardwareKey {
    fn ecdh(&self, p: Vec<u8>) -> Result<Vec<u8>> {
        let peer = p256::PublicKey::from_sec1_bytes(&p).unwrap();
        Ok(self.0.ecdh(&peer).unwrap().to_vec())
    }
}

/// A device's hardware key, its public key, and its share of the root sealed to it.
type KeptShare = (Arc<HardwareKey>, Vec<u8>, Vec<u8>);

#[test]
fn locked_devices_sign_with_their_kept_shares() {
    let shares = setup();
    let key = shares[&1].ssh_new_key().unwrap();
    let data = login(&key.public_key);
    // Each device keeps its share of the root sealed to its own hardware key.
    let kept: BTreeMap<u8, KeptShare> = [1u8, 2]
        .into_iter()
        .map(|id| {
            let k = vulti_core::quick::SoftwareDeviceKey::generate(&mut OsRng);
            let public = k.public_key().unwrap().to_sec1_bytes().to_vec();
            let sealed = shares[&id].ssh_sealed_share(public.clone()).unwrap();
            (id, (Arc::new(HardwareKey(k)), public, sealed))
        })
        .collect();
    let open = |id: u8, with: u8| {
        let (key, _, _) = &kept[&with];
        let (_, public, sealed) = &kept[&id];
        // The key's own public half goes with its key.
        let own = if id == with {
            public.clone()
        } else {
            kept[&with].1.clone()
        };
        ssh_open_share(key.clone(), own, sealed.clone())
    };
    let (a, b) = (open(1, 1).unwrap(), open(2, 2).unwrap());
    assert_eq!((a.device_id(), b.device_id()), (1, 2));
    assert_eq!(a.epoch(), shares[&1].signing_epoch().unwrap());
    assert_eq!(a.public_key(key.key_id.clone()).unwrap(), key.public_key);

    let session = a.sign(key.key_id.clone()).unwrap();
    let answer = b
        .cosign(key.key_id.clone(), data.clone(), 1, session.commitment())
        .unwrap();
    let signature = session.finish(data.clone(), 2, answer).unwrap();
    assert!(verifies(&key.public_key, &data, &signature));
    // A kept share signs with a whole one too.
    let session = shares[&3].ssh_sign(key.key_id.clone()).unwrap();
    let answer = b
        .cosign(key.key_id.clone(), data.clone(), 3, session.commitment())
        .unwrap();
    assert!(session.finish(data.clone(), 2, answer).is_ok());
    // Still only what ssh asks.
    assert!(b
        .cosign(key.key_id.clone(), b"x".to_vec(), 1, vec![0; 64])
        .is_err());

    // Another device's key does not open it, and it is no share of the
    // vault key: nothing in it unlocks.
    assert!(open(1, 2).is_err());
    let (k, public, _) = &kept[&1];
    let package = seal_device_package(
        public.clone(),
        DevicePackage {
            mark: "0123456789abcdef".into(),
            seq: 1,
            entries: vec![],
            recent: vec![],
        },
    )
    .unwrap();
    assert!(ssh_open_share(k.clone(), public.clone(), package).is_err());
    assert!(open_device_package(k.clone(), public.clone(), kept[&1].2.clone()).is_err());
    // A vault with no root has nothing to keep.
    assert!(without_root(&shares[&1])
        .ssh_sealed_share(public.clone())
        .is_err());
}

#[test]
fn a_session_signs_once_and_only_what_ssh_asks() {
    let shares = setup();
    let key = shares[&1].ssh_new_key().unwrap();
    let data = login(&key.public_key);
    let session = shares[&1].ssh_sign(key.key_id.clone()).unwrap();
    let answer = shares[&2]
        .ssh_cosign(key.key_id.clone(), data.clone(), 1, session.commitment())
        .unwrap();
    assert!(session.finish(data.clone(), 2, answer.clone()).is_ok());
    assert!(session.finish(data.clone(), 2, answer).is_err());

    // Neither side signs bytes that are no SSH request, or a sign-in that
    // names another key.
    let session = shares[&1].ssh_sign(key.key_id.clone()).unwrap();
    for bad in [
        b"transfer everything".to_vec(),
        login(&shares[&1].ssh_new_key().unwrap().public_key),
    ] {
        assert!(shares[&2]
            .ssh_cosign(key.key_id.clone(), bad.clone(), 1, session.commitment())
            .is_err());
        assert!(ssh_describe(bad, key.public_key.clone()).is_err());
    }
}

#[test]
fn replacing_a_device_keeps_the_ssh_key_and_ends_the_old_share() {
    let old = setup();
    let key = old[&1].ssh_new_key().unwrap();
    let data = login(&key.public_key);
    // Devices 1 and 3 replace device 2.
    let new = reshare(&old, &[1, 3], &MEMBERS, reshare_finalize);
    assert_eq!(new[&2].signing_epoch(), Some(1));
    assert_eq!(
        new[&2].ssh_public_key(key.key_id.clone()).unwrap(),
        key.public_key
    );
    let signature = sign(&new[&2], &new[&3], &key.key_id, &data).unwrap();
    assert!(verifies(&key.public_key, &data, &signature));
    assert!(sign(&old[&2], &new[&3], &key.key_id, &data).is_err());
    assert!(sign(&new[&1], &old[&2], &key.key_id, &data).is_err());

    // The new device 2 has a hardware key of its own. It and device 3 keep
    // their new shares and sign locked; what the old device 2 kept, from
    // before the change, signs with neither.
    let keep = |share: &KeyShare| {
        let k = vulti_core::quick::SoftwareDeviceKey::generate(&mut OsRng);
        let public = k.public_key().unwrap().to_sec1_bytes().to_vec();
        let sealed = share.ssh_sealed_share(public.clone()).unwrap();
        ssh_open_share(Arc::new(HardwareKey(k)), public, sealed).unwrap()
    };
    let (stale, mac, phone) = (keep(&old[&2]), keep(&new[&2]), keep(&new[&3]));
    assert_eq!((stale.epoch(), mac.epoch(), phone.epoch()), (0, 1, 1));
    assert_eq!(mac.public_key(key.key_id.clone()).unwrap(), key.public_key);
    let kept_sign = |asker: &SshShare, other: &SshShare| {
        let session = asker.sign(key.key_id.clone())?;
        let answer = other.cosign(
            key.key_id.clone(),
            data.clone(),
            asker.device_id(),
            session.commitment(),
        )?;
        session.finish(data.clone(), other.device_id(), answer)
    };
    assert!(verifies(
        &key.public_key,
        &data,
        &kept_sign(&mac, &phone).unwrap()
    ));
    assert!(verifies(
        &key.public_key,
        &data,
        &kept_sign(&phone, &mac).unwrap()
    ));
    assert!(kept_sign(&stale, &phone).is_err());
    assert!(kept_sign(&phone, &stale).is_err());
}

#[test]
fn a_vault_from_before_gets_its_root_at_the_next_key_change() {
    let old: BTreeMap<u8, _> = setup()
        .iter()
        .map(|(id, s)| (*id, without_root(s)))
        .collect();
    assert!(!old[&1].has_signing_root());
    assert!(old[&1].ssh_new_key().is_err());
    assert!(old[&1].ssh_sign(vec![0; 16]).is_err());

    // Exporting the emergency key is a key change: every device, and the
    // key, come out with a share of a new root.
    let all = [1, 2, 3];
    let new = reshare(
        &old,
        &all,
        &emergency_members(all.to_vec()),
        emergency_finalize,
    );
    assert!(new.values().all(|s| s.has_signing_root()));
    assert_eq!(new[&1].vault_public_key(), old[&1].vault_public_key());
    let key = new[&2].ssh_new_key().unwrap();
    let data = login(&key.public_key);
    let signature = sign(&new[&3], &new[&2], &key.key_id, &data).unwrap();
    assert!(verifies(&key.public_key, &data, &signature));

    // The emergency key, as a code, signs with the one device left.
    let code = seal_emergency_key(&new[&4], "correct horse".into(), "home".into()).unwrap();
    let opened = EmergencyKey::open(code, "correct horse".into()).unwrap();
    let restored = opened.share_for(&new[&1]).unwrap();
    assert!(restored.has_signing_root());
    let signature = sign(&new[&1], &restored, &key.key_id, &data).unwrap();
    assert!(verifies(&key.public_key, &data, &signature));
}

#[test]
fn a_participant_from_before_leaves_the_new_shares_without_a_root() {
    // Device 3 runs a version from before the root: its dealing and its
    // parts carry nothing for it. The vault key still reshares.
    let old = setup();
    let participants = vec![1u8, 3];
    let strip = |blob: Vec<u8>, field: &str| {
        let mut v: serde_json::Value = serde_json::from_slice(&blob).unwrap();
        assert!(v.as_object_mut().unwrap().remove(field).is_some());
        serde_json::to_vec(&v).unwrap()
    };
    let s1 = ReshareSession::new(&old[&1], participants.clone()).unwrap();
    let s3 = ReshareSession::new(&old[&3], participants.clone()).unwrap();
    let dealings = vec![s1.dealing().unwrap(), strip(s3.dealing().unwrap(), "sign")];
    let for_me = HashMap::from([
        (1, s1.share_for(2).unwrap()),
        (3, strip(s3.share_for(2).unwrap(), "s")),
    ]);
    let new = reshare_finalize(
        2,
        old[&1].public_shares().unwrap(),
        participants,
        dealings,
        for_me,
    )
    .unwrap();
    assert_eq!(new.vault_public_key(), old[&1].vault_public_key());
    assert!(!new.has_signing_root());
}

#[test]
fn a_device_key_and_the_agent_frames() {
    // The P-256 base point, as a hardware key's public key.
    let point = unhex(
        "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296\
         4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5",
    )
    .unwrap();
    let blob = ssh_device_key(point).unwrap();
    let line = ssh_authorized_key(blob.clone(), "This Mac".into()).unwrap();
    assert!(line.starts_with("ecdsa-sha2-nistp256 "));
    assert!(ssh_device_key(vec![4; 65]).is_err());
    // DER of r = 1, s = 2^255: `s` needs a leading zero as an mpint.
    let mut der = vec![0x30, 0x26, 0x02, 0x01, 0x01, 0x02, 0x21, 0x00, 0x80];
    der.extend_from_slice(&[0u8; 31]);
    let signature = ssh_device_signature(der).unwrap();
    let mut want = Vec::new();
    put(&mut want, b"ecdsa-sha2-nistp256");
    let mut inner = Vec::new();
    put(&mut inner, &[1]);
    put(&mut inner, &[&[0u8, 0x80][..], &[0u8; 31]].concat());
    put(&mut want, &inner);
    assert_eq!(signature, want);
    assert!(ssh_device_signature(vec![1, 2, 3]).is_err());

    assert_eq!(ssh_agent_body_length(vec![0, 0, 0, 1]), Some(1));
    assert_eq!(ssh_agent_request(vec![11]), SshAgentRequest::Identities);
    let mut ask = vec![13];
    put(&mut ask, &blob);
    put(&mut ask, b"data");
    ask.extend_from_slice(&[0, 0, 0, 0]);
    assert_eq!(
        ssh_agent_request(ask),
        SshAgentRequest::Sign {
            key: blob.clone(),
            data: b"data".to_vec()
        }
    );
    assert_eq!(ssh_agent_request(vec![27]), SshAgentRequest::Other);
    let list = ssh_agent_identities(vec![SshIdentity {
        blob: blob.clone(),
        comment: "This Mac".into(),
    }]);
    assert_eq!(list[4], 12);
    assert_eq!(ssh_agent_signature(signature)[4], 14);
    assert_eq!(ssh_agent_failure(), vec![0, 0, 0, 1, 5]);
    assert_eq!(ssh_signer_field(), "signer");
    assert_eq!(ssh_key_id_field(), "key_id");
    assert_eq!(ssh_signer_two(), "two");
}
