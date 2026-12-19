// The link (docs/APP-PROTOCOL.md v3, "The link stays open"): after an
// unlock both devices keep the session open and keep their logs identical
// with `summary` / `delta` / `changed`, `ping` every 20 s of silence, lost
// after 50 s without anything received, and `bye` on lock.
//
// Files ("Blobs over the link"): after a reconcile this side asks for the
// blobs it is missing with `blob_want`, once per id and link. The other
// side answers each id with the blob in pieces (`blob`) or `blob_none`. A
// separate task sends the pieces, one at a time, so reading and answering
// never wait for a blob.
import Foundation

final class Link: @unchecked Sendable {
    struct Timing: Sendable {
        /// Send `ping` after this long without sending anything.
        var ping: TimeInterval = 20
        /// Treat the link as lost after this long without receiving anything.
        var lost: TimeInterval = 50
        /// How often the timers are checked.
        var tick: TimeInterval = 1
        /// A pause after each blob piece sent (tests only: makes a transfer
        /// last long enough to do something during it).
        var pieceGap: TimeInterval = 0
    }

    enum End: Equatable, Sendable {
        /// The other device locked (`bye`).
        case bye
        /// Connection dropped or 50 s of silence.
        case lost
        /// The other device sent `error`, or a message failed to verify.
        case failed(String)
        /// This device closed it (`close()`).
        case closed
    }

    let channel: SecureChannel
    let session: VaultSession
    let peerId: UInt8
    let peerName: String
    private let timing: Timing
    private let lock = NSLock()
    /// This link's `changed` hook on the session.
    private let hook = UUID()
    private var ended = false
    private var tasks: [Task<Void, Never>] = []
    private var onSynced: (@Sendable (Date) -> Void)?
    /// The first sync's progress (`Fetch`), nil once caught up.
    private var onFetch: (@Sendable (Fetch?) -> Void)?
    /// What the other side's summary listed (records and retirements) that
    /// this log lacked, and how many: what the progress counts down.
    private var expected: Set<String> = []
    private var expectedTotal = 0
    /// The progress last told, and the telling now going on: one at a time,
    /// in order, whether a delta of this link or another path moved the log.
    private var told: Fetch?
    private var telling: Task<Void, Never>?
    private var onEnd: (@Sendable (End) -> Void)?
    /// Blob ids asked for on this link (each at most once).
    private var asked: Set<String> = []
    /// Asked for and not yet answered in full.
    private var awaited: Set<String> = []
    /// The blob being received: its id, the next `seq`, the bytes so far.
    private var incoming: (id: String, next: Int, data: Data)?
    /// Ids the other side asked for, in the order to answer them.
    private var toSend: [String] = []
    private var sending = false
    /// When a delta, a blob piece or a `blob_want` last went or came.
    private var movedAt = Date.distantPast

    /// Nothing has gone or come for this long: the sync has gone quiet.
    static let quiet: TimeInterval = 5

    /// Data is going over the link in either direction: a first sync still
    /// counting, a blob part way in or out, more blobs to answer, or a
    /// delta or piece within the last `quiet` seconds. An open link that
    /// only pings is not. The phone keeps its screen on meanwhile.
    var isMoving: Bool {
        lock.withLock {
            !ended && (expectedTotal > 0 || sending || incoming != nil || Date().timeIntervalSince(movedAt) < Self.quiet)
        }
    }

    private func moved() { lock.withLock { movedAt = Date() } }

    /// Set before `start()`. Stops this side's pings (tests only).
    var pausePings = false
    /// Set before `start()`: fields added to the first `summary`.
    var firstExtra: JSON = [:]

    init(channel: SecureChannel, session: VaultSession, peerId: UInt8, peerName: String, timing: Timing = Timing()) {
        self.channel = channel
        self.session = session
        self.peerId = peerId
        self.peerName = peerName
        self.timing = timing
    }

    /// Getting a vault from the other side: `have` of `total` changes to
    /// its log (records, and the retirements that come before them).
    struct Fetch: Equatable, Sendable {
        var have: Int
        var total: Int
    }

    /// Fewer records than this to come: no progress is shown (an ordinary
    /// sync is over before it would be read).
    static let fetchShown = 50

    var isOpen: Bool { lock.lock(); defer { lock.unlock() }; return !ended }

