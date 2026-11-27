//! Full tier: the vault key hierarchy and entry sealing.
//!
//! ```text
//! threshold key P (2-of-3, never assembled)
//!   └─ wraps → vault entry key e   (one threshold unlock per session)
//!                └─ opens → every entry, each sealed to E = e·G
//! ```
//!
//! Because entries are sealed to a *public* key, any single locked device can
//! add an entry. Reading entries requires `e`, which requires two devices.

use crate::error::{Error, Result};
use crate::group::{hash_to_scalar, pk};
use crate::seal;
use crate::sharing::PublicShares;
use crate::unlock::{combine, PartialUnlock};
use p256::ecdsa::SigningKey;
use p256::elliptic_curve::{Field, PrimeField};
use p256::{ProjectivePoint, PublicKey, Scalar};
use rand_core::CryptoRngCore;
use serde::{Deserialize, Serialize};
use zeroize::Zeroize;

const WRAP_AAD: &[u8] = b"vulti/vault-key/v1";
const ENTRY_AAD: &[u8] = b"vulti/entry/v1";

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Credential {
    pub username: String,
    pub password: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Entry {
    /// Random unique id, stable across edits. Used to merge on sync.
    pub id: String,
    /// Host the entry belongs to (empty for a pure note).
    pub host: String,
    pub username: String,
    pub password: String,
    pub notes: String,
    /// Whether devices may copy this entry into their single-device quick tier.
    pub quick: bool,
    /// Unix seconds; last writer wins on merge.
    pub updated_at: u64,
    /// A deletion marker. Kept in the log so a delete beats older edits
    /// arriving later from a device that was offline.
    #[serde(default)]
    pub deleted: bool,
}

/// The key that authorises removing records from the vault log. It is
/// derived from the entry secret, so only an unlocked (two-device) session
/// has it: a single device can add records but never remove or replace them.
fn retire_key(entry_secret: &Scalar) -> Result<SigningKey> {
    let mut bytes = entry_secret.to_repr();
    let s = hash_to_scalar(b"vulti/retire-key/v1", &[&bytes]);
    bytes.zeroize();
    SigningKey::from_bytes(&s.to_repr()).map_err(|_| Error::Malformed)
}

/// Public vault material. Safe to store unencrypted and sync between devices.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct VaultPublic {
    /// Entries are sealed to this key.
    pub entry_public: PublicKey,
    /// The matching private key, sealed to the threshold key.
    pub wrapped_entry_secret: Vec<u8>,
    /// Verifies that a record was retired by an unlocked session.
    pub retire_public: PublicKey,
}

impl VaultPublic {
    /// Create the entry key and wrap it to the threshold key. Run once at
    /// vault setup; the creating device forgets the secret when this returns.
    pub fn create(group_public: &PublicKey, rng: &mut impl CryptoRngCore) -> Result<Self> {
        let mut e = Scalar::random(&mut *rng);
        let entry_public = pk(ProjectivePoint::GENERATOR * e)?;
        let retire_public = retire_key(&e).map(|k| PublicKey::from(k.verifying_key()));
        let mut bytes = e.to_repr();
        let wrapped = seal::seal(group_public, &bytes, WRAP_AAD, rng);
        bytes.zeroize();
        e.zeroize();
        Ok(Self { entry_public, wrapped_entry_secret: wrapped?, retire_public: retire_public? })
    }

    /// The point each device must multiply by its share to unlock.
    pub fn unlock_challenge(&self) -> Result<PublicKey> {
        seal::ephemeral_of(&self.wrapped_entry_secret)
    }

    /// Seal an entry. Needs no unlock, so it works on a single locked device.
    pub fn seal_entry(&self, entry: &Entry, rng: &mut impl CryptoRngCore) -> Result<Vec<u8>> {
        let mut json = serde_json::to_vec(entry).map_err(|_| Error::Malformed)?;
        let out = seal::seal(&self.entry_public, &json, ENTRY_AAD, rng);
        json.zeroize();
        out
    }

    /// Complete a full unlock from `threshold` verified partials.
    pub fn unlock(&self, shares: &PublicShares, partials: &[PartialUnlock]) -> Result<UnlockedVault> {
        let shared = combine(shares, &self.unlock_challenge()?, partials)?;
        let mut bytes = seal::open_with_shared(
            &shared,
            &shares.group_public,
            &self.wrapped_entry_secret,
            WRAP_AAD,
        )?;
        let repr: [u8; 32] = bytes.as_slice().try_into().map_err(|_| Error::Malformed)?;
        bytes.zeroize();
        let secret = Option::<Scalar>::from(Scalar::from_repr(repr.into())).ok_or(Error::Malformed)?;
        let retire = retire_key(&secret)?;
        if pk(ProjectivePoint::GENERATOR * secret)? != self.entry_public
            || PublicKey::from(retire.verifying_key()) != self.retire_public
        {
            return Err(Error::Decrypt);
        }
        Ok(UnlockedVault { secret, retire })
    }
}

/// An unlocked session. Holds the entry key in memory; drop it to lock.
pub struct UnlockedVault {
    secret: Scalar,
    pub(crate) retire: SigningKey,
}

impl UnlockedVault {
    pub fn open_entry(&self, sealed: &[u8]) -> Result<Entry> {
        let mut json = seal::open_with_secret(&self.secret, sealed, ENTRY_AAD)?;
        let entry = serde_json::from_slice(&json).map_err(|_| Error::Malformed);
        json.zeroize();
        entry
    }
}

impl Drop for UnlockedVault {
    fn drop(&mut self) {
        self.secret.zeroize();
    }
}
