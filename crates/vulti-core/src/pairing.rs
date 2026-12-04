//! Device pairing and the encrypted session between two devices.
//!
//! Every device has a long-term **identity key** (P-256 ECDSA, held in the
//! Secure Enclave / Android Keystore). Two devices open a session with a
//! three-step handshake:
//!
//! ```text
//! initiator (shows QR)                         responder (scans QR)
//!   Offer  ── QR: session id, identity, ephemeral key, secret ──▶
//!          ◀── Response: identity, ephemeral key, proof ────────
//!   Finish ── proof ───────────────────────────────────────────▶
//! ```
//!
//! Session keys come from an ephemeral Diffie-Hellman exchange, salted with
//! the secret from the QR, so they are forward-secret and useless to anyone
//! who did not see the QR. Both sides sign the transcript with their identity
//! key.
//!
//! **Version 2** (`docs/PQ-HYBRID.md` 6) is hybrid. The ephemerals are
//! P-384, the response also carries a one-time ML-KEM-768 encapsulation key,
//! and the finish carries the ciphertext. The session keys need both shared
//! secrets, so traffic recorded today stays closed if P-256 or P-384 falls.
//! There are still three messages. [`Initiator::new`] makes version 2 offers.
//! A responder still answers version 1 offers from older builds. A version 2
//! offer cannot be turned into a version 1 one in transit: the initiator
//! checks the responder's signature over its own offer.
//!
//! **Version 3** (step 3) is version 2 plus the post-quantum half of each
//! device's identity: the response and the finish each carry the sender's
//! ML-DSA-65 public key and an ML-DSA signature over the same transcript the
//! ECDSA signature covers. The offer is version 2's with version byte 3. A
//! device makes version 3 offers once it has an ML-DSA key.
//!
//! A pinned identity is a [`Pin`]: the P-256 key, and the ML-DSA key once
//! it is known. A pin with an ML-DSA key needs both signatures, so a peer
//! pinned that way is refused on version 1 or 2. A pin without one (a device
//! paired before step 3) still links with ECDSA alone until the one-shot
//! migration; when such a peer shows an ML-DSA key, [`Session::peer_pq`]
//! carries it so the app can upgrade the pin.
//!
//! Who is on the other end is decided by the caller:
//!
//! * **First pairing**: no device is known yet (`allowed = None`). The
//!   responder trusts the identity in the QR it physically scanned; the
//!   initiator trusts whoever proves knowledge of the QR secret. Both sides
//!   then show [`Session::code`]; the user confirms they match before the app
//!   pins the peer. This catches someone who photographed the QR.
//! * **Every later session** (unlock, reshare): pass the pinned identities as
//!   `allowed`. A device that is not in the list is refused before any vault
//!   material moves.
//!
//! The offer may also be relayed over the network instead of a QR (e.g. phone
//! ↔ backup device via the Mac during setup). That is safe only with pinned
//! identities, since the relay sees the secret.
//!
//! Transport (local network, relay server, Bluetooth) is the app's business;
//! every message here is an opaque byte string.

use crate::error::{Error, Result};
use crate::group::{dec, enc, pk, DeviceId};
use crate::pq_identity::{self, PqIdentity, PqPublic};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hkdf::Hkdf;
use libcrux_ml_kem::mlkem768::{self, MlKem768Ciphertext, MlKem768PublicKey};
use p256::ecdsa::signature::{Signer, Verifier};
use p256::ecdsa::{Signature, SigningKey, VerifyingKey};
use p256::elliptic_curve::point::AffineCoordinates;
use p256::elliptic_curve::sec1::ToSec1Point;
use p256::elliptic_curve::subtle::ConstantTimeEq;
use p256::elliptic_curve::Field;
use p256::elliptic_curve::Generate as _;
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use zeroize::Zeroize;

const DST: &[u8] = b"vulti/handshake/v1";
const DST2: &[u8] = b"vulti/handshake/v2";
const DST3: &[u8] = b"vulti/handshake/v3";
const QR_PREFIX: &str = "VULTI1:";
const OFFER_LEN: usize = 2 + 16 + 33 + 33 + 16;
const OFFER_LEN_V2: usize = 2 + 16 + 33 + P384_LEN + 16;
const TAG_LEN: usize = 32;
const P384_LEN: usize = 49;
const EK_LEN: usize = 1184;
const CT_LEN: usize = 1088;

/// A device's long-term signing key. Implemented by the platform on top of
/// hardware; signatures are ECDSA P-256 over SHA-256, DER-encoded, which is
/// what the Secure Enclave and Android Keystore produce natively.
pub trait IdentityKey {
    fn public_key(&self) -> Result<PublicKey>;
    fn sign(&self, message: &[u8]) -> Result<Vec<u8>>;
    /// The post-quantum half (ML-DSA-65), kept in software. `None` on a
    /// device that has none yet: it makes version 2 offers.
    fn pq(&self) -> Result<Option<PqIdentity>> {
        Ok(None)
    }
}

