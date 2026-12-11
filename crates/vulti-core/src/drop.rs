//! Drops: a file handed from one device of a vault to its others, outside
//! the vault.
//!
//! The device that drops a file seals it in chunks ([`crate::blob`]) and
//! writes one **ticket** for each of the vault's other devices: the file's
//! name, size, blob id and key, sealed to that device's quick key. A ticket
//! is written with public keys only, so a locked device can drop; it is
//! opened with one hardware-key operation (one user approval), so a locked
//! device can take a drop. The sealed chunks travel by blob id like any
//! blob, and a device without the ticket's key can carry them but not read
//! them.
//!
//! A drop is never in the vault log, which keeps every record for ever: a
//! drop is deleted from every device once one of them has all of it.
//!
//! A drop is named by its blob id, which the ticket repeats inside the
//! seal: a ticket moved to another drop's place does not open as that drop.

use crate::blob::{is_blob_id, FileRef, CHUNK, MAX_CHUNKED_FILE};
use crate::error::{Error, Result};
use crate::quick::DeviceKey;
use crate::seal;
use p256::PublicKey;
use rand_core::CryptoRng;

const DROP_AAD: &[u8] = b"vulti/drop/v1";
const DROP_TAG: &str = "vulti/drop";
/// Sealed tickets are padded to a multiple of this, so a ticket's length
/// does not give away the length of the file's name.
const DROP_PAD: usize = 512;

/// What a device needs to take a drop.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DropTicket {
    /// The file, sealed in chunks: `chunk` is [`CHUNK`]. `label` and
    /// `folder` are not used.
    pub file: FileRef,
    /// The name of the device that dropped it, as it calls itself.
    pub from: String,
    /// Unix seconds when it was dropped, by that device's clock.
    pub at: u64,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct Plain {
    /// Says what this is, so it never opens as anything else.
    t: String,
    v: u8,
    file: FileRef,
    from: String,
    at: u64,
}

impl DropTicket {
    /// Seal to another device's quick key (`recipient`: its public half).
    pub fn seal(&self, recipient: &PublicKey, rng: &mut impl CryptoRng) -> Result<Vec<u8>> {
        check(&self.file)?;
        let plain = Plain {
            t: DROP_TAG.into(),
            v: 1,
            file: self.file.clone(),
            from: self.from.clone(),
            at: self.at,
        };
        let mut bytes = serde_json::to_vec(&plain).map_err(|_| Error::Malformed)?;
        // JSON ignores trailing spaces.
        bytes.resize(bytes.len().div_ceil(DROP_PAD) * DROP_PAD, b' ');
        seal::seal(recipient, &bytes, DROP_AAD, rng)
    }

    /// Open the ticket of the drop named `blob_id`, sealed to this device's
    /// key: one hardware-key operation. Fails for another drop's ticket.
    pub fn open(
        device: &dyn DeviceKey,
        own_public: &PublicKey,
        blob_id: &str,
        sealed: &[u8],
    ) -> Result<DropTicket> {
        let bytes = crate::share::open_with_key(device, own_public, sealed, DROP_AAD)?;
        let plain: Plain = serde_json::from_slice(&bytes).map_err(|_| Error::Malformed)?;
        if plain.t != DROP_TAG || plain.v != 1 || plain.file.blob != blob_id {
            return Err(Error::Malformed);
        }
        check(&plain.file)?;
        Ok(DropTicket {
            file: plain.file,
            from: plain.from,
            at: plain.at,
        })
    }
}

fn check(file: &FileRef) -> Result<()> {
    let key_ok = file.key.len() == 64 && file.key.bytes().all(|b| b.is_ascii_hexdigit());
    if file.chunk as usize != CHUNK
        || file.size > MAX_CHUNKED_FILE
        || !is_blob_id(&file.blob)
        || !key_ok
    {
        return Err(Error::Malformed);
    }
    Ok(())
}
