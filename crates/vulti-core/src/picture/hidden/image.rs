//! Grey images for the hidden key: luminance in 0..1, row-major. Integer
//! coordinates are pixel centres.

/// The most pixels a picture may have, 2^29: more than an app can hand over
/// (its RGBA bytes are counted in an i32), and few enough that no size
/// worked out from it overflows. 2^26 on a 32-bit device (a watch), which
/// cannot allocate that much.
pub const MAX_PIXELS: usize = if usize::BITS >= 64 { 1 << 29 } else { 1 << 26 };

/// Whether a `w x h` picture is within [`MAX_PIXELS`]. What takes a size
/// from outside asks before it works: a [`Gray`] that does not fit is made
/// empty.
pub fn fits(w: usize, h: usize) -> bool {
    w.checked_mul(h).is_some_and(|n| n <= MAX_PIXELS)
}

/// The widest blur, so that a kernel stays under 400 KB. Twice what the
/// reader's own shrinking can ask for, which grows with the picture's long
/// side: 8192 for the longest picture that fits ([`fits`]) and is 16 high.
const MAX_SIGMA: f32 = 16384.0;

#[derive(Clone)]
pub struct Gray {
    pub w: usize,
    pub h: usize,
    pub px: Vec<f32>,
}

impl Gray {
    /// `w x h`, every pixel `v`; `0 x 0` when that does not [`fits`].
    pub fn new(w: usize, h: usize, v: f32) -> Self {
        let (w, h) = if fits(w, h) { (w, h) } else { (0, 0) };
        Gray {
            w,
            h,
            px: vec![v; w * h],
        }
    }

    /// Luminance of an RGBA image, composited over white.
    pub fn from_rgba(rgba: &[u8], w: usize, h: usize) -> Self {
        let mut g = Gray::new(w, h, 0.0);
        for (o, p) in g.px.iter_mut().zip(rgba.chunks_exact(4)) {
            let a = p[3] as f32 / 255.0;
            let y = (0.299 * p[0] as f32 + 0.587 * p[1] as f32 + 0.114 * p[2] as f32) / 255.0;
            *o = y * a + (1.0 - a);
        }
        g
    }

    pub fn to_rgba(&self) -> Vec<u8> {
        self.px
            .iter()
            .flat_map(|&v| {
                let b = (v.clamp(0.0, 1.0) * 255.0).round() as u8;
                [b, b, b, 255]
            })
            .collect()
    }

    #[inline]
    pub fn get(&self, x: usize, y: usize) -> f32 {
        self.px[y * self.w + x]
    }

    /// Bilinear sample; `None` outside the image.
    #[inline]
    pub fn sample(&self, x: f32, y: f32) -> Option<f32> {
        if !(x >= 0.0 && y >= 0.0) {
            return None;
        }
        let (x0, y0) = (x as usize, y as usize);
        // Not `x0 + 1 >= self.w`: a point at 2^64 or beyond has x0 at its end.
        if x0 >= self.w.saturating_sub(1) || y0 >= self.h.saturating_sub(1) {
            return None;
        }
        let (fx, fy) = (x - x0 as f32, y - y0 as f32);
        let i = y0 * self.w + x0;
        let a = self.px[i] * (1.0 - fx) + self.px[i + 1] * fx;
        let b = self.px[i + self.w] * (1.0 - fx) + self.px[i + self.w + 1] * fx;
        Some(a * (1.0 - fy) + b * fy)
    }

