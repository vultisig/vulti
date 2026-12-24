//! Co-signers (docs/SPEC.md 6.35): a device that holds a key share and
//! never the vault. It is enrolled by two members with no key change, then
//! answers an owner device's unlock or code ask with nothing for anyone to
//! do on it, while it is unlocked, showing Vulti and nearby. Those four
//! conditions are the apps' to check; these calls are the key material.

use crate::{
    from_blob, to_blob, Entry, KeyShare, Partial, Public, Result, Totp, UnlockedVault, VultiError,
};
use std::sync::Arc;
use vulti_core::cosign;
use vulti_core::rng::OsRng;
use vulti_core::vault;

/// The first co-signer id (6); they go up to [`cosigner_last_id`].
#[uniffi::export]
pub fn cosigner_first_id() -> u8 {
    cosign::FIRST
}

/// The last co-signer id (15).
#[uniffi::export]
pub fn cosigner_last_id() -> u8 {
    cosign::LAST
}

/// Whether `id` is a co-signer's.
#[uniffi::export]
pub fn is_cosigner_id(id: u8) -> bool {
    cosign::is_cosigner(id)
}

/// The id the next co-signer of this sharing gets.
#[uniffi::export]
pub fn next_cosigner_id(share: &KeyShare) -> Result<u8> {
    Ok(cosign::next_id(&share.inner().public)?)
}

/// 32 random bytes for the two participants of an enrollment to agree:
/// the host makes them and sends them to the other participant inside
/// their own session, never through the co-signer.
#[uniffi::export]
pub fn new_enroll_seed() -> Vec<u8> {
    let mut seed = [0u8; 32];
    rand_core::Rng::fill_bytes(&mut OsRng, &mut seed);
    seed.to_vec()
}

fn seed32(seed: &[u8]) -> Result<[u8; 32]> {
    seed.try_into().map_err(|_| VultiError::Malformed {
        reason: "enroll seed must be 32 bytes".into(),
    })
}

/// This member's part for co-signer `new_id`, to send the co-signer inside
/// a session pinned to it. `participants` are the two members taking part
/// (the same list on both), `seed` what they agreed (`new_enroll_seed`).
/// A one-device vault calls it for the device and for its opened key.
#[uniffi::export]
pub fn enroll_part(
    share: &KeyShare,
    participants: Vec<u8>,
    new_id: u8,
    seed: Vec<u8>,
) -> Result<Vec<u8>> {
    let part = cosign::enroll_part(share.inner(), &participants, new_id, &seed32(&seed)?)?;
    to_blob(&part)
}

/// The co-signer's share from the two members' parts. `public_shares` is
/// the host's `KeyShare.public_shares()`; check the result's
/// `vault_public_key()` against the pairing code before saving it.
#[uniffi::export]
pub fn enroll_cosigner(
    new_id: u8,
    public_shares: Vec<u8>,
    parts: Vec<Vec<u8>>,
) -> Result<Arc<KeyShare>> {
    let public = from_blob::<Public>(&public_shares)?.v3;
    let parts = parts
        .iter()
        .map(|p| from_blob::<cosign::EnrollPart>(p))
        .collect::<Result<Vec<_>>>()?;
    Ok(KeyShare::of(cosign::enroll_finish(
        new_id, &public, &parts,
    )?))
}

/// An owner device's share that accepts co-signer `id`'s partial: save it
/// in place of `share` once the co-signer is in the roster. Changes
/// nothing secret.
#[uniffi::export]
pub fn share_with_cosigner(share: &KeyShare, id: u8) -> Result<Arc<KeyShare>> {
    let mut v3 = share.inner().clone();
    v3.public = cosign::with_cosigner(&v3.public, id)?;
    Ok(rewrap(share, v3))
}

/// An owner device's share that no longer accepts co-signer `id`. Only a
/// key change revokes the co-signer's share itself (SPEC.md 6.35).
#[uniffi::export]
pub fn share_without_cosigner(share: &KeyShare, id: u8) -> Arc<KeyShare> {
    let mut v3 = share.inner().clone();
    v3.public = cosign::without_cosigner(&v3.public, id);
    rewrap(share, v3)
}

fn rewrap(old: &KeyShare, v3: vulti_core::sharing::KeyShare<p384::NistP384>) -> Arc<KeyShare> {
    Arc::new(KeyShare {
        share: crate::Share { v3 },
        dealt_k: old.dealt_k,
    })
}

/// The co-signers this sharing accepts, by id.
#[uniffi::export]
pub fn share_cosigners(share: &KeyShare) -> Vec<u8> {
    share.inner().public.cosigners.keys().copied().collect()
}

