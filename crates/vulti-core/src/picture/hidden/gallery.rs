//! The gallery: generated pictures to hide a key in, for a user who has no
//! photo of their own, or whose photo is too dark or busy to survive a
//! print. Every picture has detail everywhere at the scales the mark uses,
//! mid tones (no deep shadows, no blown highlights), and no text or logo.
//! Picture `i` is always the same picture.

use super::image::Gray;
use crate::picture::Rng;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Style {
    Watercolour,
    Landscape,
    Mosaic,
    Cubist,
    Pointillist,
    Marble,
}

pub const STYLES: [Style; 6] = [
    Style::Watercolour,
    Style::Landscape,
    Style::Mosaic,
    Style::Cubist,
    Style::Pointillist,
    Style::Marble,
];

/// Pictures in the gallery: six of each style.
pub const GALLERY: usize = 36;

impl Style {
    pub fn name(self) -> &'static str {
        match self {
            Style::Watercolour => "Watercolour",
            Style::Landscape => "Landscape",
            Style::Mosaic => "Mosaic",
            Style::Cubist => "Cubist",
            Style::Pointillist => "Pointillist",
            Style::Marble => "Marble",
        }
    }
}

/// The style of gallery picture `index`.
pub fn style_of(index: usize) -> Style {
    STYLES[index % STYLES.len()]
}

/// Gallery picture `index` (0..[`GALLERY`]) as `w x h` RGBA.
pub fn gallery(index: usize, w: usize, h: usize) -> Vec<u8> {
    render(style_of(index), 0x5eed_0000 + index as u64, w, h)
}

type Rgbf = [f32; 3];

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

/// `n` colours around a random hue, mid lightness.
fn palette(rng: &mut Rng, n: usize) -> Vec<Rgbf> {
    let h0 = rng.range(0.0, 360.0);
    let spread = rng.range(18.0, 40.0);
    let scheme = rng.below(3);
    (0..n)
        .map(|k| {
            let h = match scheme {
                0 => h0 + k as f32 * spread,
                1 => h0 + if k % 2 == 0 { 0.0 } else { 180.0 } + k as f32 * 8.0,
                _ => h0 + k as f32 * 120.0 / n as f32 * 1.5,
            };
            hsl(h, rng.range(0.35, 0.7), rng.range(0.32, 0.72))
        })
        .collect()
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

    /// Multiply in a fine texture (paper, canvas, foliage) of strength `k`.
    fn texture(&mut self, scale: f32, k: f32, seed: u64) {
        let t = Gray::fbm(self.w, self.h, scale, 3, seed);
        for (c, v) in self.px.iter_mut().zip(&t.px) {
            *c = shade(*c, 1.0 + k * v);
        }
    }

    fn disc(&mut self, cx: f32, cy: f32, r: f32, c: Rgbf, alpha: f32) {
        let (x0, x1) = (
            (cx - r).max(0.0) as usize,
            ((cx + r + 1.0) as usize).min(self.w),
        );
        let (y0, y1) = (
            (cy - r).max(0.0) as usize,
            ((cy + r + 1.0) as usize).min(self.h),
        );
        for y in y0..y1 {
            for x in x0..x1 {
                let d = ((x as f32 - cx).powi(2) + (y as f32 - cy).powi(2)).sqrt();
                let a = alpha * (1.0 - smooth(r - 1.0, r + 0.5, d));
                if a > 0.0 {
                    let i = y * self.w + x;
                    self.px[i] = mix(self.px[i], c, a);
                }
            }
        }
    }

    /// A filled convex polygon with a light-to-dark shading across it.
    fn polygon(&mut self, pts: &[(f32, f32)], c: Rgbf, alpha: f32, dir: (f32, f32)) {
        let minx = pts.iter().map(|p| p.0).fold(f32::MAX, f32::min).max(0.0) as usize;
        let maxx = (pts.iter().map(|p| p.0).fold(f32::MIN, f32::max) as usize + 1).min(self.w);
        let miny = pts.iter().map(|p| p.1).fold(f32::MAX, f32::min).max(0.0) as usize;
        let maxy = (pts.iter().map(|p| p.1).fold(f32::MIN, f32::max) as usize + 1).min(self.h);
        let n = pts.len();
        let area: f32 = (0..n)
            .map(|i| {
                let (a, b) = (pts[i], pts[(i + 1) % n]);
                a.0 * b.1 - b.0 * a.1
            })
            .sum();
        let sgn = area.signum();
        let span = ((maxx - minx).max(maxy - miny)).max(1) as f32;
        for y in miny..maxy {
            for x in minx..maxx {
                let (px, py) = (x as f32, y as f32);
                // distance inside the polygon (to its nearest edge)
                let mut inside = f32::MAX;
                for i in 0..n {
                    let (a, b) = (pts[i], pts[(i + 1) % n]);
                    let (ex, ey) = (b.0 - a.0, b.1 - a.1);
                    let l = (ex * ex + ey * ey).sqrt().max(1e-6);
                    let d = sgn * (ex * (py - a.1) - ey * (px - a.0)) / l;
                    inside = inside.min(d);
                }
                if inside <= 0.0 {
                    continue;
                }
                let t = ((px - minx as f32) * dir.0 + (py - miny as f32) * dir.1) / span;
                let col = shade(c, 1.15 - 0.35 * t);
                let edge = if inside < 2.5 { 0.55 } else { 1.0 };
                let i = y * self.w + x;
                self.px[i] = mix(self.px[i], shade(col, edge), alpha);
            }
        }
    }
}

