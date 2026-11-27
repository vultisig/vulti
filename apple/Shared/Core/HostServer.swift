import Foundation
import Network

/// A host's TCP listener (any device showing a QR). Advertises `_vulti._tcp`
/// over Bonjour (optional, so the test harness can use plain loopback) and
/// routes each incoming `hello` to the offer (QR) whose session id it names.
/// The apps create one only while a QR is on screen and stop it once the
/// QR has been answered (protocol: advertise only while a QR is shown).
final class HostServer: @unchecked Sendable {
    /// One QR on screen. `accept()` returns the session once a guest has
    /// answered it. A QR is single use: the first matching hello consumes it.
    final class Offer: @unchecked Sendable {
        let initiator: SessionInitiator
        let qr: String
        let sidHex: String
        let allowedPeers: [Data]?
        fileprivate let result = OneShot<SecureChannel>()

        init(purpose: SessionPurpose, identity: IdentityKeyProvider, allowedPeers: [Data]?) throws {
            initiator = try SessionInitiator(purpose: purpose, identity: identity)
            qr = initiator.qr()
            sidHex = Wire.hex(try readOffer(qr: qr).sessionId)
            self.allowedPeers = allowedPeers
        }

        func accept() async throws -> SecureChannel { try await result.wait() }
        func cancel() { result.fail(ProtocolError.cancelled) }
    }

    private let listener: NWListener
    private let lock = NSLock()
    private var offers: [String: Offer] = [:]
    private let queue = DispatchQueue(label: "vulti.host")

    /// `bonjourName` nil = no Bonjour (loopback tests); "" = system device name.
    init(bonjourName: String?, port: NWEndpoint.Port = .any, loopbackOnly: Bool = false) throws {
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        if loopbackOnly {
            params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: port)
            listener = try NWListener(using: params)
        } else {
            listener = try NWListener(using: params, on: port)
        }
        if let bonjourName {
            listener.service = NWListener.Service(name: bonjourName.isEmpty ? nil : bonjourName,
                                                  type: Wire.serviceType)
        }
    }

    /// Starts listening; returns the bound port.
    func start() async throws -> UInt16 {
        let ready = OneShot<UInt16>()
        listener.stateUpdateHandler = { [listener] state in
            switch state {
            case .ready: ready.resolve(listener.port?.rawValue ?? 0)
            case .failed(let e): Log.net("listener failed: \(e)"); ready.fail(e)
            default: break
            }
        }
        listener.serviceRegistrationUpdateHandler = { change in
            if case .add(let ep) = change { Log.net("advertising \(ep)") }
        }
        listener.newConnectionHandler = { [weak self] c in self?.handle(c) }
        listener.start(queue: queue)
        return try await withTimeout(10) { try await ready.wait() }
    }

    func stop() {
        listener.cancel()
        lock.lock(); let all = offers.values; offers = [:]; lock.unlock()
        all.forEach { $0.cancel() }
    }

    /// Shows a new QR. Replaces nothing: several offers may be open.
    func offer(_ purpose: SessionPurpose, identity: IdentityKeyProvider, allowedPeers: [Data]?) throws -> Offer {
        let o = try Offer(purpose: purpose, identity: identity, allowedPeers: allowedPeers)
        lock.lock(); offers[o.sidHex] = o; lock.unlock()
        return o
    }

    func withdraw(_ o: Offer) {
        lock.lock(); offers[o.sidHex] = nil; lock.unlock()
        o.cancel()
    }

    private func take(_ sid: String) -> Offer? {
        lock.lock(); defer { lock.unlock() }
        return offers.removeValue(forKey: sid)
    }

    private func handle(_ nw: NWConnection) {
        let conn = FramedConnection(nw)
        let name: String
        switch nw.endpoint {
        case .hostPort(let h, _): name = "\(h)"
        default: name = "\(nw.endpoint)"
        }
        Task.detached { [weak self] in
            do {
                try await conn.start()
                let hello = try await withTimeout(15) { try await conn.receive() }
                guard hello.t == "hello" else { throw ProtocolError.unexpected("expected hello, got \(hello.t)") }
                let sid = try hello.string("sid").lowercased()
                let response = try hello.bytes("response")
                guard let self else { throw ProtocolError.closed }
                guard let offer = self.take(sid) else {
                    Log.net("hello for unknown session \(sid.prefix(8))")
                    conn.sendAndClose(["t": "error", "reason": "unknown session"])
                    return
                }
                do {
                    let done = try offer.initiator.finish(response: response, allowedPeers: offer.allowedPeers)
                    let channel = SecureChannel(conn: conn, session: done.session, peerName: name)
                    try conn.send(["t": "finish", "finish": Wire.b64(done.finishMessage)])
                    offer.result.resolve(channel)
                } catch {
                    Log.net("handshake failed: \(error)")
                    // The QR is used up either way.
                    let reason = (error as? VultiError) == .UnknownDevice ? "unknown device" : "handshake failed"
                    conn.sendAndClose(["t": "error", "reason": reason])
                    offer.result.fail(error)
                }
            } catch {
                Log.net("incoming connection dropped: \(error)")
                conn.close()
            }
        }
    }
}
