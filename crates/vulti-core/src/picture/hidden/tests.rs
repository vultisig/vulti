use super::attack::{self, Printer};
use super::image::Gray;
use super::*;
use crate::picture::Rng;

/// A stand-in photo: smooth gradients, a few soft shapes, some fine
/// texture, and a flat sky band.
fn photo(w: usize, h: usize, seed: u64) -> Vec<u8> {
    let mut rng = Rng::new(seed);
    let blobs: Vec<(f32, f32, f32, f32)> = (0..12)
        .map(|_| {
            (
                rng.f() * w as f32,
                rng.f() * h as f32,
                20.0 + rng.f() * w as f32 / 4.0,
                rng.f() - 0.5,
            )
        })
        .collect();
    let mut out = vec![0u8; w * h * 4];
    for y in 0..h {
        for x in 0..w {
            let (xf, yf) = (x as f32, y as f32);
            let mut v = 0.3 + 0.4 * yf / h as f32;
            for &(bx, by, r, a) in &blobs {
                let d = ((xf - bx).powi(2) + (yf - by).powi(2)).sqrt();
                v += a * 0.5 * (1.0 - (d / r).min(1.0));
            }
            if yf > h as f32 * 0.35 {
                v += 0.05 * (rng.f() - 0.5);
            }
            let i = 4 * (y * w + x);
            let v = v.clamp(0.0, 1.0);
            out[i] = (v * 230.0) as u8;
            out[i + 1] = (v * 255.0) as u8;
            out[i + 2] = (v * 200.0 + 30.0) as u8;
            out[i + 3] = 255;
        }
    }
    out
}

const SMALL: Params = Params {
    cells: 32,
    cell_px: 4.0,
    pilot: 0.3,
};

fn key(seed: u64) -> [u8; KEY] {
    let mut rng = Rng::new(seed);
    std::array::from_fn(|_| rng.next() as u8)
}

#[test]
fn reads_back_clean_and_after_jpeg() {
    let (w, h) = (640, 512);
    let k = key(1);
    let img = embed(&photo(w, h, 9), w, h, &k, &SMALL, &BOOST[1]);
    let r = read(&img, w, h, &SMALL).expect("reads clean");
    assert_eq!(r.key, k);
    assert!((r.cell_px - 4.0).abs() < 0.1, "{r:?}");
    let g = attack::jpeg(&Gray::from_rgba(&img, w, h), 60);
    assert_eq!(read_gray(&g, &SMALL).expect("reads after JPEG").key, k);
}

#[test]
fn reads_after_crop_scale_and_turn() {
    let (w, h) = (640, 512);
    let k = key(2);
    let g = Gray::from_rgba(&embed(&photo(w, h, 4), w, h, &k, &SMALL, &BOOST[2]), w, h);
    // crop an odd corner off, shrink to 80%
    let c = g.crop(37, 21, 560, 470);
    let s = c.resize(448, 376);
    assert_eq!(read_gray(&s, &SMALL).expect("crop + shrink").key, k);
    // a quarter turn and a mirror
    let mut t = Gray::new(g.h, g.w, 0.0);
    for y in 0..g.h {
        for x in 0..g.w {
            t.px[x * g.h + y] = g.get(x, y);
        }
    }
    assert_eq!(read_gray(&t, &SMALL).expect("transposed").key, k);
}

#[test]
fn reads_a_photographed_print() {
    let (w, h) = (640, 640);
    let k = key(3);
    let g = Gray::from_rgba(&embed(&photo(w, h, 5), w, h, &k, &SMALL, &BOOST[3]), w, h);
    let tilt: f32 = std::env::var("TILT").map_or(0.15, |v| v.parse().unwrap());
    let p = attack::print_photo(&g, Printer::Inkjet, 700.0, tilt, 5.0, 1);
    assert_eq!(read_gray(&p, &SMALL).expect("print photo").key, k);
}

