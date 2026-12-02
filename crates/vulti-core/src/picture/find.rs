//! Finding the art in an image: its frame line, and from it a sampler in
//! the art's own coordinates (0 to 1 across the picture).

use super::{D0, F0, FT};

/// Luminance, 0 to 255, at most 1600 pixels on the long side.
pub struct Gray {
    pub w: usize,
    pub h: usize,
    pub v: Vec<f32>,
}

const MAX_SIDE: usize = 1600;

impl Gray {
    pub fn from_rgba(rgba: &[u8], w: usize, h: usize) -> Gray {
        let k = w.max(h).div_ceil(MAX_SIDE).max(1);
        let (gw, gh) = (w / k, h / k);
        let mut v = vec![0f32; gw * gh];
        let n = (k * k) as f32;
        for gy in 0..gh {
            for gx in 0..gw {
                let mut sum = 0f32;
                for y in gy * k..gy * k + k {
                    for x in gx * k..gx * k + k {
                        let i = (y * w + x) * 4;
                        sum += 0.2126 * rgba[i] as f32
                            + 0.7152 * rgba[i + 1] as f32
                            + 0.0722 * rgba[i + 2] as f32;
                    }
                }
                v[gy * gw + gx] = sum / n;
            }
        }
        Gray { w: gw, h: gh, v }
    }

    fn at(&self, x: usize, y: usize) -> f32 {
        self.v[y * self.w + x]
    }

    /// Bilinear sample at pixel coordinates (pixel centres at +0.5).
    pub fn sample(&self, x: f32, y: f32) -> f32 {
        let x = (x - 0.5).clamp(0.0, (self.w - 1) as f32);
        let y = (y - 0.5).clamp(0.0, (self.h - 1) as f32);
        let (x0, y0) = (x.floor() as usize, y.floor() as usize);
        let (x1, y1) = ((x0 + 1).min(self.w - 1), (y0 + 1).min(self.h - 1));
        let (fx, fy) = (x - x0 as f32, y - y0 as f32);
        let a = self.at(x0, y0) * (1.0 - fx) + self.at(x1, y0) * fx;
        let b = self.at(x0, y1) * (1.0 - fx) + self.at(x1, y1) * fx;
        a * (1.0 - fy) + b * fy
    }
}

/// Reads "ink" (0 on the ground, about 1 on a data mark) at points in the
/// art's coordinates.
pub struct Sampler<'a> {
    gray: &'a Gray,
    ox: f32,
    oy: f32,
    sx: f32,
    sy: f32,
    ground: f32,
    scale: f32,
}

impl Sampler<'_> {
    pub fn ink(&self, u: f32, v: f32) -> f32 {
        (self
            .gray
            .sample(self.ox + u * self.sx, self.oy + v * self.sy)
            - self.ground)
            * self.scale
    }

    /// Mean ink over a small disc of radius `r` (art units): the centre and
    /// eight points around it.
    pub fn disc(&self, u: f32, v: f32, r: f32) -> f32 {
        let mut s = self.ink(u, v) * 2.0;
        for k in 0..8 {
            let a = k as f32 * std::f32::consts::FRAC_PI_4;
            s += self.ink(u + r * a.cos(), v + r * a.sin());
        }
        s / 10.0
    }
}

/// Peaks of the luminance histogram: what the ground may be. Six, as a
/// screenshot's bars and margins can outweigh a small picture's own ground.
fn grounds(g: &Gray) -> Vec<f32> {
    let mut hist = [0u32; 64];
    for &v in &g.v {
        hist[(v as usize / 4).min(63)] += 1;
    }
    let smooth: Vec<u32> = (0..64usize)
        .map(|i| hist[i.saturating_sub(1)] + 2 * hist[i] + hist[(i + 1).min(63)])
        .collect();
    let mut peaks: Vec<usize> = (0..64)
        .filter(|&i| {
            smooth[i] > 0
                && (i == 0 || smooth[i] >= smooth[i - 1])
                && (i == 63 || smooth[i] >= smooth[i + 1])
        })
        .collect();
    peaks.sort_by(|a, b| smooth[*b].cmp(&smooth[*a]));
    let mut out: Vec<usize> = Vec::new();
    for p in peaks {
        if out.iter().all(|&q| (q as i32 - p as i32).abs() >= 5) {
            out.push(p);
        }
        if out.len() == 6 {
            break;
        }
    }
    out.iter().map(|&b| b as f32 * 4.0 + 2.0).collect()
}

fn root(parent: &mut [u32], mut i: u32) -> u32 {
    while parent[i as usize] != i {
        parent[i as usize] = parent[parent[i as usize] as usize];
        i = parent[i as usize];
    }
    i
}

