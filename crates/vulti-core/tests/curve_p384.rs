//! The threshold vault key on P-384 (docs/PQ-HYBRID.md 3.1): DKG, unlock and
//! reshare run unchanged on the second curve.

use p384::elliptic_curve::Field;
use p384::{NistP384, ProjectivePoint, PublicKey, Scalar};
use std::collections::BTreeMap;
use vulti_core::error::Error;
use vulti_core::rng::OsRng;
use vulti_core::sharing::{
    dkg_deal_on, dkg_finalize, reshare_deal, reshare_finalize, DealerSecret, Dealing, KeyShare,
};
use vulti_core::unlock::{combine, partial_unlock};

type Share = KeyShare<NistP384>;
const CTX: &[u8] = b"p384-test";

fn dkg(members: &[u8]) -> Vec<Share> {
    let dealt: Vec<(DealerSecret<NistP384>, Dealing<NistP384>)> = members
        .iter()
        .map(|&m| dkg_deal_on::<NistP384>(m, 2, CTX, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(members)
                .map(|((s, _), &d)| (d, s.share_for(me).unwrap()))
                .collect();
            dkg_finalize(me, 2, members, CTX, &dealings, &shares).unwrap()
        })
        .collect()
}

fn reshare(dealers: &[&Share], members: &[u8]) -> BTreeMap<u8, Share> {
    let participants: Vec<u8> = dealers.iter().map(|s| s.id).collect();
    let dealt: Vec<_> = dealers
        .iter()
        .map(|s| reshare_deal(s, &participants, 2, &mut OsRng).unwrap())
        .collect();
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    members
        .iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .zip(&participants)
                .map(|((s, _), &d)| (d, s.share_for(me).unwrap()))
                .collect();
            let share = reshare_finalize(
                me,
                &dealers[0].public,
                &participants,
                2,
                members,
                &dealings,
                &shares,
            )
            .unwrap();
            (me, share)
        })
        .collect()
}

/// A challenge `R = r·G` and the point `r·P` a correct unlock must give.
fn challenge(group_public: &PublicKey) -> (PublicKey, PublicKey) {
    let r = Scalar::random(&mut OsRng);
    let ch = PublicKey::from_affine((ProjectivePoint::GENERATOR * r).to_affine()).unwrap();
    let want = PublicKey::from_affine((group_public.to_projective() * r).to_affine()).unwrap();
    (ch, want)
}

fn open(shares: &[&Share], ch: &PublicKey) -> vulti_core::Result<PublicKey> {
    let partials: Vec<_> = shares
        .iter()
        .map(|s| partial_unlock(*s, ch, &mut OsRng).unwrap())
        .collect();
    combine(&shares[0].public, ch, &partials)
}

#[test]
fn dkg_on_p384_agrees_and_any_two_devices_unlock() {
    let shares = dkg(&[1, 2, 3]);
    let p = shares[0].public.group_public;
    assert!(shares.iter().all(|s| s.public.group_public == p));
    let (ch, want) = challenge(&p);
    for (a, b) in [(0, 1), (0, 2), (1, 2), (2, 0)] {
        assert_eq!(open(&[&shares[a], &shares[b]], &ch).unwrap(), want);
    }
}

#[test]
fn one_p384_device_cannot_unlock() {
    let shares = dkg(&[1, 2, 3]);
    let (ch, _) = challenge(&shares[0].public.group_public);
    assert!(matches!(
        open(&[&shares[0]], &ch),
        Err(Error::NotEnoughDevices { need: 2, have: 1 })
    ));
}

#[test]
fn a_forged_p384_partial_is_rejected() {
    let shares = dkg(&[1, 2, 3]);
    let (ch, _) = challenge(&shares[0].public.group_public);
    let good = partial_unlock(&shares[0], &ch, &mut OsRng).unwrap();
    let mut forged = partial_unlock(&shares[1], &ch, &mut OsRng).unwrap();
    forged.point = PublicKey::from_affine(
        (forged.point.to_projective() + forged.point.to_projective()).to_affine(),
    )
    .unwrap();
    assert!(matches!(
        combine(&shares[0].public, &ch, &[good, forged]),
        Err(Error::BadPartial(2))
    ));
}

#[test]
fn a_p384_dealing_from_another_setup_is_refused() {
    let (_, dealing) = dkg_deal_on::<NistP384>(1, 2, b"another setup", &mut OsRng).unwrap();
    let (s2, d2) = dkg_deal_on::<NistP384>(2, 2, CTX, &mut OsRng).unwrap();
    let shares = BTreeMap::from([(1u8, Scalar::ONE), (2u8, s2.share_for(1).unwrap())]);
    assert!(matches!(
        dkg_finalize(1, 2, &[1, 2], CTX, &[dealing, d2], &shares),
        Err(Error::BadDealing(1))
    ));
}

#[test]
fn a_p384_reshare_keeps_the_key_and_kills_the_lost_share() {
    let old = dkg(&[1, 2, 3]);
    let new = reshare(&[&old[0], &old[1]], &[1, 2, 3]);
    let p = old[0].public.group_public;
    assert!(new
        .values()
        .all(|s| s.public.group_public == p && s.public.epoch == 1));
    let (ch, want) = challenge(&p);
    assert_eq!(open(&[&new[&1], &new[&3]], &ch).unwrap(), want);

    // The lost device's old share against the new public shares.
    let stale = partial_unlock(&old[2], &ch, &mut OsRng).unwrap();
    let fresh = partial_unlock(&new[&1], &ch, &mut OsRng).unwrap();
    assert!(matches!(
        combine(&new[&1].public, &ch, &[fresh, stale]),
        Err(Error::EpochMismatch)
    ));
}

#[test]
fn a_p384_key_share_round_trips_through_json() {
    let shares = dkg(&[1, 2, 3]);
    let json = serde_json::to_string(&shares[0]).unwrap();
    let back: Share = serde_json::from_str(&json).unwrap();
    assert_eq!(back.id, 1);
    assert_eq!(back.public.group_public, shares[0].public.group_public);
    let (ch, want) = challenge(&back.public.group_public);
    assert_eq!(open(&[&back, &shares[1]], &ch).unwrap(), want);

    // A dealing on another curve does not load as a P-384 one.
    let p256_share = &vulti_core::sharing::dkg_deal_on::<p256::NistP256>(1, 2, CTX, &mut OsRng)
        .unwrap()
        .1;
    let p256_json = serde_json::to_string(p256_share).unwrap();
    assert!(serde_json::from_str::<Dealing<NistP384>>(&p256_json).is_err());
}
