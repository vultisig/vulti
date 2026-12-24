//! The hidden picture key (docs/SPEC.md 6.18, "The hidden picture key"):
//! a 128-bit key hidden in the luminance of a picture the user chooses,
//! to survive screenshots, JPEG, shrinking and a photographed print.
//!
//! [`hide`] and [`find`] are what the vault uses (`emergency::HiddenKey`);
//! the rest is also exercised by `tests.rs` `measure`.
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

// Some damage and measuring helpers are only used by the tests.
#![allow(dead_code, unused_imports)]

pub mod attack;
mod conv;
mod embed;
mod fft;
pub mod gallery;
pub mod image;
mod par;
mod read;
#[cfg(test)]
mod tests;

use sha2::{Digest, Sha256};
use zeroize::{Zeroize, Zeroizing};

pub use embed::{embed, embed_checked, embed_scrambled, Strength, BOOST};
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

/// The key's bits and its check's, a byte each: the key itself.
fn message_bits(key: &[u8; KEY]) -> Zeroizing<Vec<u8>> {
    // Room for all of it: a vector that grows leaves its old bytes behind.
    let mut out = Zeroizing::new(Vec::with_capacity(MSG_BITS));
    for b in key.iter().chain(check(key).iter()) {
        out.extend((0..8).rev().map(|i| (b >> i) & 1));
    }
    out
}

/// The key in decoded message bits, if the check holds.
fn key_of(bits: &[u8]) -> Option<Zeroizing<[u8; KEY]>> {
    if bits.len() != MSG_BITS {
        return None;
    }
    let mut bytes = Zeroizing::new([0u8; KEY + CHECK]);
    for (o, c) in bytes.iter_mut().zip(bits.chunks_exact(8)) {
        *o = c.iter().fold(0u8, |a, &b| (a << 1) | b);
    }
    let mut key = Zeroizing::new([0u8; KEY]);
    key.copy_from_slice(&bytes[..KEY]);
    (bytes[KEY..] == check(&key)).then_some(key)
}

/// A picture with a key in it, or a plane made from one, wiped when it is
/// dropped.
struct Marked(image::Gray);

impl std::ops::Deref for Marked {
    type Target = image::Gray;
    fn deref(&self) -> &image::Gray {
        &self.0
    }
}

impl Drop for Marked {
    fn drop(&mut self) {
        self.0.px.zeroize();
    }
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

    /// The tile's cell values for `coded`, unit power. They are the key.
    pub fn tile(&self, coded: &[u8], pilot: f32) -> Zeroizing<Vec<f32>> {
        let (a, p) = ((1.0 - pilot).sqrt(), pilot.sqrt());
        let cells = (0..self.n * self.n)
            .map(|i| {
                let d = if coded[self.bit[i] as usize] == 1 {
                    1.0
                } else {
                    -1.0
                };
                a * self.sign[i] * d + p * self.pilot[i]
            })
            .collect();
        Zeroizing::new(cells)
    }
}

/// Scrambles of the coded bits a picture may carry. Scramble 0 flips
/// nothing; the others flip a fixed public pattern, so a key whose tile
/// happens to clash with a picture's own structure can be drawn as a
/// different tile. The reader tries each; the check says which was used.
pub const SCRAMBLES: usize = 4;

/// The coded bits scramble `s` flips (1) and keeps (0).
fn scramble_mask(s: usize) -> Vec<u8> {
    if s == 0 {
        return vec![0; CODED];
    }
    let seed = Sha256::new()
        .chain_update(b"vulti/emergency/key/scramble/v1")
        .chain_update([s as u8])
        .finalize();
    let mut rng = super::Rng::new(u64::from_be_bytes(seed[..8].try_into().expect("8")));
    (0..CODED).map(|_| (rng.next() & 1) as u8).collect()
}

fn coded_of(key: &[u8; KEY], scramble: usize) -> Zeroizing<Vec<u8>> {
    let mut coded = Zeroizing::new(conv::encode(&message_bits(key)));
    for (c, m) in coded.iter_mut().zip(scramble_mask(scramble)) {
        *c ^= m;
    }
    coded
}

/// Long side, in pixels, of a picture with a key hidden in it.
pub const SIDE: usize = 2048;

/// The soft-bit SNR a picture must keep after every check damage before it
/// is used; Viterbi needs about 1.4.
pub const MARGIN: f32 = 2.0;

/// The first boost step [`hide`] retries with the other scrambles.
const STRONG: usize = 5;

/// The most pixels a picture to read or to hide a key in may have, 2^26
/// (8192 x 8192): what the smallest device can hold ([`image::MAX_PIXELS`]
/// of a 32-bit one), so that every device takes the same pictures. The apps
/// shrink a picture to 4096 on its long side first.
pub const MAX_PIXELS: usize = 1 << 26;

/// Whether a picture whose short side is `short` as read can show a tile of
/// `cells` repeating: `read::find_lattice` looks for repeats from 1.2 tiles
/// (at least 12 px) to 0.45 of the short side apart, and wants 1.2 between
/// the two. For the default tile, 103 px.
fn shows(short: usize, cells: usize) -> bool {
    0.45 * short as f32 >= (1.2 * cells as f32).max(12.0) * 1.2
}

/// The size [`attack::suite`] shrinks a picture to: the smallest a hidden
/// key must survive.
const SHRUNK: usize = 800;

/// The short side of a `w x h` picture scaled to `side` on its long one.
fn short_at(w: usize, h: usize, side: usize) -> usize {
    scaled(w.min(h), side as f32 / w.max(h) as f32)
}

