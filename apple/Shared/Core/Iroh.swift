// On trial beside tailcat: the same "from anywhere" connections over iroh
// (crates/vulti-net, built by scripts/build-vulti-net.sh). A device listens
// on both and dials both at once; whichever connects first is the
// connection (TailcatNode.race), so one of the two failing costs nothing.
//
// A device's iroh address starts `vn`. It is given out inside the device's
// tailcat address (`Iroh.join`), which tailcat itself reads as before: so
// it travels in the same places (`tc`, `tcs`, the QR), and an app without
// iroh, on any system, dials the tailcat part and never notices. A device
// with only iroh up gives out the bare `vn` address, which only an app
// with iroh keeps.
//
// As with tailcat, iroh only carries bytes: the frames and the pinned Vulti
// session are the same, and nothing is trusted because it came this way.
// No address lookup is used: nothing is published to or asked of iroh's
// name servers; a device is dialed only at the address it gave itself.
import Foundation
#if canImport(CVultiNet)
import CVultiNet
#endif

enum Iroh {
    /// Every iroh address starts with this.
    static let prefix = "vn"
    /// The switch (this device's own setting, read at launch): set, this
    /// device uses tailcat alone, as before the trial.
    static let offKey = "net.iroh.off"
    /// Tests: iroh on or off whatever the switch says.
    nonisolated(unsafe) static var override: Bool?

    /// The library is linked into this build.
    static var isLinked: Bool {
        #if canImport(CVultiNet)
        return true
        #else
        return false
        #endif
    }

    /// This device uses iroh as well as tailcat.
    static var enabled: Bool { isLinked && (override ?? !UserDefaults.standard.bool(forKey: offKey)) }

    static func isAddress(_ s: String) -> Bool { s.hasPrefix(prefix) }

    /// An iroh endpoint's relay is waited for this long at its start.
    static let startWait: Double = 20
    /// A start that has its tailcat address waits this much longer for the
    /// iroh one; later than that, it joins the address when it is there.
    static let extraWait: Double = 1.5
    /// After one dial of a race connects, the other has this long to
    /// connect too, to be counted.
    static let raceGrace: Double = 4

    // MARK: one address for both

    /// The CBOR key the iroh address has inside a tailcat address: the
    /// text "vn". A tailcat address is `tc` and the base64url of a CBOR map
    /// with text keys; tailcat's parser passes over a key it does not know.
    private static let key: [UInt8] = [0x62, 0x76, 0x6e]

    /// The address a device gives out: the tailcat one with the iroh one
    /// inside it; with only one of the two, that one; nil with neither.
    static func join(tailcat: String?, iroh: String?) -> String? {
        guard let tc = tailcat else { return iroh }
        guard let vn = iroh, let text = vn.data(using: .utf8), (3...400).contains(text.count), vn.hasPrefix(prefix),
              let plain = split(tc).tailcat, var bytes = decode(plain), let first = bytes.first,
              (0xA0...0xB6).contains(first) else { return tc }
        // One more pair in the map, added at its end.
        bytes[0] = first + 1
        bytes.append(contentsOf: key)
        if text.count < 24 {
            bytes.append(0x60 + UInt8(text.count))
        } else if text.count < 256 {
            bytes.append(contentsOf: [0x78, UInt8(text.count)])
        } else {
            bytes.append(contentsOf: [0x79, UInt8(text.count >> 8), UInt8(text.count & 0xff)])
        }
        bytes.append(contentsOf: text)
        let joined = "tc" + encode(bytes)
        return joined.utf8.count <= 600 ? joined : tc
    }

