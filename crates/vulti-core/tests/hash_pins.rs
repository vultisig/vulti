//! Every way the core uses SHA-1, SHA-2, HMAC and HKDF, pinned to the bytes
//! it gave with sha1 0.10.7, sha2 0.10.9, hmac 0.12.1 and hkdf 0.12.4, so
//! that a change of those crates changes nothing written, sent or shown.
//!
//! The inputs are made up and the "random" numbers come from [`Fixed`], so
//! a whole seal, handshake or vault comes out the same every time. Short
//! outputs are pinned as they are (text as text, bytes in hex), long ones as their length and [`fnv`],
//! which is no hash under test. (`known_answers.rs` has the other half: what
//! an earlier build wrote still opens. The hash behind the hidden picture
//! key's layout is pinned in `picture::hidden`, and the compression function
//! in `emergency`, as nothing public shows them.)
//!
//! To see what a build gives: `VULTI_HASH_PINS_PRINT=1`, with `--nocapture`.

use core::convert::Infallible;
use p256::NistP256;
use p384::NistP384;
use rand_core::{TryCryptoRng, TryRng};
use std::collections::BTreeMap;
use vulti_core::activity::{self, ActivityBox, Event};
use vulti_core::emergency::{
    decoy_emergency_key, open_emergency_key, seal_emergency_code, seal_emergency_key, HiddenKey,
};
use vulti_core::pairing::{
    IdentityKey, Initiator, Pin, Purpose, Responder, Roster, SoftwareIdentity,
};
use vulti_core::passkey::Passkey;
use vulti_core::quick::{QuickStore, SoftwareDeviceKey};
use vulti_core::seal3::HybridSecret;
use vulti_core::sharing::{dkg_deal_on, dkg_finalize, Dealing, KeyShare};
use vulti_core::sync::{accepted_entry_id, accepted_save_id, VaultLog};
use vulti_core::totp::{parse_otpauth, Totp};
use vulti_core::unlock::partial_unlock;
use vulti_core::vault::{Credential, Entry, UnlockedVault, VaultPublic};
use vulti_core::vaults::VaultSlot;
use vulti_core::{blob, cosign, frost, health, pq_share, seal, seal3, share, ssh};
use vulti_core::{Ed25519, Scalar};

/// SplitMix64 from a seed: numbers for a test, and nothing else.
struct Fixed(u64);

impl TryRng for Fixed {
    type Error = Infallible;
    fn try_next_u32(&mut self) -> Result<u32, Infallible> {
        Ok(self.try_next_u64()? as u32)
    }
    fn try_next_u64(&mut self) -> Result<u64, Infallible> {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        Ok(z ^ (z >> 31))
    }
    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Infallible> {
        for part in dst.chunks_mut(8) {
            let n = self.try_next_u64()?.to_le_bytes();
            part.copy_from_slice(&n[..part.len()]);
        }
        Ok(())
    }
}

impl TryCryptoRng for Fixed {}

/// FNV-1a, 128 bits. A change of one byte always changes it.
fn fnv(bytes: &[u8]) -> String {
    let h = bytes
        .iter()
        .fold(0x6c62_272e_07bb_0142_62b8_2175_6295_c58d_u128, |h, b| {
            (h ^ u128::from(*b)).wrapping_mul(0x0000_0000_0100_0000_0000_0000_0000_013b)
        });
    format!("{h:032x}")
}

/// Compares each output with its pin, and says all that differ at once.
struct Pins(Vec<String>);

impl Pins {
    fn pin(&mut self, name: &str, got: impl AsRef<[u8]>, want: &str) {
        let got = got.as_ref();
        let shown = match core::str::from_utf8(got) {
            _ if got.len() > 64 => format!("{} bytes, {}", got.len(), fnv(got)),
            Ok(text) if got.iter().all(|b| (b' '..=b'~').contains(b)) => text.to_owned(),
            _ => hex::encode(got),
        };
        if std::env::var_os("VULTI_HASH_PINS_PRINT").is_some() {
            println!("PIN {name} = {shown}");
        }
        if shown != want {
            self.0.push(format!("{name}: {shown}, pinned {want}"));
        }
    }

