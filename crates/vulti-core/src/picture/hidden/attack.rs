//! Simulated damage: what a picture key goes through before it is
//! uploaded again. Used to check a picture before it is saved, and to
//! measure.

use super::image::Gray;
use crate::picture::Rng;

/// JPEG at quality `q` (luminance only, 8x8 DCT, the standard table).
pub fn jpeg(g: &Gray, q: u32) -> Gray {
    const T: [f32; 64] = [
        16., 11., 10., 16., 24., 40., 51., 61., 12., 12., 14., 19., 26., 58., 60., 55., 14., 13.,
        16., 24., 40., 57., 69., 56., 14., 17., 22., 29., 51., 87., 80., 62., 18., 22., 37., 56.,
        68., 109., 103., 77., 24., 35., 55., 64., 81., 104., 113., 92., 49., 64., 78., 87., 103.,
        121., 120., 101., 72., 92., 95., 98., 112., 100., 103., 99.,
    ];
    let q = q.clamp(1, 100) as f32;
    let scale = if q < 50.0 {
        5000.0 / q
    } else {
        200.0 - 2.0 * q
    };
    let qt: Vec<f32> = T
        .iter()
        .map(|t| ((t * scale + 50.0) / 100.0).floor().clamp(1.0, 255.0))
        .collect();
    let mut c = [[0f32; 8]; 8];
    for (x, row) in c.iter_mut().enumerate() {
        for (u, v) in row.iter_mut().enumerate() {
            let a = if u == 0 {
                (1.0f32 / 8.0).sqrt()
            } else {
                (2.0f32 / 8.0).sqrt()
            };
            *v = a * (((2 * x + 1) * u) as f32 * std::f32::consts::PI / 16.0).cos();
        }
    }
    let mut out = g.clone();
    for by in (0..g.h).step_by(8) {
        for bx in (0..g.w).step_by(8) {
            let mut b = [[0f32; 8]; 8];
            for (y, row) in b.iter_mut().enumerate() {
                for (x, v) in row.iter_mut().enumerate() {
                    *v = g.get((bx + x).min(g.w - 1), (by + y).min(g.h - 1)) * 255.0 - 128.0;
                }
            }
            // rows, then columns
            let mut t = [[0f32; 8]; 8];
            for y in 0..8 {
                for u in 0..8 {
                    t[y][u] = (0..8).map(|x| c[x][u] * b[y][x]).sum();
                }
            }
            let mut f = [[0f32; 8]; 8];
            for v in 0..8 {
                for u in 0..8 {
                    let s: f32 = (0..8).map(|y| c[y][v] * t[y][u]).sum();
                    let qq = qt[v * 8 + u];
                    f[v][u] = (s / qq).round() * qq;
                }
            }
            for y in 0..8 {
                for u in 0..8 {
                    t[y][u] = (0..8).map(|v| c[y][v] * f[v][u]).sum();
                }
            }
            for y in 0..8 {
                for x in 0..8 {
                    let (xx, yy) = (bx + x, by + y);
                    if xx < g.w && yy < g.h {
                        let s: f32 = (0..8).map(|u| c[x][u] * t[y][u]).sum();
                        out.px[yy * g.w + xx] = ((s + 128.0).round().clamp(0.0, 255.0)) / 255.0;
                    }
                }
            }
        }
    }
    out
}

fn gauss(rng: &mut Rng) -> f32 {
    let u1 = rng.f().max(1e-7);
    let u2 = rng.f();
    (-2.0 * u1.ln()).sqrt() * (2.0 * std::f32::consts::PI * u2).cos()
}

pub fn noise(g: &Gray, sigma: f32, seed: u64) -> Gray {
    let mut rng = Rng::new(seed);
    g.map(|v| v + sigma * gauss(&mut rng))
}

pub fn quantize(g: &Gray) -> Gray {
    g.map(|v| (v.clamp(0.0, 1.0) * 255.0).round() / 255.0)
}

/// Resized so the long side is `long`.
pub fn shrink(g: &Gray, long: usize) -> Gray {
    let f = long as f32 / g.w.max(g.h) as f32;
    g.resize(
        ((g.w as f32 * f).round() as usize).max(1),
        ((g.h as f32 * f).round() as usize).max(1),
    )
}

