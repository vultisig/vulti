//! Co-signers (docs/SPEC.md 6.35).
//!
//! A co-signer holds a share of `x` and of `k` on the same polynomials as
//! the vault's members, at an id from [`FIRST`] to [`LAST`], and never the
//! vault. It is added by *enrollment*, with no key change: two members
//! each send it their share weighted for its id, masked so that it learns
//! neither, and it adds the two. Every member's share, the epoch and the
//! emergency key stay as they are.
//!
//! Transport is out of scope: each part MUST go inside a session
//! authenticated to the co-signer, and the two participants MUST agree the
//! mask seed inside their own session, never through the co-signer.

use crate::error::{Error, Result};
use crate::group::{lagrange_at, DeviceId, VaultCurve};
use crate::sharing::{KeyShare, PublicShares};
use p256::elliptic_curve::group::Group as _;
use p256::NistP256;
use p384::NistP384;
use serde::{Deserialize, Serialize};
use zeroize::Zeroize;

/// The first co-signer id. Ids 1 to 3 are devices, 4 and 5 keys.
pub const FIRST: DeviceId = 6;
/// The last co-signer id.
pub const LAST: DeviceId = 15;

const MASK_X: &[u8] = b"vulti/cosign-mask/x/v1";
const MASK_K: &[u8] = b"vulti/cosign-mask/k/v1";

/// Whether `id` is a co-signer's.
pub fn is_cosigner(id: DeviceId) -> bool {
    (FIRST..=LAST).contains(&id)
}

/// The lowest co-signer id `public` does not use yet.
pub fn next_id(public: &PublicShares) -> Result<DeviceId> {
    (FIRST..=LAST)
        .find(|id| !public.cosigners.contains_key(id))
        .ok_or(Error::BadDeviceId)
}

/// One participant's part for the new co-signer: its share of `x` and of
/// `k` weighted for the co-signer's id, each masked.
#[derive(Clone, Serialize, Deserialize)]
pub struct EnrollPart {
    pub from: DeviceId,
    pub epoch: u32,
    x: p384::Scalar,
    k: p256::Scalar,
}

impl Drop for EnrollPart {
    fn drop(&mut self) {
        self.x.zeroize();
        self.k.zeroize();
    }
}

fn masks(seed: &[u8; 32], new_id: DeviceId) -> (p384::Scalar, p256::Scalar) {
    (
        <NistP384 as VaultCurve>::hash_to_scalar(MASK_X, &[seed, &[new_id]]),
        <NistP256 as VaultCurve>::hash_to_scalar(MASK_K, &[seed, &[new_id]]),
    )
}

fn check_pair(public: &PublicShares, participants: &[DeviceId], new_id: DeviceId) -> Result<()> {
    if !is_cosigner(new_id)
        || public.verification_shares.contains_key(&new_id)
        || public.cosigners.contains_key(&new_id)
    {
        return Err(Error::BadDeviceId);
    }
    if participants.len() != public.threshold as usize || public.threshold != 2 {
        return Err(Error::BadThreshold);
    }
    if participants
        .iter()
        .any(|p| !public.verification_shares.contains_key(p))
    {
        return Err(Error::BadDeviceId);
    }
    Ok(())
}

/// A participant's part for co-signer `new_id`. `participants` are the two
/// members taking part, the same list on both; `seed` is 32 random bytes
/// the two agreed. The lower id adds the mask and the other subtracts it,
/// so the masks cancel in the sum.
pub fn enroll_part(
    share: &KeyShare,
    participants: &[DeviceId],
    new_id: DeviceId,
    seed: &[u8; 32],
) -> Result<EnrollPart> {
    check_pair(&share.public, participants, new_id)?;
    if !participants.contains(&share.id) {
        return Err(Error::BadDeviceId);
    }
    let k_me = share.pq.ok_or(Error::BadShare(share.id))?;
    let (mut mx, mut mk) = masks(seed, new_id);
    let lowest = *participants.iter().min().ok_or(Error::BadThreshold)?;
    if share.id != lowest {
        mx = -mx;
        mk = -mk;
    }
    let part = EnrollPart {
        from: share.id,
        epoch: share.public.epoch,
        x: lagrange_at::<NistP384>(share.id, participants, new_id)? * share.secret + mx,
        k: lagrange_at::<NistP256>(share.id, participants, new_id)? * k_me + mk,
    };
    mx.zeroize();
    mk.zeroize();
    Ok(part)
}

/// The co-signer's side: its share from the two parts. `public` must come
/// from a trusted source (the host, its vault key checked against the
/// pairing code). The share of `x` is checked against what the members'
/// verification shares say it must be; a wrong `k` shows only at the first
/// unlock, as in a reshare.
pub fn enroll_finish(
    new_id: DeviceId,
    public: &PublicShares,
    parts: &[EnrollPart],
) -> Result<KeyShare> {
    let participants: Vec<DeviceId> = parts.iter().map(|p| p.from).collect();
    check_pair(public, &participants, new_id)?;
    if parts.iter().any(|p| p.epoch != public.epoch) {
        return Err(Error::EpochMismatch);
    }
    let x = parts.iter().fold(p384::Scalar::ZERO, |a, p| a + p.x);
    let k = parts.iter().fold(p256::Scalar::ZERO, |a, p| a + p.k);
    let expected = public.verification_share_at(new_id)?;
    if <NistP384 as VaultCurve>::Point::generator() * x
        != <NistP384 as VaultCurve>::point(&expected)
    {
        return Err(Error::BadShare(new_id));
    }
    let mut public = public.clone();
    public.cosigners.insert(new_id, expected);
    Ok(KeyShare {
        id: new_id,
        secret: x,
        public,
        sealed_key: None,
        pq: Some(k),
        sign: None,
    })
}