    /// The two addresses in `address`: a bare `vn` one is the iroh address;
    /// a `tc` one is the tailcat address without the iroh one that may be
    /// inside it, and that one.
    static func split(_ address: String) -> (tailcat: String?, iroh: String?) {
        if isAddress(address) { return (nil, address) }
        guard address.hasPrefix("tc") else { return (nil, nil) }
        guard let bytes = decode(address), let first = bytes.first, (0xA1...0xB7).contains(first) else { return (address, nil) }
        // `join` puts the pair last, so the text runs to the end: find the
        // length whose header and key sit right before it.
        for count in 3...min(400, bytes.count) {
            let start = bytes.count - count
            let header: [UInt8] = count < 24 ? [0x60 + UInt8(count)]
                : count < 256 ? [0x78, UInt8(count)] : [0x79, UInt8(count >> 8), UInt8(count & 0xff)]
            let mark = key + header
            guard start > mark.count, Array(bytes[(start - mark.count)..<start]) == mark,
                  let vn = String(bytes: bytes[start...], encoding: .utf8), vn.hasPrefix(prefix) else { continue }
            var plain = Array(bytes[..<(start - mark.count)])
            plain[0] = first - 1
            return ("tc" + encode(plain), vn)
        }
        return (address, nil)
    }

    /// The bytes of a tailcat address (after `tc`: base64url, no padding).
    private static func decode(_ tc: String) -> [UInt8]? {
        var b64 = tc.dropFirst(2).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b64.count % 4 != 0 { b64 += "=" }
        return Data(base64Encoded: b64).map { [UInt8]($0) }
    }

    private static func encode(_ bytes: [UInt8]) -> String {
        Data(bytes).base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}

/// The trial's count, on this device only: for each dial that tried both
/// ways, which connected first and what became of the other. Shown in
/// Settings. Numbers only: no address, name or time.
enum NetTrial {
    enum Way: String, CaseIterable { case tailcat, iroh }
    /// `first`: connected first. `also`: connected within the grace after
    /// the other. `late`: still not connected when the grace ended.
    /// `failed`: its dial failed in a race the other won. A dial neither
    /// way got through (the other device is away) is not counted at all.
    /// Kept under "lost": the "failed" of the first trial builds counted
    /// those too.
    enum Outcome: String, CaseIterable { case first, also, late, failed = "lost" }

    private static func key(_ way: Way, _ outcome: Outcome) -> String { "net.trial.\(way.rawValue).\(outcome.rawValue)" }

    static func count(_ way: Way, _ outcome: Outcome) {
        let d = UserDefaults.standard
        d.set(d.integer(forKey: key(way, outcome)) + 1, forKey: key(way, outcome))
    }

    static func counted(_ way: Way, _ outcome: Outcome) -> Int { UserDefaults.standard.integer(forKey: key(way, outcome)) }

    static func reset() {
        for w in Way.allCases { for o in Outcome.allCases { UserDefaults.standard.removeObject(forKey: key(w, o)) } }
    }

    /// One line for `way`, as Settings shows it.
    static func line(_ way: Way) -> String {
        "\(way.rawValue): first \(counted(way, .first)), also connected \(counted(way, .also)), "
            + "too slow \(counted(way, .late)), failed \(counted(way, .failed))"
    }
}

#if canImport(CVultiNet)
/// One device's iroh endpoint. The library's node lives as long as this
/// or any connection made through it.
final class IrohEndpoint: @unchecked Sendable {
    /// The node: closed and freed when the last holder lets go. The accept
    /// threads and every connection hold it.
    final class Node: @unchecked Sendable {
        let p: OpaquePointer
        init(_ p: OpaquePointer) { self.p = p }
        deinit {
            vn_node_close(p)
            vn_node_free(p)
        }
    }

    /// A connection, freed with its last holder (after the node's calls on it end).
    final class Conn: @unchecked Sendable {
        let p: OpaquePointer
        let node: Node
        init(_ p: OpaquePointer, node: Node) { self.p = p; self.node = node }
        deinit { vn_conn_free(p) }
    }

    private final class CancelToken: @unchecked Sendable {
        let p: OpaquePointer?
        init() { p = vn_cancel_new() }
        func cancel() { if let p { vn_cancel(p) } }
        deinit { if let p { vn_cancel_free(p) } }
    }