/// A phone screenshot: the picture fitted to a 1170-px-wide screen, with
/// the app's chrome above and below.
pub fn screenshot(g: &Gray) -> Gray {
    let (sw, sh) = (1170usize, 2532usize);
    let f = sw as f32 / g.w as f32;
    // at least a line of it, however wide, unless there is no picture
    let ph = ((g.h as f32 * f).round() as usize).clamp(1, sh - 600);
    let pic = g.resize(sw, if g.px.is_empty() { 0 } else { ph });
    let mut out = Gray::new(sw, sh, 0.97);
    let top = 420;
    for y in 0..pic.h {
        out.px[(top + y) * sw..(top + y + 1) * sw].copy_from_slice(&pic.px[y * sw..(y + 1) * sw]);
    }
    // status bar and buttons: dark blocks
    let mut rng = Rng::new(3);
    for _ in 0..40 {
        let (x, y) = (rng.below(sw - 60), rng.below(140));
        for yy in y..y + 20 {
            for xx in x..x + 40 {
                out.px[yy * sw + xx] = 0.1;
            }
        }
    }
    quantize(&out)
}

/// Error-diffusion halftone (an inkjet): 0 ink, 1 paper.
fn halftone_fs(g: &Gray) -> Gray {
    let mut a = g.px.clone();
    let (w, h) = (g.w, g.h);
    let mut out = Gray::new(w, h, 0.0);
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            let v = if a[i] >= 0.5 { 1.0 } else { 0.0 };
            let e = a[i] - v;
            out.px[i] = v;
            if x + 1 < w {
                a[i + 1] += e * 7.0 / 16.0;
            }
            if y + 1 < h {
                if x > 0 {
                    a[i + w - 1] += e * 3.0 / 16.0;
                }
                a[i + w] += e * 5.0 / 16.0;
                if x + 1 < w {
                    a[i + w + 1] += e / 16.0;
                }
            }
        }
    }
    out
}

/// Clustered-dot halftone in `k x k` cells (a laser printer).
fn halftone_cluster(g: &Gray, k: usize) -> Gray {
    let c = (k as f32 - 1.0) / 2.0;
    let mut order: Vec<(f32, usize)> = (0..k * k)
        .map(|i| {
            let (x, y) = ((i % k) as f32, (i / k) as f32);
            ((x - c).hypot(y - c), i)
        })
        .collect();
    order.sort_by(|a, b| a.0.total_cmp(&b.0));
    let mut thr = vec![0f32; k * k];
    for (rank, &(_, i)) in order.iter().enumerate() {
        thr[i] = 1.0 - (rank as f32 + 0.5) / (k * k) as f32;
    }
    let mut out = g.clone();
    for y in 0..g.h {
        for x in 0..g.w {
            let t = thr[(y % k) * k + x % k];
            out.px[y * g.w + x] = if g.get(x, y) > t { 1.0 } else { 0.0 };
        }
    }
    out
}

#[derive(Clone, Copy, Debug)]
pub enum Printer {
    Inkjet,
    Laser,
}

type M3 = [[f64; 3]; 3];

fn mul(a: &M3, b: &M3) -> M3 {
    let mut o = [[0f64; 3]; 3];
    for i in 0..3 {
        for j in 0..3 {
            o[i][j] = (0..3).map(|k| a[i][k] * b[k][j]).sum();
        }
    }
    o
}

fn inv(m: &M3) -> M3 {
    let d = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
        - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
        + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    let mut o = [[0f64; 3]; 3];
    for i in 0..3 {
        for j in 0..3 {
            let (a, b) = ((j + 1) % 3, (j + 2) % 3);
            let (c, e) = ((i + 1) % 3, (i + 2) % 3);
            o[i][j] = (m[a][c] * m[b][e] - m[a][e] * m[b][c]) / d;
        }
    }
    o
}