    fn done(self) {
        assert!(self.0.is_empty(), "changed:\n{}", self.0.join("\n"));
    }
}

fn json<T: serde::Serialize>(v: &T) -> Vec<u8> {
    serde_json::to_vec(v).unwrap()
}

/// A 2-of-3 key on one curve, dealt as the devices do.
macro_rules! dkg {
    ($curve:ty, $scalar:ty, $rng:expr) => {{
        let dealt: Vec<_> = [1u8, 2, 3]
            .iter()
            .map(|&m| dkg_deal_on::<$curve>(m, 2, b"hash-pins", $rng).unwrap())
            .collect();
        let dealings: Vec<Dealing<$curve>> = dealt.iter().map(|(_, d)| d.clone()).collect();
        let shares: Vec<KeyShare<$curve>> = [1u8, 2, 3]
            .iter()
            .map(|&me| {
                let got: BTreeMap<u8, $scalar> = dealt
                    .iter()
                    .zip([1u8, 2, 3])
                    .map(|((secret, _), dealer)| (dealer, secret.share_for(me).unwrap()))
                    .collect();
                dkg_finalize(me, 2, &[1, 2, 3], b"hash-pins", &dealings, &got).unwrap()
            })
            .collect();
        (dealings, shares)
    }};
}

fn login(id: &str, host: &str, user: &str, pw: &str, at: u64) -> Entry {
    Entry {
        id: id.into(),
        host: host.into(),
        username: user.into(),
        password: pw.into(),
        quick: true,
        created_at: at,
        updated_at: at,
        ..Entry::default()
    }
}

/// A vault of three devices' shares, open, from `seed`.
fn vault(seed: u64) -> (Vec<KeyShare>, VaultPublic, UnlockedVault) {
    let rng = &mut Fixed(seed);
    let (_, shares) = dkg!(NistP384, p384::Scalar, rng);
    let k = Scalar::from(0x5eed_u64 + seed);
    let ks = pq_share::deal(&k, 2, &[1, 2, 3], rng).unwrap();
    let shares: Vec<KeyShare> = shares
        .into_iter()
        .map(|s| {
            let id = s.id;
            s.with_pq(ks[&id])
        })
        .collect();
    let (v, u) = VaultPublic::create(&shares[0].public.group_public, &k, rng).unwrap();
    (shares, v, u)
}