    /// This link in the code-piece relay while it runs (`CodePieces`).
    private var codeToken: UUID?

    /// The blob being received, if one is part way (tests).
    var receivingBlob: String? { lock.withLock { incoming?.id } }

    /// Starts the initial sync, the reader and the timers. `synced` is called
    /// after every applied delta; `end` exactly once.
    func start(synced: @escaping @Sendable (Date) -> Void, fetch: @escaping @Sendable (Fetch?) -> Void = { _ in },
               end: @escaping @Sendable (End) -> Void) {
        lock.lock()
        onSynced = synced
        onFetch = fetch
        onEnd = end
        let open = !ended
        lock.unlock()
        if open {
            Connections.shared.learn(channel.session.peerIdentity(), name: peerName)
            Connections.shared.set(self, name: peerName, way: channel.conn.stream.routeName)
        }
        let reader = Task.detached { [weak self] in
            guard let self else { return }
            await self.readLoop()
        }
        let timers = Task.detached { [weak self] in
            guard let self else { return }
            await self.timerLoop()
        }
        let channel = self.channel
        let codes = CodePieces.shared.register(send: { m in try? channel.send(m) }, isOpen: { [weak self] in self?.isOpen == true })
        lock.lock(); tasks = [reader, timers]; codeToken = codes; lock.unlock()
        Task.detached { [weak self] in
            guard let self else { return }
            await self.session.setOnLogChanged(self.hook) { [weak self] in
                self?.changed()
                // Records that came another way (a locked device's `records`, another link) count too.
                self?.tellProgress()
                Task.detached { [weak self] in await self?.wantMissing() }
            }
            // Step 6: each side sends its summary straight away.
            do {
                var first: JSON = ["t": "summary", "summary": try await self.session.summary()]
                first.merge(self.firstExtra) { a, _ in a }
                try self.channel.send(first)
                // Then the code pieces this device has not had acknowledged.
                CodePieces.shared.opened(codes)
            } catch {
                self.finish(.lost)
            }
        }
    }

    /// This device's log changed: tell the other side.
    func changed() {
        guard isOpen else { return }
        Task.detached { [weak self] in
            guard let self, self.isOpen else { return }
            do {
                // What the other side lacks goes to it as a delta at once.
                // Only before its first summary has come is it asked to
                // send one (`changed`), as a device from before this does.
                if let parts = try await self.session.push(to: self.hook) {
                    for d in parts { self.moved(); try self.channel.send(["t": "delta", "delta": d]) }
                } else {
                    try self.channel.send(["t": "changed"])
                }
            } catch {
                self.finish(.lost)
            }
        }
    }

    /// Lock on this device: `bye`, then close.
    func close() {
        guard isOpen else { return }
        try? channel.send(["t": "bye"])
        finish(.closed)
    }

    private func readLoop() async {
        while isOpen {
            let m: JSON
            do {
                m = try await channel.next { _ in true }
            } catch {
                switch error {
                case ProtocolError.remote(let why): finish(.failed(why))
                default: finish(.lost)
                }
                return
            }
            if ["delta", "blob", "blob_want", "blob_none"].contains(m.t) { moved() }
            do {
                switch m.t {
                case "summary":
                    let theirs = try m.bytes("summary")
                    await noteIncoming(theirs)
                    // A big vault's delta does not fit one frame: in parts, each a delta of its own.
                    for d in try await session.answer(summary: theirs, link: hook) {
                        moved(); try channel.send(["t": "delta", "delta": d])
                    }
                case "delta":
                    try await session.receive(delta: try m.bytes("delta"), from: hook)
                    let cb = lock.withLock { onSynced }
                    cb?(Date())
                    await tellProgress().value
                    await wantMissing()
                case "blob_want":
                    wanted(m)
                case "blob":
                    await received(m)
                case "blob_none":
                    if let id = m["id"] as? String {
                        lock.withLock {
                            awaited.remove(id)
                            if incoming?.id == id { incoming = nil }
                        }
                    }
                case "changed":
                    try channel.send(["t": "summary", "summary": try await session.summary()])
                case "code_piece", "code_piece_ack", "code_ask_done", "code_ask_fwd", "scan_ask", "scan_ask_end",
                     "ssh_ask", "ssh_signed", "ssh_declined", "ssh_done":
                    // Another device's piece of a code, after its Get (SPEC.md 6.23),
                    // or for a member's ask; a member's ask answered on another device.
                    CodePieces.shared.handle(m) { try? channel.send($0) }
                case "bye":
                    finish(.bye)
                    return
                default:
                    break // `ping` and unknown types: nothing to do
                }
            } catch {
                Log.net("link: \(m.t) failed: \(error)")
                channel.fail("could not process \(m.t)")
                finish(.failed(error.reason))
                return
            }
        }
    }

