//! Passkeys (WebAuthn / FIDO2 credentials), carried as a field on a vault entry.
//!
//! A [`Passkey`] is a P-256 key pair for one relying party (a site's `rpId`,
//! e.g. `northbank.com.au`). It is created with [`Passkey::create`], answered
//! for registration with [`Passkey::register`] ("none" attestation) and for
//! sign-in with [`Passkey::assert`] (an ES256 signature over the
//! authenticator data and the client data hash).
//!
//! The platform (iOS/macOS AutoFill, Android Credential Manager) checks that
//! the page or app really belongs to the `rpId` and hands Vulti only the
//! client data hash, so nothing here sees or trusts an origin. A passkey is
//! only ever used for exactly the `rpId` it was made for ([`pick`]).
//!
//! Like a password, the private key lives inside the sealed [`Entry`], syncs
//! as ciphertext and is copied into the quick tier's slot for its site, so a
//! locked device can sign in with one approval. Unlike a password, passkeys
//! are listed with the system ([`identities`]): their `rpId`, credential id
//! and user name, never the key. That is what makes the system offer Vulti
//! when a site asks for a passkey.
//!
//! Flags: user present and user verified (every use is behind Face ID /
//! Touch ID / biometrics), backup eligible and backed up (the key syncs to
//! the vault's other devices). The signature counter is always 0, as for
//! other synced passkeys.

use crate::error::{Error, Result};
use crate::vault::Entry;
use p256::ecdsa::{signature::Signer, Signature, SigningKey};
use p256::elliptic_curve::Generate as _;
use rand_core::CryptoRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::Zeroize;

/// Vulti's authenticator model id, sent in every registration. Sites may
/// show a name for it once it is listed in the community AAGUID registry.
pub const AAGUID: [u8; 16] = [
    0xb9, 0xed, 0x0a, 0x0f, 0x26, 0x5f, 0x46, 0x90, 0xb5, 0x9e, 0x64, 0xc3, 0x3d, 0x16, 0xc3, 0x6b,
];

/// COSE algorithm id for ES256 (ECDSA P-256 with SHA-256).
pub const ES256: i64 = -7;

const FLAG_UP: u8 = 0x01;
const FLAG_UV: u8 = 0x04;
const FLAG_BE: u8 = 0x08;
const FLAG_BS: u8 = 0x10;
const FLAG_AT: u8 = 0x40;
const CREDENTIAL_ID_LEN: usize = 16;
/// The longest credential id WebAuthn allows.
const MAX_CREDENTIAL_ID: usize = 1023;
const MAX_USER_HANDLE: usize = 64;

/// One passkey: who it is for and its private key.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Passkey {
    /// The relying party id exactly as the site gave it, lowercased
    /// (`login.example.com` is not `example.com`).
    pub rp_id: String,
    /// Random, chosen by Vulti at creation. The site stores it.
    #[serde(with = "hex_bytes")]
    pub credential_id: Vec<u8>,
    /// The site's opaque id for the account (1 to 64 bytes).
    #[serde(with = "hex_bytes")]
    pub user_handle: Vec<u8>,
    /// The account name the site showed, e.g. an email.
    pub user_name: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub user_display_name: String,
    /// The P-256 private scalar, 32 bytes big-endian.
    #[serde(with = "hex_bytes")]
    pub private_key: Vec<u8>,
    /// Unix seconds.
    #[serde(default)]
    pub created_at: u64,
}

impl Drop for Passkey {
    fn drop(&mut self) {
        self.private_key.zeroize();
    }
}

impl core::fmt::Debug for Passkey {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("Passkey")
            .field("rp_id", &self.rp_id)
            .field("credential_id", &hex::encode(&self.credential_id))
            .field("user_name", &self.user_name)
            .field("private_key", &"<redacted>")
            .finish()
    }
}

/// What the platform returns to the site for a new passkey.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Registration {
    pub credential_id: Vec<u8>,
    /// CBOR `{"fmt":"none","attStmt":{},"authData":..}`.
    pub attestation_object: Vec<u8>,
    pub authenticator_data: Vec<u8>,
    /// The public key as a COSE_Key (inside `authenticator_data` too).
    pub public_key_cose: Vec<u8>,
    /// The public key as DER SubjectPublicKeyInfo, for platforms whose
    /// response JSON carries it (Android's `publicKey`).
    pub public_key_spki: Vec<u8>,
}