/// What the app does: a gallery picture of any size is scaled to 2048,
/// checked, and the key read back from a far photo of its print and from
/// a small screenshot. Slow without optimisation.
#[test]
#[cfg_attr(debug_assertions, ignore)]
fn hide_then_find_after_print_and_screenshot() {
    let k = key(9);
    let (w, h) = (900, 600);
    let src = gallery::gallery(1, w, h);
    let out = hide(&src, w, h, &k).expect("a gallery picture carries a key");
    assert_eq!((out.width, out.height), (2048, 1365));
    assert!((2..8).contains(&out.step));
    assert_eq!(find(&out.rgba, out.width, out.height), Some(k));
    let g = Gray::from_rgba(&out.rgba, out.width, out.height);
    let far = attack::print_photo(&g, Printer::Inkjet, 1100.0, 0.3, 8.0, 7);
    assert_eq!(find(&far.to_rgba(), far.w, far.h), Some(k));
    let shot = attack::screenshot(&g);
    assert_eq!(find(&shot.to_rgba(), shot.w, shot.h), Some(k));
    // Refused: too small, wrong size, or a picture with no key.
    assert!(hide(&src[..100], w, h, &k).is_none());
    assert_eq!(find(&src, w, h), None);
}

#[test]
fn a_plain_photo_reads_nothing() {
    let (w, h) = (512, 512);
    assert!(read(&photo(w, h, 6), w, h, &SMALL).is_none());
}

// ---------------------------------------------------------------- measuring

fn read_bmp(path: &std::path::Path) -> (Vec<u8>, usize, usize) {
    let b = std::fs::read(path).expect("bmp");
    let u32at = |i: usize| u32::from_le_bytes(b[i..i + 4].try_into().unwrap());
    let off = u32at(10) as usize;
    let w = u32at(18) as i32 as usize;
    let hs = u32at(22) as i32;
    let bpp = u16::from_le_bytes([b[28], b[29]]) as usize / 8;
    let h = hs.unsigned_abs() as usize;
    let stride = (w * bpp).div_ceil(4) * 4;
    let mut out = vec![0u8; w * h * 4];
    for y in 0..h {
        let sy = if hs < 0 { y } else { h - 1 - y };
        for x in 0..w {
            let s = off + sy * stride + x * bpp;
            let d = 4 * (y * w + x);
            out[d] = b[s + 2];
            out[d + 1] = b[s + 1];
            out[d + 2] = b[s];
            out[d + 3] = 255;
        }
    }
    (out, w, h)
}

fn write_bmp(path: &std::path::Path, rgba: &[u8], w: usize, h: usize) {
    let stride = (w * 3).div_ceil(4) * 4;
    let size = 54 + stride * h;
    let mut b = vec![0u8; size];
    b[0] = b'B';
    b[1] = b'M';
    b[2..6].copy_from_slice(&(size as u32).to_le_bytes());
    b[10..14].copy_from_slice(&54u32.to_le_bytes());
    b[14..18].copy_from_slice(&40u32.to_le_bytes());
    b[18..22].copy_from_slice(&(w as i32).to_le_bytes());
    b[22..26].copy_from_slice(&(-(h as i32)).to_le_bytes());
    b[26..28].copy_from_slice(&1u16.to_le_bytes());
    b[28..30].copy_from_slice(&24u16.to_le_bytes());
    for y in 0..h {
        for x in 0..w {
            let s = 4 * (y * w + x);
            let d = 54 + y * stride + 3 * x;
            b[d] = rgba[s + 2];
            b[d + 1] = rgba[s + 1];
            b[d + 2] = rgba[s];
        }
    }
    std::fs::write(path, b).expect("write bmp");
}

fn psnr(a: &[u8], b: &[u8]) -> f32 {
    let mse: f64 = a
        .chunks_exact(4)
        .zip(b.chunks_exact(4))
        .map(|(p, q)| {
            (0..3)
                .map(|c| (p[c] as f64 - q[c] as f64).powi(2))
                .sum::<f64>()
                / 3.0
        })
        .sum::<f64>()
        / (a.len() / 4) as f64;
    (10.0 * (255.0f64 * 255.0 / mse.max(1e-9)).log10()) as f32
}

