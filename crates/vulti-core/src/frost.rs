//! The signing root: SSH keys that two devices sign with together
//! (docs/SPEC.md 6.31).
//!
//! * **The root.** Beside its share of the vault key, each member holds a
//!   share of a second threshold key `r` on Ed25519 ([`KeyShare::sign`]),
//!   made by the same dealings ([`crate::sharing`]) and reshared with the
//!   vault key. Normal signing uses shares without assembling `r`.
//! * **A key.** An SSH key is the root moved by a public amount: for a
//!   random 16-byte `key_id`, `t = H("vulti/ssh-key/v1", R, key_id)` and the
//!   key is `A = R + t·B`. A member's share of it is its share of the root
//!   plus `t`, so making a key takes no second device and no dealing, and a
//!   reshare of the root reshares every key.
//! * **A signature** is FROST(Ed25519, SHA-512), RFC 9591, by two members:
//!   an ordinary Ed25519 signature under `A`. The asker commits first and
//!   sends its commitment with the message; the co-signer answers with its
//!   commitment and its signature share ([`cosign`]); the asker adds its own
//!   share and aggregates ([`sign_share`], [`aggregate`]). The binding
//!   factors of FROST are what make it safe for one signer to see the
//!   other's commitment before choosing its own.
//! * **What is signed.** Only a [`Signable`]: an SSH sign-in or an SSH
//!   signature of a named kind, parsed by each device from the bytes it
//!   signs. No function here signs other bytes.
//!
//! The rounds are `frost-ed25519`'s; this module gives it our shares. Nonces
//! are single-use by type ([`Nonces`] is moved into [`sign_share`]), live
//! only in memory, and are wiped when dropped.

use crate::error::{Error, Result};
use crate::group::{DeviceId, Ed25519, EdPublic, VaultCurve};
use crate::sharing::{KeyShare, PublicShares};
use crate::ssh::Signable;
use curve25519_dalek::{EdwardsPoint, Scalar};
use frost_ed25519 as frost;
use std::collections::BTreeMap;
use zeroize::Zeroize;

const KEY_DST: &[u8] = b"vulti/ssh-key/v1";

/// The length of a key id.
pub const KEY_ID_LEN: usize = 16;

/// A member's share of the signing root.
pub type RootShare = KeyShare<Ed25519>;
/// A scalar of the signing root's field: what a dealer sends a member.
pub type RootScalar = Scalar;

const KEPT_AAD: &[u8] = b"vulti/ssh-root/v1";

/// A device's share of the signing root (as bytes), sealed to its own
/// hardware key-agreement key, to keep beside its quick store: with it the
/// device signs while its vault is locked, after one user check
/// ([`open_kept`]). It carries no share of the vault key.
pub fn seal_kept(
    device_key: &p256::PublicKey,
    share: &[u8],
    rng: &mut impl rand_core::CryptoRng,
) -> Result<Vec<u8>> {
    crate::seal::seal(device_key, share, KEPT_AAD, rng)
}

/// Opens what [`seal_kept`] sealed to this device's key: one hardware-key
/// operation (one user approval). Nothing else sealed to the key opens here.
pub fn open_kept(
    device: &dyn crate::quick::DeviceKey,
    own_public: &p256::PublicKey,
    sealed: &[u8],
) -> Result<Vec<u8>> {
    crate::share::open_with_key(device, own_public, sealed, KEPT_AAD)
}

/// The context of the dealings that make a signing root during a reshare
/// of the vault key `vault_public` (SEC1) from `epoch` by `participants`:
/// every dealer and member derives the same one.
pub fn root_context(vault_public: &[u8], epoch: u32, participants: &[DeviceId]) -> Vec<u8> {
    [
        &b"vulti/sign-root/v1"[..],
        vault_public,
        &epoch.to_be_bytes(),
        participants,
    ]
    .concat()
}

/// The OS generator for `rand_core` 0.6, which `frost-ed25519` uses.
struct Rng;

impl frost::rand_core::RngCore for Rng {
    fn next_u32(&mut self) -> u32 {
        let mut b = [0u8; 4];
        self.fill_bytes(&mut b);
        u32::from_le_bytes(b)
    }
    fn next_u64(&mut self) -> u64 {
        let mut b = [0u8; 8];
        self.fill_bytes(&mut b);
        u64::from_le_bytes(b)
    }
    fn fill_bytes(&mut self, dst: &mut [u8]) {
        getrandom::fill(dst).expect("the system random generator failed");
    }
    fn try_fill_bytes(
        &mut self,
        dst: &mut [u8],
    ) -> core::result::Result<(), frost::rand_core::Error> {
        self.fill_bytes(dst);
        Ok(())
    }
}

