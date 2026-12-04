//! The handshake, version 3 (docs/PQ-HYBRID.md 4, 6): version 2 plus an
//! ML-DSA-65 signature from each side. A pin with an ML-DSA key needs both
//! signatures; a P-256 pin from before step 3 still links until the
//! migration, and the session reports the key to upgrade it with.

use vulti_core::rng::OsRng;
use vulti_core::pairing::{
    IdentityKey, Initiator, Offer, Pin, Purpose, Responder, Session, SoftwareIdentity,
};
use vulti_core::pq_identity::{PqIdentity, PUBLIC_LEN, SIG_LEN};
use vulti_core::{Error, PublicKey};

const EK: usize = 1184;
const CT: usize = 1088;

fn id() -> SoftwareIdentity {
    SoftwareIdentity::generate(&mut OsRng)
}

fn pin(i: &dyn IdentityKey) -> Pin {
    Pin::from_identity(i).unwrap()
}

fn connect(
    a: &dyn IdentityKey,
    b: &dyn IdentityKey,
    a_allows: Option<&[Pin]>,
    b_allows: Option<&[Pin]>,
) -> vulti_core::Result<(Session, Session)> {
    let init = Initiator::new(Purpose::Unlock, a, &mut OsRng)?;
    let offer = Offer::from_qr(&init.offer().to_qr())?;
    let (response, pending) = Responder::respond(&offer, b, b_allows, &mut OsRng)?;
    let (finish, sa) = init.finish(a, &response, a_allows, &mut OsRng)?;
    Ok((sa, pending.complete(&finish)?))
}

/// Another device's P-256 identity with an ML-DSA key of its own: what
/// someone who can break P-256 could make of a pinned device.
struct Split<'a>(&'a SoftwareIdentity, PqIdentity);

impl IdentityKey for Split<'_> {
    fn public_key(&self) -> vulti_core::Result<PublicKey> {
        self.0.public_key()
    }
    fn sign(&self, m: &[u8]) -> vulti_core::Result<Vec<u8>> {
        self.0.sign(m)
    }
    fn pq(&self) -> vulti_core::Result<Option<PqIdentity>> {
        Ok(Some(self.1.clone()))
    }
}

#[test]
fn a_hybrid_device_makes_a_version_3_offer_the_size_of_version_2() {
    let init = Initiator::new(Purpose::Pair, &id(), &mut OsRng).unwrap();
    assert_eq!(init.offer().version(), 3);
    assert_eq!(init.offer().to_bytes().len(), 116);
    assert_eq!(init.offer().to_qr().len(), 7 + 232);
    let back = Offer::from_qr(&init.offer().to_qr()).unwrap();
    assert_eq!(&back, init.offer());
    assert!(back.pq_identity);
}

