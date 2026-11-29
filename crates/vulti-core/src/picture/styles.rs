//! The picture styles. Each one draws the 640 bits as the shape or
//! position of marks in a fixed layout inside the data area, and has a
//! reader that measures, for every mark, how much ink lies where each
//! choice would have put it. Colours and decorations carry no data.

use super::find::Sampler;
use super::raster::{p, Canvas, P};
use super::{Palette, Rng, Sym, BITS, D0, D1};
use std::f32::consts::{FRAC_PI_2, PI, TAU};

pub struct Style {
    /// Names the style in test failures.
    #[cfg_attr(not(test), allow(dead_code))]
    pub name: &'static str,
    /// Some(true): always a dark ground; Some(false): always light.
    pub dark: Option<bool>,
    pub draw: fn(&mut Canvas, &[u8], &Palette, &mut Rng),
}

pub const STYLES: [Style; 9] = [
    Style {
        name: "arcs",
        dark: None,
        draw: truchet,
    },
    Style {
        name: "maze",
        dark: None,
        draw: maze,
    },
    Style {
        name: "rain",
        dark: None,
        draw: rain,
    },
    Style {
        name: "night sky",
        dark: Some(true),
        draw: stars,
    },
    Style {
        name: "terrazzo",
        dark: None,
        draw: terrazzo,
    },
    Style {
        name: "quilt",
        dark: None,
        draw: quilt,
    },
    Style {
        name: "sheet music",
        dark: Some(false),
        draw: music,
    },
    Style {
        name: "ridges",
        dark: None,
        draw: ridges,
    },
    Style {
        name: "bookshelf",
        dark: None,
        draw: books,
    },
];

pub const READERS: [fn(&Sampler) -> Vec<Sym>; 7] = [
    read_truchet,
    read_maze,
    read_rain,
    read_quad,
    read_music,
    read_ridges,
    read_books,
];

const A: f32 = D1 - D0;

/// Symbol `k` of `b` bits, or a random one past the end of the data.
fn sym(bits: &[u8], k: usize, b: usize, rng: &mut Rng) -> u8 {
    let mut v = 0u8;
    for i in 0..b {
        let j = k * b + i;
        v = (v << 1)
            | if j < BITS {
                bits[j]
            } else {
                (rng.next() & 1) as u8
            };
    }
    v
}

fn one(value: bool, a: f32, b: f32) -> Sym {
    Sym {
        value: value as u8,
        bits: 1,
        conf: (a - b).abs(),
    }
}

/// Which of four scores is highest, with the margin over the second.
fn best4(s: [f32; 4]) -> Sym {
    let mut idx = 0;
    for i in 1..4 {
        if s[i] > s[idx] {
            idx = i;
        }
    }
    let second = (0..4)
        .filter(|&i| i != idx)
        .map(|i| s[i])
        .fold(f32::MIN, f32::max);
    Sym {
        value: idx as u8,
        bits: 2,
        conf: s[idx] - second,
    }
}

// ------------------------------------------------------------ arcs (Truchet)

const TRUCHET: usize = 26;

