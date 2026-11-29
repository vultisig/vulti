//! A small anti-aliased rasterizer: shapes are given by signed distance in
//! pixels and blended over an RGBA canvas (straight alpha, always opaque).

pub type Rgb = [u8; 3];

#[derive(Clone, Copy, Debug)]
pub struct P {
    pub x: f32,
    pub y: f32,
}

pub fn p(x: f32, y: f32) -> P {
    P { x, y }
}

pub struct Canvas {
    pub w: usize,
    pub h: usize,
    pub px: Vec<u8>,
}

fn seg_dist(q: P, a: P, b: P) -> f32 {
    let (dx, dy) = (b.x - a.x, b.y - a.y);
    let len2 = dx * dx + dy * dy;
    let t = if len2 > 0.0 {
        (((q.x - a.x) * dx + (q.y - a.y) * dy) / len2).clamp(0.0, 1.0)
    } else {
        0.0
    };
    let (ex, ey) = (q.x - a.x - t * dx, q.y - a.y - t * dy);
    (ex * ex + ey * ey).sqrt()
}

impl Canvas {
    pub fn new(w: usize, h: usize, ground: Rgb) -> Self {
        let mut px = vec![255u8; w * h * 4];
        for c in px.as_chunks_mut::<4>().0 {
            c[..3].copy_from_slice(&ground);
        }
        Canvas { w, h, px }
    }

    #[inline]
    pub fn blend(&mut self, x: usize, y: usize, col: Rgb, a: f32) {
        if a <= 0.0 {
            return;
        }
        let i = (y * self.w + x) * 4;
        let a = a.min(1.0);
        for k in 0..3 {
            let old = self.px[i + k] as f32;
            self.px[i + k] = (old + (col[k] as f32 - old) * a).round() as u8;
        }
    }

    /// Paint where `dist` (signed, in pixels, negative inside) says, within
    /// the box `x0..x1`, `y0..y1`.
    pub fn fill(&mut self, x0: f32, y0: f32, x1: f32, y1: f32, col: Rgb, dist: impl Fn(P) -> f32) {
        let xa = (x0.floor() - 1.0).max(0.0) as usize;
        let ya = (y0.floor() - 1.0).max(0.0) as usize;
        let xb = ((x1.ceil() + 1.0).max(0.0) as usize).min(self.w);
        let yb = ((y1.ceil() + 1.0).max(0.0) as usize).min(self.h);
        for y in ya..yb {
            for x in xa..xb {
                let d = dist(p(x as f32 + 0.5, y as f32 + 0.5));
                self.blend(x, y, col, 0.5 - d);
            }
        }
    }

    pub fn disc(&mut self, c: P, r: f32, col: Rgb) {
        self.fill(c.x - r, c.y - r, c.x + r, c.y + r, col, |q| {
            ((q.x - c.x).powi(2) + (q.y - c.y).powi(2)).sqrt() - r
        });
    }

    /// A stroke with round caps.
    pub fn line(&mut self, a: P, b: P, width: f32, col: Rgb) {
        let h = width / 2.0;
        self.fill(
            a.x.min(b.x) - h,
            a.y.min(b.y) - h,
            a.x.max(b.x) + h,
            a.y.max(b.y) + h,
            col,
            |q| seg_dist(q, a, b) - h,
        );
    }

    pub fn polyline(&mut self, pts: &[P], width: f32, col: Rgb) {
        for w in pts.windows(2) {
            self.line(w[0], w[1], width, col);
        }
    }

    /// An arc of radius `r` around `c` from angle `a0` to `a1` (radians,
    /// `a0 < a1`, y down), round caps.
    pub fn arc(&mut self, c: P, r: f32, a0: f32, a1: f32, width: f32, col: Rgb) {
        let h = width / 2.0;
        let e0 = p(c.x + r * a0.cos(), c.y + r * a0.sin());
        let e1 = p(c.x + r * a1.cos(), c.y + r * a1.sin());
        let ext = r + h;
        let tau = std::f32::consts::TAU;
        self.fill(c.x - ext, c.y - ext, c.x + ext, c.y + ext, col, |q| {
            let (dx, dy) = (q.x - c.x, q.y - c.y);
            let mut ang = dy.atan2(dx);
            while ang < a0 {
                ang += tau;
            }
            if ang <= a1 {
                ((dx * dx + dy * dy).sqrt() - r).abs() - h
            } else {
                let d0 = ((q.x - e0.x).powi(2) + (q.y - e0.y).powi(2)).sqrt();
                let d1 = ((q.x - e1.x).powi(2) + (q.y - e1.y).powi(2)).sqrt();
                d0.min(d1) - h
            }
        });
    }

    /// A filled polygon (any simple polygon).
    pub fn polygon(&mut self, pts: &[P], col: Rgb) {
        let x0 = pts.iter().map(|q| q.x).fold(f32::MAX, f32::min);
        let x1 = pts.iter().map(|q| q.x).fold(f32::MIN, f32::max);
        let y0 = pts.iter().map(|q| q.y).fold(f32::MAX, f32::min);
        let y1 = pts.iter().map(|q| q.y).fold(f32::MIN, f32::max);
        self.fill(x0, y0, x1, y1, col, |q| {
            let mut d = f32::MAX;
            let mut inside = false;
            let n = pts.len();
            for i in 0..n {
                let (a, b) = (pts[i], pts[(i + 1) % n]);
                d = d.min(seg_dist(q, a, b));
                if (a.y > q.y) != (b.y > q.y) && q.x < (b.x - a.x) * (q.y - a.y) / (b.y - a.y) + a.x
                {
                    inside = !inside;
                }
            }
            if inside {
                -d
            } else {
                d
            }
        });
    }

    /// A filled ellipse with radii `rx`, `ry`, turned by `rot` radians.
    pub fn ellipse(&mut self, c: P, rx: f32, ry: f32, rot: f32, col: Rgb) {
        let (s, k) = rot.sin_cos();
        let m = rx.max(ry);
        let mn = rx.min(ry);
        self.fill(c.x - m, c.y - m, c.x + m, c.y + m, col, |q| {
            let (dx, dy) = (q.x - c.x, q.y - c.y);
            let (u, v) = (dx * k + dy * s, -dx * s + dy * k);
            ((u / rx).powi(2) + (v / ry).powi(2))
                .sqrt()
                .mul_add(mn, -mn)
        });
    }

    /// An axis-aligned rectangle with corner radius `r`.
    pub fn rect(&mut self, x0: f32, y0: f32, x1: f32, y1: f32, r: f32, col: Rgb) {
        let (cx, cy) = ((x0 + x1) / 2.0, (y0 + y1) / 2.0);
        let (hx, hy) = ((x1 - x0) / 2.0 - r, (y1 - y0) / 2.0 - r);
        self.fill(x0, y0, x1, y1, col, |q| {
            let dx = (q.x - cx).abs() - hx;
            let dy = (q.y - cy).abs() - hy;
            let out = (dx.max(0.0).powi(2) + dy.max(0.0).powi(2)).sqrt();
            out + dx.max(dy).min(0.0) - r
        });
    }
}
