//! A device that has fallen behind (docs/SPEC.md 6.36): what each device of
//! the vault is missing, from the watermark in its sync record, and what the
//! others do about it. One place decides, so every device decides the same.

use crate::{DeviceSeen, MEMBERS};

/// A day, in seconds.
const DAY: u64 = 86_400;
/// Not seen for this long: ask on the other devices whether it is lost.
pub const UNSEEN_ASK: u64 = 30 * DAY;
/// How far ahead of this device's clock a time may be and still be believed:
/// a clock in the wrong time zone, not one set to another week.
const CLOCK_SLACK: u64 = DAY;
/// The last second of the year 9999. No sync is said to be later, so the
/// apps can add to it.
const LAST_TIME: u64 = 253_402_300_799;

/// Whether member `id` is one of the owner's devices, which sync: not an
/// emergency key (4, 5) nor a co-signer (6 to 15), which never do
/// (SPEC.md 6.35).
fn syncs(id: u8) -> bool {
    MEMBERS.contains(&id)
}

/// What one device of the vault is missing, as the vault's records show it.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DeviceBehind {
    pub id: u8,
    pub name: String,
    /// Unix seconds of its last sync (its record's `synced_at`).
    pub last_seen: u64,
    /// Changes newer than its watermark.
    pub missing: u32,
    /// When the oldest of them was made (Unix seconds); 0 when none.
    pub oldest_missing: u64,
    /// Its watermark cannot be read, so what it has is not known: `missing`
    /// counts every change of the vault, the most it can be.
    #[uniffi(default = false)]
    pub unknown: bool,
}

/// The notes of a sync record.
#[derive(serde::Serialize, serde::Deserialize)]
struct SeenNote {
    w: u64,
    /// When it synced, in a record whose `updated_at` is not that time but
    /// only later than the record it replaces ([`written_over`]).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    s: Option<u64>,
}

/// The notes that hold `watermark`; none for 0.
pub(crate) fn seen_note(watermark: u64) -> String {
    if watermark == 0 {
        return String::new();
    }
    note_text(watermark, None)
}

fn note_text(w: u64, s: Option<u64>) -> String {
    serde_json::to_string(&SeenNote { w, s }).unwrap_or_default()
}

/// The time of the sync a record tells of.
pub(crate) fn synced_at(updated_at: u64, notes: &str) -> u64 {
    let said = serde_json::from_str::<SeenNote>(notes)
        .ok()
        .and_then(|n| n.s);
    said.map_or(updated_at, |s| s.min(updated_at))
        .min(LAST_TIME)
}

/// A sync record, `updated_at` and `notes`, as it must be written to
/// replace the vault's own of `held`. The newest `updated_at` wins on every
/// device, so a record written while a clock was years ahead would win for
/// years: the new one goes just past it and keeps its real time in its
/// notes. A device from before this reads the `updated_at`, as it did.
pub(crate) fn written_over(updated_at: u64, notes: String, held: u64) -> (u64, String) {
    if updated_at > held {
        return (updated_at, notes);
    }
    let w = serde_json::from_str::<SeenNote>(&notes).map_or(0, |n| n.w);
    let s = synced_at(updated_at, &notes);
    (held.saturating_add(1), note_text(w, Some(s)))
}

/// Whether `t` is too far ahead of `now` to be true.
pub(crate) fn ahead(t: u64, now: u64) -> bool {
    t > now.saturating_add(CLOCK_SLACK)
}

/// Whether `now` can judge records that say they synced at `times`. Two
/// ahead of it and none lately mean that this device's own clock is behind,
/// not that theirs were ahead.
fn can_judge(times: &[u64], now: u64) -> bool {
    let lately = |t: u64| !ahead(t, now) && now.saturating_sub(t) < UNSEEN_ASK;
    times.iter().filter(|&&t| ahead(t, now)).count() < 2 || times.iter().any(|&t| lately(t))
}

/// When a device last synced: `said`, unless its clock was wrong then, ahead
/// of `now` or behind a change it already held (`watermark`). That change is
/// the latest it is known to have synced since; with none it is not known, 0.
fn believed(said: u64, watermark: u64, now: u64) -> u64 {
    if !ahead(said, now) && !ahead(watermark, said) {
        said
    } else if !ahead(watermark, now) {
        watermark
    } else if !ahead(said, now) {
        said
    } else {
        0
    }
}

