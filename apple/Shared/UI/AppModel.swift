// UI state for the whole app, the same on Mac and iPhone (docs/APP-UI.md).
// Protocol and vault work runs in the UI-free engines in Shared/Core, off
// the main thread; every published property changes on the main actor.
import Combine
import Foundation
import Network

/// What the app knows about the platform it runs on.
struct PlatformInfo {
    /// The Mac hosts setup and has no camera; phones scan.
    let isMac: Bool
    /// Sent to the other device as `name`.
    let deviceName: String
    let store: VaultStore
}

/// A login to put into the Add form (from "None found", or from the browser).
struct AddDraft: Identifiable, Equatable {
    let id = UUID()
    var site: String
    var username = ""
    var password = ""
    /// The browser is waiting for the answer.
    var fromBrowser = false
}

enum GetOutcome: Equatable {
    case found([Credential])
    case none
}

@MainActor
final class AppModel: ObservableObject {
    enum Screen: Equatable {
        case loading
        case noVault
        /// Mac: setup QR for phone slot 2 or 3.
        case setupQR(slot: UInt8, qr: String)
        /// A spinner (or a tick when `done`), a title and an optional hint.
        case working(title: String, hint: String?, done: Bool)
        /// Phone: the camera.
        case scanning
        /// This device shows the unlock QR.
        case hosting(qr: String)
        /// Guest: "Unlock with <name>?" while biometrics run.
        case approve(name: String)
        /// A cross with one line saying why, and Done.
        case failed(String)
        case locked
        case unlocked
    }

    @Published private(set) var screen: Screen = .loading
    @Published private(set) var contents = VaultContents(entries: [], pending: [], accepted: 0, dropped: 0)
    @Published private(set) var linkedTo: String?
    @Published private(set) var lastSync: Date?
    @Published private(set) var keyStorage: KeyStorage = .secureEnclave
    @Published private(set) var deviceId: UInt8 = 0
    @Published private(set) var onWifi = true
    /// One line under the locked home after a locked Add.
    @Published var notice: String?
    /// An Add form to show (prefilled).
    @Published var draft: AddDraft?
    @Published var error: String?
    @Published var autoLockMinutes: Int {
        didSet { UserDefaults.standard.set(autoLockMinutes, forKey: "autoLockMinutes") }
    }

    let platform: PlatformInfo
    var isMac: Bool { platform.isMac }
    private var store: VaultStore { platform.store }
    private let auth = DeviceOwnerAuthenticator()
    private var identity: IdentityKeyProvider?
    private var quick: QuickTier?
    private var stored: StoredVault?
    private var device: UnlockedDevice?
    private var task: Task<Void, Never>?
    /// Bumped whenever a flow starts or stops; late results of an older
    /// flow are dropped.
    private var flow = 0
    private var server: HostServer?
    /// The unlock host keeps listening (and advertising) while its link is
    /// open, so a second scanner gets "unknown session".
    private var linkServer: HostServer?
    private var lastActivity = Date()
    private var idleTimer: Timer?
    private var draftAnswer: OneShot<Bool>?
    #if os(iOS)
    private let pathMonitor = NWPathMonitor(requiredInterfaceType: .wifi)
    #endif