/// What the platform returns to the site for a sign-in.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Assertion {
    pub credential_id: Vec<u8>,
    pub user_handle: Vec<u8>,
    pub authenticator_data: Vec<u8>,
    /// DER-encoded ECDSA signature over `authenticator_data || client_data_hash`.
    pub signature: Vec<u8>,
}

/// A passkey as listed with the system so it can offer Vulti: no key.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Identity {
    pub rp_id: String,
    pub credential_id: Vec<u8>,
    pub user_handle: Vec<u8>,
    pub user_name: String,
}

/// The relying party id of a new passkey, as WebAuthn allows it: a domain
/// name (not an IP address in any form a browser reads: `127.1`, `0x7f.1`),
/// lowercased, without a trailing dot. White space is dropped around it, and
/// refused before that dot, where it would hide an address.
fn check_rp_id(rp_id: &str) -> Result<String> {
    let r = asked_rp_id(rp_id)?;
    if r.trim_end() != r {
        return Err(Error::BadPasskey);
    }
    Ok(r)
}

/// The relying party id a sign-in asks for. As [`check_rp_id`], but with the
/// white space before the last dot, as earlier versions stored it: a passkey
/// of theirs for `example.com ` is still found.
pub(crate) fn asked_rp_id(rp_id: &str) -> Result<String> {
    let r = rp_id.trim().trim_end_matches('.').to_ascii_lowercase();
    if r.is_empty()
        || r.starts_with('[')
        || r.parse::<std::net::IpAddr>().is_ok()
        || crate::sites::ends_in_number(&r)
    {
        return Err(Error::BadPasskey);
    }
    crate::sites::normalize_host(&r).map_err(|_| Error::BadPasskey)?;
    Ok(r)
}

impl Passkey {
    /// A new passkey for `rp_id` and the site's account. The site's
    /// `user_handle` must be 1 to 64 bytes.
    pub fn create(
        rp_id: &str,
        user_handle: &[u8],
        user_name: &str,
        user_display_name: &str,
        now: u64,
        rng: &mut impl CryptoRng,
    ) -> Result<Self> {
        let rp_id = check_rp_id(rp_id)?;
        if user_handle.is_empty() || user_handle.len() > MAX_USER_HANDLE {
            return Err(Error::BadPasskey);
        }
        let key = SigningKey::generate_from_rng(rng);
        let mut credential_id = vec![0u8; CREDENTIAL_ID_LEN];
        rng.fill_bytes(&mut credential_id);
        let mut scalar = key.to_bytes();
        let private_key = scalar.to_vec();
        scalar.as_mut_slice().zeroize();
        Ok(Self {
            rp_id,
            credential_id,
            user_handle: user_handle.to_vec(),
            user_name: user_name.trim().to_owned(),
            user_display_name: user_display_name.trim().to_owned(),
            private_key,
            created_at: now,
        })
    }

    fn signing_key(&self) -> Result<SigningKey> {
        SigningKey::from_slice(&self.private_key).map_err(|_| Error::Malformed)
    }

    fn public_point(&self) -> Result<p256::Sec1Point> {
        Ok(self.signing_key()?.verifying_key().to_sec1_point(false))
    }

    /// The public key as a COSE_Key: EC2, ES256, P-256, x, y (canonical
    /// CTAP2 key order 1, 3, -1, -2, -3).
    pub fn public_key_cose(&self) -> Result<Vec<u8>> {
        let p = self.public_point()?;
        let (x, y) = (
            p.x().ok_or(Error::Malformed)?,
            p.y().ok_or(Error::Malformed)?,
        );
        let mut out = Vec::with_capacity(77);
        cbor::map(&mut out, 5);
        cbor::int(&mut out, 1);
        cbor::int(&mut out, 2); // kty: EC2
        cbor::int(&mut out, 3);
        cbor::int(&mut out, ES256); // alg
        cbor::int(&mut out, -1);
        cbor::int(&mut out, 1); // crv: P-256
        cbor::int(&mut out, -2);
        cbor::bytes(&mut out, x);
        cbor::int(&mut out, -3);
        cbor::bytes(&mut out, y);
        Ok(out)
    }

    /// The public key as DER SubjectPublicKeyInfo (id-ecPublicKey, P-256).
    pub fn public_key_spki(&self) -> Result<Vec<u8>> {
        const PREFIX: [u8; 26] = [
            0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06,
            0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
        ];
        let mut out = PREFIX.to_vec();
        out.extend_from_slice(self.public_point()?.as_bytes());
        Ok(out)
    }