/// A device's sync record as the vault holds it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct SeenRecord {
    pub id: u8,
    pub name: String,
    pub updated_at: u64,
    pub notes: String,
}

/// A sync record, read.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Seen {
    pub device: DeviceSeen,
    /// Its watermark is damaged (`device.watermark` is 0 then).
    pub unknown: bool,
}

/// The vault's sync records, read, by device id: each device once, its
/// newest record, whatever order they come in. `newest`: the vault's newest
/// change; `now`: this device's clock.
pub(crate) fn read_records(records: &[SeenRecord], newest: u64, now: u64) -> Vec<Seen> {
    let times: Vec<u64> = records
        .iter()
        .map(|r| synced_at(r.updated_at, &r.notes))
        .collect();
    let judge = can_judge(&times, now);
    let mut seen: Vec<Seen> = records
        .iter()
        .map(|r| {
            // No notes: a record from before watermarks. Any others hold one.
            let note = serde_json::from_str::<SeenNote>(&r.notes);
            let mut unknown = note.is_err() && !r.notes.is_empty();
            let mut watermark = note.map_or(0, |n| n.w);
            let mut at = synced_at(r.updated_at, &r.notes);
            if judge {
                // A change of the far future that the vault has not got.
                if watermark > newest && ahead(watermark, now) {
                    (watermark, unknown) = (0, true);
                }
                let told = at;
                at = believed(told, watermark, now);
                // From before watermarks, and its time is no use either.
                unknown |= watermark == 0 && at != told;
            }
            Seen {
                device: DeviceSeen {
                    id: r.id,
                    name: r.name.clone(),
                    synced_at: at,
                    watermark,
                },
                unknown,
            }
        })
        .collect();
    seen.sort_by(|a, b| {
        let (x, y) = (&a.device, &b.device);
        (x.id.cmp(&y.id))
            .then(y.synced_at.cmp(&x.synced_at))
            .then(y.watermark.cmp(&x.watermark))
            .then_with(|| x.name.cmp(&y.name))
            .then(a.unknown.cmp(&b.unknown))
    });
    seen.dedup_by_key(|s| s.device.id);
    seen
}

/// A count as the record holds it: past `u32::MAX` it stays there.
fn capped(count: usize) -> u32 {
    u32::try_from(count).unwrap_or(u32::MAX)
}

/// `changes`: the `updated_at` of every entry the vault holds, a deleted
/// one's being when it was deleted (bookkeeping records left out).
pub(crate) fn of_devices(devices: &[Seen], changes: &[u64]) -> Vec<DeviceBehind> {
    devices
        .iter()
        .map(|s| {
            let d = &s.device;
            let has = if s.unknown {
                // Nothing for certain. Too many missing is a needless sync;
                // too few hides that the device needs one.
                0
            } else if d.watermark > 0 {
                d.watermark
            } else {
                d.synced_at
            };
            let newer: Vec<u64> = changes.iter().copied().filter(|&t| t > has).collect();
            DeviceBehind {
                id: d.id,
                name: d.name.clone(),
                last_seen: d.synced_at,
                missing: capped(newer.len()),
                oldest_missing: newer.iter().copied().min().unwrap_or(0),
                unknown: s.unknown,
            }
        })
        .collect()
}

/// The devices this device (`me`) asks about at `now`, from
/// `VaultContents.behind`: those not seen for `UNSEEN_ASK`, for "<name>
/// hasn't synced in a month. Still have it?" with Replace device. Every
/// other device asks the same. `roster`: the vault's device ids now (a
/// record of a device no longer in the roster is ignored); a co-signer or an
/// emergency key in it is never asked about. Sorted by id, each device
/// once (its newest record counts), whatever order they come in.
#[uniffi::export]
pub fn unseen_devices(
    behind: Vec<DeviceBehind>,
    me: u8,
    roster: Vec<u8>,
    now: u64,
) -> Vec<DeviceBehind> {
    let mut behind = behind;
    behind.sort_by(|a, b| {
        let newest_first = b.last_seen.cmp(&a.last_seen);
        (a.id.cmp(&b.id))
            .then(newest_first)
            .then_with(|| a.name.cmp(&b.name))
            .then_with(|| a.missing.cmp(&b.missing))
            .then_with(|| a.oldest_missing.cmp(&b.oldest_missing))
            .then(b.unknown.cmp(&a.unknown))
    });
    behind.dedup_by_key(|d| d.id);
    behind
        .into_iter()
        .filter(|d| d.id != me && syncs(d.id) && roster.contains(&d.id))
        .filter(|d| now.saturating_sub(d.last_seen) >= UNSEEN_ASK)
        .collect()
}

