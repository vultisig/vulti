// The link (docs/APP-PROTOCOL.md v2, "The link stays open"): after an
// unlock both devices keep the session open and keep their logs identical
// with `summary` / `delta` / `changed`, `ping` every 20 s of silence, lost
// after 50 s without anything received, and `bye` on lock.
import Foundation

final class Link: @unchecked Sendable {
    struct Timing: Sendable {
        /// Send `ping` after this long without sending anything.
        var ping: TimeInterval = 20
        /// Treat the link as lost after this long without receiving anything.
        var lost: TimeInterval = 50
        /// How often the timers are checked.
        var tick: TimeInterval = 1
    }

    enum End: Equatable, Sendable {
        /// The other device locked (`bye`).
        case bye
        /// Connection dropped or 50 s of silence.
        case lost
        /// The other device sent `error`, or a message failed to verify.
        case failed(String)
        /// This device closed it (`close()`).
        case closed
    }

    let channel: SecureChannel
    let session: VaultSession
    let peerId: UInt8
    let peerName: String
    private let timing: Timing
    private let lock = NSLock()
    private var ended = false
    private var tasks: [Task<Void, Never>] = []
    private var onSynced: (@Sendable (Date) -> Void)?
    private var onEnd: (@Sendable (End) -> Void)?

    /// Set before `start()`. `paused` stops this side's pings (tests only).
    var pausePings = false

    init(channel: SecureChannel, session: VaultSession, peerId: UInt8, peerName: String, timing: Timing = Timing()) {
        self.channel = channel
        self.session = session
        self.peerId = peerId
        self.peerName = peerName
        self.timing = timing
    }

    var isOpen: Bool { lock.lock(); defer { lock.unlock() }; return !ended }

    /// Starts the initial sync, the reader and the timers. `synced` is called
    /// after every applied delta; `end` exactly once.
    func start(synced: @escaping @Sendable (Date) -> Void, end: @escaping @Sendable (End) -> Void) {
        lock.lock()
        onSynced = synced
        onEnd = end
        lock.unlock()
        let reader = Task.detached { [weak self] in
            guard let self else { return }
            await self.readLoop()
        }
        let timers = Task.detached { [weak self] in
            guard let self else { return }
            await self.timerLoop()
        }
        lock.lock(); tasks = [reader, timers]; lock.unlock()
        Task.detached { [weak self] in
            guard let self else { return }
            await self.session.setOnLogChanged { [weak self] in self?.changed() }
            // Step 6: each side sends its summary straight away.
            do { try self.channel.send(["t": "summary", "summary": Wire.b64(try await self.session.summary())]) } catch {
                self.finish(.lost)
            }
        }
    }

    /// This device's log changed: tell the other side.
    func changed() {
        guard isOpen else { return }
        do { try channel.send(["t": "changed"]) } catch { finish(.lost) }
    }

    /// Lock on this device: `bye`, then close.
    func close() {
        guard isOpen else { return }
        try? channel.send(["t": "bye"])
        finish(.closed)
    }

    private func readLoop() async {
        while isOpen {
            let m: JSON
            do {
                m = try await channel.next { _ in true }
            } catch {
                switch error {
                case ProtocolError.remote(let why): finish(.failed(why))
                default: finish(.lost)
                }
                return
            }
            do {
                switch m.t {
                case "summary":
                    let d = try await session.delta(for: try m.bytes("summary"))
                    try channel.send(["t": "delta", "delta": Wire.b64(d)])
                case "delta":
                    try await session.receive(delta: try m.bytes("delta"))
                    let cb = lock.withLock { onSynced }
                    cb?(Date())
                case "changed":
                    try channel.send(["t": "summary", "summary": Wire.b64(try await session.summary())])
                case "bye":
                    finish(.bye)
                    return
                default:
                    break // `ping` and unknown types: nothing to do
                }
            } catch {
                Log.net("link: \(m.t) failed: \(error)")
                channel.fail("could not process \(m.t)")
                finish(.failed((error as? LocalizedError)?.errorDescription ?? "\(error)"))
                return
            }
        }
    }

    private func timerLoop() async {
        while isOpen {
            try? await Task.sleep(nanoseconds: UInt64(timing.tick * 1_000_000_000))
            guard isOpen else { return }
            let now = Date()
            if now.timeIntervalSince(channel.lastReceived) >= timing.lost {
                Log.net("link: nothing received for \(Int(timing.lost)) s")
                finish(.lost)
                return
            }
            if !pausePings, now.timeIntervalSince(channel.lastSent) >= timing.ping {
                do { try channel.send(["t": "ping"]) } catch { finish(.lost); return }
            }
        }
    }

    private func finish(_ why: End) {
        lock.lock()
        guard !ended else { lock.unlock(); return }
        ended = true
        let cb = onEnd
        let all = tasks
        onEnd = nil
        onSynced = nil
        lock.unlock()
        Task.detached { [session] in await session.setOnLogChanged(nil) }
        if why == .closed || why == .bye {
            channel.closeSoon() // let `bye` drain
        } else {
            channel.close()
        }
        all.forEach { $0.cancel() }
        cb?(why)
    }
}