/// In-memory identity key, for tests and development only.
pub struct SoftwareIdentity(SigningKey, Option<PqIdentity>);

impl SoftwareIdentity {
    /// Both halves, as every device has from step 3.
    pub fn generate(rng: &mut impl CryptoRng) -> Self {
        let ec = SigningKey::generate_from_rng(&mut *rng);
        Self(ec, Some(PqIdentity::generate(rng)))
    }

    /// P-256 alone, as a device paired before step 3. Only for tests of the
    /// older path.
    #[doc(hidden)]
    pub fn generate_p256_only(rng: &mut impl CryptoRng) -> Self {
        Self(SigningKey::generate_from_rng(rng), None)
    }
}

impl IdentityKey for SoftwareIdentity {
    fn public_key(&self) -> Result<PublicKey> {
        Ok(PublicKey::from(self.0.verifying_key()))
    }
    fn sign(&self, message: &[u8]) -> Result<Vec<u8>> {
        let sig: Signature = self.0.sign(message);
        Ok(sig.to_der().as_bytes().to_vec())
    }
    fn pq(&self) -> Result<Option<PqIdentity>> {
        Ok(self.1.clone())
    }
}

/// A pinned peer identity: its P-256 key, and its ML-DSA key once known.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Pin {
    pub ec: PublicKey,
    pub pq: Option<PqPublic>,
}

impl Pin {
    /// A pin from before step 3: P-256 alone.
    pub fn legacy(ec: PublicKey) -> Self {
        Self { ec, pq: None }
    }

    /// This device's own identity, as its peers pin it.
    pub fn from_identity(identity: &dyn IdentityKey) -> Result<Self> {
        Ok(Self {
            ec: identity.public_key()?,
            pq: identity.pq()?.map(|p| p.public()),
        })
    }

    /// The identity a session saw: what to pin after first pairing.
    pub fn of(session: &Session) -> Self {
        Self {
            ec: session.peer,
            pq: session.peer_pq.clone(),
        }
    }
}

/// What the session is for. Bound into the keys, and shown to the user on
/// the approving device ("Mac wants to unlock").
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[repr(u8)]
pub enum Purpose {
    /// First contact: exchange and pin identity keys, run vault setup.
    Pair = 1,
    /// Full unlock of the vault.
    Unlock = 2,
    /// Replace a lost device.
    Reshare = 3,
    /// Hand shared logins to someone else's device, or refresh them.
    Share = 4,
    /// Automatic sync on the local network: no QR, the offer is sent over
    /// the connection, and both sides always pin.
    Sync = 5,
}

impl Purpose {
    fn from_u8(v: u8) -> Result<Self> {
        match v {
            1 => Ok(Self::Pair),
            2 => Ok(Self::Unlock),
            3 => Ok(Self::Reshare),
            4 => Ok(Self::Share),
            5 => Ok(Self::Sync),
            _ => Err(Error::Malformed),
        }
    }
}

/// The initiator's ephemeral key: its curve says the handshake version.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ephemeral {
    /// Version 1: P-256 ECDH only.
    P256(PublicKey),
    /// Version 2: P-384 ECDH, with ML-KEM-768 in the next two messages.
    P384(p384::PublicKey),
}

/// The initiator's opening message, normally shown as a QR code.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Offer {
    pub purpose: Purpose,
    pub session_id: [u8; 16],
    pub identity: PublicKey,
    pub ephemeral: Ephemeral,
    pub secret: [u8; 16],
    /// Version 3: both sides sign with ML-DSA as well. Only with a P-384
    /// ephemeral.
    pub pq_identity: bool,
}

impl Offer {
    /// The handshake version: 1, 2 for the hybrid handshake, 3 when the
    /// identities are hybrid too.
    pub fn version(&self) -> u8 {
        match self.ephemeral {
            Ephemeral::P256(_) => 1,
            Ephemeral::P384(_) if self.pq_identity => 3,
            Ephemeral::P384(_) => 2,
        }
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = vec![self.version(), self.purpose as u8];
        out.extend_from_slice(&self.session_id);
        out.extend_from_slice(&enc(&self.identity));
        match &self.ephemeral {
            Ephemeral::P256(e) => out.extend_from_slice(&enc(e)),
            Ephemeral::P384(e) => out.extend_from_slice(&enc384(e)),
        }
        out.extend_from_slice(&self.secret);
        out
    }

    pub fn from_bytes(b: &[u8]) -> Result<Self> {
        let (len, eph_len) = match b.first() {
            Some(1) => (OFFER_LEN, 33),
            Some(2 | 3) => (OFFER_LEN_V2, P384_LEN),
            _ => return Err(Error::Malformed),
        };
        if b.len() != len {
            return Err(Error::Malformed);
        }
        let eph = &b[51..51 + eph_len];
        Ok(Self {
            purpose: Purpose::from_u8(b[1])?,
            session_id: b[2..18].try_into().unwrap(),
            identity: dec(&b[18..51])?,
            ephemeral: if eph_len == 33 {
                Ephemeral::P256(dec(eph)?)
            } else {
                Ephemeral::P384(dec384(eph)?)
            },
            secret: b[51 + eph_len..].try_into().unwrap(),
            pq_identity: b[0] == 3,
        })
    }