    /// rpIdHash, flags, a zero counter and, for a registration, the
    /// attested credential data.
    fn authenticator_data(&self, attested: bool) -> Result<Vec<u8>> {
        let mut out = Sha256::digest(self.rp_id.as_bytes()).to_vec();
        let flags = FLAG_UP | FLAG_UV | FLAG_BE | FLAG_BS | if attested { FLAG_AT } else { 0 };
        out.push(flags);
        out.extend_from_slice(&0u32.to_be_bytes());
        if attested {
            let id_len = self.credential_id.len();
            if !(1..=MAX_CREDENTIAL_ID).contains(&id_len) {
                return Err(Error::BadPasskey);
            }
            out.extend_from_slice(&AAGUID);
            out.extend_from_slice(&(id_len as u16).to_be_bytes());
            out.extend_from_slice(&self.credential_id);
            out.extend_from_slice(&self.public_key_cose()?);
        }
        Ok(out)
    }

    /// The response to the site's registration (`navigator.credentials.create`).
    /// `client_data_hash` is SHA-256 of the client data JSON, from the platform.
    pub fn register(&self, client_data_hash: &[u8]) -> Result<Registration> {
        check_hash(client_data_hash)?;
        let auth_data = self.authenticator_data(true)?;
        let mut att = Vec::with_capacity(auth_data.len() + 32);
        cbor::map(&mut att, 3);
        cbor::text(&mut att, "fmt");
        cbor::text(&mut att, "none");
        cbor::text(&mut att, "attStmt");
        cbor::map(&mut att, 0);
        cbor::text(&mut att, "authData");
        cbor::bytes(&mut att, &auth_data);
        Ok(Registration {
            credential_id: self.credential_id.clone(),
            attestation_object: att,
            authenticator_data: auth_data,
            public_key_cose: self.public_key_cose()?,
            public_key_spki: self.public_key_spki()?,
        })
    }

    /// The response to the site's sign-in (`navigator.credentials.get`).
    pub fn assert(&self, client_data_hash: &[u8]) -> Result<Assertion> {
        check_hash(client_data_hash)?;
        let auth_data = self.authenticator_data(false)?;
        let mut msg = auth_data.clone();
        msg.extend_from_slice(client_data_hash);
        let sig: Signature = self.signing_key()?.sign(&msg);
        Ok(Assertion {
            credential_id: self.credential_id.clone(),
            user_handle: self.user_handle.clone(),
            authenticator_data: auth_data,
            signature: sig.to_der().as_bytes().to_vec(),
        })
    }

    pub fn identity(&self) -> Identity {
        Identity {
            rp_id: self.rp_id.clone(),
            credential_id: self.credential_id.clone(),
            user_handle: self.user_handle.clone(),
            user_name: self.user_name.clone(),
        }
    }
}

fn check_hash(h: &[u8]) -> Result<()> {
    if h.len() == 32 {
        Ok(())
    } else {
        Err(Error::BadPasskey)
    }
}

/// The passkeys a sign-in for `rp_id` may use: exactly that rpId, and, if the
/// site sent an allow list, only those credential ids. An empty `allow` means
/// any passkey for the rpId (a discoverable sign-in).
pub fn pick<'a>(
    passkeys: impl IntoIterator<Item = &'a Passkey>,
    rp_id: &str,
    allow: &[Vec<u8>],
) -> Vec<Passkey> {
    let Ok(rp_id) = asked_rp_id(rp_id) else {
        return Vec::new();
    };
    passkeys
        .into_iter()
        .filter(|p| p.rp_id == rp_id && (allow.is_empty() || allow.contains(&p.credential_id)))
        .cloned()
        .collect()
}

/// What to list with the system after an unlock: every live passkey (not
/// deleted, not retired) that is in the quick tier (only those can be used
/// while locked).
pub fn identities(entries: &[Entry]) -> Vec<Identity> {
    let mut out: Vec<Identity> = entries
        .iter()
        .filter(|e| e.quick && e.is_live())
        .filter_map(|e| e.passkey.as_ref().map(Passkey::identity))
        .collect();
    out.sort_by(|a, b| {
        (&a.rp_id, &a.user_name, &a.credential_id).cmp(&(&b.rp_id, &b.user_name, &b.credential_id))
    });
    out
}

