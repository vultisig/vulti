//! Reading the hidden key from any image: the saved picture, a
//! screenshot, a shrunk copy, or a photo of a print.

use super::{
    can_show, conv, fft, image::Gray, is_whole, key_of, scaled, scramble_mask, Layout, Marked,
    Params, CODED, KEY, SCRAMBLES,
};
use zeroize::{Zeroize, Zeroizing};

/// What the reader saw on its way, on standard error when `VULTI_DEBUG` is
/// set: in this crate's own tests only. A shipped app must not say where in
/// a picture a key is.
macro_rules! trace {
    ($($what:tt)*) => {
        #[cfg(test)]
        if std::env::var_os("VULTI_DEBUG").is_some() {
            eprintln!($($what)*);
        }
    };
}

/// Images are read at most this size (long side).
const WORK: usize = 2048;
/// The tile's repetition is first looked for at this size.
const COARSE: usize = 1024;

/// The most work one read does, in cell samples (a cell of the tile looked
/// up in the picture once; other work is counted as the samples that take
/// as long). A count and not a clock, so every device stops at the same
/// point and gives the same answer.
const WORK_LIMIT: u64 = 1 << 30;

/// A lattice with more cells than this on the picture is tried after the
/// others.
const MANY: u64 = 1 << 18;

/// What is left of [`WORK_LIMIT`].
struct Budget(u64);

impl Budget {
    /// Take `n` samples' work; `None` if there is not that much left.
    fn take(&mut self, n: u64) -> Option<()> {
        self.0 = self.0.checked_sub(n)?;
        Some(())
    }
}

/// A key read from a picture, wiped when it is dropped.
pub struct Reading {
    pub key: [u8; KEY],
    /// Soft-bit SNR (mean / standard deviation of the coded bits' values
    /// on the right side). Viterbi needs about 1.4; more is margin.
    pub snr: f32,
    /// Cell size found, in pixels of the image as read (at most 2048).
    pub cell_px: f32,
}

/// Without the key: whoever prints one means its strength.
impl std::fmt::Debug for Reading {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Reading")
            .field("snr", &self.snr)
            .field("cell_px", &self.cell_px)
            .finish_non_exhaustive()
    }
}

