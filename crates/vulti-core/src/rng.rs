//! The system's random generator, for `rand_core` 0.10 (the `p256` and
//! `p384` 0.14 stack). `rand_core` no longer ships one; this one reads
//! getrandom, and panics only if the OS cannot supply randomness at all, as
//! `rand_core` 0.6's `OsRng` did.

use core::convert::Infallible;
use rand_core::{TryCryptoRng, TryRng};

/// The OS generator, a unit value: `&mut OsRng` as before.
#[derive(Clone, Copy, Debug, Default)]
pub struct OsRng;

impl TryRng for OsRng {
    type Error = Infallible;
    fn try_next_u32(&mut self) -> Result<u32, Infallible> {
        let mut b = [0u8; 4];
        self.try_fill_bytes(&mut b)?;
        Ok(u32::from_le_bytes(b))
    }
    fn try_next_u64(&mut self) -> Result<u64, Infallible> {
        let mut b = [0u8; 8];
        self.try_fill_bytes(&mut b)?;
        Ok(u64::from_le_bytes(b))
    }
    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Infallible> {
        getrandom::fill(dst).expect("the system random generator failed");
        Ok(())
    }
}

impl TryCryptoRng for OsRng {}
