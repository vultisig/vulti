// The network lab: an in-memory stand-in for tailcat and iroh between the
// harness's simulated devices (TailcatLab), offline, with what real networks
// do to Vulti: a slow relay, a phone on mobile data, a link that goes
// silent (a phone asleep, a relay that lost the other side), a connection
// cut part way, a device with no network at all. Plus a local "host" that
// accepts and never answers: Wi-Fi that keeps devices from talking to each
// other. NetLabTest drives the real engines over it.
import Foundation
import Network

final class NetLab: TailcatLab, @unchecked Sendable {
    /// How bytes go between two devices, each way.
    struct Path: Sendable {
        /// One way, seconds.
        var latency: Double = 0.02
        var bytesPerSecond: Double = 8_000_000
        /// Dials get no answer (and wait out their timeout, as a real one does).
        var down = false
        /// Dials connect, and then nothing arrives either way: a relay that lost the other side.
        var silent = false
        /// Each connection fails once this many bytes have gone over it, either way.
        var cutAfter: Int? = nil

        static let wifi = Path()
        /// A phone on mobile data through a far relay.
        static let mobile = Path(latency: 0.09, bytesPerSecond: 1_000_000)
        /// A poor hotel or plane network.
        static let poor = Path(latency: 0.3, bytesPerSecond: 150_000)
    }

    private let lock = NSLock()
    private var names: [ObjectIdentifier: String] = [:]
    private var addresses: [String: (node: Weak<TailcatNode>, name: String)] = [:]
    private var paths: [String: Path] = [:]
    private var offline: Set<String> = []
    private var live: [(from: String, to: String, pipe: LabPipe)] = []
    private var sent: [String: Int] = [:]
    private(set) var dials: [(from: String, to: String, port: UInt16, ok: Bool)] = []
    var standard = Path()

    /// A node for device `name`, on this lab's network.
    func node(_ name: String) -> TailcatNode {
        let n = TailcatNode(secrets: MemorySecrets(), lab: self)
        lock.withLock { names[ObjectIdentifier(n)] = name }
        return n
    }

    /// How bytes go between `a` and `b` (both ways).
    func set(_ a: String, _ b: String, _ p: Path) { lock.withLock { paths["\(a)>\(b)"] = p; paths["\(b)>\(a)"] = p } }
    func path(_ a: String, _ b: String) -> Path { lock.withLock { paths["\(a)>\(b)"] ?? standard } }

    /// `name` has no network: no address, no dial gets to it, and its live connections go silent.
    func goOffline(_ name: String) {
        let pipes: [LabPipe] = lock.withLock {
            offline.insert(name)
            return live.filter { $0.from == name || $0.to == name }.map(\.pipe)
        }
        pipes.forEach { $0.stall() }
    }
    func goOnline(_ name: String) { _ = lock.withLock { offline.remove(name) } }

    /// `name`'s app is closed without a word: its connections go silent, and
    /// the other ends are never told, whatever `name` closes later.
    func vanish(_ name: String) {
        let pipes: [LabPipe] = lock.withLock { live.filter { $0.from == name || $0.to == name }.map(\.pipe) }
        pipes.forEach { $0.stall(untold: true) }
    }

    /// Fails every live connection of `name` at once (both ends see it closed).
    func cut(_ name: String) {
        let pipes: [LabPipe] = lock.withLock { live.filter { $0.from == name || $0.to == name }.map(\.pipe) }
        pipes.forEach { $0.close() }
    }

    /// Bytes `a` has sent to `b` so far, over every connection.
    func bytes(_ a: String, _ b: String) -> Int { lock.withLock { sent["\(a)>\(b)"] ?? 0 } }
    func resetCounts() { lock.withLock { sent = [:]; dials = [] } }
    func count(_ a: String, _ b: String, _ n: Int) { lock.withLock { sent["\(a)>\(b)", default: 0] += n } }

    // MARK: TailcatLab

    func join(_ node: TailcatNode) -> String? {
        lock.withLock {
            guard let name = names[ObjectIdentifier(node)], !offline.contains(name) else { return nil }
            let a = "tclab-" + name.replacingOccurrences(of: " ", with: "-").lowercased()
            addresses[a] = (Weak(node), name)
            return a
        }
    }

