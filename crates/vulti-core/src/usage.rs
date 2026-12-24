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
//!
//! A record is read tolerantly: a day, a count or a time that is not a whole
//! number in its range is damage, and only what it damages is left out (a
//! day's count, an entry's last use, the record's `since`), never the rest
//! of the device's history. Nothing out of range is ever cut down to a
//! smaller number.

use std::collections::{BTreeMap, BTreeSet};

/// Uses of one entry closer than this count once.
pub const USE_GAP_SECS: u64 = 3_600;
/// A clock may be this far ahead: a time later than now by more is from the
/// future, and a last use from the future is no last use.
pub const CLOCK_SLACK_SECS: u64 = 3_600;
/// Days of history kept: two years.
pub const KEEP_DAYS: u32 = 730;
/// The most (entry, day) counts one record keeps. Over it, days yet to come
/// (after tomorrow) go first, the farthest first, then the oldest days; of
/// one day's counts, the entries' in the order of their ids. Exactly as many
/// go as are over.
pub const MAX_CELLS: usize = 20_000;
/// The detail's chart: this many months, the current one last.
pub const MONTHS: usize = 12;
/// A use within this many days counts as recent (health's order).
pub const RECENT_DAYS: u32 = 90;
/// Unused: no use or edit for this long, once the history is this old.
pub const UNUSED_AFTER_SECS: u64 = 180 * 86_400;

/// A `since` that could not be read: no day at all, later than any.
pub const NO_DAY: u32 = u32::MAX;

/// One device's record.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Record {
    /// The day this device started counting; [`NO_DAY`] when unreadable.
    pub since: u32,
    /// Entry id to (its last use counted, Unix seconds; (day, count) oldest
    /// first, each day once).
    pub uses: BTreeMap<String, (u64, Vec<(u32, u32)>)>,
}

/// The Unix day of a time; a time past the last day there is, that last day.
fn day(t: u64) -> u32 {
    u32::try_from(t / 86_400).unwrap_or(u32::MAX)
}

/// A day or a count as a record holds it: a whole number up to `u32::MAX`.
fn small(v: &serde_json::Value) -> Option<u32> {
    u32::try_from(v.as_u64()?).ok()
}

