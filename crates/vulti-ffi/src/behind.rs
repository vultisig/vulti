//! A device that has fallen behind (docs/SPEC.md 6.36): what each device of
//! the vault is missing, from the watermark in its sync record, and what the
//! others do about it. One place decides, so every device decides the same.

use crate::{DeviceSeen, MEMBERS};

/// A day, in seconds.
const DAY: u64 = 86_400;
/// Not seen for this long: ask on the other devices whether it is lost.
pub const UNSEEN_ASK: u64 = 30 * DAY;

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
}

/// The notes that hold `watermark`; none for 0.
pub(crate) fn seen_note(watermark: u64) -> String {
    if watermark == 0 {
        return String::new();
    }
    serde_json::to_string(&SeenNote { w: watermark }).unwrap_or_default()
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
/// newest record, whatever order they come in.
pub(crate) fn read_records(records: &[SeenRecord]) -> Vec<Seen> {
    let mut seen: Vec<Seen> = records
        .iter()
        .map(|r| {
            // No notes: a record from before watermarks. Any others hold one.
            let note = serde_json::from_str::<SeenNote>(&r.notes);
            let unknown = note.is_err() && !r.notes.is_empty();
            Seen {
                device: DeviceSeen {
                    id: r.id,
                    name: r.name.clone(),
                    synced_at: r.updated_at,
                    watermark: note.map_or(0, |n| n.w),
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
    });
    behind.dedup_by_key(|d| d.id);
    behind
        .into_iter()
        .filter(|d| d.id != me && syncs(d.id) && roster.contains(&d.id))
        .filter(|d| now.saturating_sub(d.last_seen) >= UNSEEN_ASK)
        .collect()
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
    fn two_records_of_one_device_are_one_device() {
        let record = |name: &str, updated_at, notes: &str| SeenRecord {
            id: 2,
            name: name.into(),
            updated_at,
            notes: notes.into(),
        };
        let (a, b) = (record("A", 9, ""), record("B", 4, "{\"w\":3}"));
        let one = read_records(&[a.clone(), b.clone()]);
        assert_eq!((one.len(), one[0].device.name.as_str()), (1, "A"));
        assert_eq!(read_records(&[b, a]), one);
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
        // The newest entry goes: device 2 has not heard of it.
        add(deleted("b", 300));
        for _ in 0..2 {
            let after = read();
            assert_eq!(after.entries.len(), 1);
            assert_eq!(after.watermark, 300);
            let b = &after.behind[0];
            assert_eq!((b.missing, b.oldest_missing), (1, 300));
        }
        // It syncs and holds the deletion; a bookkeeping record's is none.
        add(crate::device_entry(seen(2, 400, 300)));
        add(deleted("vulti-uses-3", 500));
        let synced = read();
        assert_eq!((synced.watermark, synced.behind[0].missing), (300, 0));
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
        assert_eq!((first.watermark, first.behind[0].missing), (201, 2));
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
    fn a_device_no_longer_in_the_roster_is_ignored() {
        let b = vec![behind(1, NOW, 0, 0), behind(3, 0, 9, 1)];
        assert!(unseen_devices(b, 1, vec![1, 2], NOW).is_empty());
    }
}
