//! Use history (SPEC.md 6.28): how many times each entry was used, per day,
//! for two years, on each device of the vault.
//!
//! Each device keeps one record in the vault (`vulti-uses-<device>`, written
//! by the apps like the Recent record), whose notes are
//! `{"v":1,"since":<day>,"u":{"<entry id>":[<last use, Unix seconds>,<day>,<count>,...]}}`,
//! days being Unix days. A use is what Recent counts (the detail opening, a
//! Copy on a locked Get, a fill by the extension), at most one an hour per
//! entry: a device adds each of its own uses an hour or more after the last
//! it counted for that entry, so passing the same list twice counts nothing.

use std::collections::{BTreeMap, HashMap};

/// Uses of one entry closer than this count once.
pub const USE_GAP_SECS: u64 = 3_600;
/// Days of history kept: two years.
pub const KEEP_DAYS: u32 = 730;
/// The most (entry, day) counts one record keeps; the oldest days go first.
pub const MAX_CELLS: usize = 20_000;
/// The detail's chart: this many months, the current one last.
pub const MONTHS: usize = 12;
/// A use within this many days counts as recent (health's order).
pub const RECENT_DAYS: u32 = 90;
/// Unused: no use or edit for this long, once the history is this old.
pub const UNUSED_AFTER_SECS: u64 = 180 * 86_400;

/// One device's record.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Record {
    /// The day this device started counting.
    pub since: u32,
    /// Entry id to (its last use counted, Unix seconds; (day, count) oldest first).
    pub uses: BTreeMap<String, (u64, Vec<(u32, u32)>)>,
}

fn day(t: u64) -> u32 {
    (t / 86_400) as u32
}

impl Record {
    /// A record's notes; `None` for anything else.
    pub fn parse(notes: &str) -> Option<Record> {
        let v: serde_json::Value = serde_json::from_str(notes).ok()?;
        if v.get("v")?.as_u64()? != 1 {
            return None;
        }
        let since = v.get("since")?.as_u64()? as u32;
        let mut uses = BTreeMap::new();
        for (id, a) in v.get("u")?.as_object()? {
            let a = a.as_array()?;
            let last = a.first()?.as_u64()?;
            let mut days = Vec::new();
            for p in a[1..].chunks(2) {
                if let [d, c] = p {
                    let (d, c) = (d.as_u64()? as u32, c.as_u64()? as u32);
                    if c > 0 {
                        days.push((d, c));
                    }
                }
            }
            days.sort_unstable();
            uses.insert(id.clone(), (last, days));
        }
        Some(Record { since, uses })
    }

    pub fn to_notes(&self) -> String {
        let u: serde_json::Map<String, serde_json::Value> = self
            .uses
            .iter()
            .map(|(id, (last, days))| {
                let mut a = vec![serde_json::Value::from(*last)];
                for (d, c) in days {
                    a.push((*d).into());
                    a.push((*c).into());
                }
                (id.clone(), serde_json::Value::Array(a))
            })
            .collect();
        serde_json::json!({"v": 1, "since": self.since, "u": u}).to_string()
    }
}

/// `prev` with this device's own uses (`own`: entry id, Unix seconds) added
/// at `now`: each use newer than the last counted for its entry counts once,
/// on its day. Days over two years old go, and the oldest past
/// [`MAX_CELLS`]. `None` when nothing new was counted.
pub fn add(prev: Option<Record>, own: &[(String, u64)], now: u64) -> Option<Record> {
    let today = day(now);
    let mut r = prev.unwrap_or(Record {
        since: today,
        uses: BTreeMap::new(),
    });
    let mut own: Vec<&(String, u64)> = own.iter().collect();
    own.sort_by_key(|(_, t)| *t);
    let mut added = false;
    for (id, t) in own {
        // Not from the future (a clock a little ahead is allowed), nor older than kept.
        // The sums here and below saturate: a time or a day at the very end of
        // its range, from a damaged record or a wrong clock, stays the latest
        // there is and never wraps round to the earliest.
        if *t > now.saturating_add(3_600)
            || day(*t).saturating_add(KEEP_DAYS) < today
            || id.is_empty()
        {
            continue;
        }
        let (last, days) = r.uses.entry(id.clone()).or_insert((0, Vec::new()));
        // One use an hour at most: opening it again and again is one use.
        if *last > 0 && *t < last.saturating_add(USE_GAP_SECS) {
            continue;
        }
        *last = *t;
        let d = day(*t);
        match days.binary_search_by_key(&d, |(x, _)| *x) {
            // A count at its most stays there.
            Ok(i) => days[i].1 = days[i].1.saturating_add(1),
            Err(i) => days.insert(i, (d, 1)),
        }
        added = true;
    }
    if !added {
        return None;
    }
    let oldest = today.saturating_sub(KEEP_DAYS);
    for (_, days) in r.uses.values_mut() {
        days.retain(|(d, _)| *d >= oldest);
    }
    let cells: usize = r.uses.values().map(|(_, d)| d.len()).sum();
    if cells > MAX_CELLS {
        let mut all: Vec<u32> = r
            .uses
            .values()
            .flat_map(|(_, d)| d.iter().map(|(x, _)| *x))
            .collect();
        all.sort_unstable();
        let cut = all[cells - MAX_CELLS];
        for (_, days) in r.uses.values_mut() {
            days.retain(|(d, _)| *d > cut);
        }
    }
    r.uses.retain(|_, (_, d)| !d.is_empty());
    Some(r)
}

