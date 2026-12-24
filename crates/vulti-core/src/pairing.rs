//! Device pairing and the encrypted session between two devices.
//!
//! Every device has a long-term **identity**: a P-256 ECDSA key held in the
//! Secure Enclave / Android Keystore, and an ML-DSA-65 key kept in software
//! beside it (`docs/PQ-HYBRID.md` 4). Two devices open a session with a
//! three-step handshake (`docs/PQ-HYBRID.md` 6):
//!
//! ```text
//! initiator (shows QR)                         responder (scans QR)
//!   Offer  ── QR: session id, identity, ephemeral key, secret ──▶
//!          ◀── Response: identity, ephemeral key, KEM key, proof ─
//!   Finish ── KEM ciphertext, proof ──────────────────────────▶
//! ```
//!
//! The ephemerals are P-384; the response also carries a one-time
//! ML-KEM-768 encapsulation key, and the finish carries the ciphertext. The
//! session keys need both shared secrets, salted with the secret from the
//! QR, so they are forward-secret, useless to anyone who did not see the
//! QR, and traffic recorded today stays closed if P-384 or ML-KEM falls.
//! The response and the finish each carry the sender's ML-DSA-65 public key
//! and both signatures (ECDSA and ML-DSA) over the same transcript. The
//! offer's version byte is 3; no other version is read.
//!
//! A pinned identity is a [`Pin`]: both public keys. A peer must show the
//! ML-DSA key of its pin and sign with it.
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
use crate::group::{dec, enc, DeviceId};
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
use p256::PublicKey;
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use zeroize::Zeroize;

/// The handshake's domain. (Versions 1 and 2, with P-256 ephemerals or no
/// ML-DSA keys, are no longer read.)
const DST: &[u8] = b"vulti/handshake/v3";
const VERSION: u8 = 3;
const QR_PREFIX: &str = "VULTI1:";

/// What a Vulti code is shown under, so a phone's own Camera app opens
/// Vulti with it (an iOS universal link, an Android App Link). The code
/// follows the `#`: a fragment, so a browser that opens the link (Vulti not
/// installed) never sends it to the web server.
pub const QR_LINK: &str = "https://vulti.org/c#";

/// `text` as it is drawn in a QR: a Vulti code (`VULTI1:`) under
/// [`QR_LINK`]; any other text (an emergency key, a Wi-Fi code) as it is.
pub fn qr_link(text: &str) -> String {
    if text.starts_with(QR_PREFIX) {
        format!("{QR_LINK}{text}")
    } else {
        text.to_owned()
    }
}

/// Scanned text with the [`QR_LINK`] taken off (scheme and host in any
/// case, `http` too); anything else as it is.
pub fn unlink_qr(text: &str) -> &str {
    let t = text.trim();
    for link in [QR_LINK, "http://vulti.org/c#"] {
        if t.len() > link.len()
            && t.is_char_boundary(link.len())
            && t[..link.len()].eq_ignore_ascii_case(link)
        {
            return &t[link.len()..];
        }
    }
    t
}
const OFFER_LEN: usize = 2 + 16 + 33 + P384_LEN + 16;
const TAG_LEN: usize = 32;
const P384_LEN: usize = 49;
const EK_LEN: usize = 1184;
const CT_LEN: usize = 1088;

/// A device's long-term signing keys. Implemented by the platform on top of
/// hardware; ECDSA signatures are P-256 over SHA-256, DER-encoded, which is
/// what the Secure Enclave and Android Keystore produce natively.
pub trait IdentityKey {
    fn public_key(&self) -> Result<PublicKey>;
    fn sign(&self, message: &[u8]) -> Result<Vec<u8>>;
    /// The post-quantum half (ML-DSA-65), kept in software.
    fn pq(&self) -> Result<PqIdentity>;
}

/// In-memory identity key, for tests and development only.
pub struct SoftwareIdentity(SigningKey, PqIdentity);

impl SoftwareIdentity {
    pub fn generate(rng: &mut impl CryptoRng) -> Self {
        let ec = SigningKey::generate_from_rng(&mut *rng);
        Self(ec, PqIdentity::generate(rng))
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
    fn pq(&self) -> Result<PqIdentity> {
        Ok(self.1.clone())
    }
}

/// A pinned peer identity: its P-256 key and its ML-DSA key.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Pin {
    pub ec: PublicKey,
    pub pq: PqPublic,
}