fn truchet(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let cell = A / TRUCHET as f32 * s;
    let filled = rng.chance(0.3);
    let width = cell * rng.range(0.1, 0.17);
    let dots = rng.chance(0.35);
    let by_band = rng.chance(0.5);
    let band_cols: Vec<_> = (0..2 * TRUCHET).map(|_| pal.mark(rng)).collect();
    for j in 0..TRUCHET {
        for i in 0..TRUCHET {
            let k = j * TRUCHET + i;
            let o = sym(bits, k, 1, rng);
            let (x0, y0) = (D0 * s + i as f32 * cell, D0 * s + j as f32 * cell);
            let col = if by_band {
                band_cols[i + j]
            } else {
                pal.mark(rng)
            };
            // Orientation 0: corners top-left and bottom-right; 1: the other two.
            let corners: [(f32, f32, f32); 2] = if o == 0 {
                [(0.0, 0.0, 0.0), (1.0, 1.0, PI)]
            } else {
                [(1.0, 0.0, FRAC_PI_2), (0.0, 1.0, -FRAC_PI_2)]
            };
            for (cx, cy, a0) in corners {
                let ctr = p(x0 + cx * cell, y0 + cy * cell);
                if filled {
                    let r = 0.6 * cell;
                    let (bx0, by0, bx1, by1) = (x0, y0, x0 + cell, y0 + cell);
                    c.fill(bx0, by0, bx1, by1, col, |q: P| {
                        let d = ((q.x - ctr.x).powi(2) + (q.y - ctr.y).powi(2)).sqrt() - r;
                        let bx = (bx0 - q.x).max(q.x - bx1);
                        let by = (by0 - q.y).max(q.y - by1);
                        d.max(bx).max(by)
                    });
                } else {
                    c.arc(ctr, 0.5 * cell, a0, a0 + FRAC_PI_2, width, col);
                }
            }
            if dots && rng.chance(0.4) {
                c.disc(
                    p(x0 + 0.5 * cell, y0 + 0.5 * cell),
                    0.06 * cell,
                    pal.mark(rng),
                );
            }
        }
    }
}

fn read_truchet(sm: &Sampler) -> Vec<Sym> {
    let cell = A / TRUCHET as f32;
    let r = 0.035 * cell;
    let (a, b) = (0.354, 0.646);
    let mut out = Vec::new();
    for j in 0..TRUCHET {
        for i in 0..TRUCHET {
            let (u, v) = (D0 + i as f32 * cell, D0 + j as f32 * cell);
            let at = |x: f32, y: f32| sm.disc(u + x * cell, v + y * cell, r);
            let s0 = at(a, a) + at(b, b);
            let s1 = at(b, a) + at(a, b);
            out.push(one(s1 > s0, s0, s1));
        }
    }
    out
}

// ------------------------------------------------------------ maze (10 PRINT)

const MAZE: usize = 26;

fn maze(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let cell = A / MAZE as f32 * s;
    let width = cell * rng.range(0.1, 0.2);
    let inset = rng.range(0.0, 0.1);
    let one_colour = rng.chance(0.4);
    let base = pal.mark(rng);
    for j in 0..MAZE {
        for i in 0..MAZE {
            let k = j * MAZE + i;
            let slash = sym(bits, k, 1, rng) == 1;
            let (x0, y0) = (D0 * s + i as f32 * cell, D0 * s + j as f32 * cell);
            let (lo, hi) = (inset * cell, (1.0 - inset) * cell);
            let (a, b) = if slash {
                (p(x0 + lo, y0 + hi), p(x0 + hi, y0 + lo))
            } else {
                (p(x0 + lo, y0 + lo), p(x0 + hi, y0 + hi))
            };
            c.line(a, b, width, if one_colour { base } else { pal.mark(rng) });
        }
    }
}

fn read_maze(sm: &Sampler) -> Vec<Sym> {
    let cell = A / MAZE as f32;
    let r = 0.04 * cell;
    let mut out = Vec::new();
    for j in 0..MAZE {
        for i in 0..MAZE {
            let (u, v) = (D0 + i as f32 * cell, D0 + j as f32 * cell);
            let at = |x: f32, y: f32| sm.disc(u + x * cell, v + y * cell, r);
            let slash = at(0.3, 0.7) + at(0.7, 0.3);
            let back = at(0.3, 0.3) + at(0.7, 0.7);
            out.push(one(slash > back, slash, back));
        }
    }
    out
}

// ------------------------------------------------------------ rain (lean)

const RAIN_COLS: usize = 20;
const RAIN_ROWS: usize = 33;
const LEAN: f32 = 0.22;

fn rain_cell(i: usize, j: usize) -> (f32, f32, f32, f32) {
    let cw = A / RAIN_COLS as f32;
    let ch = A / RAIN_ROWS as f32;
    let shift = if i % 2 == 1 { 0.5 * ch } else { 0.0 };
    (D0 + i as f32 * cw, D0 + j as f32 * ch + shift, cw, ch)
}

