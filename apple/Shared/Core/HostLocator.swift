import Foundation
import Network

/// Where a guest looks for hosts.
protocol HostLocator: Sendable {
    /// Hosts currently visible, as (display name, endpoint).
    func current() -> [(name: String, endpoint: NWEndpoint)]
    func start()
    func stop()
}

/// Fixed endpoints (loopback tests).
struct FixedHosts: HostLocator {
    let hosts: [(name: String, endpoint: NWEndpoint)]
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

    init(also: [(name: String, endpoint: NWEndpoint)] = [], after: TimeInterval = 1.5) {
        self.also = also
        alsoAfter = after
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
    /// Tries every visible host with the same `hello` until one answers
    /// `finish` (protocol: a host answers `error` for a session it does not
    /// own). Keeps looking for new hosts until `timeout`.
    static func connect(locator: HostLocator, sid: Data, response: Data,
                        complete: (Data) throws -> SecureSession,
                        timeout: Double = 30) async throws -> SecureChannel {
        locator.start()
        defer { locator.stop() }
        let deadline = Date().addingTimeInterval(timeout)
        var tried = Set<String>()
        var lastError: Error = ProtocolError.noHub
        let hello: JSON = ["t": "hello", "sid": Wire.hex(sid), "response": Wire.b64(response)]
        while Date() < deadline {
            try Task.checkCancellation()
            for host in locator.current() where !tried.contains("\(host.endpoint)") {
                tried.insert("\(host.endpoint)")
                let conn = FramedConnection(endpoint: host.endpoint)
                do {
                    try await conn.start(timeout: 6)
                    try conn.send(hello)
                    let reply = try await withTimeout(15) { try await conn.receive() }
                    switch reply.t {
                    case "finish":
                        let session = try complete(try reply.bytes("finish"))
                        Log.net("connected to \(host.name)")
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