/// `VULTI_PHOTOS=<dir of .bmp> cargo test --release -p vulti-core
/// hidden::tests::measure -- --ignored --nocapture`. Writes each marked
/// picture next to the input as `<name>.<params>.<step>.bmp`.
#[test]
#[ignore]
fn measure() {
    let dir = std::env::var("VULTI_PHOTOS").expect("VULTI_PHOTOS");
    let only_steps: Option<Vec<usize>> = std::env::var("VULTI_STEPS")
        .ok()
        .map(|s| s.split(',').map(|v| v.parse().unwrap()).collect());
    let sets: Vec<(&str, Params)> = vec![
        (
            "64x6",
            Params {
                cells: 64,
                cell_px: 6.0,
                pilot: 0.3,
            },
        ),
        (
            "64x4",
            Params {
                cells: 64,
                cell_px: 4.0,
                pilot: 0.3,
            },
        ),
        (
            "128x4",
            Params {
                cells: 128,
                cell_px: 4.0,
                pilot: 0.3,
            },
        ),
        (
            "64x8",
            Params {
                cells: 64,
                cell_px: 8.0,
                pilot: 0.3,
            },
        ),
        (
            "32x10",
            Params {
                cells: 32,
                cell_px: 10.0,
                pilot: 0.3,
            },
        ),
    ];
    let set_filter = std::env::var("VULTI_SETS").ok();
    let mut files: Vec<_> = std::fs::read_dir(&dir)
        .unwrap()
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| {
            p.extension().is_some_and(|e| e == "bmp")
                && !p.file_name().unwrap().to_string_lossy().contains(".m.")
        })
        .collect();
    files.sort();
    if let Ok(only) = std::env::var("VULTI_FILES") {
        files.retain(|f| only.split(',').any(|o| f.to_string_lossy().contains(o)));
    }
    let mut suite = attack::suite();
    if let Ok(only) = std::env::var("VULTI_DAMAGE") {
        suite.retain(|(l, _)| only.split(',').any(|o| l.contains(o)));
    }
    println!("Viterbi needs SNR ~1.4. capacity ~ 160 * (worst / 1.4)^2 bits.");
    for (name, p) in &sets {
        if let Some(f) = &set_filter {
            if !f.split(',').any(|s| s == *name) {
                continue;
            }
        }
        for f in &files {
            let (rgba, w, h) = read_bmp(f);
            let stem = f.file_stem().unwrap().to_string_lossy().to_string();
            for (step, s) in BOOST.iter().enumerate() {
                if let Some(o) = &only_steps {
                    if !o.contains(&step) {
                        continue;
                    }
                }
                let k = key(step as u64 + 100);
                let t = std::time::Instant::now();
                let out = embed(&rgba, w, h, &k, p, s);
                let q = psnr(&rgba, &out);
                write_bmp(
                    &f.with_file_name(format!("{stem}.m.{name}.{step}.bmp")),
                    &out,
                    w,
                    h,
                );
                let g = Gray::from_rgba(&out, w, h);
                let mut line = format!("{name:6} {stem:18} step {step} PSNR {q:5.1} |");
                let mut worst = f32::INFINITY;
                for (label, dmg) in &suite {
                    let r = read_gray(&dmg(&g), p);
                    let snr = r.filter(|r| r.key == k).map_or(0.0, |r| r.snr);
                    worst = worst.min(snr);
                    let short: String = label.chars().take(10).collect();
                    line += &format!(" {short}: {snr:4.1}");
                }
                let cap = if worst > 0.0 {
                    160.0 * (worst / 1.4).powi(2)
                } else {
                    0.0
                };
                println!(
                    "{line} | worst {worst:4.1} ~{cap:5.0} bits | {:.1}s",
                    t.elapsed().as_secs_f32()
                );
            }
        }
    }
}

#[test]
fn every_gallery_style_carries_a_key() {
    let (w, h) = (640, 512);
    for i in 0..gallery::STYLES.len() {
        let k = key(50 + i as u64);
        let pic = gallery::gallery(i, w, h);
        let g = Gray::from_rgba(&embed(&pic, w, h, &k, &SMALL, &BOOST[1]), w, h);
        let r = read_gray(&attack::jpeg(&g, 60), &SMALL);
        assert_eq!(r.map(|r| r.key), Some(k), "{:?}", gallery::style_of(i));
    }
}