/// Hollow, roughly square shapes of ink that touch their bounding box all
/// round: frame candidates, largest first.
fn hollow_squares(g: &Gray, ground: f32) -> Vec<(usize, usize, usize, usize)> {
    let (w, h) = (g.w, g.h);
    let ink: Vec<bool> = g.v.iter().map(|&v| (v - ground).abs() > 38.0).collect();
    let mut parent: Vec<u32> = (0..(w * h) as u32).collect();
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            if !ink[i] {
                continue;
            }
            if x > 0 && ink[i - 1] {
                let (a, b) = (
                    root(&mut parent, i as u32),
                    root(&mut parent, (i - 1) as u32),
                );
                if a != b {
                    parent[a.max(b) as usize] = a.min(b);
                }
            }
            if y > 0 && ink[i - w] {
                let (a, b) = (
                    root(&mut parent, i as u32),
                    root(&mut parent, (i - w) as u32),
                );
                if a != b {
                    parent[a.max(b) as usize] = a.min(b);
                }
            }
        }
    }
    use std::collections::HashMap;
    let mut boxes: HashMap<u32, (usize, usize, usize, usize, usize)> = HashMap::new();
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            if !ink[i] {
                continue;
            }
            let r = root(&mut parent, i as u32);
            let e = boxes.entry(r).or_insert((x, y, x, y, 0));
            e.0 = e.0.min(x);
            e.1 = e.1.min(y);
            e.2 = e.2.max(x);
            e.3 = e.3.max(y);
            e.4 += 1;
        }
    }
    let mut out: Vec<(usize, usize, usize, usize)> = boxes
        .into_iter()
        .filter_map(|(r, (x0, y0, x1, y1, n))| {
            let (bw, bh) = (x1 - x0 + 1, y1 - y0 + 1);
            if bw < 64 || bh < 64 {
                return None;
            }
            let aspect = bw as f32 / bh as f32;
            if !(0.8..=1.25).contains(&aspect) || n as f32 > 0.25 * (bw * bh) as f32 {
                return None;
            }
            // Ink along each side, within a band of the box's edge.
            let band_x = (bw / 40).max(2);
            let band_y = (bh / 40).max(2);
            let mut sides = [0usize; 4];
            let steps = 48;
            for k in 0..steps {
                let x = x0 + (bw - 1) * (2 * k + 1) / (2 * steps);
                let y = y0 + (bh - 1) * (2 * k + 1) / (2 * steps);
                let hit = |xx: usize, yy: usize| ink[yy * w + xx];
                if (y0..y0 + band_y).any(|yy| hit(x, yy)) {
                    sides[0] += 1;
                }
                if (y1 + 1 - band_y..=y1).any(|yy| hit(x, yy)) {
                    sides[1] += 1;
                }
                if (x0..x0 + band_x).any(|xx| hit(xx, y)) {
                    sides[2] += 1;
                }
                if (x1 + 1 - band_x..=x1).any(|xx| hit(xx, y)) {
                    sides[3] += 1;
                }
            }
            let _ = r;
            sides
                .iter()
                .all(|&s| s * 10 >= steps * 9)
                .then_some((x0, y0, x1, y1))
        })
        .collect();
    out.sort_by_key(|b| std::cmp::Reverse((b.2 - b.0) * (b.3 - b.1)));
    out.dedup();
    out.truncate(3);
    out
}

/// Samplers for every frame found, best guesses first.
pub fn frames(g: &Gray) -> Vec<Sampler<'_>> {
    let mut out = Vec::new();
    let mut seen: Vec<(usize, usize, usize, usize)> = Vec::new();
    for ground in grounds(g) {
        for b in hollow_squares(g, ground) {
            if seen.iter().any(|s| {
                s.0.abs_diff(b.0) + s.1.abs_diff(b.1) + s.2.abs_diff(b.2) + s.3.abs_diff(b.3) < 4
            }) {
                continue;
            }
            seen.push(b);
            let sx = (b.2 + 1 - b.0) as f32 / (1.0 - 2.0 * F0);
            let sy = (b.3 + 1 - b.1) as f32 / (1.0 - 2.0 * F0);
            let mut s = Sampler {
                gray: g,
                ox: b.0 as f32 - F0 * sx,
                oy: b.1 as f32 - F0 * sy,
                sx,
                sy,
                ground: 0.0,
                scale: 1.0,
            };
            // The ground from the mat inside the frame; the ink scale from
            // the frame line itself.
            let mut mat = Vec::new();
            let mut line = 0f32;
            let mid = (F0 + FT + D0) / 2.0;
            let on = F0 + FT / 2.0;
            for k in 0..64 {
                let t = 0.1 + 0.8 * k as f32 / 63.0;
                for (u, v) in [(t, mid), (t, 1.0 - mid), (mid, t), (1.0 - mid, t)] {
                    mat.push(s.ink(u, v));
                }
                for (u, v) in [(t, on), (t, 1.0 - on), (on, t), (1.0 - on, t)] {
                    line += s.ink(u, v);
                }
            }
            mat.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            let ground = mat[mat.len() / 2];
            let contrast = line / 256.0 - ground;
            if contrast.abs() < 30.0 {
                continue;
            }
            s.ground = ground;
            s.scale = 1.0 / contrast;
            out.push(s);
        }
    }
    out
}
