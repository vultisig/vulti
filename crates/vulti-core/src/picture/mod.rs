//! The emergency key as a picture: a key hidden in a picture the user
//! chooses ([`hidden`], docs/SPEC.md 6.18, "The hidden picture key").

// Image code: index loops and the gallery's rounded constants (which fix its
// pictures) are kept as written.
#[allow(
    clippy::needless_range_loop,
    clippy::approx_constant,
    clippy::chunks_exact_to_as_chunks,
    clippy::too_many_arguments,
    clippy::type_complexity
)]
pub mod hidden;

/// A small deterministic generator for the picture's look (not for keys).
pub(crate) struct Rng(u64);

impl Rng {
    pub fn new(seed: u64) -> Self {
        Rng(seed ^ 0x9E37_79B9_7F4A_7C15)
    }
    pub fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }
    pub fn f(&mut self) -> f32 {
        (self.next() >> 40) as f32 / (1u64 << 24) as f32
    }
    pub fn range(&mut self, a: f32, b: f32) -> f32 {
        a + (b - a) * self.f()
    }
    pub fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
    pub fn chance(&mut self, p: f32) -> bool {
        self.f() < p
    }
}