/// A passkey's own entry shown with the login it belongs to: the apps list
/// the login once, with "Passkey stored", and leave the passkey's entry out.
/// Nothing is stored differently: the two entries stay two in the vault.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Fold {
    /// The id of the passkey's own entry.
    pub passkey: String,
    /// The id of the login it is shown with.
    pub login: String,
}

/// Which passkey entries are shown with which login ([`Fold`]), in order of
/// the passkey entry's id.
///
/// A passkey's own entry (live, no password, no code, not an item or a
/// file) goes with a live login that has a password and no passkey of its
/// own, the same username (letter case aside) and the same site as the
/// passkey's rpId (its registrable domain). With several such logins: the
/// one whose host is the rpId itself, then the oldest, then the lowest id.
/// A passkey with no user name, or with no such login, stays its own entry.
pub fn folds(entries: &[Entry]) -> Vec<Fold> {
    use crate::sites::{normalize_host, site_of_login};
    let logins: Vec<(&Entry, String)> = entries
        .iter()
        .filter(|e| {
            e.is_live()
                && e.passkey.is_none()
                && e.item.is_none()
                && e.file.is_none()
                && !e.password.is_empty()
                && !e.username.is_empty()
        })
        .filter_map(|e| site_of_login(&e.host).map(|site| (e, site)))
        .collect();
    let mut out: Vec<Fold> = entries
        .iter()
        .filter(|e| {
            e.is_live()
                && e.password.is_empty()
                && e.totp.is_none()
                && e.item.is_none()
                && e.file.is_none()
                && !e.username.is_empty()
        })
        .filter_map(|e| {
            let pk = e.passkey.as_ref()?;
            let site = normalize_host(&pk.rp_id).ok()?;
            let login = logins
                .iter()
                .filter(|(l, s)| *s == site && l.username.eq_ignore_ascii_case(&e.username))
                .min_by_key(|(l, _)| {
                    let exact = l.host.trim().eq_ignore_ascii_case(&pk.rp_id);
                    (!exact, l.created_at, &l.id)
                })?;
            Some(Fold {
                passkey: e.id.clone(),
                login: login.0.id.clone(),
            })
        })
        .collect();
    out.sort_by(|a, b| a.passkey.cmp(&b.passkey));
    out
}

/// The client data JSON a platform must build itself when it is not handed
/// a hash (Android for native apps). `kind` is `webauthn.create` or
/// `webauthn.get`; `origin` is the verified origin
/// (`https://example.com` or `android:apk-key-hash:...`). Hash it with
/// SHA-256 for [`Passkey::register`] / [`Passkey::assert`].
pub fn client_data_json(kind: &str, challenge: &[u8], origin: &str) -> String {
    serde_json::json!({
        "type": kind,
        "challenge": base64url(challenge),
        "origin": origin,
        "crossOrigin": false,
    })
    .to_string()
}

/// Base64url without padding, as WebAuthn uses for ids and challenges.
pub fn base64url(data: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let n = (u32::from(chunk[0]) << 16)
            | (u32::from(*chunk.get(1).unwrap_or(&0)) << 8)
            | u32::from(*chunk.get(2).unwrap_or(&0));
        let chars = chunk.len() + 1;
        for i in 0..chars {
            out.push(A[((n >> (18 - 6 * i)) & 63) as usize] as char);
        }
    }
    out
}

/// Just enough deterministic CBOR (RFC 8949) for WebAuthn's structures.
mod cbor {
    fn head(out: &mut Vec<u8>, major: u8, n: u64) {
        let m = major << 5;
        match n {
            0..=23 => out.push(m | n as u8),
            24..=0xff => out.extend_from_slice(&[m | 24, n as u8]),
            0x100..=0xffff => {
                out.push(m | 25);
                out.extend_from_slice(&(n as u16).to_be_bytes());
            }
            0x1_0000..=0xffff_ffff => {
                out.push(m | 26);
                out.extend_from_slice(&(n as u32).to_be_bytes());
            }
            _ => {
                out.push(m | 27);
                out.extend_from_slice(&n.to_be_bytes());
            }
        }
    }
    pub fn int(out: &mut Vec<u8>, v: i64) {
        if v >= 0 {
            head(out, 0, v as u64)
        } else {
            head(out, 1, (-1 - v) as u64)
        }
    }
    pub fn bytes(out: &mut Vec<u8>, b: &[u8]) {
        head(out, 2, b.len() as u64);
        out.extend_from_slice(b);
    }
    pub fn text(out: &mut Vec<u8>, s: &str) {
        head(out, 3, s.len() as u64);
        out.extend_from_slice(s.as_bytes());
    }
    pub fn map(out: &mut Vec<u8>, pairs: u64) {
        head(out, 5, pairs);
    }
}

