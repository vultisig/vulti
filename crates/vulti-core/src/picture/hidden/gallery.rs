//! The gallery: generated pictures to hide a key in, for a user who has no
//! photo of their own, or whose photo is too dark or busy to survive a
//! print. Natural scenes, twelve of them, each in four variants (a time of
//! day, a season, a crop). Every picture has detail everywhere at the
//! scales the mark uses (no flat sky or water), mid tones (no deep shadows,
//! no blown highlights), and no text or logo. Picture `i` is always the same
//! picture, at any size, in any build and on any device. Nothing depends on
//! that to the bit: a picture with a key in it is kept and sent whole, and
//! the reader needs no other.

use super::image::Gray;
use crate::picture::Rng;
use std::ops::Range;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Style {
    Lake,
    Coast,
    Dunes,
    Meadow,
    Leaves,
    Pebbles,
    Lagoon,
    Blossom,
    Farmland,
    Canyon,
    Rows,
    Forest,
}

pub const STYLES: [Style; 12] = [
    Style::Lake,
    Style::Coast,
    Style::Dunes,
    Style::Meadow,
    Style::Leaves,
    Style::Pebbles,
    Style::Lagoon,
    Style::Blossom,
    Style::Farmland,
    Style::Canyon,
    Style::Rows,
    Style::Forest,
];

/// Variants of each scene.
pub const VARIANTS: usize = 4;

/// Pictures in the gallery: every scene in every variant, the scenes
/// interleaved so neighbours differ.
pub const GALLERY: usize = STYLES.len() * VARIANTS;

impl Style {
    pub fn name(self) -> &'static str {
        match self {
            Style::Lake => "Mountain lake",
            Style::Coast => "Coast",
            Style::Dunes => "Dunes",
            Style::Meadow => "Meadow",
            Style::Leaves => "Autumn leaves",
            Style::Pebbles => "Pebbles",
            Style::Lagoon => "Lagoon",
            Style::Blossom => "Blossom",
            Style::Farmland => "Farmland",
            Style::Canyon => "Canyon",
            Style::Rows => "Lavender",
            Style::Forest => "Forest",
        }
    }
}

/// The scene of gallery picture `index`.
pub fn style_of(index: usize) -> Style {
    STYLES[index % STYLES.len()]
}

/// The variant of gallery picture `index` (0..[`VARIANTS`]).
pub fn variant_of(index: usize) -> usize {
    (index / STYLES.len()) % VARIANTS
}

/// Gallery picture `index`'s label.
pub fn name_of(index: usize) -> &'static str {
    match (style_of(index), variant_of(index)) {
        (Style::Rows, 1) => "Tulips",
        (Style::Rows, 2) => "Vineyard",
        (Style::Rows, 3) => "Tea",
        (s, _) => s.name(),
    }
}

/// The longest side a gallery picture is drawn at.
pub const MAX_SIDE: usize = 8192;

/// The most pixels one is drawn at: 4096 x 4096, the largest the bindings
/// ask for. The scenes hold several times the picture while they draw it.
pub const MAX_PIXELS: usize = 1 << 24;

/// Gallery picture `index` (0..[`GALLERY`]; past it, the same scenes again
/// from other seeds) as `w x h` RGBA. Empty when a side is 0 or the size is
/// over [`MAX_SIDE`] or [`MAX_PIXELS`].
pub fn gallery(index: usize, w: usize, h: usize) -> Vec<u8> {
    render(
        style_of(index),
        variant_of(index),
        0x5eed_1000u64.wrapping_add(index as u64),
        w,
        h,
    )
}

type Rgbf = [f32; 3];

/// The functions the pictures are drawn with, worked out as f64 and rounded.
/// The system's f32 ones differ in the last place from one system to the
/// next, and on Apple's between a debug build and an optimised one, which
/// makes one call of a sine and a cosine; the f64 ones differ too, but too
/// little to show once rounded, save about once in 2^28 calls.
trait Steady {
    fn sine(self) -> f32;
    fn cosine(self) -> f32;
    fn power(self, y: f32) -> f32;
    fn exponential(self) -> f32;
    fn times(self, n: u32) -> f32;
}

impl Steady for f32 {
    fn sine(self) -> f32 {
        (self as f64).sin() as f32
    }
    fn cosine(self) -> f32 {
        (self as f64).cos() as f32
    }
    fn power(self, y: f32) -> f32 {
        (self as f64).powf(y as f64) as f32
    }
    fn exponential(self) -> f32 {
        (self as f64).exp() as f32
    }
    /// Itself `n` times over, multiplied: `powi` leaves the order, and so
    /// the last place, to the compiler.
    #[inline]
    fn times(self, mut n: u32) -> f32 {
        let (mut x, mut out) = (self, 1.0);
        while n > 0 {
            if n & 1 == 1 {
                out *= x;
            }
            x *= x;
            n >>= 1;
        }
        out
    }
}

fn hsl(h: f32, s: f32, l: f32) -> Rgbf {
    let c = (1.0 - (2.0 * l - 1.0).abs()) * s;
    let hp = h.rem_euclid(360.0) / 60.0;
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
    [r + m, g + m, b + m]
}

fn mix(a: Rgbf, b: Rgbf, t: f32) -> Rgbf {
    let t = t.clamp(0.0, 1.0);
    [
        a[0] + (b[0] - a[0]) * t,
        a[1] + (b[1] - a[1]) * t,
        a[2] + (b[2] - a[2]) * t,
    ]
}

fn shade(c: Rgbf, k: f32) -> Rgbf {
    [c[0] * k, c[1] * k, c[2] * k]
}