impl Pin {
    /// This device's own identity, as its peers pin it.
    pub fn from_identity(identity: &dyn IdentityKey) -> Result<Self> {
        Ok(Self {
            ec: identity.public_key()?,
            pq: identity.pq()?.public(),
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
    /// Add a co-signer (docs/SPEC.md 6.35): the device that scans gets a
    /// key share and never the vault.
    Cosign = 6,
}

impl Purpose {
    fn from_u8(v: u8) -> Result<Self> {
        match v {
            1 => Ok(Self::Pair),
            2 => Ok(Self::Unlock),
            3 => Ok(Self::Reshare),
            4 => Ok(Self::Share),
            5 => Ok(Self::Sync),
            6 => Ok(Self::Cosign),
            _ => Err(Error::Malformed),
        }
    }
}

/// The initiator's opening message, normally shown as a QR code.
#[derive(Clone, PartialEq, Eq)]
pub struct Offer {
    pub purpose: Purpose,
    pub session_id: [u8; 16],
    pub identity: PublicKey,
    pub ephemeral: p384::PublicKey,
    pub secret: [u8; 16],
}

impl Drop for Offer {
    fn drop(&mut self) {
        self.secret.zeroize();
    }
}

/// Everything but the secret.
impl std::fmt::Debug for Offer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Offer")
            .field("purpose", &self.purpose)
            .field("session_id", &hex::encode(self.session_id))
            .field("identity", &hex::encode(enc(&self.identity)))
            .field("ephemeral", &hex::encode(enc384(&self.ephemeral)))
            .field("secret", &"<redacted>")
            .finish()
    }
}

impl Offer {
    /// The offer as sent. It holds the secret: wipe it after use.
    pub fn to_bytes(&self) -> Vec<u8> {
        // Room for all of it, so that no shorter copy is left behind.
        let mut out = Vec::with_capacity(OFFER_LEN);
        out.extend_from_slice(&[VERSION, self.purpose as u8]);
        out.extend_from_slice(&self.session_id);
        out.extend_from_slice(&enc(&self.identity));
        out.extend_from_slice(&enc384(&self.ephemeral));
        out.extend_from_slice(&self.secret);
        out
    }

    pub fn from_bytes(b: &[u8]) -> Result<Self> {
        if b.len() != OFFER_LEN || b[0] != VERSION {
            return Err(Error::Malformed);
        }
        Ok(Self {
            purpose: Purpose::from_u8(b[1])?,
            session_id: b[2..18].try_into().unwrap(),
            identity: dec(&b[18..51])?,
            ephemeral: dec384(&b[51..51 + P384_LEN])?,
            secret: b[51 + P384_LEN..].try_into().unwrap(),
        })
    }

    /// Text for a QR code. Upper-case hex, so the QR can use its compact
    /// alphanumeric mode (239 characters).
    /// The secret is in it: the caller wipes it once shown.
    pub fn to_qr(&self) -> String {
        let mut bytes = self.to_bytes();
        let mut digits = [0u8; 2 * OFFER_LEN];
        let written = hex::encode_to_slice(&bytes, &mut digits);
        bytes.zeroize();
        digits.make_ascii_uppercase();
        let mut out = String::with_capacity(QR_PREFIX.len() + digits.len());
        out.push_str(QR_PREFIX);
        if written.is_ok() {
            out.extend(digits.iter().map(|&d| d as char));
        }
        digits.zeroize();
        out
    }