#[test]
fn hybrid_pins_open_a_session_with_both_signatures() {
    let (mac, phone) = (id(), id());
    let init = Initiator::new(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    let (response, pending) =
        Responder::respond(init.offer(), &phone, Some(&[pin(&mac)]), &mut OsRng).unwrap();
    // identity, ephemeral, ML-KEM key, ML-DSA key, tag, ML-DSA signature, DER
    assert!(response.len() > 33 + 49 + EK + PUBLIC_LEN + 32 + SIG_LEN);
    let (finish, mut m) = init
        .finish(&mac, &response, Some(&[pin(&phone)]), &mut OsRng)
        .unwrap();
    assert!(finish.len() > CT + PUBLIC_LEN + 32 + SIG_LEN);
    let mut p = pending.complete(&finish).unwrap();
    assert_eq!(m.code, p.code);
    assert_eq!(Pin::of(&m), pin(&phone));
    assert_eq!(Pin::of(&p), pin(&mac));
    let c = m.seal(b"hybrid both ways").unwrap();
    assert_eq!(p.open(&c).unwrap(), b"hybrid both ways");
}

#[test]
fn first_pairing_pins_both_halves() {
    let (mac, phone) = (id(), id());
    let (m, p) = connect(&mac, &phone, None, None).unwrap();
    assert_eq!(m.code, p.code);
    assert_eq!(Pin::of(&m), pin(&phone));
    assert_eq!(Pin::of(&p), pin(&mac));
}

#[test]
fn a_broken_p256_key_is_not_enough_against_a_hybrid_pin() {
    let (mac, phone) = (id(), id());
    let (mac_pin, phone_pin) = ([pin(&mac)], [pin(&phone)]);

    // Someone with the phone's P-256 private key answers the Mac.
    let fake_phone = Split(&phone, PqIdentity::generate(&mut OsRng));
    assert!(matches!(
        connect(&mac, &fake_phone, Some(&phone_pin), Some(&mac_pin)),
        Err(Error::UnknownDevice)
    ));
    // ... or shows a QR to the phone as the Mac.
    let fake_mac = Split(&mac, PqIdentity::generate(&mut OsRng));
    assert!(matches!(
        connect(&fake_mac, &phone, Some(&phone_pin), Some(&mac_pin)),
        Err(Error::UnknownDevice)
    ));
}

#[test]
fn the_right_ml_dsa_key_without_its_signature_fails() {
    // The pinned ML-DSA key copied into the message, signed with another.
    let (mac, phone) = (id(), id());
    let init = Initiator::new(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    let liar = Split(&phone, PqIdentity::generate(&mut OsRng));
    let (mut response, _) =
        Responder::respond(init.offer(), &liar, Some(&[pin(&mac)]), &mut OsRng).unwrap();
    let at = 33 + 49 + EK;
    response[at..at + PUBLIC_LEN].copy_from_slice(&pin(&phone).pq.unwrap().0);
    assert!(init
        .finish(&mac, &response, Some(&[pin(&phone)]), &mut OsRng)
        .is_err());
}

#[test]
fn a_hybrid_pinned_peer_is_refused_below_version_3() {
    let (mac, phone) = (id(), id());
    // A version 2 offer (no ML-DSA key) claiming the Mac.
    let mac_ec_only = Split2(&mac);
    let init = Initiator::new(Purpose::Unlock, &mac_ec_only, &mut OsRng).unwrap();
    assert_eq!(init.offer().version(), 2);
    assert!(matches!(
        Responder::respond(init.offer(), &phone, Some(&[pin(&mac)]), &mut OsRng),
        Err(Error::UnknownDevice)
    ));
    // A version 1 offer likewise.
    let init = Initiator::new_v1(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    assert!(matches!(
        Responder::respond(init.offer(), &phone, Some(&[pin(&mac)]), &mut OsRng),
        Err(Error::UnknownDevice)
    ));
    // The initiator's side: a version 2 answer from a peer pinned hybrid.
    let init = Initiator::new(Purpose::Unlock, &mac_ec_only, &mut OsRng).unwrap();
    let phone_ec_only = Split2(&phone);
    let (response, _) = Responder::respond(init.offer(), &phone_ec_only, None, &mut OsRng).unwrap();
    assert!(matches!(
        init.finish(&mac_ec_only, &response, Some(&[pin(&phone)]), &mut OsRng),
        Err(Error::UnknownDevice)
    ));
}

/// A device's P-256 key alone, as a build before step 3 has it.
struct Split2<'a>(&'a SoftwareIdentity);

impl IdentityKey for Split2<'_> {
    fn public_key(&self) -> vulti_core::Result<PublicKey> {
        self.0.public_key()
    }
    fn sign(&self, m: &[u8]) -> vulti_core::Result<Vec<u8>> {
        self.0.sign(m)
    }
}

#[test]
fn a_p256_pin_still_links_and_learns_the_ml_dsa_key() {
    // Devices paired before step 3, now both on hybrid identities.
    let (mac, phone) = (id(), id());
    let legacy = |i: &SoftwareIdentity| [Pin::legacy(i.public_key().unwrap())];
    let (m, p) = connect(&mac, &phone, Some(&legacy(&phone)), Some(&legacy(&mac))).unwrap();
    assert_eq!(Pin::of(&m), pin(&phone), "the Mac can upgrade its pin");
    assert_eq!(Pin::of(&p), pin(&mac), "the phone can upgrade its pin");

    // A build from before step 3 (P-256 only, version 2 codes) still links
    // with an updated device that pins it by P-256.
    let old = Split2(&phone);
    let (o, m) = connect(&old, &mac, Some(&legacy(&mac)), Some(&legacy(&phone))).unwrap();
    assert_eq!((o.peer_pq.is_none(), m.peer_pq.is_none()), (true, true));
}

#[test]
fn a_version_3_offer_cannot_be_downgraded_in_transit() {
    let (mac, phone) = (id(), id());
    let init = Initiator::new(Purpose::Sync, &mac, &mut OsRng).unwrap();
    let mut bytes = init.offer().to_bytes();
    bytes[0] = 2;
    let downgraded = Offer::from_bytes(&bytes).unwrap();
    // A P-256 pin (before step 3) answers it as version 2 ...
    let (response, _) = Responder::respond(
        &downgraded,
        &phone,
        Some(&[Pin::legacy(mac.public_key().unwrap())]),
        &mut OsRng,
    )
    .unwrap();
    // ... and the Mac, which made version 3, refuses the answer.
    assert!(init.finish(&mac, &response, None, &mut OsRng).is_err());
}

#[test]
fn tampering_with_the_ml_dsa_parts_fails() {
    let (mac, phone) = (id(), id());
    let base = 33 + 49 + EK;
    for i in [
        base,
        base + PUBLIC_LEN - 1,
        base + PUBLIC_LEN + 40,
        base + PUBLIC_LEN + 32 + 9,
    ] {
        let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
        let (mut response, _) = Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
        response[i] ^= 1;
        assert!(
            init.finish(&mac, &response, None, &mut OsRng).is_err(),
            "response byte {i}"
        );
    }
    for i in [
        CT,
        CT + PUBLIC_LEN - 1,
        CT + PUBLIC_LEN + 3,
        CT + PUBLIC_LEN + 32 + 9,
    ] {
        let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
        let (response, pending) =
            Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
        let (mut finish, _) = init.finish(&mac, &response, None, &mut OsRng).unwrap();
        finish[i] ^= 1;
        assert!(pending.complete(&finish).is_err(), "finish byte {i}");
    }
}

#[test]
fn an_ml_dsa_signature_is_bound_to_vulti() {
    // The FIPS 204 context: a signature over the same bytes under another
    // context, or another key, does not verify.
    let a = PqIdentity::generate(&mut OsRng);
    let sig = a.sign(b"message", &mut OsRng).unwrap();
    assert!(a.public().verify(b"message", &sig).is_ok());
    assert!(a.public().verify(b"other", &sig).is_err());
    assert!(PqIdentity::generate(&mut OsRng)
        .public()
        .verify(b"message", &sig)
        .is_err());
    assert_eq!(PqIdentity::from_seed(*a.seed()).public(), a.public());
}

/// libcrux against RustCrypto's independent ML-DSA-65: the same seed gives
/// the same public key, the deterministic variant the same signature, and
/// each verifies the other's, under Vulti's context string.
#[test]
fn libcrux_ml_dsa_agrees_with_an_independent_implementation() {
    use libcrux_ml_dsa::ml_dsa_65;
    use ml_dsa::{Keypair, MlDsa65, SigningKey};
    use rand_core::Rng as _;

    const CONTEXT: &[u8] = b"vulti/id/v3";
    for _ in 0..8 {
        let mut seed = [0u8; 32];
        OsRng.fill_bytes(&mut seed);
        let mut msg = vec![0u8; 1 + (OsRng.next_u32() % 200) as usize];
        OsRng.fill_bytes(&mut msg);

        let ours = ml_dsa_65::generate_key_pair(seed);
        let theirs = SigningKey::<MlDsa65>::from_seed(&seed.into());
        let vk = theirs.verifying_key();
        assert_eq!(ours.verification_key.as_slice(), vk.encode().as_slice());
        assert_eq!(
            PqIdentity::from_seed(seed).public().0.as_slice(),
            vk.encode().as_slice()
        );

        let det = ml_dsa_65::sign(&ours.signing_key, &msg, CONTEXT, [0u8; 32]).unwrap();
        let det2 = theirs
            .expanded_key()
            .sign_deterministic(&msg, CONTEXT)
            .unwrap();
        assert_eq!(det.as_slice(), det2.encode().as_slice());

        // A hedged signature from the app's code, checked by RustCrypto.
        let hedged = PqIdentity::from_seed(seed).sign(&msg, &mut OsRng).unwrap();
        let sig =
            ml_dsa::Signature::<MlDsa65>::decode(hedged.as_slice().try_into().unwrap()).unwrap();
        assert!(vk.verify_with_context(&msg, CONTEXT, &sig));
        assert!(!vk.verify_with_context(&msg, b"another context", &sig));
    }
}
