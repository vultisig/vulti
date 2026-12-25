// Refreshing a device's key (docs/APP-PROTOCOL.md "Refreshing a device's
// key"): a device whose ML-DSA key changed (the 2026-12-20 incident: its
// P-256 key is the same, its seed was lost and made again) is pinned again
// at an ordinary unlock. The device whose key changed unlocks and shows its
// code; a device of the vault scans it, sees a device it knows by its
// P-256 key with another ML-DSA key, says "<name> will refresh its key"
// and goes on at Continue. The unlock runs as ever: only a device that
// holds its share opens the vault. Once it has, each side writes the
// other's new pin (and the changed device its own). No new messages.
// A device with a new P-256 key is not refreshed: that is Add device.
import Foundation

enum RefreshError: Error, LocalizedError, Equatable {
    /// The P-256 key is not the one the roster holds for that device.
    case newKey
    /// Not one of this vault's devices.
    case notThisVault

    var errorDescription: String? {
        switch self {
        case .newKey: return tr("That device has a new key. Add it again with Add device.")
        case .notThisVault: return tr("Not one of this vault's devices")
        }
    }
}

/// The rules for a new pin, apart from the sessions (tested on their own).
enum Repin {
    /// The roster with device `id`'s pin replaced by `pin`: whole, with the
    /// P-256 key the roster has for `id`, and no other device's.
    static func entry(_ roster: [UInt8: Data], id: UInt8, pin: Data) throws -> [UInt8: Data] {
        if RustCore.roster {
            do { try pinAllowed(roster: roster, id: id, pin: pin) } catch {
                switch error as? PinRefused {
                case .NotThisVault: throw RefreshError.notThisVault
                case .Malformed: throw ProtocolError.malformed("identity")
                default: throw RefreshError.newKey
                }
            }
        } else {
            guard let kept = roster[id] else { throw RefreshError.notThisVault }
            guard Pin.valid(pin) else { throw ProtocolError.malformed("identity") }
            guard Pin.same(kept, pin) else { throw RefreshError.newKey }
            guard !roster.contains(where: { $0.key != id && Pin.same($0.value, pin) }) else { throw RefreshError.newKey }
        }
        var r = roster
        r[id] = pin
        return r
    }

    /// The peer's pin is whole and differs from the roster's only in its
    /// ML-DSA key (one without an ML-DSA key is no change: it is refused).
    static func changed(_ roster: [UInt8: Data], id: UInt8, pin: Data) -> Bool {
        guard let kept = roster[id] else { return false }
        return RustCore.roster ? pinRefreshed(kept: kept, pin: pin) : Pin.valid(pin) && kept != pin && Pin.same(kept, pin)
    }

    /// Device `id` is pinned again as `pin` once the vault has opened with it:
    /// `changed`, and a pin `entry` takes.
    static func toRefresh(_ roster: [UInt8: Data], id: UInt8, pin: Data) -> Bool {
        RustCore.roster ? pinToRefresh(roster: roster, id: id, pin: pin)
            : changed(roster, id: id, pin: pin) && (try? entry(roster, id: id, pin: pin)) != nil
    }

    /// After an unlock with `peerId` opened the vault (so it holds its
    /// share): its pin as it showed it, and this device's own as it is,
    /// where either differs from the roster only in its ML-DSA key. The
    /// vault as saved, or nil when nothing changed (or a decoy vault, which
    /// writes nothing).
    static func afterUnlock(_ stored: StoredVault, store: VaultStore, peerId: UInt8, peerPin: Data,
                            own: Data, peerName: String) -> StoredVault? {
        guard !stored.isDecoy else { return nil }
        var roster = stored.roster
        var who: [String] = []
        if toRefresh(roster, id: peerId, pin: peerPin) {
            roster[peerId] = peerPin
            who.append(peerName)
        }
        if toRefresh(roster, id: stored.deviceId, pin: own) {
            roster[stored.deviceId] = own
            who.append("this device")
        }
        guard roster != stored.roster, let saved = try? store.repinned(stored, roster: roster) else { return nil }
        if who.contains(peerName) { store.main.recordActivity("device_refreshed", name: peerName) }
        Log.net("refresh: pinned again: \(who.joined(separator: ", ")) (\(IdentityCheck.fingerprint(peerPin)))")
        return saved
    }
}
