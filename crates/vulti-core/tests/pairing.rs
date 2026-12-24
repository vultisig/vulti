use std::collections::BTreeMap;
use vulti_core::pairing::{
    IdentityKey, Initiator, Offer, Pin, Purpose, Responder, Roster, Session, SoftwareIdentity,
};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{dkg_deal, dkg_finalize};
use vulti_core::{Error, PublicKey};

fn id() -> SoftwareIdentity {
    SoftwareIdentity::generate(&mut OsRng)
}

fn connect(
    purpose: Purpose,
    a: &SoftwareIdentity,
    b: &SoftwareIdentity,
    a_allows: Option<&[Pin]>,
    b_allows: Option<&[Pin]>,
) -> vulti_core::Result<(Session, Session)> {
    let init = Initiator::new(purpose, a, &mut OsRng)?;
    // The offer travels as a QR string.
    let offer = Offer::from_qr(&init.offer().to_qr())?;
    let (response, pending) = Responder::respond(&offer, b, b_allows, &mut OsRng)?;
    let (finish, sa) = init.finish(a, &response, a_allows, &mut OsRng)?;
    Ok((sa, pending.complete(&finish)?))
}

#[test]
fn first_pairing_opens_a_two_way_session() {
    let (mac, phone) = (id(), id());
    let (mut m, mut p) = connect(Purpose::Pair, &mac, &phone, None, None).unwrap();
    assert_eq!(m.peer, phone.public_key().unwrap());
    assert_eq!(p.peer, mac.public_key().unwrap());
    assert_eq!(m.code, p.code);
    assert_eq!(m.code.len(), 6);
    assert_eq!(p.purpose, Purpose::Pair);

    let c1 = m.seal(b"hello phone").unwrap();
    let c2 = m.seal(b"second").unwrap();
    assert!(!c1.windows(5).any(|w| w == b"hello"));
    assert_eq!(p.open(&c1).unwrap(), b"hello phone");
    assert_eq!(p.open(&c2).unwrap(), b"second");
    let back = p.seal(b"hello mac").unwrap();
    assert_eq!(m.open(&back).unwrap(), b"hello mac");
}

#[test]
fn replayed_reordered_and_reflected_messages_fail() {
    let (mac, phone) = (id(), id());
    let (mut m, mut p) = connect(Purpose::Unlock, &mac, &phone, None, None).unwrap();
    let c1 = m.seal(b"one").unwrap();
    let c2 = m.seal(b"two").unwrap();
    assert_eq!(p.open(&c2), Err(Error::Decrypt)); // out of order
    assert_eq!(p.open(&c1).unwrap(), b"one");
    assert_eq!(p.open(&c1), Err(Error::Decrypt)); // replay
    assert_eq!(p.open(&c2).unwrap(), b"two"); // session still usable
    let mine = m.seal(b"three").unwrap();
    assert_eq!(m.open(&mine), Err(Error::Decrypt)); // reflected back at sender
}

#[test]
fn qr_round_trips_and_rejects_garbage() {
    let init = Initiator::new(Purpose::Reshare, &id(), &mut OsRng).unwrap();
    let qr = init.offer().to_qr();
    // 116 bytes as hex after the prefix.
    assert!(qr.starts_with("VULTI1:") && qr.len() == 7 + 232);
    assert!(qr
        .bytes()
        .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b == b':'));
    assert_eq!(&Offer::from_qr(&qr).unwrap(), init.offer());
    assert_eq!(
        qr,
        format!("VULTI1:{}", hex::encode_upper(init.offer().to_bytes()))
    );
    // Lower-case digits read as before.
    let lower = format!("VULTI1:{}", qr[7..].to_lowercase());
    assert_eq!(&Offer::from_qr(&lower).unwrap(), init.offer());
    for bad in [
        "",
        "VULTI1:",
        "VULTI1:00FF",
        "https://example.com",
        &qr[..qr.len() - 2],
    ] {
        assert_eq!(Offer::from_qr(bad), Err(Error::Malformed), "{bad}");
    }
}

#[test]
fn pinned_devices_only() {
    let (mac, phone, stranger) = (id(), id(), id());
    let mac_pk = [Pin::from_identity(&mac).unwrap()];
    let phone_pk = [Pin::from_identity(&phone).unwrap()];
    assert!(connect(
        Purpose::Unlock,
        &mac,
        &phone,
        Some(&phone_pk),
        Some(&mac_pk)
    )
    .is_ok());
    // Phone refuses a QR shown by a device it has not pinned.
    assert!(matches!(
        connect(Purpose::Unlock, &stranger, &phone, None, Some(&mac_pk)),
        Err(Error::UnknownDevice)
    ));
    // Mac refuses an answer from a device it has not pinned, even one that
    // saw the QR.
    assert!(matches!(
        connect(Purpose::Unlock, &mac, &stranger, Some(&phone_pk), None),
        Err(Error::UnknownDevice)
    ));
}

