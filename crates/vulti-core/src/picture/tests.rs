//! Round trips of every style through the changes a picture meets: resizing,
//! JPEG, screenshots (margins and bars), blur and damage.

use super::*;
use rand_core::{OsRng, RngCore};

pub struct Img {
    pub w: usize,
    pub h: usize,
    pub px: Vec<u8>,
}

fn body() -> [u8; BODY] {
    let mut b = [0u8; BODY];
    OsRng.fill_bytes(&mut b);
    b
}

fn pic(body: &[u8; BODY], style: usize, seed: u64, size: usize) -> Img {
    Img { w: size, h: size, px: render_style(body, style, seed, size as u32) }
}

fn reads(img: &Img) -> Option<[u8; BODY]> {
    read(&img.px, img.w, img.h)
}

/// Box filter down by an integer factor.
fn shrink(img: &Img, k: usize) -> Img {
    let (w, h) = (img.w / k, img.h / k);
    let mut px = vec![255u8; w * h * 4];
    for y in 0..h {
        for x in 0..w {
            for c in 0..3 {
                let mut s = 0u32;
                for yy in 0..k {
                    for xx in 0..k {
                        s += img.px[((y * k + yy) * img.w + x * k + xx) * 4 + c] as u32;
                    }
                }
                px[(y * w + x) * 4 + c] = (s / (k * k) as u32) as u8;
            }
        }
    }
    Img { w, h, px }
}

/// Bilinear resize to `w` x `h` (any ratio).
pub fn resize(img: &Img, w: usize, h: usize) -> Img {
    let mut px = vec![255u8; w * h * 4];
    for y in 0..h {
        for x in 0..w {
            let sx = ((x as f32 + 0.5) * img.w as f32 / w as f32 - 0.5).clamp(0.0, (img.w - 1) as f32);
            let sy = ((y as f32 + 0.5) * img.h as f32 / h as f32 - 0.5).clamp(0.0, (img.h - 1) as f32);
            let (x0, y0) = (sx as usize, sy as usize);
            let (x1, y1) = ((x0 + 1).min(img.w - 1), (y0 + 1).min(img.h - 1));
            let (fx, fy) = (sx - x0 as f32, sy - y0 as f32);
            for c in 0..3 {
                let g = |xx: usize, yy: usize| img.px[(yy * img.w + xx) * 4 + c] as f32;
                let v = (g(x0, y0) * (1.0 - fx) + g(x1, y0) * fx) * (1.0 - fy) + (g(x0, y1) * (1.0 - fx) + g(x1, y1) * fx) * fy;
                px[(y * w + x) * 4 + c] = v.round() as u8;
            }
        }
    }
    Img { w, h, px }
}

/// 3x3 box blur.
fn blur(img: &Img) -> Img {
    let mut px = img.px.clone();
    for y in 1..img.h - 1 {
        for x in 1..img.w - 1 {
            for c in 0..3 {
                let mut s = 0u32;
                for dy in 0..3 {
                    for dx in 0..3 {
                        s += img.px[((y + dy - 1) * img.w + x + dx - 1) * 4 + c] as u32;
                    }
                }
                px[(y * img.w + x) * 4 + c] = (s / 9) as u8;
            }
        }
    }
    Img { w: img.w, h: img.h, px }
}

/// Inside a phone-like screenshot: a white bar on top, a dark bar at the
/// bottom, grey sides.
fn screenshot(img: &Img) -> Img {
    let (w, h) = (img.w + 120, img.h + 700);
    let mut px = vec![255u8; w * h * 4];
    for y in 0..h {
        for x in 0..w {
            let i = (y * w + x) * 4;
            let v = if y < 160 { 250 } else if y > h - 240 { 20 } else { 128 };
            px[i..i + 3].copy_from_slice(&[v, v, v]);
        }
    }
    for y in 0..img.h {
        let (src, dst) = (y * img.w * 4, ((y + 260) * w + 60) * 4);
        px[dst..dst + img.w * 4].copy_from_slice(&img.px[src..src + img.w * 4]);
    }
    // Status-bar text in the white bar.
    for k in 0..20 {
        for y in 60..90 {
            for x in 40 + k * 30..55 + k * 30 {
                let i = (y * w + x) * 4;
                px[i..i + 3].copy_from_slice(&[10, 10, 10]);
            }
        }
    }
    Img { w, h, px }
}

