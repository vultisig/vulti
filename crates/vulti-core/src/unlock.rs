//! Threshold unlock (threshold ECDH).
//!
//! To open something sealed to the vault's threshold key, each participating
//! device multiplies the blob's ephemeral point by its own share and proves it
//! did so honestly. Any `threshold` partials combine into the Diffie-Hellman
//! point. The vault secret itself is never reconstructed anywhere.
//!
//! A device answering a partial-unlock request is acting as a decryption
//! oracle for the requester. Callers MUST authenticate the requester as a
//! paired device and get user approval (biometrics) before calling
//! [`partial_unlock`].

use crate::error::{Error, Result};
use crate::group::{check_ids, enc, hash_to_scalar, lagrange_at_zero, pk, DeviceId};
use crate::sharing::{KeyShare, PublicShares};
use p256::elliptic_curve::Field;
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};

const DLEQ_DST: &[u8] = b"vulti/unlock-dleq/v1";

/// Chaum-Pedersen proof that the partial used the device's real share.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct DleqProof {
    pub a1: PublicKey,
    pub a2: PublicKey,
    pub s: Scalar,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct PartialUnlock {
    pub id: DeviceId,
    pub epoch: u32,
    pub point: PublicKey,
    pub proof: DleqProof,
}

fn challenge(
    id: DeviceId,
    vs: &PublicKey,
    ephemeral: &PublicKey,
    point: &PublicKey,
    a1: &PublicKey,
    a2: &PublicKey,
) -> Scalar {
    hash_to_scalar(
        DLEQ_DST,
        &[
            &[id],
            &enc(vs),
            &enc(ephemeral),
            &enc(point),
            &enc(a1),
            &enc(a2),
        ],
    )
}

/// This device's contribution to opening the blob with `ephemeral`.
pub fn partial_unlock(
    share: &KeyShare,
    ephemeral: &PublicKey,
    rng: &mut impl CryptoRngCore,
) -> Result<PartialUnlock> {
    let vs = share
        .public
        .verification_shares
        .get(&share.id)
        .ok_or(Error::BadDeviceId)?;
    let point = pk(ephemeral.to_projective() * share.secret)?;
    let k = Scalar::random(&mut *rng);
    let a1 = pk(ProjectivePoint::GENERATOR * k)?;
    let a2 = pk(ephemeral.to_projective() * k)?;
    let c = challenge(share.id, vs, ephemeral, &point, &a1, &a2);
    Ok(PartialUnlock {
        id: share.id,
        epoch: share.public.epoch,
        point,
        proof: DleqProof {
            a1,
            a2,
            s: k + c * share.secret,
        },
    })
}

/// Verify and combine partials into the Diffie-Hellman point, ready for
/// [`crate::seal::open_with_shared`].
pub fn combine(
    public: &PublicShares,
    ephemeral: &PublicKey,
    partials: &[PartialUnlock],
) -> Result<PublicKey> {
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
    let mut acc = ProjectivePoint::IDENTITY;
    for p in used {
        if p.epoch != public.epoch {
            return Err(Error::EpochMismatch);
        }
        let vs = public
            .verification_shares
            .get(&p.id)
            .ok_or(Error::BadPartial(p.id))?;
        let c = challenge(p.id, vs, ephemeral, &p.point, &p.proof.a1, &p.proof.a2);
        let ok1 = ProjectivePoint::GENERATOR * p.proof.s
            == p.proof.a1.to_projective() + vs.to_projective() * c;
        let ok2 = ephemeral.to_projective() * p.proof.s
            == p.proof.a2.to_projective() + p.point.to_projective() * c;
        if !(ok1 && ok2) {
            return Err(Error::BadPartial(p.id));
        }
        acc += p.point.to_projective() * lagrange_at_zero(p.id, &ids)?;
    }
    pk(acc)
}