    /// Text for a QR code. Upper-case hex, so the QR can use its compact
    /// alphanumeric mode (239 characters for version 2, 207 for version 1).
    pub fn to_qr(&self) -> String {
        format!("{QR_PREFIX}{}", hex::encode_upper(self.to_bytes()))
    }

    pub fn from_qr(text: &str) -> Result<Self> {
        let body = text
            .trim()
            .strip_prefix(QR_PREFIX)
            .ok_or(Error::Malformed)?;
        Self::from_bytes(&hex::decode(body).map_err(|_| Error::Malformed)?)
    }
}

struct Keys {
    initiator_to_responder: [u8; 32],
    responder_to_initiator: [u8; 32],
    confirm_initiator: [u8; TAG_LEN],
    confirm_responder: [u8; TAG_LEN],
    code: String,
}

impl Drop for Keys {
    fn drop(&mut self) {
        self.initiator_to_responder.zeroize();
        self.responder_to_initiator.zeroize();
    }
}

fn transcript(offer: &Offer, responder_id: &PublicKey, responder_eph: &PublicKey) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(DST);
    h.update(offer.to_bytes());
    h.update(enc(responder_id));
    h.update(enc(responder_eph));
    h.finalize().into()
}

fn enc384(p: &p384::PublicKey) -> [u8; P384_LEN] {
    let mut out = [0u8; P384_LEN];
    out.copy_from_slice(p.to_sec1_point(true).as_bytes());
    out
}

fn dec384(b: &[u8]) -> Result<p384::PublicKey> {
    p384::PublicKey::from_sec1_bytes(b).map_err(|_| Error::BadPoint)
}

/// x-coordinate of `secret · peer` on P-384. Refuses the identity.
fn ecdh384(secret: &p384::Scalar, peer: &p384::PublicKey) -> Result<[u8; 48]> {
    let shared = p384::PublicKey::from_affine((peer.to_projective() * secret).to_affine())
        .map_err(|_| Error::BadPoint)?;
    Ok(shared.as_affine().x().into())
}

/// The domain of a version 2 or 3 handshake.
fn dst2(offer: &Offer) -> &'static [u8] {
    if offer.pq_identity {
        DST3
    } else {
        DST2
    }
}

/// Version 2 and 3, first transcript: the offer and the whole response but
/// its confirm tag and signatures (in version 3, with the responder's ML-DSA
/// key).
fn transcript2(
    offer: &Offer,
    responder_id: &PublicKey,
    responder_eph: &p384::PublicKey,
    ek: &[u8],
    responder_pq: Option<&PqPublic>,
) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(dst2(offer));
    h.update(offer.to_bytes());
    h.update(enc(responder_id));
    h.update(enc384(responder_eph));
    h.update(ek);
    if let Some(pq) = responder_pq {
        h.update(pq.0);
    }
    h.finalize().into()
}

/// Version 2 and 3, final transcript: the first one and the KEM ciphertext
/// (in version 3, with the initiator's ML-DSA key).
fn transcript2_final(
    offer: &Offer,
    th1: &[u8; 32],
    ct: &[u8],
    initiator_pq: Option<&PqPublic>,
) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(dst2(offer));
    h.update(th1);
    h.update(ct);
    if let Some(pq) = initiator_pq {
        h.update(pq.0);
    }
    h.finalize().into()
}

/// Version 2, before the KEM: only the responder's confirm tag, which
/// proves it saw the QR.
fn confirm_responder2(secret: &[u8; 16], x: &[u8; 48], th1: &[u8; 32]) -> [u8; TAG_LEN] {
    let mut ikm = [x.as_slice(), th1].concat();
    let hk = Hkdf::<Sha256>::new(Some(secret), &ikm);
    ikm.zeroize();
    let mut tag = [0u8; TAG_LEN];
    hk.expand(b"vulti/hs2/confirm/r", &mut tag)
        .expect("valid length");
    tag
}

/// Version 2 session keys: both shared secrets, under the QR secret.
fn schedule2(secret: &[u8; 16], x: &[u8; 48], ss: &[u8; 32], th2: &[u8; 32]) -> Keys {
    let mut ikm = [x.as_slice(), ss, th2].concat();
    let hk = Hkdf::<Sha256>::new(Some(secret), &ikm);
    ikm.zeroize();
    let mut keys = Keys {
        initiator_to_responder: [0; 32],
        responder_to_initiator: [0; 32],
        confirm_initiator: [0; TAG_LEN],
        confirm_responder: [0; TAG_LEN],
        code: String::new(),
    };
    let mut code = [0u8; 4];
    hk.expand(b"vulti/hs2/key/i2r", &mut keys.initiator_to_responder)
        .expect("valid length");
    hk.expand(b"vulti/hs2/key/r2i", &mut keys.responder_to_initiator)
        .expect("valid length");
    hk.expand(b"vulti/hs2/confirm/i", &mut keys.confirm_initiator)
        .expect("valid length");
    hk.expand(b"vulti/hs2/code", &mut code)
        .expect("valid length");
    keys.code = format!("{:06}", u32::from_be_bytes(code) % 1_000_000);
    keys
}

