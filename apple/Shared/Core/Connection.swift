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
    var routeName: String { !viaTailcat ? "local" : direct == true ? "direct" : "relay" }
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
                            completion: .contentProcessed { [weak self] e in
                completion(e)
                self?.queue.asyncAfter(deadline: .now() + 0.5) { self?.cancel() }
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
    private let sendLock = NSLock()
    private var reader: Task<Void, Never>?
    private let clock = ActivityClock()

    /// When a frame was last received / sent (for the link's ping and
    /// lost-link timers).
    var lastReceived: Date { clock.received }
    var lastSent: Date { clock.sent }

    init(conn: FramedConnection, session: SecureSession, peerName: String, raw: Bool = false, packs: Bool = false) {
        self.conn = conn
        self.session = session
        self.peerName = peerName
        self.raw = raw
        self.packs = raw && packs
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

    /// Seals and queues one inner message. Seal order equals send order.
    func send(_ inner: JSON) throws {
        var inner = inner
        // A `ping` from the side that knows says how the connection goes.
        if inner.t == "ping", conn.stream.tellsRoute, let d = conn.stream.direct { inner["direct"] = d }
        sendLock.lock()
        defer { sendLock.unlock() }
        let plain = try sealAndQueue(inner, tracked: false).bytes
        clock.markSent()
        Log.net("-> \(inner.t), \(plain) bytes")
    }

    /// Seals `inner` and queues it, raw or in the JSON form. Under `sendLock`.
    private func sealAndQueue(_ inner: JSON, tracked: Bool) throws -> (bytes: Int, done: OneShot<Void>?) {
        if raw {
            let plain = try Wire.rawPlain(packs ? Wire.packed(inner) : inner)
            return (plain.count, try conn.sendRaw(try session.seal(plaintext: plain), tracked: tracked))
        }
        let plain = try Wire.json(Wire.plainJSON(inner))
        let outer: JSON = ["t": "s", "c": Wire.b64(try session.seal(plaintext: plain))]
        if tracked { return (plain.count, try conn.sendTracked(outer)) }
        try conn.send(outer)
        return (plain.count, nil)
    }

    /// Like `send`, but returns only once the frame has left for the
    /// network. Other sends may go out meanwhile.
    func sendFlushed(_ inner: JSON) async throws {
        let done: OneShot<Void>? = try sendLock.withLock {
            let d = try sealAndQueue(inner, tracked: true).done
            clock.markSent()
            return d
        }
        Log.net("-> \(inner.t)")
        try await done?.wait()
    }

    func next(_ type: String) async throws -> JSON { try await mailbox.next(type) }
    func next(_ match: @escaping (JSON) -> Bool) async throws -> JSON { try await mailbox.next(match) }
    /// As `Mailbox.next(_:within:)`: bounded, and not ended by Cancel.
    func next(_ type: String, within seconds: Double) async throws -> JSON { try await mailbox.next(type, within: seconds) }
    /// Every `type` message already received, in order, without waiting.
    func drain(_ type: String) -> [JSON] { mailbox.takeAll { $0.t == type } }

    /// Sends a sealed `error` (best effort) and closes.
    func fail(_ reason: String) {
        sendLock.lock()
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

    /// Lets queued frames drain before closing.
    func closeSoon() {
        let conn = self.conn
        DispatchQueue.global().asyncAfter(deadline: .now() + 1) { conn.close() }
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
    var reason: String { (self as? LocalizedError)?.errorDescription ?? "\(self)" }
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
