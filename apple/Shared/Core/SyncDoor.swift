// The device's one automatic-sync listener (docs/APP-PROTOCOL.md "Sessions
// and asks, by vault"). A device with two homes hosts for both vaults at
// once: one of them unlocked perhaps, the other locked. Two devices can be
// in both vaults with the same identity keys, so the listener pins the
// devices of every home's roster (and kept members), then takes the home
// from the `mark` in the guest's first message.
import Foundation
import Network

/// A home's host behind the door: the unlocked vault's (`AutoSyncHost`) or
/// the locked home's (`LockedSyncHost`), made with `room: true`.
protocol SyncRoom: AnyObject, Sendable {
    /// The mark of the home's vault; nil: none.
    var roomMark: String? { get }
    /// The peers it pins now; nil: it takes no connection now.
    func roomPeers() -> [Data]?
    func roomKnows(_ peer: Data) -> Bool
    /// `mark` names this room's vault: its home's vault's, and, while the
    /// home's decoy is the one open, the decoy's too (its members and its
    /// other devices say that one).
    func roomAnswers(_ mark: String) -> Bool
    /// `peer` is one of the vault's own devices (in its roster), not only a member kept beside it.
    func roomHasDevice(_ peer: Data) -> Bool
    /// A connection for this home, its first message read.
    func serve(_ ch: SecureChannel, hello: JSON) async
}

extension SyncRoom {
    func roomAnswers(_ mark: String) -> Bool { roomMark == mark }
    func roomHasDevice(_ peer: Data) -> Bool { roomKnows(peer) }
}

final class SyncDoor: SyncHosting, @unchecked Sendable {
    let identity: IdentityKeyProvider
    let tailcat: TailcatNode?
    private let listener: NWListener
    private let queue = DispatchQueue(label: "vulti.syncdoor")
    private let lock = NSLock()
    private var stopped = false
    private var _paused = false
    /// The rooms, by home number.
    private var rooms: [Int: any SyncRoom] = [:]

    /// A QR session is on screen: automatic connections are refused meanwhile.
    var paused: Bool {
        get { lock.withLock { _paused } }
        set { lock.withLock { _paused = newValue } }
    }

    /// The listener failed: it will not come back by itself, so whoever
    /// started this door starts another. Set before `start`.
    var onFailed: (@Sendable () -> Void)?

    /// The name it advertises under (tests).
    var serviceName: String? { listener.service?.name }

    init(identity: IdentityKeyProvider, advertise: Bool = true, loopbackOnly: Bool = false,
         tailcat: TailcatNode? = TailcatNode.shared) throws {
        self.identity = identity
        self.tailcat = tailcat
        listener = try AutoSync.listener(advertise: advertise, loopbackOnly: loopbackOnly)
    }

    /// The host of home `n` (nil: that home hosts nothing now).
    func set(_ room: (any SyncRoom)?, home n: Int) { lock.withLock { rooms[n] = room } }
    func room(_ n: Int) -> (any SyncRoom)? { lock.withLock { rooms[n] } }
    var isEmpty: Bool { lock.withLock { rooms.isEmpty } }

    /// Starts listening; returns the port.
    func start() async throws -> UInt16 {
        let ready = OneShot<UInt16>()
        listener.stateUpdateHandler = { [listener, weak self] state in
            switch state {
            case .ready: ready.resolve(listener.port?.rawValue ?? 0)
            case .failed(let e): Log.net("auto: door: listener failed: \(e)"); ready.fail(e); self?.onFailed?()
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] c in self?.accept(FramedConnection(c)) }
        listener.start(queue: queue)
        tailcat?.host(sync: self)
        return try await withTimeout(10) { try await ready.wait() }
    }

    func stop() {
        tailcat?.stopHosting(sync: self)
        listener.cancel()
        lock.withLock { stopped = true; rooms = [:] }
    }

    /// The rooms in home order (home 0 first: the fallback's choice).
    private func ordered() -> [any SyncRoom] { lock.withLock { rooms.sorted { $0.key < $1.key }.map(\.value) } }

    /// The room a first message is for: the one whose vault has its
    /// `mark` and that knows the sender; without a mark (an older build),
    /// the one whose roster has the sender, then one that knows it as a
    /// member, the lower home number first within each.
    static func pick(_ rooms: [any SyncRoom], mark: String?, peer: Data) -> (any SyncRoom)? {
        if let mark, !mark.isEmpty { return rooms.first { $0.roomAnswers(mark) && $0.roomKnows(peer) } }
        return rooms.first { $0.roomHasDevice(peer) } ?? rooms.first { $0.roomKnows(peer) }
    }

    /// One incoming connection, local or over tailcat.
    func accept(_ conn: FramedConnection) {
        Task.detached { [weak self] in
            do {
                try await conn.start()
                guard let self, !self.lock.withLock({ self.stopped }), !self.paused else { conn.close(); return }
                let rooms = self.ordered()
                // The union of every home's devices and kept members.
                var peers: [Data] = []
                for p in rooms.compactMap({ $0.roomPeers() }).joined() where !peers.contains(where: { Pin.same($0, p) }) {
                    peers.append(p)
                }
                guard !peers.isEmpty else { conn.close(); return }
                guard let ch = try await AutoSync.handshake(conn, identity: self.identity, allowedPeers: peers) else { return }
                do {
                    let hello = try await withTimeout(15) {
                        try await ch.next { $0.t == "sync_hello" || CodePieces.scanOnlyTypes.contains($0.t) }
                    }
                    guard let room = Self.pick(rooms, mark: hello["mark"] as? String, peer: ch.session.peerIdentity()) else {
                        // No home has that vault with that peer.
                        if hello.t == "sync_hello" { try? ch.send(["t": "sync_none"]); ch.closeSoon() } else { ch.close() }
                        return
                    }
                    await room.serve(ch, hello: hello)
                } catch {
                    Log.net("auto: door: \(error)")
                    ch.close()
                }
            } catch {
                Log.net("auto: door: connection dropped: \(error)")
                conn.close()
            }
        }
    }
}
