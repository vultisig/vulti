//! The Shamir key `k` of a version 3 vault (docs/PQ-HYBRID.md 5.3).
//!
//! No practical threshold ML-KEM exists, but Shamir sharing holds against
//! any attacker, quantum or not. So beside its share of the threshold key
//! `x` (P-384), each member holds `k_j`, a share of a random `k` over the
//! P-256 **scalar field**: modular arithmetic only, no curve point is ever
//! formed, and no commitment to `k` is ever published (`k·G` would give `k`
//! away to whoever can compute discrete logs).
//!
//! `k` opens nothing alone: the vault secret is wrapped under both `x·R`
//! and `k` ([`crate::vault`]). A wrong `k_j` makes that AEAD fail; it cannot
//! be attributed, but with a threshold of two the requester knows its own
//! share is right.

use crate::error::{Error, Result};
use crate::group::{check_ids, id_scalar, lagrange_at_zero, DeviceId};
use p256::elliptic_curve::Field;
use p256::{NistP256, Scalar};
use rand_core::CryptoRngCore;
use std::collections::BTreeMap;
use zeroize::Zeroize;

/// Deal `k` to `members`: a random polynomial of degree `threshold - 1`
/// with `k` as its constant term, evaluated at each member's id.
pub fn deal(
    k: &Scalar,
    threshold: u8,
    members: &[DeviceId],
    rng: &mut impl CryptoRngCore,
) -> Result<BTreeMap<DeviceId, Scalar>> {
    check_ids(members)?;
    if threshold < 2 || threshold as usize > members.len() {
        return Err(Error::BadThreshold);
    }
    let mut coeffs = vec![*k];
    for _ in 1..threshold {
        coeffs.push(Scalar::random(&mut *rng));
    }
    let out = members
        .iter()
        .map(|&m| {
            let x = id_scalar::<NistP256>(m)?;
            Ok((
                m,
                coeffs.iter().rev().fold(Scalar::ZERO, |acc, c| acc * x + c),
            ))
        })
        .collect();
    coeffs.iter_mut().for_each(|c| c.zeroize());
    out
}

/// A reshare: one participant's part, `λ_me · k_me` dealt to the new
/// `members`. Each new share is the sum of every participant's part for it
/// ([`sum`]), and the constants add up to the same `k`.
pub fn reshare_part(
    me: DeviceId,
    k_me: &Scalar,
    participants: &[DeviceId],
    threshold: u8,
    members: &[DeviceId],
    rng: &mut impl CryptoRngCore,
) -> Result<BTreeMap<DeviceId, Scalar>> {
    let mut weighted = lagrange_at_zero::<NistP256>(me, participants)? * k_me;
    let out = deal(&weighted, threshold, members, rng);
    weighted.zeroize();
    out
}

/// A dealer's polynomial for `k`, kept until each member's share is sent
/// ([`Self::share_for`]): a setup's dealer, or a reshare's participant.
pub struct Poly(Vec<Scalar>);

impl Drop for Poly {
    fn drop(&mut self) {
        self.0.iter_mut().for_each(|c| c.zeroize());
    }
}

impl Poly {
    /// Degree `threshold - 1`, `constant` at zero.
    pub fn new(constant: Scalar, threshold: u8, rng: &mut impl CryptoRngCore) -> Result<Self> {
        if threshold < 2 {
            return Err(Error::BadThreshold);
        }
        let mut c = vec![constant];
        for _ in 1..threshold {
            c.push(Scalar::random(&mut *rng));
        }
        Ok(Self(c))
    }

    /// A reshare participant's: `λ_me · k_me` at zero.
    pub fn reshare(
        me: DeviceId,
        k_me: &Scalar,
        participants: &[DeviceId],
        threshold: u8,
        rng: &mut impl CryptoRngCore,
    ) -> Result<Self> {
        let mut weighted = lagrange_at_zero::<NistP256>(me, participants)? * k_me;
        let p = Self::new(weighted, threshold, rng);
        weighted.zeroize();
        p
    }

    /// The share for `member`.
    pub fn share_for(&self, member: DeviceId) -> Result<Scalar> {
        let x = id_scalar::<NistP256>(member)?;
        Ok(self.0.iter().rev().fold(Scalar::ZERO, |acc, c| acc * x + c))
    }

    /// The constant: the dealt `k` (a setup's dealer keeps it to wrap `m`).
    pub fn constant(&self) -> Scalar {
        self.0[0]
    }
}

/// The new share from every participant's part for this member.
pub fn sum(parts: &[Scalar]) -> Scalar {
    parts.iter().fold(Scalar::ZERO, |acc, p| acc + p)
}

/// `k` from `threshold` shares (the ids must be distinct).
pub fn interpolate(shares: &[(DeviceId, Scalar)]) -> Result<Scalar> {
    let ids: Vec<DeviceId> = shares.iter().map(|(id, _)| *id).collect();
    let mut k = Scalar::ZERO;
    for (id, s) in shares {
        k += lagrange_at_zero::<NistP256>(*id, &ids)? * s;
    }
    Ok(k)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand_core::OsRng;

    #[test]
    fn any_two_shares_give_k_and_a_reshare_keeps_it() {
        let k = Scalar::random(&mut OsRng);
        let shares = deal(&k, 2, &[1, 2, 3], &mut OsRng).unwrap();
        for (a, b) in [(1, 2), (1, 3), (2, 3)] {
            assert_eq!(interpolate(&[(a, shares[&a]), (b, shares[&b])]).unwrap(), k);
        }
        // Devices 1 and 3 reshare to 1, 2, 3 and the emergency key 4.
        let new_members = [1, 2, 3, 4];
        let parts: Vec<_> = [1u8, 3]
            .iter()
            .map(|&p| reshare_part(p, &shares[&p], &[1, 3], 2, &new_members, &mut OsRng).unwrap())
            .collect();
        let new: BTreeMap<u8, Scalar> = new_members
            .iter()
            .map(|m| (*m, sum(&parts.iter().map(|p| p[m]).collect::<Vec<_>>())))
            .collect();
        assert_eq!(interpolate(&[(2, new[&2]), (4, new[&4])]).unwrap(), k);
        // An old share and a new one give nothing useful.
        assert_ne!(interpolate(&[(1, shares[&1]), (4, new[&4])]).unwrap(), k);
    }
}