/// Paint `n` squares of a cell's size over the data area in random colours.
fn damage(img: &mut Img, n: usize) {
    let side = (A_SIDE * img.w as f32 / 26.0) as usize;
    for _ in 0..n {
        let x0 = (D0 * img.w as f32) as usize + (OsRng.next_u32() as usize) % ((A_SIDE * img.w as f32) as usize - side);
        let y0 = (D0 * img.h as f32) as usize + (OsRng.next_u32() as usize) % ((A_SIDE * img.h as f32) as usize - side);
        let col = [OsRng.next_u32() as u8, OsRng.next_u32() as u8, OsRng.next_u32() as u8];
        for y in y0..y0 + side {
            for x in x0..x0 + side {
                let i = (y * img.w + x) * 4;
                img.px[i..i + 3].copy_from_slice(&col);
            }
        }
    }
}

const A_SIDE: f32 = D1 - D0;

// ---------------------------------------------------------------- JPEG

const LUMA_Q: [u16; 64] = [
    16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62,
    18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112,
    100, 103, 99,
];
const CHROMA_Q: [u16; 64] = [
    17, 18, 24, 47, 99, 99, 99, 99, 18, 21, 26, 66, 99, 99, 99, 99, 24, 26, 56, 99, 99, 99, 99, 99, 47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
];

fn table(base: &[u16; 64], quality: u32) -> [f32; 64] {
    let scale = if quality < 50 { 5000 / quality } else { 200 - 2 * quality };
    let mut t = [0f32; 64];
    for i in 0..64 {
        t[i] = ((base[i] as u32 * scale + 50) / 100).clamp(1, 255) as f32;
    }
    t
}

/// One plane through 8x8 DCT, quantization and back (separable).
fn jpeg_plane(plane: &mut [f32], w: usize, h: usize, q: &[f32; 64]) {
    // m[u][x] = C(u)/2 cos((2x+1)u pi/16): the orthonormal 1-D DCT.
    let mut m = [[0f32; 8]; 8];
    for u in 0..8 {
        for x in 0..8 {
            let c = if u == 0 { std::f32::consts::FRAC_1_SQRT_2 } else { 1.0 };
            m[u][x] = 0.5 * c * (((2 * x + 1) as f32 * u as f32 * std::f32::consts::PI) / 16.0).cos();
        }
    }
    let mut blk = [[0f32; 8]; 8];
    let mut tmp = [[0f32; 8]; 8];
    for by in (0..h).step_by(8) {
        for bx in (0..w).step_by(8) {
            for y in 0..8 {
                for x in 0..8 {
                    blk[y][x] = plane[(by + y).min(h - 1) * w + (bx + x).min(w - 1)] - 128.0;
                }
            }
            // Forward: rows, then columns.
            for y in 0..8 {
                for u in 0..8 {
                    tmp[y][u] = (0..8).map(|x| m[u][x] * blk[y][x]).sum();
                }
            }
            for u in 0..8 {
                for v in 0..8 {
                    let c: f32 = (0..8).map(|y| m[v][y] * tmp[y][u]).sum();
                    let k = q[v * 8 + u];
                    blk[v][u] = (c / k).round() * k;
                }
            }
            // Inverse: columns, then rows.
            for u in 0..8 {
                for y in 0..8 {
                    tmp[y][u] = (0..8).map(|v| m[v][y] * blk[v][u]).sum();
                }
            }
            for y in 0..8 {
                for x in 0..8 {
                    if by + y < h && bx + x < w {
                        let s: f32 = (0..8).map(|u| m[u][x] * tmp[y][u]).sum();
                        plane[(by + y) * w + bx + x] = s + 128.0;
                    }
                }
            }
        }
    }
}