/// `VULTI_GALLERY_OUT=<dir> cargo test --release -p vulti-core
/// hidden::tests::gallery_dump -- --ignored`: every gallery picture as
/// `gallery-NN.bmp`, 2048 x 1536.
#[test]
#[ignore]
fn gallery_dump() {
    let dir =
        std::path::PathBuf::from(std::env::var("VULTI_GALLERY_OUT").expect("VULTI_GALLERY_OUT"));
    let n: usize =
        std::env::var("VULTI_GALLERY_N").map_or(gallery::GALLERY, |v| v.parse().unwrap());
    for i in 0..n {
        let (w, h) = (2048, 1536);
        write_bmp(
            &dir.join(format!("gallery-{i:02}.bmp")),
            &gallery::gallery(i, w, h),
            w,
            h,
        );
    }
}

/// The blur as it was, one pixel at a time: the row-wise, threaded one must
/// give the same bits.
fn blur_one_at_a_time(g: &Gray, sigma: f32) -> Vec<f32> {
    let r = (3.0 * sigma).ceil() as isize;
    let k: Vec<f32> = (-r..=r)
        .map(|i| (-(i * i) as f32 / (2.0 * sigma * sigma)).exp())
        .collect();
    let sum: f32 = k.iter().sum();
    let k: Vec<f32> = k.iter().map(|v| v / sum).collect();
    let (w, h) = (g.w as isize, g.h as isize);
    let mut tmp = vec![0f32; g.px.len()];
    for y in 0..h {
        for x in 0..w {
            let mut acc = 0.0;
            for (j, kv) in k.iter().enumerate() {
                let xx = (x + j as isize - r).clamp(0, w - 1);
                acc += kv * g.px[(y * w + xx) as usize];
            }
            tmp[(y * w + x) as usize] = acc;
        }
    }
    let mut out = vec![0f32; g.px.len()];
    for y in 0..h {
        for (j, kv) in k.iter().enumerate() {
            let yy = (y + j as isize - r).clamp(0, h - 1);
            for x in 0..w {
                out[(y * w + x) as usize] += kv * tmp[(yy * w + x) as usize];
            }
        }
    }
    out
}

#[test]
fn blur_is_the_same_as_one_pixel_at_a_time() {
    // Small, narrow and big enough to run on threads; kernels wider than
    // the picture.
    for (w, h, sigma) in [
        (7, 5, 3.0),
        (300, 2, 1.5),
        (3, 300, 4.0),
        (640, 480, 2.5),
        (512, 384, 24.0),
    ] {
        let g = photo(w, h, 3);
        let g = Gray::from_rgba(&g, w, h);
        assert!(
            g.blur(sigma)
                .px
                .iter()
                .map(|v| v.to_bits())
                .eq(blur_one_at_a_time(&g, sigma).iter().map(|v| v.to_bits())),
            "{w} x {h}, sigma {sigma}"
        );
    }
}

/// `cargo test --release -p vulti-core --lib gallery_refusals -- --ignored
/// --nocapture`: how many of `VULTI_KEYS` random keys (default 12) each
/// gallery picture refuses at the app's size, 2048 x 1536, and the damage
/// that refused them.
#[test]
#[ignore]
fn gallery_refusals() {
    let n: u64 = std::env::var("VULTI_KEYS")
        .ok()
        .and_then(|s| s.parse().ok())
        .unwrap_or(12);
    let (w, h) = (2048, 1536);
    for i in 0..gallery::GALLERY {
        let pic = gallery::gallery(i, w, h);
        let mut refused = 0;
        let mut why = std::collections::BTreeMap::new();
        let mut steps = vec![0; BOOST.len()];
        for s in 0..n {
            let k = key(1000 + s);
            match hide(&pic, w, h, &k) {
                Some(m) => steps[m.step] += 1,
                None => {
                    refused += 1;
                    let g = Gray::from_rgba(
                        &embed(&pic, w, h, &k, &DEFAULT, BOOST.last().unwrap()),
                        w,
                        h,
                    );
                    for (name, f) in attack::suite() {
                        if !read_gray(&f(&g), &DEFAULT)
                            .is_some_and(|r| r.key == k && r.snr >= MARGIN)
                        {
                            *why.entry(name).or_insert(0) += 1;
                        }
                    }
                }
            }
        }
        println!(
            "#{i:2} {:12} refused {refused:2}/{n} steps {steps:?} {why:?}",
            gallery::style_of(i).name()
        );
    }
}