    private let node: Node

    /// A new 32-byte identity.
    static func newKey() -> Data {
        var key = [UInt8](repeating: 0, count: 32)
        vn_key_generate(&key)
        return Data(key)
    }

    /// Binds the sockets (it does not wait for a relay); nil when it cannot.
    init?(key: Data) {
        guard key.count == 32, let p = key.withUnsafeBytes({ vn_node_start($0.bindMemory(to: UInt8.self).baseAddress, false) }) else { return nil }
        node = Node(p)
    }

    /// The address, waiting up to `wait` seconds for the relay (0: only
    /// what it has now). Blocks for that long.
    func address(wait: Double) -> String? {
        guard let c = vn_node_address(node.p, UInt32(max(0, wait) * 1000)) else { return nil }
        defer { vn_string_free(c) }
        return String(cString: c)
    }

    /// Accepts connections of `kind` on a thread of its own until the
    /// endpoint is closed.
    func acceptLoop(kind: UInt8, _ handle: @escaping @Sendable (FramedConnection) -> Void) {
        let node = self.node
        let t = Thread {
            while !vn_node_is_closed(node.p) {
                guard let c = vn_node_accept(node.p, kind, 60_000) else { continue }
                handle(FramedConnection(stream: IrohStream(Conn(c, node: node))))
            }
        }
        t.name = "vulti.iroh.accept"
        t.start()
    }

    /// Dials `kind` at `address`: fails after `timeout` seconds or on cancellation.
    func dial(_ address: String, kind: UInt8, timeout: Double) async throws -> FramedConnection {
        let node = self.node
        let token = CancelToken()
        let conn: Conn? = await withTaskCancellationHandler {
            await Iroh.blocking {
                let c = address.withCString { vn_node_dial(node.p, $0, kind, UInt32(max(0.001, timeout) * 1000), token.p) }
                #if DEBUG
                // The reason may name the other device's key: debug builds only.
                if c == nil, let e = vn_last_error() {
                    Log.net("iroh: " + String(cString: e))
                    vn_string_free(e)
                }
                #endif
                return c.map { Conn($0, node: node) }
            }
        } onCancel: {
            token.cancel()
        }
        guard let conn else {
            Log.net("iroh: dial failed")
            throw Task.isCancelled ? ProtocolError.cancelled : ProtocolError.noHub
        }
        if Task.isCancelled {
            vn_conn_close(conn.p)
            throw ProtocolError.cancelled
        }
        Self.logPath(conn)
        return FramedConnection(stream: IrohStream(conn))
    }

    /// The device's network changed, or the app is in front again: the
    /// endpoint checks its sockets and relay at once.
    func networkChanged() {
        let node = self.node
        Iroh.teardown.async { vn_node_network_changed(node.p) }
    }

    /// Closes every connection and ends the accept loops.
    func close() {
        let node = self.node
        Iroh.teardown.async { vn_node_close(node.p) }
    }

    /// Debug builds: which way a dialed connection goes (direct or through
    /// the relay), now and a little later, in the log.
    private static func logPath(_ conn: Conn) {
        #if DEBUG
        let t = Thread {
            for wait in [0.0, 5, 15] {
                Thread.sleep(forTimeInterval: wait)
                Log.net("iroh path: " + (vn_conn_is_direct(conn.p) ? "direct" : "relay"))
            }
        }
        t.name = "vulti.iroh.path"
        t.start()
        #endif
    }
}

extension Iroh {
    /// Runs a blocking call on a thread of its own.
    static func blocking<T>(_ body: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { c in
            let t = Thread { c.resume(returning: body()) }
            t.name = "vulti.iroh.call"
            t.start()
        }
    }

