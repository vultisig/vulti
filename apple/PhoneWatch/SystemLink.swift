// WatchConnectivity under `WatchLink` (docs/APP-PROTOCOL.md "A watch and
// its phone"): built into the iPhone app and the watch app. It carries
// sealed sessions and offers; it can go over Wi-Fi or iCloud as well as
// Bluetooth, so that a message arrives says nothing about being near.
import Foundation
import WatchConnectivity

final class SystemLink: NSObject, MessageLink, WCSessionDelegate, @unchecked Sendable {
    /// WatchConnectivity takes 65,536 bytes a message.
    let maxMessage = 60_000
    private(set) var link: WatchLink!
    private let lock = NSLock()
    private var hook: (@Sendable () -> Void)?

    override init() {
        super.init()
        link = WatchLink(self)
    }

    /// `changed`: the other app came within reach or left it, or (iPhone)
    /// the watch app was installed or removed.
    func activate(changed: @escaping @Sendable () -> Void) {
        guard WCSession.isSupported() else { return }
        lock.withLock { hook = changed }
        WCSession.default.delegate = self
        WCSession.default.activate()
    }

    /// The other app is running and takes messages now.
    var reachable: Bool {
        WCSession.isSupported() && WCSession.default.activationState == .activated && WCSession.default.isReachable
    }

    #if os(iOS)
    var hasWatchApp: Bool {
        guard WCSession.isSupported() else { return false }
        let s = WCSession.default
        return s.activationState == .activated && s.isPaired && s.isWatchAppInstalled
    }
    /// A watch is paired, with Vulti on it or not.
    var hasWatch: Bool {
        WCSession.isSupported() && WCSession.default.activationState == .activated && WCSession.default.isPaired
    }
    #endif

    func send(_ message: Data) async throws {
        guard reachable else { throw ProtocolError.closed }
        let done = OneShot<Void>()
        // Called back on a queue of its own: one answer, an error or none at all.
        WCSession.default.sendMessageData(message, replyHandler: { _ in done.resolve(()) }, errorHandler: { done.fail($0) })
        try await withTimeout(10) { try await done.wait() }
    }

    private func changed() { lock.withLock { hook }?() }

    // MARK: WCSessionDelegate

    func session(_ session: WCSession, activationDidCompleteWith state: WCSessionActivationState, error: Error?) {
        if let error { Log.net("watch link: \(error)") }
        changed()
    }

    func sessionReachabilityDidChange(_ session: WCSession) { changed() }

    func session(_ session: WCSession, didReceiveMessageData data: Data, replyHandler: @escaping (Data) -> Void) {
        // In order: the system calls this one message at a time.
        link.received(data)
        replyHandler(Data())
    }

    #if os(iOS)
    func sessionWatchStateDidChange(_ session: WCSession) { changed() }
    func sessionDidBecomeInactive(_ session: WCSession) { changed() }
    /// Another watch was switched to.
    func sessionDidDeactivate(_ session: WCSession) { WCSession.default.activate() }
    #endif
}