impl Drop for Reading {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

pub fn read(rgba: &[u8], w: usize, h: usize, p: &Params) -> Option<Reading> {
    if !can_show(w, h, p.cells) || !is_whole(rgba, w, h) {
        return None;
    }
    read_gray(&Marked(Gray::from_rgba(rgba, w, h)), p)
}

pub fn read_gray(g: &Gray, p: &Params) -> Option<Reading> {
    if !can_show(g.w, g.h, p.cells) || g.px.len() != g.w * g.h {
        return None;
    }
    let long = g.w.max(g.h);
    let y = if long > WORK {
        let f = WORK as f32 / long as f32;
        g.resize(scaled(g.w, f), scaled(g.h, f))
    } else {
        g.clone()
    };
    let y = Marked(y);
    let layout = Layout::new(p.cells);
    search(&y, &layout, lattices(&y, p.cells))?
}

/// Whether reading `g` stops because the budget is spent.
#[cfg(test)]
pub fn gives_up(g: &Gray, p: &Params) -> bool {
    search(g, &Layout::new(p.cells), lattices(g, p.cells)).is_none()
}

/// The first of `lats` that gives a key. Those where the pilot stands out
/// are tried as they come; then the rest, those of small cells last, until
/// the budget is spent. A page of text around the picture makes many false
/// lattices of small cells, each up to a hundred times the work of the
/// true one. `None` when the budget is spent, `Some(None)` when nothing is
/// left to try.
fn search(y: &Gray, layout: &Layout, lats: Vec<Lattice>) -> Option<Option<Reading>> {
    let mut left = Budget(WORK_LIMIT);
    let mut later: Vec<(f32, Vec<Way>)> = vec![];
    for lat in lats {
        let Some(cp) = cell_of(&lat, y, layout.n) else {
            continue;
        };
        let res = residue(y, cp, &mut left)?;
        let ways = orientations(&res, layout, &lat, &mut left)?;
        if ways.first().is_some_and(|w| w.z > Z) {
            if let Some(found) = try_ways(&res, layout, cp, &ways, &mut left)? {
                return Some(Some(found));
            }
        } else if !ways.is_empty() {
            later.push((cp, ways));
        }
    }
    // In the order found, but for those of many cells.
    later.sort_by_key(|(_, ways)| ways[0].cells > MANY);
    for (cp, ways) in later {
        let res = residue(y, cp, &mut left)?;
        if let Some(found) = try_ways(&res, layout, cp, &ways, &mut left)? {
            return Some(Some(found));
        }
    }
    Some(None)
}

type V = [f32; 2];

fn len(a: V) -> f32 {
    (a[0] * a[0] + a[1] * a[1]).sqrt()
}

/// The tile's two edge vectors, in image pixels.
#[derive(Clone, Copy, Debug)]
struct Lattice {
    a: V,
    b: V,
}

fn reduce(mut a: V, mut b: V) -> Lattice {
    for _ in 0..16 {
        if len(b) < len(a) {
            std::mem::swap(&mut a, &mut b);
        }
        let mu = ((a[0] * b[0] + a[1] * b[1]) / (a[0] * a[0] + a[1] * a[1])).round();
        if mu == 0.0 {
            break;
        }
        b = [b[0] - mu * a[0], b[1] - mu * a[1]];
    }
    Lattice { a, b }
}

/// Candidate lattices: from the whole image shrunk, then from a centre
/// crop at full resolution (for small cells).
fn lattices(y: &Gray, n: usize) -> Vec<Lattice> {
    let mut out = vec![];
    let long = y.w.max(y.h);
    if long > COARSE {
        let f = COARSE as f32 / long as f32;
        let small = Marked(y.resize(scaled(y.w, f), scaled(y.h, f)));
        let (fx, fy) = (y.w as f32 / small.w as f32, y.h as f32 / small.h as f32);
        for l in find_lattice(&small, n) {
            out.push(Lattice {
                a: [l.a[0] * fx, l.a[1] * fy],
                b: [l.b[0] * fx, l.b[1] * fy],
            });
        }
        let (cw, ch) = (y.w.min(COARSE), y.h.min(COARSE));
        out.extend(find_lattice(
            &Marked(y.crop((y.w - cw) / 2, (y.h - ch) / 2, cw, ch)),
            n,
        ));
    } else {
        out.extend(find_lattice(y, n));
    }
    out
}

/// The tile's repetition in `g`'s autocorrelation: the best few lattices.
fn find_lattice(g: &Gray, n: usize) -> Vec<Lattice> {
    let rmin = (1.2 * n as f32).max(12.0);
    let rmax = 0.45 * g.w.min(g.h) as f32;
    if rmax < rmin * 1.2 {
        return vec![];
    }
    let l = rmax.ceil() as i64 + 3;
    let r = Marked(g.whiten(1.5, 0.0));
    let mean = r.px.iter().sum::<f32>() / r.px.len() as f32;
    let pw = (2 * g.w).next_power_of_two();
    let ph = (2 * g.h).next_power_of_two();
    let mut a = vec![fft::C::default(); pw * ph];
    for y in 0..g.h {
        for x in 0..g.w {
            a[y * pw + x] = fft::C::new(r.px[y * g.w + x] - mean, 0.0);
        }
    }
    // The rows below the picture are padding; only lags out to `l` are read.
    fft::fft2_part(&mut a, pw, ph, false, |y| y < g.h, |_| true);
    for v in a.iter_mut() {
        *v = fft::C::new(v.norm2(), 0.0);
    }
    let lu = l as usize;
    fft::fft2_part(&mut a, pw, ph, true, |_| true, |x| x <= lu || x >= pw - lu);
    let ac0 = a[0].re.max(1e-12);
    let side = (2 * l + 1) as usize;
    let mut lag = Gray::new(side, side, 0.0);
    for dy in -l..=l {
        for dx in -l..=l {
            let i = (dy.rem_euclid(ph as i64) as usize) * pw + dx.rem_euclid(pw as i64) as usize;
            lag.px[((dy + l) as usize) * side + (dx + l) as usize] = a[i].re / ac0;
        }
    }
    drop(a);
    let hp = lag.blur(1.0).zip(&lag.blur(8.0), |a, b| a - b);
    let at = |dx: i64, dy: i64| -> f32 {
        if dx.abs() >= l || dy.abs() >= l {
            return f32::NEG_INFINITY;
        }
        hp.px[((dy + l) as usize) * side + (dx + l) as usize]
    };
    let mut ring = vec![];
    for dy in -l..=l {
        for dx in -l..=l {
            let d = ((dx * dx + dy * dy) as f32).sqrt();
            if d >= rmin && d <= rmax {
                ring.push(at(dx, dy));
            }
        }
    }
    let rm = ring.iter().sum::<f32>() / ring.len() as f32;
    let sd = (ring.iter().map(|v| (v - rm) * (v - rm)).sum::<f32>() / ring.len() as f32).sqrt();
    let tau = rm + 4.0 * sd;

    let mut peaks = vec![];
    for dy in 0..l {
        for dx in -l + 2..l - 2 {
            if dy == 0 && dx <= 0 {
                continue;
            }
            let d = ((dx * dx + dy * dy) as f32).sqrt();
            if d < rmin || d > rmax {
                continue;
            }
            let v = at(dx, dy);
            if v <= tau {
                continue;
            }
            let is_max =
                (-2..=2).all(|j| (-2..=2).all(|i| (i == 0 && j == 0) || at(dx + i, dy + j) <= v));
            if is_max {
                peaks.push((v, [dx as f32, dy as f32]));
            }
        }
    }
    peaks.sort_by(|a, b| b.0.total_cmp(&a.0));
    peaks.truncate(16);

    let score = |p: V, q: V| -> f32 {
        let mut s = 0.0;
        for m in -5i32..=5 {
            for k in -5i32..=5 {
                if m == 0 && k == 0 {
                    continue;
                }
                let z = [
                    m as f32 * p[0] + k as f32 * q[0],
                    m as f32 * p[1] + k as f32 * q[1],
                ];
                let d = len(z);
                if d < 0.6 * rmin || d > rmax {
                    continue;
                }
                s += at(z[0].round() as i64, z[1].round() as i64) - tau;
            }
        }
        s
    };
    let mut cands: Vec<(f32, Lattice)> = vec![];
    for i in 0..peaks.len() {
        for j in i + 1..peaks.len() {
            let (p, q) = (peaks[i].1, peaks[j].1);
            let cross = (p[0] * q[1] - p[1] * q[0]).abs();
            if cross < 0.25 * len(p) * len(q) {
                continue;
            }
            cands.push((score(p, q), reduce(p, q)));
        }
    }
    cands.sort_by(|a, b| b.0.total_cmp(&a.0));
    let mut out: Vec<Lattice> = vec![];
    for (_, c) in cands {
        let same = |o: &Lattice| {
            let det = |l: &Lattice| (l.a[0] * l.b[1] - l.a[1] * l.b[0]).abs();
            (det(o) - det(&c)).abs() < 0.05 * det(o)
                && (len(o.a) - len(c.a)).abs() < 2.0
                && (len(o.b) - len(c.b)).abs() < 2.0
        };
        if !out.iter().any(same) {
            out.push(c);
        }
        if out.len() == 3 {
            break;
        }
    }
    let mut out: Vec<Lattice> = out
        .into_iter()
        .map(|c| refine_lattice(&at, c, rmin, rmax, tau))
        .collect();
    // A tilted photo smears one direction's repetition (keystone changes
    // the period along it), so also try each strong peak with its square
    // partner: the tile is square, and the patch-by-patch growth in
    // `grow` takes up the perspective.
    // Keystone spreads that peak into a run of peaks along one direction
    // (156 to 188 px, say, for a 172 px tile), and the strongest is often
    // not the true period: their weighted centre is, near enough.
    if let Some(&(v0, p0)) = peaks.first() {
        let (mut sw, mut sx, mut sy) = (0.0, 0.0, 0.0);
        for &(v, p) in &peaks {
            let r = len(p) / len(p0);
            let along = (p[0] * p0[1] - p[1] * p0[0]).abs() < 0.1 * len(p) * len(p0);
            if along && (0.8..=1.25).contains(&r) && v > tau {
                let wt = v - tau;
                (sw, sx, sy) = (sw + wt, sx + wt * p[0], sy + wt * p[1]);
            }
        }
        if sw > 0.0 && v0 > tau {
            let c = [sx / sw, sy / sw];
            out.push(Lattice {
                a: c,
                b: [-c[1], c[0]],
            });
        }
    }
    for &(_, p) in peaks.iter().take(2) {
        out.push(Lattice {
            a: p,
            b: [-p[1], p[0]],
        });
    }
    trace!(
        "lattice {}x{}: rmin {rmin} rmax {rmax} tau {tau:.4} peaks {:?} found {:?}",
        g.w,
        g.h,
        peaks
            .iter()
            .take(8)
            .map(|p| (p.1, (p.0 * 1e4).round() / 1e4))
            .collect::<Vec<_>>(),
        out
    );
    out
}

/// Least-squares lattice from the sub-pixel positions of its peaks.
fn refine_lattice(
    at: &dyn Fn(i64, i64) -> f32,
    c: Lattice,
    rmin: f32,
    rmax: f32,
    tau: f32,
) -> Lattice {
    let (mut smm, mut smk, mut skk) = (0f64, 0f64, 0f64);
    let (mut sxm, mut sxk, mut sym, mut syk) = (0f64, 0f64, 0f64, 0f64);
    let mut count = 0;
    for m in -6i32..=6 {
        for k in -6i32..=6 {
            if m == 0 && k == 0 {
                continue;
            }
            let z = [
                m as f32 * c.a[0] + k as f32 * c.b[0],
                m as f32 * c.a[1] + k as f32 * c.b[1],
            ];
            if len(z) < 0.6 * rmin || len(z) > rmax {
                continue;
            }
            let (zx, zy) = (z[0].round() as i64, z[1].round() as i64);
            let mut best = (f32::NEG_INFINITY, 0, 0);
            for j in -2..=2 {
                for i in -2..=2 {
                    let v = at(zx + i, zy + j);
                    if v > best.0 {
                        best = (v, zx + i, zy + j);
                    }
                }
            }
            let (v, bx, by) = best;
            if v <= tau {
                continue;
            }
            let sub = |l: f32, c: f32, r: f32| {
                let d = l - 2.0 * c + r;
                if d < 0.0 {
                    (0.5 * (l - r) / d).clamp(-0.5, 0.5)
                } else {
                    0.0
                }
            };
            let px = bx as f32 + sub(at(bx - 1, by), v, at(bx + 1, by));
            let py = by as f32 + sub(at(bx, by - 1), v, at(bx, by + 1));
            let w = v as f64;
            let (mf, kf) = (m as f64, k as f64);
            smm += w * mf * mf;
            smk += w * mf * kf;
            skk += w * kf * kf;
            sxm += w * mf * px as f64;
            sxk += w * kf * px as f64;
            sym += w * mf * py as f64;
            syk += w * kf * py as f64;
            count += 1;
        }
    }
    let det = smm * skk - smk * smk;
    if count < 4 || det.abs() < 1e-9 {
        return c;
    }
    let solve = |bm: f64, bk: f64| -> (f32, f32) {
        (
            ((skk * bm - smk * bk) / det) as f32,
            ((smm * bk - smk * bm) / det) as f32,
        )
    };
    let (ax, bx) = solve(sxm, sxk);
    let (ay, by) = solve(sym, syk);
    Lattice {
        a: [ax, ay],
        b: [bx, by],
    }
}

/// From the tile's cell coordinates to image pixels.
#[derive(Clone, Debug)]
enum Map {
    Affine { o: V, u: V, v: V },
    Homog(Homog),
}

impl Map {
    fn at(&self, u: f32, v: f32) -> V {
        match self {
            Map::Affine { o, u: a, v: b } => {
                [o[0] + u * a[0] + v * b[0], o[1] + u * a[1] + v * b[1]]
            }
            Map::Homog(h) => h.at(u, v),
        }
    }
}

/// Integer cell range that covers the image.
#[derive(Clone, Copy, Debug)]
struct Range {
    u0: i64,
    u1: i64,
    v0: i64,
    v1: i64,
}

impl Range {
    /// How many cells: what one fold of it costs.
    fn cells(&self) -> u64 {
        let side = |a: i64, b: i64| b.saturating_sub(a).saturating_add(1).max(0) as u64;
        side(self.u0, self.u1).saturating_mul(side(self.v0, self.v1))
    }
}

/// The corners of a `w x h` picture in cells of the map `o + u a + v b`,
/// and `pad` cells more. A map with no area reaches any cell: the range
/// stops at an i64's ends, and has no use but to be refused.
fn range_of(o: V, a: V, b: V, w: usize, h: usize, pad: i64) -> Range {
    let det = a[0] * b[1] - a[1] * b[0];
    let (mut u0, mut u1, mut v0, mut v1) = (f32::MAX, f32::MIN, f32::MAX, f32::MIN);
    for (x, y) in [
        (0.0, 0.0),
        (w as f32, 0.0),
        (0.0, h as f32),
        (w as f32, h as f32),
    ] {
        let (dx, dy) = (x - o[0], y - o[1]);
        let u = (dx * b[1] - dy * b[0]) / det;
        let v = (a[0] * dy - a[1] * dx) / det;
        u0 = u0.min(u);
        u1 = u1.max(u);
        v0 = v0.min(v);
        v1 = v1.max(v);
    }
    Range {
        u0: (u0.floor() as i64).saturating_sub(pad),
        u1: (u1.ceil() as i64).saturating_add(pad),
        v0: (v0.floor() as i64).saturating_sub(pad),
        v1: (v1.ceil() as i64).saturating_add(pad),
    }
}

/// Every copy of the tile averaged into one `n x n` grid.
fn fold(res: &Gray, m: &Map, r: Range, n: usize) -> Zeroizing<Vec<f32>> {
    fold_at(res, m, r, n, [0.0, 0.0], None)
}

/// [`fold`] with the map shifted by `off` cells.
fn fold_at(
    res: &Gray,
    m: &Map,
    r: Range,
    n: usize,
    off: V,
    w: Option<&Weights>,
) -> Zeroizing<Vec<f32>> {
    let mut acc = Zeroizing::new(vec![0f32; n * n]);
    let mut cnt = vec![0f32; n * n];
    let ni = n as i64;
    for v in r.v0..=r.v1 {
        for u in r.u0..=r.u1 {
            let [x, y] = m.at(u as f32 + off[0], v as f32 + off[1]);
            if let Some(val) = res.sample(x, y) {
                let k = (v.rem_euclid(ni) * ni + u.rem_euclid(ni)) as usize;
                let wt = w.map_or(1.0, |w| w.at(u, v));
                acc[k] += wt * val;
                cnt[k] += wt;
            }
        }
    }
    for (a, c) in acc.iter_mut().zip(cnt) {
        *a = if c > 0.0 { *a / c } else { 0.0 };
    }
    acc
}

/// Where the pilot sits in `f`: the shift `d` (cells, sub-cell) with
/// `f[i + d] ~ pilot[i]`, and how far the peak stands out (z-score).
/// `window` limits the search to small shifts.
fn locate(f: &[f32], pilot: &[f32], n: usize, window: Option<i64>) -> Option<(V, f32)> {
    let c = Zeroizing::new(fft::xcorr(f, pilot, n));
    let mean = c.iter().sum::<f32>() / c.len() as f32;
    let sd = (c.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / c.len() as f32).sqrt();
    if sd <= 0.0 {
        return None;
    }
    let ni = n as i64;
    let signed = |i: i64| if i > ni / 2 { i - ni } else { i };
    let mut best = (f32::NEG_INFINITY, 0i64, 0i64);
    for dv in 0..ni {
        for du in 0..ni {
            if let Some(w) = window {
                if signed(du).abs() > w || signed(dv).abs() > w {
                    continue;
                }
            }
            let v = c[(dv * ni + du) as usize];
            if v > best.0 {
                best = (v, du, dv);
            }
        }
    }
    let (v, du, dv) = best;
    let at = |u: i64, w: i64| c[(w.rem_euclid(ni) * ni + u.rem_euclid(ni)) as usize];
    let sub = |l: f32, c: f32, r: f32| {
        let d = l - 2.0 * c + r;
        if d < 0.0 {
            (0.5 * (l - r) / d).clamp(-0.5, 0.5)
        } else {
            0.0
        }
    };
    let fu = sub(at(du - 1, dv), v, at(du + 1, dv));
    let fv = sub(at(du, dv - 1), v, at(du, dv + 1));
    Some((
        [signed(du) as f32 + fu, signed(dv) as f32 + fv],
        (v - mean) / sd,
    ))
}

/// The cell size `lat` says, in pixels; `None` for one that cannot be the
/// tile's: cells under a pixel, or a tile longer than the picture (the
/// least-squares fit of a few peaks can say so, or say what is not a
/// number).
fn cell_of(lat: &Lattice, y: &Gray, n: usize) -> Option<f32> {
    let long = y.w.max(y.h) as f32;
    if !(len(lat.a) <= long && len(lat.b) <= long) {
        return None;
    }
    let cp = (lat.a[0] * lat.b[1] - lat.a[1] * lat.b[0]).abs().sqrt() / n as f32;
    (cp >= 1.0).then_some(cp)
}

/// The picture removed at 1.5 cells, noise smoothed at 0.2 of a cell.
fn residue(y: &Gray, cp: f32, left: &mut Budget) -> Option<Marked> {
    left.take(y.px.len() as u64 * (cp.ceil() as u64 + 1))?;
    let smooth = if cp >= 2.0 { 0.2 * cp } else { 0.0 };
    Some(Marked(y.whiten(1.5 * cp, smooth)))
}

/// One way round the tile may lie, and where its pilot was found then.
struct Way {
    /// How many cells cover the picture.
    cells: u64,
    z: f32,
    u: V,
    v: V,
    d: V,
}

/// Orientation and offset: fold only the centre (2 x 2 tiles, little
/// perspective there) and the whole image. The best 3 ways round where the
/// pilot shows at all, the best first.
fn orientations(res: &Gray, layout: &Layout, lat: &Lattice, left: &mut Budget) -> Option<Vec<Way>> {
    let n = layout.n;
    let o = [res.w as f32 / 2.0, res.h as f32 / 2.0];
    let nf = n as f32;
    let (a, b) = (
        [lat.a[0] / nf, lat.a[1] / nf],
        [lat.b[0] / nf, lat.b[1] / nf],
    );
    let neg = |v: V| [-v[0], -v[1]];
    let bases = [
        (a, b),
        (b, a),
        (neg(a), b),
        (a, neg(b)),
        (neg(a), neg(b)),
        (neg(b), a),
        (b, neg(a)),
        (neg(b), neg(a)),
    ];
    let centre = Range {
        u0: -(n as i64),
        u1: n as i64,
        v0: -(n as i64),
        v1: n as i64,
    };
    let mut cands: Vec<Way> = vec![];
    for (u, v) in bases {
        let m = Map::Affine { o, u, v };
        let whole = range_of(o, u, v, res.w, res.h, 2);
        for r in [centre, whole] {
            left.take(r.cells())?;
            if let Some((d, z)) = locate(&fold(res, &m, r, n), &layout.pilot, n, None) {
                cands.push(Way {
                    cells: whole.cells(),
                    z,
                    u,
                    v,
                    d,
                });
            }
        }
    }
    cands.sort_by(|p, q| q.z.total_cmp(&p.z));
    trace!(
        "  orientations z: {:?}",
        cands.iter().take(6).map(|c| c.z).collect::<Vec<_>>()
    );
    let mut best: Vec<Way> = vec![];
    for c in cands {
        if c.z.is_nan() || c.z < 3.0 || best.len() == 3 {
            break;
        }
        if !best.iter().any(|w| (w.u, w.v) == (c.u, c.v)) {
            best.push(c);
        }
    }
    Some(best)
}

/// The key as the tile lies in one of `ways`: `Some(None)` if in none,
/// `None` when the budget is spent.
fn try_ways(
    res: &Gray,
    layout: &Layout,
    cp: f32,
    ways: &[Way],
    left: &mut Budget,
) -> Option<Option<Reading>> {
    for &Way { u, v, d, .. } in ways {
        let o2 = [
            res.w as f32 / 2.0 + d[0] * u[0] + d[1] * v[0],
            res.h as f32 / 2.0 + d[0] * u[1] + d[1] * v[1],
        ];
        let r = range_of(o2, u, v, res.w, res.h, 2);
        // Single-tile patches follow perspective best; 2 x 2-tile patches
        // see a weak mark better; the plain affine map is the fallback.
        let start = Map::Affine { o: o2, u, v };
        for t in [1, 2] {
            let Some((m, w)) = grow(res, &start, r, layout, cp, t, left)? else {
                continue;
            };
            for w in [Some(&w), None] {
                if let Some(found) = decode(res, &m, r, layout, cp, w, left)? {
                    return Some(Some(found));
                }
            }
        }
        if let Some(found) = decode(res, &start, r, layout, cp, None, left)? {
            return Some(Some(found));
        }
    }
    Some(None)
}

/// The pilot's local offset in the one-tile patch centred on `(pu, pv)`,
/// sampled at `m` shifted by `d0`: the total offset and its z-score.
fn patch_offset(
    res: &Gray,
    m: &Map,
    layout: &Layout,
    pu: i64,
    pv: i64,
    d0: V,
    window: i64,
    t: i64,
) -> Option<(V, f32)> {
    let n = layout.n;
    let ni = n as i64;
    let half = ni / 2 * t;
    let mut g = Zeroizing::new(vec![0f32; n * n]);
    let mut cnt = vec![0u32; n * n];
    let mut filled = 0;
    for j in -half..half {
        for i in -half..half {
            let (u, v) = (pu + i, pv + j);
            let [x, y] = m.at(u as f32 + d0[0], v as f32 + d0[1]);
            if let Some(val) = res.sample(x, y) {
                let k = (v.rem_euclid(ni) * ni + u.rem_euclid(ni)) as usize;
                g[k] += val;
                cnt[k] += 1;
                filled += 1;
            }
        }
    }
    if filled * 2 < (2 * half * 2 * half) as usize {
        return None;
    }
    for (a, &c) in g.iter_mut().zip(&cnt) {
        if c > 0 {
            *a /= c as f32;
        }
    }
    let (d, z) = locate(&g, &layout.pilot, n, Some(window))?;
    Some(([d0[0] + d[0], d0[1] + d[1]], z))
}

/// A pilot that stands out more than this (z-score) is there, not chance.
const Z: f32 = 5.5;

/// A perspective map grown from the centre: patches are visited nearest
/// first, each searched near the offset of its nearest found neighbour,
/// so the map follows a lean or a curl; then a homography is fitted to
/// all of them and checked once more. `Some(None)`: too few patches found;
/// `None`: the budget is spent.
fn grow(
    res: &Gray,
    start: &Map,
    r: Range,
    layout: &Layout,
    cp: f32,
    t: i64,
    left: &mut Budget,
) -> Option<Option<(Map, Weights)>> {
    let half = layout.n as i64 / 2 * t;
    // A patch is a fold of its cells and a search for the pilot (about two
    // more folds of a tile), and a look at each patch found before it.
    let cells = (layout.n * layout.n) as u64;
    let patches = r.cells() / (half * half) as u64 + 1;
    let pass = patches.saturating_mul(cells * (t * t) as u64 + 2 * cells);
    left.take(pass.saturating_add(patches.saturating_mul(patches.min(1 << 15)) / 8))?;
    let mut centres = vec![];
    let mut pv = r.v0 + half;
    while pv <= r.v1 - half {
        let mut pu = r.u0 + half;
        while pu <= r.u1 - half {
            centres.push((pu, pv));
            pu += half;
        }
        pv += half;
    }
    centres.sort_by_key(|&(u, v)| u * u + v * v);
    let mut found: Vec<(i64, i64, V, f32)> = vec![];
    for &(pu, pv) in &centres {
        let d0 = found
            .iter()
            .min_by_key(|f| (f.0 - pu).pow(2) + (f.1 - pv).pow(2))
            .map_or([0.0, 0.0], |f| f.2);
        if let Some((d, z)) = patch_offset(res, start, layout, pu, pv, d0, 4, t) {
            if z > Z {
                found.push((pu, pv, d, z));
            }
        }
    }
    trace!("  grow x{t}: {} of {} patches", found.len(), centres.len());
    if found.len() < 6 {
        return Some(None);
    }
    left.take(2 * pass)?;
    let pts: Vec<(V, V, f32)> = found
        .iter()
        .map(|&(pu, pv, d, z)| {
            (
                [pu as f32, pv as f32],
                start.at(pu as f32 + d[0], pv as f32 + d[1]),
                z,
            )
        })
        .collect();
    let Some(h) = Homog::fit(&pts, 1.5 * cp) else {
        return Some(None);
    };
    let m = Map::Homog(h);
    // once more on the fitted map, to tighten it
    let pts: Vec<(V, V, f32)> = centres
        .iter()
        .filter_map(|&(pu, pv)| {
            let (d, z) = patch_offset(res, &m, layout, pu, pv, [0.0, 0.0], 2, t)?;
            (z > Z).then(|| {
                (
                    [pu as f32, pv as f32],
                    m.at(pu as f32 + d[0], pv as f32 + d[1]),
                    z,
                )
            })
        })
        .collect();
    let m = if pts.len() < 6 {
        m
    } else {
        Homog::fit(&pts, 1.5 * cp).map_or(m, Map::Homog)
    };
    let w = Weights::measure(res, &m, r, layout, t);
    Some(Some((m, w)))
}

/// How strongly the mark shows in each patch (the pilot's z-score there),
/// so that folding trusts places where it survived (maximal-ratio
/// combining) and not a shadow the print filled in.
struct Weights {
    u0: i64,
    v0: i64,
    step: i64,
    cols: i64,
    rows: i64,
    w: Vec<f32>,
}

impl Weights {
    fn measure(res: &Gray, m: &Map, r: Range, layout: &Layout, t: i64) -> Weights {
        let half = layout.n as i64 / 2 * t;
        let (u0, v0) = (r.u0 + half, r.v0 + half);
        let cols = ((r.u1 - half - u0) / half + 1).max(1);
        let rows = ((r.v1 - half - v0) / half + 1).max(1);
        let mut w = Vec::with_capacity((cols * rows) as usize);
        for j in 0..rows {
            for i in 0..cols {
                let z = patch_offset(
                    res,
                    m,
                    layout,
                    u0 + i * half,
                    v0 + j * half,
                    [0.0, 0.0],
                    1,
                    t,
                )
                .map_or(0.0, |(_, z)| z);
                w.push((z - 2.0).max(0.0));
            }
        }
        if w.iter().all(|&v| v == 0.0) {
            w.iter_mut().for_each(|v| *v = 1.0);
        }
        Weights {
            u0,
            v0,
            step: half,
            cols,
            rows,
            w,
        }
    }

