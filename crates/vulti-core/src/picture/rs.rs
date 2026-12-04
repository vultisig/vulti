//! Reed-Solomon over GF(2^8) (primitive polynomial 0x11d, first consecutive
//! root alpha^0), systematic, with errors-and-erasures decoding: the
//! Berlekamp-Massey algorithm on Forney syndromes, Chien search and the
//! Forney formula. Polynomials are stored highest degree first.

struct Gf {
    exp: [u8; 512],
    log: [u8; 256],
}

fn gf() -> &'static Gf {
    use std::sync::OnceLock;
    static GF: OnceLock<Gf> = OnceLock::new();
    GF.get_or_init(|| {
        let mut g = Gf {
            exp: [0; 512],
            log: [0; 256],
        };
        let mut x: u16 = 1;
        for i in 0..255 {
            g.exp[i] = x as u8;
            g.log[x as usize] = i as u8;
            x <<= 1;
            if x & 0x100 != 0 {
                x ^= 0x11d;
            }
        }
        for i in 255..512 {
            g.exp[i] = g.exp[i - 255];
        }
        g
    })
}

fn mul(a: u8, b: u8) -> u8 {
    if a == 0 || b == 0 {
        return 0;
    }
    let g = gf();
    g.exp[g.log[a as usize] as usize + g.log[b as usize] as usize]
}

fn div(a: u8, b: u8) -> u8 {
    debug_assert!(b != 0);
    if a == 0 {
        return 0;
    }
    let g = gf();
    g.exp[(g.log[a as usize] as usize + 255 - g.log[b as usize] as usize) % 255]
}

/// alpha^p for any integer p.
fn alpha(p: i64) -> u8 {
    gf().exp[p.rem_euclid(255) as usize]
}

fn inv(a: u8) -> u8 {
    div(1, a)
}

fn poly_scale(p: &[u8], x: u8) -> Vec<u8> {
    p.iter().map(|&c| mul(c, x)).collect()
}

fn poly_add(p: &[u8], q: &[u8]) -> Vec<u8> {
    let n = p.len().max(q.len());
    let mut r = vec![0u8; n];
    for (i, &c) in p.iter().enumerate() {
        r[i + n - p.len()] = c;
    }
    for (i, &c) in q.iter().enumerate() {
        r[i + n - q.len()] ^= c;
    }
    r
}

fn poly_mul(p: &[u8], q: &[u8]) -> Vec<u8> {
    let mut r = vec![0u8; p.len() + q.len() - 1];
    for (j, &b) in q.iter().enumerate() {
        for (i, &a) in p.iter().enumerate() {
            r[i + j] ^= mul(a, b);
        }
    }
    r
}

fn poly_eval(p: &[u8], x: u8) -> u8 {
    let mut y = p[0];
    for &c in &p[1..] {
        y = mul(y, x) ^ c;
    }
    y
}

fn generator(nsym: usize) -> Vec<u8> {
    let mut g = vec![1u8];
    for i in 0..nsym {
        g = poly_mul(&g, &[1, alpha(i as i64)]);
    }
    g
}

/// `msg` followed by `nsym` parity bytes.
pub fn encode(msg: &[u8], nsym: usize) -> Vec<u8> {
    let gen = generator(nsym);
    let mut out = vec![0u8; msg.len() + nsym];
    out[..msg.len()].copy_from_slice(msg);
    for i in 0..msg.len() {
        let c = out[i];
        if c != 0 {
            for j in 1..gen.len() {
                out[i + j] ^= mul(gen[j], c);
            }
        }
    }
    out[..msg.len()].copy_from_slice(msg);
    out
}

fn syndromes(word: &[u8], nsym: usize) -> Vec<u8> {
    (0..nsym)
        .map(|i| poly_eval(word, alpha(i as i64)))
        .collect()
}

fn forney_syndromes(synd: &[u8], erasures: &[usize], n: usize) -> Vec<u8> {
    let mut f = synd.to_vec();
    for &p in erasures {
        let x = alpha((n - 1 - p) as i64);
        for j in 0..f.len() - 1 {
            f[j] = mul(f[j], x) ^ f[j + 1];
        }
    }
    f
}

/// Berlekamp-Massey on the Forney syndromes: the error locator (highest
/// degree first), or None when it would need more than the code corrects.
fn error_locator(fsynd: &[u8], nsym: usize, erasures: usize) -> Option<Vec<u8>> {
    let mut loc = vec![1u8];
    let mut old = vec![1u8];
    for i in 0..nsym - erasures {
        let k = i;
        let mut delta = fsynd[k];
        for j in 1..loc.len() {
            if k >= j {
                delta ^= mul(loc[loc.len() - 1 - j], fsynd[k - j]);
            }
        }
        old.push(0);
        if delta != 0 {
            if old.len() > loc.len() {
                let new = poly_scale(&old, delta);
                old = poly_scale(&loc, inv(delta));
                loc = new;
            }
            loc = poly_add(&loc, &poly_scale(&old, delta));
        }
    }
    while loc.len() > 1 && loc[0] == 0 {
        loc.remove(0);
    }
    let errs = loc.len() - 1;
    if 2 * errs + erasures > nsym {
        return None;
    }
    Some(loc)
}

