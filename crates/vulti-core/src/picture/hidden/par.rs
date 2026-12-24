//! Row work on a few threads: each thread a run of whole rows, each row
//! worked exactly as on one thread, so the result is the same.

use std::sync::{Mutex, PoisonError};
use std::thread::Builder;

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

/// `work` on `t` threads, the calling one among them, each until it has
/// nothing left to do. When the system starts no more threads, on those
/// there are.
fn crew(t: usize, work: impl Fn() + Sync) {
    crew_of(t, Builder::new, work);
}

fn crew_of(t: usize, thread: impl Fn() -> Builder, work: impl Fn() + Sync) {
    std::thread::scope(|s| {
        for _ in 1..t {
            if thread().spawn_scoped(s, &work).is_err() {
                break;
            }
        }
        work();
    });
}

/// The next piece of work, for whichever thread asks.
fn next<I: Iterator>(left: &Mutex<I>) -> Option<I::Item> {
    left.lock().unwrap_or_else(PoisonError::into_inner).next()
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
    let runs = Mutex::new(data.chunks_mut(per * w).enumerate());
    crew(t, || {
        while let Some((i, run)) = next(&runs) {
            for (j, row) in run.chunks_exact_mut(w).enumerate() {
                f(i * per + j, row);
            }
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
    let mut parts: Vec<Vec<R>> = items.chunks(per).map(|_| Vec::new()).collect();
    let runs = Mutex::new(items.chunks(per).zip(&mut parts));
    crew(t, || {
        while let Some((run, part)) = next(&runs) {
            part.extend(run.iter().map(&f));
        }
    });
    parts.into_iter().flatten().collect()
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

    #[test]
    fn work_is_done_when_no_thread_starts() {
        // A stack no system gives.
        let none = || std::thread::Builder::new().stack_size(1 << 60);
        let started = std::thread::scope(|s| none().spawn_scoped(s, || ()).is_ok());
        assert!(!started);
        let left = Mutex::new(0..100);
        let done = Mutex::new(vec![]);
        crew_of(8, none, || {
            while let Some(i) = next(&left) {
                done.lock().unwrap().push(i);
            }
        });
        assert_eq!(done.into_inner().unwrap(), (0..100).collect::<Vec<_>>());
    }

    #[test]
    fn rows_and_map_on_threads_see_each_item_once() {
        let mut v = vec![0u32; 1003 * 100 + 7];
        rows(&mut v, 1003, |y, r| {
            for (x, o) in r.iter_mut().enumerate() {
                *o += (y * 1003 + x) as u32 + 5;
            }
        });
        let (whole, rest) = v.split_at(100_300);
        assert!(whole.iter().enumerate().all(|(i, &o)| o == i as u32 + 5));
        assert_eq!(rest, [0; 7]);
        for n in [0u32, 1, 7, 8, 9, 100] {
            let items: Vec<u32> = (0..n).collect();
            let want: Vec<u32> = items.iter().map(|i| i * 3).collect();
            assert_eq!(map(&items, |i| i * 3), want);
        }
    }
}
