import Foundation
import os
import Network

/// The bytes under a `FramedConnection`: a local TCP connection
/// (`NWStream`) or one over tailcat (`TailcatStream`). Everything above it
/// (frames, the session) is the same either way.
protocol ByteStream: AnyObject, Sendable {
    /// Waits until the connection is ready to use.
    func start(timeout: Double) async throws
    /// Queues `data`; writes go out in call order. `final`: the last
    /// bytes; the connection closes shortly after they have left.
    func write(_ data: Data, final: Bool, completion: @escaping @Sendable (Error?) -> Void)
    /// Exactly `count` bytes. One reader at a time.
    func read(_ count: Int) async throws -> Data
    /// Closes; pending reads fail.
    func cancel()
    /// The connection goes over tailcat (or iroh), not the local network.
    var viaTailcat: Bool { get }
    /// It goes over iroh (on trial: Iroh.swift).
    var viaIroh: Bool { get }
    /// Over tailcat or iroh: the bytes now go straight between the two
    /// devices (true) or through a relay (false). It changes while the
    /// connection lives. nil: not known on this side, which is a tailcat
    /// connection this device accepted until its dialer has said (`told`).
    var direct: Bool? { get }
    /// This side knows `direct` and the other cannot (tailcat's dialer):
    /// it says so in its `ping`s.
    var tellsRoute: Bool { get }
    /// The other side's word on `direct`, from its `ping`.
    func told(direct: Bool)
}

extension ByteStream {
    var viaIroh: Bool { false }
    var direct: Bool? { nil }
    var tellsRoute: Bool { false }
    func told(direct: Bool) {}
    /// Which transport carries it, as the log and the trial's counts say it.
    var wayName: String { viaIroh ? "iroh" : viaTailcat ? "tailcat" : "Wi-Fi" }
    /// How the connection goes, as the status line says it: "local" (the
    /// local network), "direct" (tailcat or iroh, device to device) or
    /// "relay" (through a relay; also while it is not yet known).
    var routeName: String { !viaTailcat ? shown("local") : direct == true ? shown("direct") : shown("relay") }
}

/// A local TCP connection (Network framework).
final class NWStream: ByteStream, @unchecked Sendable {
    let viaTailcat = false
    let connection: NWConnection
    private let queue = DispatchQueue(label: "vulti.conn")

    init(_ connection: NWConnection) { self.connection = connection }

    func start(timeout: Double) async throws {
        let ready = OneShot<Void>()
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready: ready.resolve(())
            case .failed(let e): ready.fail(e)
            case .waiting(let e): ready.fail(e)
            case .cancelled: ready.fail(ProtocolError.closed)
            default: break
            }
        }
        connection.start(queue: queue)
        try await withTimeout(timeout) { try await ready.wait() }
    }

    func write(_ data: Data, final: Bool, completion: @escaping @Sendable (Error?) -> Void) {
        if final {
            connection.send(content: data, contentContext: .finalMessage, isComplete: true,
                            completion: .contentProcessed { [connection, queue] e in
                completion(e)
                // Nobody else may hold this stream by now, and a connection
                // that is never cancelled keeps its socket for good.
                queue.asyncAfter(deadline: .now() + 0.5) { connection.cancel() }
            })
        } else {
            connection.send(content: data, completion: .contentProcessed { completion($0) })
        }
    }

    func read(_ count: Int) async throws -> Data {
        let done = OneShot<Data>()
        connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, isComplete, error in
            if let error { done.fail(error); return }
            if let data, data.count == count { done.resolve(data); return }
            if isComplete || data == nil { done.fail(ProtocolError.closed); return }
            done.fail(ProtocolError.malformed("short read"))
        }
        return try await done.wait()
    }

    func cancel() { connection.cancel() }
}

/// One connection carrying length-prefixed JSON frames, over a local TCP
/// connection or tailcat.
final class FramedConnection: @unchecked Sendable {
    let stream: ByteStream
    private let lock = NSLock()
    private var isClosed = false

    init(stream: ByteStream) { self.stream = stream }

    convenience init(_ connection: NWConnection) { self.init(stream: NWStream(connection)) }

    convenience init(endpoint: NWEndpoint) {
        self.init(NWConnection(to: endpoint, using: .tcp))
    }

    /// Starts the connection and waits until it is ready.
    func start(timeout: Double = 10) async throws {
        do {
            try await stream.start(timeout: timeout)
        } catch {
            close()
            throw error
        }
    }

    /// Queues a frame. Frames go out in the order of `send` calls.
    func send(_ object: JSON) throws {
        let frame = try Wire.frame(object)
        stream.write(frame, final: false) { [weak self] error in
            if let error { Log.net("send failed: \(error)"); self?.close() }
        }
    }

