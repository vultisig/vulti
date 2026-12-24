//! Threshold unlock (threshold ECDH).
//!
//! Each member uses its P-384 share to compute a contribution specific
//! to the selected wrapper and proves that calculation. The contributions
//! combine into `x·R` without assembling `x`. The full unlock in
//! [`crate::vault::VaultPublic::unlock`] also reconstructs `k` and uses
//! both results to recover the complete vault secret `m` in memory.
//!
//! A device answering a partial-unlock request is acting as a decryption
//! oracle for the requester. Callers MUST authenticate the requester as a
//! paired device and get user approval (biometrics) before calling
//! [`partial_unlock`].

use crate::error::{Error, Result};
use crate::group::{check_ids, lagrange_at_zero, DeviceId, VaultCurve};
use crate::sharing::{KeyShare, PublicShares};
use p256::elliptic_curve::group::Group;
use p256::elliptic_curve::Field;
use p384::NistP384;
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use zeroize::Zeroize;

const DLEQ_DST: &[u8] = b"vulti/unlock-dleq/v1";

/// Chaum-Pedersen proof that the partial used the device's real share.
#[derive(Clone, Serialize, Deserialize)]
#[serde(bound = "")]
pub struct DleqProof<C: VaultCurve = NistP384> {
    pub a1: C::Public,
    pub a2: C::Public,
    pub s: C::Scalar,
}

/// One device's contribution to an unlock, not tied to a session: its
/// `Debug` shows only whose it is.
#[derive(Clone, Serialize, Deserialize)]
#[serde(bound = "")]
pub struct PartialUnlock<C: VaultCurve = NistP384> {
    pub id: DeviceId,
    pub epoch: u32,
    pub point: C::Public,
    pub proof: DleqProof<C>,
}

impl<C: VaultCurve> std::fmt::Debug for DleqProof<C> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DleqProof").finish_non_exhaustive()
    }
}

impl<C: VaultCurve> std::fmt::Debug for PartialUnlock<C> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PartialUnlock")
            .field("id", &self.id)
            .field("epoch", &self.epoch)
            .finish_non_exhaustive()
    }
}

fn challenge<C: VaultCurve>(
    id: DeviceId,
    vs: &C::Public,
    ephemeral: &C::Public,
    point: &C::Public,
    a1: &C::Public,
    a2: &C::Public,
) -> C::Scalar {
    C::hash_to_scalar(
        DLEQ_DST,
        &[
            &[id],
            &C::encode(vs),
            &C::encode(ephemeral),
            &C::encode(point),
            &C::encode(a1),
            &C::encode(a2),
        ],
    )
}

/// This device's contribution to opening the blob with `ephemeral`.
pub fn partial_unlock<C: VaultCurve>(
    share: &KeyShare<C>,
    ephemeral: &C::Public,
    rng: &mut impl CryptoRng,
) -> Result<PartialUnlock<C>> {
    crate::seal3::off_the_stack(|| contribution(share, ephemeral, rng))
}

fn contribution<C: VaultCurve>(
    share: &KeyShare<C>,
    ephemeral: &C::Public,
    rng: &mut impl CryptoRng,
) -> Result<PartialUnlock<C>> {
    let vs = share
        .public
        .verification_share(share.id)
        .ok_or(Error::BadDeviceId)?;
    let point = C::public(C::point(ephemeral) * share.secret)?;
    let mut k = C::Scalar::random(&mut *rng);
    let a1 = C::public(C::Point::generator() * k)?;
    let a2 = C::public(C::point(ephemeral) * k)?;
    let c = challenge::<C>(share.id, vs, ephemeral, &point, &a1, &a2);
    let s = k + c * share.secret;
    k.zeroize();
    Ok(PartialUnlock {
        id: share.id,
        epoch: share.public.epoch,
        point,
        proof: DleqProof { a1, a2, s },
    })
}

/// Verify and combine partials into the Diffie-Hellman point `x·R` that
/// unwraps the vault secret (docs/PQ-HYBRID.md 5).
pub fn combine<C: VaultCurve>(
    public: &PublicShares<C>,
    ephemeral: &C::Public,
    partials: &[PartialUnlock<C>],
) -> Result<C::Public> {
    let need = public.threshold as usize;
    if partials.len() < need {
        return Err(Error::NotEnoughDevices {
            need,
            have: partials.len(),
        });
    }
    let used = &partials[..need];
    let ids: Vec<DeviceId> = used.iter().map(|p| p.id).collect();
    check_ids(&ids)?;
    let mut acc = C::Point::identity();
    for p in used {
        if p.epoch != public.epoch {
            return Err(Error::EpochMismatch);
        }
        let vs = public
            .verification_share(p.id)
            .ok_or(Error::BadPartial(p.id))?;
        let c = challenge::<C>(p.id, vs, ephemeral, &p.point, &p.proof.a1, &p.proof.a2);
        let ok1 = C::Point::generator() * p.proof.s == C::point(&p.proof.a1) + C::point(vs) * c;
        let ok2 = C::point(ephemeral) * p.proof.s == C::point(&p.proof.a2) + C::point(&p.point) * c;
        if !(ok1 && ok2) {
            return Err(Error::BadPartial(p.id));
        }
        acc += C::point(&p.point) * lagrange_at_zero::<C>(p.id, &ids)?;
    }
    C::public(acc)
}