#[test]
fn every_scramble_reads_back() {
    let (w, h) = (640, 512);
    let pic = gallery::gallery(1, w, h);
    for s in 0..SCRAMBLES {
        let k = key(70 + s as u64);
        let g = Gray::from_rgba(&embed_scrambled(&pic, w, h, &k, &SMALL, &BOOST[1], s), w, h);
        let r = read_gray(&attack::jpeg(&g, 60), &SMALL);
        assert_eq!(r.map(|r| r.key), Some(k), "scramble {s}");
    }
}

/// Every gallery picture holds a key: the app offers the gallery when a
/// picture can't. Slow without optimisation.
#[test]
#[cfg_attr(debug_assertions, ignore)]
fn every_gallery_picture_holds_a_key() {
    let (w, h) = (1024, 768);
    for i in 0..gallery::GALLERY {
        let k = key(7000 + i as u64);
        let out =
            hide(&gallery::gallery(i, w, h), w, h, &k).unwrap_or_else(|| panic!("picture {i}"));
        assert_eq!(
            find(&out.rgba, out.width, out.height),
            Some(k),
            "picture {i}"
        );
    }
}

/// A plain grey `w x h` picture.
fn grey(w: usize, h: usize) -> Vec<u8> {
    [128u8, 128, 128, 255].repeat(w * h)
}

/// Shapes no key can be in or read from: a thin one scaled to a side of 1
/// used to be a crash, and a long one took minutes to say no.
#[test]
fn thin_long_and_tiny_pictures_are_refused_at_once() {
    let t = std::time::Instant::now();
    for (w, h) in [
        (0, 0),
        (1, 1),
        (16, 16),
        (102, 102),
        (2048, 102),
        (4096, 16),
        (4096, 204),
        (16, 21_846),
        (16, 1 << 18),
    ] {
        for (w, h) in [(w, h), (h, w)] {
            let pic = grey(w, h);
            assert!(!can_read(w, h), "{w} x {h}");
            assert_eq!(find(&pic, w, h), None, "{w} x {h}");
            let g = Gray::from_rgba(&pic, w, h);
            assert!(read_gray(&g, &DEFAULT).is_none(), "{w} x {h}");
            if w != h || w < 16 {
                assert!(hide(&pic, w, h, &key(1)).is_none(), "{w} x {h}");
            }
        }
    }
    // More pixels than any device takes; not one of them is looked at.
    assert!(!can_read(8193, 8192) && !can_hold(8193, 8192));
    assert!(can_read(8192, 8192) && can_hold(8192, 8192));
    assert!(t.elapsed().as_secs() < 20, "{:?}", t.elapsed());
}

/// The apps shrink a picture to 4096 on its long side, so a strip like this
/// one reaches `hide`: it took 25 s to be refused.
#[test]
fn a_strip_an_app_can_send_is_refused_at_once() {
    let pic = grey(4096, 16);
    let t = std::time::Instant::now();
    assert!(hide(&pic, 4096, 16, &key(1)).is_none());
    assert!(t.elapsed().as_millis() < 500, "{:?}", t.elapsed());
}