/// FIPS 180, RFC 2202, 4231 and 5869, on the crates as the core uses them.
#[test]
fn the_standards_own_vectors() {
    use hmac::digest::KeyInit;
    use hmac::{Hmac, Mac};
    use sha2::Digest;

    fn hash<D: Digest>(m: &[u8]) -> String {
        // In one piece, and split at every place of the first blocks.
        let whole = D::digest(m);
        for at in 0..m.len().min(200) {
            let mut d = D::new();
            d.update(&m[..at]);
            d.update(&m[at..]);
            assert_eq!(d.finalize(), whole);
        }
        hex::encode(whole)
    }
    fn mac<M: Mac + KeyInit>(key: &[u8], m: &[u8]) -> String {
        let mut h = <M as KeyInit>::new_from_slice(key).unwrap();
        h.update(m);
        hex::encode(h.finalize().into_bytes())
    }
    fn expand(salt: &[u8], ikm: &[u8], info: &[u8], len: usize) -> String {
        let mut okm = vec![0u8; len];
        hkdf::Hkdf::<sha2::Sha256>::new(Some(salt), ikm)
            .expand(info, &mut okm)
            .unwrap();
        hex::encode(okm)
    }

    let two = b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
    let long = b"abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu";
    let million = vec![b'a'; 1_000_000];
    for (m, want) in [
        (&b"abc"[..], "a9993e364706816aba3e25717850c26c9cd0d89d"),
        (b"", "da39a3ee5e6b4b0d3255bfef95601890afd80709"),
        (two, "84983e441c3bd26ebaae4aa1f95129e5e54670f1"),
        (long, "a49b2446a02c645bf419f995b67091253a04a259"),
        (&million, "34aa973cd4c4daa4f61eeb2bdbad27316534016f"),
    ] {
        assert_eq!(hash::<sha1::Sha1>(m), want);
    }
    for (m, want) in [
        (
            &b"abc"[..],
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        ),
        (
            b"",
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        ),
        (
            two,
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
        ),
        (
            long,
            "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1",
        ),
        (
            &million,
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
        ),
    ] {
        assert_eq!(hash::<sha2::Sha256>(m), want);
    }
    for (m, want) in [
        (&b"abc"[..], "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7"),
        (long, "09330c33f71147e83d192fc782cd1b4753111b173b3b05d22fa08086e3b0f712fcc7c71a557e2db966c3e9fa91746039"),
    ] {
        assert_eq!(hash::<sha2::Sha384>(m), want);
    }
    for (m, want) in [
        (&b"abc"[..], "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f"),
        (long, "8e959b75dae313da8cf4f72814fc143f8f7779c6eb9f7fa17299aeadb6889018501d289e4900f7e4331b99dec4b5433ac7d329eeb6dd26545e96e55b874be909"),
        (&million, "e718483d0ce769644e2e42c7bc15b4638e1f98b13b2044285632a803afa973ebde0ff244877ea60a4cb0432ce577c31beb009c5c2c49aa2e4eadb217ad8cc09b"),
    ] {
        assert_eq!(hash::<sha2::Sha512>(m), want);
    }

    // RFC 2202, HMAC-SHA-1: cases 1, 2, 3, 6 and 7.
    let big = [0xaa; 80];
    for (key, m, want) in [
        (
            &[0x0b; 20][..],
            &b"Hi There"[..],
            "b617318655057264e28bc0b6fb378c8ef146be00",
        ),
        (
            b"Jefe",
            b"what do ya want for nothing?",
            "effcdf6ae5eb2fa2d27416d5f184df9c259a7c79",
        ),
        (
            &[0xaa; 20],
            &[0xdd; 50],
            "125d7342b9ac11cd91a39af48aa17b4f63f175d3",
        ),
        (
            &big,
            b"Test Using Larger Than Block-Size Key - Hash Key First",
            "aa4ae5e15272d00e95705637ce8a3b55ed402112",
        ),
        (
            &big,
            b"Test Using Larger Than Block-Size Key and Larger Than One Block-Size Data",
            "e8e99d0f45237d786d6bbaa7965c7808bbff1a91",
        ),
    ] {
        assert_eq!(mac::<Hmac<sha1::Sha1>>(key, m), want);
    }
    // RFC 4231, HMAC-SHA-256 and HMAC-SHA-512: cases 1, 2, 3 and 6.
    let big = [0xaa; 131];
    for (key, m, want256, want512) in [
        (&[0x0b; 20][..], &b"Hi There"[..],
         "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
         "87aa7cdea5ef619d4ff0b4241a1d6cb02379f4e2ce4ec2787ad0b30545e17cdedaa833b7d6b8a702038b274eaea3f4e4be9d914eeb61f1702e696c203a126854"),
        (b"Jefe", b"what do ya want for nothing?",
         "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
         "164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea2505549758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737"),
        (&[0xaa; 20], &[0xdd; 50],
         "773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe",
         "fa73b0089d56a284efb0f0756c890be9b1b5dbdd8ee81a3655f83e33b2279d39bf3e848279a722c806b485a47e67c807b946a337bee8942674278859e13292fb"),
        (&big, b"Test Using Larger Than Block-Size Key - Hash Key First",
         "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
         "80b24263c7c1a3ebb71493c1dd7be8b49b46d1f41b4aeec1121b013783f8f3526b56d037e05f2598bd0fd2215d6a1e5295e64f73f63f0aec8b915a985d786598"),
    ] {
        assert_eq!(mac::<Hmac<sha2::Sha256>>(key, m), want256);
        assert_eq!(mac::<Hmac<sha2::Sha512>>(key, m), want512);
    }
    // RFC 5869, appendix A: cases 1, 2 and 3.
    let to = |a: u8, b: u8| (a..=b).collect::<Vec<u8>>();
    assert_eq!(
        expand(&to(0, 0x0c), &[0x0b; 22], &to(0xf0, 0xf9), 42),
        "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
    );
    assert_eq!(
        expand(&to(0x60, 0xaf), &to(0, 0x4f), &to(0xb0, 0xff), 82),
        "b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87"
    );
    assert_eq!(
        expand(b"", &[0x0b; 22], b"", 42),
        "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"
    );
}