    /// Bilinear sample with the edges extended; 0 of an empty picture.
    #[inline]
    pub fn sample_clamped(&self, x: f32, y: f32) -> f32 {
        if self.px.is_empty() {
            return 0.0;
        }
        // One pixel wide or high: 0, not below it. A side past 2^24 may be
        // rounded up as an f32, so the pixel is held to the last one too.
        let x = x.clamp(0.0, ((self.w - 1) as f32 - 1e-3).max(0.0));
        let y = y.clamp(0.0, ((self.h - 1) as f32 - 1e-3).max(0.0));
        let (x0, y0) = ((x as usize).min(self.w - 1), (y as usize).min(self.h - 1));
        let x1 = (x0 + 1).min(self.w - 1);
        let y1 = (y0 + 1).min(self.h - 1);
        let (fx, fy) = (x - x0 as f32, y - y0 as f32);
        let a = self.get(x0, y0) * (1.0 - fx) + self.get(x1, y0) * fx;
        let b = self.get(x0, y1) * (1.0 - fx) + self.get(x1, y1) * fx;
        a * (1.0 - fy) + b * fy
    }

    /// Separable Gaussian blur, edges extended. Past `MAX_SIGMA`, infinity
    /// too, it is the blur at `MAX_SIGMA`.
    pub fn blur(&self, sigma: f32) -> Gray {
        if sigma < 0.3 || self.px.is_empty() {
            return self.clone();
        }
        // Not `min`, which would make a number of a NaN.
        let sigma = if sigma > MAX_SIGMA { MAX_SIGMA } else { sigma };
        let r = (3.0 * sigma).ceil() as isize;
        let k: Vec<f32> = (-r..=r)
            .map(|i| (-(i * i) as f32 / (2.0 * sigma * sigma)).exp())
            .collect();
        let sum: f32 = k.iter().sum();
        let k: Vec<f32> = k.iter().map(|v| v / sum).collect();
        let (w, h) = (self.w as isize, self.h as isize);
        // Rows: tap by tap over the whole row, each pixel summing its taps
        // in the same order as one pixel at a time (so the same result),
        // with the edge clamped only where a tap falls off the row.
        let mut tmp = vec![0f32; self.px.len()];
        super::par::rows(&mut tmp, w as usize, |y, out| {
            let row = &self.px[y * w as usize..(y + 1) * w as usize];
            for (j, &kv) in k.iter().enumerate() {
                let d = j as isize - r;
                // x + d inside the row for x in lo..hi
                let lo = (-d).clamp(0, w);
                let hi = (w - d).clamp(lo, w);
                for x in (0..lo).chain(hi..w) {
                    out[x as usize] += kv * row[(x + d).clamp(0, w - 1) as usize];
                }
                if lo == hi {
                    continue;
                }
                let src = &row[(lo + d) as usize..(hi + d) as usize];
                for (a, b) in out[lo as usize..hi as usize].iter_mut().zip(src) {
                    *a += kv * b;
                }
            }
        });
        let mut out = vec![0f32; self.px.len()];
        super::par::rows(&mut out, w as usize, |y, o| {
            for (j, kv) in k.iter().enumerate() {
                let yy = (y as isize + j as isize - r).clamp(0, h - 1);
                let src = &tmp[(yy * w) as usize..((yy + 1) * w) as usize];
                for (a, b) in o.iter_mut().zip(src) {
                    *a += kv * b;
                }
            }
        });
        Gray {
            w: self.w,
            h: self.h,
            px: out,
        }
    }

    /// Resize to `nw x nh`, low-passing first when shrinking. Of an empty
    /// picture, zeros.
    pub fn resize(&self, nw: usize, nh: usize) -> Gray {
        let mut out = Gray::new(nw, nh, 0.0);
        if out.px.is_empty() || self.px.is_empty() {
            return out;
        }
        let fx = self.w as f32 / nw as f32;
        let fy = self.h as f32 / nh as f32;
        let f = fx.max(fy);
        let src = if f > 1.0 {
            self.blur(0.5 * f)
        } else {
            self.clone()
        };
        for y in 0..nh {
            let sy = (y as f32 + 0.5) * fy - 0.5;
            for x in 0..nw {
                let sx = (x as f32 + 0.5) * fx - 0.5;
                out.px[y * nw + x] = src.sample_clamped(sx, sy);
            }
        }
        out
    }

