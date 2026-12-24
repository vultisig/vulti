// Automatic sync in the app model (docs/APP-PROTOCOL.md "Automatic sync (no
// QR)"). While a vault is unlocked this device hosts (Mac: whether or not
// the window is shown; iPhone: the vault locks when the app goes to the
// background). While the app is in the foreground and the device has a main
// vault or a membership it browses for hosts and connects to each once per
// appearance. No prompt, sound or notification for any of it: the usual
// "Linked" / "Synced <time>" lines and a member's "Updated <time>" only.
import Foundation
import Network

/// What the engines read off the main actor. One for the device, with
/// what it runs for each home (docs/APP-PROTOCOL.md "Sessions and asks, by
/// vault"): one listener (`door`), and behind it the unlocked vault's host
/// and each locked home's; one guest and one dialer per home, so there is
/// one session per pair and vault.
final class AutoSyncState: @unchecked Sendable {
    private let lock = NSLock()
    private var _qrShowing = false
    private var _unlocked: UnlockedDevice?
    private var _unlockedHome = 0
    /// The device's one listener, while anything hosts.
    var door: SyncDoor? {
        get { lock.withLock { _door } }
        set { lock.withLock { _door = newValue } }
    }
    private var _door: SyncDoor?
    /// The unlocked vault's host (real or decoy), a room behind the door.
    var host: AutoSyncHost? {
        get { lock.withLock { _host } }
        set { lock.withLock { _host = newValue } }
    }
    private var _host: AutoSyncHost?
    /// The home the open vault is in.
    var hostHome: Int {
        get { lock.withLock { _hostHome } }
        set { lock.withLock { _hostHome = newValue } }
    }
    private var _hostHome = 0
    /// While in the foreground, each home that is locked and has a vault
    /// and its kept roster hosts for that vault's other locked devices.
    private var _lockedHosts: [Int: LockedSyncHost] = [:]
    var lockedHosts: [Int: LockedSyncHost] {
        get { lock.withLock { _lockedHosts } }
        set { lock.withLock { _lockedHosts = newValue } }
    }
    func lockedHost(_ home: Int) -> LockedSyncHost? { lock.withLock { _lockedHosts[home] } }
    /// One guest and one dialer per home.
    private var _guests: [Int: AutoSyncGuest] = [:]
    var guests: [Int: AutoSyncGuest] {
        get { lock.withLock { _guests } }
        set { lock.withLock { _guests = newValue } }
    }
    private var _dialers: [Int: AutoSyncDialer] = [:]
    var dialers: [Int: AutoSyncDialer] {
        get { lock.withLock { _dialers } }
        set { lock.withLock { _dialers = newValue } }
    }
    var browser: AutoSyncBrowser?

