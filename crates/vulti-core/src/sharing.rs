//! Distributed key generation and resharing for the threshold vault key.
//!
//! Both are built from one step, a *dealing*: a device picks a polynomial of
//! degree `threshold - 1`, publishes commitments to its coefficients (Feldman
//! VSS) and privately sends each member the polynomial evaluated at that
//! member's id.
//!
//! * DKG: every member deals a random polynomial. The vault secret is the sum
//!   of the constant terms, which no single device ever learns.
//! * Reshare: `threshold` current holders each deal a polynomial whose constant
//!   term is their Lagrange-weighted share. The constants still sum to the
//!   same secret, so the vault public key is unchanged, but every old share
//!   (including a lost device's) is useless against the new ones.
//!
//! Transport is out of scope here: shares MUST be sent over a channel that is
//! encrypted and authenticated to the recipient device's pairing key.

use crate::error::{Error, Result};
use crate::group::{check_ids, id_scalar, lagrange_at_zero, DeviceId, VaultCurve};
use p256::elliptic_curve::group::Group;
use p256::elliptic_curve::Field;
use p256::NistP256;
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use zeroize::Zeroize;

const POK_DST: &[u8] = b"vulti/dkg-pok/v1";

/// Schnorr proof of knowledge of a dealer's constant term (blocks rogue-key
/// attacks during DKG).
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(bound = "")]
pub struct SchnorrProof<C: VaultCurve = NistP256> {
    pub r: C::Public,
    pub s: C::Scalar,
}

/// Public part of a dealing, broadcast to every member.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(bound = "")]
pub struct Dealing<C: VaultCurve = NistP256> {
    pub dealer: DeviceId,
    /// Commitments to the polynomial coefficients, constant term first.
    pub commitments: Vec<C::Public>,
    /// Present for DKG dealings, absent for reshare dealings.
    pub proof: Option<SchnorrProof<C>>,
}

/// Private part of a dealing. Kept by the dealer until shares are sent.
pub struct DealerSecret<C: VaultCurve = NistP256> {
    coeffs: Vec<C::Scalar>,
}

impl<C: VaultCurve> DealerSecret<C> {
    /// The share to send privately to `recipient`.
    pub fn share_for(&self, recipient: DeviceId) -> Result<C::Scalar> {
        let x = id_scalar::<C>(recipient)?;
        Ok(self
            .coeffs
            .iter()
            .rev()
            .fold(C::Scalar::ZERO, |acc, c| acc * x + c))
    }
}

impl<C: VaultCurve> Drop for DealerSecret<C> {
    fn drop(&mut self) {
        self.coeffs.iter_mut().for_each(|c| c.zeroize());
    }
}

/// Public description of the current sharing. Safe to store and sync.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(bound = "")]
pub struct PublicShares<C: VaultCurve = NistP256> {
    /// Incremented on every reshare. Shares from different epochs don't mix.
    pub epoch: u32,
    pub threshold: u8,
    /// The vault's threshold public key. Stable across reshares.
    pub group_public: C::Public,
    /// `share_i * G` for every member, used to verify partial unlocks.
    pub verification_shares: BTreeMap<DeviceId, C::Public>,
}

/// One device's share of the vault key. Store in the hardware-backed keychain.
#[derive(Clone, Serialize, Deserialize)]
#[serde(bound = "")]
pub struct KeyShare<C: VaultCurve = NistP256> {
    pub id: DeviceId,
    pub(crate) secret: C::Scalar,
    pub public: PublicShares<C>,
    /// The emergency key's share, sealed under the key hidden in its
    /// picture (docs/SPEC.md 6.18, "The hidden picture key"): kept with
    /// this share so that this device and the picture open the vault. Set
    /// by an export; a reshare makes a share without it, as the key no
    /// longer opens anything.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sealed_key: Option<Vec<u8>>,
    /// A version 3 vault: this member's share `k_j` of the Shamir key `k`
    /// (docs/PQ-HYBRID.md 5.3, [`crate::pq_share`]). Goes wherever the
    /// share goes; never published. None in a version 1 vault.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pq: Option<p256::Scalar>,
}

impl<C: VaultCurve> Drop for KeyShare<C> {
    fn drop(&mut self) {
        self.secret.zeroize();
        if let Some(k) = self.pq.as_mut() {
            k.zeroize();
        }
    }
}

impl<C: VaultCurve> KeyShare<C> {
    /// This share with `k_j` beside it (a version 3 vault).
    pub fn with_pq(mut self, k: p256::Scalar) -> Self {
        self.pq = Some(k);
        self
    }
}

