//! Hiding the key in a picture, and the boost ladder that adds what a
//! flat picture lacks.

use super::{
    attack, can_show, coded_of, image::Gray, is_whole, read::read_gray, short_at, shows, Layout,
    Marked, Params, KEY, SCRAMBLES, SHRUNK,
};

use zeroize::Zeroizing;

/// How strongly the mark is drawn, in luminance (0..1).
#[derive(Clone, Copy, Debug)]
pub struct Strength {
    /// The least amplitude anywhere (flat areas).
    pub floor: f32,
    /// Extra amplitude per unit of local detail.
    pub gain: f32,
    /// The most amplitude anywhere.
    pub ceil: f32,
    /// Local-contrast boost (0: none): adds detail to flat pictures.
    pub contrast: f32,
    /// A soft wash (watercolour paper), in luminance: makes a strong mark
    /// on a flat picture read as texture. It is too coarse to disturb the
    /// reader, which removes everything that slow.
    pub mottle: f32,
}

/// The boost ladder, weakest first: each step is more visible and more
/// robust. Steps 3 and up read as a deliberate film-grain look; 6 and 7
/// are the textured style for flat pictures (a sky, a gradient).
pub const BOOST: [Strength; 8] = [
    Strength {
        floor: 1.5 / 255.0,
        gain: 0.35,
        ceil: 6.0 / 255.0,
        contrast: 0.0,
        mottle: 0.0,
    },
    Strength {
        floor: 2.5 / 255.0,
        gain: 0.45,
        ceil: 8.0 / 255.0,
        contrast: 0.0,
        mottle: 0.0,
    },
    Strength {
        floor: 3.5 / 255.0,
        gain: 0.55,
        ceil: 10.0 / 255.0,
        contrast: 0.15,
        mottle: 0.0,
    },
    Strength {
        floor: 5.0 / 255.0,
        gain: 0.6,
        ceil: 13.0 / 255.0,
        contrast: 0.3,
        mottle: 0.0,
    },
    Strength {
        floor: 7.0 / 255.0,
        gain: 0.7,
        ceil: 16.0 / 255.0,
        contrast: 0.45,
        mottle: 0.0,
    },
    Strength {
        floor: 10.0 / 255.0,
        gain: 0.8,
        ceil: 20.0 / 255.0,
        contrast: 0.6,
        mottle: 0.0,
    },
    Strength {
        floor: 14.0 / 255.0,
        gain: 0.8,
        ceil: 22.0 / 255.0,
        contrast: 0.4,
        mottle: 0.05,
    },
    Strength {
        floor: 20.0 / 255.0,
        gain: 0.8,
        ceil: 28.0 / 255.0,
        contrast: 0.5,
        mottle: 0.08,
    },
];

/// `rgb` with its luminance moved by `d`: equally on every channel, and
/// where a channel is at its limit (a saturated sky, a deep shadow), on the
/// channels that still have room, so the mark is not clipped away.
fn shift_luma(mut c: [f32; 3], d: f32) -> [f32; 3] {
    const W: [f32; 3] = [0.299, 0.587, 0.114];
    let mut rem = d;
    for _ in 0..3 {
        if rem.abs() < 1e-5 {
            break;
        }
        let up = rem > 0.0;
        let free = |v: f32| if up { v < 1.0 } else { v > 0.0 };
        let wsum: f32 = (0..3).filter(|&k| free(c[k])).map(|k| W[k]).sum();
        if wsum < 1e-6 {
            break;
        }
        let step = rem / wsum;
        for k in 0..3 {
            if free(c[k]) {
                let n = (c[k] + step).clamp(0.0, 1.0);
                rem -= W[k] * (n - c[k]);
                c[k] = n;
            }
        }
    }
    c
}

/// The cell grid's value at pixel `(x, y)`: bilinear between cell centres,
/// wrapping at the tile's edge.
fn pattern(tile: &[f32], n: usize, cell_px: f32, x: usize, y: usize) -> f32 {
    let u = (x as f32 + 0.5) / cell_px - 0.5;
    let v = (y as f32 + 0.5) / cell_px - 0.5;
    let (u0, v0) = (u.floor(), v.floor());
    let (fu, fv) = (u - u0, v - v0);
    let ni = n as i64;
    let (i0, j0) = (
        (u0 as i64).rem_euclid(ni) as usize,
        (v0 as i64).rem_euclid(ni) as usize,
    );
    let (i1, j1) = ((i0 + 1) % n, (j0 + 1) % n);
    let a = tile[j0 * n + i0] * (1.0 - fu) + tile[j0 * n + i1] * fu;
    let b = tile[j1 * n + i0] * (1.0 - fu) + tile[j1 * n + i1] * fu;
    a * (1.0 - fv) + b * fv
}

