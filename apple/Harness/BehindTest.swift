// A device that falls behind (docs/SPEC.md 6.36), with no devices: its sync
// record's watermark, the devices the lost-device card asks about, and what
// Replace device starts.
import Foundation

enum BehindTest {
    static func run() {
        print("-- behind")
        let day: UInt64 = 86_400, t0: UInt64 = 100 * day

        // The card: the other roster devices not seen for a month.
        let records = [DeviceBehind(id: 1, name: "Mac", lastSeen: t0 - 60, missing: 0, oldestMissing: 0),
                       DeviceBehind(id: 2, name: "Phone", lastSeen: t0 - 29 * day, missing: 4, oldestMissing: t0 - 29 * day),
                       DeviceBehind(id: 3, name: "iPad", lastSeen: t0 - 30 * day, missing: 9, oldestMissing: t0 - 30 * day),
                       DeviceBehind(id: 4, name: "Gone", lastSeen: t0 - 90 * day, missing: 9, oldestMissing: t0 - 90 * day)]
        let asked = unseenDevices(behind: records, me: 1, roster: Data([1, 2, 3]), now: t0)
        check(asked.map(\.id) == [3] && asked[0].name == "iPad",
              "the card asks about a device not seen for 30 days, never itself or one off the roster: \(asked.map(\.id))")
        check(unseenDevices(behind: records, me: 3, roster: Data([1, 2, 3]), now: t0).isEmpty,
              "a device never asks about itself")

        // Replace device on the card: a two-device vault reads the emergency key; three devices, or a
        // vault already opened with the key, run Add device.
        check(ReplaceLost.path(devices: 2, openedWithKey: false) == .emergencyKey
                && ReplaceLost.path(devices: 3, openedWithKey: false) == .addDevice
                && ReplaceLost.path(devices: 2, openedWithKey: true) == .addDevice,
              "Replace device: the emergency key in a two-device vault, Add device with three or once opened with the key")

        // The sync record: written again a minute on when the vault has newer changes, else every 5 minutes.
        let rec = DeviceSeen(id: 2, name: "Phone", syncedAt: t0, watermark: 500)
        check(UnlockedDevice.writesSeen(nil, name: "Phone", watermark: 0, now: t0)
                && UnlockedDevice.writesSeen(rec, name: "iPhone", watermark: 500, now: t0 + 1)
                && !UnlockedDevice.writesSeen(rec, name: "Phone", watermark: 500, now: t0 + 299)
                && UnlockedDevice.writesSeen(rec, name: "Phone", watermark: 500, now: t0 + 300)
                && !UnlockedDevice.writesSeen(rec, name: "Phone", watermark: 600, now: t0 + 59)
                && UnlockedDevice.writesSeen(rec, name: "Phone", watermark: 600, now: t0 + 60),
              "a sync record is rewritten after 5 minutes, or after a minute when the watermark grew")
    }
}