    /// Queues a frame like `send`; the result resolves once the frame has
    /// been handed to the network (so a long run of frames can be paced
    /// and does not pile up in memory).
    func sendTracked(_ object: JSON) throws -> OneShot<Void> {
        let frame = try Wire.frame(object)
        let done = OneShot<Void>()
        stream.write(frame, final: false) { [weak self] error in
            if let error { Log.net("send failed: \(error)"); self?.close(); done.fail(error) } else { done.resolve(()) }
        }
        return done
    }

    /// Writes a frame (raw when `sealed` is given, else `object`), and calls
    /// `then` once it has been handed to the network or has failed.
    func write(sealed: Data? = nil, object: JSON? = nil, then: @escaping @Sendable (Error?) -> Void) throws {
        let frame = try sealed.map(Wire.rawFrame) ?? Wire.frame(object ?? [:])
        stream.write(frame, final: false) { [weak self] error in
            if let error { Log.net("send failed: \(error)"); self?.close() }
            then(error)
        }
    }

    /// Queues a raw sealed frame (`Wire.rawFrame`), in order with `send`.
    /// `tracked`: resolves once it has been handed to the network.
    @discardableResult
    func sendRaw(_ sealed: Data, tracked: Bool = false) throws -> OneShot<Void>? {
        let frame = try Wire.rawFrame(sealed)
        let done: OneShot<Void>? = tracked ? OneShot<Void>() : nil
        stream.write(frame, final: false) { [weak self] error in
            if let error { Log.net("send failed: \(error)"); self?.close(); done?.fail(error) } else { done?.resolve(()) }
        }
        return done
    }

    /// Sends, then closes once the bytes have been handed to the network.
    func sendAndClose(_ object: JSON) {
        guard let frame = try? Wire.frame(object) else { close(); return }
        stream.write(frame, final: true) { _ in }
    }

    /// Reads one frame. Only one reader at a time. A raw sealed frame comes
    /// back as `{"t":"s","c":<its ciphertext, as Data>}`.
    func receive() async throws -> JSON {
        let header = try await stream.read(4)
        let (n, raw) = try Wire.bodyLength(header)
        let body = n == 0 ? Data() : try await stream.read(n)
        if raw { return ["t": "s", "c": body] }
        return try Wire.parse(body)
    }

    func close() {
        lock.lock()
        let was = isClosed
        isClosed = true
        lock.unlock()
        if !was { stream.cancel() }
    }
}

/// A connection after the plain `hello` / `finish` exchange: every frame is
/// `{"t":"s","c":"<b64 seal(inner JSON)>"}`, or, to a peer that said it reads
/// them (`raw`), a raw sealed frame: the ciphertext with no base64 or JSON
/// around it, and a message's bytes beside its JSON, not in it
/// (docs/APP-PROTOCOL.md "Raw sealed frames"). Both are read whatever is
/// sent. A reader task decrypts frames in order into `mailbox`.
final class SecureChannel: @unchecked Sendable {
    let conn: FramedConnection
    let session: SecureSession
    let mailbox = Mailbox()
    /// Bonjour name (or address) of the other end, for display.
    let peerName: String
    /// The other side reads raw sealed frames: they are what is sent.
    let raw: Bool
    /// And packed summaries and deltas, which go only in raw frames.
    let packs: Bool
    /// And sketches in place of summaries (docs/APP-PROTOCOL.md "Sketches").
    let sketches: Bool
    private let sendLock = NSLock()
    /// What waits to be sent, under `sendLock`: one frame is with the
    /// network at a time, and the next is the oldest in `urgent`, else the
    /// oldest in `normal` (docs/APP-PROTOCOL.md "Two queues"). A message is
    /// sealed as it leaves its queue, so seal order is still send order.
    private struct Out {
        let inner: JSON
        let done: OneShot<Void>?
    }
    private var urgent: [Out] = []
    private var normal: [Out] = []
    private var writing = false
    private var stopped = false
    /// Called once nothing is left to send (`closeSoon`).
    private var drained: [@Sendable () -> Void] = []
    private let pump = DispatchQueue(label: "vulti.channel.send")
    private var reader: Task<Void, Never>?
    private let clock = ActivityClock()

    /// When a frame was last received / sent (for the link's ping and
    /// lost-link timers).
    var lastReceived: Date { clock.received }
    var lastSent: Date { clock.sent }