/// A co-signer's answer to an unlock ask: its partial and `k_j`, as
/// `KeyShare.partial_unlock` gives, but only for one of the vault's own
/// unlock challenges (`allowed`, what the co-signer got at enrollment:
/// the real vault's and the decoy's). Any other point is refused, so the
/// co-signer is no oracle for its share. Call it only after the app has
/// checked the four conditions and authenticated the asker.
#[uniffi::export]
pub fn cosign_unlock(
    share: &KeyShare,
    challenge: Vec<u8>,
    allowed: Vec<Vec<u8>>,
) -> Result<Vec<u8>> {
    if !cosign::is_cosigner(share.inner().id) {
        return Err(VultiError::Other {
            reason: "not a co-signer's share".into(),
        });
    }
    let asked = p384::PublicKey::from_sec1_bytes(&challenge).map_err(|_| bad_challenge())?;
    let known = allowed
        .iter()
        .filter_map(|a| p384::PublicKey::from_sec1_bytes(a).ok())
        .any(|a| a == asked);
    if !known {
        return Err(bad_challenge());
    }
    let s = share.inner();
    to_blob(&Partial {
        v3: vulti_core::unlock::partial_unlock(s, &asked, &mut OsRng)?,
        k: s.pq.ok_or_else(|| VultiError::Malformed {
            reason: "no share of k".into(),
        })?,
    })
}

fn bad_challenge() -> VultiError {
    VultiError::Malformed {
        reason: "not this vault's unlock challenge".into(),
    }
}

/// One code piece a co-signer keeps: the entry it belongs to (a random
/// id, no site) and the piece, with no issuer or account.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CosignerPiece {
    pub entry_id: String,
    pub piece: Totp,
}

#[uniffi::export]
impl UnlockedVault {
    /// What co-signer `id` keeps of `entries` (SPEC.md 6.35): its piece of
    /// each split code. Send these to the co-signer; the asking device
    /// joins the one it gets back with its own piece (`totp_join`).
    pub fn cosigner_pieces(&self, entries: Vec<Entry>, id: u8) -> Result<Vec<CosignerPiece>> {
        let core: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
        Ok(self
            .0
            .cosigner_pieces(&core, id)?
            .into_iter()
            .map(|(entry_id, piece)| CosignerPiece {
                entry_id,
                piece: piece.into(),
            })
            .collect())
    }

    /// Shows another of the owner's devices that this one has the vault
    /// open: a tag over `request` that a locked device cannot make. The
    /// other device then gives its part for a new co-signer over their link
    /// with no scan (SPEC.md 6.35).
    pub fn cosign_proof(&self, request: Vec<u8>) -> Vec<u8> {
        self.0.cosign_proof(&request).to_vec()
    }

    /// Whether `proof` is another open session's `cosign_proof` of `request`.
    pub fn cosign_proof_ok(&self, request: Vec<u8>, proof: Vec<u8>) -> bool {
        self.0.cosign_proof_ok(&request, &proof)
    }
}

fn device_key(bytes: &[u8]) -> Result<p256::PublicKey> {
    p256::PublicKey::from_sec1_bytes(bytes).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })
}

/// A part (`enroll_part`) sealed to the co-signer's device key (X9.63),
/// to wait on another owner device until it meets the co-signer: after a
/// key change, each participant seals its part for every co-signer
/// (SPEC.md 6.35). No owner device can open it.
#[uniffi::export]
pub fn seal_enroll_part(part: Vec<u8>, cosigner_key: Vec<u8>) -> Result<Vec<u8>> {
    let part = from_blob::<cosign::EnrollPart>(&part)?;
    Ok(cosign::seal_part(
        &part,
        &device_key(&cosigner_key)?,
        &mut OsRng,
    )?)
}

/// The co-signer opens a part sealed to it: one device-key operation.
/// Pass the result to `enroll_cosigner`.
#[uniffi::export]
pub fn open_enroll_part(
    key: Arc<dyn crate::DeviceKeyProvider>,
    own_key: Vec<u8>,
    sealed: Vec<u8>,
) -> Result<Vec<u8>> {
    let part = cosign::open_part(
        &crate::Adapter(key.as_ref()),
        &device_key(&own_key)?,
        &sealed,
    )?;
    to_blob(&part)
}

/// An owner device's proof that it holds its share, bound to `context`
/// (the co-signer's nonce and this device's pin): how a co-signer pins a
/// refreshed device again, having no vault to open (SPEC.md 6.35).
#[uniffi::export]
pub fn prove_holds_share(share: &KeyShare, context: Vec<u8>) -> Result<Vec<u8>> {
    to_blob(&cosign::prove_holds(share.inner(), &context, &mut OsRng)?)
}

/// The co-signer checks such a proof against its public shares; the
/// member id it proves.
#[uniffi::export]
pub fn verify_holds_share(share: &KeyShare, proof: Vec<u8>, context: Vec<u8>) -> Result<u8> {
    let proof = from_blob::<cosign::HoldsShare>(&proof)?;
    cosign::verify_holds(&share.inner().public, &proof, &context)?;
    Ok(proof.id)
}
