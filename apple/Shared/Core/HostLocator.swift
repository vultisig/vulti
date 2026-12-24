import Foundation
import Network
import os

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
            let list: [(name: String, endpoint: NWEndpoint)] = results.compactMap { r in
                guard case .service(let name, _, _, _) = r.endpoint else { return ("\(r.endpoint)", r.endpoint) }
                // An automatic-sync host (16 hex characters) never shows a code.
                return Self.isAutoName(name) ? nil : (name, r.endpoint)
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

    /// The instance name an automatic-sync host advertises under (AutoSync: 8 random bytes in hex).
    static func isAutoName(_ name: String) -> Bool {
        name.utf8.count == 16 && name.utf8.allSatisfy { ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) }
    }
}

enum HostConnector {
    /// How long after a host could not be reached it is tried again.
    static let retryAfter: TimeInterval = 0.5

    /// Opens the session for a scanned QR, by every way at once: each host
    /// seen on the local network gets the `hello` as it appears, and with a
    /// tailcat address (`locator.tailcat`) a dial to it starts at the same
    /// time. Whichever connection first gets the host's `finish` is the
    /// session and the others are closed. The local network is preferred
    /// when both are there: the `hello` over tailcat waits until
    /// `Tailcat.helloHold` after the start, or until the local search ends
    /// (docs/APP-PROTOCOL.md "Over tailcat", "Guest, after a scan").
    static func connect(locator: HostLocator, sid: Data, response: Data,
                        complete: @escaping (Data) throws -> SecureSession,
                        timeout: Double = 30) async throws -> SecureChannel {
        let hello: JSON = ["t": "hello", "sid": Wire.hex(sid), "response": Wire.b64(response), Wire.rawKey: 1, Wire.packKey: 1, Wire.sketchKey: Wire.sketchFlag]
        let race = Race(complete: complete)
        let started = Date()
        let searchEnded = OneShot<Void>()
        let search = Task.detached {
            defer { searchEnded.resolve(()) }
            do {
                try await local(locator: locator, hello: hello, race: race, timeout: timeout)
            } catch {
                race.lost(error)
            }
        }
        var dial: Task<Void, Never>?
        if let tc = locator.tailcat, Tailcat.address(tc.address) != nil {
            dial = Task.detached {
                do {
                    let conn = try await tc.node.dial(tc.address, port: Tailcat.qrPort, timeout: Tailcat.qrDialTimeout)
                    do {
                        let hold = Tailcat.helloHold - Date().timeIntervalSince(started)
                        if hold > 0 { _ = try? await withTimeout(hold) { try await searchEnded.wait() } }
                        guard !race.isOver, !Task.isCancelled else { throw CancellationError() }
                        try conn.send(hello)
                        let reply = try await withTimeout(15) { try await conn.receive() }
                        guard reply.t == "finish" else {
                            throw ProtocolError.remote(reply["reason"] as? String ?? "error")
                        }
                        Log.net("connected over \(conn.stream.wayName), \(ms(started)) ms")
                        race.won(conn, finish: try reply.bytes("finish"), name: conn.stream.wayName, raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply), sketches: Wire.readsSketches(reply))
                    } catch {
                        conn.close()
                        throw error
                    }
                } catch {
                    if !(error is CancellationError) { Log.net("tailcat: \(error)") }
                    race.lost(error)
                }
            }
        }
        race.expect(dial == nil ? 1 : 2)
        let dialing = dial
        return try await withTaskCancellationHandler {
            defer { dialing?.cancel(); search.cancel() }
            return try await race.result.wait()
        } onCancel: {
            dialing?.cancel()
            search.cancel()
        }
    }

    private static func ms(_ since: Date) -> Int { Int(Date().timeIntervalSince(since) * 1000) }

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
        func won(_ conn: FramedConnection, finish: Data, name: String, raw: Bool, packs: Bool, sketches: Bool) {
            let first = lock.withLock { () -> Bool in
                if over { return false }
                over = true
                return true
            }
            guard first else { conn.close(); return }
            do {
                let session = try complete(finish)
                result.resolve(SecureChannel(conn: conn, session: session, peerName: name, raw: raw, packs: packs, sketches: sketches))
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

    /// The connections still being tried on the local network, and why the
    /// last one failed.
    private final class Attempts: @unchecked Sendable {
        private let lock = NSLock()
        private var open: [ObjectIdentifier: FramedConnection] = [:]
        private var last: Error?

        var lastError: Error? { lock.withLock { last } }
        func add(_ c: FramedConnection) { lock.withLock { open[ObjectIdentifier(c)] = c } }
        /// The attempt on `c` is over (`error`: how it failed).
        func ended(_ c: FramedConnection, _ error: Error? = nil) {
            lock.withLock {
                open[ObjectIdentifier(c)] = nil
                if let error { last = error }
            }
        }
        func closeAll() {
            let all = lock.withLock { () -> [FramedConnection] in
                defer { open = [:] }
                return Array(open.values)
            }
            all.forEach { $0.close() }
        }
    }

    /// Sends the same `hello` to every visible host, each on its own task as
    /// it appears (protocol: a host answers `error` for a session it does
    /// not own); the first `finish` wins the `race`. Keeps looking for new
    /// hosts until `timeout`, or until the race is over.
    private static func local(locator: HostLocator, hello: JSON, race: Race, timeout: Double) async throws {
        let started = Date()
        locator.start()
        let attempts = Attempts()
        defer { locator.stop(); attempts.closeAll() }
        let deadline = started.addingTimeInterval(timeout)
        var tried = Set<String>()
        /// When to try again a host that could not be reached, by endpoint.
        let retry = OSAllocatedUnfairLock(initialState: [String: Date]())
        while Date() < deadline {
            try Task.checkCancellation()
            if race.isOver { return }
            retry.withLock { r in
                for (host, at) in r where at <= Date() { tried.remove(host); r[host] = nil }
            }
            for host in locator.current() where !tried.contains("\(host.endpoint)") {
                tried.insert("\(host.endpoint)")
                let conn = FramedConnection(endpoint: host.endpoint)
                attempts.add(conn)
                Log.net("trying \(host.name), \(ms(started)) ms")
                Task.detached {
                    do {
                        try await conn.start(timeout: 6)
                    } catch {
                        if !race.isOver { Log.net("\(host.name): \(error)") }
                        attempts.ended(conn, error)
                        // It never got through, so the host has not seen the
                        // `hello`: tried again shortly, or both sides would
                        // wait for nothing.
                        retry.withLock { $0["\(host.endpoint)"] = Date().addingTimeInterval(retryAfter) }
                        return
                    }
                    do {
                        try conn.send(hello)
                        let reply = try await withTimeout(15) { try await conn.receive() }
                        guard reply.t == "finish" else {
                            throw ProtocolError.remote(reply["reason"] as? String ?? "error")
                        }
                        let finish = try reply.bytes("finish")
                        Log.net("connected to \(host.name), \(ms(started)) ms")
                        attempts.ended(conn)
                        race.won(conn, finish: finish, name: host.name, raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply), sketches: Wire.readsSketches(reply))
                    } catch {
                        if !race.isOver { Log.net("\(host.name): \(error)") }
                        attempts.ended(conn, error)
                        conn.close()
                    }
                }
            }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        throw attempts.lastError ?? ProtocolError.noHub
    }
}