pub fn render(style: Style, seed: u64, w: usize, h: usize) -> Vec<u8> {
    let mut rng = Rng::new(seed);
    let s = w.max(h) as f32 / 2048.0;
    let c = match style {
        Style::Watercolour => watercolour(&mut rng, w, h, s, seed),
        Style::Landscape => landscape(&mut rng, w, h, s, seed),
        Style::Mosaic => mosaic(&mut rng, w, h, s, seed),
        Style::Cubist => cubist(&mut rng, w, h, s, seed),
        Style::Pointillist => pointillist(&mut rng, w, h, s, seed),
        Style::Marble => marble(&mut rng, w, h, s, seed),
    };
    c.rgba()
}

/// Soft washes in bands, darker where a wash dries at its edge, on paper.
fn watercolour(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64) -> Canvas {
    let pal = palette(rng, 4);
    let paper = hsl(rng.range(30.0, 60.0), 0.25, 0.86);
    let f = Gray::fbm(w, h, 260.0 * s, 4, seed ^ 1);
    let g = Gray::fbm(w, h, 140.0 * s, 3, seed ^ 2);
    let mut c = Canvas::new(w, h, paper);
    for i in 0..w * h {
        let v = f.px[i] * 0.9 + 0.4 * g.px[i];
        let band = ((v + 2.0) * 1.3).max(0.0);
        let k = (band as usize).min(pal.len() - 1);
        let fr = band.fract();
        let mut col = pal[k];
        // the wash pools and darkens at its edge
        if fr > 0.85 {
            col = shade(col, 0.82);
        }
        let wet = smooth(-1.6, 0.4, g.px[i]);
        c.px[i] = mix(paper, col, 0.45 + 0.5 * wet);
    }
    c.texture(3.0 * s, 0.05, seed ^ 3);
    c.texture(18.0 * s, 0.06, seed ^ 4);
    c
}