    /// A QR session is hosted here: automatic connections wait.
    var qrShowing: Bool {
        get { lock.withLock { _qrShowing } }
        set {
            let (d, h, l): (SyncDoor?, AutoSyncHost?, [LockedSyncHost]) = lock.withLock {
                _qrShowing = newValue
                return (_door, _host, Array(_lockedHosts.values))
            }
            d?.paused = newValue
            h?.paused = newValue
            l.forEach { $0.paused = newValue }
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

    /// A home's vault, unlocked here (not the decoy): automatic links.
    var unlocked: UnlockedDevice? { lock.withLock { _unlocked } }
    /// The same, if it is the vault of home `n`.
    func unlocked(in n: Int) -> UnlockedDevice? { lock.withLock { _unlockedHome == n ? _unlocked : nil } }
    func setUnlocked(_ d: UnlockedDevice?, home: Int) { lock.withLock { _unlocked = d; _unlockedHome = home } }
}

/// The endpoints a connect loop is running for: one loop each.
final class EndpointLoops: @unchecked Sendable {
    private let lock = NSLock()
    private var active: Set<String> = []
    func begin(_ key: String) -> Bool { lock.withLock { active.insert(key).inserted } }
    func end(_ key: String) { lock.withLock { _ = active.remove(key) } }
}

extension AppModel {
    /// The homes automatic sync runs for: every home with a vault or a
    /// membership, never one (+) made that holds nothing yet.
    private var syncHomes: [Home] {
        homes.all.filter { h in !homes.isNew(h) && (h.store.hasVault || h.store.member.membership() != nil) }
    }

    /// Browse while the app is in the foreground and there is something to
    /// sync: a vault, or a membership, in any home. Starts again from
    /// scratch (each host is connected to once more, in this device's
    /// current role). Each home has its own guest and dialer, so a peer
    /// that is in both vaults gets one session for each.
    func startAutoSync() {
        stopAutoSync()
        let all = syncHomes
        guard !all.isEmpty, let identity, let quickKey, let ownKey = try? quickKey.publicKey() else { return }
        let state = autoSync
        let name = platform.deviceName
        let node = TailcatNode.shared
        let front = home.number
        // Locked homes (the one with the open vault has its unlocked host):
        // each hosts for its vault's other locked devices
        // (docs/APP-PROTOCOL.md "Two locked devices"), behind the one door.
        var lockedHosts: [Int: LockedSyncHost] = [:]
        for h in all where !(state.host != nil && state.hostHome == h.number) && LockedSyncHost.canHost(h.main) {
            let n = h.number
            do {
                let lh = try LockedSyncHost(identity: identity, main: h.main, blobs: h.store.blobs, noteKey: ownKey, name: name,
                                            room: true,
                                            changed: { [weak self] in Task { @MainActor in self?.refreshUnsynced() } })
                lh.paused = state.qrShowing
                lockedHosts[n] = lh
            } catch {
                Log.net("auto: locked host: \(error)")
            }
        }
        state.lockedHosts = lockedHosts
        openDoor(identity)
        var guests: [Int: AutoSyncGuest] = [:]
        for h in all {
            let n = h.number, main = h.main, blobs = h.store.blobs
            guests[n] = AutoSyncGuest(context: {
                guard !state.qrShowing else { return nil }
                let unlocked = state.unlocked(in: n)
                let locked = unlocked == nil ? state.lockedHost(n) : nil
                return AutoSyncContext(identity: identity, name: name, main: main, ownKey: ownKey, unlocked: unlocked,
                                       tailcat: node?.address, tailcatAt: node?.addressAt ?? 0, blobs: blobs,
                                       memberBlobs: blobs.member,
                                       lockedSession: locked.map { lh in { id in lh.hasSession(with: id) } })
            }, events: { [weak self] e in
                Task { @MainActor in self?.autoSynced(e, home: n) }
            })
        }
        // A host busy with a QR session (or this device showing one) is
        // tried again every 5 s while it stays visible; one that keeps
        // failing, less and less often, up to once a minute. One of this
        // device's own hosts is looked at again every 30 s, so a session
        // that dropped comes back by itself.
        var browserRef: AutoSyncBrowser?
        let loops = EndpointLoops()
        // An ask to scan this device has open goes to each host that appears, by a scan-only connection,
        // pinned to the devices of the vault it is of.
        let homes = self.homes
        CodePieces.shared.useScanDial({ m, endpoint in
            // (A mark no home here holds is no vault's: nothing is sent for it.)
            let mark = (m["mark"] as? String) ?? ""
            guard let main = (mark.isEmpty ? homes.home(front) ?? homes.front : homes.home(mark: mark))?.main else { return }
            Task.detached {
                await ScanDial.send(m, over: FramedConnection(endpoint: endpoint), identity: identity,
                                    pinned: ScanDial.peers(main, identity: identity))
            }
        }, hosts: { state.browser?.hosts ?? [] })
        let browser = AutoSyncBrowser { endpoint in
            CodePieces.shared.scanHostAppeared(endpoint)
            // Once for each home: a host that is not of a home's vault is left at its offer.
            for (n, guest) in guests {
                Task.detached {
                    let key = "\(n) \(endpoint)"
                    // Already looked after (the browser named it again, for a member's ask): one try now, no second loop.
                    guard loops.begin(key) else { _ = await guest.connect(endpoint); return }
                    defer { loops.end(key) }
                    var fails = 0
                    while let wait = await guest.connect(endpoint) {
                        let short = wait == AutoSyncGuest.retryShort
                        let secs = short ? min(wait << UInt64(min(fails, 4)), 60) : wait
                        fails = short ? fails + 1 : 0
                        try? await Task.sleep(nanoseconds: secs * 1_000_000_000)
                        guard let b = browserRef, b.isVisible(endpoint), state.guests[n] === guest else { return }
                    }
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
        state.guests = guests
        state.browser = browser
        // The local network first: a tailcat dial to each kept address 3 s later, then every 60 s.
        if let node {
            var dialers: [Int: AutoSyncDialer] = [:]
            for h in all {
                guard let guest = guests[h.number] else { continue }
                let n = h.number
                dialers[n] = AutoSyncDialer(node: node, guest: guest, main: h.main, home: n, connected: { id in
                    state.unlocked(in: n)?.isLinked(to: id) == true
                        || (state.hostHome == n && state.host?.hasSession(with: id) == true)
                        || state.lockedHost(n)?.hasSession(with: id) == true
                })
            }
            state.dialers = dialers
            Task.detached {
                // The address goes in `sync_hello`: wait for the server's start
                // (at once when running; nothing is held up without it).
                await node.start()
                for (n, d) in dialers where state.dialers[n] === d { d.start() }
            }
        }
        browser.start()
    }

    /// The device's one listener: opened when there is something to host
    /// (the open vault, a locked home), with each as a room behind it;
    /// closed when there is nothing. When it fails, hosting starts again.
    private func openDoor(_ identity: IdentityKeyProvider) {
        let state = autoSync
        let rooms: [(Int, any SyncRoom)] = state.lockedHosts.map { ($0.key, $0.value as any SyncRoom) }
            + (state.host.map { [(state.hostHome, $0 as any SyncRoom)] } ?? [])
        guard !rooms.isEmpty else {
            state.door?.stop()
            state.door = nil
            return
        }
        if let door = state.door {
            for n in 0..<Homes.max { door.set(rooms.first { $0.0 == n }?.1, home: n) }
            return
        }
        do {
            let door = try SyncDoor(identity: identity)
            door.paused = state.qrShowing
            for (n, r) in rooms { door.set(r, home: n) }
            door.onFailed = { [weak self, weak door] in
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: state.restartWait() * 1_000_000_000)
                    guard let self, let door, state.door === door else { return }
                    door.stop()
                    state.door = nil
                    if state.browser != nil || self.isMac { self.startAutoSync() } else if let identity = self.identity { self.openDoor(identity) }
                }
            }
            state.door = door
            Task {
                do { _ = try await door.start() } catch { Log.net("auto: door: \(error)") }
            }
        } catch {
            Log.net("auto: door: \(error)")
        }
    }

    /// The app went to the background: no browsing, every guest session
    /// ends with `bye`.
    func stopAutoSync() {
        stopLockedHosts()
        for d in autoSync.dialers.values { d.stop() }
        autoSync.dialers = [:]
        autoSync.browser?.stop()
        autoSync.browser = nil
        // For good: `startAutoSync` makes new guests, and a connect of an old one that is still under way keeps no session.
        for g in autoSync.guests.values { g.end() }
        autoSync.guests = [:]
    }

    /// Stops hosting as a locked device (`bye` on every session); the door
    /// stays only for an open vault.
    private func stopLockedHosts() {
        for h in autoSync.lockedHosts.values { h.stop() }
        autoSync.lockedHosts = [:]
        if let identity { openDoor(identity) } else { autoSync.door?.stop(); autoSync.door = nil }
    }

    /// The vault is unlocked: host, and connect again as an unlocked device.
    func unlockedForAutoSync(_ d: UnlockedDevice, _ stored: StoredVault) {
        stopLockedHosts()
        guard let identity else { return }
        autoSync.setUnlocked(!stored.isDecoy && store.isVault(stored.vault) ? d : nil, home: home.number)
        hostUnlocked(d, identity)
        if autoSync.browser != nil || isMac { startAutoSync() }
    }

    /// Hosts for the unlocked vault, behind the door.
    private func hostUnlocked(_ d: UnlockedDevice, _ identity: IdentityKeyProvider) {
        let state = autoSync
        do {
            let host = try AutoSyncHost(device: d, identity: identity, from: platform.deviceName, room: true)
            host.paused = state.qrShowing
            state.host = host
            state.hostHome = home.number
            openDoor(identity)
        } catch {
            Log.net("auto: host: \(error)")
        }
    }

    /// Locking: `bye` on every session of the open vault, and connect again
    /// as a locked device.
    func lockedForAutoSync() {
        autoSync.host?.stop()
        autoSync.host = nil
        let wasBrowsing = autoSync.browser != nil
        autoSync.setUnlocked(nil, home: home.number)
        if let identity { openDoor(identity) }
        if wasBrowsing { startAutoSync() }
    }

    /// iPhone: the app is in the foreground again.
    func cameToForeground() {
        cosignFront = true
        watchReach()
        // A package the AutoFill extension accepted meanwhile: the files it no longer names go.
        for h in homes.all { MemberOps.prune(member: h.store.member, blobs: h.store.memberBlobs) }
        if autoSync.browser == nil { startAutoSync() }
        sendCodesOut()
        remindAboutInbox()
        refreshUnsynced()
    }

    /// What a guest session of home `n` reported: only the usual lines
    /// change, and only for the home in front (the other's Inbox number
    /// follows on its logo).
    private func autoSynced(_ e: AutoSyncGuest.Event, home n: Int) {
        guard n == home.number else {
            switch e {
            case .synced, .inbox: autoSync.restarts = 0
            default: break
            }
            refreshUnsynced()
            return
        }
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
            hasVault = store.hasVault
            notice = ShareError.removed.errorDescription
            refreshUnsynced()
            if syncHomes.isEmpty { stopAutoSync() }
        case .inbox:
            autoSync.restarts = 0 // a session with another locked device is a working one
            refreshUnsynced() // copies kept here, or gone as done
        case .linked:
            break // the device's state says "Linked to <name>"
        }
    }
}
