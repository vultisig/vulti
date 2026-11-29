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
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hkdf::Hkdf;
use p256::ecdsa::signature::{Signer, Verifier};
use p256::ecdsa::{Signature, SigningKey, VerifyingKey};
use p256::elliptic_curve::point::AffineCoordinates;
use p256::elliptic_curve::subtle::ConstantTimeEq;
use p256::elliptic_curve::Field;
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use zeroize::Zeroize;

const DST: &[u8] = b"vulti/handshake/v1";
const QR_PREFIX: &str = "VULTI1:";
const OFFER_LEN: usize = 2 + 16 + 33 + 33 + 16;
const TAG_LEN: usize = 32;

/// A device's long-term signing key. Implemented by the platform on top of
/// hardware; signatures are ECDSA P-256 over SHA-256, DER-encoded, which is
/// what the Secure Enclave and Android Keystore produce natively.
pub trait IdentityKey {
    fn public_key(&self) -> Result<PublicKey>;
    fn sign(&self, message: &[u8]) -> Result<Vec<u8>>;
}

/// In-memory identity key, for tests and development only.
pub struct SoftwareIdentity(SigningKey);

impl SoftwareIdentity {
    pub fn generate(rng: &mut impl CryptoRngCore) -> Self {
        Self(SigningKey::random(rng))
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

/// The initiator's opening message, normally shown as a QR code.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Offer {
    pub purpose: Purpose,
    pub session_id: [u8; 16],
    pub identity: PublicKey,
    pub ephemeral: PublicKey,
    pub secret: [u8; 16],
}

impl Offer {
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = vec![1u8, self.purpose as u8];
        out.extend_from_slice(&self.session_id);
        out.extend_from_slice(&enc(&self.identity));
        out.extend_from_slice(&enc(&self.ephemeral));
        out.extend_from_slice(&self.secret);
        out
    }

    pub fn from_bytes(b: &[u8]) -> Result<Self> {
        if b.len() != OFFER_LEN || b[0] != 1 {
            return Err(Error::Malformed);
        }
        Ok(Self {
            purpose: Purpose::from_u8(b[1])?,
            session_id: b[2..18].try_into().unwrap(),
            identity: dec(&b[18..51])?,
            ephemeral: dec(&b[51..84])?,
            secret: b[84..100].try_into().unwrap(),
        })
    }

    /// Text for a QR code. Upper-case hex, so the QR can use its compact
    /// alphanumeric mode (about 210 characters).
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

fn verify(identity: &PublicKey, role: &[u8], th: &[u8; 32], der: &[u8]) -> Result<()> {
    let sig = Signature::from_der(der).map_err(|_| Error::HandshakeFailed)?;
    VerifyingKey::from(identity)
        .verify(&signed_message(role, th), &sig)
        .map_err(|_| Error::HandshakeFailed)
}

fn check_allowed(identity: &PublicKey, allowed: Option<&[PublicKey]>) -> Result<()> {
    match allowed {
        Some(list) if !list.contains(identity) => Err(Error::UnknownDevice),
        _ => Ok(()),
    }
}

/// The side that shows the QR.
pub struct Initiator {
    offer: Offer,
    ephemeral: Scalar,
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
        rng: &mut impl CryptoRngCore,
    ) -> Result<Self> {
        let ephemeral = Scalar::random(&mut *rng);
        let mut session_id = [0u8; 16];
        let mut secret = [0u8; 16];
        rng.fill_bytes(&mut session_id);
        rng.fill_bytes(&mut secret);
        let offer = Offer {
            purpose,
            session_id,
            identity: identity.public_key()?,
            ephemeral: pk(ProjectivePoint::GENERATOR * ephemeral)?,
            secret,
        };
        Ok(Self { offer, ephemeral })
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
        allowed: Option<&[PublicKey]>,
    ) -> Result<(Vec<u8>, Session)> {
        if response.len() < 66 + TAG_LEN {
            return Err(Error::Malformed);
        }
        let peer = dec(&response[..33])?;
        let peer_eph = dec(&response[33..66])?;
        let (tag, sig) = response[66..].split_at(TAG_LEN);
        check_allowed(&peer, allowed)?;
        let th = transcript(&self.offer, &peer, &peer_eph);
        let keys = schedule(&self.offer.secret, &self.ephemeral, &peer_eph, &th)?;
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
    th: [u8; 32],
    keys: Keys,
}

impl Responder {
    /// Answer an offer. Returns the response message to send. `allowed` is
    /// the list of pinned peer identities, or `None` only during first
    /// pairing, where the offer must have come from a QR the user scanned.
    pub fn respond(
        offer: &Offer,
        identity: &dyn IdentityKey,
        allowed: Option<&[PublicKey]>,
        rng: &mut impl CryptoRngCore,
    ) -> Result<(Vec<u8>, Self)> {
        check_allowed(&offer.identity, allowed)?;
        let mut eph = Scalar::random(&mut *rng);
        let eph_public = pk(ProjectivePoint::GENERATOR * eph)?;
        let me = identity.public_key()?;
        let th = transcript(offer, &me, &eph_public);
        let keys = schedule(&offer.secret, &eph, &offer.ephemeral, &th);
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
                th,
                keys,
            },
        ))
    }

    pub fn complete(self, finish: &[u8]) -> Result<Session> {
        if finish.len() < TAG_LEN {
            return Err(Error::Malformed);
        }
        let (tag, sig) = finish.split_at(TAG_LEN);
        if !bool::from(self.keys.confirm_initiator.ct_eq(tag)) {
            return Err(Error::HandshakeFailed);
        }
        verify(&self.offer.identity, b"/initiator", &self.th, sig)?;
        Ok(Session {
            purpose: self.offer.purpose,
            session_id: self.offer.session_id,
            peer: self.offer.identity,
            code: self.keys.code.clone(),
            send: Direction::new(&self.keys.responder_to_initiator),
            recv: Direction::new(&self.keys.initiator_to_responder),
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
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Roster {
    pub devices: BTreeMap<DeviceId, PublicKey>,
}

impl Roster {
    pub fn id_of(&self, identity: &PublicKey) -> Option<DeviceId> {
        self.devices
            .iter()
            .find(|(_, k)| *k == identity)
            .map(|(id, _)| *id)
    }

    /// Identities of every device except `me`.
    pub fn peers_of(&self, me: DeviceId) -> Vec<PublicKey> {
        self.devices
            .iter()
            .filter(|(id, _)| **id != me)
            .map(|(_, k)| *k)
            .collect()
    }

    /// Eight digits covering every device identity and the vault key. At the
    /// end of setup (and after a reshare) all three devices show this; if
    /// they match, no device was fed a different roster or vault key by a
    /// compromised relay or first device.
    pub fn fingerprint(&self, vault_public: &PublicKey) -> String {
        let mut h = Sha256::new();
        h.update(b"vulti/roster/v1");
        for (id, key) in &self.devices {
            h.update([*id]);
            h.update(enc(key));
        }
        h.update(enc(vault_public));
        let d = h.finalize();
        let n = u32::from_be_bytes(d[..4].try_into().unwrap()) % 100_000_000;
        format!("{:04} {:04}", n / 10_000, n % 10_000)
    }
}
