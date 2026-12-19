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

    /// What became of the last try to reach a device this one keeps
    /// dialing and has no session with: the Inbox says why it is not
    /// connected.
    enum Attempt: String, Sendable {
        /// A dial is out now.
        case trying
        /// Neither tailcat nor iroh got through: Vulti is not open there, or it has no network.
        case noAnswer
        /// It answered and would not open a session.
        case refused
        /// It answered and the session did not open (the connection failed part way).
        case failed
        /// A session opened and has ended since.
        case ended
        /// This device has no address for it yet: only the local network can find it.
        case noAddress
    }

    struct Waiting: Equatable, Sendable {
        /// The device's id in the roster (a member's owner devices above 1000).
        let key: Int
        /// Its name, when a session in this run has said it.
        let name: String?
        let attempt: Attempt
        let at: Date
    }

    private let lock = NSLock()
    private var open: [ObjectIdentifier: Peer] = [:]
    private var attempts: [Int: (identity: Data, attempt: Attempt, at: Date)] = [:]
    private var names: [Data: String] = [:]

    /// The devices this one keeps trying and has no session with, by id. One whose name has an open
    /// session (found another way) is left out.
    var waiting: [Waiting] {
        lock.withLock {
            let connected = Set(open.values.map(\.name))
            return attempts.sorted { $0.key < $1.key }.compactMap { key, a in
                let name = names[a.identity]
                if let name, connected.contains(name) { return nil }
                return Waiting(key: key, name: name, attempt: a.attempt, at: a.at)
            }
        }
    }

    /// A session with `identity` said its name: kept for this run, for `waiting`.
    func learn(_ identity: Data, name: String) {
        guard !name.isEmpty else { return }
        let changed: Bool = lock.withLock {
            if names[identity] == name { return false }
            names[identity] = name
            return true
        }
        if changed { tell() }
    }

    func attempt(_ key: Int, identity: Data, _ attempt: Attempt) {
        let changed: Bool = lock.withLock {
            if let old = attempts[key], old.attempt == attempt, attempt == .noAddress || attempt == .trying { return false }
            attempts[key] = (identity, attempt, Date())
            return true
        }
        if changed { tell() }
    }

    /// Device `key` has a session: nothing to say of tries.
    func settled(_ key: Int) {
        if lock.withLock({ attempts.removeValue(forKey: key) }) != nil { tell() }
    }

    /// Only `keys` are still tried (the roster changed, or dialing stopped).
    func keepAttempts(_ keys: Set<Int>) {
        let changed: Bool = lock.withLock {
            let n = attempts.count
            attempts = attempts.filter { keys.contains($0.key) }
            return attempts.count != n
        }
        if changed { tell() }
    }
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
