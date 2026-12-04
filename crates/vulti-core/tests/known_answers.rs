//! Known answers across library versions: what an earlier build of the core
//! wrote (tests/known_answers.json) must still open, verify and re-encode
//! byte for byte. Guards upgrades of the curve stack (p256 and p384 0.13 to
//! 0.14 for RUSTSEC-2026-0387): DKG dealings and their proofs, DLEQ partials,
//! the version 1 seal and the hybrid seal, the retire and decoy keys
//! (hash_to_scalar), hash-to-curve of the quick store, passkey ECDSA
//! (RFC 6979, so deterministic), and the serde form of every stored key.
//!
//! `VULTI_KNOWN_ANSWERS_WRITE=<path>` writes a new file instead, from fresh
//! random values: run it only on the build whose outputs are the reference.

use p384::NistP384;
use serde_json::{json, Value};
use std::collections::BTreeMap;
use vulti_core::passkey::Passkey;
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::seal3::{self, HybridSecret};
use vulti_core::sharing::{dkg_deal_on, dkg_finalize, Dealing, KeyShare};
use vulti_core::unlock::{combine, partial_unlock, PartialUnlock};
use vulti_core::vault::{Credential, Entry, VaultPublic};
use vulti_core::{seal, Scalar};

const MEMBERS: [u8; 3] = [1, 2, 3];
const CTX: &[u8] = b"known-answers";
const PLAIN: &[u8] = b"known answer plaintext";
const AAD: &[u8] = b"known answer aad";
const CLIENT_DATA_HASH: [u8; 32] = [7u8; 32];
const DEVICE_KEY: [u8; 32] = [
    0x1c, 0x9a, 0x4e, 0x33, 0x5d, 0x71, 0x08, 0xe2, 0x6b, 0x0f, 0x92, 0xa4, 0x17, 0xc8, 0x3e, 0x55,
    0x29, 0xd0, 0x6a, 0x81, 0x4f, 0xb3, 0x12, 0x77, 0xe9, 0x05, 0x6c, 0xa1, 0x38, 0x9d, 0x42, 0x10,
];
const HYBRID_EC: [u8; 48] = [0x42; 48];
const HYBRID_KEM: [u8; 64] = [0x24; 64];

fn s<T: serde::Serialize>(v: &T) -> String {
    serde_json::to_string(v).unwrap()
}

fn de<T: serde::de::DeserializeOwned>(v: &Value) -> T {
    serde_json::from_str(v.as_str().expect("a JSON string")).unwrap()
}

fn entry() -> Entry {
    Entry {
        id: "known-answer-entry".into(),
        host: "example.com".into(),
        username: "kim".into(),
        password: "pw-known".into(),
        updated_at: 1_700_000_000,
        ..Default::default()
    }
}

fn credential() -> Credential {
    Credential {
        username: "kim".into(),
        password: "pw-known".into(),
        ..Default::default()
    }
}

/// One DKG on a curve: the dealings, what each member received, and the
/// key shares that came out.
macro_rules! dkg {
    ($curve:ty, $scalar:ty) => {{
        let dealt: Vec<_> = MEMBERS
            .iter()
            .map(|&m| dkg_deal_on::<$curve>(m, 2, CTX, &mut OsRng).unwrap())
            .collect();
        let dealings: Vec<Dealing<$curve>> = dealt.iter().map(|(_, d)| d.clone()).collect();
        let mut received = serde_json::Map::new();
        let mut shares = serde_json::Map::new();
        for &me in &MEMBERS {
            let got: BTreeMap<u8, $scalar> = dealt
                .iter()
                .zip(MEMBERS)
                .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                .collect();
            let share = dkg_finalize(me, 2, &MEMBERS, CTX, &dealings, &got).unwrap();
            received.insert(me.to_string(), s(&got).into());
            shares.insert(me.to_string(), s(&share).into());
        }
        json!({ "dealings": s(&dealings), "received": received, "shares": shares })
    }};
}

/// The stored DKG: its proofs verify, the same shares come out, and every
/// stored form re-encodes identically.
macro_rules! check_dkg {
    ($v:expr, $curve:ty, $scalar:ty) => {{
        let v: &Value = $v;
        let dealings: Vec<Dealing<$curve>> = de(&v["dealings"]);
        assert_eq!(
            s(&dealings),
            v["dealings"].as_str().unwrap(),
            "dealings re-encode"
        );
        MEMBERS
            .iter()
            .map(|&me| {
                let got: BTreeMap<u8, $scalar> = de(&v["received"][me.to_string()]);
                assert_eq!(s(&got), v["received"][me.to_string()].as_str().unwrap());
                let share = dkg_finalize(me, 2, &MEMBERS, CTX, &dealings, &got)
                    .expect("the dealings' proofs verify");
                let want = v["shares"][me.to_string()].as_str().unwrap();
                assert_eq!(s(&share), want, "DKG share of device {me}");
                share
            })
            .collect::<Vec<KeyShare<$curve>>>()
    }};
}