fn schedule(
    secret: &[u8; 16],
    my_eph: &Scalar,
    peer_eph: &PublicKey,
    th: &[u8; 32],
) -> Result<Keys> {
    let shared = pk(peer_eph.to_projective() * my_eph)?;
    let mut ikm = [0u8; 64];
    ikm[..32].copy_from_slice(&shared.as_affine().x());
    ikm[32..].copy_from_slice(th);
    let hk = Hkdf::<Sha256>::new(Some(secret), &ikm);
    ikm.zeroize();
    let mut keys = Keys {
        initiator_to_responder: [0; 32],
        responder_to_initiator: [0; 32],
        confirm_initiator: [0; TAG_LEN],
        confirm_responder: [0; TAG_LEN],
        code: String::new(),
    };
    let mut code = [0u8; 4];
    hk.expand(b"vulti/hs/key/i2r", &mut keys.initiator_to_responder)
        .expect("valid length");
    hk.expand(b"vulti/hs/key/r2i", &mut keys.responder_to_initiator)
        .expect("valid length");
    hk.expand(b"vulti/hs/confirm/i", &mut keys.confirm_initiator)
        .expect("valid length");
    hk.expand(b"vulti/hs/confirm/r", &mut keys.confirm_responder)
        .expect("valid length");
    hk.expand(b"vulti/hs/code", &mut code)
        .expect("valid length");
    keys.code = format!("{:06}", u32::from_be_bytes(code) % 1_000_000);
    Ok(keys)
}

fn signed_message(role: &[u8], th: &[u8; 32]) -> Vec<u8> {
    [DST, role, th].concat()
}

fn signed_message2(offer: &Offer, role: &[u8], th: &[u8; 32]) -> Vec<u8> {
    [dst2(offer), role, th].concat()
}

fn verify(identity: &PublicKey, role: &[u8], th: &[u8; 32], der: &[u8]) -> Result<()> {
    verify_message(identity, &signed_message(role, th), der)
}

fn verify_message(identity: &PublicKey, message: &[u8], der: &[u8]) -> Result<()> {
    let sig = Signature::from_der(der).map_err(|_| Error::HandshakeFailed)?;
    VerifyingKey::from(identity)
        .verify(message, &sig)
        .map_err(|_| Error::HandshakeFailed)
}

/// The pin for `identity`: `None` during first pairing (`allowed = None`),
/// an error if the device is not pinned.
fn find_pin<'a>(identity: &PublicKey, allowed: Option<&'a [Pin]>) -> Result<Option<&'a Pin>> {
    match allowed {
        None => Ok(None),
        Some(list) => list
            .iter()
            .find(|p| p.ec == *identity)
            .map(Some)
            .ok_or(Error::UnknownDevice),
    }
}

/// A pin with an ML-DSA key needs the peer to have shown that same key
/// (and signed with it). A pin without one takes any.
fn check_pq(pin: Option<&Pin>, shown: Option<&PqPublic>) -> Result<()> {
    match pin.and_then(|p| p.pq.as_ref()) {
        Some(want) if shown != Some(want) => Err(Error::UnknownDevice),
        _ => Ok(()),
    }
}

/// The signed end of a message: the ML-DSA key (version 3), the tag, the
/// ML-DSA signature (empty in version 2) and the ECDSA signature (DER).
type Signed<'a> = (Option<PqPublic>, &'a [u8], &'a [u8], &'a [u8]);

/// Splits `ML-DSA key || tag || ML-DSA signature || DER` (version 3) or
/// `tag || DER` (version 2) off the end of a message.
fn split_signed(rest: &[u8], v3: bool) -> Result<Signed<'_>> {
    if v3 {
        let fixed = pq_identity::PUBLIC_LEN + TAG_LEN + pq_identity::SIG_LEN;
        if rest.len() <= fixed {
            return Err(Error::Malformed);
        }
        let (pq, rest) = rest.split_at(pq_identity::PUBLIC_LEN);
        let (tag, rest) = rest.split_at(TAG_LEN);
        let (pq_sig, der) = rest.split_at(pq_identity::SIG_LEN);
        Ok((Some(PqPublic::from_bytes(pq)?), tag, pq_sig, der))
    } else {
        if rest.len() <= TAG_LEN {
            return Err(Error::Malformed);
        }
        let (tag, der) = rest.split_at(TAG_LEN);
        Ok((None, tag, &[], der))
    }
}