/// Bytes as hex. One of them is the private key: no copy is left behind.
mod hex_bytes {
    use serde::{Deserialize, Deserializer, Serializer};
    use zeroize::Zeroizing;
    pub fn serialize<S: Serializer>(b: &[u8], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&Zeroizing::new(hex::encode(b)))
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<u8>, D::Error> {
        let text = Zeroizing::new(String::deserialize(d)?);
        // Its full room first: a list that grows leaves its old copy.
        let mut out = Zeroizing::new(vec![0u8; text.len() / 2]);
        hex::decode_to_slice(text.as_bytes(), &mut out).map_err(serde::de::Error::custom)?;
        Ok(std::mem::take(&mut *out))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rng::OsRng;
    use ciborium::Value;
    use p256::ecdsa::{signature::Verifier, VerifyingKey};

    fn key() -> Passkey {
        Passkey::create(
            "Login.Example.com.",
            b"user-1",
            "jo@example.com",
            "Jo",
            7,
            &mut OsRng,
        )
        .unwrap()
    }

    fn get<'a>(m: &'a Value, k: &Value) -> &'a Value {
        m.as_map()
            .unwrap()
            .iter()
            .find(|(key, _)| key == k)
            .map(|(_, v)| v)
            .unwrap()
    }

    /// Checks a registration the way a relying party does, with an
    /// independent CBOR decoder, and returns the credential's public key.
    fn verify_registration(reg: &Registration, rp_id: &str) -> VerifyingKey {
        let att: Value = ciborium::from_reader(reg.attestation_object.as_slice()).unwrap();
        assert_eq!(get(&att, &Value::from("fmt")), &Value::from("none"));
        assert_eq!(get(&att, &Value::from("attStmt")), &Value::Map(vec![]));
        let auth = get(&att, &Value::from("authData"))
            .as_bytes()
            .unwrap()
            .clone();
        assert_eq!(auth, reg.authenticator_data);
        assert_eq!(
            &auth[..32],
            Sha256::digest(rp_id.as_bytes()).as_slice(),
            "rpIdHash"
        );
        assert_eq!(auth[32], 0x5d, "UP | UV | BE | BS | AT");
        assert_eq!(&auth[33..37], &[0, 0, 0, 0], "counter");
        assert_eq!(&auth[37..53], &AAGUID);
        let len = u16::from_be_bytes([auth[53], auth[54]]) as usize;
        assert_eq!(&auth[55..55 + len], reg.credential_id.as_slice());
        let cose_bytes = &auth[55 + len..];
        assert_eq!(
            cose_bytes,
            reg.public_key_cose.as_slice(),
            "nothing after the COSE key"
        );
        let cose: Value = ciborium::from_reader(cose_bytes).unwrap();
        assert_eq!(get(&cose, &Value::from(1)), &Value::from(2));
        assert_eq!(get(&cose, &Value::from(3)), &Value::from(-7));
        assert_eq!(get(&cose, &Value::from(-1)), &Value::from(1));
        let x = get(&cose, &Value::from(-2)).as_bytes().unwrap();
        let y = get(&cose, &Value::from(-3)).as_bytes().unwrap();
        let mut sec1 = vec![4u8];
        sec1.extend_from_slice(x);
        sec1.extend_from_slice(y);
        let vk = VerifyingKey::from_sec1_bytes(&sec1).unwrap();
        assert_eq!(
            &reg.public_key_spki[26..],
            sec1.as_slice(),
            "SPKI carries the same point"
        );
        vk
    }

    #[test]
    fn registration_and_sign_in_verify_like_a_relying_party() {
        let pk = key();
        assert_eq!(pk.rp_id, "login.example.com");
        assert_eq!(pk.credential_id.len(), 16);
        let reg = pk.register(&[1u8; 32]).unwrap();
        let vk = verify_registration(&reg, "login.example.com");

        let cdh = Sha256::digest(b"{\"type\":\"webauthn.get\"}");
        let a = pk.assert(&cdh).unwrap();
        assert_eq!(a.credential_id, pk.credential_id);
        assert_eq!(a.user_handle, b"user-1");
        assert_eq!(a.authenticator_data.len(), 37);
        assert_eq!(
            &a.authenticator_data[..32],
            Sha256::digest(b"login.example.com").as_slice()
        );
        assert_eq!(a.authenticator_data[32], 0x1d, "UP | UV | BE | BS, no AT");
        let mut msg = a.authenticator_data.clone();
        msg.extend_from_slice(&cdh);
        let sig = Signature::from_der(&a.signature).unwrap();
        assert!(vk.verify(&msg, &sig).is_ok());
        // Bound to the client data: another hash does not verify.
        let mut other = a.authenticator_data.clone();
        other.extend_from_slice(&[0u8; 32]);
        assert!(vk.verify(&other, &sig).is_err());
    }

    #[test]
    fn survives_being_sealed_as_json() {
        let pk = key();
        let back: Passkey = serde_json::from_str(&serde_json::to_string(&pk).unwrap()).unwrap();
        assert_eq!(back, pk);
        let vk = verify_registration(&back.register(&[2u8; 32]).unwrap(), "login.example.com");
        let a = back.assert(&[3u8; 32]).unwrap();
        let mut msg = a.authenticator_data.clone();
        msg.extend_from_slice(&[3u8; 32]);
        assert!(vk
            .verify(&msg, &Signature::from_der(&a.signature).unwrap())
            .is_ok());
        assert!(
            !format!("{pk:?}").contains(&hex::encode(&pk.private_key)),
            "Debug never shows the key"
        );
    }

    #[test]
    fn picked_only_for_its_exact_rp_id_and_allow_list() {
        let a = key();
        let b = Passkey::create("example.com", b"u2", "jo", "", 0, &mut OsRng).unwrap();
        let all = [a.clone(), b.clone()];
        assert_eq!(pick(&all, "login.example.com", &[]), vec![a.clone()]);
        assert_eq!(
            pick(&all, "EXAMPLE.com", &[]),
            vec![b.clone()],
            "a parent domain is a different rpId"
        );
        assert!(pick(&all, "evil-example.com", &[]).is_empty());
        assert_eq!(
            pick(&all, "example.com", std::slice::from_ref(&b.credential_id)),
            vec![b.clone()]
        );
        assert!(pick(&all, "example.com", std::slice::from_ref(&a.credential_id)).is_empty());
    }

    #[test]
    fn bad_input_is_rejected() {
        assert!(Passkey::create("10.0.0.1", b"u", "", "", 0, &mut OsRng).is_err());
        assert!(Passkey::create("[::1]", b"u", "", "", 0, &mut OsRng).is_err());
        assert!(Passkey::create("", b"u", "", "", 0, &mut OsRng).is_err());
        assert!(Passkey::create("exa mple.com", b"u", "", "", 0, &mut OsRng).is_err());
        assert!(Passkey::create("example.com", b"", "", "", 0, &mut OsRng).is_err());
        assert!(Passkey::create("example.com", &[0u8; 65], "", "", 0, &mut OsRng).is_err());
        assert!(key().register(&[0u8; 31]).is_err());
        assert!(key().assert(&[0u8; 33]).is_err());
        assert!(Passkey::create("localhost", b"u", "", "", 0, &mut OsRng).is_ok());
    }

    #[test]
    fn helpers() {
        assert_eq!(base64url(b""), "");
        assert_eq!(base64url(b"f"), "Zg");
        assert_eq!(base64url(b"fo"), "Zm8");
        assert_eq!(base64url(b"foo"), "Zm9v");
        assert_eq!(base64url(&[0xfb, 0xff]), "-_8");
        let j: serde_json::Value =
            serde_json::from_str(&client_data_json("webauthn.get", b"foo", "https://a.b")).unwrap();
        assert_eq!(j["type"], "webauthn.get");
        assert_eq!(j["challenge"], "Zm9v");
        assert_eq!(j["origin"], "https://a.b");
        assert_eq!(j["crossOrigin"], false);
        let mut v = Vec::new();
        cbor::int(&mut v, -7);
        cbor::int(&mut v, 24);
        cbor::int(&mut v, 300);
        assert_eq!(v, [0x26, 0x18, 0x18, 0x19, 0x01, 0x2c]);
    }
}