#[allow(clippy::type_complexity)]
fn deal<C: VaultCurve>(
    dealer: DeviceId,
    constant: C::Scalar,
    threshold: u8,
    rng: &mut impl CryptoRngCore,
) -> Result<(DealerSecret<C>, Vec<C::Public>)> {
    id_scalar::<C>(dealer)?;
    if threshold < 2 {
        return Err(Error::BadThreshold);
    }
    let mut coeffs = vec![constant];
    for _ in 1..threshold {
        coeffs.push(C::Scalar::random(&mut *rng));
    }
    let commitments = coeffs
        .iter()
        .map(|c| C::public(C::Point::generator() * c))
        .collect::<Result<Vec<_>>>()?;
    Ok((DealerSecret { coeffs }, commitments))
}

fn pok_challenge<C: VaultCurve>(
    context: &[u8],
    dealer: DeviceId,
    c0: &C::Public,
    r: &C::Public,
) -> C::Scalar {
    C::hash_to_scalar(
        POK_DST,
        &[context, &[dealer], &C::encode(c0), &C::encode(r)],
    )
}

/// Evaluate a committed polynomial "in the exponent" at `at`.
fn eval_commitments<C: VaultCurve>(commitments: &[C::Public], at: DeviceId) -> Result<C::Point> {
    let x = id_scalar::<C>(at)?;
    Ok(commitments
        .iter()
        .rev()
        .fold(C::Point::identity(), |acc, c| acc * x + C::point(c)))
}

/// DKG step 1: create this device's dealing. `context` must be unique to this
/// vault setup session (e.g. a random session id shown in the pairing QR).
pub fn dkg_deal(
    dealer: DeviceId,
    threshold: u8,
    context: &[u8],
    rng: &mut impl CryptoRngCore,
) -> Result<(DealerSecret, Dealing)> {
    dkg_deal_on::<NistP256>(dealer, threshold, context, rng)
}

/// A trusted dealer (docs/PQ-HYBRID.md 5.4): an unlocked device, which
/// already holds the vault secret, picks a new threshold key and deals every
/// member its share at epoch `epoch`. Used by the one-shot migration of a
/// version 1 vault to version 3. Shares in `members` order.
pub fn deal_trusted<C: VaultCurve>(
    members: &[DeviceId],
    threshold: u8,
    epoch: u32,
    rng: &mut impl CryptoRngCore,
) -> Result<Vec<KeyShare<C>>> {
    check_ids(members)?;
    if threshold < 2 || threshold as usize > members.len() {
        return Err(Error::BadThreshold);
    }
    let dealer = members[0];
    let (secret, commitments) = deal::<C>(dealer, C::Scalar::random(&mut *rng), threshold, rng)?;
    let verification_shares = members
        .iter()
        .map(|&m| Ok((m, C::public(eval_commitments::<C>(&commitments, m)?)?)))
        .collect::<Result<BTreeMap<_, _>>>()?;
    let public = PublicShares {
        epoch,
        threshold,
        group_public: commitments[0],
        verification_shares,
    };
    members
        .iter()
        .map(|&m| {
            Ok(KeyShare {
                id: m,
                secret: secret.share_for(m)?,
                public: public.clone(),
                sealed_key: None,
                pq: None,
            })
        })
        .collect()
}

/// [`dkg_deal`] on a chosen curve.
#[allow(clippy::type_complexity)]
pub fn dkg_deal_on<C: VaultCurve>(
    dealer: DeviceId,
    threshold: u8,
    context: &[u8],
    rng: &mut impl CryptoRngCore,
) -> Result<(DealerSecret<C>, Dealing<C>)> {
    let constant = C::Scalar::random(&mut *rng);
    let (secret, commitments) = deal::<C>(dealer, constant, threshold, rng)?;
    let k = C::Scalar::random(&mut *rng);
    let r = C::public(C::Point::generator() * k)?;
    let c = pok_challenge::<C>(context, dealer, &commitments[0], &r);
    let proof = SchnorrProof {
        r,
        s: k + c * constant,
    };
    Ok((
        secret,
        Dealing {
            dealer,
            commitments,
            proof: Some(proof),
        },
    ))
}

struct Collected<C: VaultCurve> {
    secret: C::Scalar,
    constants: C::Point,
    verification_shares: BTreeMap<DeviceId, C::Public>,
}

/// Shared tail of DKG and reshare: check every dealer's share for `me`
/// against its commitments, then sum.
fn collect<C: VaultCurve>(
    me: DeviceId,
    threshold: u8,
    dealers: &[DeviceId],
    members: &[DeviceId],
    dealings: &[Dealing<C>],
    shares_for_me: &BTreeMap<DeviceId, C::Scalar>,
) -> Result<Collected<C>> {
    check_ids(dealers)?;
    check_ids(members)?;
    if threshold < 2 || (threshold as usize) > members.len() || !members.contains(&me) {
        return Err(Error::BadThreshold);
    }
    let mut secret = C::Scalar::ZERO;
    let mut constants = C::Point::identity();
    let mut vs: BTreeMap<DeviceId, C::Point> =
        members.iter().map(|m| (*m, C::Point::identity())).collect();
    for &d in dealers {
        let mut found = dealings.iter().filter(|x| x.dealer == d);
        let dealing = found.next().ok_or(Error::Missing(d))?;
        if found.next().is_some() || dealing.commitments.len() != threshold as usize {
            return Err(Error::BadDealing(d));
        }
        let share = shares_for_me.get(&d).ok_or(Error::Missing(d))?;
        if C::Point::generator() * share != eval_commitments::<C>(&dealing.commitments, me)? {
            return Err(Error::BadShare(d));
        }
        secret += share;
        constants += C::point(&dealing.commitments[0]);
        for (m, acc) in vs.iter_mut() {
            *acc += eval_commitments::<C>(&dealing.commitments, *m)?;
        }
    }
    let verification_shares = vs
        .into_iter()
        .map(|(m, p)| Ok((m, C::public(p)?)))
        .collect::<Result<BTreeMap<_, _>>>()?;
    Ok(Collected {
        secret,
        constants,
        verification_shares,
    })
}