impl frost::rand_core::CryptoRng for Rng {}

fn tweak(root: &EdPublic, key_id: &[u8]) -> Result<Scalar> {
    if key_id.len() != KEY_ID_LEN {
        return Err(Error::Malformed);
    }
    Ok(Ed25519::hash_to_scalar(
        KEY_DST,
        &[&root.to_bytes(), key_id],
    ))
}

fn moved(p: &EdPublic, t: &Scalar) -> Result<EdPublic> {
    Ed25519::public(Ed25519::point(p) + EdwardsPoint::mul_base(t))
}

/// The public key of the key `key_id`: 32 bytes, as in `ssh-ed25519`.
pub fn public_key(public: &PublicShares<Ed25519>, key_id: &[u8]) -> Result<[u8; 32]> {
    let t = tweak(&public.group_public, key_id)?;
    Ok(moved(&public.group_public, &t)?.to_bytes())
}

fn ident(id: DeviceId) -> Result<frost::Identifier> {
    frost::Identifier::try_from(id as u16).map_err(|_| Error::BadDeviceId)
}

fn verifying_key(public: &PublicShares<Ed25519>, t: &Scalar) -> Result<frost::VerifyingKey> {
    frost::VerifyingKey::deserialize(&moved(&public.group_public, t)?.to_bytes())
        .map_err(|_| Error::BadPoint)
}

fn verifying_share(
    public: &PublicShares<Ed25519>,
    id: DeviceId,
    t: &Scalar,
) -> Result<frost::keys::VerifyingShare> {
    let vs = public
        .verification_shares
        .get(&id)
        .ok_or(Error::BadDeviceId)?;
    frost::keys::VerifyingShare::deserialize(&moved(vs, t)?.to_bytes()).map_err(|_| Error::BadPoint)
}

/// `share`, as this member's share of the key `key_id`.
fn key_package(share: &RootShare, key_id: &[u8]) -> Result<frost::keys::KeyPackage> {
    let t = tweak(&share.public.group_public, key_id)?;
    let mut s = share.secret + t;
    let mut bytes = s.to_bytes();
    let signing = frost::keys::SigningShare::deserialize(&bytes);
    s.zeroize();
    bytes.zeroize();
    Ok(frost::keys::KeyPackage::new(
        ident(share.id)?,
        signing.map_err(|_| Error::Malformed)?,
        verifying_share(&share.public, share.id, &t)?,
        verifying_key(&share.public, &t)?,
        share.public.threshold as u16,
    ))
}

fn public_package(
    public: &PublicShares<Ed25519>,
    key_id: &[u8],
) -> Result<frost::keys::PublicKeyPackage> {
    let t = tweak(&public.group_public, key_id)?;
    let shares = public
        .verification_shares
        .keys()
        .map(|id| Ok((ident(*id)?, verifying_share(public, *id, &t)?)))
        .collect::<Result<BTreeMap<_, _>>>()?;
    Ok(frost::keys::PublicKeyPackage::new(
        shares,
        verifying_key(public, &t)?,
        Some(public.threshold as u16),
    ))
}

/// A signer's secret nonces for one signature. Moved into [`sign_share`],
/// so they sign once; never written anywhere; wiped when dropped.
pub struct Nonces {
    inner: frost::round1::SigningNonces,
    key_id: [u8; KEY_ID_LEN],
}

/// Round one: this member's nonces for one signature with the key `key_id`,
/// and the commitment to send the other signer.
pub fn commit(share: &RootShare, key_id: &[u8]) -> Result<(Nonces, Vec<u8>)> {
    let package = key_package(share, key_id)?;
    let (inner, commitments) = frost::round1::commit(package.signing_share(), &mut Rng);
    let nonces = Nonces {
        inner,
        key_id: key_id.try_into().map_err(|_| Error::Malformed)?,
    };
    // On the wire: the hiding point then the binding point, 64 bytes.
    let mut out = commitments
        .hiding()
        .serialize()
        .map_err(|_| Error::Malformed)?;
    out.extend(
        commitments
            .binding()
            .serialize()
            .map_err(|_| Error::Malformed)?,
    );
    Ok((nonces, out))
}