    init(platform: PlatformInfo) {
        self.platform = platform
        let saved = UserDefaults.standard.integer(forKey: "autoLockMinutes")
        autoLockMinutes = [1, 5, 15].contains(saved) ? saved : 5
        #if os(iOS)
        // Other devices are found over the local network; mobile data is no use.
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let ok = path.status == .satisfied
            Task { @MainActor in self?.onWifi = ok }
        }
        pathMonitor.start(queue: .global(qos: .utility))
        #endif
        idleTimer = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.checkIdle() }
        }
        Task { await load() }
    }

    // MARK: loading

    private func load() async {
        let store = self.store
        let (identity, idKind, quickKey, stored, loadError) = await Task.detached {
            let (id, kind) = IdentityLoader.loadOrCreate(store.secrets)
            let qk = QuickKeyLoader.load(store.quickSecrets, create: true)
            do { return (id, kind, qk, try store.load(), nil as String?) } catch {
                return (id, kind, qk, nil, "Stored vault unreadable: \(error.localizedDescription)")
            }
        }.value
        self.identity = identity
        if let quickKey { quick = QuickTier(url: store.quickURL, key: quickKey, auth: auth) }
        keyStorage = idKind == .software || quickKey?.storage != .secureEnclave ? .software : .secureEnclave
        self.stored = stored
        deviceId = stored?.deviceId ?? 0
        error = loadError
        screen = resting
        importSharedSaves()
    }

    /// iPhone: locked saves made in the AutoFill extension go into the
    /// vault log (and the extension gets the current public vault).
    func importSharedSaves() {
        guard device == nil, let stored, let shared = store.shared else { return }
        let store = self.store
        Task.detached {
            try? shared.publish(stored.vault)
            do { try shared.importProposals(into: stored, store: store) } catch {
                Log.net("autofill inbox: \(error)")
            }
        }
    }

    private var resting: Screen { stored == nil ? .noVault : (device == nil ? .locked : .unlocked) }

    /// Done on the cross, Cancel anywhere: back to the home screen.
    func done() {
        stopFlow()
        screen = resting
    }

    private func stopFlow() {
        flow += 1
        task?.cancel()
        task = nil
        server?.stop()
        server = nil
    }

    /// Starts a new flow; returns its id.
    private func begin() -> Int {
        stopFlow()
        return flow
    }

    /// Shows `s` if flow `id` is still the current one.
    private func show(_ s: Screen, _ id: Int) {
        if id == flow { screen = s }
    }

    private func fail(_ e: Error, _ id: Int) {
        guard id == flow else { return }
        stopFlow()
        if e is CancellationError || (e as? ProtocolError) == .cancelled { screen = resting; return }
        screen = .failed(FailureText.describe(e))
    }

    // MARK: setup

    /// Mac: Create vault.
    func createVault() {
        guard isMac, let identity, stored == nil else { return }
        let id = begin()
        let store = self.store
        screen = .working(title: "", hint: nil, done: false) // until the first QR
        task = Task {
            do {
                let server = try HostServer(bonjourName: self.platform.deviceName)
                self.server = server
                _ = try await server.start()
                var hooks = SetupHostHooks()
                hooks.showQR = { slot, qr in Task { @MainActor in self.show(.setupQR(slot: slot, qr: qr), id) } }
                hooks.paired = { slot in
                    if slot == 3 { Task { @MainActor in self.show(.working(title: "Creating vault", hint: nil, done: false), id) } }
                }
                // Engines are nonisolated async: they run off the main actor,
                // and Cancel (task.cancel) reaches them.
                let r = try await SetupHost.run(server: server, identity: identity, store: store, hooks: hooks)
                // Saved: the vault exists now, whatever the UI does next.
                self.stored = r.stored
                self.deviceId = r.stored.deviceId
                self.server?.stop()
                self.server = nil
                // Straight into the vault: the Mac just created it.
                try await self.enterUnlocked(r.stored, r.unlocked, outcome: nil, grant: nil, id)
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// Phone: Scan.
    func scan() {
        _ = begin()
        notice = nil
        screen = .scanning
    }

    /// The camera read a QR.
    func scanned(_ qr: String) {
        guard screen == .scanning, let identity else { return }
        let id = begin()
        guard let info = try? readOffer(qr: qr) else { screen = .failed("Not a Vulti code"); return }
        switch (info.purpose, stored) {
        case (.pair, nil): join(qr, identity, id)
        case (.unlock, let s?): unlockAsGuest(qr, identity, s, id)
        case (.pair, _?): screen = .failed("Already set up")
        case (.unlock, nil): screen = .failed("No vault on this phone")
        default: screen = .failed("Not a Vulti code")
        }
    }

    private func join(_ qr: String, _ identity: IdentityKeyProvider, _ id: Int) {
        let store = self.store
        screen = .working(title: "Finding Mac", hint: nil, done: false)
        var hooks = SetupGuestHooks()
        hooks.assigned = { me in
            Task { @MainActor in
                self.show(me == 2
                    ? .working(title: "Paired", hint: "Now scan the Mac with your other phone", done: true)
                    : .working(title: "Creating vault", hint: nil, done: false), id)
            }
        }
        hooks.creating = { Task { @MainActor in self.show(.working(title: "Creating vault", hint: nil, done: false), id) } }
        task = Task {
            do {
                let v = try await SetupGuest.run(qr: qr, identity: identity, locator: BonjourHosts(), hooks: hooks)
                try await Task.detached { try store.save(v) }.value
                self.stored = v
                self.deviceId = v.deviceId
                if id == self.flow { self.task = nil }
                self.show(.locked, id)
            } catch {
                self.fail(error, id)
            }
        }
    }

    // MARK: unlock

    /// Mac: Unlock. Phone: Show code (asks for biometrics first).
    func showCode() {
        guard let identity, let stored, device == nil else { return }
        let id = begin()
        notice = nil
        let name = platform.deviceName
        let auth = self.auth
        let needsCheck = !isMac
        task = Task {
            var grant: AuthGrant?
            do {
                if needsCheck { grant = try await auth.authenticate(reason: "Show unlock code") }
                let server = try HostServer(bonjourName: name)
                self.server = server
                _ = try await server.start()
                let outcome = try await UnlockHost.run(
                    server: server, identity: identity, stored: stored, name: name,
                    showQR: { qr in Task { @MainActor in self.show(.hosting(qr: qr), id) } },
                    accepted: {
                        Task { @MainActor in
                            self.show(.working(title: "Approve on your phone", hint: nil, done: false), id)
                        }
                    })
                try await self.enterUnlocked(stored, outcome.unlocked, outcome: outcome, grant: grant, id)
            } catch {
                grant?.invalidate()
                if error is AuthCancelled { if id == self.flow { self.done() }; return }
                self.fail(error, id)
            }
        }
    }

    private func unlockAsGuest(_ qr: String, _ identity: IdentityKeyProvider, _ stored: StoredVault, _ id: Int) {
        let hostId: UInt8
        do { hostId = try UnlockGuest.host(of: qr, stored: stored) } catch { fail(error, id); return }
        let hostName = store.loadNames()[hostId] ?? DeviceNames.fallback(hostId)
        screen = .working(title: "Finding \(hostName)", hint: nil, done: false)
        let name = platform.deviceName
        let auth = self.auth
        let grantBox = GrantBox()
        task = Task {
            do {
                let outcome = try await UnlockGuest.run(qr: qr, identity: identity, stored: stored, name: name,
                                                        locator: BonjourHosts(), approve: { host in
                    await MainActor.run { self.show(.approve(name: host), id) }
                    try Task.checkCancellation()
                    do {
                        grantBox.grant = try await auth.authenticate(reason: "Unlock with \(host)?")
                        return true
                    } catch is AuthCancelled {
                        return false
                    }
                })
                try await self.enterUnlocked(stored, outcome.unlocked, outcome: outcome, grant: grantBox.grant, id)
            } catch {
                grantBox.grant?.invalidate()
                self.fail(error, id)
            }
        }
    }

    private func enterUnlocked(_ stored: StoredVault, _ unlocked: UnlockedVault, outcome: UnlockOutcome?,
                               grant: AuthGrant?, _ id: Int) async throws {
        let store = self.store
        let quick = self.quick
        let d = try await UnlockedDevice.start(stored: stored, unlocked: unlocked, store: store, outcome: outcome,
                                               quick: quick, grant: grant,
                                               onState: { [weak self] _ in
            Task { @MainActor in self?.refresh() }
        })
        guard id == flow else {
            // Cancelled meanwhile: lock again straight away (sends `bye`).
            d.lock()
            return
        }
        task = nil
        // Hosting: keep the listener for the life of the link.
        linkServer = outcome == nil ? nil : server
        if outcome == nil { server?.stop() }
        server = nil
        device = d
        notice = nil
        lastActivity = Date()
        refresh()
        screen = .unlocked
    }

    private func refresh() {
        guard let s = device?.state else { return }
        contents = s.contents
        linkedTo = s.linkedTo
        lastSync = s.lastSync
        if s.linkedTo == nil { stopLinkServer() }
    }

    /// Lock: forget the vault key, `bye` to the linked device.
    func lock() {
        stopFlow()
        device?.lock()
        device = nil
        stopLinkServer()
        contents = VaultContents(entries: [], pending: [], accepted: 0, dropped: 0)
        linkedTo = nil
        lastSync = nil
        cancelDraft()
        screen = resting
    }

    private func stopLinkServer() {
        linkServer?.stop()
        linkServer = nil
    }

    var isUnlocked: Bool { device != nil }
    var hasVault: Bool { stored != nil }
    var unlockedDevice: UnlockedDevice? { device }
    var quickTier: QuickTier? { quick }

    // MARK: activity

    func activity() { lastActivity = Date() }

    private func checkIdle() {
        if device != nil, Date().timeIntervalSince(lastActivity) > Double(autoLockMinutes * 60) { lock() }
    }

    /// Phone: the app went to the background. Locks, and stops any flow
    /// (the network does not run in the background).
    func backgrounded() {
        if device != nil { lock() }
        switch screen {
        case .scanning, .hosting, .approve, .working, .setupQR, .failed: done()
        default: break
        }
    }

    // MARK: quick tier (locked home)

    /// Get: biometrics, then one quick-store lookup.
    func get(_ site: String) async -> GetOutcome? {
        guard let quick else { return GetOutcome.none }
        do {
            guard let found = try await quick.get(site: site), !found.isEmpty else { return GetOutcome.none }
            return .found(found)
        } catch is AuthCancelled {
            return nil
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Locked Add, or a normal save when unlocked. Returns true when saved.
    func add(site: String, username: String, password: String, notes: String = "", quick isQuick: Bool = true) async -> Bool {
        let entry = EntryList.new(site: site, username: username, password: password, notes: notes, quick: isQuick)
        if let device {
            do { try await device.save(entry); return true } catch {
                self.error = FailureText.describe(error)
                return false
            }
        }
        guard let quick, let stored else { return false }
        do {
            try await quick.lockedAdd(entry, stored: stored, store: store)
            notice = "Saved. Joins the vault at next unlock."
            return true
        } catch is AuthCancelled {
            return false
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }

    // MARK: unlocked edits

    func save(_ e: Entry) {
        guard let device else { return }
        Task {
            do { try await device.save(e) } catch { self.error = FailureText.describe(error) }
        }
    }

    func delete(_ e: Entry) {
        guard let device else { return }
        Task {
            do { try await device.delete(e) } catch { self.error = FailureText.describe(error) }
        }
    }

    func resolve(_ p: PendingSave, _ r: SaveResolution) {
        guard let device else { return }
        Task {
            do { try await device.resolve(p, r) } catch { self.error = FailureText.describe(error) }
        }
    }

    // MARK: Add form requests (None found, browser Save)

    /// Shows the Add form; the answer says whether it was saved.
    func requestAdd(_ d: AddDraft) async -> Bool {
        cancelDraft()
        let answer = OneShot<Bool>()
        draftAnswer = answer
        draft = d
        return (try? await answer.wait()) ?? false
    }

    /// The Add form closed.
    func finishDraft(saved: Bool) {
        draftAnswer?.resolve(saved)
        draftAnswer = nil
        draft = nil
    }

    private func cancelDraft() {
        if draft != nil || draftAnswer != nil { finishDraft(saved: false) }
    }

    // MARK: settings

    /// Delete vault: wipes this device only and returns to "No vault".
    func deleteVault() {
        lock()
        let store = self.store
        stored = nil
        identity = nil
        quick = nil
        deviceId = 0
        screen = .loading
        Task {
            await Task.detached { store.wipe() }.value
            await self.load()
        }
    }
}

private final class GrantBox: @unchecked Sendable {
    private let lock = NSLock()
    private var _grant: AuthGrant?
    var grant: AuthGrant? {
        get { lock.withLock { _grant } }
        set { lock.withLock { _grant = newValue } }
    }
}
