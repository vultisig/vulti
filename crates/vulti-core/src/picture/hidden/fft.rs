//! A radix-2 complex FFT, one and two dimensions.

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
}

impl Plan {
    pub fn new(n: usize) -> Self {
        assert!(n.is_power_of_two());
        let tw = (0..n / 2)
            .map(|k| {
                let a = -2.0 * std::f64::consts::PI * k as f64 / n as f64;
                C::new(a.cos() as f32, a.sin() as f32)
            })
            .collect();
        Plan { n, tw }
    }

    pub fn run(&self, a: &mut [C], inverse: bool) {
        let n = self.n;
        debug_assert_eq!(a.len(), n);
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
        let mut len = 2;
        while len <= n {
            let half = len / 2;
            let step = n / len;
            for start in (0..n).step_by(len) {
                for k in 0..half {
                    let t = self.tw[k * step];
                    let t = if inverse { t.conj() } else { t };
                    let u = a[start + k];
                    let v = a[start + k + half] * t;
                    a[start + k] = u + v;
                    a[start + k + half] = u - v;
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

/// In-place 2-D transform of a row-major `w x h` array (both powers of 2).
pub fn fft2(a: &mut [C], w: usize, h: usize, inverse: bool) {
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

/// Cyclic cross-correlation of two real `n x n` arrays:
/// `out[d] = sum_i f[i + d] * g[i]`.
pub fn xcorr(f: &[f32], g: &[f32], n: usize) -> Vec<f32> {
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
}
