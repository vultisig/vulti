//! The system's random generator, for `rand_core` 0.10 (the `p256` and
//! `p384` 0.14 stack). `rand_core` no longer ships one; this one reads
//! getrandom, and panics only if the OS cannot supply randomness at all, as
//! `rand_core` 0.6's `OsRng` did.

use core::convert::Infallible;
use rand_core::{TryCryptoRng, TryRng};
use zeroize::Zeroizing;

/// The OS generator, a unit value: `&mut OsRng` as before. The bytes behind
/// a `next_u32` or `next_u64` are wiped here; the number itself is the caller's.
#[derive(Clone, Copy, Debug, Default)]
pub struct OsRng;

impl TryRng for OsRng {
    type Error = Infallible;
    fn try_next_u32(&mut self) -> Result<u32, Infallible> {
        let mut b = Zeroizing::new([0u8; 4]);
        self.try_fill_bytes(b.as_mut_slice())?;
        Ok(u32::from_le_bytes(*b))
    }
    fn try_next_u64(&mut self) -> Result<u64, Infallible> {
        let mut b = Zeroizing::new([0u8; 8]);
        self.try_fill_bytes(b.as_mut_slice())?;
        Ok(u64::from_le_bytes(*b))
    }
    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Infallible> {
        getrandom::fill(dst).expect("the system random generator failed");
        Ok(())
    }
}

impl TryCryptoRng for OsRng {}
