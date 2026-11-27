//! Small helpers over P-256. P-256 is used throughout because it is the only
//! curve the Apple Secure Enclave and Android hardware keystores support.

use crate::error::{Error, Result};
use p256::elliptic_curve::ops::Reduce;
use p256::elliptic_curve::sec1::ToEncodedPoint;
use p256::{ProjectivePoint, PublicKey, Scalar, U256};
use sha2::{Digest, Sha256};

/// Device identifier, used as the x-coordinate of its share. Never zero.
pub type DeviceId = u8;

pub(crate) fn id_scalar(id: DeviceId) -> Result<Scalar> {
    if id == 0 {
        return Err(Error::BadDeviceId);
    }
    Ok(Scalar::from(id as u64))
}

pub(crate) fn check_ids(ids: &[DeviceId]) -> Result<()> {
    for (i, a) in ids.iter().enumerate() {
        if *a == 0 || ids[i + 1..].contains(a) {
            return Err(Error::BadDeviceId);
        }
    }
    Ok(())
}

/// Lagrange coefficient for `id` at x = 0 over the set `ids`.
pub(crate) fn lagrange_at_zero(id: DeviceId, ids: &[DeviceId]) -> Result<Scalar> {
    check_ids(ids)?;
    if !ids.contains(&id) {
        return Err(Error::BadDeviceId);
    }
    let xi = id_scalar(id)?;
    let mut num = Scalar::ONE;
    let mut den = Scalar::ONE;
    for &j in ids.iter().filter(|&&j| j != id) {
        let xj = id_scalar(j)?;
        num *= xj;
        den *= xj - xi;
    }
    let inv = Option::<Scalar>::from(den.invert()).ok_or(Error::BadDeviceId)?;
    Ok(num * inv)
}

/// Wrap a point as a `PublicKey`, which guarantees it is not the identity.
pub(crate) fn pk(p: ProjectivePoint) -> Result<PublicKey> {
    PublicKey::from_affine(p.to_affine()).map_err(|_| Error::BadPoint)
}

pub(crate) fn enc(p: &PublicKey) -> [u8; 33] {
    let e = p.to_encoded_point(true);
    let mut out = [0u8; 33];
    out.copy_from_slice(e.as_bytes());
    out
}

pub(crate) fn dec(bytes: &[u8]) -> Result<PublicKey> {
    PublicKey::from_sec1_bytes(bytes).map_err(|_| Error::BadPoint)
}

/// Domain-separated hash to a scalar. Every part is length-prefixed.
pub(crate) fn hash_to_scalar(dst: &[u8], parts: &[&[u8]]) -> Scalar {
    let mut h = Sha256::new();
    h.update((dst.len() as u32).to_be_bytes());
    h.update(dst);
    for p in parts {
        h.update((p.len() as u32).to_be_bytes());
        h.update(p);
    }
    <Scalar as Reduce<U256>>::reduce_bytes(&h.finalize())
}
