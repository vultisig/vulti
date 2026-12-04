//! The one-shot migration of the owner's vault from version 1 (P-256) to
//! version 3 (post-quantum), docs/PQ-HYBRID.md 8. There is one such vault,
//! with three devices; once its owner confirms the migration worked, this
//! module and every version 1 path are removed.
//!
//! Run by an unlocked device of the old vault, which holds its secret and
//! acts as the trusted dealer (PQ-HYBRID.md 5.4):
//! - a new P-384 threshold key `x'` and a new Shamir key `k'`, dealt to
//!   devices 1, 2 and 3 at the next epoch (an old emergency key is not
//!   carried over: it opens nothing afterwards, and a new one is exported
//!   the usual way);
//! - a new random vault secret `m`, so nothing from the old keys survives
//!   (PQ-HYBRID.md 8: the secret is rotated, not re-wrapped);
//! - every record of the vault's log, and of its decoy vault's, opened with
//!   the old keys and sealed again with the new ones: authenticated records
//!   stay authenticated, locked saves stay proposals. Retirements are not
//!   carried: the new log starts with the live records only.

use crate::error::{Error, Result};
use crate::group::DeviceId;
use crate::pq_share;
use crate::sharing::{deal_trusted, KeyShare};
use crate::sync::VaultLog;
use crate::vault::{UnlockedVault, VaultPublic};
use p256::elliptic_curve::Field;
use p384::NistP384;
use rand_core::CryptoRngCore;
use zeroize::Zeroize;

/// The members of the vault being migrated.
pub const MEMBERS: [DeviceId; 3] = [1, 2, 3];
const THRESHOLD: u8 = 2;

/// Everything the three devices store afterwards.
pub struct Migrated {
    pub vault: VaultPublic,
    pub log: VaultLog,
    /// The decoy vault and its log, when the old vault had one.
    pub decoy: Option<(VaultPublic, VaultLog)>,
    /// Devices 1, 2 and 3's new shares, each with its `k_j`. Each goes only
    /// to its own device.
    pub shares: Vec<KeyShare<NistP384>>,
    /// A session of the new vault, for the device that ran the migration.
    pub unlocked: UnlockedVault,
    /// Records that did not open with the old keys and were left behind.
    pub dropped: usize,
}

/// Migrate `vault` (version 1, open in `unlocked`) and its `log`; `decoy`:
/// the decoy vault and its log, if any. `epoch`: the new shares' epoch,
/// past every old share's.
pub fn migrate(
    unlocked: &UnlockedVault,
    vault: &VaultPublic,
    log: &VaultLog,
    decoy: Option<(&VaultPublic, &VaultLog)>,
    epoch: u32,
    rng: &mut impl CryptoRngCore,
) -> Result<Migrated> {
    if vault.is_v3() || unlocked.is_v3() || !unlocked.owns(vault) {
        return Err(Error::OtherVault);
    }
    let old_decoy = decoy
        .map(|(v, l)| Ok::<_, Error>((unlocked.open_decoy(v)?, l)))
        .transpose()?;

    let mut shares = deal_trusted::<NistP384>(&MEMBERS, THRESHOLD, epoch, rng)?;
    let mut k = p256::Scalar::random(&mut *rng);
    let ks = pq_share::deal(&k, THRESHOLD, &MEMBERS, rng)?;
    for s in shares.iter_mut() {
        s.pq = Some(ks[&s.id]);
    }
    let group = shares[0].public.group_public;
    let made = VaultPublic::create_v3(&group, &k, rng).and_then(|(v, u)| {
        let d = match &old_decoy {
            Some(_) => Some(u.create_decoy_v3(&group, &k, rng)?),
            None => None,
        };
        Ok((v, u, d))
    });
    k.zeroize();
    let (new_vault, new_unlocked, new_decoy) = made?;

    let (new_log, mut dropped) = reseal(unlocked, log, &new_vault, &new_unlocked, rng)?;
    let decoy = match (old_decoy, new_decoy) {
        (Some((old_u, old_log)), Some(new_decoy)) => {
            let new_u = new_unlocked.open_decoy(&new_decoy)?;
            let (l, d) = reseal(&old_u, old_log, &new_decoy, &new_u, rng)?;
            dropped += d;
            Some((new_decoy, l))
        }
        _ => None,
    };
    Ok(Migrated {
        vault: new_vault,
        log: new_log,
        decoy,
        shares,
        unlocked: new_unlocked,
        dropped,
    })
}

/// Every record of `log`, opened with `old` and sealed again for `vault`.
fn reseal(
    old: &UnlockedVault,
    log: &VaultLog,
    vault: &VaultPublic,
    new: &UnlockedVault,
    rng: &mut impl CryptoRngCore,
) -> Result<(VaultLog, usize)> {
    let mut out = VaultLog::default();
    let mut dropped = 0;
    for sealed in log.record_bytes() {
        let Ok((entry, authenticated)) = old.open_record(&sealed) else {
            dropped += 1;
            continue;
        };
        let again = if authenticated {
            new.seal_entry(vault, &entry, rng)?
        } else {
            vault.seal_entry(&entry, rng)?
        };
        out.add(&again);
    }
    Ok((out, dropped))
}