/// One hash of made-up input each: blob, share, SSH and breach-check.
#[test]
fn plain_hashes() {
    let mut p = Pins(Vec::new());
    // Lengths on both sides of a block's end, and of the padding's.
    let data: Vec<u8> = (0..300u32).map(|i| (i * 7 + 3) as u8).collect();
    for (n, id, prefix) in [
        (
            0,
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "DA39A",
        ),
        (
            1,
            "084fed08b978af4d7d196a7446a86b58009e636b611db16211b65a9aadff29c5",
            "516B9",
        ),
        (
            55,
            "e7313d333c272e639f790978283f9eb392e843d0f29b7016828bb1daa4aac70b",
            "C6FA9",
        ),
        (
            56,
            "4324d65f3c103567f5589c710bc08f8523f929a9272e3af36fc968e52abc6c27",
            "9BAAB",
        ),
        (
            63,
            "81c80242132f230c3bd41b3e63bbcff16107339549214a99614ff26664625055",
            "B80BF",
        ),
        (
            64,
            "39e3d7b6b5d075d37d053ad89b24b41bef4f3c29760c84447cab3f3be1882241",
            "9A8F0",
        ),
        (
            65,
            "aacca6ff74fdbb296d165a45cecfa04e5127bc008770fbbdd48006f2d2fae95e",
            "4A720",
        ),
        (
            119,
            "9ce7368e4daf32341631b492e80359dc9f594b48453cd0dd5bf0b19279cc177e",
            "CCB8C",
        ),
        (
            120,
            "7836b787757e95e58b3ca5aec90b1b004e8deba1e50e9675af9cabf1a13a04b5",
            "6B222",
        ),
        (
            128,
            "d2742f1f4ac6bb7ca2b239ee18402ba8b3f9f8e652d2a72973c2b9ba11c08cf6",
            "64E2D",
        ),
        (
            300,
            "04773f8726c81cafcfa1a09a82664b98b00d2021031a1715bca1154f2dad3472",
            "E6068",
        ),
    ] {
        p.pin(&format!("blob_id {n}"), blob::blob_id(&data[..n]), id);
        p.pin(
            &format!("breach_prefix {n}"),
            health::breach_prefix(&"p".repeat(n)),
            prefix,
        );
    }
    // The whole SHA-1 decides which line of a range is the password's.
    let sha1 = "5BAA61E4C9B93F3F0682250B6CF8331B7EE68FD8";
    assert_eq!(health::breach_prefix("password"), &sha1[..5]);
    assert_eq!(
        health::breach_count("password", &format!("{}:42", &sha1[5..])),
        42
    );
    p.pin(
        "share::digest",
        share::digest(&[vec![], b"one".to_vec(), data.clone()]),
        "768919dd20c225889dca6d36bf782b8abb0b9df80b632e46e60bfdde49966b8f",
    );
    p.pin(
        "ssh::fingerprint",
        ssh::fingerprint(&data),
        "SHA256:BHc/hybIHK/PoaCagmZLmLANICEDGhcVvKEVTy2tNHI",
    );
    p.done();
}

/// HMAC with SHA-1, SHA-256 and SHA-512 (RFC 6238, appendix B) and the
/// pieces' coefficients.
#[test]
fn one_time_codes() {
    let link = |secret: &str, algorithm: &str| {
        parse_otpauth(&format!(
            "otpauth://totp/x?secret={secret}&digits=8&algorithm={algorithm}"
        ))
        .unwrap()
    };
    let s1 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    let s256 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA";
    let s512 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNA";
    for (at, want) in [
        (59, ["94287082", "46119246", "90693936"]),
        (1_111_111_109, ["07081804", "68084774", "25091201"]),
        (1_111_111_111, ["14050471", "67062674", "99943326"]),
        (1_234_567_890, ["89005924", "91819424", "93441116"]),
        (2_000_000_000, ["69279037", "90698825", "38618901"]),
        (20_000_000_000, ["65353130", "77737706", "47863826"]),
    ] {
        for ((secret, algorithm), want) in [(s1, "SHA1"), (s256, "SHA256"), (s512, "SHA512")]
            .into_iter()
            .zip(want)
        {
            assert_eq!(link(secret, algorithm).code_at(at).unwrap().0, want);
        }
    }
    let mut p = Pins(Vec::new());
    let whole = Totp::from_secret(s512, "Shop", "jo").unwrap();
    for (x, want) in [
        (1, "199 bytes, 6cb84ec750312f4ec67ac478fb7a7eb2"),
        (2, "199 bytes, f44744c6bfc7b7587029c86c21b09249"),
        (255, "201 bytes, ea566cbd64527ff8b6c1997c5c9a0d31"),
    ] {
        let piece = whole.piece_for(x, &[7; 32]).unwrap();
        p.pin(&format!("piece {x}"), json(&piece), want);
    }
    p.done();
}