/// Claims another device's identity but signs with its own key.
struct Impostor(SoftwareIdentity, PublicKey);
impl IdentityKey for Impostor {
    fn public_key(&self) -> vulti_core::Result<PublicKey> {
        Ok(self.1)
    }
    fn sign(&self, m: &[u8]) -> vulti_core::Result<Vec<u8>> {
        self.0.sign(m)
    }
    fn pq(&self) -> vulti_core::Result<vulti_core::pq_identity::PqIdentity> {
        self.0.pq()
    }
}

#[test]
fn claiming_a_pinned_identity_without_its_key_fails() {
    let (mac, phone) = (id(), id());
    // Pins of the impostors' own ML-DSA keys: the ECDSA signature alone is
    // what fails here.
    let fake_phone = Impostor(id(), phone.public_key().unwrap());
    let fake_mac = Impostor(id(), mac.public_key().unwrap());
    let with_pq_of = |i: &SoftwareIdentity, other: &Impostor| Pin {
        ec: i.public_key().unwrap(),
        pq: other.0.pq().unwrap().public(),
    };
    let mac_pk = [with_pq_of(&mac, &fake_mac)];
    let phone_pk = [with_pq_of(&phone, &fake_phone)];

    // Fake phone answering the Mac's QR.
    let init = Initiator::new(Purpose::Unlock, &mac, &mut OsRng).unwrap();
    let (response, _) =
        Responder::respond(init.offer(), &fake_phone, Some(&mac_pk), &mut OsRng).unwrap();
    assert!(matches!(
        init.finish(&mac, &response, Some(&phone_pk), &mut OsRng),
        Err(Error::HandshakeFailed)
    ));

    // Fake Mac showing a QR to the phone.
    let init = Initiator::new(Purpose::Unlock, &fake_mac, &mut OsRng).unwrap();
    let (response, pending) =
        Responder::respond(init.offer(), &phone, Some(&mac_pk), &mut OsRng).unwrap();
    let real_phone = [Pin::from_identity(&phone).unwrap()];
    let (finish, _) = init
        .finish(&fake_mac, &response, Some(&real_phone), &mut OsRng)
        .unwrap();
    assert!(matches!(
        pending.complete(&finish),
        Err(Error::HandshakeFailed)
    ));
}

#[test]
fn someone_who_did_not_see_the_qr_cannot_pair() {
    let (mac, attacker) = (id(), id());
    let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
    // The attacker learned everything public (session id, keys) from the
    // network, but not the secret that is only in the QR.
    let mut guessed = init.offer().clone();
    guessed.secret = [0u8; 16];
    let (response, _) = Responder::respond(&guessed, &attacker, None, &mut OsRng).unwrap();
    assert!(matches!(
        init.finish(&mac, &response, None, &mut OsRng),
        Err(Error::HandshakeFailed)
    ));
}

#[test]
fn tampering_with_handshake_messages_fails() {
    let (mac, phone) = (id(), id());
    for i in [0usize, 40, 70, 100] {
        let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
        let (mut response, _) = Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
        response[i] ^= 1;
        assert!(
            init.finish(&mac, &response, None, &mut OsRng).is_err(),
            "byte {i}"
        );
    }
    // A response recorded from one session is useless in another.
    let first = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
    let (old_response, _) = Responder::respond(first.offer(), &phone, None, &mut OsRng).unwrap();
    let second = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
    assert!(matches!(
        second.finish(&mac, &old_response, None, &mut OsRng),
        Err(Error::HandshakeFailed)
    ));
    // Changing the purpose in transit (pair → unlock) breaks the keys.
    let init = Initiator::new(Purpose::Pair, &mac, &mut OsRng).unwrap();
    let mut altered = init.offer().clone();
    altered.purpose = Purpose::Unlock;
    let (response, _) = Responder::respond(&altered, &phone, None, &mut OsRng).unwrap();
    assert!(matches!(
        init.finish(&mac, &response, None, &mut OsRng),
        Err(Error::HandshakeFailed)
    ));
}

#[test]
fn roster_fingerprint_detects_a_swapped_device_or_vault_key() {
    let pins: Vec<Pin> = (0..4).map(|_| Pin::from_identity(&id()).unwrap()).collect();
    let roster = Roster {
        devices: BTreeMap::from([
            (1, pins[0].clone()),
            (2, pins[1].clone()),
            (3, pins[2].clone()),
        ]),
    };
    let vault_key = || {
        use p384::elliptic_curve::Generate as _;
        p384::PublicKey::from_secret_scalar(&p384::NonZeroScalar::generate_from_rng(&mut OsRng))
    };
    let (vault, other_vault) = (vault_key(), vault_key());
    let fp = roster.fingerprint(&vault);
    assert_eq!(fp.len(), 9);
    assert_eq!(fp, roster.clone().fingerprint(&vault));
    let mut swapped = roster.clone();
    swapped.devices.insert(3, pins[3].clone());
    assert_ne!(fp, swapped.fingerprint(&vault));
    assert_ne!(fp, roster.fingerprint(&other_vault));
    assert_eq!(roster.id_of(&pins[1].ec), Some(2));
    assert_eq!(roster.id_of(&pins[3].ec), None);
    assert_eq!(roster.peers_of(1), vec![pins[1].clone(), pins[2].clone()]);

    // The ML-DSA key is in the digits too.
    let mut other_pq = roster.clone();
    other_pq.devices.get_mut(&1).unwrap().pq = pins[3].pq.clone();
    assert_ne!(fp, other_pq.fingerprint(&vault));
}

