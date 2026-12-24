// The phone and its watch (docs/APP-PROTOCOL.md "A watch and its phone"):
// the ordinary pinned sessions, over the system's own link between a phone
// and its paired watch in place of a network. That link carries messages,
// not bytes, and says nothing about how near the two are: hence `WatchLink`
// (byte streams over messages) and `NearCheck` (measured by radio).
import CryptoKit
import Foundation

// MARK: - Streams over messages

/// What carries a message to the other device's app: WatchConnectivity in
/// the apps, memory in the harness.
protocol MessageLink: AnyObject, Sendable {
    /// The largest message it takes, in bytes.
    var maxMessage: Int { get }
    /// Returns once the other app has the message; throws if it did not get it.
    func send(_ message: Data) async throws
}

/// Offers and byte streams between a phone and its watch. Each stream is one
/// connection as TCP would be: the session above it is sealed and pinned, so
/// this layer is trusted with nothing but delivery.
final class WatchLink: @unchecked Sendable {
    enum Kind: UInt8 { case offer = 1, here = 2, open = 3, data = 4, close = 5, declined = 6 }

    private let link: MessageLink
    private let lock = NSLock()
    private var streams: [Data: LinkStream] = [:]
    private var queue: [(message: Data, done: @Sendable (Error?) -> Void)] = []
    private var sending = false
    private var _onOffer: (@Sendable (_ offer: String, _ from: String) -> Void)?
    private var _onHere: (@Sendable () -> Void)?
    private var _onDeclined: (@Sendable () -> Void)?
    private var _onStream: (@Sendable (LinkStream) -> Void)?

    init(_ link: MessageLink) { self.link = link }

    /// Watch: the phone has a session to offer (the text a QR would show).
    func onOffer(_ f: @escaping @Sendable (_ offer: String, _ from: String) -> Void) { lock.withLock { _onOffer = f } }
    /// Phone: the watch app came to the front.
    func onHere(_ f: @escaping @Sendable () -> Void) { lock.withLock { _onHere = f } }
    /// Phone: the watch's user pressed Cancel on "Be a co-signer".
    func onDeclined(_ f: @escaping @Sendable () -> Void) { lock.withLock { _onDeclined = f } }
    /// Phone: the watch opened a stream, to answer an offer.
    func onStream(_ f: @escaping @Sendable (LinkStream) -> Void) { lock.withLock { _onStream = f } }

    func offer(_ text: String, from name: String) {
        guard let body = try? Wire.json(["offer": text, "from": name]) else { return }
        post(.offer, Data(count: 16), body) { if let e = $0 { Log.net("watch link: offer not sent: \(e)") } }
    }

    func declined() { post(.declined, Data(count: 16), Data()) { _ in } }

    func here() { post(.here, Data(count: 16), Data()) { _ in } }

    /// A new stream to the other device.
    func open() -> LinkStream {
        let s = LinkStream(id: Wire.random(16), link: self)
        lock.withLock { streams[s.id] = s }
        post(.open, s.id, Data()) { [weak s] in if let e = $0 { s?.fail(e) } }
        return s
    }

    /// The other device went away, or this app left the screen: every
    /// stream ends. The other device is told of each, if the link still
    /// carries it: a stream it believes open while this side has none (one
    /// that was still opening here) would stay its session, never offered
    /// again. With the link down the message is lost, and the other side
    /// ends its streams the same way.
    func closeAll() {
        let all = lock.withLock { () -> [LinkStream] in
            defer { streams = [:] }
            return Array(streams.values)
        }
        for s in all {
            s.fail(ProtocolError.closed)
            post(.close, s.id, Data()) { _ in }
        }
    }

    /// A message from the other device, in the order they were sent.
    func received(_ m: Data) {
        let m = Data(m)
        guard m.count >= 17, let kind = Kind(rawValue: m[0]) else { return }
        let id = m.subdata(in: 1 ..< 17), body = m.subdata(in: 17 ..< m.count)
        switch kind {
        case .offer:
            guard let j = try? Wire.parse(body), let text = j["offer"] as? String else { return }
            let from = DeviceNames.clean(j["from"] as? String) ?? DeviceNames.fallback
            lock.withLock { _onOffer }?(text, from)
        case .here:
            lock.withLock { _onHere }?()
        case .declined:
            lock.withLock { _onDeclined }?()
        case .open:
            guard let take = lock.withLock({ _onStream }) else { return }
            let s = LinkStream(id: id, link: self)
            let new = lock.withLock { () -> Bool in
                guard streams[id] == nil, streams.count < 8 else { return false }
                streams[id] = s
                return true
            }
            if new { take(s) }
        case .data:
            lock.withLock { streams[id] }?.take(body)
        case .close:
            lock.withLock { streams.removeValue(forKey: id) }?.ended()
        }
    }

