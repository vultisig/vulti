//! Rate-1/3 convolutional code, constraint length 7 (generators 133, 171,
//! 165 octal), zero-tailed, with a soft-decision Viterbi decoder.

use zeroize::Zeroizing;

const G: [u32; 3] = [0o133, 0o171, 0o165];
pub const TAIL: usize = 6;
const STATES: usize = 64;

/// Coded bits for `bits` (0 or 1 each), tail included.
pub fn encode(bits: &[u8]) -> Vec<u8> {
    let mut reg = 0u32;
    let mut out = Vec::with_capacity((bits.len() + TAIL) * 3);
    for &b in bits.iter().chain([0u8; TAIL].iter()) {
        reg = ((reg << 1) | b as u32) & 0x7f;
        for g in G {
            out.push(((reg & g).count_ones() & 1) as u8);
        }
    }
    out
}

/// The most likely message for soft values (positive: a coded 1), with
/// the tail dropped. The message is a key: what this works in is wiped, and
/// the caller wipes the result.
pub fn decode(soft: &[f32]) -> Vec<u8> {
    let steps = soft.len() / 3;
    let mut metric = Zeroizing::new([f32::NEG_INFINITY; STATES]);
    metric[0] = 0.0;
    let mut next = Zeroizing::new([f32::NEG_INFINITY; STATES]);
    let mut back = Zeroizing::new(vec![0u8; steps * STATES]);
    for t in 0..steps {
        next.fill(f32::NEG_INFINITY);
        let s3 = &soft[3 * t..3 * t + 3];
        for (s, &m0) in metric.iter().enumerate() {
            if m0 == f32::NEG_INFINITY {
                continue;
            }
            for b in 0..2u32 {
                let reg = (((s as u32) << 1) | b) & 0x7f;
                let to = (reg & 0x3f) as usize;
                let mut m = m0;
                for (k, g) in G.iter().enumerate() {
                    if (reg & g).count_ones() & 1 == 1 {
                        m += s3[k];
                    } else {
                        m -= s3[k];
                    }
                }
                if m > next[to] {
                    next[to] = m;
                    back[t * STATES + to] = s as u8;
                }
            }
        }
        std::mem::swap(&mut *metric, &mut *next);
    }
    let mut s = 0usize;
    let mut bits = vec![0u8; steps];
    for t in (0..steps).rev() {
        bits[t] = (s & 1) as u8;
        s = back[t * STATES + s] as usize;
    }
    bits.truncate(steps.saturating_sub(TAIL));
    bits
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::picture::Rng;

    #[test]
    fn round_trip_through_noise() {
        let mut rng = Rng::new(7);
        let msg: Vec<u8> = (0..160).map(|_| (rng.next() & 1) as u8).collect();
        let coded = encode(&msg);
        assert_eq!(coded.len(), 498);
        // Gaussian-ish noise at amplitude/sigma = 1.6, plus 30 flipped signs.
        let soft: Vec<f32> = coded
            .iter()
            .enumerate()
            .map(|(i, &c)| {
                let n: f32 = (0..12).map(|_| rng.f()).sum::<f32>() - 6.0;
                let v = if c == 1 { 1.0 } else { -1.0 } + n / 1.6;
                if i % 17 == 0 {
                    -v
                } else {
                    v
                }
            })
            .collect();
        assert_eq!(decode(&soft), msg);
    }

    #[test]
    fn decode_of_odd_input_is_defined() {
        assert!(decode(&[]).is_empty() && decode(&[1.0; 18]).is_empty());
        assert_eq!(decode(&[f32::NAN; 24]).len(), 2);
        assert_eq!(decode(&[f32::NEG_INFINITY; 24]).len(), 2);
    }
}