fn smooth(e0: f32, e1: f32, x: f32) -> f32 {
    let t = ((x - e0) / (e1 - e0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// A generator for grid cell `(a, b)`: the same cell gives the same values.
fn cell_rng(a: i64, b: i64, seed: u64) -> Rng {
    Rng::new(
        seed ^ (a as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15)
            ^ (b as u64).wrapping_mul(0xC2B2_AE3D_27D4_EB4F),
    )
}

/// One octave of [`Noise`]: smooth value noise with features `scale` pixels
/// apart, from random values on a grid.
struct Octave {
    grid: Vec<f32>,
    /// Values in a row of the grid.
    gw: usize,
    scale: f32,
    /// Each column's place in the grid: the value left of it, and how far on
    /// to the next.
    cols: Vec<(u32, f32)>,
    amp: f32,
    /// The octave's standard deviation, divided out.
    sd: f32,
}

impl Octave {
    /// The noise at each pixel of row `y`, as it comes from the grid.
    fn row(&self, y: usize, mut f: impl FnMut(usize, f32)) {
        let gy = y as f32 / self.scale;
        let (j, fy) = (gy as usize, ease(gy.fract()));
        let up = &self.grid[j * self.gw..(j + 1) * self.gw];
        let down = &self.grid[(j + 1) * self.gw..(j + 2) * self.gw];
        for (x, &(i, fx)) in self.cols.iter().enumerate() {
            let i = i as usize;
            let a = up[i] * (1.0 - fx) + up[i + 1] * fx;
            let b = down[i] * (1.0 - fx) + down[i + 1] * fx;
            f(x, a * (1.0 - fy) + b * fy);
        }
    }
}

fn ease(t: f32) -> f32 {
    t * t * (3.0 - 2.0 * t)
}

/// Fractal noise as [`Gray::fbm`]'s, made row by row on demand: a scene's
/// largest noise is 22 times the picture, and is only ever read a few rows
/// at a time. What it keeps is the octaves' grids.
struct Noise {
    w: usize,
    h: usize,
    octaves: Vec<Octave>,
    sd: f32,
}

impl Noise {
    fn new(w: usize, h: usize, scale: f32, octaves: u32, seed: u64) -> Self {
        let mut n = Noise {
            w,
            h,
            octaves: vec![],
            sd: 1.0,
        };
        let mut amp = 1.0;
        for o in 0..octaves {
            let mut rng = Rng::new(seed.wrapping_add(o as u64 * 7919));
            let scale = (scale / (1u64 << o) as f32).max(1.0);
            let gw = (w as f32 / scale) as usize + 3;
            let gh = (h as f32 / scale) as usize + 3;
            let mut octave = Octave {
                grid: (0..gw * gh).map(|_| rng.f() - 0.5).collect(),
                gw,
                scale,
                cols: (0..w)
                    .map(|x| {
                        let gx = x as f32 / scale;
                        (gx as u32, ease(gx.fract()))
                    })
                    .collect(),
                amp,
                sd: 1.0,
            };
            octave.sd = deviation(w, h, |y, row| octave.row(y, |x, v| row[x] = v));
            n.octaves.push(octave);
            amp *= 0.5;
        }
        n.sd = deviation(w, h, |y, row| n.row(y, row));
        n
    }

    /// Row `y`, into `out`.
    fn row(&self, y: usize, out: &mut [f32]) {
        out.fill(0.0);
        for o in &self.octaves {
            o.row(y, |x, v| out[x] += o.amp * (v / o.sd));
        }
        for v in out {
            *v /= self.sd;
        }
    }
}

/// The standard deviation of `w x h` values of mean 0, `row` giving a row of
/// them; at least a billionth. Summed as f64: an f32 stops growing after a
/// few million, and one octave of a 4096 x 4096 picture's largest noise came
/// out twice as strong. Each row is summed on its own and the rows in order, so that
/// it is the same on any number of threads.
fn deviation(w: usize, h: usize, row: impl Fn(usize, &mut [f32]) + Sync) -> f32 {
    let sums = |rows: &Range<usize>| -> Vec<f64> {
        let mut buf = vec![0f32; w];
        rows.clone()
            .map(|y| {
                row(y, &mut buf);
                buf.iter().fold(0.0, |s, v| s + (v * v) as f64)
            })
            .collect()
    };
    let per = if w * h < 1 << 16 { h } else { h.div_ceil(8) };
    let runs: Vec<_> = (0..h).step_by(per).map(|y| y..(y + per).min(h)).collect();
    let sum = super::par::map(&runs, sums)
        .iter()
        .flatten()
        .fold(0.0, |s, v| s + v);
    (sum / (w * h) as f64).sqrt().max(1e-9) as f32
}

/// A plane of [`Noise`].
fn fbm(w: usize, h: usize, scale: f32, octaves: u32, seed: u64) -> Gray {
    let n = Noise::new(w, h, scale, octaves, seed);
    let mut out = Gray::new(w, h, 0.0);
    super::par::rows(&mut out.px, w, |y, row| n.row(y, row));
    out
}

/// Noise whose features are `sx` pixels wide and `sy` tall: made `sx / sy`
/// times as tall as the picture, then squeezed.
fn stretched(w: usize, h: usize, sx: f32, sy: f32, octaves: u32, seed: u64) -> Gray {
    let gh = ((h as f32 * sx / sy).round() as usize).max(2);
    squeeze(&Noise::new(w.max(2), gh, sx, octaves, seed), w, h)
}

/// Rows of the picture [`squeeze`] makes at a time.
const BAND: usize = 32;

/// `n` as [`Gray::resize`] would make it `w x h`, holding only the rows of
/// it that a band of the picture needs.
fn squeeze(n: &Noise, w: usize, h: usize) -> Gray {
    let (fx, fy) = (n.w as f32 / w as f32, n.h as f32 / h as f32);
    let f = fx.max(fy);
    let taps = if f > 1.0 { kernel(0.5 * f) } else { vec![1.0] };
    let mut out = Gray::new(w, h, 0.0);
    // Whole bands on threads, then what is left.
    let whole = h / BAND * BAND;
    let (bands, rest) = out.px.split_at_mut(whole * w);
    super::par::rows(bands, BAND * w, |b, px| {
        squeeze_rows(n, &taps, (fx, fy), b * BAND, px, w)
    });
    squeeze_rows(n, &taps, (fx, fy), whole, rest, w);
    out
}

/// The weights of a blur of `sigma`, as [`Gray::blur`]'s.
fn kernel(sigma: f32) -> Vec<f32> {
    let r = (3.0 * sigma).ceil() as isize;
    let k: Vec<f32> = (-r..=r)
        .map(|i| (-(i * i) as f32 / (2.0 * sigma * sigma)).exponential())
        .collect();
    let sum: f32 = k.iter().sum();
    k.iter().map(|v| v / sum).collect()
}

/// `out`, the rows from `y0` on, `w` wide, of `n` squeezed by `(fx, fy)`
/// after a blur of `taps`.
fn squeeze_rows(
    n: &Noise,
    taps: &[f32],
    (fx, fy): (f32, f32),
    y0: usize,
    out: &mut [f32],
    w: usize,
) {
    let r = taps.len() / 2;
    // Where a pixel falls: the row or column before it, the one after, and
    // how far between.
    let place = |i: usize, f: f32, len: usize| {
        let at = ((i as f32 + 0.5) * f - 0.5).clamp(0.0, ((len - 1) as f32 - 1e-3).max(0.0));
        let a = (at as usize).min(len - 1);
        (a, (a + 1).min(len - 1), at - a as f32)
    };
    let cols: Vec<_> = (0..w).map(|x| place(x, fx, n.w)).collect();
    // The rows of `n` in reach of two rows next to each other, blurred along
    // themselves; row `q` in slot `q % slots`. `next` is the first not made.
    let slots = 2 * r + 2;
    let mut near = vec![0f32; slots * n.w];
    let mut next = 0;
    let mut raw = vec![0f32; n.w];
    let (mut above, mut below) = (vec![0f32; n.w], vec![0f32; n.w]);
    for (y, px) in out.chunks_exact_mut(w).enumerate() {
        let (a, b, fy) = place(y0 + y, fy, n.h);
        next = next.max(a.saturating_sub(r));
        while next <= (b + r).min(n.h - 1) {
            n.row(next, &mut raw);
            let s = next % slots * n.w;
            blur_row(&raw, taps, &mut near[s..s + n.w]);
            next += 1;
        }
        for (row, at) in [(&mut above, a), (&mut below, b)] {
            row.fill(0.0);
            for (j, kv) in taps.iter().enumerate() {
                let s = (at + j).saturating_sub(r).min(n.h - 1) % slots * n.w;
                for (o, v) in row.iter_mut().zip(&near[s..s + n.w]) {
                    *o += kv * v;
                }
            }
        }
        for (o, &(l, r, fx)) in px.iter_mut().zip(&cols) {
            let a = above[l] * (1.0 - fx) + above[r] * fx;
            let b = below[l] * (1.0 - fx) + below[r] * fx;
            *o = a * (1.0 - fy) + b * fy;
        }
    }
}

/// `row` blurred with `taps` into `out`, its ends extended; each pixel's
/// taps summed in their order.
fn blur_row(row: &[f32], taps: &[f32], out: &mut [f32]) {
    let (w, r) = (row.len(), taps.len() / 2);
    out.fill(0.0);
    for (j, kv) in taps.iter().enumerate() {
        // x + j - r is in the row for x in lo..hi.
        let lo = r.saturating_sub(j).min(w);
        let hi = (w + r).saturating_sub(j).clamp(lo, w);
        for o in &mut out[..lo] {
            *o += kv * row[0];
        }
        for o in &mut out[hi..] {
            *o += kv * row[w - 1];
        }
        if lo < hi {
            for (o, v) in out[lo..hi].iter_mut().zip(&row[lo + j - r..]) {
                *o += kv * v;
            }
        }
    }
}

/// Light on the height field `hf` (features `scale` px apart): 1 plus `k`
/// times the slope towards `(lx, ly)`, about the same at any size.
fn relief(hf: &Gray, k: f32, scale: f32, lx: f32, ly: f32) -> Gray {
    let (w, h) = (hf.w, hf.h);
    let mut out = Gray::new(w, h, 1.0);
    let k = k * scale / 2.0;
    for y in 0..h {
        let (yu, yd) = (y.saturating_sub(1), (y + 1).min(h - 1));
        for x in 0..w {
            let (xl, xr) = (x.saturating_sub(1), (x + 1).min(w - 1));
            let dx = hf.px[y * w + xr] - hf.px[y * w + xl];
            let dy = hf.px[yd * w + x] - hf.px[yu * w + x];
            out.px[y * w + x] = 1.0 + k * (dx * lx + dy * ly);
        }
    }
    out
}

/// A height line across the picture: `base - amp * n(x)` for each column.
fn ridge_line(w: usize, scale: f32, octaves: u32, seed: u64, base: f32, amp: f32) -> Vec<f32> {
    let n = fbm(w, 1, scale, octaves, seed);
    n.px.iter().map(|v| base - amp * v).collect()
}

struct Canvas {
    w: usize,
    h: usize,
    px: Vec<Rgbf>,
}

impl Canvas {
    fn new(w: usize, h: usize, c: Rgbf) -> Self {
        Canvas {
            w,
            h,
            px: vec![c; w * h],
        }
    }

    fn rgba(&self) -> Vec<u8> {
        // keep clear of black and white: room for the mark both ways
        let q = |v: f32| ((0.06 + 0.88 * v.clamp(0.0, 1.0)) * 255.0).round() as u8;
        self.px
            .iter()
            .flat_map(|c| [q(c[0]), q(c[1]), q(c[2]), 255])
            .collect()
    }

    fn at(&self, x: f32, y: f32) -> Rgbf {
        let xi = (x.max(0.0) as usize).min(self.w - 1);
        let yi = (y.max(0.0) as usize).min(self.h - 1);
        self.px[yi * self.w + xi]
    }

    /// Multiply in a fine texture (paper, canvas, foliage) of strength `k`.
    fn texture(&mut self, scale: f32, k: f32, seed: u64) {
        let t = fbm(self.w, self.h, scale, 3, seed);
        for (c, v) in self.px.iter_mut().zip(&t.px) {
            *c = shade(*c, 1.0 + k * v);
        }
    }

    fn disc(&mut self, cx: f32, cy: f32, r: f32, c: Rgbf, alpha: f32) {
        let (x0, x1) = (
            (cx - r).max(0.0) as usize,
            ((cx + r + 1.0).max(0.0) as usize).min(self.w),
        );
        let (y0, y1) = (
            (cy - r).max(0.0) as usize,
            ((cy + r + 1.0).max(0.0) as usize).min(self.h),
        );
        for y in y0..y1 {
            for x in x0..x1 {
                let d = ((x as f32 - cx).times(2) + (y as f32 - cy).times(2)).sqrt();
                let a = alpha * (1.0 - smooth(r - 1.0, r + 0.5, d));
                if a > 0.0 {
                    let i = y * self.w + x;
                    self.px[i] = mix(self.px[i], c, a);
                }
            }
        }
    }

    /// A shape in its own frame: centre `(cx, cy)`, half-length `a` along
    /// `ang`, half-width `b`. `f(u, v)` (each -1..1) gives the colour there
    /// and how far inside the edge it is, in units of `b` (0 at the edge).
    fn shape(
        &mut self,
        cx: f32,
        cy: f32,
        a: f32,
        b: f32,
        ang: f32,
        alpha: f32,
        mut f: impl FnMut(f32, f32) -> Option<(Rgbf, f32)>,
    ) {
        let (ca, sa) = (ang.cosine(), ang.sine());
        let r = a.max(b) + 1.0;
        let x0 = (cx - r).max(0.0) as usize;
        let x1 = ((cx + r + 1.0).max(0.0) as usize).min(self.w);
        let y0 = (cy - r).max(0.0) as usize;
        let y1 = ((cy + r + 1.0).max(0.0) as usize).min(self.h);
        for y in y0..y1 {
            for x in x0..x1 {
                let (dx, dy) = (x as f32 - cx, y as f32 - cy);
                let u = (dx * ca + dy * sa) / a;
                let v = (-dx * sa + dy * ca) / b;
                if u.abs() > 1.0 || v.abs() > 1.0 {
                    continue;
                }
                if let Some((col, inside)) = f(u, v) {
                    let cov = (inside * b).clamp(0.0, 1.0) * alpha;
                    if cov > 0.0 {
                        let i = y * self.w + x;
                        self.px[i] = mix(self.px[i], col, cov);
                    }
                }
            }
        }
    }

    /// A tapered stroke from `p0` (width `w0`) to `p1` (width `w1`);
    /// `f(t, across)` its colour, `t` 0..1 along it, `across` -1..1.
    #[allow(clippy::too_many_arguments)]
    fn stroke(
        &mut self,
        p0: (f32, f32),
        p1: (f32, f32),
        w0: f32,
        w1: f32,
        alpha: f32,
        f: impl Fn(f32, f32) -> Rgbf,
    ) {
        let r = w0.max(w1) / 2.0 + 1.5;
        let x0 = (p0.0.min(p1.0) - r).max(0.0) as usize;
        let x1 = ((p0.0.max(p1.0) + r + 1.0).max(0.0) as usize).min(self.w);
        let y0 = (p0.1.min(p1.1) - r).max(0.0) as usize;
        let y1 = ((p0.1.max(p1.1) + r + 1.0).max(0.0) as usize).min(self.h);
        let (ex, ey) = (p1.0 - p0.0, p1.1 - p0.1);
        let l2 = (ex * ex + ey * ey).max(1e-6);
        let l = l2.sqrt();
        for y in y0..y1 {
            for x in x0..x1 {
                let (px, py) = (x as f32 - p0.0, y as f32 - p0.1);
                let t = ((px * ex + py * ey) / l2).clamp(0.0, 1.0);
                let (qx, qy) = (px - t * ex, py - t * ey);
                let d = (qx * qx + qy * qy).sqrt();
                let hw = (w0 + (w1 - w0) * t) / 2.0;
                let cov = (hw - d + 0.5).clamp(0.0, 1.0) * alpha;
                if cov > 0.0 {
                    let side = (ex * py - ey * px) / l;
                    let i = y * self.w + x;
                    self.px[i] = mix(self.px[i], f(t, (side / hw.max(0.5)).clamp(-1.0, 1.0)), cov);
                }
            }
        }
    }

    /// A sky down to row `y1`: a gradient from `top` to `low`, with clouds
    /// of `cloud` covering about `amount` of it, lit on top.
    #[allow(clippy::too_many_arguments)]
    fn sky(
        &mut self,
        y1: usize,
        top: Rgbf,
        low: Rgbf,
        cloud: Rgbf,
        amount: f32,
        s: f32,
        seed: u64,
    ) {
        let (w, y1) = (self.w, y1.min(self.h).max(1));
        let f = fbm(w, y1, 260.0 * s, 5, seed);
        let g = fbm(w, y1, 40.0 * s, 3, seed ^ 0x55);
        let stretch = stretched(w, y1, 160.0 * s, 30.0 * s, 3, seed ^ 0x66);
        for y in 0..y1 {
            let t = y as f32 / y1 as f32;
            let base = mix(top, low, t.power(1.3));
            for x in 0..w {
                let i = y * w + x;
                let v = f.px[i] + 0.5 * stretch.px[i] + 0.12 * g.px[i];
                let lo = 1.3 - 2.4 * amount;
                let k = smooth(lo, lo + 1.3, v);
                let lit = shade(cloud, 0.86 + 0.14 * smooth(-1.2, 1.2, g.px[i] - 0.5 * t));
                self.px[i] = shade(mix(base, lit, 0.85 * k), 1.0 + 0.025 * g.px[i]);
            }
        }
    }
}

/// Variant `variant` (taken modulo [`VARIANTS`]) of a scene, drawn from
/// `seed`, sized as [`gallery`] says.
pub fn render(style: Style, variant: usize, seed: u64, w: usize, h: usize) -> Vec<u8> {
    if w == 0 || h == 0 || w > MAX_SIDE || h > MAX_SIDE || w * h > MAX_PIXELS {
        return vec![];
    }
    let s = w.max(h) as f32 / 2048.0;
    let mut c = scene(&mut Rng::new(seed), style, variant % VARIANTS, seed, w, h);
    // film grain and a little canvas everywhere: detail at the mark's scale
    c.texture(2.5 * s, 0.035, seed ^ 0xA1);
    c.texture(12.0 * s, 0.03, seed ^ 0xA2);
    c.rgba()
}

fn scene(rng: &mut Rng, style: Style, v: usize, seed: u64, w: usize, h: usize) -> Canvas {
    let s = w.max(h) as f32 / 2048.0;
    match style {
        Style::Lake => lake(rng, w, h, s, seed, v),
        Style::Coast => coast(rng, w, h, s, seed, v),
        Style::Dunes => dunes(rng, w, h, s, seed, v),
        Style::Meadow => meadow(rng, w, h, s, seed, v),
        Style::Leaves => leaves(rng, w, h, s, seed, v),
        Style::Pebbles => pebbles(rng, w, h, s, seed, v),
        Style::Lagoon => lagoon(rng, w, h, s, seed, v),
        Style::Blossom => blossom(rng, w, h, s, seed, v),
        Style::Farmland => farmland(rng, w, h, s, seed, v),
        Style::Canyon => canyon(rng, w, h, s, seed, v),
        Style::Rows => rows(rng, w, h, s, seed, v),
        Style::Forest => forest(rng, w, h, s, seed, v),
    }
}

/// The share of the picture's area relative to a square: object counts that
/// depend only on the shape, so a picture is the same at any size.
fn area(w: usize, h: usize) -> f32 {
    let l = w.max(h) as f32;
    (w as f32 / l) * (h as f32 / l)
}

/// Sky colours (top, near the horizon, clouds) for a time of day: 0 day,
/// 1 dawn, 2 dusk, 3 hazy noon.
fn daylight(rng: &mut Rng, t: usize) -> (Rgbf, Rgbf, Rgbf) {
    match t {
        1 => (
            hsl(rng.range(210.0, 235.0), 0.35, 0.58),
            hsl(rng.range(20.0, 35.0), 0.75, 0.78),
            hsl(rng.range(10.0, 30.0), 0.6, 0.84),
        ),
        2 => (
            hsl(rng.range(255.0, 280.0), 0.32, 0.42),
            hsl(rng.range(25.0, 40.0), 0.7, 0.66),
            hsl(rng.range(330.0, 350.0), 0.4, 0.7),
        ),
        3 => (
            hsl(rng.range(195.0, 210.0), 0.35, 0.68),
            hsl(rng.range(40.0, 50.0), 0.35, 0.84),
            [0.95, 0.94, 0.9],
        ),
        _ => (
            hsl(rng.range(205.0, 220.0), 0.55, 0.52),
            hsl(rng.range(195.0, 205.0), 0.45, 0.8),
            [0.96, 0.96, 0.97],
        ),
    }
}

/// Peaks with snow over a forested shore, mirrored in a rippled lake.
/// Variants: day, dawn, dusk, autumn.
fn lake(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (top, low, cloud) = daylight(rng, [0, 1, 2, 0][var]);
    let hz = hf * rng.range(0.55, 0.62);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize,
        top,
        low,
        cloud,
        rng.range(0.3, 0.5),
        s,
        seed ^ 1,
    );
    // the range: sharp peaks, rock lit from one side, snow on the heights
    let peaks = fbm(w, 1, 380.0 * s, 6, seed ^ 2);
    let top_y: Vec<f32> = peaks
        .px
        .iter()
        .map(|v| hz - hf * (0.17 + 0.1 * (1.6 - v.abs()).max(0.0) + 0.05 * v))
        .collect();
    let rock_h = fbm(w, h, 140.0 * s, 5, seed ^ 3);
    let sun = if rng.chance(0.5) { 1.0 } else { -1.0 };
    let lit = relief(&rock_h, 1.0, 140.0 * s, sun * 0.8, -0.6);
    let rock = hsl(rng.range(20.0, 40.0), 0.12, 0.5);
    let rock_dark = hsl(rng.range(210.0, 240.0), 0.15, 0.36);
    let snow = [0.93, 0.94, 0.97];
    let snowline = rng.range(0.25, 0.5);
    for x in 0..w {
        let t0 = top_y[x].max(0.0) as usize;
        for y in t0..(hz as usize).min(h) {
            let i = y * w + x;
            let d = (y as f32 - top_y[x]) / (hz - top_y[x]).max(1.0);
            let l = lit.px[i].clamp(0.65, 1.35);
            let mut col = shade(mix(rock, rock_dark, 0.3 + 0.5 * d), l);
            let s_amt = smooth(0.05, -0.05, d - snowline * (1.0 + 0.4 * rock_h.px[i]));
            if var != 3 {
                let sn = mix(shade(snow, 0.78), snow, smooth(0.8, 1.2, l));
                col = mix(col, sn, s_amt * smooth(0.55, 0.9, l + 0.2));
            }
            c.px[i] = mix(col, low, 0.3 * (1.0 - d) + 0.1);
        }
    }
    drop((rock_h, lit));
    // the forested shore: a band of trees, the nearer ones lower and darker
    let shore = ridge_line(w, 300.0 * s, 4, seed ^ 4, hz - hf * 0.05, hf * 0.02);
    let foliage = fbm(w, h, 9.0 * s, 3, seed ^ 5);
    let green = if var == 3 {
        hsl(rng.range(25.0, 40.0), 0.55, 0.42)
    } else {
        hsl(rng.range(110.0, 140.0), 0.35, 0.3)
    };
    for x in 0..w {
        for y in (shore[x].max(0.0) as usize)..(hz as usize).min(h) {
            let i = y * w + x;
            c.px[i] = shade(mix(green, low, 0.25), 1.0 + 0.18 * foliage.px[i]);
        }
    }
    drop(foliage);
    let n = (700.0 * area(w, h) * 1.4) as usize;
    let mut trees: Vec<(f32, f32, f32, Rgbf)> = (0..n)
        .map(|_| {
            let x = rng.range(-0.02, 1.02) * wf;
            let xi = (x.max(0.0) as usize).min(w - 1);
            let y = shore[xi] + rng.f() * (hz - shore[xi]) + 4.0 * s;
            let ht = rng.range(28.0, 70.0) * s * (0.7 + 0.6 * rng.f());
            let col = if var == 3 && rng.chance(0.65) {
                hsl(
                    rng.range(15.0, 50.0),
                    rng.range(0.55, 0.8),
                    rng.range(0.38, 0.55),
                )
            } else {
                hsl(
                    rng.range(100.0, 150.0),
                    rng.range(0.25, 0.45),
                    rng.range(0.2, 0.34),
                )
            };
            (x, y, ht, col)
        })
        .collect();
    trees.sort_by(|a, b| a.1.total_cmp(&b.1));
    for (x, y, ht, col) in trees {
        if var == 3 && col[0] > col[1] {
            c.disc(x, y - ht * 0.45, ht * 0.4, col, 0.95);
            c.disc(
                x - ht * 0.12,
                y - ht * 0.55,
                ht * 0.22,
                shade(col, 1.15),
                0.8,
            );
        } else {
            for k in 0..4 {
                let f = k as f32 / 4.0;
                let wy = y - ht * f * 0.85;
                let half = ht * 0.3 * (1.0 - f);
                let tip = wy - ht * 0.3;
                c.polygon(
                    &[(x, tip), (x - half, wy), (x + half, wy)],
                    shade(col, 1.0 + 0.1 * k as f32),
                    1.0,
                    (sun, 0.0),
                );
            }
        }
    }
    // the lake: the scene above, mirrored, broken by ripples
    let ripple = fbm(w, h, 50.0 * s, 4, seed ^ 6);
    let fine = stretched(w, h, 60.0 * s, 4.0 * s, 2, seed ^ 7);
    let water = hsl(rng.range(195.0, 215.0), 0.4, 0.38);
    let hzi = (hz as usize).min(h);
    for y in hzi..h {
        let d = (y as f32 - hz) / (hf - hz).max(1.0);
        for x in 0..w {
            let i = y * w + x;
            let wob = ripple.px[i] * (3.0 + 18.0 * d) * s + 6.0 * s * fine.px[i] * d;
            let ry = (2.0 * hz - y as f32 - 4.0 * s - wob * 0.6).max(0.0);
            let refl = c.at(x as f32 + wob, ry);
            let col = mix(shade(refl, 0.85), water, 0.25 + 0.4 * d);
            c.px[i] = shade(col, 1.0 + 0.09 * fine.px[i] * (0.3 + d));
        }
    }
    c
}

/// Cliffs over a sandy cove, waves rolling in under a sky. Variants: day,
/// sunset, stormy, tropical.
fn coast(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (mut top, mut low, mut cloud) = daylight(rng, [0, 2, 0, 3][var]);
    if var == 2 {
        top = hsl(210.0, 0.12, 0.5);
        low = hsl(200.0, 0.1, 0.72);
        cloud = hsl(220.0, 0.08, 0.62);
    }
    let hz = hf * rng.range(0.3, 0.38);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize,
        top,
        low,
        cloud,
        if var == 2 { 0.75 } else { 0.4 },
        s,
        seed ^ 1,
    );
    let (deep, shallow) = match var {
        1 => (hsl(230.0, 0.35, 0.34), hsl(20.0, 0.45, 0.55)),
        2 => (hsl(200.0, 0.25, 0.3), hsl(180.0, 0.2, 0.5)),
        3 => (hsl(205.0, 0.7, 0.4), hsl(175.0, 0.65, 0.58)),
        _ => (hsl(210.0, 0.5, 0.36), hsl(185.0, 0.45, 0.55)),
    };
    let sand = hsl(rng.range(35.0, 45.0), 0.45, 0.72);
    let shore = ridge_line(
        w,
        600.0 * s,
        4,
        seed ^ 2,
        hf * rng.range(0.64, 0.72),
        hf * 0.05,
    );
    let warp = fbm(w, h, 90.0 * s, 4, seed ^ 3);
    let chop = fbm(w, h, 7.0 * s, 2, seed ^ 4);
    let lace = fbm(w, h, 14.0 * s, 3, seed ^ 5);
    let grains = fbm(w, h, 20.0 * s, 3, seed ^ 6);
    for y in (hz as usize).min(h)..h {
        for x in 0..w {
            let i = y * w + x;
            let sy = shore[x];
            let yf = y as f32;
            if yf < sy {
                let d = ((yf - hz) / (sy - hz).max(1.0)).clamp(0.0, 1.0);
                let phase = 2.2 / (d + 0.06) + 0.9 * warp.px[i];
                let wave = (phase * std::f32::consts::TAU).sine();
                let mut col = mix(deep, shallow, d.power(1.6));
                col = shade(col, 1.0 + 0.1 * wave * (0.3 + d) + 0.06 * chop.px[i]);
                // foam on the crests near the shore, lace where they break
                let crest = smooth(0.75, 0.98, wave) * smooth(0.45, 0.9, d);
                let foam = crest.max(smooth(0.93, 1.0, d) * smooth(-0.3, 0.6, lace.px[i]));
                col = mix(col, [0.94, 0.95, 0.95], 0.85 * foam);
                // glitter far out
                col = shade(col, 1.0 + 0.12 * smooth(1.5, 2.6, chop.px[i]) * (1.0 - d));
                c.px[i] = mix(col, low, 0.35 * (1.0 - d).times(3));
            } else {
                let d = (yf - sy) / (hf - sy).max(1.0);
                let wet = smooth(0.12, 0.0, d);
                let ripple = ((x as f32 * 0.3 + yf) / (9.0 * s) + 2.0 * warp.px[i]).sine();
                let col = shade(sand, 1.0 + 0.06 * ripple + 0.08 * grains.px[i]);
                c.px[i] = mix(col, shade(sand, 0.72), 0.6 * wet);
            }
        }
    }
    drop((warp, chop, lace));
    // a cliff on one side: layered rock with grass on top
    let left = rng.chance(0.5);
    let edge = fbm(1, h, 140.0 * s, 4, seed ^ 8);
    let lip = fbm(w, 1, 60.0 * s, 3, seed ^ 11);
    let lit = relief(
        &fbm(w, h, 90.0 * s, 4, seed ^ 9),
        0.9,
        90.0 * s,
        if left { 0.7 } else { -0.7 },
        -0.6,
    );
    let strata = stretched(w, h, 400.0 * s, 18.0 * s, 3, seed ^ 10);
    let rock = hsl(rng.range(15.0, 35.0), 0.25, 0.5);
    let grass = hsl(rng.range(85.0, 110.0), 0.4, 0.42);
    let cliff_top = hz - hf * rng.range(0.04, 0.12);
    let reach = wf * rng.range(0.22, 0.34);
    for y in (cliff_top.max(0.0) as usize)..h {
        let t = ((y as f32 - cliff_top) / (hf - cliff_top)).max(0.0);
        let ex = reach * (0.75 + 0.35 * t.sqrt() + 0.12 * edge.px[y]);
        for x in 0..w {
            let dx = if left {
                ex - x as f32
            } else {
                x as f32 - (wf - ex)
            };
            if dx <= 0.0 {
                continue;
            }
            let i = y * w + x;
            let mut col = shade(
                rock,
                lit.px[i].clamp(0.7, 1.3) * (1.0 + 0.12 * strata.px[i]),
            );
            col = mix(col, shade(rock, 0.6), smooth(12.0 * s, 0.0, dx) * 0.6);
            let g = smooth(
                30.0 * s,
                8.0 * s,
                y as f32 - cliff_top - 10.0 * s * lip.px[x],
            );
            col = mix(col, shade(grass, 1.0 + 0.2 * grains.px[i]), g);
            c.px[i] = mix(col, low, 0.15 * (1.0 - t));
        }
    }
    c
}

/// Sand dunes with sharp crests, a lit side and a shadow side, wind
/// ripples on them. Variants: golden, red, dusk, pale.
fn dunes(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (top, low, cloud) = daylight(rng, [3, 0, 2, 0][var]);
    let hz = hf * rng.range(0.2, 0.3);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize,
        top,
        low,
        cloud,
        rng.range(0.15, 0.3),
        s,
        seed ^ 1,
    );
    let (sand, shadow) = match var {
        1 => (hsl(18.0, 0.6, 0.55), hsl(350.0, 0.35, 0.34)),
        2 => (hsl(30.0, 0.55, 0.62), hsl(260.0, 0.25, 0.36)),
        3 => (hsl(40.0, 0.25, 0.8), hsl(215.0, 0.18, 0.58)),
        _ => (hsl(36.0, 0.6, 0.62), hsl(20.0, 0.4, 0.38)),
    };
    // ridges across the view, closer together towards the horizon: a long
    // lit slope up to a sharp crest, then the steep side in shadow
    let warp = fbm(w, h, 420.0 * s, 4, seed ^ 2);
    let wob = fbm(w, h, 70.0 * s, 3, seed ^ 3);
    let grain = fbm(w, h, 5.0 * s, 2, seed ^ 4);
    let tilt = rng.range(-0.35, 0.35);
    let flip = rng.chance(0.5);
    let ang: f32 = rng.range(-0.6, 0.6);
    let (ca, sa) = (ang.cosine(), ang.sine());
    for y in (hz as usize).min(h)..h {
        let d = (y as f32 - hz) / (hf - hz);
        // ridge spacing grows towards the viewer
        let depth = 1.0 / (d + 0.08);
        let period = (7.0 + 13.0 * d) * s;
        for x in 0..w {
            let i = y * w + x;
            let u = (x as f32 / wf - 0.5) * depth;
            let ph = depth * 1.1 + 6.0 * d + tilt * u + 0.3 * warp.px[i] + 0.04 * wob.px[i];
            let mut t = ph - ph.floor();
            if flip {
                t = 1.0 - t;
            }
            // 0..0.8 the windward slope, lit more towards the crest; the
            // slip face after it
            let l = if t < 0.82 {
                0.4 + 0.6 * smooth(0.0, 0.82, t).power(1.5)
            } else {
                0.2 + 0.25 * smooth(1.0, 0.82, t).times(2)
            };
            let mut col = mix(shadow, sand, l);
            let rp = (x as f32 * sa + y as f32 * ca) / period + 0.35 * wob.px[i] + 0.4 * warp.px[i];
            let rip = (rp * std::f32::consts::TAU).sine();
            col = shade(col, 1.0 + (0.04 + 0.06 * l) * rip + 0.04 * grain.px[i]);
            c.px[i] = mix(col, low, 0.45 * (1.0 - d).times(4));
        }
    }
    drop((warp, wob, grain));
    // a few dry shrubs dotted about
    let n = (60.0 * area(w, h)) as usize;
    for _ in 0..n {
        let x = rng.f() * wf;
        let d = rng.f();
        let y = hz + d * (hf - hz);
        let r = (3.0 + 14.0 * d) * s;
        let col = hsl(rng.range(60.0, 90.0), 0.25, 0.32);
        for k in 0..6 {
            let a = k as f32 * 0.9 + rng.f();
            c.disc(
                x + a.cosine() * r * 0.6,
                y - r * 0.4 + a.sine() * r * 0.3,
                r * 0.5,
                shade(col, 0.9 + 0.08 * k as f32),
                0.9,
            );
        }
    }
    c
}

