// A watch as a co-signer (docs/APP-PROTOCOL.md "A watch and its phone"):
// what the watch app runs, with no screen and no radio of its own, so the
// harness runs it too.
import Foundation

final class CosignWatch: @unchecked Sendable {
    /// The watch app's side of it.
    struct Hooks: Sendable {
        /// "Be a co-signer for <phone>?": the name it takes, or nil for Cancel.
        let ask: @Sendable (_ host: String) async -> String?
        /// Joined (nil), or why not.
        let joined: @Sendable (Error?) -> Void
        /// A session with the phone opened or ended, or what it keeps changed.
        let changed: @Sendable () -> Void
        let event: @Sendable (CosignerServe.Event) -> Void
        /// Vulti is on the watch's screen.
        let foreground: @Sendable () -> Bool
    }

    private struct Conditions: CosignConditions {
        let front: @Sendable () -> Bool
        let radio: NearRadio
        var foreground: Bool { front() }
        func near(_ ch: SecureChannel, asker: UInt8) async -> String? { await NearCheck.run(ch, radio: radio) }
    }

    let store: CosignerStore
    private let link: WatchLink
    private let identity: @Sendable () -> IdentityKeyProvider?
    private let radio: NearRadio
    private let hooks: Hooks
    private let lock = NSLock()
    private var session: SecureChannel?
    private var joining = false
    /// The vaults `stop` was called for, in order: a session still opening
    /// then is not in `session` yet, and must say so itself.
    private var stopped: [Data] = []
    /// The first session after joining tries the nearby check once, so that
    /// both devices ask for the radios' permissions now and not at an unlock.
    private var tryRadios = false

    init(link: WatchLink, identity: @escaping @Sendable () -> IdentityKeyProvider?, store: CosignerStore,
         radio: NearRadio, hooks: Hooks) {
        self.link = link; self.identity = identity; self.store = store; self.radio = radio; self.hooks = hooks
        link.onOffer { [weak self] text, from in
            guard let self else { return }
            Task.detached { await self.offered(text, from: from) }
        }
    }

    /// The phone is there: a session with it is open.
    var connected: Bool { lock.withLock { session.map { $0.mailbox.failed == nil } ?? false } }

    private func offered(_ text: String, from host: String) async {
        let qr = (try? splitQr(text: text))?.qr ?? text
        guard let info = try? readOffer(qr: qr), let identity = identity() else { return }
        switch info.purpose {
        case .cosign: await join(text, from: host, identity)
        case .sync: await serve(qr, info, identity)
        default: Log.net("watch: an offer for something else")
        }
    }

    private func join(_ text: String, from host: String, _ identity: IdentityKeyProvider) async {
        guard lock.withLock({ joining ? false : { joining = true; return true }() }) else { return }
        defer { lock.withLock { joining = false } }
        // Nothing is answered before the user says so.
        guard let name = await hooks.ask(host) else { link.declined(); return }
        do {
            _ = try await CosignJoin.run(qr: text, identity: identity, name: name, store: store,
                                         connect: { [link] in try await link.connect(sid: $0, response: $1, complete: $2) })
            lock.withLock { tryRadios = true }
            hooks.joined(nil)
        } catch {
            Log.net("watch: not joined: \(error)")
            hooks.joined(error)
        }
        hooks.changed()
    }

    private func serve(_ qr: String, _ info: OfferInfo, _ identity: IdentityKeyProvider) async {
        let before = lock.withLock { stopped.count }
        // Only a phone whose vault it helps, pinned: the code names it.
        guard let state = store.all().first(where: { $0.owners.holds(info.identity) }),
              let responder = try? SessionResponder(qr: qr, identity: identity, allowedPeers: Array(state.owners.values)) else { return }
        do {
            let ch = try await link.connect(sid: info.sessionId, response: responder.response(),
                                            complete: { try responder.complete(finishMessage: $0) })
            guard let asker = state.owners.first(where: { $0.value == ch.session.peerIdentity() })?.key else { ch.close(); return }
            // Stopped while this session was opening: `stop` had no session to tell the phone on.
            let (old, left) = lock.withLock { () -> (SecureChannel?, Bool) in
                if stopped.dropFirst(before).contains(state.vaultKey) { return (nil, true) }
                defer { session = ch }
                return (session, false)
            }
            if left { Self.sayLeft(ch); return }
            old?.close()
            hooks.changed()
            let conditions = Conditions(front: hooks.foreground, radio: radio)
            if lock.withLock({ () -> Bool in defer { tryRadios = false }; return tryRadios }) {
                _ = await conditions.near(ch, asker: asker)
            }
            await CosignerServe.run(ch, vaultKey: state.vaultKey, asker: asker, store: store, conditions: conditions, event: hooks.event)
            lock.withLock { if session === ch { session = nil } }
            hooks.changed()
        } catch {
            Log.net("watch: no session: \(error)")
        }
    }

    /// Stop being a co-signer: the share goes, then the phone is told, if it is there
    /// (or its session is just opening).
    func stop(vaultKey: Data) {
        store.remove(vaultKey: vaultKey)
        let ch = lock.withLock { () -> SecureChannel? in
            stopped.append(vaultKey)
            defer { session = nil }
            return session
        }
        if let ch { Self.sayLeft(ch) }
        hooks.changed()
    }

    private static func sayLeft(_ ch: SecureChannel) {
        try? ch.send(["t": "cosign_left"])
        ch.closeSoon()
    }

    /// The app left the screen: it answers nothing from the background.
    func close() {
        lock.withLock { () -> SecureChannel? in defer { session = nil }; return session }?.close()
        link.closeAll()
    }
}
