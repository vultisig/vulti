//! A radix-2 complex FFT, one and two dimensions.

use super::image::MAX_PIXELS;
use std::ops::{Add, Mul, Sub};

#[derive(Clone, Copy, Default, Debug)]
pub struct C {
    pub re: f32,
    pub im: f32,
}

impl C {
    pub fn new(re: f32, im: f32) -> Self {
        C { re, im }
    }
    pub fn conj(self) -> C {
        C::new(self.re, -self.im)
    }
    pub fn norm2(self) -> f32 {
        self.re * self.re + self.im * self.im
    }
}

impl Add for C {
    type Output = C;
    fn add(self, o: C) -> C {
        C::new(self.re + o.re, self.im + o.im)
    }
}

impl Sub for C {
    type Output = C;
    fn sub(self, o: C) -> C {
        C::new(self.re - o.re, self.im - o.im)
    }
}

impl Mul for C {
    type Output = C;
    fn mul(self, o: C) -> C {
        C::new(
            self.re * o.re - self.im * o.im,
            self.re * o.im + self.im * o.re,
        )
    }
}

/// Twiddle factors for transforms of length `n`.
pub struct Plan {
    n: usize,
    tw: Vec<C>,
    /// `tw` conjugated, for the inverse.
    tw_inv: Vec<C>,
}

impl Plan {
    /// `n` a power of 2, at most [`MAX_PIXELS`]; of another `n`, a plan
    /// that leaves every array as it is.
    pub fn new(n: usize) -> Self {
        let n = if n.is_power_of_two() && n <= MAX_PIXELS {
            n
        } else {
            0
        };
        let tw = (0..n / 2)
            .map(|k| {
                let a = -2.0 * std::f64::consts::PI * k as f64 / n as f64;
                C::new(a.cos() as f32, a.sin() as f32)
            })
            .collect::<Vec<C>>();
        let tw_inv = tw.iter().map(|t| t.conj()).collect();
        Plan { n, tw, tw_inv }
    }

    /// `a` transformed in place; left as it is unless it is `n` long.
    pub fn run(&self, a: &mut [C], inverse: bool) {
        let n = self.n;
        if n == 0 || a.len() != n {
            return;
        }
        let mut j = 0;
        for i in 1..n {
            let mut bit = n >> 1;
            while j & bit != 0 {
                j ^= bit;
                bit >>= 1;
            }
            j |= bit;
            if i < j {
                a.swap(i, j);
            }
        }
        let tw = if inverse { &self.tw_inv } else { &self.tw };
        let mut len = 2;
        while len <= n {
            let half = len / 2;
            let step = n / len;
            for block in a.chunks_exact_mut(len) {
                let (lo, hi) = block.split_at_mut(half);
                for ((u, v), &t) in lo
                    .iter_mut()
                    .zip(hi.iter_mut())
                    .zip(tw.iter().step_by(step))
                {
                    let (a, b) = (*u, *v * t);
                    *u = a + b;
                    *v = a - b;
                }
            }
            len <<= 1;
        }
        if inverse {
            let s = 1.0 / n as f32;
            for v in a.iter_mut() {
                v.re *= s;
                v.im *= s;
            }
        }
    }
}

/// Whether an array of `len` holds a `w x h` one the transforms take: both
/// powers of 2.
pub fn ready(len: usize, w: usize, h: usize) -> bool {
    w.is_power_of_two()
        && h.is_power_of_two()
        && w.checked_mul(h).is_some_and(|n| n <= len.min(MAX_PIXELS))
}

/// In-place 2-D transform of a row-major `w x h` array (both powers of 2).
/// An array that is not [`ready`] is left as it is.
pub fn fft2(a: &mut [C], w: usize, h: usize, inverse: bool) {
    fft2_part(a, w, h, inverse, |_| true, |_| true);
}

/// [`fft2`], skipping the rows `row` says are all zero (their transform is
/// zero) and leaving untransformed the columns `col` says are not wanted;
/// the columns wanted come out as [`fft2`] makes them.
pub fn fft2_part(
    a: &mut [C],
    w: usize,
    h: usize,
    inverse: bool,
    row: impl Fn(usize) -> bool + Sync,
    col: impl Fn(usize) -> bool + Sync,
) {
    if !ready(a.len(), w, h) {
        return;
    }
    let pw = Plan::new(w);
    super::par::rows(a, w, |y, r| {
        if row(y) {
            pw.run(r, inverse);
        }
    });
    // Columns as the rows of the transpose, a block at a time each way.
    const B: usize = 16;
    let ph = Plan::new(h);
    let mut t = vec![C::default(); w * h];
    for y0 in (0..h).step_by(B) {
        for x in 0..w {
            for y in y0..(y0 + B).min(h) {
                t[x * h + y] = a[y * w + x];
            }
        }
    }
    super::par::rows(&mut t, h, |x, c| {
        if col(x) {
            ph.run(c, inverse);
        }
    });
    for x0 in (0..w).step_by(B) {
        let xs: Vec<usize> = (x0..(x0 + B).min(w)).filter(|&x| col(x)).collect();
        for y in 0..h {
            for &x in &xs {
                a[y * w + x] = t[x * h + y];
            }
        }
    }
}

