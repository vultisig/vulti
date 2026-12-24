//! Row work on a few threads: each thread a run of whole rows, each row
//! worked exactly as on one thread, so the result is the same.

/// Threads for row work: picture work is memory-bound, so a few.
const MAX: usize = 8;

/// Below this many values the work runs on the calling thread.
const SMALL: usize = 1 << 16;

fn threads(len: usize) -> usize {
    if len < SMALL {
        return 1;
    }
    std::thread::available_parallelism()
        .map_or(1, |n| n.get())
        .min(MAX)
}

/// `f(y, row)` for each `w`-long row of `data`; of no width, no rows.
pub fn rows<T: Send>(data: &mut [T], w: usize, f: impl Fn(usize, &mut [T]) + Sync) {
    if w == 0 {
        return;
    }
    let h = data.len() / w.max(1);
    let t = threads(data.len()).min(h.max(1));
    if t <= 1 {
        for (y, row) in data.chunks_exact_mut(w).enumerate() {
            f(y, row);
        }
        return;
    }
    let per = h.div_ceil(t);
    std::thread::scope(|s| {
        for (i, run) in data.chunks_mut(per * w).enumerate() {
            let f = &f;
            s.spawn(move || {
                for (j, row) in run.chunks_exact_mut(w).enumerate() {
                    f(i * per + j, row);
                }
            });
        }
    });
}

/// `f` of each item, in order, the items shared out over a few threads.
pub fn map<T: Sync, R: Send>(items: &[T], f: impl Fn(&T) -> R + Sync) -> Vec<R> {
    let t = std::thread::available_parallelism()
        .map_or(1, |n| n.get())
        .min(MAX)
        .min(items.len());
    if t <= 1 {
        return items.iter().map(f).collect();
    }
    let per = items.len().div_ceil(t);
    std::thread::scope(|s| {
        let parts: Vec<_> = items
            .chunks(per)
            .map(|c| {
                let f = &f;
                s.spawn(move || c.iter().map(f).collect::<Vec<R>>())
            })
            .collect();
        parts.into_iter().flat_map(|p| p.join().unwrap()).collect()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rows_of_no_width_are_none() {
        rows(&mut [1u8, 2, 3], 0, |_, _| panic!("a row"));
        rows(&mut vec![0u8; 1 << 17], 0, |_, _| panic!("a row"));
        rows::<u8>(&mut [], 0, |_, _| panic!("a row"));
    }
}
