import Foundation
import Network

/// One TCP connection carrying length-prefixed JSON frames.
final class FramedConnection: @unchecked Sendable {
    let connection: NWConnection
    private let queue: DispatchQueue
    private let lock = NSLock()
    private var isClosed = false

    init(_ connection: NWConnection) {
        self.connection = connection
        self.queue = DispatchQueue(label: "vulti.conn")
    }

    convenience init(endpoint: NWEndpoint) {
        self.init(NWConnection(to: endpoint, using: .tcp))
    }

    /// Starts the connection and waits until it is ready.
    func start(timeout: Double = 10) async throws {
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
        do {
            try await withTimeout(timeout) { try await ready.wait() }
        } catch {
            close()
            throw error
        }
    }

    /// Queues a frame. Frames go out in the order of `send` calls.
    func send(_ object: JSON) throws {
        let frame = try Wire.frame(object)
        connection.send(content: frame, completion: .contentProcessed { [weak self] error in
            if let error { Log.net("send failed: \(error)"); self?.close() }
        })
    }

    /// Queues a frame like `send`; the result resolves once the frame has
    /// been handed to the network (so a long run of frames can be paced
    /// and does not pile up in memory).
    func sendTracked(_ object: JSON) throws -> OneShot<Void> {
        let frame = try Wire.frame(object)
        let done = OneShot<Void>()
        connection.send(content: frame, completion: .contentProcessed { [weak self] error in
            if let error { Log.net("send failed: \(error)"); self?.close(); done.fail(error) } else { done.resolve(()) }
        })
        return done
    }

    /// Sends, then closes once the bytes have been handed to the network.
    func sendAndClose(_ object: JSON) {
        guard let frame = try? Wire.frame(object) else { close(); return }
        connection.send(content: frame, contentContext: .finalMessage, isComplete: true,
                        completion: .contentProcessed { [weak self] _ in
            self?.queue.asyncAfter(deadline: .now() + 0.5) { self?.close() }
        })
    }

    /// Reads one frame. Only one reader at a time.
    func receive() async throws -> JSON {
        let header = try await read(4)
        let n = try Wire.bodyLength(header)
        let body = n == 0 ? Data() : try await read(n)
        return try Wire.parse(body)
    }

    private func read(_ count: Int) async throws -> Data {
        let done = OneShot<Data>()
        connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, isComplete, error in
            if let error { done.fail(error); return }
            if let data, data.count == count { done.resolve(data); return }
            if isComplete || data == nil { done.fail(ProtocolError.closed); return }
            done.fail(ProtocolError.malformed("short read"))
        }
        return try await done.wait()
    }

    func close() {
        lock.lock()
        let was = isClosed
        isClosed = true
        lock.unlock()
        if !was { connection.cancel() }
    }
}

/// A connection after the plain `hello` / `finish` exchange: every frame is
/// `{"t":"s","c":"<b64 seal(inner JSON)>"}`. A reader task decrypts frames in
/// order into `mailbox`.
final class SecureChannel: @unchecked Sendable {
    let conn: FramedConnection
    let session: SecureSession
    let mailbox = Mailbox()
    /// Bonjour name (or address) of the other end, for display.
    let peerName: String
    private let sendLock = NSLock()
    private var reader: Task<Void, Never>?
    private let clock = ActivityClock()

    /// When a frame was last received / sent (for the link's ping and
    /// lost-link timers).
    var lastReceived: Date { clock.received }
    var lastSent: Date { clock.sent }

    init(conn: FramedConnection, session: SecureSession, peerName: String) {
        self.conn = conn
        self.session = session
        self.peerName = peerName
        reader = Task.detached { [mailbox, session, conn, clock] in
            while true {
                do {
                    let outer = try await conn.receive()
                    clock.markReceived()
                    switch outer.t {
                    case "s":
                        let plain = try session.open(ciphertext: try outer.bytes("c"))
                        let inner = try Wire.parse(plain)
                        Log.net("<- \(inner.t)")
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
        sendLock.lock()
        defer { sendLock.unlock() }
        let plain = try Wire.json(inner)
        let c = try session.seal(plaintext: plain)
        try conn.send(["t": "s", "c": Wire.b64(c)])
        clock.markSent()
        Log.net("-> \(inner.t)")
    }

    /// Like `send`, but returns only once the frame has left for the
    /// network. Other sends may go out meanwhile.
    func sendFlushed(_ inner: JSON) async throws {
        let done: OneShot<Void> = try sendLock.withLock {
            let c = try session.seal(plaintext: try Wire.json(inner))
            let d = try conn.sendTracked(["t": "s", "c": Wire.b64(c)])
            clock.markSent()
            return d
        }
        Log.net("-> \(inner.t)")
        try await done.wait()
    }

    func next(_ type: String) async throws -> JSON { try await mailbox.next(type) }
    func next(_ match: @escaping (JSON) -> Bool) async throws -> JSON { try await mailbox.next(match) }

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
    static func net(_ s: String) {
        guard enabled else { return }
        FileHandle.standardError.write(Data("[vulti] \(s)\n".utf8))
    }
}