/// A member's public shares with co-signer `id` added: every owner device
/// does this once it learns of the co-signer, so its unlock accepts the
/// co-signer's partial. Needs nothing secret.
pub fn with_cosigner(public: &PublicShares, id: DeviceId) -> Result<PublicShares> {
    if !is_cosigner(id) || public.verification_shares.contains_key(&id) {
        return Err(Error::BadDeviceId);
    }
    let mut out = public.clone();
    let vs = public.verification_share_at(id)?;
    out.cosigners.insert(id, vs);
    Ok(out)
}

/// A member's public shares without co-signer `id`. Its share still works
/// until the next key change: only a reshare revokes it (docs/SPEC.md
/// 6.35, "Removing one").
pub fn without_cosigner(public: &PublicShares, id: DeviceId) -> PublicShares {
    let mut out = public.clone();
    out.cosigners.remove(&id);
    out
}

// ------------------------------------------------- parts that wait for it

const PART_AAD: &[u8] = b"vulti/cosign-part/v1";

/// A part sealed to the co-signer's device key (P-256), so it can wait on
/// another device until the two meet: after a key change, each of its two
/// participants seals its part for every co-signer, and whichever owner
/// device next meets the co-signer hands both over (docs/SPEC.md 6.35,
/// "After a key change"). No owner device can open either part, so none
/// ever holds two shares. Classical (P-256) only, like the quick store.
pub fn seal_part(
    part: &EnrollPart,
    cosigner_key: &p256::PublicKey,
    rng: &mut impl rand_core::CryptoRng,
) -> Result<Vec<u8>> {
    // Written into room for all of it (a part is about 200 bytes): a
    // buffer that grows frees its old copy of the share without wiping it.
    let mut plain = Vec::with_capacity(512);
    if serde_json::to_writer(&mut plain, part).is_err() {
        plain.zeroize();
        return Err(Error::Malformed);
    }
    let sealed = crate::seal::seal(cosigner_key, &plain, PART_AAD, rng);
    plain.zeroize();
    sealed
}

/// The co-signer opens a part sealed to it: one device-key operation.
pub fn open_part(
    device: &dyn crate::quick::DeviceKey,
    own_public: &p256::PublicKey,
    sealed: &[u8],
) -> Result<EnrollPart> {
    let mut plain = crate::share::open_with_key(device, own_public, sealed, PART_AAD)?;
    let part = serde_json::from_slice(&plain).map_err(|_| Error::Malformed);
    plain.zeroize();
    part
}

// --------------------------------------------- a member proves its share

const HOLDS_DST: &[u8] = b"vulti/cosign-holds/v1";

/// A Schnorr proof that member `id` knows its share `s_id` (the discrete
/// log of its verification share), bound to `context`. A co-signer has no
/// vault to open, so it cannot pin a device again the way an unlock does
/// (docs/APP-PROTOCOL.md "Refreshing a device's key"): instead the device
/// proves it holds its share, over a context that names the co-signer's
/// fresh nonce and the device's new pin. Gives nothing of the share away
/// and opens nothing.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct HoldsShare {
    pub id: DeviceId,
    pub epoch: u32,
    r: p384::PublicKey,
    s: p384::Scalar,
}

fn holds_challenge(
    id: DeviceId,
    vs: &p384::PublicKey,
    r: &p384::PublicKey,
    context: &[u8],
) -> p384::Scalar {
    <NistP384 as VaultCurve>::hash_to_scalar(
        HOLDS_DST,
        &[
            &[id],
            &<NistP384 as VaultCurve>::encode(vs),
            &<NistP384 as VaultCurve>::encode(r),
            context,
        ],
    )
}

/// The proof, from a member's share.
pub fn prove_holds(
    share: &KeyShare,
    context: &[u8],
    rng: &mut impl rand_core::CryptoRng,
) -> Result<HoldsShare> {
    use p256::elliptic_curve::Field as _;
    let vs = share
        .public
        .verification_shares
        .get(&share.id)
        .ok_or(Error::BadDeviceId)?;
    let mut w = p384::Scalar::random(&mut *rng);
    let r = <NistP384 as VaultCurve>::public(<NistP384 as VaultCurve>::Point::generator() * w)?;
    let c = holds_challenge(share.id, vs, &r, context);
    let s = w + c * share.secret;
    w.zeroize();
    Ok(HoldsShare {
        id: share.id,
        epoch: share.public.epoch,
        r,
        s,
    })
}

/// Checks a member's proof against `public` (the co-signer's copy) and
/// `context`. Only a member, never a co-signer, and at the same epoch.
pub fn verify_holds(public: &PublicShares, proof: &HoldsShare, context: &[u8]) -> Result<()> {
    if proof.epoch != public.epoch {
        return Err(Error::EpochMismatch);
    }
    let vs = public
        .verification_shares
        .get(&proof.id)
        .ok_or(Error::BadPartial(proof.id))?;
    let c = holds_challenge(proof.id, vs, &proof.r, context);
    let g = <NistP384 as VaultCurve>::Point::generator();
    if g * proof.s
        != <NistP384 as VaultCurve>::point(&proof.r) + <NistP384 as VaultCurve>::point(vs) * c
    {
        return Err(Error::BadPartial(proof.id));
    }
    Ok(())
}
