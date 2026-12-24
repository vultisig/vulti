//! What drawing a gallery picture holds at its peak: a phone draws them at
//! 2048 x 1536, and the bindings allow 4096 x 4096.

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

struct Counting;

static NOW: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);

unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        let now = NOW.fetch_add(l.size(), Relaxed) + l.size();
        PEAK.fetch_max(now, Relaxed);
        System.alloc(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        NOW.fetch_sub(l.size(), Relaxed);
        System.dealloc(p, l)
    }
}

#[global_allocator]
static COUNTING: Counting = Counting;

/// `VULTI_GALLERY_SIZE=4096x4096 cargo test --release -p vulti-core --test
/// gallery_memory -- --nocapture` for the peak at another size.
#[test]
fn a_gallery_picture_is_drawn_in_little_memory() {
    let size = std::env::var("VULTI_GALLERY_SIZE").unwrap_or("400x300".into());
    let (w, h) = size.split_once('x').expect("WxH");
    let (w, h): (usize, usize) = (w.parse().unwrap(), h.parse().unwrap());
    let mut most = (0, 0);
    for i in 0..vulti_core::emergency::GALLERY {
        let before = NOW.load(Relaxed);
        PEAK.store(before, Relaxed);
        let picture = vulti_core::emergency::gallery_picture(i, w, h);
        assert_eq!(picture.len(), 4 * w * h);
        most = most.max((PEAK.load(Relaxed) - before, i));
    }
    let (peak, i) = most;
    println!(
        "{w} x {h}: at most {peak} bytes, {:.1} a pixel, picture {i}",
        peak as f64 / (w * h) as f64
    );
    // The picture itself is 4 a pixel, its colours while it is drawn 12, a
    // plane of noise 4.
    assert!(
        peak <= 48 * w * h,
        "picture {i}: {} bytes a pixel",
        peak / (w * h)
    );
}