/// Both signatures of a version 3 message, or ECDSA alone in version 2.
fn verify_both(
    identity: &PublicKey,
    pq: Option<&PqPublic>,
    message: &[u8],
    pq_sig: &[u8],
    der: &[u8],
) -> Result<()> {
    verify_message(identity, message, der)?;
    match pq {
        Some(pq) => pq.verify(message, pq_sig),
        None => Ok(()),
    }
}

/// This device's ML-DSA key and signature, appended to a version 3 message.
fn sign_pq(
    pq: &PqIdentity,
    message: &[u8],
    rng: &mut impl CryptoRng,
) -> Result<[u8; pq_identity::SIG_LEN]> {
    pq.sign(message, rng)
}

enum EphemeralSecret {
    P256(Scalar),
    P384(p384::Scalar),
}

/// The side that shows the QR.
pub struct Initiator {
    offer: Offer,
    ephemeral: EphemeralSecret,
}

impl Drop for Initiator {
    fn drop(&mut self) {
        match &mut self.ephemeral {
            EphemeralSecret::P256(s) => s.zeroize(),
            EphemeralSecret::P384(s) => s.zeroize(),
        }
    }
}

impl Initiator {
    /// A version 3 offer, or version 2 from a device with no ML-DSA key.
    pub fn new(
        purpose: Purpose,
        identity: &dyn IdentityKey,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        let eph = p384::Scalar::random(&mut *rng);
        let public =
            p384::PublicKey::from_affine((p384::ProjectivePoint::GENERATOR * eph).to_affine())
                .map_err(|_| Error::BadPoint)?;
        let mut me = Self::with(
            purpose,
            identity,
            Ephemeral::P384(public),
            EphemeralSecret::P384(eph),
            rng,
        )?;
        me.offer.pq_identity = identity.pq()?.is_some();
        Ok(me)
    }

    /// A version 1 offer, as builds before the hybrid handshake make. Only
    /// for tests of the older path; nothing should show one.
    #[doc(hidden)]
    pub fn new_v1(
        purpose: Purpose,
        identity: &dyn IdentityKey,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        let eph = Scalar::random(&mut *rng);
        let public = pk(ProjectivePoint::GENERATOR * eph)?;
        Self::with(
            purpose,
            identity,
            Ephemeral::P256(public),
            EphemeralSecret::P256(eph),
            rng,
        )
    }

    fn with(
        purpose: Purpose,
        identity: &dyn IdentityKey,
        ephemeral: Ephemeral,
        secret_eph: EphemeralSecret,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        let mut session_id = [0u8; 16];
        let mut secret = [0u8; 16];
        rng.fill_bytes(&mut session_id);
        rng.fill_bytes(&mut secret);
        let offer = Offer {
            purpose,
            session_id,
            identity: identity.public_key()?,
            ephemeral,
            secret,
            pq_identity: false,
        };
        Ok(Self {
            offer,
            ephemeral: secret_eph,
        })
    }

    pub fn offer(&self) -> &Offer {
        &self.offer
    }

    /// Process the responder's reply. Returns the finish message to send
    /// back, and the open session. `allowed` is the list of pinned peer
    /// identities, or `None` only during first pairing.
    pub fn finish(
        self,
        identity: &dyn IdentityKey,
        response: &[u8],
        allowed: Option<&[Pin]>,
        rng: &mut impl CryptoRng,
    ) -> Result<(Vec<u8>, Session)> {
        match &self.ephemeral {
            EphemeralSecret::P256(eph) => self.finish_v1(eph, identity, response, allowed),
            EphemeralSecret::P384(eph) => self.finish_v2(eph, identity, response, allowed, rng),
        }
    }

