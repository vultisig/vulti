// Automatic sync in the app model (docs/APP-PROTOCOL.md "Automatic sync (no
// QR)"). While a vault is unlocked this device hosts (Mac: whether or not
// the window is shown; iPhone: the vault locks when the app goes to the
// background). While the app is in the foreground and the device has a main
// vault or a membership it browses for hosts and connects to each once per
// appearance. No prompt, sound or notification for any of it: the usual
// "Linked" / "Synced <time>" lines and a member's "Updated <time>" only.
import Foundation
import Network

/// What the engines read off the main actor.
final class AutoSyncState: @unchecked Sendable {
    private let lock = NSLock()
    private var _qrShowing = false
    private var _unlocked: UnlockedDevice?
    var host: AutoSyncHost? {
        get { lock.withLock { _host } }
        set { lock.withLock { _host = newValue } }
    }
    private var _host: AutoSyncHost?
    /// While locked, in the foreground, with a main vault and its kept
    /// roster: this device hosts for its other locked devices.
    var lockedHost: LockedSyncHost? {
        get { lock.withLock { _lockedHost } }
        set { lock.withLock { _lockedHost = newValue } }
    }
    private var _lockedHost: LockedSyncHost?
    var guest: AutoSyncGuest?
    var browser: AutoSyncBrowser?
    /// Dials the other devices' tailcat addresses (3 s after browsing starts, and as well as it).
    var dialer: AutoSyncDialer?

    /// A QR session is hosted here: automatic connections wait.
    var qrShowing: Bool {
        get { lock.withLock { _qrShowing } }
        set {
            let (h, l): (AutoSyncHost?, LockedSyncHost?) = lock.withLock { _qrShowing = newValue; return (_host, _lockedHost) }
            h?.paused = newValue
            l?.paused = newValue
        }
    }

    /// Restarts in a row after a listener or the browser failed, with no
    /// sync between: the first few come quickly, later ones once a minute.
    var restarts: Int {
        get { lock.withLock { _restarts } }
        set { lock.withLock { _restarts = newValue } }
    }
    private var _restarts = 0

    /// The wait before the next restart, counting it.
    func restartWait() -> UInt64 {
        lock.withLock {
            _restarts += 1
            return _restarts <= 3 ? 5 : 60
        }
    }

    /// The main vault, unlocked here (not the decoy): automatic links.
    var unlocked: UnlockedDevice? {
        get { lock.withLock { _unlocked } }
        set { lock.withLock { _unlocked = newValue } }
    }
}

/// The endpoints a connect loop is running for: one loop each.
final class EndpointLoops: @unchecked Sendable {
    private let lock = NSLock()
    private var active: Set<String> = []
    func begin(_ key: String) -> Bool { lock.withLock { active.insert(key).inserted } }
    func end(_ key: String) { lock.withLock { _ = active.remove(key) } }
}