/// What a baseline JPEG at `quality` does to the pixels (YCbCr, 4:2:0
/// chroma, the standard tables); entropy coding is lossless and left out.
pub fn jpeg(img: &Img, quality: u32) -> Img {
    let (w, h) = (img.w, img.h);
    let (mut yp, mut cb, mut cr) = (vec![0f32; w * h], vec![0f32; w * h], vec![0f32; w * h]);
    for i in 0..w * h {
        let (r, g, b) = (img.px[i * 4] as f32, img.px[i * 4 + 1] as f32, img.px[i * 4 + 2] as f32);
        yp[i] = 0.299 * r + 0.587 * g + 0.114 * b;
        cb[i] = 128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b;
        cr[i] = 128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b;
    }
    let (cw, ch) = (w.div_ceil(2), h.div_ceil(2));
    let sub = |p: &[f32]| {
        let mut o = vec![0f32; cw * ch];
        for y in 0..ch {
            for x in 0..cw {
                let mut s = 0.0;
                for (dx, dy) in [(0, 0), (1, 0), (0, 1), (1, 1)] {
                    s += p[(2 * y + dy).min(h - 1) * w + (2 * x + dx).min(w - 1)];
                }
                o[y * cw + x] = s / 4.0;
            }
        }
        o
    };
    let (mut cb2, mut cr2) = (sub(&cb), sub(&cr));
    jpeg_plane(&mut yp, w, h, &table(&LUMA_Q, quality));
    jpeg_plane(&mut cb2, cw, ch, &table(&CHROMA_Q, quality));
    jpeg_plane(&mut cr2, cw, ch, &table(&CHROMA_Q, quality));
    let mut px = vec![255u8; w * h * 4];
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            let (yy, b, r) = (yp[i], cb2[(y / 2) * cw + x / 2] - 128.0, cr2[(y / 2) * cw + x / 2] - 128.0);
            let q = |v: f32| v.round().clamp(0.0, 255.0) as u8;
            px[i * 4] = q(yy + 1.402 * r);
            px[i * 4 + 1] = q(yy - 0.344136 * b - 0.714136 * r);
            px[i * 4 + 2] = q(yy + 1.772 * b);
        }
    }
    Img { w, h, px }
}

// ---------------------------------------------------------------- tests

#[test]
fn every_style_round_trips() {
    for style in 0..STYLES.len() {
        for round in 0..8 {
            let b = body();
            let size = [640, 800, 1024, 900][round % 4];
            let img = pic(&b, style, OsRng.next_u64(), size);
            assert_eq!(reads(&img), Some(b), "{} round {round} at {size}", STYLES[style].name);
        }
    }
}

#[test]
fn random_style_and_palette_round_trip() {
    for _ in 0..40 {
        let b = body();
        let px = render(&b, OsRng.next_u64(), 720);
        assert_eq!(read(&px, 720, 720), Some(b));
    }
}

fn survives(name: &str, change: impl Fn(&Img) -> Img) {
    for style in 0..STYLES.len() {
        for _ in 0..2 {
            let b = body();
            let img = pic(&b, style, OsRng.next_u64(), 1024);
            assert_eq!(reads(&change(&img)), Some(b), "{} after {name}", STYLES[style].name);
        }
    }
}

#[test]
fn survives_half_size() {
    survives("50% downscale", |i| shrink(i, 2));
}

#[test]
fn survives_upscale_and_odd_ratios() {
    survives("1.5x upscale", |i| resize(i, i.w * 3 / 2, i.h * 3 / 2));
    survives("non-uniform resize", |i| resize(i, i.w * 7 / 10, i.h * 3 / 4));
}