/// HKDF in the two seals and in what is found by a device key: the quick
/// store and the vault slots.
#[test]
fn seals_and_slots() {
    let mut p = Pins(Vec::new());
    let rng = &mut Fixed(1);
    let secret = p256::NonZeroScalar::new(Scalar::from(0x5eed_u64)).unwrap();
    let to = vulti_core::PublicKey::from_secret_scalar(&secret);
    let sealed = seal::seal(&to, b"plain", b"aad", rng).unwrap();
    assert_eq!(
        seal::open_with_secret(&secret, &sealed, b"aad").unwrap(),
        b"plain"
    );
    p.pin("seal", sealed, "03169c5045fd437a4818edde180862e8d91121976188ccb20dbd60f7bdbe0b21a3be898f78de748916a7c94d436ce4cc3bd41d672b54");

    let hybrid = HybridSecret::from_parts([0x42; 48], [0x24; 64]).unwrap();
    let sealed = seal3::seal(&hybrid.public(), b"plain", b"aad", rng).unwrap();
    assert_eq!(seal3::open(&hybrid, &sealed, b"aad").unwrap(), b"plain");
    p.pin(
        "seal3",
        sealed,
        "1159 bytes, d9fefa5194bc6ffe25d42f8a257b0c3b",
    );

    let device = SoftwareDeviceKey::from_bytes([0x1c; 32]).unwrap();
    let mut quick = QuickStore::default();
    let cred = Credential {
        username: "kim".into(),
        password: "pw".into(),
        ..Credential::default()
    };
    quick
        .put(&device, "login.example.com", &[cred], rng)
        .unwrap();
    p.pin(
        "quick store",
        json(&quick),
        "679 bytes, 0e37478b22a5f5fe125595d0d30af5a3",
    );
    let entries = [
        login("a", "x.com", "jo", "pw", 5),
        login("b", "y.org", "jo", "pw2", 6),
    ];
    // Two decoys, not `rebuild`'s own, which fill the store to 16 slots and
    // so draw more of the fixed random bytes than when this was pinned.
    let mut quick = QuickStore::rebuild(&device, &entries, 0, rng).unwrap();
    quick.add_decoys(2, rng);
    p.pin(
        "quick store, rebuilt",
        json(&quick),
        "3989 bytes, d26c66d55ca4c8c14ed6e4aaea1f3876",
    );

    let slot = VaultSlot::derive(&device, "Family").unwrap();
    p.pin(
        "vault slot tag",
        slot.tag(),
        "143e35ce0da27f1b8f0e0c89df0f805c3710ebb8b67672b7d352e17e28923f09",
    );
    p.pin(
        "vault slot",
        slot.seal(b"state", rng).unwrap(),
        "4136 bytes, 6b2a4a4c479e0f9dd87ea26e2010906f",
    );
    let slot = VaultSlot::derive_decoy(&device).unwrap();
    p.pin(
        "decoy slot tag",
        slot.tag(),
        "9c59e6ee0ded04e6a9e10ab906b6f2d1c7d6ba57535c8b3c7a58b7b7599a4e37",
    );
    p.pin(
        "decoy slot",
        slot.seal(b"state", rng).unwrap(),
        "4136 bytes, 108db9690450dc99a55512f4a3c66c0f",
    );

    // rpIdHash, and ECDSA over SHA-256 with RFC 6979's HMAC.
    let passkey = Passkey::create("example.com", b"u", "kim", "Kim", 7, rng).unwrap();
    let made = passkey.register(&[7; 32]).unwrap();
    p.pin(
        "passkey, registered",
        made.authenticator_data,
        "148 bytes, 3b71cdda4c4659279802e6a0c199c4af",
    );
    let said = passkey.assert(&[7; 32]).unwrap();
    p.pin(
        "passkey, rpIdHash",
        &said.authenticator_data[..32],
        "a379a6f6eeafb9a55e378c118034e2751e682fab9f2d30ab13d2125586ce1947",
    );
    p.pin(
        "passkey, signature",
        said.signature,
        "71 bytes, a21cf92ad250087bc03a6406b3bf69a2",
    );
    p.done();
}