fn rain(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let width = rng.range(0.08, 0.13);
    let column_colours = rng.chance(0.5);
    let cols: Vec<_> = (0..RAIN_COLS).map(|_| pal.mark(rng)).collect();
    for j in 0..RAIN_ROWS {
        for (i, &column) in cols.iter().enumerate() {
            let k = j * RAIN_COLS + i;
            let l = if sym(bits, k, 1, rng) == 1 { 1.0 } else { -1.0 };
            let (u, v, cw, ch) = rain_cell(i, j);
            let top = rng.range(0.06, 0.14);
            let bottom = rng.range(0.86, 0.94);
            let a = p((u + (0.5 + l * LEAN) * cw) * s, (v + top * ch) * s);
            let b = p((u + (0.5 - l * LEAN) * cw) * s, (v + bottom * ch) * s);
            let col = if column_colours {
                column
            } else {
                pal.mark(rng)
            };
            c.line(a, b, width * cw * s, col);
        }
    }
}

fn read_rain(sm: &Sampler) -> Vec<Sym> {
    let mut out = Vec::new();
    // Along the stroke from (0.5 + l*LEAN, 0.1) to (0.5 - l*LEAN, 0.9).
    let dx = |t: f32| LEAN * (1.0 - 2.0 * (t - 0.1) / 0.8);
    for j in 0..RAIN_ROWS {
        for i in 0..RAIN_COLS {
            let (u, v, cw, ch) = rain_cell(i, j);
            let r = 0.03 * cw;
            let at = |x: f32, y: f32| sm.disc(u + x * cw, v + y * ch, r);
            let right = at(0.5 + dx(0.28), 0.28) + at(0.5 - dx(0.28), 0.72);
            let left = at(0.5 - dx(0.28), 0.28) + at(0.5 + dx(0.28), 0.72);
            out.push(one(right > left, right, left));
        }
    }
    out
}

// ------------------------------------------- quadrants: stars, chips, quilt

const QUAD: usize = 18;
const CORNERS: [(f32, f32); 4] = [(0.25, 0.25), (0.75, 0.25), (0.75, 0.75), (0.25, 0.75)];

fn quad_cells(bits: &[u8], rng: &mut Rng, mut each: impl FnMut(f32, f32, f32, usize, &mut Rng)) {
    let cell = A / QUAD as f32;
    for j in 0..QUAD {
        for i in 0..QUAD {
            let k = j * QUAD + i;
            let q = sym(bits, k, 2, rng) as usize;
            each(D0 + i as f32 * cell, D0 + j as f32 * cell, cell, q, rng);
        }
    }
}

fn star_shape(c: &mut Canvas, ctr: P, r: f32, points: usize, turn: f32, col: [u8; 3]) {
    let mut pts = Vec::new();
    for k in 0..2 * points {
        let a = turn + k as f32 * PI / points as f32;
        let rr = if k % 2 == 0 { r } else { r * 0.38 };
        pts.push(p(ctr.x + rr * a.cos(), ctr.y + rr * a.sin()));
    }
    c.polygon(&pts, col);
}

fn stars(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let dust = rng.range(0.0, 0.5);
    let sparkle = rng.range(0.0, 0.6);
    quad_cells(bits, rng, |u, v, cell, q, rng| {
        let (cx, cy) = CORNERS[q];
        let ctr = p(
            (u + (cx + rng.range(-0.04, 0.04)) * cell) * s,
            (v + (cy + rng.range(-0.04, 0.04)) * cell) * s,
        );
        let r = rng.range(0.08, 0.14) * cell * s;
        let col = pal.mark(rng);
        if rng.chance(sparkle) {
            let points = if rng.chance(0.6) { 4 } else { 5 };
            star_shape(c, ctr, r * 1.5, points, rng.range(0.0, TAU), col);
            c.disc(ctr, r * 0.55, col);
        } else {
            c.disc(ctr, r, col);
        }
        if rng.chance(dust) {
            // A faint speck near the cell's centre line, away from the four spots.
            let d = p((u + 0.5 * cell) * s, (v + rng.range(0.45, 0.55) * cell) * s);
            c.disc(d, 0.025 * cell * s, pal.mark(rng));
        }
    });
}