#[test]
fn survives_jpeg_70() {
    survives("JPEG quality 70", |i| jpeg(i, 70));
}

#[test]
fn survives_screenshots() {
    survives("screenshot margins", screenshot);
    survives("shrunk, JPEG 70, in a screenshot", |i| screenshot(&jpeg(&shrink(i, 2), 70)));
}

#[test]
fn survives_blur() {
    survives("3x3 blur", blur);
    survives("blur at 60%", |i| blur(&resize(i, i.w * 6 / 10, i.h * 6 / 10)));
}

#[test]
fn survives_damaged_cells() {
    survives("20 painted squares", |i| {
        let mut j = Img { w: i.w, h: i.h, px: i.px.clone() };
        damage(&mut j, 20);
        j
    });
}

#[test]
fn nothing_in_other_images() {
    let (w, h) = (900, 700);
    let mut noise = vec![255u8; w * h * 4];
    OsRng.fill_bytes(&mut noise);
    assert_eq!(read(&noise, w, h), None);
    let gradient: Vec<u8> = (0..w * h).flat_map(|i| [(i % w * 255 / w) as u8, (i / w * 255 / h) as u8, 90, 255]).collect();
    assert_eq!(read(&gradient, w, h), None);
    // A plain frame with nothing inside.
    let mut c = raster::Canvas::new(800, 800, [240, 236, 220]);
    let (a, b, t) = (F0 * 800.0, (1.0 - F0) * 800.0, FT * 800.0);
    c.rect(a, a, b, a + t, 0.0, [30, 30, 60]);
    c.rect(a, b - t, b, b, 0.0, [30, 30, 60]);
    c.rect(a, a, a + t, b, 0.0, [30, 30, 60]);
    c.rect(b - t, a, b, b, 0.0, [30, 30, 60]);
    assert_eq!(read(&c.px, 800, 800), None);
}

#[test]
fn every_style_with_random_marks_reads_nothing() {
    for style in 0..STYLES.len() {
        for _ in 0..3 {
            let mut word = [0u8; 80];
            OsRng.fill_bytes(&mut word);
            let px = render_raw_word(&word, style, OsRng.next_u64(), 800);
            assert_eq!(read(&px, 800, 800), None, "{}", STYLES[style].name);
        }
    }
}

#[test]
fn a_wrong_check_reads_nothing() {
    for style in 0..STYLES.len() {
        let b = body();
        let mut msg = b.to_vec();
        let mut bad = check(&b);
        bad[0] ^= 1;
        msg.extend_from_slice(&bad);
        let word = rs::encode(&msg, PARITY);
        let w = whitening();
        let mut drawn = [0u8; 80];
        for i in 0..80 {
            drawn[i] = word[i] ^ w[i];
        }
        let px = render_raw_word(&drawn, style, OsRng.next_u64(), 800);
        assert_eq!(read(&px, 800, 800), None, "{}", STYLES[style].name);
        // The same picture with the right check reads.
        assert_eq!(test_codeword(&b)[..BODY], drawn[..BODY]);
    }
}

#[test]
fn two_pictures_of_one_key_differ_and_read_the_same() {
    let b = body();
    for _ in 0..6 {
        let (s1, s2) = (OsRng.next_u64(), OsRng.next_u64());
        let p1 = render(&b, s1, 600);
        let p2 = render(&b, s2, 600);
        let differ = p1.chunks(4).zip(p2.chunks(4)).filter(|(a, c)| a.iter().zip(c.iter()).any(|(x, y)| x.abs_diff(*y) > 24)).count();
        // Two sparse pictures on like grounds (night sky, rain) share most
        // of their pixels: about 1 in 22 differ at the least.
        assert!(differ > 600 * 600 / 100, "only {differ} pixels differ");
        assert_eq!(read(&p1, 600, 600), Some(b));
        assert_eq!(read(&p2, 600, 600), Some(b));
    }
}

