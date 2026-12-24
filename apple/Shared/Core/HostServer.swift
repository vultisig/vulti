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
        let purpose: SessionPurpose
        let sidHex: String
        let allowedPeers: [Data]?
        /// Checked after the handshake, before `finish` is sent: false
        /// answers `error` "unknown device" (a stranger at an unpinned offer).
        let admits: (@Sendable (Data) -> Bool)?
        fileprivate let result = OneShot<SecureChannel>()

        init(purpose: SessionPurpose, identity: IdentityKeyProvider, allowedPeers: [Data]?,
             admits: (@Sendable (Data) -> Bool)? = nil) throws {
            initiator = try SessionInitiator(purpose: purpose, identity: identity)
            qr = initiator.qr()
            self.purpose = purpose
            sidHex = Wire.hex(try readOffer(qr: qr).sessionId)
            self.allowedPeers = allowedPeers
            self.admits = admits
        }

        func accept() async throws -> SecureChannel { try await result.wait() }
        func cancel() { result.fail(ProtocolError.cancelled) }
    }

    private var listener: NWListener
    private let lock = NSLock()
    private var offers: [String: Offer] = [:]
    private let queue = DispatchQueue(label: "vulti.host")
    private let bonjourName: String?
    /// An app's host (Bonjour on, any port asked for) tries `Tailnet.port`
    /// first, so devices that know its Tailscale address can reach it.
    private let wantsFixed: Bool
    private var holdsFixed = false
    /// One host in this process holds the fixed port at a time.
    private static let fixedLock = NSLock()
    nonisolated(unsafe) private static var fixedInUse = false

    /// This device's tailcat node: while this host runs, connections on
    /// the tunnel's QR port come here too (docs/APP-PROTOCOL.md "Over tailcat").
    let tailcat: TailcatNode?

    /// `bonjourName` nil = no Bonjour (loopback tests); "" = system device name.
    /// `tailcat`: the app's node by default (none in the harness unless given).
    init(bonjourName: String?, port: NWEndpoint.Port = .any, loopbackOnly: Bool = false,
         tailcat: TailcatNode? = TailcatNode.shared) throws {
        self.bonjourName = bonjourName
        self.tailcat = tailcat
        wantsFixed = !loopbackOnly && port == .any && bonjourName != nil
        if loopbackOnly {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: port)
            listener = try NWListener(using: params)
        } else {
            listener = try Self.listener(on: port, bonjourName: bonjourName)
        }
    }

    private static func listener(on port: NWEndpoint.Port, bonjourName: String?) throws -> NWListener {
        let params = NWParameters.tcp
        // Not on the fixed port: with reuse a second copy (another macOS
        // account on this Mac) binds it too, both advertise 47823, and a
        // guest's connection reaches whichever the system picks. Without
        // it the second copy fails here and takes any port.
        params.allowLocalEndpointReuse = port.rawValue != Tailnet.port
        let l = try NWListener(using: params, on: port)
        if let bonjourName {
            l.service = NWListener.Service(name: bonjourName.isEmpty ? nil : bonjourName, type: Wire.serviceType)
        }
        return l
    }

    /// The code about to be shown should carry this device's tailcat
    /// address, or a device on another network cannot answer it. So a
    /// server that is not up (its start at launch failed, or has not ended)
    /// is started here, and waited for up to `Tailcat.hostWait`; after that
    /// the code goes out without the address, for the local network only.
    private func awaitTailcat() async {
        guard let node = tailcat, node.address == nil else { return }
        let ended = Ended()
        Task.detached { _ = await node.start(); ended.set() }
        let deadline = Date().addingTimeInterval(Tailcat.hostWait)
        while node.address == nil, !ended.isSet, Date() < deadline, !Task.isCancelled {
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
        Log.net("host: tailcat address " + (node.address == nil ? "not there; this code is for the local network only" : "ready"))
    }

    private final class Ended: @unchecked Sendable {
        private let lock = NSLock()
        private var done = false
        var isSet: Bool { lock.withLock { done } }
        func set() { lock.withLock { done = true } }
    }

    /// Starts listening; returns the bound port.
    func start() async throws -> UInt16 {
        tailcat?.host(qr: self)
        await awaitTailcat()
        if wantsFixed, Self.fixedLock.withLock({ Self.fixedInUse ? false : { Self.fixedInUse = true; return true }() }) {
            do {
                let fixed = try Self.listener(on: NWEndpoint.Port(rawValue: Tailnet.port)!, bonjourName: bonjourName)
                listener = fixed
                let p = try await run(fixed, timeout: 3, failOnWaiting: true)
                holdsFixed = true
                return p
            } catch {
                // Taken by another app or account: any port, Bonjour only.
                Log.net("fixed port: \(error)")
                listener.cancel()
                Self.fixedLock.withLock { Self.fixedInUse = false }
                listener = try Self.listener(on: .any, bonjourName: bonjourName)
            }
        }
        return try await run(listener, timeout: 10, failOnWaiting: false)
    }

    private func run(_ l: NWListener, timeout: Double, failOnWaiting: Bool) async throws -> UInt16 {
        let ready = OneShot<UInt16>()
        l.stateUpdateHandler = { [l] state in
            switch state {
            case .ready: ready.resolve(l.port?.rawValue ?? 0)
            case .failed(let e): Log.net("listener failed: \(e)"); ready.fail(e)
            case .waiting(let e) where failOnWaiting: Log.net("listener waiting: \(e)"); ready.fail(e)
            default: break
            }
        }
        l.serviceRegistrationUpdateHandler = { change in
            if case .add(let ep) = change { Log.net("advertising \(ep)") }
        }
        l.newConnectionHandler = { [weak self] c in self?.handle(c) }
        l.start(queue: queue)
        return try await withTimeout(timeout) { try await ready.wait() }
    }

    func stop() {
        tailcat?.stopHosting(qr: self)
        listener.cancel()
        if holdsFixed {
            holdsFixed = false
            Self.fixedLock.withLock { Self.fixedInUse = false }
        }
        lock.lock(); let all = offers.values; offers = [:]; lock.unlock()
        all.forEach { $0.cancel() }
    }

    /// Shows a new QR. Replaces nothing: several offers may be open.
    func offer(_ purpose: SessionPurpose, identity: IdentityKeyProvider, allowedPeers: [Data]?,
               admits: (@Sendable (Data) -> Bool)? = nil) throws -> Offer {
        let o = try Offer(purpose: purpose, identity: identity, allowedPeers: allowedPeers, admits: admits)
        lock.lock(); offers[o.sidHex] = o; lock.unlock()
        return o
    }

    /// What to show as the QR for `o`: it carries this device's tailcat
    /// address when it has one, so the scanner can reach it from anywhere,
    /// whether or not it has met this device before.
    func qrText(_ o: Offer, vaultName: String) throws -> String {
        Log.net("host: code " + (tailcat?.address == nil ? "without" : "with") + " a tailcat address")
        if let tc = tailcat?.address {
            return try qrWithTailcat(qr: o.qr, vaultName: vaultName, tailcat: tc)
        }
        return try qrWithVault(qr: o.qr, vaultName: vaultName)
    }

    /// What to show as a share code: with this device's tailcat address
    /// when it has one, so the other person's device can answer from any
    /// network (never with the vault's name); else the bare offer.
    func shareQRText(_ o: Offer) -> String {
        if let tc = tailcat?.address, let text = try? qrWithTailcat(qr: o.qr, vaultName: Tailcat.shareName, tailcat: tc) {
            return text
        }
        return o.qr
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
        let name: String
        switch nw.endpoint {
        case .hostPort(let h, _): name = "\(h)"
        default: name = "\(nw.endpoint)"
        }
        Self.serve(FramedConnection(nw), name: name, among: { [weak self] in self.map { [$0] } ?? [] })
    }

    /// One incoming connection, local or over tailcat: its `hello` goes to
    /// whichever of `servers` owns the session it names.
    static func serve(_ conn: FramedConnection, name: String, among servers: @escaping @Sendable () -> [HostServer]) {
        Task.detached {
            do {
                try await conn.start()
                let hello = try await withTimeout(15) { try await conn.receive() }
                guard hello.t == "hello" else { throw ProtocolError.unexpected("expected hello, got \(hello.t)") }
                let sid = try hello.string("sid").lowercased()
                let response = try hello.bytes("response")
                // `take` consumes the offer: asked of each server at most once.
                var found: Offer?
                for server in servers() where found == nil { found = server.take(sid) }
                guard let offer = found else {
                    Log.net("hello for unknown session \(sid.prefix(8))")
                    conn.sendAndClose(["t": "error", "reason": "unknown session"])
                    return
                }
                do {
                    let done = try offer.initiator.finish(response: response, allowedPeers: offer.allowedPeers)
                    if let admits = offer.admits, !admits(done.session.peerIdentity()) { throw VultiError.UnknownDevice }
                    let channel = SecureChannel(conn: conn, session: done.session, peerName: name, raw: Wire.readsRaw(hello), packs: Wire.readsPacked(hello), sketches: Wire.readsSketches(hello))
                    try conn.send(["t": "finish", "finish": Wire.b64(done.finishMessage), Wire.rawKey: 1, Wire.packKey: 1, Wire.sketchKey: Wire.sketchFlag])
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
