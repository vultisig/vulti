//! Hybrid sealing (docs/PQ-HYBRID.md 5.1).

use libcrux_ml_kem::mlkem768;
use vulti_core::rng::OsRng;
use rand_core::Rng as _;
use vulti_core::error::Error;
use vulti_core::seal3::{self, HybridPublic, HybridSecret, CT_LEN, EC_LEN, EK_LEN, OVERHEAD};

#[test]
fn a_seal_opens_with_its_secret_and_aad_only() {
    let secret = HybridSecret::random(&mut OsRng);
    let public = secret.public();
    let sealed = seal3::seal(&public, b"hunter2", b"aad", &mut OsRng).unwrap();
    assert_eq!(sealed.len(), OVERHEAD + 7);
    assert_eq!(seal3::open(&secret, &sealed, b"aad").unwrap(), b"hunter2");
    assert!(matches!(
        seal3::open(&secret, &sealed, b"other"),
        Err(Error::Decrypt)
    ));

    let stranger = HybridSecret::random(&mut OsRng);
    assert!(seal3::open(&stranger, &sealed, b"aad").is_err());
}

#[test]
fn two_seals_of_the_same_message_differ() {
    let public = HybridSecret::random(&mut OsRng).public();
    let a = seal3::seal(&public, b"x", b"", &mut OsRng).unwrap();
    let b = seal3::seal(&public, b"x", b"", &mut OsRng).unwrap();
    assert_ne!(a, b);
}

#[test]
fn tampering_with_any_part_fails() {
    let secret = HybridSecret::random(&mut OsRng);
    let sealed = seal3::seal(&secret.public(), b"secret entry", b"", &mut OsRng).unwrap();
    // version, the P-384 ephemeral, the ML-KEM ciphertext, the body, the tag
    for at in [
        0,
        5,
        EC_LEN,
        1 + EC_LEN,
        1 + EC_LEN + CT_LEN / 2,
        1 + EC_LEN + CT_LEN,
        sealed.len() - 1,
    ] {
        let mut bad = sealed.clone();
        bad[at] ^= 0x01;
        assert!(
            seal3::open(&secret, &bad, b"").is_err(),
            "flipped byte {at} still opened"
        );
    }
    assert!(matches!(
        seal3::open(&secret, &sealed[..OVERHEAD - 1], b""),
        Err(Error::Malformed)
    ));
}

#[test]
fn swapping_in_another_seals_kem_ciphertext_fails() {
    // The combiner binds both halves: the ECDH half of one seal with the
    // ML-KEM half of another must not open.
    let secret = HybridSecret::random(&mut OsRng);
    let public = secret.public();
    let a = seal3::seal(&public, b"same", b"", &mut OsRng).unwrap();
    let b = seal3::seal(&public, b"same", b"", &mut OsRng).unwrap();
    let mut mixed = a.clone();
    mixed[1 + EC_LEN..1 + EC_LEN + CT_LEN].copy_from_slice(&b[1 + EC_LEN..1 + EC_LEN + CT_LEN]);
    assert!(seal3::open(&secret, &mixed, b"").is_err());
}

#[test]
fn a_public_key_round_trips_and_a_bad_kem_key_is_refused() {
    let public = HybridSecret::random(&mut OsRng).public();
    let bytes = public.to_bytes();
    assert_eq!(bytes.len(), EC_LEN + EK_LEN);
    assert_eq!(HybridPublic::from_bytes(&bytes).unwrap(), public);

    // A 12-bit coefficient of 0xFFF is above q = 3329: FIPS 203's modulus check.
    let mut bad = bytes.clone();
    bad[EC_LEN] = 0xFF;
    bad[EC_LEN + 1] = 0xFF;
    assert!(matches!(
        HybridPublic::from_bytes(&bad),
        Err(Error::Malformed)
    ));
    assert!(HybridPublic::from_bytes(&bytes[1..]).is_err());
}

#[test]
fn a_derived_secret_is_deterministic() {
    let mut ec = [0u8; 48];
    ec[47] = 7;
    let a = HybridSecret::from_parts(ec, [9u8; 64]).unwrap();
    let b = HybridSecret::from_parts(ec, [9u8; 64]).unwrap();
    assert_eq!(a.public(), b.public());
    assert!(HybridSecret::from_parts([0u8; 48], [9u8; 64]).is_err());
    assert!(HybridSecret::from_parts([0xFF; 48], [9u8; 64]).is_err());
}

/// libcrux against RustCrypto's independent ML-KEM-768: the same seed must
/// give the same encapsulation key, the same randomness the same ciphertext
/// and shared secret, and each must decapsulate the other's ciphertext.
#[test]
fn libcrux_ml_kem_agrees_with_an_independent_implementation() {
    use ml_kem::kem::Decapsulate;
    use ml_kem::{EncapsulateDeterministic, EncodedSizeUser, KemCore, MlKem768, B32};

    for _ in 0..16 {
        let mut seed = [0u8; 64];
        let mut m = [0u8; 32];
        OsRng.fill_bytes(&mut seed);
        OsRng.fill_bytes(&mut m);

        let ours = mlkem768::generate_key_pair(seed);
        let d = B32::try_from(&seed[..32]).unwrap();
        let z = B32::try_from(&seed[32..]).unwrap();
        let (dk, ek) = MlKem768::generate_deterministic(&d, &z);
        assert_eq!(ours.pk().as_slice(), ek.as_bytes().as_slice());

        let (ct, ss) = mlkem768::encapsulate(ours.public_key(), m);
        let (ct2, ss2) = ek.encapsulate_deterministic(&B32::from(m)).unwrap();
        assert_eq!(ct.as_slice(), ct2.as_slice());
        assert_eq!(ss.as_slice(), ss2.as_slice());

        assert_eq!(dk.decapsulate(&ct2).unwrap().as_slice(), ss.as_slice());
        assert_eq!(mlkem768::decapsulate(ours.private_key(), &ct), ss);
    }
}