/// SHA-256, SHA-384 and SHA-512 to a scalar: the proofs of a key dealt on
/// each curve, an unlock's, a co-signer's, and an SSH key's tweak.
#[test]
fn hashes_to_scalars() {
    let mut p = Pins(Vec::new());
    let rng = &mut Fixed(2);
    p.pin(
        "dealings, P-256",
        json(&dkg!(NistP256, Scalar, rng).0),
        "2008 bytes, ddc76ad3519d07a11a5c071f1c3b81d8",
    );
    p.pin(
        "dealings, P-384",
        json(&dkg!(NistP384, p384::Scalar, rng).0),
        "2626 bytes, 5f3a3ca0fc1b61b1d92e22f4b29a98e0",
    );
    let (dealings, root) = dkg!(Ed25519, curve25519_dalek::Scalar, rng);
    p.pin(
        "dealings, Ed25519",
        json(&dealings),
        "1090 bytes, 598555cb8b7350f39e836d86620c73d6",
    );
    p.pin(
        "ssh key",
        frost::public_key(&root[0].public, &[9; 16]).unwrap(),
        "0dad63ff0eeb2562564698621280a3dbbb2c84fffaff3e0010c20cf940d43908",
    );

    let (shares, vault, _) = vault(3);
    let partial = partial_unlock(&shares[1], &vault.challenge().unwrap(), rng).unwrap();
    p.pin(
        "partial unlock",
        json(&partial),
        "878 bytes, adf9f4fa0f7f5c2b91d5459757fe2396",
    );
    let new = cosign::next_id(&shares[0].public).unwrap();
    let parts: Vec<_> = shares[..2]
        .iter()
        .map(|s| cosign::enroll_part(s, &[1, 2], new, &[5; 32]).unwrap())
        .collect();
    p.pin(
        "co-signer's parts",
        json(&parts),
        "391 bytes, 6bfbd3dc51a3ee52099350a67150f3e0",
    );
    let held = cosign::prove_holds(&shares[0], b"context", rng).unwrap();
    cosign::verify_holds(&shares[0].public, &held, b"context").unwrap();
    p.pin(
        "holds a share",
        json(&held),
        "368 bytes, 8f678dcea21783740903a306d88bef82",
    );
    p.done();
}

/// A handshake, both transcripts and every key of its schedule, and the
/// roster's eight digits.
#[test]
fn pairing() {
    let mut p = Pins(Vec::new());
    let rng = &mut Fixed(4);
    let (a, b) = (
        SoftwareIdentity::generate(rng),
        SoftwareIdentity::generate(rng),
    );
    let init = Initiator::new(Purpose::Pair, &a, rng).unwrap();
    let (response, pending) = Responder::respond(init.offer(), &b, None, rng).unwrap();
    p.pin(
        "response",
        &response,
        "6630 bytes, 0fd5e5f3e561866b7168cdbcf4690ffb",
    );
    let (finish, mut sa) = init.finish(&a, &response, None, rng).unwrap();
    p.pin(
        "finish",
        &finish,
        "6452 bytes, 5e05b7a4bee4a3d2e71b554c58c04ec5",
    );
    let mut sb = pending.complete(&finish).unwrap();
    p.pin("code", &sa.code, "602581");
    let there = sa.seal(b"there").unwrap();
    p.pin(
        "sent there",
        &there,
        "965f77e33642e9a91fe03789591f36004365865047",
    );
    let back = sb.seal(b"back").unwrap();
    p.pin(
        "sent back",
        &back,
        "97e1f2ca25858d224949d936c54631bffdad7783",
    );
    assert_eq!(sb.open(&there).unwrap(), b"there");
    assert_eq!(sa.open(&back).unwrap(), b"back");
    let devices = [(1, &a), (2, &b)]
        .map(|(id, i)| (id, Pin::from_identity(i as &dyn IdentityKey).unwrap()))
        .into();
    let (shares, ..) = vault(3);
    let digits = Roster { devices }.fingerprint(&shares[0].public.group_public);
    p.pin("roster", digits, "2630 7276");
    p.done();
}

