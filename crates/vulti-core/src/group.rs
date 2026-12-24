//! Small helpers over the curves.
//!
//! The vault's threshold key is on P-384 (`docs/PQ-HYBRID.md` 5). The
//! threshold code (`sharing`, `unlock`) is generic over [`VaultCurve`]; the
//! P-256 implementation lends its scalar field to the Shamir key `k`
//! ([`crate::pq_share`]). P-256 points remain the curve of the hardware
//! keys (Apple Secure Enclave, Android Keystore): device identities, quick
//! keys and what is sealed to them ([`crate::seal`]).

use crate::error::{Error, Result};
use curve25519_dalek::edwards::{CompressedEdwardsY, EdwardsPoint};
use p256::elliptic_curve::ff::PrimeField;
use p256::elliptic_curve::group::Group;
use p256::elliptic_curve::ops::Reduce;
use p256::elliptic_curve::sec1::ToSec1Point;
use p256::elliptic_curve::Field;
use p256::{ProjectivePoint, PublicKey, Scalar};
use serde::de::DeserializeOwned;
use serde::Serialize;
use sha2::{Digest, Sha256, Sha384, Sha512};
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

/// Lagrange coefficient for `id` at x = `at` over the set `ids`: what
/// `id`'s value is weighted by to evaluate the polynomial through `ids` at
/// `at` (a co-signer's enrollment, docs/SPEC.md 6.35).
pub(crate) fn lagrange_at<C: VaultCurve>(
    id: DeviceId,
    ids: &[DeviceId],
    at: DeviceId,
) -> Result<C::Scalar> {
    check_ids(ids)?;
    if !ids.contains(&id) {
        return Err(Error::BadDeviceId);
    }
    let (xi, x) = (id_scalar::<C>(id)?, id_scalar::<C>(at)?);
    let mut num = C::Scalar::ONE;
    let mut den = C::Scalar::ONE;
    for &j in ids.iter().filter(|&&j| j != id) {
        let xj = id_scalar::<C>(j)?;
        num *= x - xj;
        den *= xi - xj;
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
    /// SEC1 compressed; on Ed25519, the 32 bytes of RFC 8032.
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
        let h: [u8; 32] = length_prefixed::<Sha256>(dst, parts).finalize().into();
        <Scalar as Reduce<p256::FieldBytes>>::reduce(&h.into())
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

/// Ed25519, the curve of the signing root (docs/SPEC.md 6.31): the SSH keys
/// the devices sign with together. Not a curve of the vault key.
#[derive(Copy, Clone, Default, Debug, PartialEq, Eq)]
pub struct Ed25519;

/// An Ed25519 point of the prime-order subgroup that is not the identity:
/// a public key or a commitment. 32 bytes (RFC 8032); lower-case hex in JSON.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub struct EdPublic(EdwardsPoint);

impl EdPublic {
    pub fn to_bytes(&self) -> [u8; 32] {
        self.0.compress().to_bytes()
    }

    /// Refuses a non-canonical encoding, the identity and any point with a
    /// small-order part.
    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        let bytes: [u8; 32] = bytes.try_into().map_err(|_| Error::BadPoint)?;
        let p = CompressedEdwardsY(bytes)
            .decompress()
            .ok_or(Error::BadPoint)?;
        if p.compress().to_bytes() != bytes {
            return Err(Error::BadPoint);
        }
        <Ed25519 as VaultCurve>::public(p)
    }
}

impl Serialize for EdPublic {
    fn serialize<S: serde::Serializer>(&self, s: S) -> core::result::Result<S::Ok, S::Error> {
        s.serialize_str(&hex::encode(self.to_bytes()))
    }
}

impl<'de> serde::Deserialize<'de> for EdPublic {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> core::result::Result<Self, D::Error> {
        let text = <String as serde::Deserialize>::deserialize(d)?;
        let bytes = hex::decode(text).map_err(serde::de::Error::custom)?;
        EdPublic::from_bytes(&bytes).map_err(serde::de::Error::custom)
    }
}

impl VaultCurve for Ed25519 {
    type Scalar = curve25519_dalek::Scalar;
    type Point = EdwardsPoint;
    type Public = EdPublic;

    fn public(p: EdwardsPoint) -> Result<EdPublic> {
        if p == EdwardsPoint::identity() || !p.is_torsion_free() {
            return Err(Error::BadPoint);
        }
        Ok(EdPublic(p))
    }
    fn point(p: &EdPublic) -> EdwardsPoint {
        p.0
    }
    fn encode(p: &EdPublic) -> Vec<u8> {
        p.to_bytes().to_vec()
    }
    /// SHA-512, reduced mod the group order: no bias to speak of.
    fn hash_to_scalar(dst: &[u8], parts: &[&[u8]]) -> curve25519_dalek::Scalar {
        let h: [u8; 64] = length_prefixed::<Sha512>(dst, parts).finalize().into();
        curve25519_dalek::Scalar::from_bytes_mod_order_wide(&h)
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
