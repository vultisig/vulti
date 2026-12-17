// The sessions open right now with the vault's other devices and with the
// people it shares with (docs/APP-UI.md "Inbox"): who, and which way the
// connection goes. Memory only: what the Inbox's "Connection" lines show.
import Foundation

final class Connections: @unchecked Sendable {
    static let shared = Connections()

    struct Peer: Equatable, Sendable {
        let name: String
        /// "Wi-Fi" (the local network), "tailcat" or "iroh".
        let way: String
    }

    private let lock = NSLock()
    private var open: [ObjectIdentifier: Peer] = [:]
    private var watchers: [UUID: @Sendable () -> Void] = [:]

    /// One line a device, by name; a device reached two ways is said once, the local network first.
    var now: [Peer] {
        let all = lock.withLock { Array(open.values) }
        var byName: [String: Peer] = [:]
        for p in all where byName[p.name] == nil || p.way == "Wi-Fi" { byName[p.name] = p }
        return byName.values.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    func set(_ session: AnyObject, name: String, way: String) {
        let peer = Peer(name: name, way: way)
        let id = ObjectIdentifier(session)
        let changed: Bool = lock.withLock {
            if open[id] == peer { return false }
            open[id] = peer
            return true
        }
        if changed { tell() }
    }

    func remove(_ session: AnyObject) {
        if lock.withLock({ open.removeValue(forKey: ObjectIdentifier(session)) }) != nil { tell() }
    }

    /// Called (any thread) whenever a session opens, ends or is named.
    func watch(_ f: @escaping @Sendable () -> Void) -> UUID {
        let id = UUID()
        lock.withLock { watchers[id] = f }
        return id
    }

    func unwatch(_ id: UUID) { lock.withLock { watchers[id] = nil } }

    private func tell() { lock.withLock { Array(watchers.values) }.forEach { $0() } }
}
