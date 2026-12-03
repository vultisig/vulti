//! The emergency key as a picture (docs/SPEC.md 6.18, "The picture"): a
//! generated piece of quiet art whose shapes are the key.
//!
//! * **Payload.** 36 bytes (the share's epoch and scalar) and a 4-byte
//!   check, encoded with Reed-Solomon into 80 bytes (40 parity bytes: 20
//!   byte errors, or 40 erasures, or a mix), whitened with a fixed public
//!   stream so the marks look evenly random, 640 bits in all.
//! * **Where the bits are.** Only in the shape or position of marks: which
//!   way a tile or line turns, which corner a star or chip sits in, a
//!   note's pitch, a ridge's peak, a book's height. Never in colour: the
//!   palette, the ground's texture and the decorations are free and picked
//!   at random for every picture, with a minimum luminance contrast
//!   between the marks and the ground.
//! * **Finding it.** The art sits in a thin frame line inside a plain mat.
//!   The reader looks for that hollow square (any size, anywhere in the
//!   image), maps it to the art's own coordinates and tries every style's
//!   reader; the Reed-Solomon code and the check say which one was right.
//!   Nothing else marks a picture as Vulti's.

mod find;
// Image code: index loops and the gallery's rounded constants (which fix its
// pictures) are kept as written.
#[allow(
    clippy::needless_range_loop,
    clippy::approx_constant,
    clippy::chunks_exact_to_as_chunks,
    clippy::too_many_arguments,
    clippy::type_complexity
)]
pub mod hidden;
mod raster;
mod rs;
mod styles;
#[cfg(test)]
mod tests;

use raster::Rgb;
use sha2::{Digest, Sha256};

pub use styles::STYLES;

/// Bytes of payload a picture holds.
pub const BODY: usize = 36;
const CHECK: usize = 4;
const MSG: usize = BODY + CHECK;
/// Reed-Solomon parity bytes.
pub const PARITY: usize = 40;
const WORD: usize = MSG + PARITY;
/// Bits drawn in every picture.
pub const BITS: usize = WORD * 8;

/// Canonical layout, in units of the picture's side: the frame line's
/// outer edge and thickness, and the data area.
const F0: f32 = 0.04;
const FT: f32 = 0.008;
const D0: f32 = 0.09;
const D1: f32 = 0.91;

/// The smallest luminance difference between a data mark and the ground.
pub const MIN_CONTRAST: f32 = 0.42;

fn check(body: &[u8; BODY]) -> [u8; CHECK] {
    let h = Sha256::new()
        .chain_update(b"vulti/emergency/picture/v1")
        .chain_update(body)
        .finalize();
    h[..CHECK].try_into().expect("4 bytes")
}

fn whitening() -> [u8; WORD] {
    let mut out = [0u8; WORD];
    for (i, chunk) in out.chunks_mut(32).enumerate() {
        let h = Sha256::new()
            .chain_update(b"vulti/emergency/picture/whiten")
            .chain_update([i as u8])
            .finalize();
        chunk.copy_from_slice(&h[..chunk.len()]);
    }
    out
}

/// The 80 bytes drawn for `body`.
fn codeword(body: &[u8; BODY]) -> [u8; WORD] {
    let mut msg = body.to_vec();
    msg.extend_from_slice(&check(body));
    let word = rs::encode(&msg, PARITY);
    let w = whitening();
    let mut out = [0u8; WORD];
    for i in 0..WORD {
        out[i] = word[i] ^ w[i];
    }
    out
}

fn to_bits(word: &[u8; WORD]) -> Vec<u8> {
    word.iter()
        .flat_map(|b| (0..8).rev().map(move |i| (b >> i) & 1))
        .collect()
}

/// A small deterministic generator for the picture's look (not for keys).
pub(crate) struct Rng(u64);

impl Rng {
    pub fn new(seed: u64) -> Self {
        Rng(seed ^ 0x9E37_79B9_7F4A_7C15)
    }
    pub fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }
    pub fn f(&mut self) -> f32 {
        (self.next() >> 40) as f32 / (1u64 << 24) as f32
    }
    pub fn range(&mut self, a: f32, b: f32) -> f32 {
        a + (b - a) * self.f()
    }
    pub fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
    pub fn chance(&mut self, p: f32) -> bool {
        self.f() < p
    }
}

pub(crate) fn luma(c: Rgb) -> f32 {
    (0.2126 * c[0] as f32 + 0.7152 * c[1] as f32 + 0.0722 * c[2] as f32) / 255.0
}