/// A wildflower meadow under rolling hills, grass blades in front.
/// Variants: poppies, bluebells, golden grass, alpine flowers.
fn meadow(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (top, low, cloud) = daylight(rng, [0, 0, 3, 0][var]);
    let hz = hf * rng.range(0.3, 0.38);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize,
        top,
        low,
        cloud,
        rng.range(0.35, 0.55),
        s,
        seed ^ 1,
    );
    let grass = match var {
        2 => hsl(rng.range(42.0, 52.0), 0.5, 0.55),
        3 => hsl(rng.range(95.0, 110.0), 0.4, 0.45),
        _ => hsl(rng.range(85.0, 105.0), 0.45, 0.42),
    };
    let flowers: Vec<Rgbf> = match var {
        0 => vec![
            hsl(5.0, 0.8, 0.5),
            hsl(10.0, 0.75, 0.55),
            [0.95, 0.94, 0.9],
            hsl(50.0, 0.8, 0.6),
        ],
        1 => vec![
            hsl(240.0, 0.5, 0.6),
            hsl(270.0, 0.45, 0.62),
            [0.94, 0.94, 0.96],
            hsl(215.0, 0.55, 0.62),
        ],
        2 => vec![
            hsl(45.0, 0.8, 0.62),
            hsl(25.0, 0.7, 0.55),
            [0.95, 0.93, 0.88],
        ],
        _ => vec![
            hsl(55.0, 0.8, 0.6),
            hsl(300.0, 0.45, 0.65),
            hsl(210.0, 0.6, 0.62),
            [0.96, 0.96, 0.95],
        ],
    };
    // hills: two layers, trees dotted on them
    for (k, (base, amp)) in [(hz + hf * 0.03, hf * 0.05), (hz + hf * 0.09, hf * 0.06)]
        .into_iter()
        .enumerate()
    {
        let line = ridge_line(w, 500.0 * s, 4, seed ^ (10 + k as u64), base, amp);
        let tex = fbm(w, h, (10.0 + 8.0 * k as f32) * s, 3, seed ^ (20 + k as u64));
        let col = mix(
            shade(grass, 0.9 + 0.1 * k as f32),
            low,
            0.45 - 0.2 * k as f32,
        );
        for x in 0..w {
            for y in (line[x].max(0.0) as usize)..h {
                c.px[y * w + x] = shade(col, 1.0 + 0.1 * tex.px[y * w + x]);
            }
        }
        for _ in 0..(40.0 * area(w, h)) as usize {
            let x = rng.f() * wf;
            let y = line[(x as usize).min(w - 1)] + rng.range(0.0, 20.0) * s;
            let r = rng.range(6.0, 16.0) * s * (1.0 + k as f32);
            let tc = mix(
                hsl(rng.range(100.0, 140.0), 0.35, 0.28),
                low,
                0.35 - 0.15 * k as f32,
            );
            c.disc(x, y - r, r, tc, 0.95);
            c.disc(x - r * 0.3, y - r * 1.3, r * 0.6, shade(tc, 1.15), 0.9);
        }
    }
    // the field, nearer is lighter, then blades and flowers by depth
    let ground = fbm(w, h, 30.0 * s, 4, seed ^ 30);
    let near = hz + hf * 0.12;
    for y in ((near - 40.0 * s).max(0.0) as usize).min(h)..h {
        let k = smooth(near - 40.0 * s, near + 40.0 * s, y as f32);
        for x in 0..w {
            let i = y * w + x;
            c.px[i] = mix(c.px[i], shade(grass, 0.85 + 0.15 * ground.px[i]), k);
        }
    }
    drop(ground);
    let n = (11000.0 * area(w, h)) as usize;
    let m = (1300.0 * area(w, h)) as usize;
    let mut items: Vec<(f32, f32, bool, f32)> = (0..n + m)
        .map(|k| {
            let d = rng.f().sqrt();
            (
                rng.f() * wf,
                near - 10.0 * s + d * (hf - near + 20.0 * s),
                k >= n,
                rng.f(),
            )
        })
        .collect();
    items.sort_by(|a, b| a.1.total_cmp(&b.1));
    for (x, y, flower, r) in items {
        let d = ((y - near) / (hf - near)).clamp(0.0, 1.0);
        if flower {
            let col = flowers[(r * flowers.len() as f32) as usize % flowers.len()];
            let rad = (4.0 + 20.0 * d) * s * (0.7 + 0.6 * r);
            c.stroke((x, y + rad * 2.0), (x, y), 1.2 * s, 0.8 * s, 1.0, |_, _| {
                shade(grass, 0.7)
            });
            for p in 0..5 {
                let a = p as f32 * 1.2566 + r * 3.0;
                c.disc(
                    x + a.cosine() * rad * 0.55,
                    y + a.sine() * rad * 0.45,
                    rad * 0.55,
                    shade(col, 0.92 + 0.04 * p as f32),
                    0.95,
                );
            }
            c.disc(x, y, rad * 0.3, hsl(45.0, 0.7, 0.4), 1.0);
        } else {
            let len = (10.0 + 80.0 * d) * s * (0.6 + 0.8 * r);
            let lean = (r - 0.5) * 0.8;
            let col = shade(grass, 0.7 + 0.5 * r);
            c.stroke(
                (x, y),
                (x + lean * len, y - len),
                (1.0 + 3.0 * d) * s,
                0.4 * s,
                0.95,
                |t, a| shade(col, 0.85 + 0.25 * t + 0.08 * a),
            );
        }
    }
    c
}

