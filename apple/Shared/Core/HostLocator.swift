import Foundation
import Network

/// Where a guest looks for hosts.
protocol HostLocator: Sendable {
    /// Hosts currently visible, as (display name, endpoint).
    func current() -> [(name: String, endpoint: NWEndpoint)]
    func start()
    func stop()
    /// The host's tailcat address and this device's node, when known: dialed
    /// second, after the local network (docs/APP-PROTOCOL.md "Over tailcat").
    var tailcat: TailcatTarget? { get }
}

extension HostLocator {
    var tailcat: TailcatTarget? { nil }
}

/// Fixed endpoints (loopback tests).
struct FixedHosts: HostLocator {
    let hosts: [(name: String, endpoint: NWEndpoint)]
    var tailcat: TailcatTarget? = nil
    func current() -> [(name: String, endpoint: NWEndpoint)] { hosts }
    func start() {}
    func stop() {}
}

/// Bonjour browse for `_vulti._tcp`. `also`: the scanned device's last
/// known Tailscale addresses (`Tailnet.hosts`), offered after Bonjour has
/// had a moment, so a device on the same Wi-Fi is always tried first.
final class BonjourHosts: HostLocator, @unchecked Sendable {
    private let browser = NWBrowser(for: .bonjour(type: Wire.serviceType, domain: nil), using: .tcp)
    private let lock = NSLock()
    private var found: [(name: String, endpoint: NWEndpoint)] = []
    private let also: [(name: String, endpoint: NWEndpoint)]
    private let alsoAfter: TimeInterval
    private var started = Date()
    let tailcat: TailcatTarget?

    init(also: [(name: String, endpoint: NWEndpoint)] = [], after: TimeInterval = 1.5, tailcat: TailcatTarget? = nil) {
        self.also = also
        alsoAfter = after
        self.tailcat = tailcat
    }

    func start() {
        lock.withLock { started = Date() }
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            let list: [(name: String, endpoint: NWEndpoint)] = results.map { r in
                if case .service(let name, _, _, _) = r.endpoint { return (name, r.endpoint) }
                return ("\(r.endpoint)", r.endpoint)
            }
            self?.lock.lock(); self?.found = list; self?.lock.unlock()
        }
        browser.stateUpdateHandler = { s in Log.net("browser \(s)") }
        browser.start(queue: DispatchQueue(label: "vulti.browse"))
    }

    func current() -> [(name: String, endpoint: NWEndpoint)] {
        lock.lock(); defer { lock.unlock() }
        return Date().timeIntervalSince(started) >= alsoAfter ? found + also : found
    }

    func stop() { browser.cancel() }
}

enum HostConnector {
    /// Opens the session for a scanned QR: the local search at once and,
    /// with a tailcat address (`locator.tailcat`), a dial to it 3 s later,
    /// or at once when the local search fails; whichever connection first
    /// gets the host's `finish` is the session and the other is closed
    /// (docs/APP-PROTOCOL.md "Over tailcat", "Guest, after a scan").
    /// Without one: the local search alone.
    static func connect(locator: HostLocator, sid: Data, response: Data,
                        complete: @escaping (Data) throws -> SecureSession,
                        timeout: Double = 30) async throws -> SecureChannel {
        let hello: JSON = ["t": "hello", "sid": Wire.hex(sid), "response": Wire.b64(response)]
        guard let tc = locator.tailcat, Tailcat.address(tc.address) != nil else {
            return try await local(locator: locator, hello: hello, race: nil, complete: complete, timeout: timeout)
        }
        let race = Race(complete: complete)
        let searchEnded = OneShot<Void>()
        let search = Task.detached {
            defer { searchEnded.resolve(()) }
            do {
                _ = try await local(locator: locator, hello: hello, race: race, complete: complete, timeout: timeout)
            } catch {
                race.lost(error)
            }
        }
        let dial = Task.detached {
            // 3 s for the local network, less if its search ends first.
            _ = try? await withTimeout(Tailcat.headStart) { try await searchEnded.wait() }
            guard !race.isOver, !Task.isCancelled else { race.lost(CancellationError()); return }
            do {
                let conn = try await tc.node.dial(tc.address, port: Tailcat.qrPort)
                do {
                    try conn.send(hello)
                    let reply = try await withTimeout(15) { try await conn.receive() }
                    guard reply.t == "finish" else {
                        conn.close()
                        throw ProtocolError.remote(reply["reason"] as? String ?? "error")
                    }
                    Log.net("connected over tailcat")
                    race.won(conn, finish: try reply.bytes("finish"), name: "tailcat")
                } catch {
                    conn.close()
                    throw error
                }
            } catch {
                Log.net("tailcat: \(error)")
                race.lost(error)
            }
        }
        race.expect(2)
        return try await withTaskCancellationHandler {
            defer { dial.cancel(); search.cancel() }
            return try await race.result.wait()
        } onCancel: {
            dial.cancel()
            search.cancel()
        }
    }