fn hsl(h: f32, s: f32, l: f32) -> Rgb {
    let c = (1.0 - (2.0 * l - 1.0).abs()) * s;
    let hp = (h.rem_euclid(360.0)) / 60.0;
    let x = c * (1.0 - (hp % 2.0 - 1.0).abs());
    let (r, g, b) = match hp as u32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    let m = l - c / 2.0;
    let q = |v: f32| ((v + m) * 255.0).round().clamp(0.0, 255.0) as u8;
    [q(r), q(g), q(b)]
}

/// A colour of hue `h` and saturation `s` whose luminance is as close to
/// `target` as that hue allows.
fn with_luma(h: f32, s: f32, target: f32) -> Rgb {
    let (mut lo, mut hi) = (0.0f32, 1.0f32);
    for _ in 0..24 {
        let mid = (lo + hi) / 2.0;
        if luma(hsl(h, s, mid)) < target {
            lo = mid;
        } else {
            hi = mid;
        }
    }
    hsl(h, s, (lo + hi) / 2.0)
}

/// A picture's colours: the ground, 1 to 3 colours for the data marks (all
/// on the same side of the ground, each at least [`MIN_CONTRAST`] away),
/// and a faint colour close to the ground for decoration.
pub(crate) struct Palette {
    pub ground: Rgb,
    pub marks: Vec<Rgb>,
    pub faint: Rgb,
}

impl Palette {
    pub fn random(rng: &mut Rng, dark: Option<bool>) -> Palette {
        let dark = dark.unwrap_or_else(|| rng.chance(0.5));
        let hue = rng.range(0.0, 360.0);
        let schemes: [[f32; 3]; 5] = [
            [0.0, 25.0, -25.0],
            [0.0, 180.0, 30.0],
            [0.0, 120.0, 240.0],
            [0.0, 0.0, 0.0],
            [0.0, 150.0, 210.0],
        ];
        let scheme = schemes[rng.below(schemes.len())];
        let gh = hue + if rng.chance(0.5) { 180.0 } else { 0.0 };
        let gs = rng.range(0.1, 0.55);
        let gl = if dark {
            rng.range(0.03, 0.15)
        } else {
            rng.range(0.82, 0.95)
        };
        let ground = with_luma(gh, gs, gl);
        let g = luma(ground);
        let n = 1 + rng.below(3);
        let mut marks = Vec::new();
        for offset in &scheme[..n] {
            let h = hue + offset + rng.range(-12.0, 12.0);
            let mut s = rng.range(0.35, 0.9);
            loop {
                let t = if dark {
                    rng.range(g + MIN_CONTRAST + 0.04, 0.96)
                } else {
                    rng.range(0.04, g - MIN_CONTRAST - 0.04)
                };
                let c = with_luma(h, s, t.clamp(0.02, 0.97));
                if (luma(c) - g).abs() >= MIN_CONTRAST && (luma(c) > g) == dark {
                    marks.push(c);
                    break;
                }
                s *= 0.8;
            }
        }
        let faint = with_luma(
            gh + rng.range(-30.0, 30.0),
            (gs + 0.1).min(1.0),
            if dark { g + 0.05 } else { g - 0.05 },
        );
        Palette {
            ground,
            marks,
            faint,
        }
    }

    pub fn mark(&self, rng: &mut Rng) -> Rgb {
        self.marks[rng.below(self.marks.len())]
    }
}

/// Draw `body` as a `size` x `size` RGBA picture in a style and palette
/// picked from `seed`.
pub fn render(body: &[u8; BODY], seed: u64, size: u32) -> Vec<u8> {
    let mut rng = Rng::new(seed);
    let style = rng.below(STYLES.len());
    render_word(&codeword(body), style, rng.next(), size)
}

fn render_word(word: &[u8; WORD], style: usize, seed: u64, size: u32) -> Vec<u8> {
    let mut rng = Rng::new(seed);
    let s = &STYLES[style % STYLES.len()];
    let pal = Palette::random(&mut rng, s.dark);
    let n = size.max(256) as usize;
    let mut c = raster::Canvas::new(n, n, pal.ground);
    texture(&mut c, &pal, &mut rng);
    let sz = n as f32;
    let frame = pal.mark(&mut rng);
    let (a, b, t) = (F0 * sz, (1.0 - F0) * sz, FT * sz);
    c.rect(a, a, b, a + t, 0.0, frame);
    c.rect(a, b - t, b, b, 0.0, frame);
    c.rect(a, a, a + t, b, 0.0, frame);
    c.rect(b - t, a, b, b, 0.0, frame);
    if rng.chance(0.6) {
        signature(&mut c, &pal, &mut rng);
    }
    (s.draw)(&mut c, &to_bits(word), &pal, &mut rng);
    c.px
}