fn terrazzo(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let flecks = rng.range(0.2, 0.7);
    quad_cells(bits, rng, |u, v, cell, q, rng| {
        let (cx, cy) = CORNERS[q];
        let ctr = p(
            (u + (cx + rng.range(-0.03, 0.03)) * cell) * s,
            (v + (cy + rng.range(-0.03, 0.03)) * cell) * s,
        );
        let n = 5 + rng.below(3);
        let turn = rng.range(0.0, TAU);
        let mut pts = Vec::new();
        for k in 0..n {
            let a = turn + k as f32 * TAU / n as f32 + rng.range(-0.3, 0.3);
            let r = rng.range(0.12, 0.2) * cell * s;
            pts.push(p(ctr.x + r * a.cos(), ctr.y + r * a.sin()));
        }
        c.polygon(&pts, pal.mark(rng));
        if rng.chance(flecks) {
            let f = p(
                (u + rng.range(0.45, 0.55) * cell) * s,
                (v + rng.range(0.45, 0.55) * cell) * s,
            );
            c.disc(f, rng.range(0.02, 0.04) * cell * s, pal.mark(rng));
        }
    });
}

fn quilt(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let tiles = rng.chance(0.6);
    let (e, l) = (0.06, 0.72);
    quad_cells(bits, rng, |u, v, cell, q, rng| {
        let (x0, y0, w) = (u * s, v * s, cell * s);
        if tiles {
            c.rect(
                x0 + 0.02 * w,
                y0 + 0.02 * w,
                x0 + 0.98 * w,
                y0 + 0.98 * w,
                0.08 * w,
                pal.faint,
            );
        }
        // The right angle at corner q: 0 top-left, 1 top-right, 2 bottom-right, 3 bottom-left.
        let (sx, sy) = [(1.0, 1.0), (-1.0, 1.0), (-1.0, -1.0), (1.0, -1.0)][q];
        let (cx, cy) = [(e, e), (1.0 - e, e), (1.0 - e, 1.0 - e), (e, 1.0 - e)][q];
        let pt = |x: f32, y: f32| p(x0 + x * w, y0 + y * w);
        c.polygon(
            &[pt(cx, cy), pt(cx + sx * l, cy), pt(cx, cy + sy * l)],
            pal.mark(rng),
        );
    });
}

fn read_quad(sm: &Sampler) -> Vec<Sym> {
    let cell = A / QUAD as f32;
    let mut out = Vec::new();
    for j in 0..QUAD {
        for i in 0..QUAD {
            let (u, v) = (D0 + i as f32 * cell, D0 + j as f32 * cell);
            let mut s = [0f32; 4];
            for (q, (cx, cy)) in CORNERS.iter().enumerate() {
                s[q] = sm.disc(u + cx * cell, v + cy * cell, 0.05 * cell);
            }
            out.push(best4(s));
        }
    }
    out
}

// ------------------------------------------------------------ sheet music

const STAVES: usize = 10;
const SLOTS: usize = 32;
const CLEF: f32 = 0.06;

/// Staff `j`: the top line's y and the line spacing.
fn staff(j: usize) -> (f32, f32) {
    let block = A / STAVES as f32;
    let sp = block / 7.0;
    (D0 + j as f32 * block + 1.5 * sp, sp)
}

fn slot_x(i: usize) -> f32 {
    let w = (A - CLEF) / SLOTS as f32;
    D0 + CLEF + (i as f32 + 0.5) * w
}

