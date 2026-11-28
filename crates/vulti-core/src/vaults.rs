//! Blind vault slots: several vaults on one device, none of them listed.
//!
//! Everything a device keeps for one vault (key share, roster, public vault
//! material, vault log) is one blob, stored under a tag. For a vault name `n`
//! the device computes `z = ECDH(device_key, HashToCurve(n))` inside its
//! hardware keystore, exactly as the quick tier does for a host, and derives
//! the tag and the blob's key from `z`. Consequences:
//!
//! * the device stores no list of vaults and no vault names. Whoever holds
//!   the files sees random tags and ciphertext and cannot test "is there a
//!   vault called X?" without the hardware key and a user approval;
//! * typing a name that has no vault and typing nothing useful look the
//!   same: the tag is simply not there;
//! * [`decoy`] slots are indistinguishable from real ones, so the number of
//!   slots is an upper bound on the number of vaults, not the number.
//!
//! Remaining leakage, by design: blob sizes (padded to 4 KiB buckets) grow
//! with what a vault holds, and someone with two copies of the storage from
//! different times can see which slots changed in between.
//!
//! Slots are bound to one device's key and are never synced.

use crate::error::{Error, Result};
use crate::group::pk;
use crate::quick::DeviceKey;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use hkdf::Hkdf;
use p256::elliptic_curve::hash2curve::{ExpandMsgXmd, GroupDigest};
use p256::NistP256;
use rand_core::CryptoRngCore;
use sha2::Sha256;
use zeroize::Zeroize;

// A different suite tag from the quick tier's, so a vault name and a host
// can never share a point even if they are the same string.
const H2C_DST: &[u8] = b"vulti/vault-slot/v1/P256_XMD:SHA-256_SSWU_RO_";
const TAG_INFO: &[u8] = b"vulti/vault-slot/tag/v1";
const KEY_INFO: &[u8] = b"vulti/vault-slot/key/v1";
const BUCKET: usize = 4096;
const NONCE_LEN: usize = 24;
const AEAD_TAG: usize = 16;
/// Longest vault name, in characters after normalisation.
pub const MAX_NAME: usize = 64;
/// The name offered when the first vault is created.
pub const DEFAULT_NAME: &str = "main";
const QR_SEPARATOR: char = '.';
const DECOY_INPUT: &[u8] = b"\x00decoy";

/// Reduce a typed vault name to the string that is hashed. A blind lookup
/// cannot fuzzy-match, so every platform must normalise identically: trim,
/// lowercase, and runs of whitespace become one space. Control characters
/// are refused. `" My  Vault "` and `"my vault"` are the same vault.
pub fn normalize_vault_name(name: &str) -> Result<String> {
    let n = name.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase();
    if n.is_empty() || n.chars().count() > MAX_NAME || n.chars().any(char::is_control) {
        return Err(Error::BadVaultName);
    }
    Ok(n)
}

/// The handle to one vault's storage on this device. Deriving it is one
/// hardware-key operation (one user approval). It holds the blob key, so
/// keep it only while that vault is being set up or is unlocked.
pub struct VaultSlot {
    tag: String,
    key: [u8; 32],
}

impl Drop for VaultSlot {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

impl VaultSlot {
    pub fn derive(device: &dyn DeviceKey, name: &str) -> Result<Self> {
        Self::derive_input(device, normalize_vault_name(name)?.as_bytes())
    }

    /// The slot of this device's decoy vault: the one that opens when the
    /// typed name has no vault. It is not found by any name (a normalised
    /// name never contains a control character), but by every wrong one.
    /// One hardware-key operation, like [`Self::derive`].
    pub fn derive_decoy(device: &dyn DeviceKey) -> Result<Self> {
        Self::derive_input(device, DECOY_INPUT)
    }

    fn derive_input(device: &dyn DeviceKey, input: &[u8]) -> Result<Self> {
        let point = NistP256::hash_from_bytes::<ExpandMsgXmd<Sha256>>(&[input], &[H2C_DST])
            .map_err(|_| Error::BadVaultName)?;
        let mut z = device.ecdh(&pk(point)?)?;
        let hk = Hkdf::<Sha256>::new(None, &z);
        z.zeroize();
        let mut tag = [0u8; 32];
        let mut key = [0u8; 32];
        hk.expand(TAG_INFO, &mut tag).expect("32 bytes is a valid HKDF length");
        hk.expand(KEY_INFO, &mut key).expect("32 bytes is a valid HKDF length");
        Ok(Self { tag: hex::encode(tag), key })
    }