/// The whole first-run flow: pair, share the roster, run vault setup with
/// every private share travelling inside a session.
#[test]
fn vault_setup_over_paired_sessions() {
    let ids = [id(), id(), id()];
    let pks: Vec<Pin> = ids.iter().map(|i| Pin::from_identity(i).unwrap()).collect();
    let roster = Roster {
        devices: BTreeMap::from([
            (1, pks[0].clone()),
            (2, pks[1].clone()),
            (3, pks[2].clone()),
        ]),
    };

    // Mac pairs with phone and backup by QR; phone and backup then connect
    // to each other using the roster as their pin list.
    let mut links: BTreeMap<(u8, u8), Session> = BTreeMap::new();
    for (a, b) in [(1u8, 2u8), (1, 3), (2, 3)] {
        let pinned = a != 1;
        let (sa, sb) = connect(
            Purpose::Pair,
            &ids[a as usize - 1],
            &ids[b as usize - 1],
            pinned.then(|| roster.peers_of(a)).as_deref(),
            pinned.then(|| roster.peers_of(b)).as_deref(),
        )
        .unwrap();
        links.insert((a, b), sa);
        links.insert((b, a), sb);
    }

    let ctx = b"setup";
    let dealt: Vec<_> = (1..=3u8)
        .map(|m| dkg_deal(m, 2, ctx, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let mut vault_keys = vec![];
    for me in 1..=3u8 {
        let mut shares = BTreeMap::<u8, p384::Scalar>::new();
        for dealer in 1..=3u8 {
            let share = dealt[dealer as usize - 1].0.share_for(me).unwrap();
            if dealer == me {
                shares.insert(dealer, share);
                continue;
            }
            let wire = links
                .get_mut(&(dealer, me))
                .unwrap()
                .seal(&serde_json::to_vec(&share).unwrap())
                .unwrap();
            let plain = links.get_mut(&(me, dealer)).unwrap().open(&wire).unwrap();
            shares.insert(dealer, serde_json::from_slice(&plain).unwrap());
        }
        let ks = dkg_finalize(me, 2, &[1, 2, 3], ctx, &dealings, &shares).unwrap();
        vault_keys.push(ks.public.group_public);
    }
    let fps: Vec<String> = vault_keys.iter().map(|v| roster.fingerprint(v)).collect();
    assert!(fps[0] == fps[1] && fps[1] == fps[2]);
}

#[test]
fn a_code_is_drawn_under_the_vulti_org_link_and_read_either_way() {
    use vulti_core::pairing::{qr_link, unlink_qr, QR_LINK};
    let init = Initiator::new(Purpose::Unlock, &id(), &mut OsRng).unwrap();
    let qr = init.offer().to_qr();
    let link = qr_link(&qr);
    assert_eq!(link, format!("https://vulti.org/c#{qr}"));
    assert_eq!(QR_LINK, "https://vulti.org/c#");
    // Scanned as a link, in any case of scheme and host, or as before.
    for text in [
        link.clone(),
        format!("HTTPS://VULTI.ORG/C#{qr}"),
        format!(" http://vulti.org/c#{qr} "),
        qr.clone(),
    ] {
        assert_eq!(unlink_qr(&text), qr);
        assert_eq!(&Offer::from_qr(&text).unwrap(), init.offer(), "{text}");
    }
    // Only Vulti codes go under the link; an emergency key or Wi-Fi code does not.
    assert_eq!(qr_link("VULTIK1:00"), "VULTIK1:00");
    assert_eq!(qr_link("WIFI:S:x;;"), "WIFI:S:x;;");
    // Another site's link is not taken apart.
    assert_eq!(
        unlink_qr(&format!("https://example.com/c#{qr}")),
        format!("https://example.com/c#{qr}")
    );
    assert_eq!(
        Offer::from_qr("https://vulti.org/c#"),
        Err(Error::Malformed)
    );
}

#[test]
fn an_offer_does_not_print_its_secret() {
    let init = Initiator::new(Purpose::Pair, &id(), &mut OsRng).unwrap();
    let mut offer = init.offer().clone();
    offer.secret = [0xA7; 16];
    let shown = format!("{offer:?}");
    assert!(!shown.contains("167, 167"), "{shown}");
    assert!(!shown.to_lowercase().contains("a7a7"), "{shown}");
    assert!(shown.contains("Pair"), "the rest is still shown");
}
