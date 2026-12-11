// Drops between devices (docs/APP-PROTOCOL.md "Drops"): what two owner
// devices of the same main vault say to each other about drops, on any
// session they have (a link, a locked device's session, two locked
// devices). `DropHub` is the device's side of all its sessions; `DropPeer`
// is one session.
//
//   drops            what each side holds whole, and its gone list
//   chunk_list_want  -> chunk_list | blob_none
//   chunk_want       -> chunk, chunk, ... | blob_none
//   drop_done        a device has all of a drop: the others delete it
import Foundation

final class DropHub: @unchecked Sendable {
    private static let hubsLock = NSLock()
    private static var hubs: [String: DropHub] = [:]

    /// The one hub of a main vault's files on this device.
    static func of(main: SharedContainer, blobs: BlobStore) -> DropHub {
        hubsLock.withLock {
            let key = main.dir.standardizedFileURL.path
            if let h = hubs[key] { return h }
            let h = DropHub(main: main, blobs: blobs.dir, owner: false)
            hubs[key] = h
            return h
        }
    }

    /// A member's hub: the drops between this device and the owner of the
    /// logins shared with it, kept in its membership folder. Tickets are
    /// for the owner's devices' keys, as the share packages brought them.
    static func member(_ container: SharedContainer) -> DropHub {
        hubsLock.withLock {
            let key = container.dir.standardizedFileURL.path
            if let h = hubs[key] { return h }
            let blobs = container.dir.appendingPathComponent("drops", isDirectory: true).appendingPathComponent("blobs", isDirectory: true)
            let h = DropHub(main: container, blobs: blobs, owner: true)
            hubs[key] = h
            return h
        }
    }

    static func of(_ store: VaultStore) -> DropHub { of(main: store.main, blobs: store.blobs) }

    let store: DropStore
    let main: SharedContainer
    private let lock = NSLock()
    private var peers: [ObjectIdentifier: DropPeer] = [:]
    /// Drops being taken: the chunk the reader wants first.
    private var wanted: [String: UInt64] = [:]
    /// The session each is being taken from.
    private var claims: [String: ObjectIdentifier] = [:]
    private var watchers: [UUID: @Sendable () -> Void] = [:]

    /// A member's hub, whose sessions are with the owner's devices.
    let withOwner: Bool

    private init(main: SharedContainer, blobs: URL, owner: Bool) {
        self.main = main
        self.withOwner = owner
        self.store = DropStore(dir: main.dir.appendingPathComponent("drops", isDirectory: true), blobs: blobs)
    }

    /// A session with another owner device of the main vault. nil without
    /// a main vault or a quick key: then this device takes no part.
    /// `with`: on an owner device, the member the session is with (its id,
    /// checked by the caller); "" for one of the vault's own devices, and
    /// on a member's hub.
    func register(channel: SecureChannel, ownKey: Data?, with: String = "") -> DropPeer? {
        guard let ownKey, withOwner || main.vaultBytes() != nil else { return nil }
        store.expire()
        let peer = DropPeer(hub: self, channel: channel, ownKey: ownKey, circle: with)
        lock.withLock { peers[ObjectIdentifier(peer)] = peer }
        return peer
    }

    fileprivate func unregister(_ peer: DropPeer) {
        let id = ObjectIdentifier(peer)
        lock.withLock {
            peers[id] = nil
            claims = claims.filter { $0.value != id }
        }
        pumpAll()
    }

    private var open: [DropPeer] { lock.withLock { Array(peers.values) } }

    /// Called when the drops kept here changed (for the screens).
    @discardableResult func watch(_ f: @escaping @Sendable () -> Void) -> UUID {
        let id = UUID()
        lock.withLock { watchers[id] = f }
        return id
    }

    func unwatch(_ id: UUID) { lock.withLock { watchers[id] = nil } }

    /// The drops or the gone list changed here: every session is told.
    func changed() {
        for p in open { p.tell() }
        for w in lock.withLock({ Array(watchers.values) }) { w() }
    }

    // MARK: dropping

    /// Drops a file to the vault's other devices.
    /// `to`: a member (its id and device key) instead of the vault's own devices.
    @discardableResult func drop(file url: URL, name: String, mime: String, from: String, ownKey: Data?,
                                 to: (id: String, key: Data)? = nil) throws -> DropFile {
        let d = try store.drop(file: url, name: name, mime: mime, from: from, peers: peers(ownKey, to), with: to?.id ?? "")
        changed()
        return d
    }

    /// Drops bytes in memory.
    @discardableResult func drop(data: Data, name: String, mime: String, from: String, ownKey: Data?,
                                 to: (id: String, key: Data)? = nil) throws -> DropFile {
        let d = try store.drop(data: data, name: name, mime: mime, from: from, peers: peers(ownKey, to), with: to?.id ?? "")
        changed()
        return d
    }

    private func peers(_ ownKey: Data?, _ to: (id: String, key: Data)?) -> [Data] {
        if let to { return [to.key] }
        return main.peerKeys().filter { $0 != ownKey }
    }