    fn at(&self, u: i64, v: i64) -> f32 {
        let i = ((u - self.u0) as f32 / self.step as f32).round() as i64;
        let j = ((v - self.v0) as f32 / self.step as f32).round() as i64;
        self.w[(j.clamp(0, self.rows - 1) * self.cols + i.clamp(0, self.cols - 1)) as usize]
    }
}

/// Undo the mixing of neighbouring cells (the reader's own filter, print
/// and camera blur): the pilot, which is known, shows how one cell spreads
/// over its 5 x 5 neighbours; then a regularised inverse filter.
fn equalize(f: &[f32], pilot: &[f32], n: usize) -> Zeroizing<Vec<f32>> {
    use fft::C;
    let c = Zeroizing::new(fft::xcorr(f, pilot, n));
    let ni = n as i64;
    let mut k = vec![C::default(); n * n];
    for dv in -2i64..=2 {
        for du in -2i64..=2 {
            let i = (dv.rem_euclid(ni) * ni + du.rem_euclid(ni)) as usize;
            k[i] = C::new(c[i], 0.0);
        }
    }
    let mut ff: Vec<C> = f.iter().map(|&v| C::new(v, 0.0)).collect();
    fft::fft2(&mut k, n, n, false);
    fft::fft2(&mut ff, n, n, false);
    let peak = k.iter().map(|v| v.norm2()).fold(0.0, f32::max);
    if peak <= 0.0 {
        return Zeroizing::new(f.to_vec());
    }
    let lambda = 0.05 * peak;
    for (a, kk) in ff.iter_mut().zip(&k) {
        let g = kk.conj();
        let d = kk.norm2() + lambda;
        *a = *a * C::new(g.re / d, g.im / d);
    }
    fft::fft2(&mut ff, n, n, true);
    let out = ff.iter().map(|v| v.re).collect();
    for v in &mut ff {
        v.re.zeroize();
        v.im.zeroize();
    }
    Zeroizing::new(out)
}

/// The key under map `m`: `Some(None)` if its check fails, `None` when the
/// budget is spent.
fn decode(
    res: &Gray,
    m: &Map,
    r: Range,
    layout: &Layout,
    cp: f32,
    w: Option<&Weights>,
    left: &mut Budget,
) -> Option<Option<Reading>> {
    let n = layout.n;
    // The folds below, and the Viterbi decodings (nothing beside them).
    left.take(r.cells().saturating_mul(1 + 3 * 25 + 1))?;
    // fine alignment: the sub-cell shift where the pilot is strongest
    let score = |off: V| {
        let f = fold_at(res, m, r, n, off, w);
        f.iter().zip(&layout.pilot).map(|(a, b)| a * b).sum::<f32>()
    };
    let mut best = ([0.0f32, 0.0f32], score([0.0, 0.0]));
    for step in [0.2f32, 0.1, 0.05] {
        let c = best.0;
        let offs: Vec<V> = (-2..=2)
            .flat_map(|dv| (-2..=2).map(move |du| (du, dv)))
            .map(|(du, dv)| [c[0] + du as f32 * step, c[1] + dv as f32 * step])
            .collect();
        // Scored on threads, chosen in order: as one at a time.
        for (off, sc) in offs.iter().zip(super::par::map(&offs, |&o| score(o))) {
            if sc > best.1 {
                best = (*off, sc);
            }
        }
    }
    trace!("  fine offset {:?}", best.0);
    let mut f = equalize(&fold_at(res, m, r, n, best.0, w), &layout.pilot, n);
    let beta = f.iter().zip(&layout.pilot).map(|(a, b)| a * b).sum::<f32>() / (n * n) as f32;
    for (v, p) in f.iter_mut().zip(&layout.pilot) {
        *v -= beta * p;
    }
    let mut l = Zeroizing::new(vec![0f32; CODED]);
    for i in 0..n * n {
        l[layout.bit[i] as usize] += layout.sign[i] * f[i];
    }
    #[cfg(test)]
    if std::env::var_os("VULTI_DEBUG").is_some() {
        let bits = conv::decode(&l);
        let rms = (l.iter().map(|v| v * v).sum::<f32>() / l.len() as f32).sqrt();
        let coded = conv::encode(&bits);
        let agree = l
            .iter()
            .zip(&coded)
            .filter(|(v, &c)| (**v > 0.0) == (c == 1))
            .count();
        let ideal: Vec<f32> = (0..n * n)
            .map(|i| {
                layout.sign[i]
                    * if coded[layout.bit[i] as usize] == 1 {
                        1.0
                    } else {
                        -1.0
                    }
            })
            .collect();
        let dot: f32 = f.iter().zip(&ideal).map(|(a, b)| a * b).sum();
        let ff: f32 = f.iter().map(|a| a * a).sum();
        let corr = dot / (ff * (n * n) as f32).sqrt().max(1e-9);
        eprintln!(
            "  decode: rms {rms:.3}, hard agreement {agree}/{}, cell corr {corr:.3}",
            l.len()
        );
    }
    // Each scramble in turn: its flipped bits change sign back.
    for s in 0..SCRAMBLES {
        let mut l = l.clone();
        for (v, m) in l.iter_mut().zip(scramble_mask(s)) {
            if m == 1 {
                *v = -*v;
            }
        }
        let bits = Zeroizing::new(conv::decode(&l));
        let Some(key) = key_of(&bits) else {
            continue;
        };
        let coded = Zeroizing::new(conv::encode(&bits));
        // Each soft value on its bit's side.
        for (v, &c) in l.iter_mut().zip(coded.iter()) {
            if c != 1 {
                *v = -*v;
            }
        }
        let ys = l;
        let mean = ys.iter().sum::<f32>() / ys.len() as f32;
        let var = ys.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / ys.len() as f32;
        return Some(Some(Reading {
            key: *key,
            snr: mean / var.sqrt().max(1e-9),
            cell_px: cp,
        }));
    }
    Some(None)
}

/// A plane-to-plane perspective map, in normalised coordinates.
#[derive(Clone, Debug)]
struct Homog {
    h: [f64; 8],
    cu: f64,
    cv: f64,
    su: f64,
    cx: f64,
    cy: f64,
    sx: f64,
}

impl Homog {
    fn at(&self, u: f32, v: f32) -> V {
        let h = &self.h;
        let (a, b) = (
            (u as f64 - self.cu) / self.su,
            (v as f64 - self.cv) / self.su,
        );
        let d = h[6] * a + h[7] * b + 1.0;
        let x = (h[0] * a + h[1] * b + h[2]) / d;
        let y = (h[3] * a + h[4] * b + h[5]) / d;
        [
            (self.cx + self.sx * x) as f32,
            (self.cy + self.sx * y) as f32,
        ]
    }