    /// Smooth value noise with features about `scale` pixels apart, zero
    /// mean, unit standard deviation.
    pub fn noise(w: usize, h: usize, scale: f32, seed: u64) -> Gray {
        let mut out = Gray::new(w, h, 0.0);
        if out.px.is_empty() {
            return out;
        }
        let mut rng = crate::picture::Rng::new(seed);
        let scale = scale.max(1.0);
        let gw = (w as f32 / scale) as usize + 3;
        let gh = (h as f32 / scale) as usize + 3;
        let grid: Vec<f32> = (0..gw * gh).map(|_| rng.f() - 0.5).collect();
        let s = |t: f32| t * t * (3.0 - 2.0 * t);
        for y in 0..h {
            let gy = y as f32 / scale;
            let (j, fy) = (gy as usize, s(gy.fract()));
            for x in 0..w {
                let gx = x as f32 / scale;
                let (i, fx) = (gx as usize, s(gx.fract()));
                let a = grid[j * gw + i] * (1.0 - fx) + grid[j * gw + i + 1] * fx;
                let b = grid[(j + 1) * gw + i] * (1.0 - fx) + grid[(j + 1) * gw + i + 1] * fx;
                out.px[y * w + x] = a * (1.0 - fy) + b * fy;
            }
        }
        let sd = (out.px.iter().map(|v| v * v).sum::<f32>() / out.px.len() as f32).sqrt();
        out.map(|v| v / sd.max(1e-9))
    }

    /// Fractal noise: octaves from `scale` down to `scale / 2^(octaves-1)`,
    /// each half as strong; unit standard deviation. Octaves past the 32nd
    /// are left out: weaker than one part in 2^32, they are lost in an f32.
    pub fn fbm(w: usize, h: usize, scale: f32, octaves: u32, seed: u64) -> Gray {
        let mut acc = Gray::new(w, h, 0.0);
        let mut amp = 1.0;
        for o in 0..octaves.min(32) {
            let n = Gray::noise(
                w,
                h,
                scale / (1u64 << o) as f32,
                seed.wrapping_add(o as u64 * 7919),
            );
            acc = acc.zip(&n, |a, b| a + amp * b);
            amp *= 0.5;
        }
        let sd = (acc.px.iter().map(|v| v * v).sum::<f32>() / acc.px.len() as f32).sqrt();
        acc.map(|v| v / sd.max(1e-9))
    }

    pub fn map(&self, mut f: impl FnMut(f32) -> f32) -> Gray {
        Gray {
            w: self.w,
            h: self.h,
            px: self.px.iter().map(|&v| f(v)).collect(),
        }
    }

    pub fn zip(&self, o: &Gray, f: impl Fn(f32, f32) -> f32) -> Gray {
        Gray {
            w: self.w,
            h: self.h,
            px: self.px.iter().zip(&o.px).map(|(&a, &b)| f(a, b)).collect(),
        }
    }

    /// The `w x h` pixels from `(x0, y0)`; where they reach past the
    /// picture's edge, only the part inside it (so a smaller picture, down
    /// to an empty one).
    pub fn crop(&self, x0: usize, y0: usize, w: usize, h: usize) -> Gray {
        let (w, h) = if w == 0 || h == 0 {
            (w, h)
        } else {
            (
                w.min(self.w.saturating_sub(x0)),
                h.min(self.h.saturating_sub(y0)),
            )
        };
        if w == 0 || h == 0 {
            return Gray::new(w, h, 0.0);
        }
        let mut out = Gray::new(w, h, 0.0);
        for y in 0..h {
            let s = (y0 + y) * self.w + x0;
            out.px[y * w..(y + 1) * w].copy_from_slice(&self.px[s..s + w]);
        }
        out
    }