impl Record {
    /// A record's notes; `None` for anything else (not version 1, or no
    /// uses). What is damaged inside it is left out and the rest read: an
    /// entry that is not a list, a (day, count) pair that is not two whole
    /// numbers up to `u32::MAX`; a last use that is not a time reads as
    /// none (0), and a `since` that is not a day as [`NO_DAY`].
    pub fn parse(notes: &str) -> Option<Record> {
        let v: serde_json::Value = serde_json::from_str(notes).ok()?;
        if v.get("v")?.as_u64()? != 1 {
            return None;
        }
        let since = v.get("since").and_then(small).unwrap_or(NO_DAY);
        let mut uses = BTreeMap::new();
        for (id, a) in v.get("u")?.as_object()? {
            let Some((last, cells)) = a.as_array().and_then(|a| a.split_first()) else {
                continue;
            };
            let last = last.as_u64().unwrap_or(0);
            let mut days = Vec::new();
            for p in cells.chunks(2) {
                if let [d, c] = p {
                    if let (Some(d), Some(c)) = (small(d), small(c)) {
                        if c > 0 {
                            days.push((d, c));
                        }
                    }
                }
            }
            days.sort_unstable();
            // A day listed twice is one day with both counts.
            days.dedup_by(|b, a| {
                let same = a.0 == b.0;
                if same {
                    a.1 = a.1.saturating_add(b.1);
                }
                same
            });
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
/// on its day. Days over two years old go, and what is over [`MAX_CELLS`]
/// (as said there). An entry whose days all went as over the most stays,
/// with its last use and no day, until that use is two years old, so the
/// same use passed again is not counted again. `None` when nothing new was
/// counted. A `since` that could not be read ([`NO_DAY`]) becomes the oldest
/// day kept, today at the latest.
///
/// A last use later than `now` by more than [`CLOCK_SLACK_SECS`] (the clock
/// was wrong when it was counted) does not hold the entry's next use back:
/// that use is counted and becomes the last. Nothing else is taken from the
/// record on the clock's word, since the clock may be the one that is wrong.
pub fn add(prev: Option<Record>, own: &[(String, u64)], now: u64) -> Option<Record> {
    let today = day(now);
    let ahead = now.saturating_add(CLOCK_SLACK_SECS);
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
        if *t > ahead || day(*t).saturating_add(KEEP_DAYS) < today || id.is_empty() {
            continue;
        }
        let (last, days) = r.uses.entry(id.clone()).or_insert((0, Vec::new()));
        // One use an hour at most: opening it again and again is one use.
        // A last use from the future is none: it would hold every use back
        // until its time came.
        if *last > 0 && *last <= ahead && *t < last.saturating_add(USE_GAP_SECS) {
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
        // The order they go in: (yet to come, then how far; or how old), then
        // the entry's place among the ids. A day that never comes would hold
        // its place for ever, so those go before anything that was counted.
        let tomorrow = today.saturating_add(1);
        let mut all: Vec<(bool, u32, usize, u32)> = Vec::with_capacity(cells);
        for (i, (_, days)) in r.uses.values().enumerate() {
            for (d, _) in days {
                let coming = *d > tomorrow;
                all.push((!coming, if coming { u32::MAX - *d } else { *d }, i, *d));
            }
        }
        all.sort_unstable();
        all.truncate(cells - MAX_CELLS);
        let gone: BTreeSet<(usize, u32)> = all.into_iter().map(|(_, _, i, d)| (i, d)).collect();
        for (i, (_, days)) in r.uses.values_mut().enumerate() {
            days.retain(|(d, _)| !gone.contains(&(i, *d)));
        }
    }
    // A `since` that could not be read: counting began by the oldest day
    // still kept, and by today.
    if r.since == NO_DAY {
        let first = r.uses.values().filter_map(|(_, d)| d.first()).map(|c| c.0);
        r.since = first.min().map_or(today, |d| d.min(today));
    }
    // An entry with no day left goes, unless its last use is still within
    // the two years (its days went as the most a record keeps): forgotten,
    // that use would be counted again the next time it is passed.
    r.uses.retain(|_, (last, d)| {
        !d.is_empty()
            || (*last > 0 && *last <= ahead && day(*last).saturating_add(KEEP_DAYS) >= today)
    });
    Some(r)
}

/// What the detail shows about one entry's uses.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct EntryUsage {
    /// Uses in the last two years, on every device.
    pub total: u32,
    /// Uses in the last 90 days.
    pub recent: u32,
    /// Its last use on any device (Unix seconds), 0 for none; one from the
    /// future (later than `now` by more than [`CLOCK_SLACK_SECS`]) is none.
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
    let ahead = now.saturating_add(CLOCK_SLACK_SECS);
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
        if *last <= ahead {
            u.last_used = u.last_used.max(*last);
        }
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
/// the vault has counted (its oldest record). Both maps hold the same ids,
/// in the order of the ids, so going through them gives the same order on
/// every device and every run.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Summary {
    pub recent: BTreeMap<String, u32>,
    pub last_used: BTreeMap<String, u64>,
    /// Unix seconds of the oldest record's first day; `None` with no record.
    pub since: Option<u64>,
}

pub fn summary(records: &[(u8, Record)], now: u64) -> Summary {
    let today = day(now);
    let ahead = now.saturating_add(CLOCK_SLACK_SECS);
    let mut s = Summary::default();
    for (_, r) in records {
        let start = r.since as u64 * 86_400;
        s.since = Some(s.since.map_or(start, |x| x.min(start)));
        for (id, (last, days)) in &r.uses {
            let l = s.last_used.entry(id.clone()).or_default();
            if *last <= ahead {
                *l = (*l).max(*last);
            }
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
        // A last use an hour ahead at the end of time: a use within its hour
        // is not counted (wrapped, the hour ended at the start of time).
        let prev = record(20_000, "a", u64::MAX - 5, vec![(20_000, 1)]);
        assert!(add(Some(prev), &[("a".into(), u64::MAX - 9)], u64::MAX - 3_000).is_none());
    }

    // A device whose clock was once ahead left a last use in the future, and
    // no use of that entry was counted on it again until that time came.
    #[test]
    fn a_last_use_from_the_future_does_not_hold_uses_back() {
        for far in [NOW + 3_601, NOW + 400 * D, u64::MAX - 5] {
            let prev = record(19_000, "a", far, vec![(19_990, 2)]);
            let r = add(Some(prev.clone()), &[("a".into(), NOW)], NOW).unwrap();
            assert_eq!(r.uses["a"], (NOW, vec![(19_990, 2), (20_000, 1)]), "{far}");
            // Counted once: the same use again, and one within the hour, add nothing.
            assert!(add(Some(r.clone()), &[("a".into(), NOW)], NOW).is_none());
            assert!(add(Some(r), &[("a".into(), NOW + 60)], NOW + 60).is_none());
            // Read, such a last use is none, on its device only.
            let recs = vec![
                (1u8, prev),
                (2u8, record(19_000, "a", NOW - D, vec![(19_999, 1)])),
            ];
            assert_eq!(entry_usage(&recs, "a", NOW).last_used, NOW - D, "{far}");
            let s = summary(&recs, NOW);
            assert_eq!((s.last_used["a"], s.recent["a"]), (NOW - D, 3), "{far}");
        }
        // Within the hour a clock may be ahead, it still is the last use.
        let prev = record(19_000, "a", NOW + 3_600, vec![(20_000, 1)]);
        assert!(add(Some(prev.clone()), &[("a".into(), NOW)], NOW).is_none());
        assert_eq!(entry_usage(&[(1, prev)], "a", NOW).last_used, NOW + 3_600);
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

    // A number too large for a day or a count used to be cut down to its low
    // 32 bits (day 2^32 + 5 read as day 5), and one damaged number made the
    // whole record unreadable, so the device's next use started it afresh.
    #[test]
    fn a_damaged_number_is_left_out_and_nothing_else() {
        let notes = format!(
            r#"{{"v":1,"since":19000,"u":{{
                "a":[{NOW},20000,2,4294967301,7,19999,4294967297,19998,3],
                "b":[{NOW},19990,1.5,19991,-1,19992,"2",19993,4],
                "c":[-3,20000,1],
                "d":7,
                "e":[],
                "f":[{NOW},20000,1]}}}}"#
        );
        let r = Record::parse(&notes).unwrap();
        assert_eq!(r.since, 19_000);
        assert_eq!(r.uses["a"], (NOW, vec![(19_998, 3), (20_000, 2)]));
        assert_eq!(r.uses["b"], (NOW, vec![(19_993, 4)]));
        assert_eq!(r.uses["c"], (0, vec![(20_000, 1)]));
        assert!(!r.uses.contains_key("d") && !r.uses.contains_key("e"));
        assert_eq!(r.uses["f"], (NOW, vec![(20_000, 1)]));
        assert_eq!(entry_usage(&[(1, r)], "a", NOW).total, 5);
        // A `since` out of range or of the wrong kind is no day, not an early one.
        for since in ["4294967301", "-1", "\"x\"", "1.5"] {
            let notes = format!(r#"{{"v":1,"since":{since},"u":{{"a":[{NOW},20000,1]}}}}"#);
            let r = Record::parse(&notes).unwrap();
            assert_eq!((r.since, r.uses.len()), (u32::MAX, 1), "{since}");
        }
        let r = Record::parse(r#"{"v":1,"u":{}}"#).unwrap();
        assert_eq!(r.since, u32::MAX);
        // Not a record at all: still none.
        for notes in [
            "",
            "[]",
            r#"{"v":2,"since":1,"u":{}}"#,
            r#"{"v":1,"since":1}"#,
            r#"{"v":1,"since":1,"u":[]}"#,
        ] {
            assert_eq!(Record::parse(notes), None, "{notes}");
        }
    }

    // A day listed twice stayed two cells: both counted towards the most a
    // record keeps, and which of them the next use raised was not defined.
    #[test]
    fn a_day_listed_twice_is_one_day() {
        let notes = format!(
            r#"{{"v":1,"since":19000,"u":{{"a":[{},20000,1,19999,4,20000,2,20000,4294967295]}}}}"#,
            NOW - 2 * 3_600
        );
        let r = Record::parse(&notes).unwrap();
        assert_eq!(r.uses["a"].1, vec![(19_999, 4), (20_000, u32::MAX)]);
        let notes = format!(
            r#"{{"v":1,"since":19000,"u":{{"a":[{},20000,1,20000,2]}}}}"#,
            NOW - 2 * 3_600
        );
        let r = add(Record::parse(&notes), &[("a".into(), NOW)], NOW).unwrap();
        assert_eq!(r.uses["a"], (NOW, vec![(20_000, 4)]));
        assert_eq!(
            r.to_notes(),
            format!(r#"{{"since":19000,"u":{{"a":[{NOW},20000,4]}},"v":1}}"#)
        );
    }

    fn cells(r: &Record) -> usize {
        r.uses.values().map(|(_, d)| d.len()).sum()
    }

    /// `n` entries (`e00000`...) each used once on `day`.
    fn many(n: usize, day: u32) -> Record {
        let mut r = Record {
            since: 19_000,
            uses: BTreeMap::new(),
        };
        for i in 0..n {
            r.uses
                .insert(format!("e{i:05}"), (day as u64 * D, vec![(day, 1)]));
        }
        r
    }

    // Over the most a record keeps, every count of the day the cut fell on
    // went, however many that was: with more entries used on one day than a
    // record keeps, all of them, the use just counted too.
    #[test]
    fn over_the_most_only_as_many_go_as_are_over() {
        // One over, all on the same day as the new use: one goes, the first by id.
        let r = add(Some(many(MAX_CELLS, 20_000)), &[("x".into(), NOW)], NOW).unwrap();
        assert_eq!(cells(&r), MAX_CELLS);
        assert!(r.uses.get("e00000").is_none_or(|u| u.1.is_empty()));
        assert_eq!(r.uses["e00001"].1, vec![(20_000, 1)]);
        assert_eq!(r.uses["x"], (NOW, vec![(20_000, 1)]));
        // Three over, on two old days: the oldest day's first, then by id.
        let mut prev = many(MAX_CELLS, 19_500);
        prev.uses.get_mut("e00007").unwrap().1 = vec![(19_400, 1), (19_500, 1)];
        prev.uses.get_mut("e00003").unwrap().1 = vec![(19_400, 2), (19_500, 1)];
        let r = add(Some(prev), &[("x".into(), NOW)], NOW).unwrap();
        assert_eq!(cells(&r), MAX_CELLS);
        assert_eq!(r.uses["e00003"].1, vec![(19_500, 1)]);
        assert_eq!(r.uses["e00007"].1, vec![(19_500, 1)]);
        assert!(r.uses.get("e00000").is_none_or(|u| u.1.is_empty()));
        assert_eq!(r.uses["e00001"].1, vec![(19_500, 1)]);
    }

    // An entry whose only day went as over the most was forgotten with its
    // last use, so the same use, still in the device's Recent, was counted
    // again at the next call, and pushed another count out.
    #[test]
    fn a_use_whose_day_went_is_not_counted_again() {
        let prev = many(MAX_CELLS, 19_500);
        let old = ("e00000".to_string(), 19_500 * D);
        let r = add(Some(prev), &[old.clone(), ("x".into(), NOW)], NOW).unwrap();
        assert_eq!(r.uses["e00000"], (19_500 * D, vec![]));
        assert_eq!(cells(&r), MAX_CELLS);
        // It is written, and read back, without a day.
        let r = Record::parse(&r.to_notes()).unwrap();
        assert_eq!(r.uses["e00000"], (19_500 * D, vec![]));
        assert_eq!(
            entry_usage(&[(1, r.clone())], "e00000", NOW).last_used,
            19_500 * D
        );
        // The same uses again: nothing new, nothing written.
        assert!(add(Some(r.clone()), &[old.clone(), ("x".into(), NOW)], NOW).is_none());
        // Used again, it is counted; two years after its last use it goes.
        let r2 = add(Some(r.clone()), &[("e00000".into(), NOW)], NOW).unwrap();
        assert_eq!(r2.uses["e00000"], (NOW, vec![(20_000, 1)]));
        let later = 19_500 * D + 731 * D;
        let r3 = add(Some(r), &[("y".into(), later)], later).unwrap();
        assert!(!r3.uses.contains_key("e00000"));
        // One whose last use is none or from the future goes with its days.
        let mut prev = many(3, 19_000);
        prev.uses.get_mut("e00001").unwrap().0 = 0;
        prev.uses.get_mut("e00002").unwrap().0 = NOW + 9 * D;
        let r = add(Some(prev), &[("x".into(), NOW)], NOW).unwrap();
        assert_eq!(r.uses.keys().collect::<Vec<_>>(), ["x"]);
        let none = record(0, "a", 0, vec![]);
        let r = add(Some(none), &[("x".into(), 5 * D)], 5 * D).unwrap();
        assert_eq!(r.uses.keys().collect::<Vec<_>>(), ["x"]);
    }

    // The summary's maps were hashed, so going through them gave another
    // order on each run.
    #[test]
    fn the_summary_is_in_the_order_of_the_ids() {
        let mut r = many(60, 19_990);
        r.uses.insert("Z".into(), (NOW, vec![]));
        let recs = vec![(2u8, r.clone()), (1u8, many(30, 19_995))];
        let s = summary(&recs, NOW);
        let ids: Vec<&String> = r.uses.keys().collect();
        assert_eq!(s.recent.keys().collect::<Vec<_>>(), ids);
        assert_eq!(s.last_used.keys().collect::<Vec<_>>(), ids);
        assert_eq!((s.recent["Z"], s.last_used["Z"]), (0, NOW));
        assert_eq!((s.recent["e00029"], s.recent["e00030"]), (2, 1));
        assert_eq!(s, summary(&[recs[1].clone(), recs[0].clone()], NOW));
    }

    // A record whose `since` could not be read never said since when it
    // counted, so with only that record health never called a login unused.
    #[test]
    fn a_since_that_could_not_be_read_is_set_again() {
        let notes = format!(
            r#"{{"v":1,"since":4294967301,"u":{{"a":[{},19800,2,19700,1],"b":[1,20900,1]}}}}"#,
            NOW - D
        );
        let prev = Record::parse(&notes).unwrap();
        assert_eq!(
            summary(&[(1, prev.clone())], NOW).since,
            Some(u32::MAX as u64 * D)
        );
        let r = add(Some(prev), &[("a".into(), NOW)], NOW).unwrap();
        assert_eq!(r.since, 19_700);
        assert_eq!(summary(&[(1, r)], NOW).since, Some(19_700 * D));
        // With no older day, today; and a `since` that was read stays.
        let prev = Record::parse(r#"{"v":1,"u":{"b":[1,20900,1]}}"#);
        assert_eq!(add(prev, &[("a".into(), NOW)], NOW).unwrap().since, 20_000);
        let prev = record(20_600, "b", 1, vec![(19_000, 1)]);
        assert_eq!(
            add(Some(prev), &[("a".into(), NOW)], NOW).unwrap().since,
            20_600
        );
    }

    // Days yet to come were never the oldest, so they kept their places
    // among the most a record keeps while the days counted went.
    #[test]
    fn over_the_most_days_yet_to_come_go_first() {
        let mut prev = many(MAX_CELLS - 4, 19_500);
        let ahead = vec![(19_500, 1), (20_002, 5), (20_700, 5), (u32::MAX, 5)];
        prev.uses.insert("a".into(), (NOW - D, ahead));
        // Tomorrow is not yet to come: a clock may be a little ahead.
        prev.uses.get_mut("e00000").unwrap().1 = vec![(19_500, 1), (20_001, 1)];
        // Two over: the two farthest go, and no day that was counted.
        let r = add(Some(prev), &[("x".into(), NOW)], NOW).unwrap();
        assert_eq!(cells(&r), MAX_CELLS);
        assert_eq!(r.uses["a"].1, vec![(19_500, 1), (20_002, 5)]);
        assert_eq!(r.uses["e00000"].1, vec![(19_500, 1), (20_001, 1)]);
        assert_eq!(r.uses["e00001"].1, vec![(19_500, 1)]);
        // Under the most, nothing goes on the clock's word.
        let prev = record(19_000, "a", NOW - D, vec![(20_700, 5), (u32::MAX, 5)]);
        let r = add(Some(prev), &[("a".into(), NOW)], NOW).unwrap();
        assert_eq!(r.uses["a"].1, vec![(20_000, 1), (20_700, 5), (u32::MAX, 5)]);
    }

    #[test]
    fn a_time_past_the_last_day_is_the_last_day() {
        assert_eq!(day(u32::MAX as u64 * D + 5), u32::MAX);
        assert_eq!(day((u32::MAX as u64 + 9) * D), u32::MAX);
        assert_eq!(day(u64::MAX), u32::MAX);
        // Such a use is not counted on an early day (2^32 + 5 days was day 5).
        let t = (u32::MAX as u64 + 6) * D;
        let r = add(None, &[("a".into(), t)], t).unwrap();
        assert_eq!(
            (r.since, r.uses["a"].1.clone()),
            (u32::MAX, vec![(u32::MAX, 1)])
        );
    }

    #[test]
    fn months_follow_the_calendar() {
        // 2024-01-31 and 2024-02-01 (Unix days 19_753 and 19_754).
        assert_eq!(month_of(19_754) - month_of(19_753), 1);
        assert_eq!(month_of(0), 1970 * 12);
    }
}