/// DKG step 2: after receiving every member's dealing (including our own) and
/// the private shares addressed to us, derive our key share.
pub fn dkg_finalize<C: VaultCurve>(
    me: DeviceId,
    threshold: u8,
    members: &[DeviceId],
    context: &[u8],
    dealings: &[Dealing<C>],
    shares_for_me: &BTreeMap<DeviceId, C::Scalar>,
) -> Result<KeyShare<C>> {
    for d in dealings {
        let proof = d.proof.as_ref().ok_or(Error::BadDealing(d.dealer))?;
        let c0 = d.commitments.first().ok_or(Error::BadDealing(d.dealer))?;
        let c = pok_challenge::<C>(context, d.dealer, c0, &proof.r);
        if C::Point::generator() * proof.s != C::point(&proof.r) + C::point(c0) * c {
            return Err(Error::BadDealing(d.dealer));
        }
    }
    let got = collect(me, threshold, members, members, dealings, shares_for_me)?;
    Ok(KeyShare {
        id: me,
        secret: got.secret,
        sealed_key: None,
        pq: None,
        public: PublicShares {
            epoch: 0,
            threshold,
            group_public: C::public(got.constants)?,
            verification_shares: got.verification_shares,
        },
    })
}

/// Reshare step 1, run by each of the `participants` (current holders taking
/// part; at least `threshold` of them, and all must use the same list).
#[allow(clippy::type_complexity)]
pub fn reshare_deal<C: VaultCurve>(
    old: &KeyShare<C>,
    participants: &[DeviceId],
    new_threshold: u8,
    rng: &mut impl CryptoRngCore,
) -> Result<(DealerSecret<C>, Dealing<C>)> {
    if participants.len() < old.public.threshold as usize {
        return Err(Error::NotEnoughDevices {
            need: old.public.threshold as usize,
            have: participants.len(),
        });
    }
    let weighted = lagrange_at_zero::<C>(old.id, participants)? * old.secret;
    let (secret, commitments) = deal::<C>(old.id, weighted, new_threshold, rng)?;
    Ok((
        secret,
        Dealing {
            dealer: old.id,
            commitments,
            proof: None,
        },
    ))
}

/// Reshare step 2, run by every member of the new set (continuing devices and
/// the replacement device alike). `old_public` must come from a trusted
/// source: a continuing device already has it; a new device must confirm the
/// vault public key out of band (e.g. the pairing QR).
pub fn reshare_finalize<C: VaultCurve>(
    me: DeviceId,
    old_public: &PublicShares<C>,
    participants: &[DeviceId],
    new_threshold: u8,
    new_members: &[DeviceId],
    dealings: &[Dealing<C>],
    shares_for_me: &BTreeMap<DeviceId, C::Scalar>,
) -> Result<KeyShare<C>> {
    if participants.len() < old_public.threshold as usize {
        return Err(Error::NotEnoughDevices {
            need: old_public.threshold as usize,
            have: participants.len(),
        });
    }
    // Each dealer must have dealt exactly its Lagrange-weighted old share.
    for &p in participants {
        let dealing = dealings
            .iter()
            .find(|d| d.dealer == p)
            .ok_or(Error::Missing(p))?;
        let old_vs = old_public
            .verification_shares
            .get(&p)
            .ok_or(Error::BadDealing(p))?;
        let expected = C::point(old_vs) * lagrange_at_zero::<C>(p, participants)?;
        let c0 = dealing.commitments.first().ok_or(Error::BadDealing(p))?;
        if C::point(c0) != expected {
            return Err(Error::BadDealing(p));
        }
    }
    let got = collect(
        me,
        new_threshold,
        participants,
        new_members,
        dealings,
        shares_for_me,
    )?;
    if got.constants != C::point(&old_public.group_public) {
        return Err(Error::GroupKeyChanged);
    }
    Ok(KeyShare {
        id: me,
        secret: got.secret,
        sealed_key: None,
        pq: None,
        public: PublicShares {
            epoch: old_public.epoch + 1,
            threshold: new_threshold,
            group_public: old_public.group_public,
            verification_shares: got.verification_shares,
        },
    })
}