    /// Fine texture with the picture removed and the level evened out:
    /// the picture minus a blur at `sigma`, smoothed at `smooth`, divided
    /// by its local strength, clipped. What the reader works on, and so
    /// where pixels that are not numbers end: the result is always within
    /// -3..=3, 0 where it would be NaN. ([`Gray::from_rgba`] makes only
    /// numbers; a `Gray` made another way may hold anything.)
    pub fn whiten(&self, sigma: f32, smooth: f32) -> Gray {
        let r = self.zip(&self.blur(sigma), |a, b| a - b).blur(smooth);
        let e = r.map(|v| v * v).blur(3.0 * sigma.max(1.0));
        const FLOOR: f32 = 0.8 / 255.0;
        r.zip(&e, |v, e| {
            let q = (v / e.sqrt().max(FLOOR)).clamp(-3.0, 3.0);
            if q.is_nan() {
                0.0
            } else {
                q
            }
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `w x h`, each pixel its own index.
    fn ramp(w: usize, h: usize) -> Gray {
        let mut g = Gray::new(w, h, 0.0);
        for (i, v) in g.px.iter_mut().enumerate() {
            *v = i as f32;
        }
        g
    }

    fn size(g: &Gray) -> (usize, usize, usize) {
        (g.w, g.h, g.px.len())
    }

    #[test]
    fn sample_far_outside_is_none() {
        let g = ramp(4, 3);
        for far in [1e10, 1.9e19, f32::MAX, f32::INFINITY] {
            assert_eq!(g.sample(far, 0.5), None);
            assert_eq!(g.sample(0.5, far), None);
        }
        assert_eq!(g.sample(2.5, 1.5), Some(8.5));
        assert_eq!(g.sample(3.0, 0.0), None);
        assert_eq!(ramp(0, 3).sample(0.0, 0.0), None);
    }

    #[test]
    fn thin_and_empty_pictures_sample_and_resize() {
        // One pixel wide, one high, and both.
        let g = ramp(1, 3);
        assert_eq!(g.sample_clamped(5.0, 0.5), 0.5);
        assert_eq!(g.sample_clamped(-5.0, 9.0), 1.999);
        assert_eq!(size(&g.resize(4, 6)), (4, 6, 24));
        assert_eq!(size(&g.resize(1, 1)), (1, 1, 1));
        assert_eq!(ramp(3, 1).resize(6, 1).px[5], 1.999);
        assert_eq!(Gray::new(1, 1, 0.25).resize(5, 5).px, [0.25; 25]);
        assert_eq!(ramp(0, 3).sample_clamped(1.0, 1.0), 0.0);
        // Past 2^24 a width is rounded as an f32, here up to the width.
        let w = (1 << 24) + 4;
        let mut long = Gray::new(w, 1, 0.0);
        long.px[w - 1] = 1.0;
        assert_eq!(long.sample_clamped(f32::MAX, 0.0), 1.0);
    }

    #[test]
    fn crop_is_held_to_the_picture() {
        let g = ramp(4, 4);
        let c = g.crop(1, 2, 2, 2);
        assert_eq!((size(&c), c.px), ((2, 2, 4), vec![9.0, 10.0, 13.0, 14.0]));
        // Past the right edge: not on into the next row.
        let c = g.crop(2, 1, 4, 2);
        assert_eq!((size(&c), c.px), ((2, 2, 4), vec![6.0, 7.0, 10.0, 11.0]));
        // Past the bottom, past both, and nothing of it inside.
        assert_eq!(g.crop(0, 3, 4, 9).px, [12.0, 13.0, 14.0, 15.0]);
        assert_eq!(g.crop(3, 3, usize::MAX, usize::MAX).px, [15.0]);
        assert_eq!(size(&g.crop(4, 0, 1, 2)), (0, 2, 0));
        assert_eq!(size(&g.crop(usize::MAX, usize::MAX, 1, 1)), (0, 0, 0));
        // None of it asked for: as asked.
        assert_eq!(size(&g.crop(9, 9, 0, 3)), (0, 3, 0));
    }

    #[test]
    fn degenerate_blurs_and_sizes_are_defined() {
        let g = ramp(5, 4);
        // As wide as it goes: every pixel about the mean of the edges.
        let far = g.blur(f32::INFINITY);
        assert_eq!(size(&far), (5, 4, 20));
        assert_eq!(far.px, g.blur(16384.0).px);
        assert_eq!(far.px, g.blur(f32::MAX).px);
        assert!(far.px.iter().all(|v| (v - 9.5).abs() < 0.1), "{:?}", far.px);
        // Not a number: no number (as it was).
        assert!(g.blur(f32::NAN).px.iter().all(|v| v.is_nan()));
        assert_eq!(g.blur(f32::NEG_INFINITY).px, g.px);
        // Nothing to blur; nothing to resize to, or from.
        for (w, h) in [(0, 4), (4, 0), (0, 0)] {
            assert_eq!(size(&ramp(w, h).blur(2.0)), (w, h, 0));
            assert_eq!(size(&g.resize(w, h)), (w, h, 0));
            assert_eq!(ramp(w, h).resize(2, 1).px, [0.0, 0.0]);
        }
        assert_eq!(size(&g.resize(0, usize::MAX)), (0, usize::MAX, 0));
        for (w, h) in [(usize::MAX, 0), (0, usize::MAX)] {
            assert_eq!(size(&Gray::noise(w, h, 3.0, 1)), (w, h, 0));
            assert_eq!(size(&Gray::fbm(w, h, 3.0, 2, 1)), (w, h, 0));
        }
    }

    #[test]
    fn fbm_octaves_past_the_32nd_add_nothing() {
        let all = Gray::fbm(64, 64, 9.0, 32, 5);
        for more in [33, 40, u32::MAX] {
            assert_eq!(Gray::fbm(64, 64, 9.0, more, 5).px, all.px);
        }
    }

    #[test]
    fn pictures_too_large_are_empty() {
        let none = (0, 0, 0);
        assert_eq!(size(&Gray::new(1 << 15, (1 << 14) + 1, 0.0)), none);
        // Sizes whose product is past the end of a usize.
        for (w, h) in [
            (1 << 40, 1 << 40),
            (usize::MAX, 2),
            (usize::MAX, usize::MAX),
        ] {
            assert_eq!(size(&Gray::new(w, h, 0.0)), none);
            assert_eq!(size(&Gray::from_rgba(&[], w, h)), none);
            assert_eq!(size(&ramp(2, 2).resize(w, h)), none);
            assert_eq!(size(&Gray::noise(w, h, 3.0, 1)), none);
            assert_eq!(size(&Gray::fbm(w, h, 3.0, 2, 1)), none);
        }
        assert_eq!(size(&Gray::new(usize::MAX, 0, 0.0)), (usize::MAX, 0, 0));
        assert!(fits(1 << 15, 1 << 14) && fits(MAX_PIXELS, 1) && fits(usize::MAX, 0));
        assert!(!fits(1 << 15, (1 << 14) + 1) && !fits(1 << 32, 1 << 32));
    }

    #[test]
    fn whiten_makes_only_numbers() {
        for odd in [
            f32::NAN,
            f32::INFINITY,
            f32::NEG_INFINITY,
            f32::MAX,
            f32::MIN,
        ] {
            let mut g = ramp(40, 40).map(|v| (v * 0.37).fract());
            let clean = g.whiten(1.0, 0.5);
            g.px[0] = odd;
            let r = g.whiten(1.0, 0.5);
            assert!(r.px.iter().all(|v| (-3.0..=3.0).contains(v)), "{odd}");
            // Only what the blurs carry it to: not the far corner.
            assert_eq!(r.get(39, 39), clean.get(39, 39));
        }
        let g = ramp(9, 9);
        assert_eq!(g.whiten(f32::NAN, 0.5).px, [0.0; 81]);
        assert_eq!(g.whiten(1.0, f32::NAN).px, [0.0; 81]);
    }
}