#[test]
fn palettes_keep_their_contrast() {
    let mut rng = Rng::new(OsRng.next_u64());
    for _ in 0..2000 {
        let dark = [None, Some(true), Some(false)][rng.below(3)];
        let p = Palette::random(&mut rng, dark);
        assert!((1..=3).contains(&p.marks.len()));
        let g = luma(p.ground);
        let side = luma(p.marks[0]) > g;
        for m in &p.marks {
            assert!((luma(*m) - g).abs() >= MIN_CONTRAST, "{:?} on {:?}", m, p.ground);
            assert_eq!(luma(*m) > g, side);
        }
        if let Some(d) = dark {
            assert_eq!(side, d);
        }
    }
}

/// Writes two pictures of every style to $VULTI_PICTURES (PPM), and a
/// contact sheet of them, to look at.
#[test]
fn write_samples() {
    let Ok(dir) = std::env::var("VULTI_PICTURES") else { return };
    let b = body();
    let ppm = |name: String, img: &Img| {
        let mut out = format!("P6\n{} {}\n255\n", img.w, img.h).into_bytes();
        for c in img.px.chunks(4) {
            out.extend_from_slice(&c[..3]);
        }
        std::fs::write(format!("{dir}/{name}.ppm"), out).unwrap();
    };
    let n = STYLES.len();
    let t = 340;
    let mut sheet = Img { w: 6 * t, h: n.div_ceil(3) * t, px: vec![255; 6 * t * n.div_ceil(3) * t * 4] };
    for style in 0..n {
        for k in 0..2 {
            let img = pic(&b, style, OsRng.next_u64(), 1020);
            ppm(format!("{style}-{}-{k}", STYLES[style].name.replace(' ', "_")), &img);
            let small = shrink(&img, 3);
            let (cx, cy) = (((style % 3) * 2 + k) * t, (style / 3) * t);
            for y in 0..t {
                let d = ((cy + y) * sheet.w + cx) * 4;
                sheet.px[d..d + t * 4].copy_from_slice(&small.px[y * t * 4..(y + 1) * t * 4]);
            }
        }
    }
    ppm("sheet".into(), &sheet);
}

/// How small a picture still reads, and whether a slight rotation does
/// (VULTI_PROBE=1, prints a table; nothing is asserted).
#[test]
fn probe_limits() {
    if std::env::var("VULTI_PROBE").is_err() {
        return;
    }
    for style in 0..STYLES.len() {
        let mut row = format!("{:12}", STYLES[style].name);
        for target in [700usize, 560, 480, 400, 340] {
            let mut ok = 0;
            for _ in 0..3 {
                let b = body();
                let img = pic(&b, style, OsRng.next_u64(), 1400);
                if reads(&resize(&img, target, target)) == Some(b) {
                    ok += 1;
                }
            }
            row += &format!(" {target}:{ok}/3");
        }
        let b = body();
        let img = pic(&b, style, OsRng.next_u64(), 1024);
        for deg in [0.3f32, 0.6, 1.0] {
            let mut r = Img { w: img.w, h: img.h, px: img.px.clone() };
            let a = deg.to_radians();
            for y in 0..img.h {
                for x in 0..img.w {
                    let (cx, cy) = (x as f32 - 512.0, y as f32 - 512.0);
                    let sx = (cx * a.cos() - cy * a.sin() + 512.0).round() as isize;
                    let sy = (cx * a.sin() + cy * a.cos() + 512.0).round() as isize;
                    let i = (y * img.w + x) * 4;
                    if sx >= 0 && sy >= 0 && (sx as usize) < img.w && (sy as usize) < img.h {
                        let j = (sy as usize * img.w + sx as usize) * 4;
                        r.px[i..i + 4].copy_from_slice(&img.px[j..j + 4]);
                    }
                }
            }
            row += &format!(" rot{deg}:{}", reads(&r) == Some(b));
        }
        println!("{row}");
    }
}
