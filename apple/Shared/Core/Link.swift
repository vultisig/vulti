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
        /// While an ask of its own waits, a member checks that an owner
        /// device it has a session with is still there after this long with
        /// nothing from it, not at `lost`: the app may have been closed
        /// without a word.
        var askCheck: TimeInterval = 10
        /// A session that has not answered that check for this long is
        /// given up, and the device dialed again.
        var askAnswer: TimeInterval = 6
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

    // MARK: sketches (docs/APP-PROTOCOL.md "Sketches"), under `lock`

    /// Deltas taken into the log and not yet reconciled.
    private var unsettled = false
    /// This side's fingerprint as last told (in a sketch or an `fp`).
    private var toldFp: Data?
    /// The other side's, as it last told it.
    private var theirFp: Data?
    /// The two fingerprints a fresh sketch was last sent for: one sketch for
    /// each pair, so two devices never ping-pong.
    private var resketchedFor: Data?
    /// An answer to this side's sketch said how many changes it brings:
    /// counted as its parts come.
    private var countTotal = 0
    private var countHave = 0

    /// What this side holds, as the other side reads it: a sketch, or a
    /// summary to a device from before.
    private func holdings() async throws -> JSON {
        guard channel.sketches else { return ["t": "summary", "summary": try await session.summary()] }
        let s = await session.sketch()
        let fp = try? sketchFingerprint(sketch: s)
        lock.withLock { toldFp = fp }
        return ["t": "sketch", "sketch": s]
    }

    /// The parts taken so far are in the log: reconcile and save once for the lot.
    private func settle() async throws {
        guard lock.withLock({ () -> Bool in let u = unsettled; unsettled = false; return u }) else { return }
        try await session.settle(from: hook)
        let cb = lock.withLock { onSynced }
        cb?(Date())
        await tellProgress().value
        await wantMissing()
    }

    /// Quiet, and all taken in: tell the other side this side's fingerprint
    /// when it changed; when the two still differ, a sketch under a new
    /// salt finds what the last one hid (once for each pair of fingerprints).
    private func checkFingerprints() async {
        guard channel.sketches, lock.withLock({ !unsettled }), channel.waiting == 0 else { return }
        let mine = await session.fingerprint()
        let tell = lock.withLock { () -> Bool in
            if toldFp == mine { return false }
            toldFp = mine
            return true
        }
        if tell { try? channel.send(["t": "fp", "fp": mine]) }
        let resketch = lock.withLock { () -> Bool in
            guard let theirs = theirFp, theirs != mine, Date().timeIntervalSince(movedAt) >= 1 else { return false }
            let pair = mine + theirs
            if resketchedFor == pair { return false }
            resketchedFor = pair
            return true
        }
        guard resketch, let m = try? await holdings() else { return }
        Log.net("link: fingerprints differ when quiet: a fresh sketch")
        try? channel.send(m)
    }

    /// A part of an answer to this side's sketch came: the progress, when
    /// the answer said how much is coming.
    private func countPart(_ m: JSON, _ delta: Data) {
        // The answer's first part says how many are coming: none yet, then this part's.
        let start: (Fetch, (@Sendable (Fetch?) -> Void)?)? = lock.withLock {
            guard let n = (m["n"] as? NSNumber)?.intValue, n >= Self.fetchShown else { return nil }
            countTotal = n; countHave = 0
            let f = Fetch(have: 0, total: n)
            told = f
            return (f, onFetch)
        }
        if let start { start.1?(start.0) }
        let (f, cb): (Fetch?, (@Sendable (Fetch?) -> Void)?) = lock.withLock {
            guard countTotal > 0 else { return (nil, nil) }
            countHave += Int(deltaChanges(delta: delta))
            let f: Fetch? = countHave >= countTotal ? nil : Fetch(have: countHave, total: countTotal)
            if f == nil { countTotal = 0; countHave = 0 }
            if f == told { return (nil, nil) }
            told = f
            return (f, onFetch)
        }
        cb?(f)
    }

    /// Set before `start()`. Stops this side's pings (tests only).
    var pausePings = false
    /// Set before `start()`: this device's side when the other adds a co-signer.
    var cosignHelp: CosignLinkHelp?
    /// Set before `start()`: what each side tells the other of the vault's co-signers.
    var cosignNews: CosignNews?
    /// The other device's news changed what this one keeps.
    var onCosigners: (@Sendable () -> Void)?
    /// The other device's answers when this one adds a co-signer.
    let cosignReplies = Mailbox()

    /// Set before `start()`: fields added to the first `summary`.
    var firstExtra: JSON = [:]
    /// Set before `start()`: the mark of the home's vault this link is of
    /// (the same for its decoy): what the code relay sends over it.
    var relayMark: String?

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
            Connections.shared.set(self, name: peerName, way: channel.conn.stream.routeName, mark: relayMark)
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
        let codes = CodePieces.shared.register(send: { m in try? channel.send(m) }, isOpen: { [weak self] in self?.isOpen == true },
                                               mark: relayMark)
        let over: Bool = lock.withLock {
            tasks = [reader, timers]
            if !ended { codeToken = codes }
            return ended
        }
        // It ended while starting: `finish` has been and gone.
        if over { CodePieces.shared.unregister(codes); [reader, timers].forEach { $0.cancel() } }
        Task.detached { [weak self] in
            guard let self else { return }
            await self.session.setOnLogChanged(self.hook) { [weak self] in
                self?.changed()
                // Records that came another way (a locked device's `records`, another link) count too.
                self?.tellProgress()
                Task.detached { [weak self] in await self?.wantMissing() }
            }
            // Step 6: each side sends what it holds straight away.
            do {
                var first = try await self.holdings()
                first.merge(self.firstExtra) { a, _ in a }
                try self.channel.send(first)
                self.tellCosigners()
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
                // Before it has said what it holds there is nothing to send:
                // it says so first thing on every link, and the answer has
                // this change too. (Asked for again with `changed`, it would
                // say it twice and get everything twice.)
                guard let parts = try await self.session.push(to: self.hook) else { return }
                for d in parts { self.moved(); try self.channel.send(["t": "delta", "delta": d]) }
            } catch {
                self.finish(.lost)
            }
        }
    }

    /// The co-signers this device keeps, removed ones too: at the start, and when they change.
    func tellCosigners() {
        guard isOpen, let m = cosignNews?.message() else { return }
        try? channel.send(m)
    }

    /// Lock on this device: `bye`, then close.
    func close() {
        guard isOpen else { return }
        try? channel.send(["t": "bye"])
        finish(.closed)
    }

    private func readLoop() async {
        while isOpen {
            // Nothing else waiting: the deltas taken so far are reconciled now.
            if lock.withLock({ unsettled }), channel.waiting == 0 {
                do { try await settle() } catch {
                    Log.net("link: settle failed: \(error)")
                    channel.fail("could not process delta")
                    finish(.failed(error.reason))
                    return
                }
            }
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
                case "sketch":
                    let theirs = try m.bytes("sketch")
                    let fp = try sketchFingerprint(sketch: theirs)
                    lock.withLock { theirFp = fp }
                    let parts = try await session.answer(sketch: theirs, link: hook)
                    let n = parts.reduce(0) { $0 + Int(deltaChanges(delta: $1)) }
                    for (i, d) in parts.enumerated() {
                        moved(); try channel.send(i == 0 ? ["t": "delta", "delta": d, "n": n] : ["t": "delta", "delta": d])
                    }
                    let mine = await session.fingerprint()
                    lock.withLock { toldFp = mine }
                    try channel.send(["t": "fp", "fp": mine])
                case "fp":
                    let fp = try m.bytes("fp")
                    lock.withLock { theirFp = fp }
                case "delta":
                    // Into the log at once (kept if the link drops); reconciled when the run of parts stops.
                    let d = try m.bytes("delta")
                    try await session.take(delta: d, from: hook)
                    countPart(m, d)
                    lock.withLock { unsettled = true }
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
                    try channel.send(try await holdings())
                case "code_piece", "code_piece_ack", "code_piece_code", "code_ask_done", "code_ask_fwd", "scan_ask", "scan_ask_end",
                     "ssh_ask", "ssh_signed", "ssh_declined", "ssh_done", "login_ask_done", "login_end":
                    // Another device's piece of a code, after its Get (SPEC.md 6.23),
                    // or for a member's ask; a member's ask answered on another device.
                    CodePieces.shared.handle(m, mark: relayMark, peer: channel.session.peerIdentity()) { try? self.channel.send($0) }
                case "cosigners":
                    if cosignNews?.hear(m) == true { onCosigners?() }
                case "cosign_ready", "cosign_part", "cosign_none":
                    cosignReplies.push(m)
                case _ where CosignLinkHelp.messages.contains(m.t):
                    if let a = cosignHelp?.answer(m) { try channel.send(a) }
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
            Connections.shared.set(self, name: peerName, way: stream.routeName, mark: relayMark)
            if !isOpen { Connections.shared.remove(self); return }
            let turned = !pausePings && stream.tellsRoute && stream.direct != nil && stream.direct != toldDirect
            if turned { toldDirect = stream.direct }
            if !pausePings, turned || now.timeIntervalSince(channel.lastSent) >= timing.ping {
                do { try channel.send(["t": "ping"]) } catch { finish(.lost); return }
            }
            await checkFingerprints()
        }
    }

    private func unsettledAtEnd() -> Bool {
        lock.withLock { let u = unsettled; unsettled = false; countTotal = 0; countHave = 0; return u }
    }

    private func finish(_ why: End) {
        lock.lock()
        guard !ended else { lock.unlock(); return }
        ended = true
        let cb = onEnd
        let all = tasks
        let codes = codeToken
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
        // Not under this link's lock: `CodePieces` asks a link whether it is
        // open under its own, so the two would wait on each other for ever,
        // and every later unlock with them.
        Connections.shared.remove(self)
        if let codes { CodePieces.shared.unregister(codes) }
        cosignReplies.fail(ProtocolError.closed)
        // What came before the link dropped is reconciled and saved: the
        // parts taken in, and those that came and were not taken in yet.
        let settle = unsettledAtEnd()
        let channel = self.channel
        Task.detached { [session, hook] in
            var took = false
            for m in channel.drain("delta") {
                guard let d = try? m.bytes("delta") else { continue }
                if (try? await session.take(delta: d, from: hook)) != nil { took = true }
            }
            if settle || took { try? await session.settle(from: hook) }
            await session.setOnLogChanged(hook, nil)
        }
        if why == .closed || why == .bye {
            channel.closeSoon(within: 1) // let `bye` drain
        } else {
            channel.close()
        }
        all.forEach { $0.cancel() }
        cb?(why)
    }
}