    init(conn: FramedConnection, session: SecureSession, peerName: String, raw: Bool = false, packs: Bool = false, sketches: Bool = false) {
        self.conn = conn
        self.session = session
        self.peerName = peerName
        self.raw = raw
        self.packs = raw && packs
        self.sketches = sketches
        reader = Task.detached { [mailbox, session, conn, clock] in
            while true {
                do {
                    let outer = try await conn.receive()
                    clock.markReceived()
                    switch outer.t {
                    case "s":
                        // Raw (the ciphertext came as it is) or the JSON form.
                        let wasRaw = outer["c"] is Data
                        let plain = try session.open(ciphertext: try outer.bytes("c"))
                        let inner = wasRaw ? try Wire.unpacked(try Wire.parseRawPlain(plain)) : try Wire.parse(plain)
                        Log.net("<- \(inner.t), \(plain.count) bytes")
                        if inner.t == "ping", let d = inner["direct"] as? Bool { conn.stream.told(direct: d) }
                        mailbox.push(inner)
                    case "error":
                        // Accept a plain error too: a host answers an unknown session in the clear.
                        mailbox.push(outer)
                    default:
                        break // unknown outer frames are ignored
                    }
                } catch {
                    Log.net("reader stopped: \(error)")
                    mailbox.fail(error)
                    conn.close()
                    return
                }
            }
        }
    }

    /// Queues one inner message: with nothing ahead of it, it is sealed and
    /// handed to the network at once (and an error is thrown here); behind
    /// a frame still going out it waits in its queue, a priority message
    /// (`Wire.isPriority`) ahead of every sync message.
    func send(_ inner: JSON) throws {
        var inner = inner
        // A `ping` from the side that knows says how the connection goes.
        if inner.t == "ping", conn.stream.tellsRoute, let d = conn.stream.direct { inner["direct"] = d }
        try queue(Out(inner: inner, done: nil))
    }

    private func queue(_ out: Out) throws {
        sendLock.lock()
        defer { sendLock.unlock() }
        guard !stopped else { throw ProtocolError.closed }
        if writing {
            if Wire.isPriority(out.inner) { urgent.append(out) } else { normal.append(out) }
            return
        }
        try write(out)
    }

    /// Seals `out` and hands it to the network, raw or in the JSON form. Under `sendLock`, with nothing being written.
    private func write(_ out: Out) throws {
        let then: @Sendable (Error?) -> Void = { [weak self] error in
            guard let self else { return }
            // Never on the thread that is still inside `write`.
            self.pump.async { self.wrote(out, error) }
        }
        let bytes: Int
        if raw {
            let plain = try Wire.rawPlain(packs ? Wire.packed(out.inner) : out.inner)
            bytes = plain.count
            try conn.write(sealed: try session.seal(plaintext: plain), then: then)
        } else {
            let plain = try Wire.json(Wire.plainJSON(out.inner))
            bytes = plain.count
            try conn.write(object: ["t": "s", "c": Wire.b64(try session.seal(plaintext: plain))], then: then)
        }
        writing = true
        clock.markSent()
        Log.net("-> \(out.inner.t), \(bytes) bytes")
    }

    /// A frame is with the network (or failed): the next one goes, priority first.
    private func wrote(_ out: Out, _ error: Error?) {
        if let error { out.done?.fail(error) } else { out.done?.resolve(()) }
        var failed: [Out] = []
        sendLock.lock()
        writing = false
        if error != nil { stopped = true }
        while !stopped, !writing, let next = urgent.isEmpty ? normal.first : urgent.first {
            if urgent.isEmpty { normal.removeFirst() } else { urgent.removeFirst() }
            do {
                try write(next)
            } catch {
                Log.net("send failed: \(error)")
                stopped = true
                failed.append(next)
            }
        }
        if stopped {
            failed += urgent + normal
            urgent = []
            normal = []
        }
        let done = writing ? [] : drained
        if !writing { drained = [] }
        sendLock.unlock()
        done.forEach { $0() }
        if !failed.isEmpty {
            for f in failed { f.done?.fail(error ?? ProtocolError.closed) }
            conn.close()
        }
    }

    /// Like `send`, but returns only once the frame has left for the
    /// network. Other sends may go out meanwhile.
    func sendFlushed(_ inner: JSON) async throws {
        let done = OneShot<Void>()
        try queue(Out(inner: inner, done: done))
        try await done.wait()
    }

    func next(_ type: String) async throws -> JSON { try await mailbox.next(type) }
    func next(_ match: @escaping (JSON) -> Bool) async throws -> JSON { try await mailbox.next(match) }
    /// As `Mailbox.next(_:within:)`: bounded, and not ended by Cancel.
    func next(_ type: String, within seconds: Double) async throws -> JSON { try await mailbox.next(type, within: seconds) }
    /// Every `type` message already received, in order, without waiting.
    func drain(_ type: String) -> [JSON] { mailbox.takeAll { $0.t == type } }
    /// Messages received and not yet taken.
    var waiting: Int { mailbox.queued }