/// Ridges in layers, nearer ones darker and more textured, under a sky.
fn landscape(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64) -> Canvas {
    let dusk = rng.chance(0.4);
    let (top, bottom) = if dusk {
        (
            hsl(rng.range(250.0, 290.0), 0.4, 0.45),
            hsl(rng.range(15.0, 40.0), 0.7, 0.72),
        )
    } else {
        (
            hsl(rng.range(200.0, 225.0), 0.55, 0.55),
            hsl(rng.range(190.0, 210.0), 0.35, 0.82),
        )
    };
    let land = rng.range(70.0, 150.0);
    let mut c = Canvas::new(w, h, top);
    let clouds = Gray::fbm(w, h, 220.0 * s, 4, seed ^ 5);
    for y in 0..h {
        let t = y as f32 / h as f32;
        for x in 0..w {
            let i = y * w + x;
            let sky = mix(top, bottom, t * 1.3);
            c.px[i] = mix(
                sky,
                [0.95, 0.95, 0.97],
                0.35 * smooth(0.2, 1.4, clouds.px[i]),
            );
        }
    }
    let (sx, sy, sr) = (
        rng.range(0.2, 0.8) * w as f32,
        rng.range(0.15, 0.35) * h as f32,
        70.0 * s,
    );
    c.disc(sx, sy, sr, mix(bottom, [1.0, 0.95, 0.8], 0.6), 0.85);
    let layers = 5;
    for k in 0..layers {
        let ridge = Gray::fbm(w, 1, rng.range(250.0, 500.0) * s, 4, seed ^ (10 + k as u64));
        let base = h as f32 * (0.38 + 0.11 * k as f32);
        let amp = h as f32 * rng.range(0.05, 0.12);
        let col = hsl(
            land + k as f32 * 6.0,
            0.35 + 0.06 * k as f32,
            0.62 - 0.08 * k as f32,
        );
        let haze = 0.55 - 0.12 * k as f32;
        let tex = Gray::fbm(w, h, (6.0 + 3.0 * k as f32) * s, 3, seed ^ (20 + k as u64));
        for x in 0..w {
            let top_y = (base - amp * ridge.px[x]).max(0.0) as usize;
            for y in top_y.min(h)..h {
                let i = y * w + x;
                let depth = (y - top_y) as f32 / h as f32;
                let col = shade(col, 1.0 - 0.5 * depth + 0.12 * tex.px[i]);
                c.px[i] = mix(col, top, haze.max(0.0));
            }
        }
    }
    c.texture(2.5 * s, 0.03, seed ^ 6);
    c
}

/// Stone or glass cells with grout between them.
fn mosaic(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64) -> Canvas {
    let pal = palette(rng, 5);
    let cell = rng.range(48.0, 90.0) * s;
    let gw = (w as f32 / cell) as usize + 2;
    let gh = (h as f32 / cell) as usize + 2;
    let pts: Vec<(f32, f32, Rgbf)> = (0..gw * gh)
        .map(|i| {
            let (gx, gy) = ((i % gw) as f32, (i / gw) as f32);
            let col = shade(pal[rng.below(pal.len())], rng.range(0.8, 1.15));
            (
                (gx + rng.range(0.1, 0.9)) * cell,
                (gy + rng.range(0.1, 0.9)) * cell,
                col,
            )
        })
        .collect();
    let grout = hsl(rng.range(0.0, 360.0), 0.08, 0.45);
    let shine = Gray::fbm(w, h, 30.0 * s, 3, seed ^ 7);
    let mut c = Canvas::new(w, h, grout);
    for y in 0..h {
        for x in 0..w {
            let (cx, cy) = ((x as f32 / cell) as i64, (y as f32 / cell) as i64);
            let (mut d1, mut d2, mut best) = (f32::MAX, f32::MAX, [0.0; 3]);
            for j in -1..=1 {
                for i in -1..=1 {
                    let (gx, gy) = (cx + i, cy + j);
                    if gx < 0 || gy < 0 || gx as usize >= gw || gy as usize >= gh {
                        continue;
                    }
                    let p = pts[gy as usize * gw + gx as usize];
                    let d = ((x as f32 - p.0).powi(2) + (y as f32 - p.1).powi(2)).sqrt();
                    if d < d1 {
                        d2 = d1;
                        d1 = d;
                        best = p.2;
                    } else if d < d2 {
                        d2 = d;
                    }
                }
            }
            let i = y * w + x;
            c.px[i] = if d2 - d1 < 4.0 * s {
                grout
            } else {
                shade(best, 1.0 + 0.08 * shine.px[i] - 0.15 * (d1 / cell))
            };
        }
    }
    c.texture(2.0 * s, 0.04, seed ^ 8);
    c
}