/// Fallen leaves on the forest floor, seen from above. Variants: maple
/// reds, golden birch, mixed with green, wet oak browns.
fn leaves(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let soil = match var {
        3 => hsl(25.0, 0.3, 0.36),
        1 => hsl(rng.range(28.0, 36.0), 0.35, 0.42),
        _ => hsl(rng.range(25.0, 35.0), 0.3, 0.42),
    };
    let mut c = Canvas::new(w, h, soil);
    let g = fbm(w, h, 40.0 * s, 5, seed ^ 1);
    for i in 0..w * h {
        c.px[i] = shade(soil, 1.0 + 0.15 * g.px[i]);
    }
    drop(g);
    let pal: Vec<Rgbf> = match var {
        0 => vec![
            hsl(5.0, 0.7, 0.45),
            hsl(15.0, 0.75, 0.5),
            hsl(28.0, 0.8, 0.52),
            hsl(40.0, 0.75, 0.55),
            hsl(355.0, 0.55, 0.38),
        ],
        1 => vec![
            hsl(42.0, 0.65, 0.5),
            hsl(48.0, 0.6, 0.54),
            hsl(35.0, 0.6, 0.46),
            hsl(52.0, 0.5, 0.58),
            hsl(30.0, 0.5, 0.42),
        ],
        2 => vec![
            hsl(95.0, 0.45, 0.45),
            hsl(70.0, 0.55, 0.5),
            hsl(40.0, 0.75, 0.55),
            hsl(20.0, 0.7, 0.48),
            hsl(110.0, 0.35, 0.38),
        ],
        _ => vec![
            hsl(25.0, 0.5, 0.38),
            hsl(32.0, 0.55, 0.45),
            hsl(20.0, 0.45, 0.32),
            hsl(40.0, 0.5, 0.5),
        ],
    };
    // twigs
    for _ in 0..(120.0 * area(w, h)) as usize {
        let (x, y) = (rng.f() * wf, rng.f() * hf);
        let a = rng.range(0.0, 6.283);
        let l = rng.range(40.0, 160.0) * s;
        let col = hsl(25.0, 0.3, rng.range(0.22, 0.4));
        c.stroke(
            (x, y),
            (x + a.cosine() * l, y + a.sine() * l),
            5.0 * s,
            2.5 * s,
            1.0,
            |_, a| shade(col, 1.0 + 0.2 * a),
        );
    }
    let n = (1200.0 * area(w, h)) as usize;
    for _ in 0..n {
        let (x, y) = (rng.f() * wf, rng.f() * hf);
        let len = rng.range(28.0, 70.0) * s;
        let wid = len * rng.range(0.35, 0.6);
        let ang = rng.range(0.0, 6.283);
        let col = shade(pal[rng.below(pal.len())], rng.range(0.92, 1.06));
        let lobed = rng.chance(if var == 0 { 0.6 } else { 0.25 });
        let curl = rng.range(-0.25, 0.25);
        let leaf = move |u: f32, v: f32| -> Option<(Rgbf, f32)> {
            let v = v - curl * (1.0 - u * u);
            let mut half = (1.0 - u * u).max(0.0).power(0.8);
            if lobed {
                half *= 0.8 + 0.2 * (u * 9.0).cosine().abs();
            }
            let inside = half - v.abs();
            if inside <= 0.0 {
                return None;
            }
            let vein = (1.0 - smooth(0.0, 0.05, v.abs())) * 0.12
                + (1.0 - smooth(0.0, 0.08, ((u * 6.0 + v.abs() * 4.0).fract() - 0.5).abs())) * 0.04;
            Some((shade(col, 1.0 - vein + 0.12 * v), inside))
        };
        // its shadow, then the leaf
        c.shape(x + 5.0 * s, y + 6.0 * s, len, wid, ang, 0.2, |u, v| {
            leaf(u, v).map(|(_, i)| (shade(soil, 0.6), i))
        });
        c.shape(x, y, len, wid, ang, 1.0, leaf);
        // a stalk
        let (ca, sa) = (ang.cosine(), ang.sine());
        c.stroke(
            (x - ca * len, y - sa * len),
            (x - ca * len * 1.35, y - sa * len * 1.35),
            2.5 * s,
            1.5 * s,
            1.0,
            |_, _| shade(col, 0.7),
        );
    }
    if var == 3 {
        // wet: a sheen
        let sheen = fbm(w, h, 120.0 * s, 3, seed ^ 2);
        for i in 0..w * h {
            c.px[i] = shade(c.px[i], 1.0 + 0.1 * smooth(0.5, 1.8, sheen.px[i]));
        }
    }
    c
}