/// A commitment as [`commit`] writes it.
fn commitment(bytes: &[u8]) -> Result<frost::round1::SigningCommitments> {
    if bytes.len() != 64 {
        return Err(Error::SignFailed);
    }
    let point =
        |b: &[u8]| frost::round1::NonceCommitment::deserialize(b).map_err(|_| Error::SignFailed);
    Ok(frost::round1::SigningCommitments::new(
        point(&bytes[..32])?,
        point(&bytes[32..])?,
    ))
}

/// The signing package of `message` for exactly the signers in
/// `commitments`, after checking that `message` is a request for this key.
fn signing_package(
    public: &PublicShares<Ed25519>,
    key_id: &[u8],
    message: &Signable,
    commitments: &BTreeMap<DeviceId, Vec<u8>>,
) -> Result<frost::SigningPackage> {
    if commitments.len() != public.threshold as usize {
        return Err(Error::NotEnoughDevices {
            need: public.threshold as usize,
            have: commitments.len(),
        });
    }
    message.check_ed25519(&public_key(public, key_id)?)?;
    let commitments = commitments
        .iter()
        .map(|(id, c)| Ok((ident(*id)?, commitment(c)?)))
        .collect::<Result<BTreeMap<_, _>>>()?;
    Ok(frost::SigningPackage::new(commitments, message.bytes()))
}

/// Round two: this member's share of the signature of `message` under the
/// key `key_id`. `commitments` holds both signers' commitments, this
/// member's included; `nonces` are the ones behind its own.
pub fn sign_share(
    share: &RootShare,
    key_id: &[u8],
    message: &Signable,
    commitments: &BTreeMap<DeviceId, Vec<u8>>,
    nonces: Nonces,
) -> Result<Vec<u8>> {
    if nonces.key_id != key_id || !commitments.contains_key(&share.id) {
        return Err(Error::SignFailed);
    }
    let package = signing_package(&share.public, key_id, message, commitments)?;
    let signed = frost::round2::sign(&package, &nonces.inner, &key_package(share, key_id)?)
        .map_err(|_| Error::SignFailed)?;
    Ok(signed.serialize())
}

/// What the co-signer sends back: its commitment and its signature share.
pub struct Cosigned {
    pub commitment: Vec<u8>,
    pub share: Vec<u8>,
}

/// The co-signer's whole part, in one step: commit, then sign with the
/// asker's commitment (`asker`, `asker_commitment`) and its own. ONLY call
/// after authenticating the asking device and getting the user's approval
/// of what `message` is.
pub fn cosign(
    share: &RootShare,
    key_id: &[u8],
    message: &Signable,
    asker: DeviceId,
    asker_commitment: &[u8],
) -> Result<Cosigned> {
    if asker == share.id {
        return Err(Error::BadDeviceId);
    }
    let (nonces, commitment) = commit(share, key_id)?;
    let commitments = BTreeMap::from([
        (asker, asker_commitment.to_vec()),
        (share.id, commitment.clone()),
    ]);
    let share = sign_share(share, key_id, message, &commitments, nonces)?;
    Ok(Cosigned { commitment, share })
}

/// The signature from both signers' shares: 64 bytes, a plain Ed25519
/// signature of `message` under the key `key_id`, checked before it is
/// returned. [`Error::SignFailed`] when a share is wrong.
pub fn aggregate(
    public: &PublicShares<Ed25519>,
    key_id: &[u8],
    message: &Signable,
    commitments: &BTreeMap<DeviceId, Vec<u8>>,
    shares: &BTreeMap<DeviceId, Vec<u8>>,
) -> Result<[u8; 64]> {
    let package = signing_package(public, key_id, message, commitments)?;
    let shares = shares
        .iter()
        .map(|(id, s)| {
            let s = frost::round2::SignatureShare::deserialize(s).map_err(|_| Error::SignFailed)?;
            Ok((ident(*id)?, s))
        })
        .collect::<Result<BTreeMap<_, _>>>()?;
    let signature = frost::aggregate(&package, &shares, &public_package(public, key_id)?)
        .map_err(|_| Error::SignFailed)?;
    signature
        .serialize()
        .map_err(|_| Error::SignFailed)?
        .try_into()
        .map_err(|_| Error::SignFailed)
}