/// Overlapping planes, each shaded, outlined, half see-through.
fn cubist(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64) -> Canvas {
    let pal = palette(rng, 5);
    let mut c = Canvas::new(w, h, shade(pal[0], 1.1));
    let ground = Gray::fbm(w, h, 300.0 * s, 3, seed ^ 9);
    for i in 0..w * h {
        c.px[i] = mix(pal[0], pal[1], 0.5 + 0.3 * ground.px[i]);
    }
    let (wf, hf) = (w as f32, h as f32);
    for _ in 0..70 {
        let (cx, cy) = (rng.range(0.0, wf), rng.range(0.0, hf));
        let r = rng.range(120.0, 420.0) * s;
        let sides = 3 + rng.below(3);
        let a0 = rng.range(0.0, 6.283);
        let mut pts: Vec<(f32, f32)> = (0..sides)
            .map(|k| {
                let a = a0 + k as f32 * 6.283 / sides as f32 + rng.range(-0.3, 0.3);
                let rr = r * rng.range(0.6, 1.0);
                (cx + rr * a.cos(), cy + rr * a.sin())
            })
            .collect();
        pts.sort_by(|p, q| {
            (p.1 - cy)
                .atan2(p.0 - cx)
                .total_cmp(&(q.1 - cy).atan2(q.0 - cx))
        });
        let a = rng.range(0.0, 6.283);
        c.polygon(
            &pts,
            pal[rng.below(pal.len())],
            rng.range(0.45, 0.75),
            (a.cos(), a.sin()),
        );
    }
    c.texture(4.0 * s, 0.06, seed ^ 10);
    c
}

/// Dabs of colour over a soft scene.
fn pointillist(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64) -> Canvas {
    let pal = palette(rng, 4);
    let f = Gray::fbm(w, h, 350.0 * s, 3, seed ^ 11);
    let mut c = Canvas::new(w, h, [0.9, 0.88, 0.84]);
    for i in 0..w * h {
        let t = (0.5 + 0.3 * f.px[i]).clamp(0.0, 1.0);
        c.px[i] = mix(pal[0], pal[1], t);
    }
    let base = c.px.clone();
    let dots = (w * h) as f32 / (40.0 * s * s);
    for _ in 0..dots as usize {
        let (x, y) = (rng.range(0.0, w as f32), rng.range(0.0, h as f32));
        let i = (y as usize).min(h - 1) * w + (x as usize).min(w - 1);
        let col = if rng.chance(0.3) {
            pal[2 + rng.below(2)]
        } else {
            shade(base[i], rng.range(0.75, 1.25))
        };
        c.disc(x, y, rng.range(3.0, 6.0) * s, col, 0.9);
    }
    c
}

/// Veined stone.
fn marble(rng: &mut Rng, w: usize, h: usize, s: f32, seed: u64) -> Canvas {
    let hue = rng.range(0.0, 360.0);
    let (light, dark) = (
        hsl(hue, rng.range(0.08, 0.25), 0.74),
        hsl(hue, rng.range(0.1, 0.3), 0.58),
    );
    let vein = if rng.chance(0.5) {
        hsl(rng.range(35.0, 50.0), 0.45, 0.5)
    } else {
        hsl(hue, 0.2, 0.35)
    };
    let turb = Gray::fbm(w, h, 420.0 * s, 5, seed ^ 12);
    let cloud = Gray::fbm(w, h, 160.0 * s, 4, seed ^ 13);
    let a = rng.range(2.5, 4.5);
    let ang = rng.range(0.0, 3.14);
    let (fx, fy) = (ang.cos() * 7.0 / w as f32, ang.sin() * 7.0 / h as f32);
    let mut c = Canvas::new(w, h, light);
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            let v = ((x as f32 * fx + y as f32 * fy) * 6.283 + a * turb.px[i]).sin();
            let base = mix(light, dark, 0.45 + 0.3 * cloud.px[i]);
            let line = 1.0 - smooth(0.0, 0.08, v.abs());
            let halo = 1.0 - smooth(0.0, 0.35, v.abs());
            c.px[i] = mix(mix(base, dark, 0.3 * halo), vein, 0.8 * line);
        }
    }
    c.texture(3.0 * s, 0.04, seed ^ 14);
    c
}