    // MARK: taking

    /// Starts taking a drop, or aims a taking at another chunk (a seek).
    func take(_ id: String, from: UInt64 = 0) {
        guard let d = store.get(id), !d.have else { return }
        lock.withLock { wanted[id] = from }
        pumpAll()
    }

    func stopTaking(_ id: String) {
        lock.withLock { wanted[id] = nil; claims[id] = nil }
    }

    /// A drop being taken has a session to come from right now.
    func isComing(_ id: String) -> Bool { lock.withLock { claims[id] != nil } }

    /// A drop being taken comes over tailcat, not the local network: slower.
    func isFar(_ id: String) -> Bool { lock.withLock { claims[id].flatMap { peers[$0] }.map { !$0.local } ?? false } }

    fileprivate func wantedNow() -> [(id: String, from: UInt64)] {
        lock.withLock { wanted.map { ($0.key, $0.value) } }
    }

    /// One session at a time gives a drop: true when it is `peer`. A session
    /// over the local network takes a drop over from one that is not.
    fileprivate func claim(_ id: String, _ peer: DropPeer) -> Bool {
        lock.withLock {
            let me = ObjectIdentifier(peer)
            if let c = claims[id], c == me || !peer.local || (peers[c]?.local ?? false) { return c == me }
            claims[id] = me
            return true
        }
    }

    fileprivate func release(_ id: String, _ peer: DropPeer) {
        lock.withLock { if claims[id] == ObjectIdentifier(peer) { claims[id] = nil } }
    }

    fileprivate func pumpAll() { for p in open { p.pump() } }

    /// Every chunk of a drop is here: the others delete it.
    fileprivate func completed(_ id: String) {
        lock.withLock { wanted[id] = nil; claims[id] = nil }
        let with = store.get(id)?.with ?? ""
        store.finished([id])
        for p in open where p.circle == with { p.say(["t": "drop_done", "id": id]) }
        changed()
    }

    /// Chunk `index` of a drop's file, decrypted; taken from another
    /// device first when it is not here. Throws when no device that has it
    /// answers within `wait` seconds.
    func read(_ ticket: DropTicket, index: UInt64, wait: TimeInterval = 30) async throws -> Data {
        let id = ticket.file.blob
        if let p = try store.plain(ticket, index: index) { return p }
        take(id, from: index)
        let until = Date().addingTimeInterval(wait)
        while Date() < until {
            try await Task.sleep(nanoseconds: 30_000_000)
            if let p = try store.plain(ticket, index: index) { return p }
            if store.get(id) == nil { break }
        }
        throw FileError.notHere
    }
}

final class DropPeer: @unchecked Sendable {
    private enum Job {
        case list(String)
        case chunks(String, UInt64, Int)
    }

    private weak var hub: DropHub?
    private let store: DropStore
    private let main: SharedContainer
    let channel: SecureChannel
    let ownKey: Data
    /// Whom the session is with: only the drops between this device and them pass on it.
    let circle: String
    /// The session goes over the local network, not tailcat.
    fileprivate var local: Bool { !channel.conn.stream.viaTailcat }
    private let lock = NSLock()
    private var ended = false
    /// The drops the other side holds whole that this device keeps.
    private var theirs: Set<String> = []
    private var listAsked: Set<String> = []
    /// Chunks asked for on this session and not yet answered.
    private var asked: [String: Set<UInt64>] = [:]
    private var jobs: [Job] = []
    private var sending = false
    /// What the last `drops` sent said, so the same is not sent twice.
    private var told: String?
    /// When a list or a chunk last passed on this session, either way.
    private var movedAt = Date()

    /// Seconds since a list or a chunk last passed (since the session began, before the first):
    /// a session kept open only for drops ends once this is long.
    var idle: TimeInterval { lock.withLock { Date().timeIntervalSince(movedAt) } }

    fileprivate init(hub: DropHub, channel: SecureChannel, ownKey: Data, circle: String) {
        self.circle = circle
        self.hub = hub
        self.store = hub.store
        self.main = hub.main
        self.channel = channel
        self.ownKey = ownKey
    }

    /// The session's first exchange is over: say what is held here.
    func opened() { tell() }

    /// The session ended.
    func closed() {
        lock.withLock { ended = true; jobs = []; asked = [:] }
        hub?.unregister(self)
    }

    fileprivate func say(_ m: JSON) {
        guard !lock.withLock({ ended }) else { return }
        try? channel.send(m)
    }

    fileprivate func tell() {
        let m = store.told(ownKey: ownKey, with: circle)
        let ids = ((m["have"] as? [JSON]) ?? []).compactMap { $0["id"] as? String }
        let now = ids.joined(separator: ",") + "|" + ((m["gone"] as? [String]) ?? []).joined(separator: ",")
        let fresh: Bool = lock.withLock {
            if ended || told == now { return false }
            told = now
            return true
        }
        if fresh { try? channel.send(m) }
    }