/// Whether a `w x h` picture is one [`find`] looks in: at least 103 px on
/// its short side as read (at most [`SIDE`] on the long one, so no longer
/// than about 20 times its height), at most [`MAX_PIXELS`]. No key can be
/// read from any other, and saying so takes no time.
pub fn can_read(w: usize, h: usize) -> bool {
    can_show(w, h, DEFAULT.cells)
}

/// [`can_read`] for a tile of `cells`.
fn can_show(w: usize, h: usize, cells: usize) -> bool {
    fits(w, h) && shows(w.min(h), cells) && (w.max(h) <= SIDE || shows(short_at(w, h, SIDE), cells))
}

/// Whether a `w x h` picture is one [`hide`] tries: from 16 x 16 (it is
/// scaled up) to [`MAX_PIXELS`], and no longer than about 7.7 times its
/// height, past which the picture shrunk to 800 px cannot be read.
pub fn can_hold(w: usize, h: usize) -> bool {
    fits(w, h)
        && w.min(h) >= 16
        && shows(
            scaled(short_at(w, h, SIDE), SHRUNK as f32 / SIDE as f32),
            DEFAULT.cells,
        )
}

fn fits(w: usize, h: usize) -> bool {
    image::fits(w, h) && w * h <= MAX_PIXELS
}

/// Whether `rgba` is the whole of a `w x h` picture: four bytes for every
/// pixel, no fewer and no more. A length worked out without [`fits`] wraps
/// around for sides a caller made up, and then no bytes at all are "a
/// picture" that reads as black.
fn is_whole(rgba: &[u8], w: usize, h: usize) -> bool {
    fits(w, h) && rgba.len() == w * h * 4
}

/// `x * f` to the nearest whole number, at least 1.
fn scaled(x: usize, f: f32) -> usize {
    ((x as f32 * f).round() as usize).max(1)
}

/// A picture with a key hidden in it, `width x height` RGBA. The picture
/// is the key: the caller wipes `rgba`, and every copy it makes, when the
/// user has it.
pub struct Hidden {
    pub rgba: Vec<u8>,
    pub width: usize,
    pub height: usize,
    /// The boost step used (0 to 7; 6 and 7 are textured).
    pub step: usize,
}

/// `rgba` scaled so its long side is [`SIDE`].
fn to_side(rgba: &[u8], w: usize, h: usize) -> (Vec<u8>, usize, usize) {
    let f = SIDE as f32 / w.max(h) as f32;
    let (nw, nh) = (scaled(w, f), scaled(h, f));
    if (nw, nh) == (w, h) {
        return (rgba.to_vec(), w, h);
    }
    let chans: Vec<image::Gray> = (0..4)
        .map(|c| {
            let mut g = image::Gray::new(w, h, 0.0);
            for (o, p) in g.px.iter_mut().zip(rgba.chunks_exact(4)) {
                *o = p[c] as f32 / 255.0;
            }
            g.resize(nw, nh)
        })
        .collect();
    let mut out = vec![0u8; nw * nh * 4];
    for (i, px) in out.chunks_exact_mut(4).enumerate() {
        for c in 0..4 {
            px[c] = (chans[c].px[i].clamp(0.0, 1.0) * 255.0).round() as u8;
        }
    }
    (out, nw, nh)
}

/// Hide `key` in `rgba` (`w x h`, any size; scaled to [`SIDE`] on its long
/// side). Climbs the boost steps from 2 until the picture still reads with
/// [`MARGIN`] after every damage in [`attack::suite`], the hardest first so
/// a weak step stops early. If none does, the strong steps again with each
/// other scramble ([`SCRAMBLES`]): a key's tile can clash with a picture
/// (about 1 key in 25 for some gallery pictures) where another tile
/// doesn't. `None`: nothing survives (a dark picture of fine repeating
/// lines, say), or its shape is not one a key fits in ([`can_hold`]); offer
/// the gallery.
pub fn hide(rgba: &[u8], w: usize, h: usize, key: &[u8; KEY]) -> Option<Hidden> {
    if !can_hold(w, h) || !is_whole(rgba, w, h) {
        return None;
    }
    let (src, w, h) = to_side(rgba, w, h);
    let p = DEFAULT;
    let mut suite = attack::suite();
    suite.reverse(); // the prints first
    let tries = BOOST
        .iter()
        .enumerate()
        .skip(2)
        .map(|(step, s)| (step, s, 0))
        .chain((1..SCRAMBLES).flat_map(|sc| {
            BOOST
                .iter()
                .enumerate()
                .skip(STRONG)
                .map(move |(step, s)| (step, s, sc))
        }));
    for (step, s, scramble) in tries {
        let mut out = Zeroizing::new(embed_scrambled(&src, w, h, key, &p, s, scramble));
        let g = Marked(image::Gray::from_rgba(&out, w, h));
        let ok = suite
            .iter()
            .map(|(_, f)| Marked(f(&g)))
            .all(|d| read_gray(&d, &p).is_some_and(|r| &r.key == key && r.snr >= MARGIN));
        if ok {
            return Some(Hidden {
                rgba: std::mem::take(&mut *out),
                width: w,
                height: h,
                step,
            });
        }
    }
    None
}

/// The key hidden in `rgba` (`w x h`), if any: a candidate, which only the
/// vault's sealed share can confirm ([`key_of`]). `None` at once for a shape
/// no key can be read from ([`can_read`]). The caller wipes the key and
/// `rgba`; what this makes of either is wiped (but for the working copies
/// inside [`image`]'s blur and [`fft`]).
pub fn find(rgba: &[u8], w: usize, h: usize) -> Option<[u8; KEY]> {
    if !can_read(w, h) || !is_whole(rgba, w, h) {
        return None;
    }
    read(rgba, w, h, &DEFAULT).map(|r| r.key)
}