fn write(path: &str) {
    // P-256 (version 1): DKG, vault, DLEQ partials, a sealed entry, the decoy.
    let p256 = dkg!(p256::NistP256, p256::Scalar);
    let shares: Vec<KeyShare> = MEMBERS
        .iter()
        .map(|m| serde_json::from_str(p256["shares"][m.to_string()].as_str().unwrap()).unwrap())
        .collect();
    let group = shares[0].public.group_public;
    let vault = VaultPublic::create(&group, &mut OsRng).unwrap();
    let ch = vault.unlock_challenge().unwrap();
    let partials: Vec<PartialUnlock> = shares[..2]
        .iter()
        .map(|sh| partial_unlock(sh, &ch, &mut OsRng).unwrap())
        .collect();
    let unlocked = vault.unlock(&shares[0].public, &partials).unwrap();
    let sealed_entry = unlocked.seal_entry(&vault, &entry(), &mut OsRng).unwrap();
    let decoy = unlocked.create_decoy(&group, &mut OsRng).unwrap();

    // P-384: DKG and DLEQ partials, and the point they combine to.
    let p384 = dkg!(NistP384, p384::Scalar);
    let shares3: Vec<KeyShare<NistP384>> = MEMBERS
        .iter()
        .map(|m| serde_json::from_str(p384["shares"][m.to_string()].as_str().unwrap()).unwrap())
        .collect();
    let eph3 = p384::PublicKey::from_secret_scalar(
        &p384::NonZeroScalar::from_repr([9u8; 48].into()).unwrap(),
    );
    let partials3: Vec<PartialUnlock<NistP384>> = [&shares3[1], &shares3[2]]
        .iter()
        .map(|sh| partial_unlock(sh, &eph3, &mut OsRng).unwrap())
        .collect();
    let combined3 = combine(&shares3[0].public, &eph3, &partials3).unwrap();

    // Seals to fixed keys.
    let secret = Scalar::from(0x5eed_u64);
    let recipient =
        vulti_core::PublicKey::from_secret_scalar(&p256::NonZeroScalar::new(secret).unwrap());
    let sealed1 = seal::seal(&recipient, PLAIN, AAD, &mut OsRng).unwrap();
    let hybrid = HybridSecret::from_parts(HYBRID_EC, HYBRID_KEM).unwrap();
    let sealed3 = seal3::seal(&hybrid.public(), PLAIN, AAD, &mut OsRng).unwrap();

    // Passkey: the key is random once, then every signature is deterministic.
    let passkey = Passkey::create(
        "example.com",
        b"user-1",
        "kim",
        "Kim",
        1_700_000_000,
        &mut OsRng,
    )
    .unwrap();
    let assertion = passkey.assert(&CLIENT_DATA_HASH).unwrap();

    // Quick store: hash-to-curve of the host, answered by a fixed device key.
    let device = SoftwareDeviceKey::from_bytes(DEVICE_KEY).unwrap();
    let mut quick = QuickStore::default();
    quick
        .put(&device, "example.com", &[credential()], &mut OsRng)
        .unwrap();

    let out = json!({
        "p256": p256,
        "vault": s(&vault),
        "partials": s(&partials),
        "sealed_entry": hex::encode(sealed_entry),
        "decoy": s(&decoy),
        "p384": p384,
        "partials3": s(&partials3),
        "combined3": s(&combined3),
        "sealed1": hex::encode(sealed1),
        "sealed3": hex::encode(sealed3),
        "hybrid_public": hex::encode(hybrid.public().to_bytes()),
        "passkey": s(&passkey),
        "passkey_cose": hex::encode(passkey.public_key_cose().unwrap()),
        "passkey_spki": hex::encode(passkey.public_key_spki().unwrap()),
        "passkey_signature": hex::encode(&assertion.signature),
        "device_public": s(&device.public_key().unwrap()),
        "quick": s(&quick),
    });
    std::fs::write(path, serde_json::to_string_pretty(&out).unwrap() + "\n").unwrap();
}

