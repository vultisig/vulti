//! The hybrid handshake, version 2 (docs/PQ-HYBRID.md 6): P-384 ECDH and
//! ML-KEM-768 under the QR secret; version 1 offers still answered. Run with
//! P-256-only identities, as devices paired before step 3 (version 3 is in
//! `pairing_v3.rs`).

use vulti_core::rng::OsRng;
use vulti_core::pairing::{
    Ephemeral, IdentityKey, Initiator, Offer, Pin, Purpose, Responder, Session, SoftwareIdentity,
};
use vulti_core::Error;

const EK: usize = 1184;
const CT: usize = 1088;

fn id() -> SoftwareIdentity {
    SoftwareIdentity::generate_p256_only(&mut OsRng)
}

fn talk(a: &mut Session, b: &mut Session) {
    let c = a.seal(b"over the hybrid session").unwrap();
    assert_eq!(b.open(&c).unwrap(), b"over the hybrid session");
    let c = b.seal(b"and back").unwrap();
    assert_eq!(a.open(&c).unwrap(), b"and back");
}

#[test]
fn a_new_offer_is_version_2_and_opens_a_session() {
    let (mac, phone) = (id(), id());
    let init = Initiator::new(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    assert_eq!(init.offer().version(), 2);
    assert!(matches!(init.offer().ephemeral, Ephemeral::P384(_)));
    let qr = init.offer().to_qr();
    let offer = Offer::from_qr(&qr).unwrap();
    assert_eq!(&offer, init.offer());

    let mac_pk = [Pin::legacy(mac.public_key().unwrap())];
    let phone_pk = [Pin::legacy(phone.public_key().unwrap())];
    let (response, pending) =
        Responder::respond(&offer, &phone, Some(&mac_pk), &mut OsRng).unwrap();
    // identity, P-384 ephemeral, ML-KEM key, tag, DER signature
    assert!(response.len() > 33 + 49 + EK + 32);
    let (finish, mut m) = init
        .finish(&mac, &response, Some(&phone_pk), &mut OsRng)
        .unwrap();
    assert!(finish.len() > CT + 32);
    let mut p = pending.complete(&finish).unwrap();
    assert_eq!(m.code, p.code);
    assert_eq!(m.peer, phone_pk[0].ec);
    assert_eq!(p.peer, mac_pk[0].ec);
    assert_eq!((m.peer_pq.is_none(), p.peer_pq.is_none()), (true, true));
    talk(&mut m, &mut p);
}

#[test]
fn a_version_1_offer_from_an_older_build_is_still_answered() {
    let (old, new) = (id(), id());
    let init = Initiator::new_v1(Purpose::Sync, &old, &mut OsRng).unwrap();
    assert_eq!(init.offer().version(), 1);
    let qr = init.offer().to_qr();
    assert_eq!(qr.len(), 7 + 200);
    let offer = Offer::from_qr(&qr).unwrap();
    let (response, pending) = Responder::respond(&offer, &new, None, &mut OsRng).unwrap();
    // identity, P-256 ephemeral, tag and a DER signature (at most 72): no
    // ML-KEM key in a version 1 answer.
    assert!(response.len() <= 66 + 32 + 72);
    let (finish, mut a) = init.finish(&old, &response, None, &mut OsRng).unwrap();
    let mut b = pending.complete(&finish).unwrap();
    talk(&mut a, &mut b);
}

#[test]
fn a_version_2_offer_cannot_be_downgraded_in_transit() {
    // Someone on the network rewrites the Mac's version 2 offer as a
    // version 1 offer with an ephemeral of their own; the phone answers it.
    let (mac, phone, mitm) = (id(), id(), id());
    let init = Initiator::new(Purpose::Sync, &mac, &mut OsRng).unwrap();
    let theirs = Initiator::new_v1(Purpose::Sync, &mitm, &mut OsRng).unwrap();
    let mut downgraded = init.offer().clone();
    downgraded.ephemeral = theirs.offer().ephemeral;
    assert_eq!(downgraded.version(), 1);
    let mac_pk = [Pin::legacy(mac.public_key().unwrap())];
    let phone_pk = [Pin::legacy(phone.public_key().unwrap())];
    let (response, _) = Responder::respond(&downgraded, &phone, Some(&mac_pk), &mut OsRng).unwrap();
    // The Mac still expects version 2 and refuses.
    assert!(init
        .finish(&mac, &response, Some(&phone_pk), &mut OsRng)
        .is_err());
}

#[test]
fn tampering_with_any_part_of_a_version_2_response_fails() {
    let (mac, phone) = (id(), id());
    // identity, ephemeral, ML-KEM key (start, middle, end), tag, signature
    for i in [
        0,
        40,
        33 + 49,
        33 + 49 + EK / 2,
        33 + 49 + EK - 1,
        33 + 49 + EK + 5,
        33 + 49 + EK + 40,
    ] {
        let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
        let (mut response, _) = Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
        response[i] ^= 1;
        assert!(
            init.finish(&mac, &response, None, &mut OsRng).is_err(),
            "byte {i}"
        );
    }
}

#[test]
fn tampering_with_any_part_of_a_version_2_finish_fails() {
    let (mac, phone) = (id(), id());
    for i in [0, CT / 2, CT - 1, CT + 3, CT + 40] {
        let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
        let (response, pending) =
            Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
        let (mut finish, _) = init.finish(&mac, &response, None, &mut OsRng).unwrap();
        finish[i] ^= 1;
        assert!(pending.complete(&finish).is_err(), "byte {i}");
    }
}

#[test]
fn a_kem_ciphertext_from_another_session_fails() {
    // The session keys need the ML-KEM secret: the right tag and signature
    // with another session's ciphertext do not open.
    let (mac, phone) = (id(), id());
    let init = Initiator::new(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    let (response, pending) = Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
    let (mut finish, _) = init.finish(&mac, &response, None, &mut OsRng).unwrap();

    let other = Initiator::new(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    let (other_response, _) = Responder::respond(other.offer(), &phone, None, &mut OsRng).unwrap();
    let (other_finish, _) = other
        .finish(&mac, &other_response, None, &mut OsRng)
        .unwrap();
    finish[..CT].copy_from_slice(&other_finish[..CT]);
    assert!(matches!(
        pending.complete(&finish),
        Err(Error::HandshakeFailed)
    ));
}

#[test]
fn a_version_2_offer_of_the_wrong_length_or_curve_is_refused() {
    let init = Initiator::new(Purpose::Pair, &id(), &mut OsRng).unwrap();
    let bytes = init.offer().to_bytes();
    assert_eq!(bytes.len(), 116);
    assert_eq!(Offer::from_bytes(&bytes[..115]), Err(Error::Malformed));
    let mut v4 = bytes.clone();
    v4[0] = 4;
    assert_eq!(Offer::from_bytes(&v4), Err(Error::Malformed));
    // A version 1 length with the version 2 byte.
    let old = Initiator::new_v1(Purpose::Pair, &id(), &mut OsRng).unwrap();
    let mut mixed = old.offer().to_bytes();
    mixed[0] = 2;
    assert_eq!(Offer::from_bytes(&mixed), Err(Error::Malformed));
}