    fileprivate func forget(_ s: LinkStream) {
        let had = lock.withLock { streams.removeValue(forKey: s.id) != nil }
        if had { post(.close, s.id, Data()) { _ in } }
    }

    /// The bytes one data message carries at most: past the header and the count.
    fileprivate var chunk: Int { link.maxMessage - 17 - 4 }

    fileprivate func post(_ kind: Kind, _ id: Data, _ body: Data, done: @escaping @Sendable (Error?) -> Void) {
        var m = Data([kind.rawValue])
        m.append(id)
        m.append(body)
        let start = lock.withLock { () -> Bool in
            queue.append((m, done))
            defer { sending = true }
            return !sending
        }
        if start { Task.detached { await self.pump() } }
    }

    /// One message at a time, each once the one before has arrived: the order holds.
    private func pump() async {
        while true {
            let next = lock.withLock { () -> (message: Data, done: @Sendable (Error?) -> Void)? in
                if queue.isEmpty { sending = false; return nil }
                return queue.removeFirst()
            }
            guard let next else { return }
            do { try await link.send(next.message); next.done(nil) } catch { next.done(error) }
        }
    }
}

/// One connection between a phone and its watch.
final class LinkStream: ByteStream, @unchecked Sendable {
    let id: Data
    let viaTailcat = false
    var wayName: String { "the watch link" }
    private let link: WatchLink
    private let lock = NSLock()
    private var buffer = Data()
    private var waiter: (count: Int, done: OneShot<Data>)?
    private var failure: Error?
    /// Data messages sent and taken: a gap ends the stream.
    private var sent: UInt32 = 0
    private var taken: UInt32 = 0
    /// Nothing a session sends comes near this unread.
    private static let maxUnread = 8 << 20

    fileprivate init(id: Data, link: WatchLink) { self.id = id; self.link = link }

    func start(timeout: Double) async throws {}

    func write(_ data: Data, final: Bool, completion: @escaping @Sendable (Error?) -> Void) {
        let parts = max(1, (data.count + link.chunk - 1) / link.chunk)
        for i in 0 ..< parts {
            let from = data.startIndex + i * link.chunk
            let part = data.subdata(in: from ..< min(from + link.chunk, data.endIndex))
            lock.lock()
            if let e = failure { lock.unlock(); completion(e); return }
            var n = sent.bigEndian
            sent += 1
            // Under the lock, so two writers' messages go out in the order they are numbered.
            link.post(.data, id, Data(bytes: &n, count: 4) + part) { [weak self] e in
                if let e { self?.fail(e) }
                guard i == parts - 1 else { return }
                completion(e)
                if final { self?.cancel() }
            }
            lock.unlock()
        }
    }

    func read(_ count: Int) async throws -> Data {
        let done = OneShot<Data>()
        lock.withLock {
            if buffer.count >= count {
                done.resolve(Data(buffer.prefix(count)))
                buffer = Data(buffer.dropFirst(count))
            } else if let e = failure {
                done.fail(e)
            } else {
                waiter = (count, done)
            }
        }
        return try await done.wait()
    }

    func cancel() {
        fail(ProtocolError.closed)
        link.forget(self)
    }