/// What the detail shows about one entry's uses.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct EntryUsage {
    /// Uses in the last two years, on every device.
    pub total: u32,
    /// Uses in the last 90 days.
    pub recent: u32,
    /// Its last use on any device (Unix seconds), 0 for none.
    pub last_used: u64,
    /// Uses per month, [`MONTHS`] of them, the current month (of `now`) last.
    pub months: Vec<u32>,
    /// Uses per device, most first: (device id, count).
    pub devices: Vec<(u8, u32)>,
}

/// Months since year 0 of a Unix day (civil calendar, UTC).
fn month_of(day: u32) -> i64 {
    // Howard Hinnant's days-to-civil.
    let z = day as i64 + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + (m <= 2) as i64;
    y * 12 + (m - 1)
}

/// `id`'s uses across every device's record, at `now`.
pub fn entry_usage(records: &[(u8, Record)], id: &str, now: u64) -> EntryUsage {
    let today = day(now);
    let this_month = month_of(today);
    let mut u = EntryUsage {
        months: vec![0; MONTHS],
        ..EntryUsage::default()
    };
    let mut by_device: BTreeMap<u8, u32> = BTreeMap::new();
    for (device, r) in records {
        let Some((last, days)) = r.uses.get(id) else {
            continue;
        };
        u.last_used = u.last_used.max(*last);
        for (d, c) in days {
            // Older than kept, or from the future: a day near the end of its
            // range is from the future, so the sums must not wrap.
            if d.saturating_add(KEEP_DAYS) < today || *d > today.saturating_add(1) {
                continue;
            }
            // Counts add up to the most a count can be and stay there.
            u.total = u.total.saturating_add(*c);
            let n = by_device.entry(*device).or_default();
            *n = n.saturating_add(*c);
            if d.saturating_add(RECENT_DAYS) >= today {
                u.recent = u.recent.saturating_add(*c);
            }
            let back = this_month - month_of(*d);
            if (0..MONTHS as i64).contains(&back) {
                let m = &mut u.months[MONTHS - 1 - back as usize];
                *m = m.saturating_add(*c);
            }
        }
    }
    u.devices = by_device.into_iter().filter(|(_, c)| *c > 0).collect();
    u.devices.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
    u
}

/// What health needs: each entry's recent uses and last use, and since when
/// the vault has counted (its oldest record).
#[derive(Clone, Debug, Default)]
pub struct Summary {
    pub recent: HashMap<String, u32>,
    pub last_used: HashMap<String, u64>,
    /// Unix seconds of the oldest record's first day; `None` with no record.
    pub since: Option<u64>,
}