#[test]
fn known_answers() {
    if let Ok(path) = std::env::var("VULTI_KNOWN_ANSWERS_WRITE") {
        write(&path);
        return;
    }
    let v: Value =
        serde_json::from_str(include_str!("known_answers.json")).expect("known_answers.json");

    // DKG on both curves: proofs verify, the same shares come out, and the
    // stored forms re-encode identically.
    let shares = check_dkg!(&v["p256"], p256::NistP256, p256::Scalar);
    let shares3 = check_dkg!(&v["p384"], NistP384, p384::Scalar);

    // Version 1 vault: the stored partials' DLEQ proofs verify and unlock
    // it; unlocking also re-derives the retire key (hash_to_scalar).
    let vault: VaultPublic = de(&v["vault"]);
    assert_eq!(s(&vault), v["vault"].as_str().unwrap(), "vault re-encodes");
    let partials: Vec<PartialUnlock> = de(&v["partials"]);
    assert_eq!(
        s(&partials),
        v["partials"].as_str().unwrap(),
        "partials re-encode"
    );
    let unlocked = vault
        .unlock(&shares[0].public, &partials)
        .expect("stored partials unlock");
    let sealed_entry = hex::decode(v["sealed_entry"].as_str().unwrap()).unwrap();
    let (opened, authenticated) = unlocked.open_record(&sealed_entry).unwrap();
    assert!(authenticated);
    assert_eq!(opened, entry(), "the stored entry opens");
    // Fresh partials from the stored shares unlock it too.
    let ch = vault.unlock_challenge().unwrap();
    let fresh: Vec<PartialUnlock> = [&shares[1], &shares[2]]
        .iter()
        .map(|sh| partial_unlock(sh, &ch, &mut OsRng).unwrap())
        .collect();
    vault
        .unlock(&shares[0].public, &fresh)
        .expect("fresh partials unlock");
    // The decoy key (hash_to_scalar of the entry key) is the same.
    let decoy: VaultPublic = de(&v["decoy"]);
    unlocked
        .open_decoy(&decoy)
        .expect("the decoy opens from the entry key");

    // P-384 partials: proofs verify and combine to the same point.
    let partials3: Vec<PartialUnlock<NistP384>> = de(&v["partials3"]);
    let eph3 = p384::PublicKey::from_secret_scalar(
        &p384::NonZeroScalar::from_repr([9u8; 48].into()).unwrap(),
    );
    let combined3 =
        combine(&shares3[0].public, &eph3, &partials3).expect("P-384 DLEQ proofs verify");
    assert_eq!(
        s(&combined3),
        v["combined3"].as_str().unwrap(),
        "P-384 combined point"
    );

    // Seals.
    let secret = Scalar::from(0x5eed_u64);
    let sealed1 = hex::decode(v["sealed1"].as_str().unwrap()).unwrap();
    assert_eq!(
        seal::open_with_secret(&secret, &sealed1, AAD).unwrap(),
        PLAIN,
        "version 1 seal"
    );
    let hybrid = HybridSecret::from_parts(HYBRID_EC, HYBRID_KEM).unwrap();
    assert_eq!(
        hex::encode(hybrid.public().to_bytes()),
        v["hybrid_public"].as_str().unwrap(),
        "hybrid public key"
    );
    let sealed3 = hex::decode(v["sealed3"].as_str().unwrap()).unwrap();
    assert_eq!(
        seal3::open(&hybrid, &sealed3, AAD).unwrap(),
        PLAIN,
        "hybrid seal"
    );

    // Passkey ECDSA: the same key encodings and the same signature bytes.
    let passkey: Passkey = de(&v["passkey"]);
    assert_eq!(
        s(&passkey),
        v["passkey"].as_str().unwrap(),
        "passkey re-encodes"
    );
    assert_eq!(
        hex::encode(passkey.public_key_cose().unwrap()),
        v["passkey_cose"].as_str().unwrap()
    );
    assert_eq!(
        hex::encode(passkey.public_key_spki().unwrap()),
        v["passkey_spki"].as_str().unwrap()
    );
    let assertion = passkey.assert(&CLIENT_DATA_HASH).unwrap();
    assert_eq!(
        hex::encode(&assertion.signature),
        v["passkey_signature"].as_str().unwrap(),
        "RFC 6979 signature"
    );

    // Quick store: the same slot for the host (hash-to-curve), which opens.
    let device = SoftwareDeviceKey::from_bytes(DEVICE_KEY).unwrap();
    assert_eq!(
        s(&device.public_key().unwrap()),
        v["device_public"].as_str().unwrap()
    );
    let quick: QuickStore = de(&v["quick"]);
    assert_eq!(
        s(&quick),
        v["quick"].as_str().unwrap(),
        "quick store re-encodes"
    );
    let found = quick
        .get(&device, "example.com")
        .unwrap()
        .expect("the host's slot");
    assert_eq!(found, vec![credential()], "the quick store's login");
}