/// The picture printed (about 6 in on its long side) and photographed
/// with a phone: tone loss, halftone, ink spread, paper texture; then the
/// camera: `span` pixels across, `tilt` keystone (0.2 is a clear lean),
/// `rot_deg` rotation, uneven light, blur, sensor noise and JPEG.
pub fn print_photo(
    g: &Gray,
    printer: Printer,
    span: f32,
    tilt: f32,
    rot_deg: f32,
    seed: u64,
) -> Gray {
    // print raster at twice the picture's resolution; each full-size step
    // dropped once the next is made, to keep the peak down
    let toned = g
        .resize(2 * g.w, 2 * g.h)
        .map(|v| 0.05 + 0.85 * v.clamp(0.0, 1.0).powf(1.15));
    let dots = match printer {
        Printer::Inkjet => halftone_fs(&toned),
        Printer::Laser => halftone_cluster(&toned, 4),
    };
    drop(toned);
    let ink = dots.map(|v| 0.06 + 0.86 * v);
    drop(dots);
    let ink = ink.blur(0.8);
    let paper = noise(&Gray::new(ink.w, ink.h, 0.0), 0.02, seed).blur(1.5);
    let printed = ink.zip(&paper, |a, b| a + b);
    drop((ink, paper));

    // camera
    let long = printed.w.max(printed.h) as f64;
    let s = span as f64 / long;
    let (fw, fh) = ((span * 1.5) as usize, (span * 1.2) as usize);
    let t1: M3 = [
        [1.0, 0.0, -(printed.w as f64) / 2.0],
        [0.0, 1.0, -(printed.h as f64) / 2.0],
        [0.0, 0.0, 1.0],
    ];
    let sc: M3 = [[s, 0.0, 0.0], [0.0, s, 0.0], [0.0, 0.0, 1.0]];
    let pk: M3 = [
        [1.0, 0.0, 0.0],
        [0.0, 1.0, 0.0],
        [0.0, tilt as f64 / span as f64, 1.0],
    ];
    let (sn, cs) = (rot_deg as f64).to_radians().sin_cos();
    let ro: M3 = [[cs, -sn, 0.0], [sn, cs, 0.0], [0.0, 0.0, 1.0]];
    let t2: M3 = [
        [1.0, 0.0, fw as f64 / 2.0],
        [0.0, 1.0, fh as f64 / 2.0],
        [0.0, 0.0, 1.0],
    ];
    let m = mul(&t2, &mul(&ro, &mul(&pk, &mul(&sc, &t1))));
    let mi = inv(&m);
    let src = printed.blur((0.5 / s as f32).max(0.0));
    drop(printed);
    let mut rng = Rng::new(seed ^ 0xabc);
    let mut cam = Gray::new(fw, fh, 0.0);
    for y in 0..fh {
        for x in 0..fw {
            let (xf, yf) = (x as f64, y as f64);
            let d = mi[2][0] * xf + mi[2][1] * yf + mi[2][2];
            let sx = (mi[0][0] * xf + mi[0][1] * yf + mi[0][2]) / d;
            let sy = (mi[1][0] * xf + mi[1][1] * yf + mi[1][2]) / d;
            let v = src
                .sample(sx as f32, sy as f32)
                .unwrap_or(0.3 + 0.03 * rng.f());
            let light =
                1.0 + 0.2 * (x as f32 / fw as f32 - 0.5) - 0.12 * (y as f32 / fh as f32 - 0.5);
            cam.px[y * fw + x] = v * light;
        }
    }
    let cam = noise(&cam.blur(1.0), 0.01, seed ^ 0x55);
    jpeg(&quantize(&cam), 85)
}

pub type Damage = Box<dyn Fn(&Gray) -> Gray + Send + Sync>;

/// What every picture key must survive.
pub fn suite() -> Vec<(&'static str, Damage)> {
    vec![
        ("saved PNG", Box::new(quantize)),
        ("JPEG 60", Box::new(|g: &Gray| jpeg(g, 60))),
        ("screenshot", Box::new(screenshot)),
        (
            "screenshot shared (75%, JPEG 70)",
            Box::new(|g: &Gray| {
                let s = screenshot(g);
                jpeg(&shrink(&s, s.h * 3 / 4), 70)
            }),
        ),
        (
            "shrunk to 800 px, JPEG 70",
            Box::new(|g: &Gray| jpeg(&shrink(g, 800), 70)),
        ),
        (
            "inkjet print, photo 1800 px",
            Box::new(|g: &Gray| print_photo(g, Printer::Inkjet, 1800.0, 0.2, 4.0, 1)),
        ),
        (
            "laser print, photo 1800 px",
            Box::new(|g: &Gray| print_photo(g, Printer::Laser, 1800.0, 0.2, -3.0, 2)),
        ),
        (
            "inkjet print, far photo 1100 px",
            Box::new(|g: &Gray| print_photo(g, Printer::Inkjet, 1100.0, 0.3, 8.0, 3)),
        ),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn size(g: &Gray) -> (usize, usize, usize) {
        (g.w, g.h, g.px.len())
    }

    /// `w x h`, a texture of 0..1.
    fn picture(w: usize, h: usize) -> Gray {
        let mut g = Gray::new(w, h, 0.0);
        for (i, v) in g.px.iter_mut().enumerate() {
            *v = (i as f32 * 0.37).fract();
        }
        g
    }

    #[test]
    fn a_screenshot_of_any_shape_has_a_result() {
        // So wide that its height comes to nothing, so tall that it is cut,
        // one pixel wide or high, and nothing at all.
        for (w, h) in [(4681, 2), (50_000, 1), (1, 50_000), (1, 1), (0, 0), (0, 5)] {
            let shot = screenshot(&picture(w, h));
            assert_eq!(size(&shot), (1170, 2532, 1170 * 2532), "{w} x {h}");
        }
        // A line of the picture shows; of nothing, only the app around it.
        let row = |g: &Gray| g.px[420 * 1170..421 * 1170].to_vec();
        let app = screenshot(&Gray::new(0, 0, 0.0)).px[1000 * 1170];
        assert!(row(&screenshot(&picture(4681, 2)))
            .iter()
            .any(|v| *v != app));
        assert!(row(&screenshot(&picture(0, 0))).iter().all(|v| *v == app));
    }
}
