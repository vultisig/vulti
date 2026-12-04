//! Small helpers over the vault's curve.
//!
//! P-256 is the curve of every format so far, and the only one the Apple
//! Secure Enclave and Android hardware keystores support. The threshold code
//! (`sharing`, `unlock`) is generic over [`VaultCurve`] so that the hybrid
//! post-quantum format (`docs/PQ-HYBRID.md`) can put software-held keys on
//! P-384. The P-256 functions below are unchanged.

use crate::error::{Error, Result};
use p256::elliptic_curve::ff::PrimeField;
use p256::elliptic_curve::group::Group;
use p256::elliptic_curve::ops::Reduce;
use p256::elliptic_curve::sec1::ToSec1Point;
use p256::elliptic_curve::Field;
use p256::{ProjectivePoint, PublicKey, Scalar};
use serde::de::DeserializeOwned;
use serde::Serialize;
use sha2::{Digest, Sha256, Sha384};
use zeroize::Zeroize;

/// Device identifier, used as the x-coordinate of its share. Never zero.
pub type DeviceId = u8;

pub(crate) fn id_scalar<C: VaultCurve>(id: DeviceId) -> Result<C::Scalar> {
    if id == 0 {
        return Err(Error::BadDeviceId);
    }
    Ok(C::Scalar::from(id as u64))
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
pub(crate) fn lagrange_at_zero<C: VaultCurve>(id: DeviceId, ids: &[DeviceId]) -> Result<C::Scalar> {
    check_ids(ids)?;
    if !ids.contains(&id) {
        return Err(Error::BadDeviceId);
    }
    let xi = id_scalar::<C>(id)?;
    let mut num = C::Scalar::ONE;
    let mut den = C::Scalar::ONE;
    for &j in ids.iter().filter(|&&j| j != id) {
        let xj = id_scalar::<C>(j)?;
        num *= xj;
        den *= xj - xi;
    }
    let inv = Option::<C::Scalar>::from(den.invert()).ok_or(Error::BadDeviceId)?;
    Ok(num * inv)
}

/// A curve the threshold vault key can live on.
pub trait VaultCurve:
    Copy + Clone + Default + std::fmt::Debug + PartialEq + Eq + Send + Sync + 'static
{
    type Scalar: PrimeField + Zeroize + Serialize + DeserializeOwned + std::fmt::Debug;
    type Point: Group<Scalar = Self::Scalar>;
    /// A point that is not the identity.
    type Public: Copy + std::fmt::Debug + PartialEq + Eq + Serialize + DeserializeOwned;

    /// Wrap a point; refuses the identity.
    fn public(p: Self::Point) -> Result<Self::Public>;
    fn point(p: &Self::Public) -> Self::Point;
    /// SEC1 compressed.
    fn encode(p: &Self::Public) -> Vec<u8>;
    /// Domain-separated hash to a scalar. Every part is length-prefixed.
    fn hash_to_scalar(dst: &[u8], parts: &[&[u8]]) -> Self::Scalar;
}

fn length_prefixed<D: Digest>(dst: &[u8], parts: &[&[u8]]) -> D {
    let mut h = D::new();
    h.update((dst.len() as u32).to_be_bytes());
    h.update(dst);
    for p in parts {
        h.update((p.len() as u32).to_be_bytes());
        h.update(p);
    }
    h
}

impl VaultCurve for p256::NistP256 {
    type Scalar = Scalar;
    type Point = ProjectivePoint;
    type Public = PublicKey;

    fn public(p: ProjectivePoint) -> Result<PublicKey> {
        pk(p)
    }
    fn point(p: &PublicKey) -> ProjectivePoint {
        p.to_projective()
    }
    fn encode(p: &PublicKey) -> Vec<u8> {
        enc(p).to_vec()
    }
    fn hash_to_scalar(dst: &[u8], parts: &[&[u8]]) -> Scalar {
        hash_to_scalar(dst, parts)
    }
}

impl VaultCurve for p384::NistP384 {
    type Scalar = p384::Scalar;
    type Point = p384::ProjectivePoint;
    type Public = p384::PublicKey;

    fn public(p: p384::ProjectivePoint) -> Result<p384::PublicKey> {
        p384::PublicKey::from_affine(p.to_affine()).map_err(|_| Error::BadPoint)
    }
    fn point(p: &p384::PublicKey) -> p384::ProjectivePoint {
        p.to_projective()
    }
    fn encode(p: &p384::PublicKey) -> Vec<u8> {
        p.to_sec1_point(true).as_bytes().to_vec()
    }
    /// SHA-384, reduced mod n: the bias is about 2^-190.
    fn hash_to_scalar(dst: &[u8], parts: &[&[u8]]) -> p384::Scalar {
        let h: [u8; 48] = length_prefixed::<Sha384>(dst, parts).finalize().into();
        <p384::Scalar as Reduce<p384::FieldBytes>>::reduce(&h.into())
    }
}

/// Wrap a point as a `PublicKey`, which guarantees it is not the identity.
pub(crate) fn pk(p: ProjectivePoint) -> Result<PublicKey> {
    PublicKey::from_affine(p.to_affine()).map_err(|_| Error::BadPoint)
}

pub(crate) fn enc(p: &PublicKey) -> [u8; 33] {
    let e = p.to_sec1_point(true);
    let mut out = [0u8; 33];
    out.copy_from_slice(e.as_bytes());
    out
}

pub(crate) fn dec(bytes: &[u8]) -> Result<PublicKey> {
    PublicKey::from_sec1_bytes(bytes).map_err(|_| Error::BadPoint)
}

/// Domain-separated hash to a P-256 scalar. Every part is length-prefixed.
pub(crate) fn hash_to_scalar(dst: &[u8], parts: &[&[u8]]) -> Scalar {
    let h: [u8; 32] = length_prefixed::<Sha256>(dst, parts).finalize().into();
    <Scalar as Reduce<p256::FieldBytes>>::reduce(&h.into())
}