/// The devices of `roster` that have no sync record in `devices`
/// (`VaultContents.devices`), sorted by id: one that joined and never
/// synced, so that nothing says when it was last seen. An app writes each
/// a record (`device_entry`) dated now, as it does for a locked device it
/// hosts, and `unseen_devices` asks about it a month on; the device's own
/// first sync replaces the record.
#[uniffi::export]
pub fn unrecorded_devices(devices: Vec<DeviceSeen>, roster: Vec<u8>) -> Vec<u8> {
    let mut ids = roster;
    ids.sort_unstable();
    ids.dedup();
    ids.retain(|&id| syncs(id) && !devices.iter().any(|d| d.id == id));
    ids
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: u64 = 100 * DAY;

    fn seen(id: u8, synced_at: u64, watermark: u64) -> DeviceSeen {
        DeviceSeen {
            id,
            name: format!("D{id}"),
            synced_at,
            watermark,
        }
    }

    #[test]
    fn a_device_misses_the_changes_newer_than_its_watermark() {
        let devices = [seen(1, 50, 40), seen(2, 60, 0)].map(|device| Seen {
            device,
            unknown: false,
        });
        let b = of_devices(&devices, &[10, 40, 45, 55, 70]);
        assert_eq!((b[0].missing, b[0].oldest_missing), (3, 45));
        // An old record without a watermark: its last sync stands in.
        assert_eq!((b[1].missing, b[1].oldest_missing), (1, 70));
    }

    #[test]
    fn the_count_stays_at_its_most() {
        let most = u32::MAX as usize;
        assert_eq!(
            [0, 1, most - 1, most, most + 1, usize::MAX].map(capped),
            [0, 1, u32::MAX - 1, u32::MAX, u32::MAX, u32::MAX]
        );
    }

    fn behind(id: u8, last_seen: u64, missing: u32, oldest_missing: u64) -> DeviceBehind {
        DeviceBehind {
            id,
            name: format!("D{id}"),
            last_seen,
            missing,
            oldest_missing,
            unknown: false,
        }
    }

    #[test]
    fn a_month_unseen_is_asked_about_on_every_other_device() {
        let b = vec![
            behind(1, NOW, 0, 0),
            behind(2, NOW - DAY, 0, 0),
            behind(3, NOW - UNSEEN_ASK, 0, 0),
            behind(4, NOW - UNSEEN_ASK + 1, 9, 1),
        ];
        for me in [1, 2] {
            let a = unseen_devices(b.clone(), me, vec![1, 2, 3, 4], NOW);
            assert_eq!(a.iter().map(|d| d.id).collect::<Vec<_>>(), vec![3]);
        }
        assert!(
            unseen_devices(b, 3, vec![1, 2, 3], NOW).is_empty(),
            "never about itself"
        );
    }

    #[test]
    fn a_damaged_watermark_is_unknown_not_the_last_sync() {
        let (vault, unlocked, log) = vault();
        let add = |e| log.add(unlocked.seal_entry(&vault, e).unwrap());
        add(login("a", 100));
        add(login("b", 200));
        let record = |id: u8, notes: &str| crate::Entry {
            notes: notes.into(),
            ..crate::device_entry(seen(id, 300, 0))
        };
        // One from before watermarks: its last sync stands in, as ever.
        add(record(1, ""));
        add(record(2, "{\"w\":"));
        add(record(3, "{\"w\":100}"));
        let got = unlocked.reconcile(&vault, &log, 1_000).unwrap();
        let said: Vec<_> = got.behind.iter().map(|b| (b.missing, b.unknown)).collect();
        assert_eq!(said, vec![(0, false), (2, true), (1, false)]);
        // Written again by its device, it is whole.
        let own = got.devices[1].clone();
        assert_eq!(own.watermark, 0);
        add(crate::device_entry(crate::DeviceSeen {
            synced_at: 301,
            watermark: got.watermark,
            ..own
        }));
        let got = unlocked.reconcile(&vault, &log, 1_000).unwrap();
        assert_eq!((got.behind[1].missing, got.behind[1].unknown), (0, false));
    }

    #[test]
    fn a_clock_once_set_ahead_does_not_hide_a_device_and_its_record_recovers() {
        const FAR: u64 = NOW + 3650 * DAY;
        let (vault, unlocked, log) = vault();
        let add = |e| log.add(unlocked.seal_entry(&vault, e).unwrap());
        let held = NOW - 40 * DAY;
        add(login("a", held));
        add(crate::device_entry(seen(1, NOW - DAY, held)));
        add(crate::device_entry(seen(2, FAR, held)));
        let got = unlocked.reconcile(&vault, &log, NOW).unwrap();
        // It held the change of 40 days ago: the latest it surely synced.
        assert_eq!(got.devices[1].synced_at, held);
        let asked = unseen_devices(got.behind.clone(), 1, vec![1, 2], NOW);
        assert_eq!(asked.iter().map(|d| d.id).collect::<Vec<_>>(), vec![2]);
        // Its clock is right again and it syncs, as the apps write it.
        for at in [NOW, NOW + 300] {
            let old = unlocked.reconcile(&vault, &log, at).unwrap();
            let synced_at = at.max(old.devices[1].synced_at + 1);
            add(crate::device_entry(seen(2, synced_at, old.watermark)));
            let got = unlocked.reconcile(&vault, &log, at).unwrap();
            assert_eq!(got.devices[1].synced_at, at);
            assert_eq!(got.behind[1].missing, 0);
            assert!(unseen_devices(got.behind, 1, vec![1, 2], at).is_empty());
        }
        // Lost after that, it is asked about a month on.
        let later = NOW + 300 + UNSEEN_ASK;
        add(crate::device_entry(seen(1, later, held)));
        let got = unlocked.reconcile(&vault, &log, later).unwrap();
        assert_eq!(
            unseen_devices(got.behind, 1, vec![1, 2], later).len(),
            1,
            "years before its first record's time"
        );
    }

    #[test]
    fn a_record_with_its_own_time_reads_as_before_on_an_old_device() {
        #[derive(serde::Deserialize)]
        struct OldNote {
            w: u64,
        }
        let (at, notes) = written_over(500, seen_note(40), 9_000);
        assert_eq!((at, notes.as_str()), (9_001, r#"{"w":40,"s":500}"#));
        assert_eq!(serde_json::from_str::<OldNote>(&notes).unwrap().w, 40);
        assert_eq!(synced_at(at, &notes), 500);
        // Over that one, and once the time it had to pass is here.
        let next = written_over(800, seen_note(0), at);
        assert_eq!(next, (9_002, r#"{"w":0,"s":800}"#.to_string()));
        assert_eq!(
            written_over(9_003, seen_note(7), next.0),
            (9_003, seen_note(7))
        );
        // A time after the record's own is damage.
        assert_eq!(synced_at(10, r#"{"w":1,"s":11}"#), 10);
        assert_eq!(synced_at(u64::MAX, ""), LAST_TIME);
        assert_eq!(written_over(1, seen_note(1), u64::MAX).0, u64::MAX);
    }

    #[test]
    fn a_clock_a_little_ahead_is_believed_and_one_behind_is_not() {
        assert_eq!(believed(NOW + CLOCK_SLACK, 5, NOW), NOW + CLOCK_SLACK);
        assert_eq!(believed(NOW + CLOCK_SLACK + 1, 5, NOW), 5);
        assert_eq!(believed(NOW + CLOCK_SLACK + 1, 0, NOW), 0);
        assert_eq!(believed(u64::MAX, u64::MAX, NOW), 0);
        // A clock that started again at 1970: it held a change of last week.
        assert_eq!(believed(60, NOW - 7 * DAY, NOW), NOW - 7 * DAY);
        assert_eq!(believed(60, u64::MAX, NOW), 60);
        assert_eq!(believed(NOW - DAY, NOW, NOW), NOW - DAY);
        assert_eq!(believed(u64::MAX, u64::MAX, u64::MAX), u64::MAX);
    }

    #[test]
    fn a_device_whose_own_clock_is_behind_asks_about_nobody() {
        let (vault, unlocked, log) = vault();
        let year = 365 * DAY;
        for id in [1, 2, 3] {
            let e = crate::device_entry(seen(id, NOW + year + id as u64, NOW + year));
            log.add(unlocked.seal_entry(&vault, e).unwrap());
        }
        let got = unlocked.reconcile(&vault, &log, NOW).unwrap();
        assert!(got.behind.iter().all(|b| !b.unknown));
        assert!(unseen_devices(got.behind, 1, vec![1, 2, 3], NOW).is_empty());
        // A device that hosted another with its clock ahead wrote both
        // records: a third that synced lately says which clock is wrong.
        assert!(can_judge(&[NOW + year, NOW + year, NOW - 5], NOW));
        assert!(!can_judge(&[NOW + year, NOW + year, NOW - UNSEEN_ASK], NOW));
    }

    #[test]
    fn a_watermark_the_vault_never_had_is_unknown() {
        let record = |notes: &str| SeenRecord {
            id: 2,
            name: "D2".into(),
            updated_at: NOW,
            notes: notes.into(),
        };
        let read = |w: u64, newest| {
            let s = read_records(&[record(&seen_note(w))], newest, NOW).remove(0);
            (s.device.watermark, s.unknown)
        };
        assert_eq!(read(u64::MAX, NOW), (0, true));
        // The vault holds that change: its device's clock was ahead.
        assert_eq!(read(NOW + 9 * DAY, NOW + 9 * DAY), (NOW + 9 * DAY, false));
        assert_eq!(read(NOW + DAY, 5), (NOW + DAY, false));
    }

    #[test]
    fn the_decoy_shows_the_same_times_after_a_wrong_clock() {
        let (vault, unlocked, log) = vault();
        let decoy = crate::Vault(
            unlocked
                .0
                .create_decoy(
                    &<p384::SecretKey as p384::elliptic_curve::Generate>::generate_from_rng(
                        &mut vulti_core::rng::OsRng,
                    )
                    .public_key(),
                    &mut vulti_core::rng::OsRng,
                )
                .unwrap(),
        );
        let open = unlocked.open_decoy(&decoy).unwrap();
        let decoy_log = crate::VaultLog(std::sync::Mutex::default());
        let far = crate::device_entry(seen(2, NOW + 900 * DAY, 5));
        // The decoy got its copy before this was put right.
        decoy_log.add(open.seal_entry(&decoy, far.clone()).unwrap());
        log.add(unlocked.seal_entry(&vault, far).unwrap());
        let one = crate::device_entry(seen(1, NOW, 5));
        log.add(unlocked.seal_entry(&vault, one).unwrap());
        let mirror = |now: u64| {
            let real = unlocked.reconcile(&vault, &log, now).unwrap().devices;
            let wanted = real.iter().cloned().map(crate::device_entry).collect();
            let changed = open.mirror(&decoy, &decoy_log, wanted, now).unwrap();
            let shown = open.reconcile(&decoy, &decoy_log, now).unwrap().devices;
            assert_eq!(shown, real);
            changed
        };
        assert!(mirror(NOW));
        assert!(!mirror(NOW), "nothing new, nothing written");
        unlocked.reconcile(&vault, &log, NOW + 60).unwrap();
        let back = crate::device_entry(seen(2, NOW + 60, 5));
        log.add(unlocked.seal_entry(&vault, back).unwrap());
        assert!(mirror(NOW + 60));
        assert!(!mirror(NOW + 60));
    }

    #[test]
    fn two_records_of_one_device_are_one_device() {
        let record = |name: &str, updated_at, notes: &str| SeenRecord {
            id: 2,
            name: name.into(),
            updated_at,
            notes: notes.into(),
        };
        let (a, b) = (record("A", 9, ""), record("B", 4, "{\"w\":3}"));
        let one = read_records(&[a.clone(), b.clone()], 9, 10);
        assert_eq!((one.len(), one[0].device.name.as_str()), (1, "A"));
        assert_eq!(read_records(&[b, a], 9, 10), one);
    }

    /// A new vault, its open session and an empty log.
    fn vault() -> (crate::Vault, crate::UnlockedVault, crate::VaultLog) {
        use vulti_core::rng::OsRng;
        let group =
            <p384::SecretKey as p384::elliptic_curve::Generate>::generate_from_rng(&mut OsRng)
                .public_key();
        let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
        let (vault, unlocked) =
            vulti_core::vault::VaultPublic::create(&group, &k, &mut OsRng).unwrap();
        let log = vulti_core::sync::VaultLog::default();
        (
            crate::Vault(vault),
            crate::UnlockedVault::new(unlocked),
            crate::VaultLog(std::sync::Mutex::new(log)),
        )
    }

    fn login(id: &str, at: u64) -> crate::Entry {
        crate::Entry {
            id: id.into(),
            host: format!("{id}.com"),
            username: id.into(),
            password: "pw".into(),
            created_at: at,
            updated_at: at,
            ..crate::Entry::default()
        }
    }

    fn deleted(id: &str, at: u64) -> crate::Entry {
        crate::Entry {
            deleted: true,
            ..login(id, at)
        }
    }

    #[test]
    fn a_deletion_is_a_change_and_the_watermark_never_goes_down() {
        let (vault, unlocked, log) = vault();
        let add = |e| log.add(unlocked.seal_entry(&vault, e).unwrap());
        let read = || unlocked.reconcile(&vault, &log, 1_000).unwrap();
        add(login("a", 100));
        add(login("b", 200));
        add(crate::device_entry(seen(2, 200, 200)));
        let before = read();
        assert_eq!((before.watermark, before.behind[0].missing), (200, 0));
        // The newest entry goes: device 2 has not heard of it. The marker
        // holds the login still, so the first read writes it again without,
        // a second later, and that one counts from then on.
        add(deleted("b", 300));
        for _ in 0..2 {
            let after = read();
            assert_eq!(after.entries.len(), 1);
            assert_eq!(after.watermark, 301);
            let b = &after.behind[0];
            assert_eq!((b.missing, b.oldest_missing), (1, 301));
        }
        // It syncs and holds the deletion; a bookkeeping record's is none.
        add(crate::device_entry(seen(2, 400, 301)));
        add(deleted("vulti-uses-3", 500));
        let synced = read();
        assert_eq!((synced.watermark, synced.behind[0].missing), (301, 0));
    }

    #[test]
    fn a_login_folded_into_another_counts_the_same_at_once_and_later() {
        let (vault, unlocked, log) = vault();
        // One login added apart on two devices: one stays, one is deleted.
        for (id, at) in [("x", 100), ("y", 200)] {
            let e = crate::Entry {
                host: "same.com".into(),
                username: "jo".into(),
                ..login(id, at)
            };
            log.add(unlocked.seal_entry(&vault, e).unwrap());
        }
        let device = crate::device_entry(seen(2, 200, 200));
        log.add(unlocked.seal_entry(&vault, device).unwrap());
        let read = || unlocked.reconcile(&vault, &log, 1_000).unwrap();
        let (first, second) = (read(), read());
        assert_eq!(first.entries.len(), 1);
        // The deletion is dated 201, the login that stays 202 (merge::after).
        assert_eq!((first.watermark, first.behind[0].missing), (202, 2));
        assert_eq!(first.behind, second.behind);
        assert_eq!(first.watermark, second.watermark);
    }

    #[test]
    fn the_vault_counts_what_a_device_misses_from_its_record() {
        use vulti_core::rng::OsRng;
        let group =
            <p384::SecretKey as p384::elliptic_curve::Generate>::generate_from_rng(&mut OsRng)
                .public_key();
        let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
        let (vault, unlocked) =
            vulti_core::vault::VaultPublic::create(&group, &k, &mut OsRng).unwrap();
        let (vault, unlocked) = (crate::Vault(vault), crate::UnlockedVault::new(unlocked));
        let log = crate::VaultLog::new();
        let login = |id: &str, at: u64| crate::Entry {
            id: id.into(),
            host: "a.com".into(),
            username: id.into(),
            password: "pw".into(),
            created_at: at,
            updated_at: at,
            ..crate::Entry::default()
        };
        log.add(unlocked.seal_entry(&vault, login("a", 100)).unwrap());
        // Device 2 synced at 150 holding everything up to 100.
        let seen = crate::DeviceSeen {
            id: 2,
            name: "Pixel".into(),
            synced_at: 150,
            watermark: 100,
        };
        log.add(
            unlocked
                .seal_entry(&vault, crate::device_entry(seen.clone()))
                .unwrap(),
        );
        log.add(unlocked.seal_entry(&vault, login("b", 200)).unwrap());
        log.add(unlocked.seal_entry(&vault, login("c", 300)).unwrap());
        let got = unlocked.reconcile(&vault, &log, 400).unwrap();
        assert_eq!(got.devices, vec![seen]);
        assert_eq!(
            got.watermark, 300,
            "the newest change, not the device record"
        );
        assert_eq!(
            got.behind,
            vec![DeviceBehind {
                id: 2,
                name: "Pixel".into(),
                last_seen: 150,
                missing: 2,
                oldest_missing: 200,
                unknown: false
            }]
        );
    }

    #[test]
    fn every_app_gets_the_same_list_whatever_order_it_passes() {
        let ask = |b: &[DeviceBehind], roster: &[u8]| {
            let a = unseen_devices(b.to_vec(), 1, roster.to_vec(), NOW);
            a.into_iter().map(|d| (d.id, d.name)).collect::<Vec<_>>()
        };
        let (two, three) = (behind(2, 5, 1, 1), behind(3, 4, 2, 1));
        let want = vec![(2, "D2".to_string()), (3, "D3".to_string())];
        assert_eq!(ask(&[two.clone(), three.clone()], &[1, 2, 3]), want);
        assert_eq!(ask(&[three.clone(), two.clone()], &[3, 1, 2]), want);
        // Two records of one device: one line, and none once either is recent.
        let older = DeviceBehind {
            name: "old".into(),
            ..behind(2, 3, 9, 1)
        };
        assert_eq!(
            ask(&[older.clone(), three.clone(), two.clone()], &[2, 3]),
            want
        );
        assert_eq!(ask(&[two, older.clone(), three], &[2, 3]), want);
        assert_eq!(ask(&[older.clone(), behind(2, NOW, 0, 0)], &[2, 3]), vec![]);
        assert_eq!(ask(&[behind(2, NOW, 0, 0), older], &[2, 3]), vec![]);
        // Two that differ in nothing but what is known.
        let known = behind(2, 5, 1, 1);
        let unknown = DeviceBehind {
            unknown: true,
            ..known.clone()
        };
        let first = |b: [&DeviceBehind; 2]| {
            let b = b.map(Clone::clone).to_vec();
            unseen_devices(b, 1, vec![2], NOW).remove(0).unknown
        };
        assert!(first([&known, &unknown]) && first([&unknown, &known]));
    }

    #[test]
    fn a_co_signer_or_a_key_is_never_asked_about() {
        // An emergency key is 4, a one-device vault's code 5, co-signers 6
        // to 15 (docs/SPEC.md 6.27, 6.35): none of them syncs.
        let b: Vec<_> = (0..=255).map(|id| behind(id, 0, 9, 1)).collect();
        let asked = unseen_devices(b, 1, (0..=255).collect(), NOW);
        assert_eq!(asked.iter().map(|d| d.id).collect::<Vec<_>>(), vec![2, 3]);
    }

    #[test]
    fn a_device_lost_before_its_first_sync_is_asked_about_in_the_end() {
        let (vault, unlocked, log) = vault();
        let add = |e| log.add(unlocked.seal_entry(&vault, e).unwrap());
        add(crate::device_entry(seen(1, NOW, 5)));
        let roster = vec![3, 6, 1, 4, 3];
        let got = unlocked.reconcile(&vault, &log, NOW).unwrap();
        let none = unrecorded_devices(got.devices, roster.clone());
        assert_eq!(none, vec![3], "not a key or a co-signer");
        for id in none {
            add(crate::device_entry(seen(id, NOW, 0)));
        }
        let ask = |now| {
            let got = unlocked.reconcile(&vault, &log, now).unwrap();
            assert!(unrecorded_devices(got.devices, roster.clone()).is_empty());
            let asked = unseen_devices(got.behind, 1, roster.clone(), now);
            asked.into_iter().map(|d| d.id).collect::<Vec<_>>()
        };
        assert_eq!(ask(NOW + UNSEEN_ASK - 1), Vec::<u8>::new());
        assert_eq!(ask(NOW + UNSEEN_ASK), vec![3]);
        // It was only late: its first sync takes the card away.
        add(crate::device_entry(seen(3, NOW + UNSEEN_ASK, 5)));
        assert_eq!(ask(NOW + UNSEEN_ASK), Vec::<u8>::new());
    }

    #[test]
    fn a_device_no_longer_in_the_roster_is_ignored() {
        let b = vec![behind(1, NOW, 0, 0), behind(3, 0, 9, 1)];
        assert!(unseen_devices(b, 1, vec![1, 2], NOW).is_empty());
    }
}