    /// A drop message: handled here (true), else false.
    func handle(_ m: JSON) -> Bool {
        if ["chunk", "chunk_want", "chunk_list", "chunk_list_want"].contains(m.t) { lock.withLock { movedAt = Date() } }
        switch m.t {
        case "drops":
            // A device of this vault says its key; a member's and an owner's come another way.
            if circle.isEmpty, hub?.withOwner == false, let key = (m["key"] as? String).flatMap({ Data(base64Encoded: $0) }) {
                main.rememberPeerKeys([key], own: ownKey)
            }
            let r = store.take(m, ownKey: ownKey, with: circle)
            lock.withLock { theirs = r.theirs }
            if r.changed { hub?.changed() }
            pump()
        case "drop_done":
            if let id = m["id"] as? String, store.finished([id], with: circle) { hub?.changed() }
        case "chunk_list_want":
            if let id = m["id"] as? String { serve(.list(id)) }
        case "chunk_want":
            if let id = m["id"] as? String, let from = (m["from"] as? NSNumber)?.uint64Value,
               let count = (m["count"] as? NSNumber)?.intValue, (1...DropStore.wantCount).contains(count) {
                serve(.chunks(id, from, count))
            }
        case "chunk_list":
            guard let id = m["id"] as? String, lock.withLock({ listAsked.contains(id) }), let list = try? m.bytes("list") else { break }
            if store.keep(list: list, of: id) { pump() } else { lost(id) }
        case "chunk":
            guard let id = m["id"] as? String, let index = (m["index"] as? NSNumber)?.uint64Value,
                  lock.withLock({ asked[id]?.remove(index) != nil }), let data = try? m.bytes("data") else { break }
            switch store.keep(chunk: data, index: index, of: id) {
            case .complete: hub?.completed(id)
            case .kept: pump()
            case .refused: Log.net("drops: chunk \(index) of \(id.prefix(8)) refused")
            }
        case "blob_none":
            // Only for a drop asked for on this session; a blob's is the link's.
            guard let id = m["id"] as? String, lock.withLock({ listAsked.contains(id) || asked[id] != nil }) else { return false }
            lost(id)
        default:
            return false
        }
        return true
    }

    /// The other side no longer gives this drop: another session may.
    private func lost(_ id: String) {
        lock.withLock { listAsked.remove(id); asked[id] = nil; theirs.remove(id) }
        hub?.release(id, self)
        hub?.pumpAll()
    }

    /// Asks for what the drops being taken still lack, a few chunks ahead.
    fileprivate func pump() {
        guard let hub, !lock.withLock({ ended }) else { return }
        for (id, from) in hub.wantedNow() {
            guard lock.withLock({ theirs.contains(id) }), let d = store.get(id), !d.have, hub.claim(id, self) else { continue }
            if store.list(id) == nil {
                if lock.withLock({ listAsked.insert(id).inserted }) { say(["t": "chunk_list_want", "id": id]) }
                continue
            }
            let lacking = store.lacking(id, from: from)
            let ask: (from: UInt64, count: Int)? = lock.withLock {
                let out = asked[id] ?? []
                guard out.count <= DropStore.wantCount else { return nil }
                let free = lacking.filter { !out.contains($0) }
                guard let first = free.first else { return nil }
                var n = 1
                while n < DropStore.wantCount, n < free.count, free[n] == first + UInt64(n) { n += 1 }
                asked[id] = out.union(first..<first + UInt64(n))
                return (first, n)
            }
            if let ask { say(["t": "chunk_want", "id": id, "from": ask.from, "count": ask.count]) }
        }
    }

    // MARK: answering

    /// A drop this device has whole, and that is between it and the other side.
    private func gives(_ id: String) -> Bool {
        guard let d = store.get(id) else { return false }
        return d.have && d.with == circle
    }

    private func serve(_ job: Job) {
        let start: Bool = lock.withLock {
            guard !ended else { return false }
            jobs.append(job)
            if sending { return false }
            sending = true
            return true
        }
        guard start else { return }
        Task.detached { [weak self] in await self?.sendLoop() }
    }

    /// One answer at a time, each chunk leaving before the next is read,
    /// so the session's reader and timers run meanwhile.
    private func sendLoop() async {
        while true {
            let next: Job? = lock.withLock {
                if ended || jobs.isEmpty { sending = false; return nil }
                return jobs.removeFirst()
            }
            guard let job = next else { return }
            do {
                switch job {
                case .list(let id):
                    if gives(id), let list = store.list(id) {
                        try await channel.sendFlushed(["t": "chunk_list", "id": id, "list": list])
                    } else {
                        try channel.send(["t": "blob_none", "id": id])
                    }
                case .chunks(let id, let from, let count):
                    for index in from..<from + UInt64(count) {
                        guard !lock.withLock({ ended }) else { return }
                        guard gives(id), let chunk = store.sealedChunk(id, index: index) else {
                            try channel.send(["t": "blob_none", "id": id])
                            break
                        }
                        try await channel.sendFlushed(["t": "chunk", "id": id, "index": index, "data": chunk])
                    }
                }
            } catch {
                lock.withLock { sending = false }
                return
            }
        }
    }
}