fn music(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let line_col = pal.mark(rng);
    let lw = rng.range(0.06, 0.1);
    let bars = [4, 8][rng.below(2)];
    for j in 0..STAVES {
        let (top, sp) = staff(j);
        for k in 0..5 {
            let y = (top + k as f32 * sp) * s;
            c.line(p(D0 * s, y), p(D1 * s, y), lw * sp * s, line_col);
        }
        // A clef-like flourish at the start of the staff.
        let mut pts = Vec::new();
        let cx = D0 + CLEF * 0.45;
        for k in 0..24 {
            let t = k as f32 / 23.0;
            let a = t * TAU * 1.6 + rng.range(-0.1, 0.1);
            let r = (0.35 + 0.65 * (1.0 - t)) * 1.6 * sp;
            pts.push(p(
                (cx + r * 0.55 * a.cos()) * s,
                (top + 2.2 * sp + r * a.sin() * 0.9 + (t - 0.5) * 2.0 * sp) * s,
            ));
        }
        c.polyline(&pts, 0.18 * sp * s, line_col);
        let wslot = (A - CLEF) / SLOTS as f32;
        for b in (bars..SLOTS).step_by(bars) {
            let x = (D0 + CLEF + b as f32 * wslot) * s;
            c.line(
                p(x, top * s),
                p(x, (top + 4.0 * sp) * s),
                lw * sp * s,
                line_col,
            );
        }
        let x_end = D1 * s - 0.2 * sp * s;
        c.line(
            p(x_end, top * s),
            p(x_end, (top + 4.0 * sp) * s),
            0.35 * sp * s,
            line_col,
        );
        for i in 0..SLOTS {
            let k = j * SLOTS + i;
            let pitch = sym(bits, k, 2, rng) as f32;
            let (x, y) = (slot_x(i), top + (pitch + 0.5) * sp);
            let col = pal.mark(rng);
            let (rx, ry) = (0.62 * sp, 0.44 * sp);
            c.ellipse(p(x * s, y * s), rx * s, ry * s, -0.35, col);
            let up = if rng.chance(0.15) {
                rng.chance(0.5)
            } else {
                pitch >= 2.0
            };
            let sw = 0.1 * sp * s;
            if up {
                let sx = (x + rx * 0.92) * s;
                c.line(
                    p(sx, (y - 0.1 * sp) * s),
                    p(sx, (y - 2.8 * sp) * s),
                    sw,
                    col,
                );
            } else {
                let sx = (x - rx * 0.92) * s;
                c.line(
                    p(sx, (y + 0.1 * sp) * s),
                    p(sx, (y + 2.8 * sp) * s),
                    sw,
                    col,
                );
            }
        }
    }
}

fn read_music(sm: &Sampler) -> Vec<Sym> {
    let mut out = Vec::new();
    for j in 0..STAVES {
        let (top, sp) = staff(j);
        for i in 0..SLOTS {
            let x = slot_x(i);
            let mut s = [0f32; 4];
            for (q, v) in s.iter_mut().enumerate() {
                *v = sm.disc(x, top + (q as f32 + 0.5) * sp, 0.22 * sp);
            }
            out.push(best4(s));
        }
    }
    out
}

// ------------------------------------------------------------ ridges

const RIDGES: usize = 12;
const PEAKS: usize = 54;
const RIDGE_TOP: f32 = 0.27;

fn band(j: usize) -> (f32, f32) {
    let h = (D1 - RIDGE_TOP) / RIDGES as f32;
    (RIDGE_TOP + j as f32 * h, h)
}

fn peak_x(i: usize) -> f32 {
    D0 + (i as f32 + 0.5) * A / PEAKS as f32
}

fn ridges(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let fill = rng.chance(0.6);
    let width = rng.range(0.06, 0.09);
    // The sky: a sun or moon, and perhaps birds, above the ridges.
    let sun = p(rng.range(0.2, 0.8) * s, rng.range(0.14, 0.18) * s);
    let r = rng.range(0.035, 0.055) * s;
    if rng.chance(0.5) {
        c.disc(sun, r, pal.mark(rng));
    } else {
        c.arc(sun, r, 0.0, TAU - 0.001, 0.006 * s, pal.mark(rng));
    }
    for _ in 0..rng.below(5) {
        let b = p(rng.range(0.12, 0.88) * s, rng.range(0.11, 0.22) * s);
        let w = rng.range(0.008, 0.016) * s;
        let col = pal.mark(rng);
        c.polyline(
            &[
                p(b.x - w, b.y - w * 0.5),
                p(b.x, b.y),
                p(b.x + w, b.y - w * 0.5),
            ],
            0.0025 * s,
            col,
        );
    }
    let one_colour = rng.chance(0.5);
    let base = pal.mark(rng);
    for j in 0..RIDGES {
        let (top, h) = band(j);
        let mut pts = vec![p(D0 * s, (top + rng.range(0.35, 0.65) * h) * s)];
        let dx = A / PEAKS as f32;
        for i in 0..PEAKS {
            let high = sym(bits, j * PEAKS + i, 1, rng) == 1;
            let y = top + if high { 0.28 } else { 0.72 } * h;
            pts.push(p(peak_x(i) * s, y * s));
            if i + 1 < PEAKS {
                pts.push(p(
                    (peak_x(i) + dx / 2.0) * s,
                    (top + rng.range(0.4, 0.6) * h) * s,
                ));
            }
        }
        pts.push(p(D1 * s, (top + rng.range(0.35, 0.65) * h) * s));
        if fill {
            let mut poly = pts.clone();
            poly.push(p(D1 * s, (top + h) * s));
            poly.push(p(D0 * s, (top + h) * s));
            c.polygon(&poly, pal.faint);
        }
        c.polyline(
            &pts,
            width * h * s,
            if one_colour { base } else { pal.mark(rng) },
        );
    }
}