/// The ground: a slow tilt of light and a fine grain, both too faint to
/// matter to the reader.
fn texture(c: &mut raster::Canvas, pal: &Palette, rng: &mut Rng) {
    let ang = rng.range(0.0, std::f32::consts::TAU);
    let (dx, dy) = (ang.cos(), ang.sin());
    let tilt = rng.range(0.0, 7.0);
    let grain = rng.range(0.0, 3.0);
    let mut noise = Rng::new(rng.next());
    let n = c.w as f32;
    for y in 0..c.h {
        for x in 0..c.w {
            let t = ((x as f32 / n - 0.5) * dx + (y as f32 / n - 0.5) * dy) * 2.0 * tilt;
            let g = (noise.f() - 0.5) * 2.0 * grain;
            let i = (y * c.w + x) * 4;
            for k in 0..3 {
                c.px[i + k] = (pal.ground[k] as f32 + t + g).round().clamp(0.0, 255.0) as u8;
            }
        }
    }
}

/// A small scribble in the bottom margin, like a painter's mark.
fn signature(c: &mut raster::Canvas, pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let left = rng.chance(0.3);
    let x0 = if left {
        rng.range(0.06, 0.1)
    } else {
        rng.range(0.82, 0.86)
    };
    let mut pts = Vec::new();
    let k = 5 + rng.below(4);
    for i in 0..k {
        pts.push(raster::p(
            (x0 + i as f32 * 0.012 + rng.range(-0.004, 0.004)) * s,
            rng.range(0.968, 0.986) * s,
        ));
    }
    c.polyline(&pts, 0.0025 * s, pal.mark(rng));
    if rng.chance(0.5) {
        c.disc(
            raster::p((x0 + k as f32 * 0.012 + 0.008) * s, 0.984 * s),
            0.002 * s,
            pal.mark(rng),
        );
    }
}

/// The body drawn in an RGBA image, if it holds one: found by its frame,
/// read by whichever style's reader gives a word that the code corrects
/// and the check accepts.
pub fn read(rgba: &[u8], width: usize, height: usize) -> Option<[u8; BODY]> {
    if width < 64 || height < 64 || rgba.len() < width * height * 4 {
        return None;
    }
    let gray = find::Gray::from_rgba(rgba, width, height);
    for sampler in find::frames(&gray) {
        for reader in styles::READERS {
            let syms = reader(&sampler);
            if let Some(body) = decode_symbols(&syms) {
                return Some(body);
            }
        }
    }
    None
}

/// Soft symbols from a reader: (bits, how many bits, confidence).
pub(crate) struct Sym {
    pub value: u8,
    pub bits: u8,
    pub conf: f32,
}

fn decode_symbols(syms: &[Sym]) -> Option<[u8; BODY]> {
    let mut bits = Vec::with_capacity(BITS);
    let mut conf = Vec::with_capacity(BITS);
    for s in syms {
        for i in (0..s.bits).rev() {
            bits.push((s.value >> i) & 1);
            conf.push(s.conf);
        }
        if bits.len() >= BITS {
            break;
        }
    }
    if bits.len() < BITS {
        return None;
    }
    let w = whitening();
    let mut word = [0u8; WORD];
    let mut bconf = [0f32; WORD];
    for i in 0..WORD {
        let mut b = 0u8;
        let mut c = f32::MAX;
        for j in 0..8 {
            b = (b << 1) | bits[i * 8 + j];
            c = c.min(conf[i * 8 + j]);
        }
        word[i] = b ^ w[i];
        bconf[i] = c;
    }
    let mut order: Vec<usize> = (0..WORD).collect();
    order.sort_by(|&a, &b| {
        bconf[a]
            .partial_cmp(&bconf[b])
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    let median = bconf[order[WORD / 2]];
    let weak: Vec<usize> = order
        .iter()
        .copied()
        .filter(|&i| bconf[i] < 0.4 * median)
        .take(PARITY)
        .collect();
    let tries: [Vec<usize>; 4] = [Vec::new(), weak, order[..12].to_vec(), order[..24].to_vec()];
    for erasures in tries.iter() {
        if let Some(fixed) = rs::decode(&word, PARITY, erasures) {
            let body: [u8; BODY] = fixed[..BODY].try_into().expect("36 bytes");
            if fixed[BODY..MSG] == check(&body) {
                return Some(body);
            }
        }
    }
    None
}