    // MARK: first sync's progress

    /// The other side's summary: when it holds many records this log lacks
    /// (a new device, a long time away), the progress starts at 0. What it
    /// counts is every change to come, retirements too: they come first,
    /// each with its signed batch, so a vault long in use sends many parts
    /// of them before its first record.
    private func noteIncoming(_ summary: Data) async {
        let records = VaultSession.recordIds(summary)
        guard let lacking = try? await session.lacking(records), lacking >= Self.fetchShown else { return }
        let ids = records.union(Self.retiredIds(summary))
        guard let total = try? await session.lacking(ids) else { return }
        let first = Fetch(have: 0, total: total)
        let cb: (@Sendable (Fetch?) -> Void)? = lock.withLock {
            expected = ids
            expectedTotal = total
            told = first
            return onFetch
        }
        cb?(first)
    }

    /// The ids a `summary` lists as retired (its `retired`).
    static func retiredIds(_ summary: Data) -> Set<String> {
        Set(((try? Wire.parse(summary))?["retired"] as? [Any] ?? []).compactMap { $0 as? String })
    }

    /// `fetchProgress()` after the one before it, so none is told out of order.
    @discardableResult private func tellProgress() -> Task<Void, Never> {
        lock.withLock {
            let before = telling
            let t = Task.detached { [weak self] in
                await before?.value
                await self?.fetchProgress()
            }
            telling = t
            return t
        }
    }

    /// The log changed: how many of the expected changes are here now; nil
    /// (and nothing more to count) once all are.
    private func fetchProgress() async {
        let (ids, total) = lock.withLock { (expected, expectedTotal) }
        guard total > 0, let lacking = try? await session.lacking(ids) else { return }
        let now: Fetch? = lacking == 0 ? nil : Fetch(have: max(0, total - lacking), total: total)
        let cb: (@Sendable (Fetch?) -> Void)? = lock.withLock {
            guard expectedTotal == total, told != now else { return nil }
            if lacking == 0 { expected = []; expectedTotal = 0 }
            told = now
            return onFetch
        }
        cb?(now)
    }

    // MARK: blobs

    /// Asks for the blobs this device is missing and has not asked this
    /// link for yet.
    private func wantMissing() async {
        guard isOpen else { return }
        let missing = await session.missing
        let ids: [String] = lock.withLock {
            let new = missing.subtracting(asked).sorted()
            asked.formUnion(new)
            awaited.formUnion(new)
            return new
        }
        var rest = ids[...]
        while !rest.isEmpty {
            let batch = Array(rest.prefix(VaultFiles.wantLimit))
            rest = rest.dropFirst(batch.count)
            moved()
            do { try channel.send(["t": "blob_want", "ids": batch]) } catch { finish(.lost); return }
        }
    }

    /// `blob_want`: queue the ids; one task answers them in order.
    private func wanted(_ m: JSON) {
        guard let ids = m["ids"] as? [Any] else { return }
        let start: Bool = lock.withLock {
            // Each id is answered, in the order asked; one that is not a
            // string gets `blob_none` with an empty id.
            toSend.append(contentsOf: ids.map { $0 as? String ?? "" })
            if sending || ended { return false }
            sending = true
            return true
        }
        guard start else { return }
        let sender = Task.detached { [weak self] in
            guard let self else { return }
            await self.sendLoop()
        }
        lock.withLock { tasks.append(sender) }
    }

