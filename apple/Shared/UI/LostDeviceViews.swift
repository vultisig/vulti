// A device not seen for a month (docs/SPEC.md 6.37): every other device of
// the vault asks "<name> hasn't synced in a month. Still have it?" at the
// top of the vault list and under the device in Settings. Replace device
// starts Add device (a new device in the lost one's place); in a two-device
// vault it reads the emergency key first, which stands in for the lost
// device (EmergencyModel.swift `replaceWithEmergencyKey`); I still have
// it hides the line for that device for 30 days, on this device only.
//
//   lost-kept.json   {"v":1,"until":{"<device>":<unix s>}}
//                    in the main vault's folder: I still have it, per device.
import SwiftUI

extension SharedContainer {
    var lostKeptURL: URL { dir.appendingPathComponent("lost-kept.json") }

    /// Until when each device's "Still have it?" stays hidden.
    func lostKept() -> [UInt8: UInt64] {
        guard let d = try? Data(contentsOf: lostKeptURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1, let until = j["until"] as? JSON else { return [:] }
        var out: [UInt8: UInt64] = [:]
        for (k, v) in until {
            guard let id = UInt8(k), let t = (v as? NSNumber)?.uint64Value else { continue }
            out[id] = t
        }
        return out
    }

    func keepLost(_ device: UInt8, until: UInt64) {
        var m = lostKept()
        m[device] = until
        let until: JSON = Dictionary(uniqueKeysWithValues: m.map { (String($0.key), NSNumber(value: $0.value) as Any) })
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try JSONSerialization.data(withJSONObject: ["v": 1, "until": until] as JSON, options: [.sortedKeys])
                .write(to: lostKeptURL, options: .atomic)
        } catch {
            Log.net("lost: \(error)")
        }
    }
}

extension AppModel {
    /// "I still have it" hides the line this long.
    static let lostKeepFor: UInt64 = 30 * 86_400

    /// The unlocked main vault's devices not seen for 30 days, less those
    /// this device was told it still has. The decoy shows them too: it
    /// mirrors the real vault's device records, and no screen may tell the
    /// two apart.
    var lostDevices: [DeviceBehind] {
        guard let stored, device != nil, stored.isDecoy || store.isVault(stored.vault), !stored.isOneDevice else { return [] }
        let now = VaultOps.now()
        let kept = store.main.lostKept()
        return unseenDevices(behind: contents.behind, me: stored.deviceId, roster: Data(stored.roster.keys.sorted()), now: now)
            .filter { (kept[$0.id] ?? 0) <= now }
    }

    /// I still have it: the line goes for 30 days.
    func stillHave(_ device: UInt8) {
        store.main.keepLost(device, until: VaultOps.now() + Self.lostKeepFor)
        objectWillChange.send()
    }
}

/// One lost device's line. `replace`: what Replace device does first (Settings closes itself).
struct LostDeviceCard: View {
    @ObservedObject var model: AppModel
    let lost: DeviceBehind
    var replace: () -> Void = {}

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(tr("{0} hasn't synced in a month. Still have it?", lost.name), systemImage: "exclamationmark.arrow.triangle.2.circlepath")
                .foregroundStyle(Palette.review)
            HStack(spacing: 16) {
                Button(tr("Replace device")) {
                    replace()
                    model.replaceDevice(lost)
                }
                Button(tr("I still have it")) { model.stillHave(lost.id) }
            }
            #if os(iOS)
            .buttonStyle(.press)
            #endif
        }
    }
}

/// The vault list's top lines: one per lost device.
struct LostDeviceBanners: View {
    @ObservedObject var model: AppModel

    var body: some View {
        ForEach(model.lostDevices, id: \.id) { lost in
            Section { LostDeviceCard(model: model, lost: lost) }
        }
    }
}