/// Every shape taken gets an answer, the thinnest and the smallest too, and
/// what is given back reads.
#[test]
#[cfg_attr(debug_assertions, ignore)]
fn the_thinnest_pictures_taken_are_answered() {
    assert!(can_hold(2048, 264) && !can_hold(2048, 262));
    assert!(can_read(2048, 103) && can_read(103, 103));
    let k = key(12);
    for (w, h) in [(2048, 264), (264, 2048), (124, 16), (16, 16)] {
        let pic = gallery::gallery(1, w, h);
        let held = hide(&pic, w, h, &k);
        if let Some(m) = &held {
            assert_eq!(find(&m.rgba, m.width, m.height), Some(k), "{w} x {h}");
        }
        println!("{w} x {h}: {:?}", held.map(|m| m.step));
    }
    let one = grey(103, 103);
    assert_eq!(find(&one, 103, 103), None);
}

/// Sides whose product wraps to the length given, and pictures whose bytes
/// are not all there: nothing is hidden in, or read from, pixels that were
/// not supplied.
#[test]
fn only_the_whole_of_a_picture_is_used() {
    let k = key(21);
    let half = 1usize << (usize::BITS / 2);
    for (w, h) in [
        (half, half),
        (half / 2, half * 2),
        (half / 2, half / 2),
        (usize::MAX, usize::MAX),
        (usize::MAX / 4 + 1, 1),
        (usize::MAX / 4 + 1, 16),
    ] {
        for (w, h) in [(w, h), (h, w)] {
            assert!(hide(&[], w, h, &k).is_none(), "{w} x {h}");
            assert_eq!(find(&[], w, h), None, "{w} x {h}");
            assert!(read(&[], w, h, &DEFAULT).is_none(), "{w} x {h}");
            assert!(embed_scrambled(&[], w, h, &k, &DEFAULT, &BOOST[4], 0).is_empty());
            assert!(embed_checked(&[], w, h, &k, &DEFAULT, MARGIN).is_none());
        }
    }
    let (w, h) = (640, 512);
    let img = embed(&photo(w, h, 9), w, h, &k, &SMALL, &BOOST[2]);
    assert_eq!(read(&img, w, h, &SMALL).map(|r| r.key), Some(k));
    // A row short, a byte short, a byte long: none of them is this picture.
    let mut long = img.clone();
    long.push(0);
    for part in [&img[..4 * w * (h - 1)], &img[..img.len() - 1], &long, &[]] {
        assert!(read(part, w, h, &SMALL).is_none(), "{} bytes", part.len());
        assert_eq!(find(part, w, h), None);
        assert!(hide(part, w, h, &k).is_none());
        assert!(embed(part, w, h, &k, &SMALL, &BOOST[2]).is_empty());
    }
    let mut g = Gray::from_rgba(&img, w, h);
    g.px.truncate(w * (h - 1));
    assert!(read_gray(&g, &SMALL).is_none());
    // A scramble the reader would not try.
    assert!(embed_scrambled(&img, w, h, &k, &SMALL, &BOOST[2], SCRAMBLES).is_empty());
}

/// What `hide` returns always reads back as the key: blank, black, white
/// and see-through pictures too.
#[test]
#[cfg_attr(debug_assertions, ignore)]
fn hide_returns_only_pictures_the_key_reads_from() {
    let k = key(22);
    let (w, h) = (300, 200);
    for px in [
        [0u8; 4],
        [255; 4],
        [0, 0, 0, 255],
        [128, 128, 128, 255],
        [255, 0, 0, 255],
    ] {
        if let Some(m) = hide(&px.repeat(w * h), w, h, &k) {
            assert_eq!(find(&m.rgba, m.width, m.height), Some(k), "{px:?}");
        }
    }
}

/// `coded` drawn all over a grey picture at `cell` pixels a cell.
fn drawn(w: usize, h: usize, cell: f32, coded: &[u8]) -> Gray {
    let n = 32usize;
    let t = Layout::new(n).tile(coded, 0.3);
    let mut g = Gray::new(w, h, 0.0);
    for y in 0..h {
        for x in 0..w {
            let (u, v) = (x as f32 / cell, y as f32 / cell);
            let (i, j, fu, fv) = (u as usize % n, v as usize % n, u.fract(), v.fract());
            let at = |i: usize, j: usize| t[(j % n) * n + i % n];
            let a = at(i, j) * (1.0 - fu) + at(i + 1, j) * fu;
            let b = at(i, j + 1) * (1.0 - fu) + at(i + 1, j + 1) * fu;
            g.px[y * w + x] = 0.5 + 0.1 * (a * (1.0 - fv) + b * fv);
        }
    }
    g
}