    fn finish_v2(
        &self,
        eph: &p384::Scalar,
        identity: &dyn IdentityKey,
        response: &[u8],
        allowed: Option<&[Pin]>,
        rng: &mut impl CryptoRng,
    ) -> Result<(Vec<u8>, Session)> {
        const FIXED: usize = 33 + P384_LEN + EK_LEN;
        let v3 = self.offer.pq_identity;
        if response.len() <= FIXED {
            return Err(Error::Malformed);
        }
        let peer = dec(&response[..33])?;
        let peer_eph = dec384(&response[33..33 + P384_LEN])?;
        let ek: [u8; EK_LEN] = response[33 + P384_LEN..FIXED]
            .try_into()
            .expect("length checked");
        let (peer_pq, tag, pq_sig, sig) = split_signed(&response[FIXED..], v3)?;
        let pin = find_pin(&peer, allowed)?;
        check_pq(pin, peer_pq.as_ref())?;
        let th1 = transcript2(&self.offer, &peer, &peer_eph, &ek, peer_pq.as_ref());
        let mut x = ecdh384(eph, &peer_eph)?;
        // The tag proves the responder saw the QR; the signatures prove it
        // holds the identity keys it claims, and cover this whole offer, so
        // an offer answered at a lower version never gets here.
        let mut expected = confirm_responder2(&self.offer.secret, &x, &th1);
        let tag_ok = bool::from(expected.ct_eq(tag));
        expected.zeroize();
        if !tag_ok {
            x.zeroize();
            return Err(Error::HandshakeFailed);
        }
        let signed = signed_message2(&self.offer, b"/responder", &th1);
        if let Err(e) = verify_both(&peer, peer_pq.as_ref(), &signed, pq_sig, sig) {
            x.zeroize();
            return Err(e);
        }
        let my_pq = if v3 {
            match identity.pq() {
                Ok(Some(pq)) => Some(pq),
                Ok(None) => {
                    x.zeroize();
                    return Err(Error::DeviceKey("no ML-DSA key".into()));
                }
                Err(e) => {
                    x.zeroize();
                    return Err(e);
                }
            }
        } else {
            None
        };
        let my_pq_public = my_pq.as_ref().map(PqIdentity::public);
        let ek = MlKem768PublicKey::from(ek);
        if !mlkem768::validate_public_key(&ek) {
            x.zeroize();
            return Err(Error::HandshakeFailed);
        }
        let mut m = [0u8; 32];
        rng.fill_bytes(&mut m);
        let (ct, mut ss) = mlkem768::encapsulate(&ek, m);
        m.zeroize();
        let th2 = transcript2_final(&self.offer, &th1, ct.as_slice(), my_pq_public.as_ref());
        let keys = schedule2(&self.offer.secret, &x, &ss, &th2);
        x.zeroize();
        ss.zeroize();
        let signed = signed_message2(&self.offer, b"/initiator", &th2);
        let mut finish = ct.as_slice().to_vec();
        if let (Some(pq), Some(public)) = (&my_pq, &my_pq_public) {
            finish.extend_from_slice(&public.0);
            finish.extend_from_slice(&keys.confirm_initiator);
            finish.extend_from_slice(&sign_pq(pq, &signed, rng)?);
        } else {
            finish.extend_from_slice(&keys.confirm_initiator);
        }
        finish.extend_from_slice(&identity.sign(&signed)?);
        Ok((
            finish,
            Session {
                purpose: self.offer.purpose,
                session_id: self.offer.session_id,
                peer,
                peer_pq,
                code: keys.code.clone(),
                send: Direction::new(&keys.initiator_to_responder),
                recv: Direction::new(&keys.responder_to_initiator),
            },
        ))
    }

    fn finish_v1(
        &self,
        eph: &Scalar,
        identity: &dyn IdentityKey,
        response: &[u8],
        allowed: Option<&[Pin]>,
    ) -> Result<(Vec<u8>, Session)> {
        if response.len() < 66 + TAG_LEN {
            return Err(Error::Malformed);
        }
        let peer = dec(&response[..33])?;
        let peer_eph = dec(&response[33..66])?;
        let (tag, sig) = response[66..].split_at(TAG_LEN);
        check_pq(find_pin(&peer, allowed)?, None)?;
        let th = transcript(&self.offer, &peer, &peer_eph);
        let keys = schedule(&self.offer.secret, eph, &peer_eph, &th)?;
        // The tag proves the responder saw the QR; the signature proves it
        // holds the identity key it claims.
        if !bool::from(keys.confirm_responder.ct_eq(tag)) {
            return Err(Error::HandshakeFailed);
        }
        verify(&peer, b"/responder", &th, sig)?;
        let mut finish = keys.confirm_initiator.to_vec();
        finish.extend_from_slice(&identity.sign(&signed_message(b"/initiator", &th))?);
        let session = Session {
            purpose: self.offer.purpose,
            session_id: self.offer.session_id,
            peer,
            peer_pq: None,
            code: keys.code.clone(),
            send: Direction::new(&keys.initiator_to_responder),
            recv: Direction::new(&keys.responder_to_initiator),
        };
        Ok((finish, session))
    }
}

/// The side that scanned the QR, waiting for the initiator's finish message.
/// There is deliberately no way to send or receive until [`Self::complete`]
/// has verified the initiator.
pub struct Responder {
    offer: Offer,
    state: Pending,
    /// The initiator's pin, checked against the ML-DSA key in its finish.
    pin: Option<Pin>,
}

enum Pending {
    V1 {
        th: [u8; 32],
        keys: Keys,
    },
    V2 {
        th1: [u8; 32],
        /// The P-384 shared x-coordinate, kept until the finish.
        x: [u8; 48],
        /// Seed of the one-time ML-KEM key pair.
        kem_seed: [u8; 64],
    },
}

impl Drop for Pending {
    fn drop(&mut self) {
        if let Pending::V2 { x, kem_seed, .. } = self {
            x.zeroize();
            kem_seed.zeroize();
        }
    }
}