/// River stones, packed, lit from above. Variants: granite greys, warm
/// browns, wet slate, coloured jasper.
fn pebbles(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let gap = hsl(rng.range(30.0, 45.0), 0.25, 0.4);
    let mut c = Canvas::new(w, h, gap);
    let sand = fbm(w, h, 6.0 * s, 3, seed ^ 1);
    for i in 0..w * h {
        c.px[i] = shade(gap, 1.0 + 0.2 * sand.px[i]);
    }
    drop(sand);
    let speck = fbm(w, h, 3.0 * s, 2, seed ^ 2);
    let cloud = fbm(w, h, 25.0 * s, 3, seed ^ 3);
    let pal: Vec<Rgbf> = match var {
        0 => vec![
            hsl(30.0, 0.05, 0.6),
            hsl(210.0, 0.06, 0.5),
            hsl(20.0, 0.1, 0.68),
            hsl(0.0, 0.0, 0.42),
        ],
        1 => vec![
            hsl(25.0, 0.3, 0.55),
            hsl(35.0, 0.35, 0.65),
            hsl(15.0, 0.3, 0.45),
            hsl(40.0, 0.2, 0.72),
        ],
        2 => vec![
            hsl(200.0, 0.15, 0.4),
            hsl(160.0, 0.12, 0.42),
            hsl(220.0, 0.12, 0.5),
            hsl(30.0, 0.15, 0.5),
        ],
        _ => vec![
            hsl(5.0, 0.45, 0.48),
            hsl(30.0, 0.5, 0.58),
            hsl(150.0, 0.25, 0.45),
            hsl(260.0, 0.15, 0.5),
            hsl(45.0, 0.4, 0.68),
        ],
    };
    let wet = var == 2;
    let cell = rng.range(70.0, 110.0) * s;
    let gw = (wf / cell) as i64 + 2;
    let gh = (hf / cell) as i64 + 2;
    for gy in -1..gh {
        for gx in -1..gw {
            let mut r = cell_rng(gx, gy, seed);
            let x = (gx as f32 + r.range(0.2, 0.8)) * cell;
            let y = (gy as f32 + r.range(0.2, 0.8)) * cell;
            let a = cell * r.range(0.5, 0.72);
            let b = a * r.range(0.6, 0.95);
            let ang = r.range(0.0, 3.14);
            let col = shade(pal[r.below(pal.len())], r.range(0.88, 1.1));
            let speck_col = if r.chance(0.5) {
                shade(col, 0.6)
            } else {
                shade(col, 1.3)
            };
            let (ca, sa) = (ang.cosine(), ang.sine());
            c.shape(x + 6.0 * s, y + 8.0 * s, a, b, ang, 0.45, |u, v| {
                let r2 = u * u + v * v;
                (r2 < 1.0).then(|| (shade(gap, 0.55), (1.0 - r2.sqrt()) * 3.0))
            });
            let (w_, sp, cl) = (w, &speck, &cloud);
            c.shape(x, y, a, b, ang, 1.0, |u, v| {
                let r2 = u * u + v * v;
                if r2 >= 1.0 {
                    return None;
                }
                // back to the picture's pixel for the textures
                let px = x + (u * a) * ca - (v * b) * sa;
                let py = y + (u * a) * sa + (v * b) * ca;
                let i = (py.max(0.0) as usize).min(h - 1) * w_ + (px.max(0.0) as usize).min(w_ - 1);
                let (lx, ly) = (px - x, py - y);
                let lit = 0.78 + 0.3 * (-(lx * 0.5 + ly * 0.8) / a) + 0.2 * (1.0 - r2).sqrt();
                let mut col = shade(col, lit * (1.0 + 0.08 * cl.px[i]));
                col = mix(col, speck_col, 0.6 * smooth(1.2, 2.0, sp.px[i]));
                if wet {
                    let hl = smooth(0.25, 0.0, ((u + 0.35).times(2) + (v + 0.4).times(2)).sqrt());
                    col = mix(col, [0.95, 0.96, 0.97], 0.6 * hl);
                }
                Some((col, (1.0 - r2.sqrt()) * 3.0))
            });
        }
    }
    c
}

/// A tropical lagoon from above: sand, turquoise shallows with sunlight
/// netting the bottom, coral, deep water. Variants: classic, an island,
/// sea grass, sandbars.
fn lagoon(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let mut c = Canvas::new(w, h, [0.5, 0.7, 0.8]);
    let depth = fbm(w, h, 520.0 * s, 5, seed ^ 1);
    let caus1 = fbm(w, h, 34.0 * s, 2, seed ^ 2);
    let caus2 = fbm(w, h, 22.0 * s, 2, seed ^ 3);
    let coral = fbm(w, h, 40.0 * s, 4, seed ^ 4);
    let chop = fbm(w, h, 9.0 * s, 2, seed ^ 5);
    let warp = fbm(w, h, 60.0 * s, 3, seed ^ 6);
    let ang = rng.range(0.0, 6.283);
    let (gx, gy) = (ang.cosine(), ang.sine());
    let sand = hsl(rng.range(40.0, 48.0), 0.45, 0.78);
    let shallow = hsl(rng.range(172.0, 182.0), 0.6, 0.62);
    let mid = hsl(rng.range(185.0, 195.0), 0.6, 0.45);
    let deep = hsl(rng.range(205.0, 215.0), 0.6, 0.33);
    let green = hsl(rng.range(95.0, 130.0), 0.4, 0.32);
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            let (u, v) = (x as f32 / wf - 0.5, y as f32 / hf - 0.5);
            let mut d = 0.55 * depth.px[i] + 1.3 * (u * gx + v * gy);
            if var == 3 {
                d += 0.6 * ((u * gy - v * gx) * 9.0 + 2.0 * warp.px[i]).sine();
            }
            let col = if var == 1 && d < -1.3 {
                // the island: green inland, a white beach round it
                let beach = smooth(-1.3, -1.45, d);
                mix(sand, shade(green, 1.0 + 0.3 * coral.px[i]), beach)
            } else if d < -0.6 {
                let rip = ((x as f32 * gy - y as f32 * gx) / (10.0 * s) + 2.5 * warp.px[i]).sine();
                shade(sand, 1.0 + 0.05 * rip + 0.05 * chop.px[i])
            } else {
                let t = smooth(-0.6, 1.4, d);
                let mut col = if t < 0.4 {
                    mix(mix(sand, shallow, 0.6), shallow, t / 0.4)
                } else if t < 0.75 {
                    mix(shallow, mid, (t - 0.4) / 0.35)
                } else {
                    mix(mid, deep, (t - 0.75) / 0.25)
                };
                // sunlight netting on the bottom, strongest where shallow
                let net = smooth(
                    0.82,
                    0.98,
                    1.0 - (caus1.px[i] + 0.6 * caus2.px[i]).abs() * 0.5,
                );
                col = mix(col, [0.92, 0.98, 0.97], 0.45 * net * (1.0 - t));
                // coral heads, or sea grass, in the middle depths
                let band = smooth(0.15, 0.35, t) * smooth(0.75, 0.55, t);
                let patch = smooth(0.3, 1.0, coral.px[i] + 0.5 * depth.px[i]);
                let reef = if var == 2 {
                    hsl(110.0, 0.35, 0.32)
                } else {
                    hsl(18.0 + 18.0 * depth.px[i], 0.3, 0.35)
                };
                col = mix(
                    col,
                    shade(reef, 1.0 + 0.25 * caus2.px[i]),
                    0.75 * band * patch,
                );
                // surf where the reef drops off
                let surf = smooth(0.1, 0.0, (t - 0.72).abs())
                    * smooth(0.0, 1.0, warp.px[i] + 0.4 * chop.px[i]);
                col = mix(col, [0.95, 0.97, 0.97], 0.6 * surf);
                shade(col, 1.0 + 0.05 * chop.px[i])
            };
            c.px[i] = col;
        }
    }
    drop((caus1, caus2, coral, chop, warp));
    if var == 1 {
        // palms on the island, seen from above
        for _ in 0..(160.0 * area(w, h)) as usize {
            let (x, y) = (rng.f() * wf, rng.f() * hf);
            // drawn whether or not the palm is, so the others stay put
            let r = rng.range(14.0, 26.0) * s;
            let a0 = rng.f() * 6.283;
            let i = (y as usize).min(h - 1) * w + (x as usize).min(w - 1);
            let (u, v) = (x / wf - 0.5, y / hf - 0.5);
            if 0.55 * depth.px[i] + 1.3 * (u * gx + v * gy) > -1.55 {
                continue;
            }
            for k in 0..7 {
                let a = a0 + k as f32 * 0.9;
                c.stroke(
                    (x, y),
                    (x + a.cosine() * r, y + a.sine() * r),
                    4.0 * s,
                    1.0 * s,
                    0.95,
                    |t, _| shade(green, 1.3 - 0.4 * t),
                );
            }
        }
    }
    c
}