    /// Closes run here, never on a thread that is inside a call.
    static let teardown = DispatchQueue(label: "vulti.iroh.teardown")
}

/// One iroh connection as a `ByteStream`, as `TailcatStream` is for
/// tailcat: a reader thread fills a buffer; writes go out one at a time,
/// in order, on a queue of their own; closing the connection ends both.
final class IrohStream: ByteStream, @unchecked Sendable {
    let viaTailcat = true
    let viaIroh = true
    /// iroh knows on both sides, at any moment.
    var direct: Bool? { vn_conn_is_direct(conn.p) }
    private let conn: IrohEndpoint.Conn
    private let lock = NSLock()
    private var buffer = Data()
    private var failure: Error?
    private var waiting: (count: Int, done: OneShot<Data>)?
    private var closed = false
    private let writes = DispatchQueue(label: "vulti.iroh.write")

    init(_ conn: IrohEndpoint.Conn) {
        self.conn = conn
        // The thread holds the connection, not this stream: it ends when
        // the connection is closed, here or by the other side.
        let t = Thread { [weak self] in Self.readLoop(conn) { self?.took($0, stop: $1) } }
        t.name = "vulti.iroh.read"
        t.start()
    }

    var peerName: String { "iroh" }

    func start(timeout: Double) async throws {
        if let e = lock.withLock({ failure }) { throw e }
    }

    private static func readLoop(_ conn: IrohEndpoint.Conn, _ took: (Data, Error?) -> Void) {
        let size = 65536
        let buf = UnsafeMutablePointer<UInt8>.allocate(capacity: size)
        defer { buf.deallocate() }
        while true {
            let n = vn_conn_read(conn.p, buf, size, 0)
            if n > 0 {
                took(Data(bytes: buf, count: n), nil)
            } else {
                took(Data(), ProtocolError.closed)
                return
            }
        }
    }

    private func took(_ chunk: Data, stop: Error?) {
        let ready: (OneShot<Data>, Result<Data, Error>)? = lock.withLock {
            buffer.append(chunk)
            if let stop, failure == nil { failure = stop }
            return takeLocked()
        }
        if let (done, r) = ready { done.complete(r) }
    }

    /// The waiting read, if it can complete now. Under `lock`.
    private func takeLocked() -> (OneShot<Data>, Result<Data, Error>)? {
        guard let w = waiting else { return nil }
        if buffer.count >= w.count {
            let out = buffer.prefix(w.count)
            buffer = Data(buffer.dropFirst(w.count))
            waiting = nil
            return (w.done, .success(Data(out)))
        }
        if let failure {
            waiting = nil
            return (w.done, .failure(failure))
        }
        return nil
    }

    func read(_ count: Int) async throws -> Data {
        let done = OneShot<Data>()
        let ready: (OneShot<Data>, Result<Data, Error>)? = lock.withLock {
            waiting = (count, done)
            return takeLocked()
        }
        if let (d, r) = ready { d.complete(r) }
        do {
            return try await done.wait()
        } catch {
            lock.withLock { if waiting?.done === done { waiting = nil } }
            throw error
        }
    }

    func write(_ data: Data, final: Bool, completion: @escaping @Sendable (Error?) -> Void) {
        let conn = self.conn
        writes.async { [weak self] in
            let ok = data.withUnsafeBytes { raw in
                raw.isEmpty || vn_conn_write(conn.p, raw.bindMemory(to: UInt8.self).baseAddress, raw.count)
            }
            completion(ok ? nil : ProtocolError.closed)
            if final {
                // Returns once the other side has every byte (or after 5 s),
                // so closing loses nothing.
                vn_conn_close_write(conn.p)
                self?.cancel()
            }
        }
    }

    func cancel() {
        let (was, w): (Bool, OneShot<Data>?) = lock.withLock {
            let was = closed
            closed = true
            if failure == nil { failure = ProtocolError.closed }
            let w = waiting?.done
            waiting = nil
            return (was, w)
        }
        w?.fail(ProtocolError.closed)
        guard !was else { return }
        vn_conn_close(conn.p)
    }

    deinit {
        if !closed { vn_conn_close(conn.p) }
    }
}
#endif