    func leave(_ node: TailcatNode) {
        lock.withLock { addresses = addresses.filter { $0.value.node.value !== node } }
    }

    func dial(from node: TailcatNode, to address: String, port: UInt16, timeout: Double) async throws -> FramedConnection {
        let (me, target, targetName, isOffline) = lock.withLock { () -> (String, TailcatNode?, String?, Bool) in
            let me = names[ObjectIdentifier(node)] ?? "?"
            let t = addresses[address]
            return (me, t?.node.value, t?.name, offline.contains(me) || t.map { offline.contains($0.name) } ?? true)
        }
        let p = targetName.map { path(me, $0) } ?? standard
        guard let target, let targetName, !isOffline, !p.down else {
            // No answer: a real dial waits until its timeout.
            try await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
            lock.withLock { dials.append((me, targetName ?? address, port, false)) }
            throw ProtocolError.noHub
        }
        // The handshake: a round trip.
        try await Task.sleep(nanoseconds: UInt64(2 * p.latency * 1_000_000_000))
        let pipe = LabPipe(lab: self, a: me, b: targetName, path: p)
        lock.withLock {
            dials.append((me, targetName, port, true))
            live.removeAll { $0.pipe.isClosed }
            live.append((me, targetName, pipe))
        }
        if !p.silent { target.labAccepted(FramedConnection(stream: pipe.end(1)), port: port) }
        return FramedConnection(stream: pipe.end(0))
    }
}

/// One connection: two ends, each way a queue that delivers after the
/// path's latency at its bandwidth.
final class LabPipe: @unchecked Sendable {
    private weak var lab: NetLab?
    let names: [String]
    private let path: Path
    typealias Path = NetLab.Path
    private let lock = NSLock()
    private var buffers = [Data(), Data()]
    /// The side that will get nothing more: its peer closed, or the pipe did.
    private var ended = [false, false]
    private var waiting: [(count: Int, done: OneShot<Data>)?] = [nil, nil]
    private var busyUntil = [Date.distantPast, Date.distantPast]
    private var passed = 0
    private var stalled = false
    private(set) var isClosed = false
    private let queues = [DispatchQueue(label: "lab.0"), DispatchQueue(label: "lab.1")]

    init(lab: NetLab, a: String, b: String, path: Path) {
        self.lab = lab
        names = [a, b]
        self.path = path
        stalled = path.silent
    }

    func end(_ side: Int) -> LabStream { LabStream(pipe: self, side: side) }

    /// Nothing more arrives either way, and nothing says so: the other side just went quiet.
    func stall(untold: Bool = false) { lock.withLock { stalled = true; if untold { self.untold = true } } }

    /// Stalled for good: a side that closes ends only its own end.
    private var untold = false
    private var shut = [false, false]
    func isShut(_ side: Int) -> Bool { lock.withLock { isClosed || shut[side] } }

    func close(_ side: Int) {
        let (all, mine): (Bool, OneShot<Data>?) = lock.withLock {
            guard untold, !isClosed else { return (true, nil) }
            shut[side] = true
            ended[side] = true
            defer { waiting[side] = nil }
            return (false, waiting[side]?.done)
        }
        if all { close() } else { mine?.fail(ProtocolError.unexpected("lab: closed")) }
    }

    func close() {
        let toFail: [OneShot<Data>] = lock.withLock {
            isClosed = true
            ended = [true, true]
            let w = waiting.compactMap { $0?.done }
            waiting = [nil, nil]
            return w
        }
        toFail.forEach { $0.fail(ProtocolError.unexpected("lab: closed")) }
    }

    /// `side` sends `data`: it reaches the other side after the path's time.
    func send(from side: Int, _ data: Data, final: Bool) {
        let to = 1 - side
        let (arrival, quiet): (Date, Bool) = lock.withLock {
            let start = max(Date(), busyUntil[side])
            busyUntil[side] = start.addingTimeInterval(Double(data.count) / path.bytesPerSecond)
            return (busyUntil[side].addingTimeInterval(path.latency), stalled || isClosed)
        }
        if quiet { return }
        queues[side].asyncAfter(deadline: .now() + max(0, arrival.timeIntervalSinceNow)) { [self] in
            deliver(data, to: to, from: side, final: final)
        }
    }