    pub fn from_qr(text: &str) -> Result<Self> {
        let body = unlink_qr(text)
            .strip_prefix(QR_PREFIX)
            .ok_or(Error::Malformed)?;
        let mut bytes = [0u8; OFFER_LEN];
        let offer = hex::decode_to_slice(body, &mut bytes)
            .map_err(|_| Error::Malformed)
            .and_then(|()| Self::from_bytes(&bytes));
        bytes.zeroize();
        offer
    }
}

struct Keys {
    initiator_to_responder: [u8; 32],
    responder_to_initiator: [u8; 32],
    confirm_initiator: [u8; TAG_LEN],
    code: String,
}

impl Drop for Keys {
    fn drop(&mut self) {
        self.initiator_to_responder.zeroize();
        self.responder_to_initiator.zeroize();
    }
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

/// First transcript: the offer and the whole response but its confirm tag
/// and signatures, with the responder's ML-DSA key.
fn transcript(
    offer: &Offer,
    responder_id: &PublicKey,
    responder_eph: &p384::PublicKey,
    ek: &[u8],
    responder_pq: &PqPublic,
) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(DST);
    let mut bytes = offer.to_bytes();
    h.update(&bytes);
    bytes.zeroize();
    h.update(enc(responder_id));
    h.update(enc384(responder_eph));
    h.update(ek);
    h.update(responder_pq.0);
    h.finalize().into()
}

/// Final transcript: the first one, the KEM ciphertext and the initiator's
/// ML-DSA key.
fn transcript_final(th1: &[u8; 32], ct: &[u8], initiator_pq: &PqPublic) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(DST);
    h.update(th1);
    h.update(ct);
    h.update(initiator_pq.0);
    h.finalize().into()
}

/// Before the KEM: only the responder's confirm tag, which proves it saw
/// the QR.
fn confirm_responder(secret: &[u8; 16], x: &[u8; 48], th1: &[u8; 32]) -> [u8; TAG_LEN] {
    let mut ikm = [x.as_slice(), th1].concat();
    let hk = Hkdf::<Sha256>::new(Some(secret), &ikm);
    ikm.zeroize();
    let mut tag = [0u8; TAG_LEN];
    hk.expand(b"vulti/hs2/confirm/r", &mut tag)
        .expect("valid length");
    tag
}

