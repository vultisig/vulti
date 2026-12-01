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
    var guest: AutoSyncGuest?
    var browser: AutoSyncBrowser?
    /// Dials the other devices' tailcat addresses (before, and as well as, browsing).
    var dialer: AutoSyncDialer?

    /// A QR session is hosted here: automatic connections wait.
    var qrShowing: Bool {
        get { lock.withLock { _qrShowing } }
        set {
            let h: AutoSyncHost? = lock.withLock { _qrShowing = newValue; return _host }
            h?.paused = newValue
        }
    }

    /// The main vault, unlocked here (not the decoy): automatic links.
    var unlocked: UnlockedDevice? {
        get { lock.withLock { _unlocked } }
        set { lock.withLock { _unlocked = newValue } }
    }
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
        let guest = AutoSyncGuest(context: {
            guard !state.qrShowing else { return nil }
            return AutoSyncContext(identity: identity, name: name, main: main, ownKey: ownKey, unlocked: state.unlocked,
                                   tailcat: node?.address)
        }, events: { [weak self] e in
            Task { @MainActor in self?.autoSynced(e) }
        })
        // A host busy with a QR session (or this device showing one) is
        // tried again every 5 s while it stays visible.
        var browserRef: AutoSyncBrowser?
        let browser = AutoSyncBrowser { endpoint in
            Task.detached {
                while let wait = await guest.connect(endpoint) {
                    try? await Task.sleep(nanoseconds: wait * 1_000_000_000)
                    guard let b = browserRef, b.isVisible(endpoint), state.guest === guest else { return }
                }
            }
        }
        browserRef = browser
        state.guest = guest
        state.browser = browser
        // Over tailcat first: a dial to each kept address now, then every 60 s.
        if let node {
            let dialer = AutoSyncDialer(node: node, guest: guest, main: main, connected: { id in
                state.unlocked?.isLinked(to: id) == true || state.host?.hasSession(with: id) == true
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
        autoSync.dialer?.stop()
        autoSync.dialer = nil
        autoSync.browser?.stop()
        autoSync.browser = nil
        autoSync.guest?.closeAll()
        autoSync.guest = nil
    }

    /// The vault is unlocked: host, and connect again as an unlocked device.
    func unlockedForAutoSync(_ d: UnlockedDevice, _ stored: StoredVault) {
        guard let identity else { return }
        autoSync.unlocked = !stored.isDecoy && store.isMain(stored.vault) ? d : nil
        do {
            let host = try AutoSyncHost(device: d, identity: identity, from: platform.deviceName)
            host.paused = autoSync.qrShowing
            autoSync.host = host
            Task {
                do { _ = try await host.start() } catch { Log.net("auto: host: \(error)") }
            }
        } catch {
            Log.net("auto: host: \(error)")
        }
        if autoSync.browser != nil || isMac { startAutoSync() }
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
        if autoSync.browser == nil { startAutoSync() }
        remindAboutInbox()
    }

    /// What a guest session reported: only the usual lines change.
    private func autoSynced(_ e: AutoSyncGuest.Event) {
        switch e {
        case .synced:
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
        case .linked:
            break // the device's state says "Linked to <name>"
        }
    }
}