/// A made picture with a perfect pilot and no key under it: every lattice,
/// way and map was tried to the end, 15 s at 1.25 px a cell on a Mac.
#[test]
#[cfg_attr(debug_assertions, ignore)]
fn a_picture_made_to_be_slow_is_given_up_on() {
    let mut rng = Rng::new(8);
    let coded: Vec<u8> = (0..CODED).map(|_| (rng.next() & 1) as u8).collect();
    for cell in [1.25f32, 1.6, 2.5, 5.0, 10.0] {
        let g = drawn(2048, 2048, cell, &coded);
        let t = std::time::Instant::now();
        assert!(read_gray(&g, &DEFAULT).is_none());
        println!("cell {cell} px: {:.2} s", t.elapsed().as_secs_f32());
        assert!(t.elapsed().as_secs() < 8, "{cell}: {:?}", t.elapsed());
    }
}

/// The picture key on a page of text: the lines repeat too, and make false
/// lattices of tiny cells. The true one is tried first and not last.
#[test]
#[cfg_attr(debug_assertions, ignore)]
fn a_picture_on_a_page_of_text_reads() {
    let (w, h) = (2048, 1536);
    let k = key(31);
    let pic = gallery::gallery(1, w, h);
    let g = Gray::from_rgba(&embed(&pic, w, h, &k, &DEFAULT, &BOOST[2]), w, h);
    let q = g.resize(w * 3 / 5, h * 3 / 5);
    let mut page = Gray::new(w, h, 0.85);
    for y in 0..h {
        for x in 0..w {
            if (y / 14) % 2 == 0 && (x * 7919 + y / 14 * 104_729) % 97 < 30 {
                page.px[y * w + x] = 0.2;
            }
        }
    }
    let (a, b) = ((w - q.w) / 3, (h - q.h) / 2);
    for y in 0..q.h {
        for x in 0..q.w {
            page.px[(y + b) * w + x + a] = q.get(x, y);
        }
    }
    let r = read_gray(&page, &DEFAULT).expect("reads on a page");
    assert_eq!(r.key, k);
}

/// Printing a reading, in a log or a failed test, does not print the key.
#[test]
fn a_reading_prints_without_its_key() {
    let r = Reading {
        key: [0xc5; KEY],
        snr: 2.5,
        cell_px: 10.0,
    };
    let said = format!("{r:?} {r:#?}");
    assert!(said.contains("snr: 2.5"), "{said}");
    for part in ["197", "c5", "C5", "key"] {
        assert!(!said.contains(part), "the key is printed");
    }
}

/// SHA-256 decides the check, where each bit and the pilot sit, and what a
/// scramble flips: a picture made with other values would not be read.
#[test]
fn check_layout_and_scrambles_are_pinned() {
    assert_eq!(hex::encode(check(&[3; KEY])), "744fecee");
    // The first 16 cells: their bits, and the signs as a number each.
    let l = Layout::new(DEFAULT.cells);
    assert_eq!(
        l.bit[..16],
        [71, 419, 359, 415, 491, 405, 35, 119, 221, 328, 225, 213, 320, 33, 14, 251]
    );
    let signs = |s: &[f32]| {
        s[..32]
            .iter()
            .fold(0u32, |a, x| a << 1 | u32::from(*x > 0.0))
    };
    assert_eq!((signs(&l.sign), signs(&l.pilot)), (0x67a616f3, 0x7801659c));
    let masks: Vec<u32> = (0..SCRAMBLES)
        .map(|i| {
            scramble_mask(i)[..32]
                .iter()
                .fold(0, |a, b| a << 1 | u32::from(*b))
        })
        .collect();
    assert_eq!(masks, [0, 0x7361012e, 0x484c33c0, 0x0c363c64]);
}