    /// Weighted least squares, then once more without the points that
    /// miss by more than `tol` pixels.
    fn fit(pts: &[(V, V, f32)], tol: f32) -> Option<Homog> {
        let first = Self::fit_once(pts)?;
        let kept: Vec<_> = pts
            .iter()
            .copied()
            .filter(|(p, q, _)| {
                let e = first.at(p[0], p[1]);
                len([e[0] - q[0], e[1] - q[1]]) <= tol
            })
            .collect();
        if kept.len() < 6 {
            return Some(first);
        }
        Self::fit_once(&kept)
    }

    fn fit_once(pts: &[(V, V, f32)]) -> Option<Homog> {
        let k = pts.len() as f64;
        let cu = pts.iter().map(|p| p.0[0] as f64).sum::<f64>() / k;
        let cv = pts.iter().map(|p| p.0[1] as f64).sum::<f64>() / k;
        let cx = pts.iter().map(|p| p.1[0] as f64).sum::<f64>() / k;
        let cy = pts.iter().map(|p| p.1[1] as f64).sum::<f64>() / k;
        let rms = |f: &dyn Fn(&(V, V, f32)) -> (f64, f64)| {
            (pts.iter()
                .map(|p| {
                    let (a, b) = f(p);
                    a * a + b * b
                })
                .sum::<f64>()
                / k)
                .sqrt()
                .max(1e-9)
        };
        let su = rms(&|p| (p.0[0] as f64 - cu, p.0[1] as f64 - cv));
        let sx = rms(&|p| (p.1[0] as f64 - cx, p.1[1] as f64 - cy));
        let mut ata = [[0f64; 8]; 8];
        let mut atb = [0f64; 8];
        for (p, q, w) in pts {
            let (a, b) = ((p[0] as f64 - cu) / su, (p[1] as f64 - cv) / su);
            let (x, y) = ((q[0] as f64 - cx) / sx, (q[1] as f64 - cy) / sx);
            let w = *w as f64;
            for (row, rhs) in [
                ([a, b, 1.0, 0.0, 0.0, 0.0, -a * x, -b * x], x),
                ([0.0, 0.0, 0.0, a, b, 1.0, -a * y, -b * y], y),
            ] {
                for i in 0..8 {
                    for j in 0..8 {
                        ata[i][j] += w * row[i] * row[j];
                    }
                    atb[i] += w * row[i] * rhs;
                }
            }
        }
        let h = solve(ata, atb)?;
        Some(Homog {
            h,
            cu,
            cv,
            su,
            cx,
            cy,
            sx,
        })
    }
}

fn solve(mut a: [[f64; 8]; 8], mut b: [f64; 8]) -> Option<[f64; 8]> {
    for c in 0..8 {
        let p = (c..8).max_by(|&i, &j| a[i][c].abs().total_cmp(&a[j][c].abs()))?;
        if a[p][c].abs() < 1e-12 {
            return None;
        }
        a.swap(c, p);
        b.swap(c, p);
        for r in c + 1..8 {
            let f = a[r][c] / a[c][c];
            for k in c..8 {
                a[r][k] -= f * a[c][k];
            }
            b[r] -= f * b[c];
        }
    }
    let mut x = [0f64; 8];
    for c in (0..8).rev() {
        let s: f64 = (c + 1..8).map(|k| a[c][k] * x[k]).sum();
        x[c] = (b[c] - s) / a[c][c];
    }
    Some(x)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A lattice with no area, or an edge that is not a number, gives
    /// ranges past any integer: they used to overflow (a panic in debug, a
    /// range the wrong way round in release).
    #[test]
    fn a_map_with_no_area_has_a_range_that_does_not_wrap() {
        for a in [
            [1e-30f32, 0.0],
            [0.0, 0.0],
            [f32::NAN, 1.0],
            [f32::INFINITY, 1.0],
        ] {
            for b in [[1e-30f32, 0.0], [0.0, 1e-30], [1.0, 1.0], [-1e30, 1.0]] {
                for o in [[1024.0, 768.0], [-1e30, 5.0], [f32::NAN, 0.0]] {
                    let r = range_of(o, a, b, 2048, 1536, 2);
                    for (x, y) in [(r.u0, r.u1), (r.v0, r.v1)] {
                        assert!(x <= y || (x > 1 << 40 && y < -(1 << 40)), "{r:?}");
                    }
                }
            }
        }
    }

    #[test]
    fn a_lattice_that_cannot_be_the_tile_is_not_tried() {
        let y = Gray::new(256, 256, 0.5);
        for (a, b) in [
            ([1e6f32, 0.0], [0.0f32, 1.0]),
            ([f32::NAN, 0.0], [0.0, 100.0]),
            ([f32::INFINITY, 0.0], [0.0, 100.0]),
            ([10.0, 0.0], [0.0, 10.0]),
        ] {
            assert!(cell_of(&Lattice { a, b }, &y, 32).is_none());
        }
    }
}