    /// Sends a sealed `error` (best effort) and closes.
    func fail(_ reason: String) {
        sendLock.lock()
        // Nothing queued goes after it.
        stopped = true
        let dropped = urgent + normal
        urgent = []
        normal = []
        for d in dropped { d.done?.fail(ProtocolError.closed) }
        if let plain = try? Wire.json(["t": "error", "reason": reason]),
           let c = try? session.seal(plaintext: plain) {
            conn.sendAndClose(["t": "s", "c": Wire.b64(c)])
        } else {
            conn.close()
        }
        sendLock.unlock()
        // Leave the reader running: cancelling it would close the connection
        // before the error frame is flushed. sendAndClose ends it.
        mailbox.fail(ProtocolError.cancelled)
    }

    func close() {
        reader?.cancel()
        conn.close()
        mailbox.fail(ProtocolError.closed)
    }

    /// Closes once every message already queued has left, and a moment
    /// after, for the network to carry the last one; at the latest after
    /// `seconds`, if the network takes nothing. Until then the channel keeps
    /// itself: the flow that sent the last message usually returns here,
    /// and the queue goes with the channel.
    func closeSoon(within seconds: Double = 15) {
        let conn = self.conn
        let close: @Sendable () -> Void = {
            DispatchQueue.global().asyncAfter(deadline: .now() + 1) { conn.close() }
        }
        sendLock.lock()
        let waits = writing
        if waits { drained.append { [self] in _ = self; close() } }
        sendLock.unlock()
        guard waits else { close(); return }
        DispatchQueue.global().asyncAfter(deadline: .now() + seconds) { [weak self] in
            conn.close()
            guard let self else { return }
            // In case the closed network never answers for its last frame.
            self.sendLock.lock()
            self.drained = []
            self.sendLock.unlock()
        }
    }
}

private final class ActivityClock: @unchecked Sendable {
    private let lock = NSLock()
    private var _received = Date()
    private var _sent = Date()
    var received: Date { lock.lock(); defer { lock.unlock() }; return _received }
    var sent: Date { lock.lock(); defer { lock.unlock() }; return _sent }
    func markReceived() { lock.lock(); _received = Date(); lock.unlock() }
    func markSent() { lock.lock(); _sent = Date(); lock.unlock() }
}

extension Error {
    /// The text a failed flow sends the other side in its `error` frame.
    var reason: String { Words.inEnglish { (self as? LocalizedError)?.errorDescription ?? "\(self)" } }
}

enum Log {
    static var enabled = true

    /// Where the time of a slow step goes: each `lap` logs the milliseconds
    /// since the one before, under `name`.
    final class Clock: @unchecked Sendable {
        private let name: String
        private let lock = NSLock()
        private var last = Date()
        init(_ name: String) { self.name = name }
        func lap(_ step: String) {
            let ms = lock.withLock { () -> Int in
                let now = Date()
                defer { last = now }
                return Int(now.timeIntervalSince(last) * 1000)
            }
            Log.net("\(name): \(step), \(ms) ms")
        }
    }
    #if DEBUG
    private static let debugLog = OSLog(subsystem: "org.vulti.net", category: "net")
    #endif
    /// The time of day to the millisecond, for the stderr line (the system log has its own).
    private static func stamp() -> String {
        let t = Date().timeIntervalSince1970
        let day = Int(t) % 86400
        return String(format: "%02d:%02d:%02d.%03d", day / 3600, day / 60 % 60, day % 60, Int((t - t.rounded(.down)) * 1000))
    }

    static func net(_ s: String) {
        guard enabled else { return }
        FileHandle.standardError.write(Data("[vulti] \(stamp()) \(s)\n".utf8))
        // Debug builds: also in the system log, so a running app can be read
        // (`log show --predicate 'subsystem == "org.vulti.net"'`).
        #if DEBUG
        os_log("%{public}@", log: debugLog, type: .default, s)
        #endif
    }
}

/// A type that holds a password, a code's secret or a key: printed, dumped or
/// put in a message it says its name and nothing it holds, so no log line can
/// carry one by accident.
public protocol Redacted: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {}

extension Redacted {
    public var description: String { "\(Self.self)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: [:]) }
}

// The core's own records. Every one an app holds is listed here: the
// generated file (bindings/swift) is not edited.
extension Entry: Redacted {}
extension Credential: Redacted {}
extension FoundLogin: Redacted {}
extension FoundItem: Redacted {}
extension FoundCard: Redacted {}
extension Item: Redacted {}
extension ItemField: Redacted {}
extension Totp: Redacted {}
extension TotpCode: Redacted {}
extension Passkey: Redacted {}
extension PastPassword: Redacted {}
extension PendingSave: Redacted {}
extension PendingPassword: Redacted {}
extension SshKey: Redacted {}
extension CosignerPiece: Redacted {}
extension ImportedCodes: Redacted {}
extension VaultContents: Redacted {}
extension FileRef: Redacted {}
extension SealedFile: Redacted {}
extension ScannedQr: Redacted {}
extension MarkedPicture: Redacted {}
extension SharePackage: Redacted {}
extension DevicePackage: Redacted {}