    /// Where the blob is stored (64 lowercase hex characters). Says nothing
    /// about the name without the device key.
    pub fn tag(&self) -> &str {
        &self.tag
    }

    /// Encrypt this vault's state. The output length is `40 + k·4096` bytes.
    pub fn seal(&self, plaintext: &[u8], rng: &mut impl CryptoRngCore) -> Result<Vec<u8>> {
        let len = u32::try_from(plaintext.len()).map_err(|_| Error::Malformed)?;
        let mut padded = Vec::with_capacity((plaintext.len() + 4).div_ceil(BUCKET) * BUCKET);
        padded.extend_from_slice(&len.to_be_bytes());
        padded.extend_from_slice(plaintext);
        padded.resize(padded.len().div_ceil(BUCKET) * BUCKET, 0);
        let mut nonce = [0u8; NONCE_LEN];
        rng.fill_bytes(&mut nonce);
        let sealed = XChaCha20Poly1305::new((&self.key).into())
            .encrypt(XNonce::from_slice(&nonce), Payload { msg: &padded, aad: self.tag.as_bytes() });
        padded.zeroize();
        let mut out = nonce.to_vec();
        out.extend(sealed.map_err(|_| Error::Malformed)?);
        Ok(out)
    }

    /// Decrypt a blob written by [`Self::seal`] under the same name on the
    /// same device.
    pub fn open(&self, blob: &[u8]) -> Result<Vec<u8>> {
        if blob.len() < NONCE_LEN + AEAD_TAG {
            return Err(Error::Malformed);
        }
        let (nonce, body) = blob.split_at(NONCE_LEN);
        let mut padded = XChaCha20Poly1305::new((&self.key).into())
            .decrypt(XNonce::from_slice(nonce), Payload { msg: body, aad: self.tag.as_bytes() })
            .map_err(|_| Error::Decrypt)?;
        let out = (|| {
            let len = u32::from_be_bytes(padded.get(..4)?.try_into().ok()?) as usize;
            padded.get(4..4usize.checked_add(len)?).map(<[u8]>::to_vec)
        })();
        padded.zeroize();
        out.ok_or(Error::Malformed)
    }
}

/// A slot that belongs to no vault: a random tag and a random blob with the
/// length of a real one. Most are the size of a small vault; some are larger,
/// since real vaults grow.
pub fn decoy(rng: &mut impl CryptoRngCore) -> (String, Vec<u8>) {
    let mut tag = [0u8; 32];
    rng.fill_bytes(&mut tag);
    let buckets = match rng.next_u32() % 8 {
        0..=3 => 1 + rng.next_u32() % 2,
        4..=6 => 3 + rng.next_u32() % 6,
        _ => 9 + rng.next_u32() % 24,
    } as usize;
    let mut blob = vec![0u8; NONCE_LEN + buckets * BUCKET + AEAD_TAG];
    rng.fill_bytes(&mut blob);
    (hex::encode(tag), blob)
}

/// The text of a QR code for a named vault: the offer QR, a dot, and the
/// normalised name as upper-case hex (so the QR stays in alphanumeric mode).
/// The name is not secret from a device that can see the screen.
pub fn qr_with_vault(offer_qr: &str, name: &str) -> Result<String> {
    let name = normalize_vault_name(name)?;
    if offer_qr.contains(QR_SEPARATOR) {
        return Err(Error::Malformed);
    }
    Ok(format!("{offer_qr}{QR_SEPARATOR}{}", hex::encode_upper(name)))
}

/// Split scanned QR text into the offer QR and the vault name it carries.
pub fn split_qr(text: &str) -> Result<(String, String)> {
    let (offer, name) = text.trim().split_once(QR_SEPARATOR).ok_or(Error::Malformed)?;
    let name = String::from_utf8(hex::decode(name).map_err(|_| Error::Malformed)?).map_err(|_| Error::Malformed)?;
    if normalize_vault_name(&name).ok().as_deref() != Some(name.as_str()) {
        return Err(Error::BadVaultName);
    }
    Ok((offer.to_owned(), name))
}