    /// Two ways to the same host: the first `finish` wins. `complete` is
    /// called once, for the winner.
    final class Race: @unchecked Sendable {
        let result = OneShot<SecureChannel>()
        private let complete: (Data) throws -> SecureSession
        private let lock = NSLock()
        private var over = false
        private var running = 0
        private var failures = 0
        private var lastError: Error?

        init(complete: @escaping (Data) throws -> SecureSession) { self.complete = complete }

        var isOver: Bool { lock.withLock { over } }
        func expect(_ n: Int) {
            let fail: Error? = lock.withLock {
                running = n
                return failures >= n && !over ? (lastError ?? ProtocolError.noHub) : nil
            }
            if let fail { result.fail(fail) }
        }

        /// A connection got `finish`: the session, unless the other got there first.
        func won(_ conn: FramedConnection, finish: Data, name: String) {
            let first = lock.withLock { () -> Bool in
                if over { return false }
                over = true
                return true
            }
            guard first else { conn.close(); return }
            do {
                let session = try complete(finish)
                result.resolve(SecureChannel(conn: conn, session: session, peerName: name))
            } catch {
                conn.close()
                result.fail(error)
            }
        }

        /// One way failed; when both have, so does the connect.
        func lost(_ error: Error) {
            let fail: Error? = lock.withLock {
                failures += 1
                // A real reason beats "cancelled" (the way that stopped for the other).
                let cancelled = error is CancellationError || (error as? ProtocolError) == .cancelled
                if lastError == nil || !cancelled { lastError = error }
                return running > 0 && failures >= running && !over ? lastError : nil
            }
            if let fail { lock.withLock { over = true }; result.fail(fail) }
        }
    }

    /// Tries every visible host with the same `hello` until one answers
    /// `finish` (protocol: a host answers `error` for a session it does not
    /// own). Keeps looking for new hosts until `timeout`. In a `race`, stops
    /// once the other way has won.
    private static func local(locator: HostLocator, hello: JSON, race: Race?,
                              complete: @escaping (Data) throws -> SecureSession,
                              timeout: Double) async throws -> SecureChannel {
        locator.start()
        defer { locator.stop() }
        let deadline = Date().addingTimeInterval(timeout)
        var tried = Set<String>()
        var lastError: Error = ProtocolError.noHub
        while Date() < deadline {
            try Task.checkCancellation()
            if race?.isOver == true { throw ProtocolError.cancelled }
            for host in locator.current() where !tried.contains("\(host.endpoint)") {
                if race?.isOver == true { throw ProtocolError.cancelled }
                tried.insert("\(host.endpoint)")
                let conn = FramedConnection(endpoint: host.endpoint)
                do {
                    try await conn.start(timeout: 6)
                    try conn.send(hello)
                    let reply = try await withTimeout(15) { try await conn.receive() }
                    switch reply.t {
                    case "finish":
                        Log.net("connected to \(host.name)")
                        if let race {
                            race.won(conn, finish: try reply.bytes("finish"), name: host.name)
                            return try await race.result.wait()
                        }
                        let session = try complete(try reply.bytes("finish"))
                        return SecureChannel(conn: conn, session: session, peerName: host.name)
                    case "error":
                        lastError = ProtocolError.remote(reply["reason"] as? String ?? "error")
                        Log.net("\(host.name) refused: \(lastError)")
                        conn.close()
                    default:
                        conn.close()
                    }
                } catch {
                    Log.net("\(host.name): \(error)")
                    lastError = error
                    conn.close()
                    // A failed `complete` consumed the responder: stop here.
                    if error is VultiError { throw error }
                }
            }
            try await Task.sleep(nanoseconds: 300_000_000)
        }
        throw lastError
    }
}