impl Responder {
    /// Answer an offer. Returns the response message to send. `allowed` is
    /// the list of pinned peer identities, or `None` only during first
    /// pairing, where the offer must have come from a QR the user scanned.
    pub fn respond(
        offer: &Offer,
        identity: &dyn IdentityKey,
        allowed: Option<&[Pin]>,
        rng: &mut impl CryptoRng,
    ) -> Result<(Vec<u8>, Self)> {
        let pin = find_pin(&offer.identity, allowed)?.cloned();
        // A peer pinned with an ML-DSA key never links below version 3.
        if !offer.pq_identity {
            check_pq(pin.as_ref(), None)?;
        }
        let me = identity.public_key()?;
        match offer.ephemeral {
            Ephemeral::P256(peer_eph) => {
                let mut eph = Scalar::random(&mut *rng);
                let eph_public = pk(ProjectivePoint::GENERATOR * eph)?;
                let th = transcript(offer, &me, &eph_public);
                let keys = schedule(&offer.secret, &eph, &peer_eph, &th);
                eph.zeroize();
                let keys = keys?;
                let mut response = enc(&me).to_vec();
                response.extend_from_slice(&enc(&eph_public));
                response.extend_from_slice(&keys.confirm_responder);
                response.extend_from_slice(&identity.sign(&signed_message(b"/responder", &th))?);
                Ok((
                    response,
                    Self {
                        offer: offer.clone(),
                        state: Pending::V1 { th, keys },
                        pin,
                    },
                ))
            }
            Ephemeral::P384(peer_eph) => {
                let mut eph = p384::Scalar::random(&mut *rng);
                let eph_public = p384::PublicKey::from_affine(
                    (p384::ProjectivePoint::GENERATOR * eph).to_affine(),
                )
                .map_err(|_| Error::BadPoint);
                let x = ecdh384(&eph, &peer_eph);
                eph.zeroize();
                let (eph_public, mut x) = (eph_public?, x?);
                let my_pq = if offer.pq_identity {
                    match identity.pq() {
                        Ok(Some(pq)) => Some(pq),
                        Ok(None) => {
                            x.zeroize();
                            return Err(Error::DeviceKey("no ML-DSA key".into()));
                        }
                        Err(e) => {
                            x.zeroize();
                            return Err(e);
                        }
                    }
                } else {
                    None
                };
                let my_pq_public = my_pq.as_ref().map(PqIdentity::public);
                let mut kem_seed = [0u8; 64];
                rng.fill_bytes(&mut kem_seed);
                let pair = mlkem768::generate_key_pair(kem_seed);
                let th1 = transcript2(offer, &me, &eph_public, pair.pk(), my_pq_public.as_ref());
                // The pending state owns the secrets from here, and wipes
                // them on drop, also if signing fails below.
                let state = Pending::V2 { th1, x, kem_seed };
                x.zeroize();
                kem_seed.zeroize();
                let Pending::V2 { x, .. } = &state else {
                    unreachable!()
                };
                let mut tag = confirm_responder2(&offer.secret, x, &th1);
                let signed = signed_message2(offer, b"/responder", &th1);
                let mut response = enc(&me).to_vec();
                response.extend_from_slice(&enc384(&eph_public));
                response.extend_from_slice(pair.pk());
                if let (Some(pq), Some(public)) = (&my_pq, &my_pq_public) {
                    response.extend_from_slice(&public.0);
                    response.extend_from_slice(&tag);
                    response.extend_from_slice(&sign_pq(pq, &signed, rng)?);
                } else {
                    response.extend_from_slice(&tag);
                }
                tag.zeroize();
                response.extend_from_slice(&identity.sign(&signed)?);
                Ok((
                    response,
                    Self {
                        offer: offer.clone(),
                        state,
                        pin,
                    },
                ))
            }
        }
    }

    pub fn complete(self, finish: &[u8]) -> Result<Session> {
        let mut peer_pq = None;
        let keys = match &self.state {
            Pending::V1 { th, keys } => {
                if finish.len() < TAG_LEN {
                    return Err(Error::Malformed);
                }
                let (tag, sig) = finish.split_at(TAG_LEN);
                if !bool::from(keys.confirm_initiator.ct_eq(tag)) {
                    return Err(Error::HandshakeFailed);
                }
                verify(&self.offer.identity, b"/initiator", th, sig)?;
                Keys {
                    initiator_to_responder: keys.initiator_to_responder,
                    responder_to_initiator: keys.responder_to_initiator,
                    confirm_initiator: keys.confirm_initiator,
                    confirm_responder: keys.confirm_responder,
                    code: keys.code.clone(),
                }
            }
            Pending::V2 { th1, x, kem_seed } => {
                if finish.len() <= CT_LEN {
                    return Err(Error::Malformed);
                }
                let ct: [u8; CT_LEN] = finish[..CT_LEN].try_into().expect("length checked");
                let (shown, tag, pq_sig, sig) =
                    split_signed(&finish[CT_LEN..], self.offer.pq_identity)?;
                check_pq(self.pin.as_ref(), shown.as_ref())?;
                // libcrux does not wipe the expanded key pair on drop; the
                // seed in `Pending` is wiped.
                let pair = mlkem768::generate_key_pair(*kem_seed);
                let mut ss =
                    mlkem768::decapsulate(pair.private_key(), &MlKem768Ciphertext::from(ct));
                let th2 = transcript2_final(&self.offer, th1, &ct, shown.as_ref());
                let keys = schedule2(&self.offer.secret, x, &ss, &th2);
                ss.zeroize();
                // A wrong ciphertext gives a different (implicitly rejected)
                // secret, so the initiator's tag cannot match.
                if !bool::from(keys.confirm_initiator.ct_eq(tag)) {
                    return Err(Error::HandshakeFailed);
                }
                verify_both(
                    &self.offer.identity,
                    shown.as_ref(),
                    &signed_message2(&self.offer, b"/initiator", &th2),
                    pq_sig,
                    sig,
                )?;
                peer_pq = shown;
                keys
            }
        };
        Ok(Session {
            purpose: self.offer.purpose,
            session_id: self.offer.session_id,
            peer: self.offer.identity,
            peer_pq,
            code: keys.code.clone(),
            send: Direction::new(&keys.responder_to_initiator),
            recv: Direction::new(&keys.initiator_to_responder),
        })
    }
}

