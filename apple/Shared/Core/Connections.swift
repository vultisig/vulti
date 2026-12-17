// The sessions open right now with the vault's other devices and with the
// people it shares with (docs/APP-UI.md "Inbox"): who, and which way the
// connection goes. Memory only: what the Inbox's "Connection" lines show.
import Foundation

final class Connections: @unchecked Sendable {
    static let shared = Connections()

    struct Peer: Equatable, Sendable {
        let name: String
        /// How it goes now (`ByteStream.routeName`): "local", "direct" or
        /// "relay". The session says again when it changes.
        let way: String
    }

    private let lock = NSLock()
    private var open: [ObjectIdentifier: Peer] = [:]
    private var watchers: [UUID: @Sendable () -> Void] = [:]

    /// One line a device, by name; a device reached two ways is said once: local before direct before relay.
    var now: [Peer] {
        let all = lock.withLock { Array(open.values) }
        var byName: [String: Peer] = [:]
        func rank(_ way: String) -> Int { way == "local" ? 0 : way == "direct" ? 1 : 2 }
        for p in all where byName[p.name].map({ rank(p.way) < rank($0.way) }) ?? true { byName[p.name] = p }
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