/// Branches in blossom against a soft sky, petals falling, out-of-focus
/// light behind. Variants: pink cherry, white on green, deep plum, peach
/// evening.
fn blossom(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (bg_top, bg_low, petal, petal2) = match var {
        1 => (
            hsl(110.0, 0.2, 0.55),
            hsl(80.0, 0.25, 0.72),
            [0.96, 0.96, 0.94],
            hsl(90.0, 0.4, 0.85),
        ),
        2 => (
            hsl(40.0, 0.3, 0.8),
            hsl(30.0, 0.35, 0.7),
            hsl(330.0, 0.6, 0.55),
            hsl(340.0, 0.5, 0.68),
        ),
        3 => (
            hsl(25.0, 0.5, 0.7),
            hsl(280.0, 0.25, 0.55),
            hsl(345.0, 0.55, 0.78),
            [0.97, 0.92, 0.9],
        ),
        _ => (
            hsl(205.0, 0.5, 0.62),
            hsl(195.0, 0.35, 0.82),
            hsl(340.0, 0.55, 0.8),
            [0.98, 0.94, 0.95],
        ),
    };
    let mut c = Canvas::new(w, h, bg_low);
    let soft = fbm(w, h, 300.0 * s, 4, seed ^ 1);
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            c.px[i] = shade(
                mix(bg_top, bg_low, y as f32 / hf + 0.2 * soft.px[i]),
                1.0 + 0.05 * soft.px[i],
            );
        }
    }
    // out-of-focus blossom behind
    for _ in 0..(260.0 * area(w, h)) as usize {
        let r = rng.range(18.0, 80.0) * s;
        let col = mix(petal, petal2, rng.f());
        c.disc(rng.f() * wf, rng.f() * hf, r, col, rng.range(0.15, 0.35));
    }
    let bark = hsl(rng.range(15.0, 25.0), 0.25, 0.28);
    // branches grow in from one edge
    let mut stack: Vec<((f32, f32), f32, f32, usize)> = vec![];
    for _ in 0..2 + rng.below(2) {
        let side = rng.below(3);
        let (p, a) = match side {
            0 => ((-10.0 * s, rng.range(0.2, 0.8) * hf), rng.range(-0.5, 0.3)),
            1 => (
                (wf + 10.0 * s, rng.range(0.2, 0.8) * hf),
                3.14 + rng.range(-0.3, 0.5),
            ),
            _ => (
                (rng.range(0.2, 0.8) * wf, -10.0 * s),
                1.57 + rng.range(-0.6, 0.6),
            ),
        };
        stack.push((p, a, 46.0 * s, 0));
    }
    let mut spots: Vec<(f32, f32, usize)> = vec![];
    while let Some((p, a, wd, depth)) = stack.pop() {
        let len = rng.range(110.0, 220.0) * s * 0.85f32.times(depth as u32);
        let bend = rng.range(-0.35, 0.35);
        let mut q = p;
        let mut ang = a;
        let segs = 4;
        for k in 0..segs {
            ang += bend / segs as f32 + rng.range(-0.15, 0.15);
            let nq = (
                q.0 + ang.cosine() * len / segs as f32,
                q.1 + ang.sine() * len / segs as f32,
            );
            let w0 = wd * (1.0 - 0.25 * k as f32 / segs as f32);
            let w1 = wd * (1.0 - 0.25 * (k + 1) as f32 / segs as f32);
            c.stroke(q, nq, w0, w1, 1.0, |t, across| {
                shade(
                    bark,
                    0.85 + 0.3 * (-across).max(0.0) + 0.05 * (t * 40.0).sine(),
                )
            });
            if depth >= 2 && k % 2 == 1 {
                spots.push((nq.0, nq.1, depth));
            }
            q = nq;
        }
        if depth < 5 {
            let n = if depth < 2 { 2 } else { 1 + rng.below(2) };
            for _ in 0..n {
                let na = ang + rng.range(0.3, 0.8) * if rng.chance(0.5) { 1.0 } else { -1.0 };
                stack.push((q, na, wd * 0.68, depth + 1));
            }
            stack.push((q, ang + rng.range(-0.2, 0.2), wd * 0.75, depth + 1));
        }
    }
    // flowers in clusters along the twigs
    for (x, y, _) in spots {
        let n = 1 + rng.below(3);
        for _ in 0..n {
            let r = rng.range(16.0, 28.0) * s;
            let (fx, fy) = (x + rng.range(-1.2, 1.2) * r, y + rng.range(-1.2, 1.2) * r);
            let rot = rng.f() * 6.283;
            let col = mix(petal, petal2, rng.f());
            for k in 0..5 {
                let a = rot + k as f32 * 1.2566;
                c.shape(
                    fx + a.cosine() * r * 0.55,
                    fy + a.sine() * r * 0.55,
                    r * 0.6,
                    r * 0.42,
                    a,
                    1.0,
                    |u, v| {
                        let r2 = u * u + v * v;
                        (r2 < 1.0).then(|| {
                            (
                                shade(col, 0.88 + 0.14 * u - 0.05 * (u * 8.0).sine().abs()),
                                (1.0 - r2.sqrt()) * 2.0,
                            )
                        })
                    },
                );
            }
            c.disc(fx, fy, r * 0.22, hsl(345.0, 0.5, 0.45), 1.0);
            for k in 0..6 {
                let a = rot + k as f32 * 1.047;
                c.disc(
                    fx + a.cosine() * r * 0.32,
                    fy + a.sine() * r * 0.32,
                    1.6 * s,
                    hsl(45.0, 0.7, 0.55),
                    1.0,
                );
            }
        }
    }
    // petals in the air
    for _ in 0..(160.0 * area(w, h)) as usize {
        let r = rng.range(5.0, 11.0) * s;
        let col = mix(petal, petal2, rng.f());
        c.shape(
            rng.f() * wf,
            rng.f() * hf,
            r,
            r * 0.6,
            rng.f() * 6.283,
            0.95,
            |u, v| {
                let r2 = u * u + v * v;
                (r2 < 1.0).then(|| (shade(col, 0.9 + 0.1 * u), (1.0 - r2.sqrt()) * 2.0))
            },
        );
    }
    c
}

/// Patchwork fields seen from a hill: crops in rows, hedges between them,
/// trees along the hedges. Variants: green summer, golden harvest,
/// spring rapeseed, ploughed autumn.
fn farmland(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (top, low, cloud) = daylight(rng, [0, 3, 0, 1][var]);
    let hz = hf * rng.range(0.16, 0.24);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize,
        top,
        low,
        cloud,
        rng.range(0.35, 0.55),
        s,
        seed ^ 1,
    );
    let crops: Vec<Rgbf> = match var {
        1 => vec![
            hsl(45.0, 0.65, 0.62),
            hsl(38.0, 0.55, 0.55),
            hsl(90.0, 0.35, 0.45),
            hsl(30.0, 0.35, 0.45),
            hsl(50.0, 0.5, 0.7),
        ],
        2 => vec![
            hsl(55.0, 0.85, 0.58),
            hsl(95.0, 0.45, 0.45),
            hsl(110.0, 0.4, 0.38),
            hsl(80.0, 0.45, 0.55),
            hsl(30.0, 0.3, 0.42),
        ],
        3 => vec![
            hsl(25.0, 0.35, 0.38),
            hsl(30.0, 0.3, 0.46),
            hsl(95.0, 0.3, 0.42),
            hsl(40.0, 0.45, 0.55),
            hsl(20.0, 0.3, 0.32),
        ],
        _ => vec![
            hsl(95.0, 0.45, 0.45),
            hsl(110.0, 0.4, 0.38),
            hsl(75.0, 0.45, 0.5),
            hsl(45.0, 0.55, 0.6),
            hsl(130.0, 0.3, 0.42),
        ],
    };
    let hedge = hsl(rng.range(100.0, 130.0), 0.35, 0.26);
    let bump = fbm(w, h, 5.0 * s, 2, seed ^ 2);
    let tone = fbm(w, h, 60.0 * s, 3, seed ^ 3);
    let hills = ridge_line(w, 400.0 * s, 4, seed ^ 4, hz, hf * 0.025);
    let x0 = rng.range(-5.0, 5.0);
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            let yf = y as f32;
            if yf < hills[x] {
                continue;
            }
            let d = ((yf - hz) / (hf - hz)).max(0.0);
            let z = 1.0 / (d + 0.07);
            let (wx, wy) = (x0 + (x as f32 / wf - 0.5) * z * 2.2, z * 0.9);
            let (cx, cy) = (wx.floor() as i64, wy.floor() as i64);
            let (mut d1, mut d2, mut id) = (f32::MAX, f32::MAX, (0i64, 0i64));
            for j in -1..=1 {
                for k in -1..=1 {
                    let mut r = cell_rng(cx + k, cy + j, seed);
                    let (px, py) = (
                        (cx + k) as f32 + r.range(0.1, 0.9),
                        (cy + j) as f32 + r.range(0.1, 0.9),
                    );
                    // fields are wider than deep
                    let dd = (((wx - px) * 0.8).times(2) + (wy - py).times(2)).sqrt();
                    if dd < d1 {
                        d2 = d1;
                        d1 = dd;
                        id = (cx + k, cy + j);
                    } else if dd < d2 {
                        d2 = dd;
                    }
                }
            }
            let mut r = cell_rng(id.0, id.1, seed ^ 9);
            let col = shade(crops[r.below(crops.len())], r.range(0.88, 1.1));
            let ra = r.range(0.0, 3.14);
            let freq = r.range(14.0, 30.0);
            // rows, faded where they would be finer than a few pixels
            let foot = z * z * 0.9 / hf * freq;
            let rows = ((wx * ra.cosine() + wy * ra.sine()) * freq * std::f32::consts::TAU).sine();
            let fade = smooth(0.35, 0.12, foot);
            let mut px = shade(col, 1.0 + 0.11 * rows * fade + 0.06 * tone.px[i]);
            let border = (d2 - d1) / (0.05 * z.sqrt() * 0.5);
            if border < 1.0 {
                px = shade(hedge, 1.0 + 0.25 * bump.px[i]);
            }
            c.px[i] = mix(px, low, 0.55 * (1.0 - d).times(5));
        }
    }
    drop((bump, tone));
    // trees along the hedges: dots that grow nearer
    for _ in 0..(900.0 * area(w, h)) as usize {
        let (x, y) = (rng.f() * wf, hz + rng.f().power(0.7) * (hf - hz));
        // drawn whether or not the tree is, so the others stay put
        let tint = rng.range(0.9, 1.25);
        let i = (y as usize).min(h - 1) * w + (x as usize).min(w - 1);
        if c.px[i][1] > hedge[1] * 1.3 {
            continue;
        }
        let d = (y - hz) / (hf - hz);
        let r = (2.0 + 16.0 * d) * s;
        let col = mix(shade(hedge, tint), low, 0.3 * (1.0 - d).times(3));
        c.disc(x + r * 0.4, y + r * 0.3, r, shade(hedge, 0.7), 0.5);
        c.disc(x, y, r, col, 1.0);
        c.disc(x - r * 0.3, y - r * 0.3, r * 0.5, shade(col, 1.2), 0.8);
    }
    c
}