extension AppModel {
    /// Browse while the app is in the foreground and there is something to
    /// sync: a main vault, or a membership. Starts again from scratch (each
    /// host is connected to once more, in this device's current role).
    func startAutoSync() {
        stopAutoSync()
        guard canGet, let identity, let quickKey, let ownKey = try? quickKey.publicKey() else { return }
        let state = autoSync
        let main = store.main
        let name = platform.deviceName
        let node = TailcatNode.shared
        let blobs = store.blobs
        // Locked (no host of an unlocked vault, real or decoy): host for the
        // vault's other locked devices (docs/APP-PROTOCOL.md "Two locked devices").
        if state.host == nil, LockedSyncHost.canHost(main) {
            do {
                let lh = try LockedSyncHost(identity: identity, main: main, blobs: blobs, noteKey: ownKey, name: name,
                                            changed: { [weak self] in Task { @MainActor in self?.refreshUnsynced() } })
                lh.paused = state.qrShowing
                // Its listener failed: hosting and browsing start again.
                lh.onFailed = { [weak self, weak lh] in
                    Task { @MainActor in
                        try? await Task.sleep(nanoseconds: state.restartWait() * 1_000_000_000)
                        guard let self, let lh, state.lockedHost === lh else { return }
                        self.startAutoSync()
                    }
                }
                state.lockedHost = lh
                Task {
                    do { _ = try await lh.start() } catch { Log.net("auto: locked host: \(error)") }
                }
            } catch {
                Log.net("auto: locked host: \(error)")
            }
        }
        let guest = AutoSyncGuest(context: {
            guard !state.qrShowing else { return nil }
            let locked = state.unlocked == nil ? state.lockedHost : nil
            return AutoSyncContext(identity: identity, name: name, main: main, ownKey: ownKey, unlocked: state.unlocked,
                                   tailcat: node?.address, tailcatAt: node?.addressAt ?? 0, blobs: blobs,
                                   memberBlobs: blobs.member,
                                   lockedSession: locked.map { lh in { id in lh.hasSession(with: id) } })
        }, events: { [weak self] e in
            Task { @MainActor in self?.autoSynced(e) }
        })
        // A host busy with a QR session (or this device showing one) is
        // tried again every 5 s while it stays visible; one that keeps
        // failing, less and less often, up to once a minute. One of this
        // device's own hosts is looked at again every 30 s, so a session
        // that dropped comes back by itself.
        var browserRef: AutoSyncBrowser?
        let loops = EndpointLoops()
        // An ask to scan this device has open goes to each host that appears, by a scan-only connection.
        CodePieces.shared.useScanDial({ m, endpoint in
            Task.detached {
                await ScanDial.send(m, over: FramedConnection(endpoint: endpoint), identity: identity,
                                    pinned: ScanDial.peers(main, identity: identity))
            }
        }, hosts: { state.browser?.hosts ?? [] })
        let browser = AutoSyncBrowser { endpoint in
            CodePieces.shared.scanHostAppeared(endpoint)
            Task.detached {
                // Already looked after (the browser named it again, for a member's ask): one try now, no second loop.
                guard loops.begin("\(endpoint)") else { _ = await guest.connect(endpoint); return }
                defer { loops.end("\(endpoint)") }
                var fails = 0
                while let wait = await guest.connect(endpoint) {
                    let short = wait == AutoSyncGuest.retryShort
                    let secs = short ? min(wait << UInt64(min(fails, 4)), 60) : wait
                    fails = short ? fails + 1 : 0
                    try? await Task.sleep(nanoseconds: secs * 1_000_000_000)
                    guard let b = browserRef, b.isVisible(endpoint), state.guest === guest else { return }
                }
            }
        }
        browserRef = browser
        // Browsing failed: it starts again (a failed browser finds nothing more).
        browser.onFailed = { [weak self, weak browser] in
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: state.restartWait() * 1_000_000_000)
                guard let self, let browser, state.browser === browser else { return }
                self.startAutoSync()
            }
        }
        state.guest = guest
        state.browser = browser
        // The local network first: a tailcat dial to each kept address 3 s later, then every 60 s.
        if let node {
            let dialer = AutoSyncDialer(node: node, guest: guest, main: main, connected: { id in
                state.unlocked?.isLinked(to: id) == true || state.host?.hasSession(with: id) == true
                    || state.lockedHost?.hasSession(with: id) == true
            })
            state.dialer = dialer
            Task.detached {
                // The address goes in `sync_hello`: wait for the server's start
                // (at once when running; nothing is held up without it).
                await node.start()
                guard state.dialer === dialer else { return }
                dialer.start()
            }
        }
        browser.start()
    }

    /// The app went to the background: no browsing, every guest session
    /// ends with `bye`.
    func stopAutoSync() {
        stopLockedHost()
        autoSync.dialer?.stop()
        autoSync.dialer = nil
        autoSync.browser?.stop()
        autoSync.browser = nil
        autoSync.guest?.closeAll()
        autoSync.guest = nil
    }

    /// Stops hosting as a locked device (`bye` on every session).
    private func stopLockedHost() {
        autoSync.lockedHost?.stop()
        autoSync.lockedHost = nil
    }

    /// The vault is unlocked: host, and connect again as an unlocked device.
    func unlockedForAutoSync(_ d: UnlockedDevice, _ stored: StoredVault) {
        stopLockedHost()
        guard let identity else { return }
        autoSync.unlocked = !stored.isDecoy && store.isMain(stored.vault) ? d : nil
        hostUnlocked(d, identity)
        if autoSync.browser != nil || isMac { startAutoSync() }
    }

    /// Hosts for the unlocked vault; when its listener fails, another takes its place.
    private func hostUnlocked(_ d: UnlockedDevice, _ identity: IdentityKeyProvider) {
        let state = autoSync
        do {
            let host = try AutoSyncHost(device: d, identity: identity, from: platform.deviceName)
            host.paused = state.qrShowing
            host.onFailed = { [weak self, weak host] in
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: state.restartWait() * 1_000_000_000)
                    guard let self, let host, state.host === host else { return }
                    host.stop()
                    state.host = nil
                    self.hostUnlocked(d, identity)
                }
            }
            state.host = host
            Task {
                do { _ = try await host.start() } catch { Log.net("auto: host: \(error)") }
            }
        } catch {
            Log.net("auto: host: \(error)")
        }
    }

    /// Locking: stop advertising (`bye` on every session), and connect again
    /// as a locked device.
    func lockedForAutoSync() {
        autoSync.host?.stop()
        autoSync.host = nil
        let wasBrowsing = autoSync.browser != nil
        autoSync.unlocked = nil
        if wasBrowsing { startAutoSync() }
    }

    /// iPhone: the app is in the foreground again.
    func cameToForeground() {
        cosignFront = true
        watchReach()
        // A package the AutoFill extension accepted meanwhile: the files it no longer names go.
        MemberOps.prune(member: store.member, blobs: store.memberBlobs)
        if autoSync.browser == nil { startAutoSync() }
        sendCodesOut()
        remindAboutInbox()
    }

    /// What a guest session reported: only the usual lines change.
    private func autoSynced(_ e: AutoSyncGuest.Event) {
        switch e {
        case .route(let how):
            lockedSyncRoute = how
        case .synced:
            autoSync.restarts = 0
            lockedSync = Date()
            remindAboutInbox() // the host took the inbox
            refreshUnsynced()  // and the notes went with it: the label follows
        case .updated:
            refreshUnsynced()  // the owner took this member's saves
            memberUpdated = store.member.lastUpdated()
            membership = store.member.membership()
        case .removed:
            Task { await quick?.eraseShared() }
            membership = nil
            sharedSites = nil
            memberUpdated = nil
            hasMain = store.hasMain
            notice = ShareError.removed.errorDescription
            refreshUnsynced()
            if !canGet { stopAutoSync() }
        case .inbox:
            autoSync.restarts = 0 // a session with another locked device is a working one
            refreshUnsynced() // copies kept here, or gone as done
        case .linked:
            break // the device's state says "Linked to <name>"
        }
    }
}