struct Direction {
    cipher: ChaCha20Poly1305,
    counter: u64,
}

impl Direction {
    fn new(key: &[u8; 32]) -> Self {
        Self {
            cipher: ChaCha20Poly1305::new(key.into()),
            counter: 0,
        }
    }
    fn nonce(&self) -> Nonce {
        let mut n = [0u8; 12];
        n[4..].copy_from_slice(&self.counter.to_be_bytes());
        n.into()
    }
}

/// An open, mutually authenticated, encrypted session with one device.
/// Messages must be delivered in order; replayed, dropped or reordered
/// messages make [`Session::open`] fail.
pub struct Session {
    pub purpose: Purpose,
    pub session_id: [u8; 16],
    /// The other device's identity key.
    pub peer: PublicKey,
    /// Its ML-DSA key, in version 3. Pin it with [`Pin::of`]; for a peer
    /// pinned before step 3, this is the key to upgrade the pin with.
    pub peer_pq: Option<PqPublic>,
    /// Six digits, identical on both devices. Show on both screens during
    /// first pairing and have the user confirm before pinning `peer`.
    pub code: String,
    send: Direction,
    recv: Direction,
}

impl Session {
    pub fn seal(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        let ct = self
            .send
            .cipher
            .encrypt(
                &self.send.nonce(),
                Payload {
                    msg: plaintext,
                    aad: &self.session_id,
                },
            )
            .map_err(|_| Error::Malformed)?;
        self.send.counter = self.send.counter.checked_add(1).ok_or(Error::Malformed)?;
        Ok(ct)
    }

    pub fn open(&mut self, ciphertext: &[u8]) -> Result<Vec<u8>> {
        let pt = self
            .recv
            .cipher
            .decrypt(
                &self.recv.nonce(),
                Payload {
                    msg: ciphertext,
                    aad: &self.session_id,
                },
            )
            .map_err(|_| Error::Decrypt)?;
        self.recv.counter += 1;
        Ok(pt)
    }
}

/// Which identity key belongs to which device id. Built on the first device
/// during setup and sent to the others; each device stores it and uses it as
/// the `allowed` list for every later session.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Roster {
    pub devices: BTreeMap<DeviceId, Pin>,
}

impl Roster {
    pub fn id_of(&self, identity: &PublicKey) -> Option<DeviceId> {
        self.devices
            .iter()
            .find(|(_, k)| k.ec == *identity)
            .map(|(id, _)| *id)
    }

    /// Identities of every device except `me`.
    pub fn peers_of(&self, me: DeviceId) -> Vec<Pin> {
        self.devices
            .iter()
            .filter(|(id, _)| **id != me)
            .map(|(_, k)| k.clone())
            .collect()
    }

    /// Eight digits covering every device identity and the vault key. At the
    /// end of setup (and after a reshare) all three devices show this; if
    /// they match, no device was fed a different roster or vault key by a
    /// compromised relay or first device.
    pub fn fingerprint(&self, vault_public: &PublicKey) -> String {
        self.fingerprint_of(&enc(vault_public))
    }

    /// [`Self::fingerprint`] for a vault key given as its compressed SEC1
    /// bytes: 33 (P-256) or 49 (P-384, a version 3 vault).
    pub fn fingerprint_of(&self, vault_compressed: &[u8]) -> String {
        let mut h = Sha256::new();
        h.update(b"vulti/roster/v1");
        for (id, key) in &self.devices {
            h.update([*id]);
            h.update(enc(&key.ec));
            // A roster of P-256 pins alone keeps the digits it had.
            if let Some(pq) = &key.pq {
                h.update(pq.0);
            }
        }
        h.update(vault_compressed);
        let d = h.finalize();
        let n = u32::from_be_bytes(d[..4].try_into().unwrap()) % 100_000_000;
        format!("{:04} {:04}", n / 10_000, n % 10_000)
    }
}