    private func sendLoop() async {
        while true {
            let next: String? = lock.withLock {
                if ended || toSend.isEmpty { sending = false; return nil }
                return toSend.removeFirst()
            }
            guard let id = next else { return }
            do {
                guard isFileBlobId(id: id), let blob = session.blob(id), !blob.isEmpty else {
                    try channel.send(["t": "blob_none", "id": id])
                    continue
                }
                var offset = 0, seq = 0
                while offset < blob.count {
                    guard isOpen, !Task.isCancelled else { return }
                    let end = min(offset + VaultFiles.pieceSize, blob.count)
                    // One piece at a time: this returns when the piece has
                    // left, and the reader and the timers run meanwhile.
                    moved()
                    try await channel.sendFlushed(["t": "blob", "id": id, "seq": seq, "last": end == blob.count,
                                                   "data": blob.subdata(in: offset..<end)])
                    offset = end
                    seq += 1
                    if timing.pieceGap > 0 { try await Task.sleep(nanoseconds: UInt64(timing.pieceGap * 1_000_000_000)) }
                }
            } catch {
                lock.withLock { sending = false }
                if isOpen { finish(.lost) }
                return
            }
        }
    }

    /// One piece of a blob. Kept only for an id asked for on this link,
    /// with `seq` 0, 1, 2, ... without a gap, at most `maxBlobSize()` in
    /// all and matching its id. Anything else is dropped (and the rest of
    /// that blob's pieces with it); the link stays up.
    private func received(_ m: JSON) async {
        guard let id = m["id"] as? String else { return }
        let done: Data? = lock.withLock {
            // Not asked for on this link, or already answered or dropped.
            guard awaited.contains(id) else { return nil }
            if let cur = incoming, cur.id != id {
                // Pieces of two blobs mixed: the one cut short goes.
                incoming = nil
                awaited.remove(cur.id)
            }
            guard let seq = try? m.int("seq"), let last = m["last"] as? Bool, let piece = try? m.bytes("data") else {
                incoming = nil
                awaited.remove(id)
                return nil
            }
            var cur = incoming ?? (id, 0, Data())
            guard cur.next == seq, UInt64(cur.data.count) + UInt64(piece.count) <= maxBlobSize() else {
                // A gap, a repeat or too much: the whole blob goes.
                incoming = nil
                awaited.remove(id)
                return nil
            }
            incoming = nil // drop our reference before growing the copy
            cur.data.append(piece)
            cur.next += 1
            if !last { incoming = cur; return nil }
            awaited.remove(id)
            return cur.data
        }
        guard let blob = done else { return }
        guard fileBlobId(blob: blob) == id else {
            Log.net("link: blob \(id.prefix(8)) does not match its id")
            return
        }
        do { try await session.store(blob: blob, id: id) } catch { Log.net("link: could not store a blob: \(error)") }
    }

    /// What this side last told the other of `ByteStream.direct`. Only the timer loop touches it.
    private var toldDirect: Bool?

    private func timerLoop() async {
        while isOpen {
            try? await Task.sleep(nanoseconds: UInt64(timing.tick * 1_000_000_000))
            guard isOpen else { return }
            let now = Date()
            if now.timeIntervalSince(channel.lastReceived) >= timing.lost {
                Log.net("link: nothing received for \(Int(timing.lost)) s")
                finish(.lost)
                return
            }
            // The side that knows how the link goes says so at once when it changes: a `ping` carries it.
            let stream = channel.conn.stream
            // And the Inbox's row follows (nothing is told unless it changed).
            Connections.shared.set(self, name: peerName, way: stream.routeName)
            if !isOpen { Connections.shared.remove(self); return }
            let turned = !pausePings && stream.tellsRoute && stream.direct != nil && stream.direct != toldDirect
            if turned { toldDirect = stream.direct }
            if !pausePings, turned || now.timeIntervalSince(channel.lastSent) >= timing.ping {
                do { try channel.send(["t": "ping"]) } catch { finish(.lost); return }
            }
        }
    }

    private func finish(_ why: End) {
        lock.lock()
        guard !ended else { lock.unlock(); return }
        ended = true
        Connections.shared.remove(self)
        let cb = onEnd
        let all = tasks
        if let codeToken { CodePieces.shared.unregister(codeToken) }
        codeToken = nil
        onEnd = nil
        onSynced = nil
        onFetch = nil
        expected = []
        expectedTotal = 0
        told = nil
        telling = nil
        // A partly received blob is thrown away; it is asked for again on
        // the next link.
        incoming = nil
        awaited = []
        toSend = []
        lock.unlock()
        Task.detached { [session, hook] in await session.setOnLogChanged(hook, nil) }
        if why == .closed || why == .bye {
            channel.closeSoon() // let `bye` drain
        } else {
            channel.close()
        }
        all.forEach { $0.cancel() }
        cb?(why)
    }
}