/// Cyclic cross-correlation of two real `n x n` arrays:
/// `out[d] = sum_i f[i + d] * g[i]`. Zeros, as many as `f` has, when either
/// is not [`ready`].
pub fn xcorr(f: &[f32], g: &[f32], n: usize) -> Vec<f32> {
    if !ready(f.len(), n, n) || !ready(g.len(), n, n) {
        return vec![0.0; f.len()];
    }
    let mut a: Vec<C> = f.iter().map(|&v| C::new(v, 0.0)).collect();
    let mut b: Vec<C> = g.iter().map(|&v| C::new(v, 0.0)).collect();
    fft2(&mut a, n, n, false);
    fft2(&mut b, n, n, false);
    for (x, y) in a.iter_mut().zip(&b) {
        *x = *x * y.conj();
    }
    fft2(&mut a, n, n, true);
    a.iter().map(|c| c.re).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_naive() {
        let n = 16;
        let x: Vec<C> = (0..n)
            .map(|i| C::new((i * 7 % 5) as f32, (i % 3) as f32))
            .collect();
        let mut y = x.clone();
        Plan::new(n).run(&mut y, false);
        for (k, yk) in y.iter().enumerate() {
            let mut s = C::default();
            for (j, xj) in x.iter().enumerate() {
                let a = -2.0 * std::f32::consts::PI * (j * k) as f32 / n as f32;
                s = s + *xj * C::new(a.cos(), a.sin());
            }
            assert!((s.re - yk.re).abs() < 1e-3 && (s.im - yk.im).abs() < 1e-3);
        }
        Plan::new(n).run(&mut y, true);
        for (a, b) in x.iter().zip(&y) {
            assert!((a.re - b.re).abs() < 1e-4 && (a.im - b.im).abs() < 1e-4);
        }
    }

    #[test]
    fn xcorr_finds_shift() {
        let n = 8;
        let g: Vec<f32> = (0..n * n)
            .map(|i| ((i * 37 + 11) % 13) as f32 - 6.0)
            .collect();
        // f[i + d] = g[i] with d = (3, 5)
        let mut f = vec![0f32; n * n];
        for y in 0..n {
            for x in 0..n {
                f[((y + 5) % n) * n + (x + 3) % n] = g[y * n + x];
            }
        }
        let c = xcorr(&f, &g, n);
        let best = (0..n * n).max_by(|&a, &b| c[a].total_cmp(&c[b])).unwrap();
        assert_eq!((best % n, best / n), (3, 5));
    }

    /// The 2-D transform as it was: rows, then each column on its own.
    fn fft2_one_at_a_time(a: &mut [C], w: usize, h: usize, inverse: bool) {
        let pw = Plan::new(w);
        for row in a.chunks_exact_mut(w) {
            pw.run(row, inverse);
        }
        let ph = Plan::new(h);
        let mut col = vec![C::default(); h];
        for x in 0..w {
            for y in 0..h {
                col[y] = a[y * w + x];
            }
            ph.run(&mut col, inverse);
            for y in 0..h {
                a[y * w + x] = col[y];
            }
        }
    }

    fn bits(a: &[C]) -> Vec<(u32, u32)> {
        a.iter().map(|c| (c.re.to_bits(), c.im.to_bits())).collect()
    }

    #[test]
    fn fft2_is_the_same_as_one_column_at_a_time() {
        // Big enough to run on threads; the bottom half padding, as the
        // reader's autocorrelation has.
        let (w, h) = (512, 256);
        let mut a: Vec<C> = (0..w * h)
            .map(|i| {
                let v = if i / w < h / 2 {
                    ((i * 7919) % 251) as f32 / 25.0 - 5.0
                } else {
                    0.0
                };
                C::new(v, 0.0)
            })
            .collect();
        for inverse in [false, true] {
            let mut want = a.clone();
            fft2_one_at_a_time(&mut want, w, h, inverse);
            let mut got = a.clone();
            fft2(&mut got, w, h, inverse);
            assert_eq!(bits(&got), bits(&want));
            // Padding rows skipped; only the edge columns wanted.
            let mut part = a.clone();
            let keep = |x: usize| x <= 40 || x >= w - 40;
            fft2_part(&mut part, w, h, inverse, |y| inverse || y < h / 2, keep);
            for y in 0..h {
                for x in (0..w).filter(|&x| keep(x)) {
                    let (p, q) = (part[y * w + x], want[y * w + x]);
                    // Skipped zero rows may leave +0 where the transform
                    // makes -0; equal as numbers.
                    assert!(p.re == q.re && p.im == q.im, "{x}, {y}");
                }
            }
            a = want;
        }
    }

    #[test]
    fn other_shapes_are_left_as_they_are() {
        let a: Vec<C> = (0..12).map(|i| C::new(i as f32, 1.0)).collect();
        for (w, h) in [
            (3, 4),
            (4, 3),
            (0, 4),
            (4, 0),
            (4, 4),
            (1 << 40, 1 << 40),
            (1 << 62, 4),
        ] {
            let mut b = a.clone();
            fft2(&mut b, w, h, false);
            assert_eq!(bits(&b), bits(&a), "{w} x {h}");
        }
        for n in [0, 3, 12, 1 << 62] {
            let mut b = a.clone();
            Plan::new(n).run(&mut b, true);
            assert_eq!(bits(&b), bits(&a), "{n}");
        }
        for len in [0, 3, 5] {
            let mut b = a[..len].to_vec();
            Plan::new(4).run(&mut b, false);
            assert_eq!(bits(&b), bits(&a[..len]));
        }
        assert_eq!(xcorr(&[1.0; 9], &[1.0; 9], 3), [0.0; 9]);
        assert_eq!(xcorr(&[1.0; 16], &[1.0; 4], 4), [0.0; 16]);
        assert_eq!(xcorr(&[1.0; 4], &[1.0; 16], 4), [0.0; 4]);
        assert_eq!(xcorr(&[1.0; 4], &[1.0; 4], 1 << 40), [0.0; 4]);
    }
}