/// `rgba` (`w x h`) with `key` hidden in it.
pub fn embed(
    rgba: &[u8],
    w: usize,
    h: usize,
    key: &[u8; KEY],
    p: &Params,
    s: &Strength,
) -> Vec<u8> {
    embed_scrambled(rgba, w, h, key, p, s, 0)
}

/// [`embed`] with the coded bits under scramble `scramble`. Empty, never a
/// picture without its key, when `rgba` is not a whole `w x h` picture or
/// `scramble` is not below [`SCRAMBLES`].
pub fn embed_scrambled(
    rgba: &[u8],
    w: usize,
    h: usize,
    key: &[u8; KEY],
    p: &Params,
    s: &Strength,
    scramble: usize,
) -> Vec<u8> {
    if !is_whole(rgba, w, h) || scramble >= SCRAMBLES {
        return vec![];
    }
    let layout = Layout::new(p.cells);
    let tile = layout.tile(&coded_of(key, scramble), p.pilot);
    let y = Gray::from_rgba(rgba, w, h);
    let base = (s.contrast > 0.0).then(|| y.blur(24.0));
    let mottle = (s.mottle > 0.0).then(|| {
        let a = Gray::noise(w, h, 40.0, 11);
        let b = Gray::noise(w, h, 12.0, 12);
        a.zip(&b, |a, b| 0.8 * a + 0.4 * b)
    });
    let detail = y.zip(&y.blur(p.cell_px), |a, b| a - b);
    let act = detail.map(|v| v * v).blur(1.5 * p.cell_px).map(f32::sqrt);
    let margin = s.floor;
    let mut out = rgba.to_vec();
    for yy in 0..h {
        for xx in 0..w {
            let i = yy * w + xx;
            let lc = base
                .as_ref()
                .map_or(0.0, |b| s.contrast * (y.px[i] - b.px[i]));
            let a = (s.floor + s.gain * act.px[i]).min(s.ceil);
            let wash = mottle.as_ref().map_or(0.0, |m| s.mottle * m.px[i]);
            let d = lc + wash + a * pattern(&tile, p.cells, p.cell_px, xx, yy);
            let rgb = std::array::from_fn(|c| {
                margin + (1.0 - 2.0 * margin) * rgba[4 * i + c] as f32 / 255.0
            });
            for (c, v) in shift_luma(rgb, d).into_iter().enumerate() {
                out[4 * i + c] = (v * 255.0).round() as u8;
            }
        }
    }
    out
}

/// The weakest boost step whose picture reads after every damage in
/// [`attack::suite`] with at least `margin` soft-bit SNR. The picture,
/// the step, and the worst SNR seen; `None` if even the strongest fails, or
/// for a shape no key could be read from, shrunk to 800 px.
pub fn embed_checked(
    rgba: &[u8],
    w: usize,
    h: usize,
    key: &[u8; KEY],
    p: &Params,
    margin: f32,
) -> Option<(Vec<u8>, usize, f32)> {
    if w.min(h) < 64
        || !is_whole(rgba, w, h)
        || !can_show(w, h, p.cells)
        || !shows(short_at(w, h, SHRUNK), p.cells)
    {
        return None;
    }
    for (step, s) in BOOST.iter().enumerate() {
        let mut out = Zeroizing::new(embed(rgba, w, h, key, p, s));
        let g = Marked(Gray::from_rgba(&out, w, h));
        let worst = attack::suite()
            .iter()
            .map(|(_, f)| {
                read_gray(&Marked(f(&g)), p)
                    .filter(|r| &r.key == key)
                    .map_or(0.0, |r| r.snr)
            })
            .fold(f32::INFINITY, f32::min);
        if worst >= margin {
            return Some((std::mem::take(&mut *out), step, worst));
        }
    }
    None
}