/// Session keys: both shared secrets, under the QR secret.
fn schedule(secret: &[u8; 16], x: &[u8; 48], ss: &[u8; 32], th2: &[u8; 32]) -> Keys {
    let mut ikm = [x.as_slice(), ss, th2].concat();
    let hk = Hkdf::<Sha256>::new(Some(secret), &ikm);
    ikm.zeroize();
    let mut keys = Keys {
        initiator_to_responder: [0; 32],
        responder_to_initiator: [0; 32],
        confirm_initiator: [0; TAG_LEN],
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

fn signed_message(role: &[u8], th: &[u8; 32]) -> Vec<u8> {
    [DST, role, th].concat()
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

/// A pinned peer must have shown its pin's ML-DSA key (and signed with it).
fn check_pq(pin: Option<&Pin>, shown: &PqPublic) -> Result<()> {
    match pin {
        Some(p) if p.pq != *shown => Err(Error::UnknownDevice),
        _ => Ok(()),
    }
}

/// The signed end of a message: the ML-DSA key, the tag, the ML-DSA
/// signature and the ECDSA signature (DER).
type Signed<'a> = (PqPublic, &'a [u8], &'a [u8], &'a [u8]);

/// Splits `ML-DSA key || tag || ML-DSA signature || DER` off the end of a
/// message.
fn split_signed(rest: &[u8]) -> Result<Signed<'_>> {
    let fixed = pq_identity::PUBLIC_LEN + TAG_LEN + pq_identity::SIG_LEN;
    if rest.len() <= fixed {
        return Err(Error::Malformed);
    }
    let (pq, rest) = rest.split_at(pq_identity::PUBLIC_LEN);
    let (tag, rest) = rest.split_at(TAG_LEN);
    let (pq_sig, der) = rest.split_at(pq_identity::SIG_LEN);
    Ok((PqPublic::from_bytes(pq)?, tag, pq_sig, der))
}

/// Both signatures of a message.
fn verify_both(
    identity: &PublicKey,
    pq: &PqPublic,
    message: &[u8],
    pq_sig: &[u8],
    der: &[u8],
) -> Result<()> {
    verify_message(identity, message, der)?;
    pq.verify(message, pq_sig)
}

/// The side that shows the QR.
pub struct Initiator {
    offer: Offer,
    ephemeral: p384::Scalar,
}

impl Drop for Initiator {
    fn drop(&mut self) {
        self.ephemeral.zeroize();
    }
}

impl Initiator {
    pub fn new(
        purpose: Purpose,
        identity: &dyn IdentityKey,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        let eph = p384::Scalar::random(&mut *rng);
        let public =
            p384::PublicKey::from_affine((p384::ProjectivePoint::GENERATOR * eph).to_affine())
                .map_err(|_| Error::BadPoint)?;
        let mut session_id = [0u8; 16];
        let mut secret = [0u8; 16];
        rng.fill_bytes(&mut session_id);
        rng.fill_bytes(&mut secret);
        Ok(Self {
            offer: Offer {
                purpose,
                session_id,
                identity: identity.public_key()?,
                ephemeral: public,
                secret,
            },
            ephemeral: eph,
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
        const FIXED: usize = 33 + P384_LEN + EK_LEN;
        if response.len() <= FIXED {
            return Err(Error::Malformed);
        }
        let peer = dec(&response[..33])?;
        let peer_eph = dec384(&response[33..33 + P384_LEN])?;
        let ek: [u8; EK_LEN] = response[33 + P384_LEN..FIXED]
            .try_into()
            .expect("length checked");
        let (peer_pq, tag, pq_sig, sig) = split_signed(&response[FIXED..])?;
        let pin = find_pin(&peer, allowed)?;
        check_pq(pin, &peer_pq)?;
        let th1 = transcript(&self.offer, &peer, &peer_eph, &ek, &peer_pq);
        let mut x = ecdh384(&self.ephemeral, &peer_eph)?;
        // The tag proves the responder saw the QR; the signatures prove it
        // holds the identity keys it claims, and cover this whole offer.
        let mut expected = confirm_responder(&self.offer.secret, &x, &th1);
        let tag_ok = bool::from(expected.ct_eq(tag));
        expected.zeroize();
        if !tag_ok {
            x.zeroize();
            return Err(Error::HandshakeFailed);
        }
        let signed = signed_message(b"/responder", &th1);
        if let Err(e) = verify_both(&peer, &peer_pq, &signed, pq_sig, sig) {
            x.zeroize();
            return Err(e);
        }
        let my_pq = match identity.pq() {
            Ok(pq) => pq,
            Err(e) => {
                x.zeroize();
                return Err(e);
            }
        };
        let my_pq_public = my_pq.public();
        let ek = MlKem768PublicKey::from(ek);
        if !mlkem768::validate_public_key(&ek) {
            x.zeroize();
            return Err(Error::HandshakeFailed);
        }
        let mut m = [0u8; 32];
        rng.fill_bytes(&mut m);
        let (ct, mut ss) = mlkem768::encapsulate(&ek, m);
        m.zeroize();
        let th2 = transcript_final(&th1, ct.as_slice(), &my_pq_public);
        let keys = schedule(&self.offer.secret, &x, &ss, &th2);
        x.zeroize();
        ss.zeroize();
        let signed = signed_message(b"/initiator", &th2);
        let mut finish = ct.as_slice().to_vec();
        finish.extend_from_slice(&my_pq_public.0);
        finish.extend_from_slice(&keys.confirm_initiator);
        finish.extend_from_slice(&my_pq.sign(&signed, rng)?);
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
}

/// The side that scanned the QR, waiting for the initiator's finish message.
/// There is deliberately no way to send or receive until [`Self::complete`]
/// has verified the initiator.
pub struct Responder {
    offer: Offer,
    th1: [u8; 32],
    /// The P-384 shared x-coordinate, kept until the finish.
    x: [u8; 48],
    /// Seed of the one-time ML-KEM key pair.
    kem_seed: [u8; 64],
    /// The initiator's pin, checked against the ML-DSA key in its finish.
    pin: Option<Pin>,
}

impl Drop for Responder {
    fn drop(&mut self) {
        self.x.zeroize();
        self.kem_seed.zeroize();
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
        let me = identity.public_key()?;
        let my_pq = identity.pq()?;
        let my_pq_public = my_pq.public();
        let mut eph = p384::Scalar::random(&mut *rng);
        let eph_public =
            p384::PublicKey::from_affine((p384::ProjectivePoint::GENERATOR * eph).to_affine())
                .map_err(|_| Error::BadPoint);
        let x = ecdh384(&eph, &offer.ephemeral);
        eph.zeroize();
        let (eph_public, x) = (eph_public?, x?);
        let mut kem_seed = [0u8; 64];
        rng.fill_bytes(&mut kem_seed);
        let pair = mlkem768::generate_key_pair(kem_seed);
        let th1 = transcript(offer, &me, &eph_public, pair.pk(), &my_pq_public);
        // The responder owns the secrets from here, and wipes them on drop,
        // also if signing fails below.
        let responder = Self {
            offer: offer.clone(),
            th1,
            x,
            kem_seed,
            pin,
        };
        kem_seed.zeroize();
        let mut tag = confirm_responder(&offer.secret, &responder.x, &th1);
        let signed = signed_message(b"/responder", &th1);
        let mut response = enc(&me).to_vec();
        response.extend_from_slice(&enc384(&eph_public));
        response.extend_from_slice(pair.pk());
        response.extend_from_slice(&my_pq_public.0);
        response.extend_from_slice(&tag);
        tag.zeroize();
        response.extend_from_slice(&my_pq.sign(&signed, rng)?);
        response.extend_from_slice(&identity.sign(&signed)?);
        Ok((response, responder))
    }

    pub fn complete(self, finish: &[u8]) -> Result<Session> {
        if finish.len() <= CT_LEN {
            return Err(Error::Malformed);
        }
        let ct: [u8; CT_LEN] = finish[..CT_LEN].try_into().expect("length checked");
        let (shown, tag, pq_sig, sig) = split_signed(&finish[CT_LEN..])?;
        check_pq(self.pin.as_ref(), &shown)?;
        // libcrux does not wipe the expanded key pair on drop; the seed in
        // `self` is wiped.
        let pair = mlkem768::generate_key_pair(self.kem_seed);
        let mut ss = mlkem768::decapsulate(pair.private_key(), &MlKem768Ciphertext::from(ct));
        let th2 = transcript_final(&self.th1, &ct, &shown);
        let keys = schedule(&self.offer.secret, &self.x, &ss, &th2);
        ss.zeroize();
        // A wrong ciphertext gives a different (implicitly rejected)
        // secret, so the initiator's tag cannot match.
        if !bool::from(keys.confirm_initiator.ct_eq(tag)) {
            return Err(Error::HandshakeFailed);
        }
        verify_both(
            &self.offer.identity,
            &shown,
            &signed_message(b"/initiator", &th2),
            pq_sig,
            sig,
        )?;
        Ok(Session {
            purpose: self.offer.purpose,
            session_id: self.offer.session_id,
            peer: self.offer.identity,
            peer_pq: shown,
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
    /// Its ML-DSA key. Pin both with [`Pin::of`].
    pub peer_pq: PqPublic,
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
        // `seal` never sends under the last counter, and counting past it
        // would take message 0 again.
        let next = self.recv.counter.checked_add(1).ok_or(Error::Malformed)?;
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
        self.recv.counter = next;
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
    pub fn fingerprint(&self, vault_public: &p384::PublicKey) -> String {
        let mut h = Sha256::new();
        h.update(b"vulti/roster/v1");
        for (id, key) in &self.devices {
            h.update([*id]);
            h.update(enc(&key.ec));
            h.update(key.pq.0);
        }
        h.update(enc384(vault_public));
        let d = h.finalize();
        let n = u32::from_be_bytes(d[..4].try_into().unwrap()) % 100_000_000;
        format!("{:04} {:04}", n / 10_000, n % 10_000)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rng::OsRng;

    fn sessions() -> (Session, Session) {
        let (mac, phone) = (
            SoftwareIdentity::generate(&mut OsRng),
            SoftwareIdentity::generate(&mut OsRng),
        );
        let init = Initiator::new(Purpose::Sync, &mac, &mut OsRng).unwrap();
        let (response, waiting) =
            Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
        let (finish, m) = init.finish(&mac, &response, None, &mut OsRng).unwrap();
        (m, waiting.complete(&finish).unwrap())
    }

    #[test]
    fn the_last_counter_does_not_wrap_to_the_first() {
        let (mut m, mut p) = sessions();
        let first = m.seal(b"first").unwrap();
        // As after 2^64 - 1 messages: the sender has none left to send.
        m.send.counter = u64::MAX;
        p.recv.counter = u64::MAX;
        assert!(m.seal(b"last").is_err());
        // Nor does the receiver count past the end and take message 0 again.
        let reused = {
            let mut n = [0u8; 12];
            n[4..].copy_from_slice(&u64::MAX.to_be_bytes());
            m.send
                .cipher
                .encrypt(
                    &n.into(),
                    Payload {
                        msg: b"last",
                        aad: &m.session_id,
                    },
                )
                .unwrap()
        };
        assert!(p.open(&reused).is_err());
        assert!(p.open(&first).is_err());
        assert_eq!(p.recv.counter, u64::MAX);
    }
}