    private func deliver(_ data: Data, to: Int, from: Int, final: Bool) {
        var cut = false
        var data = data
        let ready: (OneShot<Data>, Data)? = lock.withLock {
            guard !stalled, !isClosed else { return nil }
            if let limit = path.cutAfter, passed + data.count >= limit {
                data = data.prefix(max(0, limit - passed))
                cut = true
            }
            passed += data.count
            buffers[to].append(data)
            if final { ended[to] = true }
            return take(to)
        }
        lab?.count(names[from], names[to], data.count)
        if let (done, d) = ready { done.resolve(d) }
        if cut { close() } else if final, let w = lock.withLock({ () -> OneShot<Data>? in defer { waiting[to] = nil }; return waiting[to]?.done }) {
            w.fail(ProtocolError.unexpected("lab: ended"))
        }
    }

    /// A waiting read on `side` that can now be served (lock held).
    private func take(_ side: Int) -> (OneShot<Data>, Data)? {
        guard let w = waiting[side], buffers[side].count >= w.count else { return nil }
        let d = buffers[side].prefix(w.count)
        buffers[side] = Data(buffers[side].dropFirst(w.count))
        waiting[side] = nil
        return (w.done, Data(d))
    }

    func read(_ side: Int, _ count: Int) async throws -> Data {
        let done = OneShot<Data>()
        let now: Data? = try lock.withLock {
            if buffers[side].count >= count {
                let d = buffers[side].prefix(count)
                buffers[side] = Data(buffers[side].dropFirst(count))
                return Data(d)
            }
            if ended[side] { throw ProtocolError.unexpected("lab: closed") }
            waiting[side] = (count, done)
            return nil
        }
        if let now { return now }
        return try await withTaskCancellationHandler {
            try await done.wait()
        } onCancel: {
            done.fail(CancellationError())
        }
    }
}

/// One end of a `LabPipe`, as a tailcat connection through a relay.
final class LabStream: ByteStream, @unchecked Sendable {
    let pipe: LabPipe
    let side: Int
    init(pipe: LabPipe, side: Int) { self.pipe = pipe; self.side = side }
    let viaTailcat = true
    var direct: Bool? { false }
    func start(timeout: Double) async throws {}
    func write(_ data: Data, final: Bool, completion: @escaping @Sendable (Error?) -> Void) {
        if pipe.isShut(side) { completion(ProtocolError.unexpected("lab: closed")); return }
        pipe.send(from: side, data, final: final)
        completion(nil)
    }
    func read(_ count: Int) async throws -> Data { try await pipe.read(side, count) }
    func cancel() { pipe.close(side) }
}

/// A host on the local network that takes the connection and never says a
/// word: Wi-Fi with client isolation, a captive portal, a firewall.
final class BlackHole: @unchecked Sendable {
    private let listener: NWListener
    private let lock = NSLock()
    private var held: [NWConnection] = []
    private let queue = DispatchQueue(label: "lab.blackhole")
    init() throws {
        let params = NWParameters.tcp
        params.requiredInterfaceType = .loopback
        listener = try NWListener(using: params)
    }
    func start() async throws -> UInt16 {
        let ready = OneShot<UInt16>()
        listener.newConnectionHandler = { [weak self] c in
            guard let self else { return }
            self.lock.withLock { self.held.append(c) }
            c.start(queue: self.queue)
        }
        listener.stateUpdateHandler = { [listener] s in
            switch s {
            case .ready: ready.resolve(listener.port?.rawValue ?? 0)
            case .failed(let e): ready.fail(e)
            default: break
            }
        }
        listener.start(queue: queue)
        return try await ready.wait()
    }
    func stop() {
        listener.cancel()
        lock.withLock { held.forEach { $0.cancel() }; held = [] }
    }
}