pub fn summary(records: &[(u8, Record)], now: u64) -> Summary {
    let today = day(now);
    let mut s = Summary::default();
    for (_, r) in records {
        let start = r.since as u64 * 86_400;
        s.since = Some(s.since.map_or(start, |x| x.min(start)));
        for (id, (last, days)) in &r.uses {
            let l = s.last_used.entry(id.clone()).or_default();
            *l = (*l).max(*last);
            // As entry_usage counts them: saturating, a far day being the future.
            let n = days
                .iter()
                .filter(|(d, _)| {
                    d.saturating_add(RECENT_DAYS) >= today && *d <= today.saturating_add(1)
                })
                .fold(0u32, |n, (_, c)| n.saturating_add(*c));
            let r = s.recent.entry(id.clone()).or_default();
            *r = r.saturating_add(n);
        }
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;
    const D: u64 = 86_400;
    const NOW: u64 = 20_000 * D + 12 * 3_600;

    #[test]
    fn counts_each_use_once_by_day_and_keeps_two_years() {
        let own = vec![("a".to_string(), NOW - D), ("b".to_string(), NOW - 10)];
        let r = add(None, &own, NOW).unwrap();
        assert_eq!(r.since, 20_000);
        // The same list again: nothing new.
        assert!(add(Some(r.clone()), &own, NOW).is_none());
        // A later use of a, the same day as b's; and of b within the hour: not another.
        let r = add(Some(r), &[("a".into(), NOW - 5), ("b".into(), NOW)], NOW).unwrap();
        assert_eq!(r.uses["a"], (NOW - 5, vec![(19_999, 1), (20_000, 1)]));
        assert_eq!(r.uses["b"], (NOW - 10, vec![(20_000, 1)]));
        let r2 = Record::parse(&r.to_notes()).unwrap();
        assert_eq!(r2, r);
        // Two years on, the old days are gone.
        let later = NOW + 731 * D;
        let r3 = add(Some(r2), &[("c".into(), later)], later).unwrap();
        assert!(!r3.uses.contains_key("a") && !r3.uses.contains_key("b"));
        // From the future: not counted.
        assert!(add(None, &[("a".into(), NOW + 2 * 3_600)], NOW).is_none());
    }

    #[test]
    fn sums_every_device_by_month_and_device() {
        let mut a = Record {
            since: 19_000,
            uses: BTreeMap::new(),
        };
        a.uses.insert(
            "x".into(),
            (NOW, vec![(20_000, 3), (20_000 - 40, 1), (20_000 - 400, 2)]),
        );
        let mut b = Record {
            since: 19_500,
            uses: BTreeMap::new(),
        };
        b.uses.insert("x".into(), (NOW - D, vec![(19_999, 5)]));
        let recs = vec![(1u8, a), (2u8, b)];
        let u = entry_usage(&recs, "x", NOW);
        assert_eq!(u.total, 11);
        assert_eq!(u.recent, 9);
        assert_eq!(u.last_used, NOW);
        assert_eq!(u.devices, vec![(1, 6), (2, 5)]);
        assert_eq!(u.months.iter().sum::<u32>(), 9); // 400 days back is outside 12 months
        assert_eq!(*u.months.last().unwrap() + u.months[MONTHS - 2], 8);
        let s = summary(&recs, NOW);
        assert_eq!(s.since, Some(19_000 * D));
        assert_eq!(s.recent["x"], 9);
        assert_eq!(entry_usage(&recs, "none", NOW).total, 0);
    }

    fn record(since: u32, id: &str, last: u64, days: Vec<(u32, u32)>) -> Record {
        let mut r = Record {
            since,
            uses: BTreeMap::new(),
        };
        r.uses.insert(id.into(), (last, days));
        r
    }

    // A damaged or hostile record, or a clock at the end of time: no sum
    // wraps or panics (a debug build panicked on each of these).
    #[test]
    fn a_day_at_the_end_of_its_range_is_the_future() {
        let far = vec![(20_000, 2), (u32::MAX - 1, 7), (u32::MAX, 9)];
        let recs = vec![(1u8, record(19_000, "x", NOW, far))];
        let u = entry_usage(&recs, "x", NOW);
        assert_eq!((u.total, u.recent), (2, 2));
        assert_eq!(u.devices, vec![(1, 2)]);
        assert_eq!(u.months.iter().sum::<u32>(), 2);
        assert_eq!(summary(&recs, NOW).recent["x"], 2);
    }

    #[test]
    fn times_at_the_end_of_their_range_do_not_wrap() {
        // The clock at its last second: a use then is counted, not refused.
        let r = add(None, &[("a".into(), u64::MAX - 10)], u64::MAX).unwrap();
        assert_eq!(r.uses["a"].0, u64::MAX - 10);
        let recs = vec![(1u8, r)];
        assert_eq!(entry_usage(&recs, "a", u64::MAX).total, 1);
        assert_eq!(summary(&recs, u64::MAX).recent["a"], 1);
        // A last use at the end of time: every use is within its hour, so
        // nothing new is counted (wrapped, the hour ended at the start of time).
        let prev = record(20_000, "a", u64::MAX - 5, vec![(20_000, 1)]);
        assert!(add(Some(prev), &[("a".into(), NOW)], NOW).is_none());
    }

    #[test]
    fn counts_stay_at_their_most() {
        let full = vec![(20_000, u32::MAX)];
        // One more use on a full day: counted as a use, the count unchanged.
        let prev = record(20_000, "x", NOW - 2 * 3_600, full.clone());
        let r = add(Some(prev), &[("x".into(), NOW)], NOW).unwrap();
        assert_eq!(r.uses["x"], (NOW, full.clone()));
        // Two devices' full days: the sums stay at the most, in every total.
        let recs = vec![
            (1u8, record(19_000, "x", NOW, full.clone())),
            (
                2u8,
                record(19_000, "x", NOW, vec![(19_999, u32::MAX), (20_000, 1)]),
            ),
        ];
        let u = entry_usage(&recs, "x", NOW);
        assert_eq!((u.total, u.recent), (u32::MAX, u32::MAX));
        assert_eq!(u.devices, vec![(1, u32::MAX), (2, u32::MAX)]);
        assert_eq!(*u.months.last().unwrap(), u32::MAX);
        assert_eq!(summary(&recs, NOW).recent["x"], u32::MAX);
    }

    #[test]
    fn months_follow_the_calendar() {
        // 2024-01-31 and 2024-02-01 (Unix days 19_753 and 19_754).
        assert_eq!(month_of(19_754) - month_of(19_753), 1);
        assert_eq!(month_of(0), 1970 * 12);
    }
}