/// The vault's keys from its secret, its records and their tags, and the
/// ids and fingerprints of the log.
#[test]
fn vault_and_sync() {
    let mut p = Pins(Vec::new());
    let rng = &mut Fixed(5);
    let (shares, vault, open) = vault(3);
    // Every public key derived from the secret, and the wrapped secret.
    p.pin(
        "vault",
        json(&vault),
        "6864 bytes, cd55c601b5655d105bbe0df545b27870",
    );
    let ch = vault.challenge().unwrap();
    let partials = [0, 2].map(|i: usize| partial_unlock(&shares[i], &ch, rng).unwrap());
    let ks = [0, 2].map(|i: usize| (shares[i].id, shares[i].pq.unwrap()));
    let unlocked = vault.unlock(&shares[0].public, &partials, &ks).unwrap();
    p.pin(
        "cosign proof",
        unlocked.cosign_proof(b"request"),
        "06f66e0ff24ce04143e10a060dea96b7627a782a6742d323c452df765cc10089",
    );
    assert!(open.cosign_proof_ok(b"request", &unlocked.cosign_proof(b"request")));
    let local = open.seal_local(b"label", b"plain", rng);
    assert_eq!(unlocked.open_local(b"label", &local).unwrap(), b"plain");
    p.pin("sealed for the disk", local, "fb8a57841de3cedf0dcb945cf59ee473176a21493bd465f4419b169a86cdae0197dfba6314d2b1e9bb58e19562");
    let decoy = open
        .create_decoy(&shares[0].public.group_public, rng)
        .unwrap();
    p.pin(
        "decoy vault",
        json(&decoy),
        "6864 bytes, 20655787a9207acda3af3067724884f2",
    );

    let mut log = VaultLog::default();
    let mut entry = login("a", "x.com", "jo", "pw", 10);
    entry.totp = Some(Totp::from_secret("JBSWY3DPEHPK3PXP", "X", "jo").unwrap());
    let sealed = open.seal_entry(&vault, &entry, rng).unwrap();
    p.pin(
        "record",
        &sealed,
        "1525 bytes, 8499c1fcb816bd93eac91bfeba61d08c",
    );
    // The tag inside it (HMAC under the author key) verifies.
    assert_eq!(
        unlocked.open_record(&sealed).unwrap(),
        (entry.clone(), true)
    );
    assert!(log.add(&sealed));
    entry.updated_at = 11;
    assert!(log.add(&open.seal_entry(&vault, &entry, rng).unwrap()));
    let saved = login("p", "y.org", "kim", "pw2", 12);
    let proposal = vault.seal_entry(&saved, rng).unwrap();
    p.pin(
        "accepted entry id",
        accepted_entry_id(&proposal),
        "4025bea8e4d9269c256236e57599a01d",
    );
    p.pin(
        "accepted login id",
        accepted_save_id(&saved, &proposal),
        "b3645504857012052bcfb38707fe21bd",
    );
    assert!(log.add(&proposal));
    p.pin(
        "log",
        json(&log),
        "9008 bytes, a51287a441f759ca53450e313eb9100d",
    );
    p.pin(
        "fingerprint",
        log.fingerprint(),
        "22b99660cfc356cd17e00f2d608d903fa06edd960a0026156a21f12b921d849c",
    );
    p.pin("sketch", log.sketch([6; 16]).pack(), "b30606060606060606060606060606060622b99660cfc356cd17e00f2d608d903fa06edd960a0026156a21f12b921d849c0000000307e4bf4386");
    let done = open.reconcile(&vault, &mut log, 20, rng).unwrap();
    assert_eq!((done.entries.len(), done.accepted), (2, 1));
    // With a batch of retirements, signed.
    assert_eq!(log.batch_count(), 1);
    p.pin(
        "log, reconciled",
        json(&log),
        "13408 bytes, 889fe3f2ae343d1667a20566fde02de9",
    );
    p.pin(
        "fingerprint, reconciled",
        log.fingerprint(),
        "a9e6e338b3670d1088bcbe81d1ceecaee6fd11ba574ff5edcda59b5d56bcdc2c",
    );
    let pieces = open.code_pieces(&done.entries, 2).unwrap();
    p.pin(
        "code pieces",
        json(&pieces),
        "411 bytes, 25dc5fb716ed62ec2fe98e2558995a53",
    );
    p.done();
}