/// Layered rock: mesas and cliffs in bands of colour, a river below.
/// Variants: red rock, golden hour, banded tan, river gorge.
fn canyon(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let hf = h as f32;
    let (top, low, cloud) = daylight(rng, [0, 1, 3, 0][var]);
    let hz = hf * rng.range(0.16, 0.26);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize + (hf * 0.06) as usize,
        top,
        low,
        cloud,
        rng.range(0.25, 0.45),
        s,
        seed ^ 1,
    );
    let bands: Vec<Rgbf> = match var {
        2 => vec![
            hsl(35.0, 0.35, 0.7),
            hsl(25.0, 0.4, 0.55),
            hsl(40.0, 0.3, 0.78),
            hsl(15.0, 0.35, 0.48),
            hsl(30.0, 0.25, 0.62),
        ],
        1 => vec![
            hsl(25.0, 0.7, 0.55),
            hsl(15.0, 0.65, 0.45),
            hsl(35.0, 0.7, 0.65),
            hsl(8.0, 0.55, 0.4),
            hsl(30.0, 0.5, 0.72),
        ],
        _ => vec![
            hsl(12.0, 0.6, 0.48),
            hsl(20.0, 0.55, 0.58),
            hsl(30.0, 0.45, 0.7),
            hsl(5.0, 0.5, 0.38),
            hsl(18.0, 0.4, 0.62),
        ],
    };
    // band colours down the strata coordinate
    let mut strata: Vec<Rgbf> = vec![];
    for _ in 0..400 {
        let b = bands[rng.below(bands.len())];
        // bands differ in colour more than in lightness
        let col = mix(b, shade([0.6, 0.45, 0.38], 1.0), 0.35);
        for _ in 0..1 + rng.below(4) {
            strata.push(col);
        }
    }
    let sunx = if rng.chance(0.5) { 0.8 } else { -0.8 };
    let lit = relief(
        &fbm(w, h, 110.0 * s, 4, seed ^ 2),
        0.45,
        110.0 * s,
        sunx,
        -0.5,
    );
    let streak = stretched(w, h, 10.0 * s, 160.0 * s, 3, seed ^ 3);
    let warp = fbm(w, h, 300.0 * s, 3, seed ^ 4);
    let tilt = rng.range(-0.06, 0.06);
    let layers = 4;
    for k in 0..layers {
        let f = k as f32 / (layers - 1) as f32;
        let base = hz + hf * (0.02 + 0.2 * f);
        let n = fbm(w, 1, (250.0 + 200.0 * f) * s, 4, seed ^ (10 + k as u64));
        // flat mesa tops: the line stepped, then softened
        let line: Vec<f32> =
            n.px.iter()
                .map(|&v| base - hf * 0.1 * (0.6 * v + 0.4 * smooth(-0.3, 0.3, v)))
                .collect();
        let haze = 0.5 * (1.0 - f).times(2);
        let scale = 16.0 * s * (0.5 + f);
        for x in 0..w {
            for y in (line[x].max(0.0) as usize)..h {
                let i = y * w + x;
                let sc =
                    (y as f32 + 14.0 * s * warp.px[i] + tilt * x as f32 - line[x] * 0.3) / scale;
                let k0 = sc.max(0.0) as usize;
                let fr = sc.max(0.0) - k0 as f32;
                let col = mix(
                    strata[k0 % strata.len()],
                    strata[(k0 + 1) % strata.len()],
                    smooth(0.5, 1.0, fr),
                );
                let face = smooth(0.0, 12.0 * s, y as f32 - line[x]);
                let l =
                    lit.px[i].clamp(0.86, 1.14) * (1.0 + 0.03 * streak.px[i]) * (0.9 + 0.1 * face);
                c.px[i] = mix(shade(col, l), low, haze);
            }
        }
    }
    drop((lit, streak, warp));
    if var == 3 {
        // the river winding along the bottom
        let path = ridge_line(w, 500.0 * s, 3, seed ^ 20, hf * 0.86, hf * 0.06);
        let ripple = stretched(w, h, 40.0 * s, 5.0 * s, 2, seed ^ 21);
        let water = hsl(rng.range(165.0, 185.0), 0.35, 0.45);
        for x in 0..w {
            let half = hf * 0.035;
            for y in ((path[x] - half).max(0.0) as usize)..((path[x] + half) as usize).min(h) {
                let i = y * w + x;
                let e = 1.0 - ((y as f32 - path[x]) / half).abs();
                c.px[i] = mix(
                    c.px[i],
                    shade(water, 1.0 + 0.12 * ripple.px[i]),
                    smooth(0.0, 0.25, e),
                );
            }
        }
    }
    c
}

/// Crops in rows running to the horizon, trees beyond. Variants: lavender,
/// tulips in coloured rows, a vineyard, tea on a hillside.
fn rows(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (top, low, cloud) = daylight(rng, [1, 0, 2, 3][var]);
    let hz = hf * rng.range(0.3, 0.38);
    let mut c = Canvas::new(w, h, low);
    c.sky(
        hz as usize,
        top,
        low,
        cloud,
        rng.range(0.35, 0.55),
        s,
        seed ^ 1,
    );
    // a tree line along the horizon
    let line = ridge_line(w, 120.0 * s, 4, seed ^ 2, hz, hf * 0.02);
    let leafy = fbm(w, h, 8.0 * s, 3, seed ^ 3);
    let tree = mix(hsl(rng.range(100.0, 130.0), 0.3, 0.3), low, 0.3);
    for x in 0..w {
        for y in (line[x].max(0.0) as usize)..((hz + 3.0 * s) as usize).min(h) {
            c.px[y * w + x] = shade(tree, 1.0 + 0.2 * leafy.px[y * w + x]);
        }
    }
    drop(leafy);
    let (plant, plant2, gap): (Rgbf, Rgbf, Rgbf) = match var {
        1 => (
            hsl(0.0, 0.75, 0.5),
            hsl(50.0, 0.8, 0.58),
            hsl(100.0, 0.35, 0.38),
        ),
        2 => (
            hsl(95.0, 0.4, 0.38),
            hsl(80.0, 0.45, 0.45),
            hsl(30.0, 0.35, 0.5),
        ),
        3 => (
            hsl(110.0, 0.5, 0.38),
            hsl(95.0, 0.55, 0.45),
            hsl(30.0, 0.3, 0.36),
        ),
        _ => (
            hsl(270.0, 0.4, 0.52),
            hsl(285.0, 0.35, 0.62),
            hsl(90.0, 0.3, 0.4),
        ),
    };
    let tulips = [
        hsl(0.0, 0.75, 0.5),
        hsl(50.0, 0.8, 0.58),
        hsl(330.0, 0.6, 0.62),
        [0.95, 0.94, 0.92],
        hsl(25.0, 0.8, 0.55),
    ];
    let vp = wf * rng.range(0.35, 0.65);
    let spikes = stretched(w, h, 4.0 * s, 14.0 * s, 2, seed ^ 4);
    let tex = fbm(w, h, 6.0 * s, 3, seed ^ 5);
    let wave = fbm(w, h, 260.0 * s, 3, seed ^ 6);
    let k_rows = rng.range(9.0, 14.0);
    for y in ((hz + 3.0 * s) as usize).min(h)..h {
        let dy = y as f32 - hz;
        let d = dy / (hf - hz);
        for x in 0..w {
            let i = y * w + x;
            let mut r = (x as f32 - vp) / dy * k_rows;
            if var == 3 {
                r += 2.0 * wave.px[i];
            }
            let f = r - r.floor();
            let crest = 1.0 - (2.0 * f - 1.0).abs();
            // pixels across one row
            let row_px = dy / k_rows;
            let fade = smooth(1.5, 5.0, row_px);
            let width = if var == 2 { 0.45 } else { 0.62 };
            let on = smooth(1.0 - width - 0.06, 1.0 - width + 0.06, crest);
            let pc = if var == 1 {
                tulips[(r.floor() as i64).rem_euclid(tulips.len() as i64) as usize]
            } else {
                mix(plant, plant2, 0.5 + 0.5 * spikes.px[i])
            };
            let bush = shade(
                pc,
                (0.78 + 0.3 * crest) * (1.0 + 0.15 * spikes.px[i] + 0.08 * tex.px[i]),
            );
            let ground = shade(gap, 1.0 + 0.15 * tex.px[i]);
            let avg = mix(ground, mix(plant, plant2, 0.5), width);
            let col = mix(
                shade(avg, 1.0 + 0.1 * tex.px[i]),
                mix(ground, bush, on),
                fade,
            );
            c.px[i] = mix(col, low, 0.4 * (1.0 - d).times(6));
        }
    }
    c
}