fn read_ridges(sm: &Sampler) -> Vec<Sym> {
    let mut out = Vec::new();
    for j in 0..RIDGES {
        let (top, h) = band(j);
        for i in 0..PEAKS {
            let x = peak_x(i);
            let hi = sm.disc(x, top + 0.28 * h, 0.05 * h);
            let lo = sm.disc(x, top + 0.72 * h, 0.05 * h);
            out.push(one(hi > lo, hi, lo));
        }
    }
    out
}

// ------------------------------------------------------------ bookshelf

const SHELVES: usize = 10;
const BOOKS: usize = 64;

/// Shelf `j`: the y of the plank the books stand on, and the shelf's height.
fn shelf(j: usize) -> (f32, f32) {
    let h = A / SHELVES as f32;
    (D0 + j as f32 * h + 0.92 * h, h)
}

fn books(c: &mut Canvas, bits: &[u8], pal: &Palette, rng: &mut Rng) {
    let s = c.w as f32;
    let wslot = A / BOOKS as f32;
    let plank = pal.mark(rng);
    let bands = rng.chance(0.7);
    for j in 0..SHELVES {
        let (base, h) = shelf(j);
        c.rect(D0 * s, base * s, D1 * s, (base + 0.05 * h) * s, 0.0, plank);
        for i in 0..BOOKS {
            let tall = sym(bits, j * BOOKS + i, 1, rng) == 1;
            let height = if tall {
                rng.range(0.76, 0.8)
            } else {
                rng.range(0.46, 0.5)
            } * h;
            let bw = rng.range(0.7, 0.92) * wslot;
            let cx = D0 + (i as f32 + 0.5) * wslot;
            let col = pal.mark(rng);
            let (x0, x1, y0) = (
                (cx - bw / 2.0) * s,
                (cx + bw / 2.0) * s,
                (base - height) * s,
            );
            c.rect(x0, y0, x1, base * s + 1.0, 0.08 * bw * s, col);
            if bands && rng.chance(0.6) && pal.marks.len() > 1 {
                let band_col = pal.mark(rng);
                let y = base - height * rng.range(0.15, 0.85);
                c.rect(
                    x0,
                    (y - 0.02 * h) * s,
                    x1,
                    (y + 0.02 * h) * s,
                    0.0,
                    band_col,
                );
            }
        }
    }
}

fn read_books(sm: &Sampler) -> Vec<Sym> {
    let wslot = A / BOOKS as f32;
    let mut out = Vec::new();
    for j in 0..SHELVES {
        let (base, h) = shelf(j);
        for i in 0..BOOKS {
            let x = D0 + (i as f32 + 0.5) * wslot;
            let r = 0.15 * wslot;
            let tall = sm.disc(x, base - 0.64 * h, r);
            let book = sm.disc(x, base - 0.22 * h, r);
            let none = sm.disc(x, base - 0.88 * h, r);
            let mid = (book + none) / 2.0;
            out.push(one(tall > mid, tall, mid));
        }
    }
    out
}