/// Positions (indexes into the word) where the locator has a root.
fn find_errors(loc_rev: &[u8], n: usize) -> Option<Vec<usize>> {
    let errs = loc_rev.len() - 1;
    let mut pos = Vec::new();
    for i in 0..n {
        if poly_eval(loc_rev, alpha(i as i64)) == 0 {
            pos.push(n - 1 - i);
        }
    }
    (pos.len() == errs).then_some(pos)
}

fn correct_errata(word: &mut [u8], synd: &[u8], pos: &[usize]) -> Option<()> {
    let n = word.len();
    let coef: Vec<usize> = pos.iter().map(|&p| n - 1 - p).collect();
    let mut loc = vec![1u8];
    for &c in &coef {
        loc = poly_mul(&loc, &[alpha(c as i64), 1]);
    }
    // Evaluator: (x S(x) Lambda(x)) mod x^(e + 1), e the number of errata.
    let mut s_rev: Vec<u8> = synd.iter().rev().copied().collect();
    s_rev.push(0);
    let prod = poly_mul(&s_rev, &loc);
    let keep = loc.len();
    let eval: Vec<u8> = prod[prod.len() - keep..].to_vec();
    let x: Vec<u8> = coef.iter().map(|&c| alpha(c as i64)).collect();
    for (i, &xi) in x.iter().enumerate() {
        let xi_inv = inv(xi);
        let mut prime = 1u8;
        for (j, &xj) in x.iter().enumerate() {
            if j != i {
                prime = mul(prime, 1 ^ mul(xi_inv, xj));
            }
        }
        if prime == 0 {
            return None;
        }
        let y = mul(xi, poly_eval(&eval, xi_inv));
        word[pos[i]] ^= div(y, prime);
    }
    Some(())
}

/// Decode a word of `msg + nsym` bytes, treating `erasures` (indexes) as
/// unknown. Returns the corrected word, or None when it cannot be
/// corrected.
pub fn decode(word: &[u8], nsym: usize, erasures: &[usize]) -> Option<Vec<u8>> {
    if erasures.len() > nsym || erasures.iter().any(|&e| e >= word.len()) {
        return None;
    }
    let mut out = word.to_vec();
    for &e in erasures {
        out[e] = 0;
    }
    let synd = syndromes(&out, nsym);
    if synd.iter().all(|&s| s == 0) {
        return Some(out);
    }
    let fsynd = forney_syndromes(&synd, erasures, out.len());
    let loc = error_locator(&fsynd, nsym, erasures.len())?;
    let loc_rev: Vec<u8> = loc.iter().rev().copied().collect();
    let errs = find_errors(&loc_rev, out.len())?;
    let mut all: Vec<usize> = erasures.to_vec();
    all.extend(errs.iter().filter(|p| !erasures.contains(p)));
    correct_errata(&mut out, &synd, &all)?;
    syndromes(&out, nsym).iter().all(|&s| s == 0).then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rng::OsRng;
    use rand_core::Rng as _;

    fn pick(n: usize, k: usize) -> Vec<usize> {
        let mut v: Vec<usize> = (0..n).collect();
        for i in 0..k {
            let j = i + (OsRng.next_u32() as usize) % (n - i);
            v.swap(i, j);
        }
        v.truncate(k);
        v
    }

    #[test]
    fn corrects_errors_and_erasures_up_to_the_bound() {
        for round in 0..400 {
            let mut msg = vec![0u8; 40];
            OsRng.fill_bytes(&mut msg);
            let word = encode(&msg, 40);
            assert_eq!(&word[..40], &msg[..]);
            assert!(syndromes(&word, 40).iter().all(|&s| s == 0));
            let erasures = round % 21;
            let errors = (40 - erasures) / 2 - (round % 3).min((40 - erasures) / 2);
            let at = pick(80, erasures + errors);
            let mut bad = word.clone();
            for &p in &at {
                bad[p] ^= 1 + (OsRng.next_u32() % 255) as u8;
            }
            let got = decode(&bad, 40, &at[..erasures]).expect("within the bound");
            assert_eq!(got, word, "erasures {erasures} errors {errors}");
        }
    }

    #[test]
    fn too_many_errors_are_not_miscorrected_often() {
        let mut wrong = 0;
        for _ in 0..300 {
            let mut msg = vec![0u8; 40];
            OsRng.fill_bytes(&mut msg);
            let word = encode(&msg, 40);
            let mut bad = word.clone();
            for p in pick(80, 30) {
                bad[p] ^= 1 + (OsRng.next_u32() % 255) as u8;
            }
            if let Some(w) = decode(&bad, 40, &[]) {
                assert_ne!(w, word);
                wrong += 1;
            }
        }
        assert!(wrong < 3, "{wrong}");
    }
}