/// Tree trunks receding into haze, foliage overhead, a mossy floor, light
/// through the leaves. Variants: green beech, birch in autumn, misty pine,
/// copper beech.
fn forest(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64, var: usize) -> Canvas {
    let (wf, hf) = (w as f32, h as f32);
    let (haze, leaf, leaf2, floor, bark): (Rgbf, Rgbf, Rgbf, Rgbf, Rgbf) = match var {
        1 => (
            hsl(45.0, 0.4, 0.75),
            hsl(48.0, 0.8, 0.55),
            hsl(35.0, 0.75, 0.5),
            hsl(35.0, 0.5, 0.42),
            [0.88, 0.87, 0.84],
        ),
        2 => (
            hsl(190.0, 0.15, 0.72),
            hsl(150.0, 0.3, 0.35),
            hsl(170.0, 0.25, 0.42),
            hsl(120.0, 0.2, 0.36),
            hsl(20.0, 0.2, 0.32),
        ),
        3 => (
            hsl(30.0, 0.45, 0.72),
            hsl(15.0, 0.6, 0.42),
            hsl(28.0, 0.7, 0.5),
            hsl(20.0, 0.45, 0.36),
            hsl(20.0, 0.12, 0.42),
        ),
        _ => (
            hsl(80.0, 0.35, 0.75),
            hsl(100.0, 0.5, 0.4),
            hsl(80.0, 0.55, 0.5),
            hsl(95.0, 0.4, 0.34),
            hsl(30.0, 0.1, 0.45),
        ),
    };
    let birch = var == 1;
    let mut c = Canvas::new(w, h, haze);
    let ground_y = hf * rng.range(0.66, 0.74);
    let mist = fbm(w, h, 200.0 * s, 4, seed ^ 1);
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            let t = y as f32 / hf;
            let col = if (y as f32) < ground_y {
                mix(mix(leaf2, haze, 0.65), haze, t)
            } else {
                mix(haze, floor, 0.7)
            };
            c.px[i] = shade(col, 1.0 + 0.05 * mist.px[i]);
        }
    }
    drop(mist);
    let marks = stretched(w, h, 28.0 * s, 5.0 * s, 2, seed ^ 2);
    let grain = stretched(w, h, 6.0 * s, 70.0 * s, 3, seed ^ 3);
    let layers = 4;
    for k in 0..layers {
        let f = k as f32 / (layers - 1) as f32;
        let n = [26, 16, 9, 5][k];
        let fog = 0.7 * (1.0 - f).power(1.3);
        let gy = ground_y + hf * 0.08 * f;
        for _ in 0..n {
            let x = rng.f() * wf;
            let wd = (8.0 + 70.0 * f * f + 10.0 * f) * s * rng.range(0.7, 1.3);
            let lean = rng.range(-0.03, 0.03) * hf;
            let base = gy + rng.range(-0.02, 0.02) * hf;
            c.stroke(
                (x + lean, -10.0 * s),
                (x, base),
                wd * 0.8,
                wd,
                1.0,
                |t, a| {
                    let px = (x + a * wd * 0.5).clamp(0.0, wf - 1.0) as usize;
                    let py = ((t * (base + 10.0 * s)) - 10.0 * s).clamp(0.0, hf - 1.0) as usize;
                    let i = py * w + px;
                    let round = 0.75 + 0.35 * (1.0 - a * a).sqrt() - 0.15 * a;
                    let mut col = shade(bark, round * (1.0 + 0.12 * grain.px[i]));
                    if birch {
                        col = mix(
                            col,
                            hsl(20.0, 0.1, 0.25),
                            0.85 * smooth(1.0, 1.6, marks.px[i]),
                        );
                    }
                    mix(col, haze, fog)
                },
            );
        }
        // foliage across the top at this depth
        for _ in 0..(180.0 * area(w, h) * (1.0 + f)) as usize {
            let x = rng.f() * wf;
            let y = rng.range(-0.05, 0.4 + 0.1 * f) * hf;
            let r = (12.0 + 30.0 * f) * s * rng.range(0.6, 1.4);
            let col = mix(mix(leaf, leaf2, rng.f()), haze, fog * 0.8);
            for j in 0..5 {
                let a = rng.f() * 6.283;
                c.disc(
                    x + a.cosine() * r,
                    y + a.sine() * r * 0.6,
                    r * rng.range(0.5, 0.9),
                    shade(col, 0.85 + 0.06 * j as f32),
                    0.9,
                );
            }
        }
    }
    drop((marks, grain));
    // the floor: moss, fallen leaves, ferns in front
    let moss = fbm(w, h, 14.0 * s, 4, seed ^ 4);
    for y in (ground_y as usize).min(h)..h {
        let d = (y as f32 - ground_y) / (hf - ground_y);
        for x in 0..w {
            let i = y * w + x;
            let col = mix(
                floor,
                mix(leaf, leaf2, 0.5 + 0.4 * moss.px[i]),
                0.25 + 0.2 * moss.px[i],
            );
            c.px[i] = mix(
                c.px[i],
                shade(col, 1.0 + 0.15 * moss.px[i]),
                smooth(0.0, 0.25, d),
            );
        }
    }
    for _ in 0..(90.0 * area(w, h)) as usize {
        let x = rng.f() * wf;
        let y = ground_y + rng.f().sqrt() * (hf - ground_y);
        let d = (y - ground_y) / (hf - ground_y);
        let len = (30.0 + 120.0 * d) * s;
        let col = shade(mix(leaf, floor, 0.3), rng.range(0.8, 1.15));
        for k in 0..7 {
            let a = -1.57 + (k as f32 - 3.0) * 0.35 + rng.range(-0.1, 0.1);
            let tip = (x + a.cosine() * len, y + a.sine() * len * 0.8);
            c.stroke(
                (x, y),
                tip,
                6.0 * s * (0.5 + d),
                1.0 * s,
                0.95,
                |t, side| shade(col, 0.85 + 0.2 * t + 0.1 * ((t * 30.0).sine() * side).abs()),
            );
        }
    }
    // shafts of light
    if var != 3 {
        let ang = rng.range(0.2, 0.5) * if rng.chance(0.5) { 1.0 } else { -1.0 };
        let beams = fbm(w, 1, 90.0 * s, 3, seed ^ 5);
        for y in 0..h {
            for x in 0..w {
                let u = x as f32 + ang * y as f32;
                let bi = (u.rem_euclid(wf)) as usize % w;
                let b = smooth(0.6, 1.6, beams.px[bi]);
                let i = y * w + x;
                c.px[i] = mix(
                    c.px[i],
                    [0.98, 0.96, 0.88],
                    0.18 * b * (1.0 - y as f32 / hf),
                );
            }
        }
    }
    c
}

impl Canvas {
    /// A filled convex polygon with a light-to-dark shading across it.
    fn polygon(&mut self, pts: &[(f32, f32)], c: Rgbf, alpha: f32, dir: (f32, f32)) {
        let minx = pts.iter().map(|p| p.0).fold(f32::MAX, f32::min).max(0.0) as usize;
        let maxx =
            ((pts.iter().map(|p| p.0).fold(f32::MIN, f32::max).max(0.0)) as usize + 1).min(self.w);
        let miny = pts.iter().map(|p| p.1).fold(f32::MAX, f32::min).max(0.0) as usize;
        let maxy =
            ((pts.iter().map(|p| p.1).fold(f32::MIN, f32::max).max(0.0)) as usize + 1).min(self.h);
        let n = pts.len();
        let area: f32 = (0..n)
            .map(|i| {
                let (a, b) = (pts[i], pts[(i + 1) % n]);
                a.0 * b.1 - b.0 * a.1
            })
            .sum();
        let sgn = area.signum();
        let span = ((maxx.saturating_sub(minx)).max(maxy.saturating_sub(miny))).max(1) as f32;
        for y in miny..maxy {
            for x in minx..maxx {
                let (px, py) = (x as f32 + 0.5, y as f32 + 0.5);
                let mut inside = f32::MAX;
                for i in 0..n {
                    let (a, b) = (pts[i], pts[(i + 1) % n]);
                    let (ex, ey) = (b.0 - a.0, b.1 - a.1);
                    let l = (ex * ex + ey * ey).sqrt().max(1e-6);
                    let d = sgn * (ex * (py - a.1) - ey * (px - a.0)) / l;
                    inside = inside.min(d);
                }
                if inside <= -0.5 {
                    continue;
                }
                let t = ((px - minx as f32) * dir.0 + (py - miny as f32) * dir.1) / span;
                let col = shade(c, 1.1 - 0.25 * t);
                let i = y * self.w + x;
                self.px[i] = mix(self.px[i], col, alpha * (inside + 0.5).clamp(0.0, 1.0));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bits(g: &Gray) -> (usize, usize, Vec<u32>) {
        (g.w, g.h, g.px.iter().map(|v| v.to_bits()).collect())
    }

    /// The digest is of every picture at one size: the same in a debug and
    /// an optimised build, and on any device. Changing a scene changes it.
    #[test]
    fn every_build_draws_the_same_pictures() {
        use sha2::{Digest, Sha256};
        let mut all = Sha256::new();
        for i in 0..GALLERY {
            all.update(gallery(i, 160, 120));
        }
        let digest: String = all.finalize()[..8]
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(digest, "6f029c2eb61c5660");
    }

    /// Where one tree stands must not hang on whether the one before it was
    /// drawn, which hangs on a pixel: at another size all after it moved.
    #[test]
    fn a_scene_draws_as_many_numbers_at_any_size() {
        for i in 0..GALLERY {
            let after = [(96, 72), (200, 150), (512, 384), (1024, 768)].map(|(w, h)| {
                let seed = 0x5eed_1000 + i as u64;
                let mut rng = Rng::new(seed);
                scene(&mut rng, style_of(i), variant_of(i), seed, w, h);
                rng.next()
            });
            assert!(after == [after[0]; 4], "{} {i}", name_of(i));
        }
    }

    #[test]
    fn noise_is_as_strong_at_any_size() {
        // 25 million values: past 2^20 a sum in f32 no longer takes in 1/16.
        assert_eq!(deviation(4096, 6000, |_, row| row.fill(0.25)), 0.25);
        assert_eq!(deviation(1, 3, |_, row| row.fill(0.25)), 0.25);
        assert_eq!(deviation(9, 9, |_, row| row.fill(0.0)), 1e-9);
    }

    /// Fractal noise as [`Gray::fbm`] makes it, a plane at a time, but
    /// summed as f64.
    fn whole(w: usize, h: usize, scale: f32, octaves: u32, seed: u64) -> Gray {
        let level = |g: Gray| {
            let rows = g.px.chunks_exact(w);
            let sum = rows.map(|r| r.iter().fold(0.0, |s, v| s + (v * v) as f64));
            let sum = sum.fold(0.0, |s, v| s + v);
            let sd = (sum / (w * h) as f64).sqrt().max(1e-9) as f32;
            g.map(|v| v / sd)
        };
        let smooth = |t: f32| t * t * (3.0 - 2.0 * t);
        let mut acc = Gray::new(w, h, 0.0);
        for o in 0..octaves {
            let scale = (scale / (1 << o) as f32).max(1.0);
            let mut rng = Rng::new(seed + o as u64 * 7919);
            let gw = (w as f32 / scale) as usize + 3;
            let gh = (h as f32 / scale) as usize + 3;
            let grid: Vec<f32> = (0..gw * gh).map(|_| rng.f() - 0.5).collect();
            let mut n = Gray::new(w, h, 0.0);
            for y in 0..h {
                for x in 0..w {
                    let (gx, gy) = (x as f32 / scale, y as f32 / scale);
                    let (i, j) = (gx as usize, gy as usize);
                    let (fx, fy) = (smooth(gx.fract()), smooth(gy.fract()));
                    let a = grid[j * gw + i] * (1.0 - fx) + grid[j * gw + i + 1] * fx;
                    let b = grid[(j + 1) * gw + i] * (1.0 - fx) + grid[(j + 1) * gw + i + 1] * fx;
                    n.px[y * w + x] = a * (1.0 - fy) + b * fy;
                }
            }
            acc = acc.zip(&level(n), |a, b| a + 0.5f32.powi(o as i32) * b);
        }
        level(acc)
    }

    #[test]
    fn noise_by_rows_is_the_whole_plane_s() {
        // Big enough for threads, a strip, one pixel; squeezed, spread,
        // and of the last band's rows only.
        for (w, h) in [(300, 220), (40, 97), (1, 9), (9, 1), (1, 1)] {
            for (scale, octaves) in [(60.0, 4), (2.5, 3), (0.4, 1)] {
                assert_eq!(
                    bits(&fbm(w, h, scale, octaves, 7)),
                    bits(&whole(w, h, scale, octaves, 7))
                );
            }
            for (sx, sy) in [(40.0, 1.8), (10.0, 9.0), (6.0, 70.0), (5.0, 5.0)] {
                let gh = ((h as f32 * sx / sy).round() as usize).max(2);
                let whole = whole(w.max(2), gh, sx, 3, 7).resize(w, h);
                assert_eq!(bits(&stretched(w, h, sx, sy, 3, 7)), bits(&whole));
            }
        }
    }

    #[test]
    fn every_index_and_size_has_a_picture_or_none() {
        for i in [0, 9, 47, 48, usize::MAX] {
            assert_eq!(gallery(i, 5, 3).len(), 60);
            for (w, h) in [
                (0, 0),
                (0, 4),
                (4, 0),
                (0, usize::MAX),
                (MAX_SIDE + 1, 1),
                (1, MAX_SIDE + 1),
                (MAX_SIDE, 2049),
                (usize::MAX, usize::MAX),
                (1 << 32, 1 << 32),
            ] {
                assert!(gallery(i, w, h).is_empty(), "{i}, {w} x {h}");
            }
        }
        for i in 0..GALLERY {
            for (w, h) in [(1, 1), (1, 9), (9, 1), (2, 3)] {
                assert_eq!(gallery(i, w, h).len(), 4 * w * h, "{i}, {w} x {h}");
            }
        }
    }
}