    fileprivate func take(_ body: Data) {
        guard body.count >= 4 else { return }
        let n = body.prefix(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
        lock.lock()
        guard n == taken, buffer.count < Self.maxUnread else {
            lock.unlock()
            Log.net("watch link: message \(n) out of order")
            cancel()
            return
        }
        taken += 1
        buffer.append(body.dropFirst(4))
        var ready: (OneShot<Data>, Data)?
        if let w = waiter, buffer.count >= w.count {
            ready = (w.done, Data(buffer.prefix(w.count)))
            buffer = Data(buffer.dropFirst(w.count))
            waiter = nil
        }
        lock.unlock()
        if let (done, d) = ready { done.resolve(d) }
    }

    /// The other side closed: what came before is still read.
    fileprivate func ended() { fail(ProtocolError.closed) }

    fileprivate func fail(_ e: Error) {
        lock.lock()
        if failure == nil { failure = e }
        let w = waiter
        waiter = nil
        lock.unlock()
        w?.done.fail(e)
    }
}

extension WatchLink {
    /// Watch: opens the session of an offer the phone sent, as a guest does
    /// for a scanned code (`HostConnector.connect`).
    func connect(sid: Data, response: Data, complete: (Data) throws -> SecureSession) async throws -> SecureChannel {
        let conn = FramedConnection(stream: open())
        do {
            try conn.send(["t": "hello", "sid": Wire.hex(sid), "response": Wire.b64(response), Wire.rawKey: 1, Wire.packKey: 1])
            let reply = try await withTimeout(15) { try await conn.receive() }
            guard reply.t == "finish" else { throw ProtocolError.remote(reply["reason"] as? String ?? "error") }
            return SecureChannel(conn: conn, session: try complete(try reply.bytes("finish")), peerName: "phone",
                                 raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply))
        } catch {
            conn.close()
            throw error
        }
    }
}

// MARK: - The nearby check

/// One device's radios (docs/SPEC.md 6.35 "The nearby check"). The link and
/// the session prove who the other device is, never where: only these do.
protocol NearRadio: Sendable {
    /// A new UWB ranging session; nil when this device has no UWB, or may not use it.
    func ranging() async -> NearRanging?
    /// Bluetooth LE: `token` heard, from close by.
    func hears(_ token: Data, within seconds: Double) async -> Bool
    /// Bluetooth LE: advertises `token` for `seconds`. False: it cannot.
    func advertise(_ token: Data, for seconds: Double) async -> Bool
}

/// One UWB ranging session, good for one check.
protocol NearRanging: Sendable {
    /// What the other device ranges with.
    var token: Data { get }
    /// Ranges with the device that gave `peer`: true at the first distance
    /// measured of `metres` or less, false when `seconds` pass without one.
    func comes(within metres: Double, of peer: Data, for seconds: Double) async -> Bool
}

enum NearCheck {
    /// Pass: 3 m or less.
    static let metres = 3.0
    /// How long one check may take: inside the asking device's `Cosign.wait`.
    #if targetEnvironment(simulator)
    static let limit = 10.0
    #else
    static let limit = 2.2
    #endif

    /// The co-signer's side: "uwb", "ble", or nil (not near). Each check has
    /// its own tokens, exchanged inside the session, so no earlier one
    /// counts. When both devices have UWB only UWB counts: a jammed or
    /// far-off ranging never falls back to Bluetooth, which a relay can pass.
    static func run(_ ch: SecureChannel, radio: NearRadio) async -> String? {
        let deadline = Date().addingTimeInterval(limit)
        let id = UUID().uuidString, ble = Wire.random(16)
        let mine = await radio.ranging()
        do {
            var m: JSON = ["t": "near_start", "id": id, "ble": Wire.b64(ble)]
            if let mine { m["uwb"] = Wire.b64(mine.token) }
            try ch.send(m)
            let reply = try await withTimeout(limit) { try await ch.next { $0.t == "near_started" && $0["id"] as? String == id } }
            let left = deadline.timeIntervalSinceNow
            guard left > 0 else { return nil }
            if let mine, reply["uwb"] is String {
                return await mine.comes(within: metres, of: try reply.bytes("uwb"), for: left) ? "uwb" : nil
            }
            return await radio.hears(ble, within: left) ? "ble" : nil
        } catch {
            return nil
        }
    }

    /// The owner device's side, for as long as the session lasts: ranges
    /// with the co-signer, or advertises the token it sent. It decides nothing.
    static func answer(_ ch: SecureChannel, radio: NearRadio) async {
        while let m = try? await ch.next("near_start") {
            guard let id = m["id"] as? String, let ble = try? m.bytes("ble"), ble.count == 16 else { continue }
            let theirs = m["uwb"] is String ? try? m.bytes("uwb") : nil
            if let theirs, let mine = await radio.ranging() {
                try? ch.send(["t": "near_started", "id": id, "uwb": Wire.b64(mine.token)])
                // Kept up for the whole check, whatever this side measures.
                Task.detached { _ = await mine.comes(within: -1, of: theirs, for: limit + 0.5) }
            } else {
                Task.detached {
                    if await !radio.advertise(ble, for: limit + 0.5) { Log.net("near: no Bluetooth here") }
                }
                try? ch.send(["t": "near_started", "id": id])
            }
        }
    }
}
