//! The hidden picture key (docs/SPEC.md 6.18, "The hidden picture key"):
//! a 128-bit key hidden in the luminance of a picture the user chooses,
//! to survive screenshots, JPEG, shrinking and a photographed print.
//!
//! **Prototype.** Not wired to the vault yet; it exists to measure how
//! much a picture can carry and what it survives.
//!
//! * **Payload.** `K (16) || check (4)`: 160 bits, convolutional code rate
//!   1/3, 498 coded bits.
//! * **The mark.** A tile of `cells x cells` cells repeated over the whole
//!   picture. Each cell is a chip: a public pseudo-random sign times one
//!   coded bit, plus a public pilot pattern for finding the tile. Cells are
//!   drawn with bilinear smoothing, scaled by a visibility mask.
//! * **Reading.** Whiten, find the tile's repetition in the
//!   autocorrelation, the pilot's offset and orientation, refine a
//!   perspective map patch by patch, fold all copies, Viterbi, check.

// Prototype: not wired to the vault yet, so most of it is unused.
#![allow(dead_code, unused_imports)]

pub mod attack;
mod conv;
mod embed;
mod fft;
pub mod gallery;
pub mod image;
mod read;
#[cfg(test)]
mod tests;

use sha2::{Digest, Sha256};

pub use embed::{embed, embed_checked, Strength, BOOST};
pub use read::{read, read_gray, Reading};

/// Bytes of key a picture holds.
pub const KEY: usize = 16;
const CHECK: usize = 4;
const MSG_BITS: usize = (KEY + CHECK) * 8;
/// Coded bits in the tile.
pub const CODED: usize = (MSG_BITS + conv::TAIL) * 3;

/// The mark's geometry.
#[derive(Clone, Copy, Debug)]
pub struct Params {
    /// Cells per side of the tile (a power of 2).
    pub cells: usize,
    /// Pixels per cell in the 2048-px picture.
    pub cell_px: f32,
    /// Share of the mark's energy in the pilot.
    pub pilot: f32,
}

pub const DEFAULT: Params = Params {
    cells: 32,
    cell_px: 10.0,
    pilot: 0.3,
};

fn check(key: &[u8; KEY]) -> [u8; CHECK] {
    let h = Sha256::new()
        .chain_update(b"vulti/emergency/key/check/v2")
        .chain_update(key)
        .finalize();
    h[..CHECK].try_into().expect("4 bytes")
}

fn message_bits(key: &[u8; KEY]) -> Vec<u8> {
    key.iter()
        .chain(check(key).iter())
        .flat_map(|b| (0..8).rev().map(move |i| (b >> i) & 1))
        .collect()
}

/// The key in decoded message bits, if the check holds.
fn key_of(bits: &[u8]) -> Option<[u8; KEY]> {
    let bytes: Vec<u8> = bits
        .chunks_exact(8)
        .map(|c| c.iter().fold(0u8, |a, &b| (a << 1) | b))
        .collect();
    let key: [u8; KEY] = bytes[..KEY].try_into().ok()?;
    (bytes[KEY..] == check(&key)).then_some(key)
}

/// Where every coded bit and the pilot sit in the tile. Fixed and public.
pub(crate) struct Layout {
    pub n: usize,
    /// Each cell's chip sign.
    pub sign: Vec<f32>,
    /// Each cell's coded bit.
    pub bit: Vec<u16>,
    /// Each cell's pilot sign.
    pub pilot: Vec<f32>,
}

impl Layout {
    pub fn new(n: usize) -> Self {
        let seed = Sha256::digest(b"vulti/emergency/key/layout/v2");
        let mut rng = super::Rng::new(u64::from_be_bytes(seed[..8].try_into().expect("8")));
        let cells = n * n;
        let mut bit: Vec<u16> = (0..cells).map(|i| (i % CODED) as u16).collect();
        for i in (1..cells).rev() {
            bit.swap(i, rng.below(i + 1));
        }
        let mut sign = || if rng.next() & 1 == 1 { 1.0 } else { -1.0 };
        let s: Vec<f32> = (0..cells).map(|_| sign()).collect();
        let p: Vec<f32> = (0..cells).map(|_| sign()).collect();
        Layout {
            n,
            sign: s,
            bit,
            pilot: p,
        }
    }

    /// The tile's cell values for `coded`, unit power.
    pub fn tile(&self, coded: &[u8], pilot: f32) -> Vec<f32> {
        let (a, p) = ((1.0 - pilot).sqrt(), pilot.sqrt());
        (0..self.n * self.n)
            .map(|i| {
                let d = if coded[self.bit[i] as usize] == 1 {
                    1.0
                } else {
                    -1.0
                };
                a * self.sign[i] * d + p * self.pilot[i]
            })
            .collect()
    }
}

fn coded_of(key: &[u8; KEY]) -> Vec<u8> {
    conv::encode(&message_bits(key))
}