/// The marks and filler of the activity box, and the ids of the decoy's
/// copies.
#[test]
fn activity_box() {
    let mut p = Pins(Vec::new());
    let rng = &mut Fixed(7);
    let (shares, vault, open) = vault(3);
    let decoy = open
        .create_decoy(&shares[0].public.group_public, rng)
        .unwrap();
    let mut b = ActivityBox::new(rng);
    let logins = [("x.com".into(), "jo".into(), "pw".into())];
    assert!(b.set_decoy(&open, &decoy, &logins).unwrap());
    p.pin(
        "activity box",
        b.to_bytes(),
        "364261 bytes, 9b60a09ebe6b324dd58811217b021586",
    );

    let (mut log, mut decoy_log) = (VaultLog::default(), VaultLog::default());
    let event = Event::new(activity::kind::UNLOCK, "", "", 1, 50, rng);
    assert!(activity::add(&open, &vault, &mut log, 1, vec![event], 51, rng).unwrap());
    let done = activity::keep_decoy(
        &open,
        &vault,
        &mut log,
        &decoy,
        &mut decoy_log,
        1,
        &[],
        52,
        rng,
    )
    .unwrap();
    assert!(done.decoy_changed);
    let decoy_open = open.open_decoy(&decoy).unwrap();
    let shown = decoy_open
        .reconcile(&decoy, &mut decoy_log, 53, rng)
        .unwrap()
        .entries;
    let ids: Vec<String> = activity::events_of(&shown)
        .into_iter()
        .map(|e| e.id)
        .collect();
    assert!(!ids.is_empty());
    p.pin(
        "ids of the decoy's copies",
        ids.join(" "),
        "55949b51f72bc9d1",
    );
    p.done();
}

/// The emergency key's PBKDF2, whose loop drives the compression function
/// itself, with a passphrase of less than a block and of more, and the
/// picture key's HKDF.
#[test]
fn emergency_keys() {
    let mut p = Pins(Vec::new());
    let rng = &mut Fixed(8);
    let (shares, ..) = vault(3);
    let mut share = shares[2].clone();
    share.id = 4;
    for (pass, want) in [
        (
            "correct horse battery staple",
            "332 bytes, 49afd9376f4113df345a76dee0ad48b0",
        ),
        (
            &*"long passphrase ".repeat(6),
            "332 bytes, e243259ae96e15e6de033973594d75dc",
        ),
    ] {
        let text = seal_emergency_key(&share, pass, rng).unwrap();
        p.pin(&format!("emergency key, {}", pass.len()), &text, want);
        assert!(open_emergency_key(&text, pass).is_ok());
    }
    let text = decoy_emergency_key(1, "correct horse battery staple", rng).unwrap();
    p.pin(
        "decoy emergency key",
        text,
        "332 bytes, e77b8c56f843c6d9e79150b0f6abc551",
    );
    let picture = HiddenKey::from_bytes(&[3; 16]).unwrap();
    share.id = 5;
    let sealed = picture.seal(&share, rng).unwrap();
    assert!(picture.open(&sealed).is_ok());
    p.pin(
        "picture key's share",
        &sealed,
        "145 bytes, 9e50aa687ce4586b0759b7e1ebc2e224",
    );
    share.id = 4;
    let code = seal_emergency_code(&share, &sealed, "correct horse battery staple", rng).unwrap();
    p.pin(
        "one-device code",
        code,
        "622 bytes, de4de31247ff761f937f5cb6b82275cb",
    );
    p.done();
}
