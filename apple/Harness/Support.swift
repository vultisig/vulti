// What every part of the harness shares: checks, the simulated devices, and
// the flows run the way the apps run them (setup, unlock, Add device, the
// emergency key's export) over the loopback hosts made in main.swift.
import Foundation
import Network

func check(_ ok: Bool, _ what: String) {
    print(ok ? "ok   " : "FAIL ", what)
    if !ok { exit(1) }
}

/// The error `body` throws, or nil when it returns.
func thrown(_ body: () async throws -> Void) async -> Error? {
    do { try await body(); return nil } catch { return error }
}

/// Polls until `cond` holds.
/// What a handler that several threads call at once gathers: each added
/// under one lock. (`Box` read and then written loses one of two that
/// come together.)
final class Gathered<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var items: [T] = []
    func add(_ t: T) { lock.withLock { items.append(t) } }
    var all: [T] { lock.withLock { items } }
}

func eventually(_ seconds: Double = 10, _ cond: () async -> Bool) async -> Bool {
    let end = Date().addingTimeInterval(seconds)
    while Date() < end {
        if await cond() { return true }
        try? await Task.sleep(nanoseconds: 50_000_000)
    }
    return await cond()
}

func ep(_ p: UInt16) -> NWEndpoint { .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: p)!) }

/// Where the test devices keep their files. `VULTI_HARNESS_TMP` names
/// another place: a volume without data protection (a RAM disk) lets the
/// harness run while the Mac's screen is locked, when the protected files
/// it writes in the usual place cannot be read back.
let tmp = (ProcessInfo.processInfo.environment["VULTI_HARNESS_TMP"].map { URL(fileURLWithPath: $0, isDirectory: true) }
    ?? FileManager.default.temporaryDirectory).appendingPathComponent("vulti-harness-\(UUID().uuidString)")

/// Every join picture a device was given, in order.
final class Joins: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [JoinProgress] = []
    func add(_ p: JoinProgress) { lock.withLock { all.append(p) } }
    var seen: [JoinProgress] { lock.withLock { all } }
    var last: JoinProgress? { seen.last }
}
/// The join pictures of the last `setUp` and `addDevice`, by device name.
let joins = Box<[String: Joins]>()

/// Counts user checks; never prompts.
final class CountingAuth: Authenticator, @unchecked Sendable {
    private let lock = NSLock()
    private var n = 0
    var count: Int { lock.withLock { n } }
    var refuse = false
    func authenticate(reason: String) async throws -> AuthGrant {
        lock.withLock { n += 1 }
        if refuse { throw AuthCancelled() }
        return AuthGrant(context: nil)
    }
}

/// One simulated device.
final class Device: @unchecked Sendable {
    let name: String
    let store: VaultStore
    /// Replaced only to stand for a device whose key changed (RefreshTest).
    var identity = SoftwareIdentity()
    let key: SoftwareQuickKey
    let auth = CountingAuth()
    let quick: QuickTier
    /// The vault called "main", as last read from its slot.
    var stored: StoredVault!
    let dir: URL
    /// One home of a device with homes (HomesTest): the home's own store,
    /// with the keys the device has once (`like`: its other home).
    init(_ name: String, home: Home, like: Device? = nil) {
        self.name = name
        dir = home.store.dir
        store = home.store
        key = like?.key ?? SoftwareQuickKey()
        if let like { identity = like.identity }
        quick = QuickTier(url: store.quickURL, sharedURL: store.member.quickURL, key: key, auth: auth, packages: store.main,
                          memberBlobs: store.memberBlobs)
    }

    init(_ name: String) {
        self.name = name
        key = SoftwareQuickKey()
        dir = tmp.appendingPathComponent(name)
        store = VaultStore(dir: dir, secrets: MemorySecrets())
        quick = QuickTier(url: store.quickURL, sharedURL: store.member.quickURL, key: key, auth: auth, packages: store.main,
                          memberBlobs: store.memberBlobs)
    }
    /// What the app does after a user check: the slot for a typed name.
    func slot(_ vault: String) throws -> VaultSlot { try store.slot(name: vault, key: key.provider(AuthGrant(context: nil))) }
    /// What a typed name opens: the vault, the decoy vault, or nothing.
    func find(_ vault: String) throws -> VaultStore.Found {
        try store.find(name: vault, key: key.provider(AuthGrant(context: nil)))
    }
    /// The real vault under exactly this name.
    func load(_ vault: String) throws -> StoredVault? {
        let v = try find(vault).vault
        return v?.isDecoy == false ? v : nil
    }
    func reload() throws { stored = try load("main")! }
    /// The slot as it was at an earlier time (a lost device as it was, a
    /// run undone): `v` in place of whatever is there, an older key share
    /// too, which `VaultStore.save` never writes over a newer one.
    func putBack(_ v: StoredVault) throws {
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("slots").appendingPathComponent(v.slot.tag()))
        try store.save(v)
    }
    /// This device's identity as its peers pin it: P-256, then ML-DSA-65.
    var pin: Data { try! ownIdentity(identity: identity) }
    /// Files in `slots/` (vaults and decoys alike).
    var slotFiles: [String] {
        ((try? FileManager.default.contentsOfDirectory(atPath: dir.appendingPathComponent("slots").path)) ?? []).sorted()
    }
}

// ---------------------------------------------------------------- setup

/// What each guest was told (`devices` in `assigned`).
final class Told: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [String: Int] = [:]
    func set(_ k: String, _ v: Int) { lock.withLock { all[k] = v } }
    func get(_ k: String) -> Int? { lock.withLock { all[k] } }
}

/// Setup of the vault `typed` (as typed on `host`, device 1) with `devices`
/// devices; the guests take the name from the QR and scan in order. Every
/// device saves, and the first vault on a device becomes its main vault, as
/// in the apps.
@discardableResult
func setUp(_ typed: String, host: Device = mac, guests: [Device] = [phone, android], devices: Int = 3,
           decoy: Bool = true, keepLinks: Bool = false) async throws -> (host: SetupHost.Result, guests: [SetupGuest.Result]) {
    let qrs = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
    let seen = Dictionary(uniqueKeysWithValues: ([host] + guests).map { ($0.name, Joins()) })
    joins.value = seen
    var hooks = SetupHostHooks()
    hooks.showQR = { slot, q in qrs[slot]!.resolve(q) }
    hooks.progress = { seen[host.name]!.add($0) }
    let found = try host.find(typed)
    let h = Task { try await SetupHost.run(server: loop, identity: host.identity, store: host.store, name: typed,
                                           slot: found.slot, decoySlot: decoy ? found.decoySlot : nil,
                                           deviceName: host.name, devices: devices, hooks: hooks) }
    let told = Told()
    let gs = guests.enumerated().map { i, d in
        Task {
            let scanned = try splitQr(text: try await qrs[UInt8(i + 2)]!.wait())
            let f = try d.find(scanned.vaultName)
            var gh = SetupGuestHooks()
            gh.progress = { seen[d.name]!.add($0) }
            gh.assigned = { _, n in told.set(d.name, n) }
            return try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: f.slot,
                                            decoySlot: decoy ? f.decoySlot : nil, deviceName: d.name,
                                            identity: d.identity, locator: locator, hooks: gh)
        }
    }
    let r = try await withTimeout(60) { try await h.value }
    var out: [SetupGuest.Result] = []
    for (d, g) in zip(guests, gs) {
        let got = try await withTimeout(10) { try await g.value }
        try d.store.saveSetup(got.stored, decoy: got.decoy)
        // As the app does once it has saved: `key_checked` clears the flag here.
        got.link?.clearFlag = PictureKeyLink.flagClearer(store: d.store, vault: got.stored)
        out.append(got)
    }
    for (d, v) in zip([host] + guests, [r.stored] + out.map(\.stored)) where !d.store.hasVault { try d.store.setVault(v.vault) }
    check(guests.allSatisfy { told.get($0.name) == devices }, "each guest was told \(devices) devices")
    if devices == 2 {
        check(r.link != nil && out.allSatisfy { $0.link?.key?.bytes() == r.picture?.bytes() && $0.link?.isHost == false }
              && r.link?.isHost == true,
              "two devices: the guest holds the host's picture key too, over a link that stays open")
    } else {
        check(r.link == nil && out.allSatisfy { $0.link == nil }, "three devices: no picture key, every connection closed")
    }
    if !keepLinks {
        r.link?.end()
        out.forEach { $0.link?.end() }
    }
    return (r, out)
}

// ---------------------------------------------------------------- unlock

struct Pair {
    let host: UnlockedDevice, guest: UnlockedDevice
    let hostState: Box<UnlockedDevice.State>, guestState: Box<UnlockedDevice.State>
    let askedName: String
    /// The host keeps listening while linked.
    let server: HostServer
    let port: UInt16
    /// Each side's `UnlockOutcome.peerBehind`: it unlocked from the share it
    /// kept from before its last key change.
    var hostSaysBehind = false, guestSaysBehind = false
    func lock() { guest.lock(); host.lock(); server.stop() }
}

extension UnlockGuest {
    /// An unlock QR answered with an unlock, nothing else.
    static func run(qr: String, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                    locator: HostLocator,
                    approve: @escaping @Sendable (_ hostName: String) async throws -> Bool) async throws -> UnlockOutcome {
        guard case .unlocked(let outcome) = try await answer(qr: qr, identity: identity, stored: stored, name: name,
                                                             locator: locator, approve: approve, rename: nil) else {
            throw ProtocolError.unexpected("rename")
        }
        return outcome
    }
}

/// `host` shows the unlock QR, `guest` scans it. `vault` is what the host's
/// user typed; the guest takes it from the QR.
func unlock(host: Device, guest: Device, vault: String = "main", approve: Bool = true,
            hostTiming: Link.Timing = Link.Timing(), guestTiming: Link.Timing = Link.Timing(),
            guestPausesPings: Bool = false,
            onGuestState: @escaping @Sendable (UnlockedDevice.State) -> Void = { _ in }) async throws -> Pair {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (host.name, ep(p))])
    let shown = OneShot<String>()
    let asked = Box<String>()
    guard let hostStored = try host.find(vault).vault else { server.stop(); throw VaultNameError.missing }
    let h = Task {
        try await UnlockHost.run(server: server, identity: host.identity, stored: hostStored, name: host.name,
                                 showQR: { shown.resolve($0) })
    }
    let scanned = try splitQr(text: try await shown.wait())
    guard let guestStored = try guest.find(scanned.vaultName).vault else {
        h.cancel(); server.stop()
        throw VaultNameError.missing
    }
    let g = Task {
        try await UnlockGuest.run(qr: scanned.qr, identity: guest.identity, stored: guestStored,
                                  name: guest.name, locator: loc,
                                  approve: { name in asked.value = name; return approve })
    }
    let (ho, go): (UnlockOutcome, UnlockOutcome)
    // A guest that fails leaves the host waiting (there the user cancels), and
    // one that does not end is cancelled: a fault here fails the run, it does not hang it.
    let watchdog = Task {
        try await Task.sleep(nanoseconds: 45_000_000_000)
        h.cancel(); g.cancel(); server.stop()
    }
    defer { watchdog.cancel() }
    do {
        go = try await g.value
        ho = try await h.value
    } catch { h.cancel(); server.stop(); throw error }
    let hs = Box<UnlockedDevice.State>(), gs = Box<UnlockedDevice.State>()
    // As the apps do: only the main vault takes the inbox and feeds the quick store.
    let hostMain = host.store.isVault(hostStored.vault), guestMain = guest.store.isVault(guestStored.vault)
    if hostMain { try host.store.main.importProposals(into: hostStored, store: host.store) }
    if guestMain { try guest.store.main.importProposals(into: guestStored, store: guest.store) }
    let hd = try await UnlockedDevice.start(stored: hostStored, unlocked: ho.unlocked, store: host.store, outcome: ho,
                                            quick: hostMain ? host.quick : nil, grant: nil, linkTiming: hostTiming,
                                            onState: { hs.value = $0 })
    // The guest's approval check covers its rebuilds.
    let gd = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: guest.store, outcome: go,
                                            quick: guestMain ? guest.quick : nil, grant: AuthGrant(context: nil), linkTiming: guestTiming,
                                            onState: { gs.value = $0; onGuestState($0) })
    if guestPausesPings { gd.currentLink?.pausePings = true }
    return Pair(host: hd, guest: gd, hostState: hs, guestState: gs, askedName: asked.value ?? "", server: server, port: p,
                hostSaysBehind: ho.peerBehind, guestSaysBehind: go.peerBehind)
}

/// An unlock of `vault` that fails: the error each side ends with (nil for a
/// side that did not fail).
func unlockErrors(host: Device, guest: Device, vault: String) async throws -> (host: Error?, guest: Error?) {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    defer { server.stop() }
    let loc = FixedHosts(hosts: [(host.name, ep(p))])
    let shown = OneShot<String>()
    guard let hostStored = try host.find(vault).vault else { throw VaultNameError.missing }
    let h = Task {
        try await UnlockHost.run(server: server, identity: host.identity, stored: hostStored, name: host.name,
                                 showQR: { shown.resolve($0) })
    }
    let scanned = try splitQr(text: try await shown.wait())
    guard let guestStored = try guest.find(scanned.vaultName).vault else { h.cancel(); throw VaultNameError.missing }
    let g = Task {
        try await UnlockGuest.run(qr: scanned.qr, identity: guest.identity, stored: guestStored,
                                  name: guest.name, locator: loc, approve: { _ in true })
    }
    func failure<T: Sendable>(_ t: Task<T, Error>) async -> Error? {
        do { _ = try await withTimeout(30) { try await t.value }; return nil } catch { return error }
    }
    return (await failure(h), await failure(g))
}

/// Entries as comparable tuples.
func view(_ c: VaultContents?) -> [String] {
    (c?.entries ?? []).map { "\($0.id) \($0.host) \($0.username) \($0.password) \($0.notes) \($0.createdAt) \($0.updatedAt)" }
}

func settled(_ p: Pair) async -> Bool {
    await eventually {
        // Both empty before the first sync is not settled.
        guard await p.host.session.reconciled, await p.guest.session.reconciled else { return false }
        let a = await p.host.session.contents, b = await p.guest.session.contents
        let la = try? await p.host.session.summary(), lb = try? await p.guest.session.summary()
        return view(a) == view(b) && la == lb && a.pending == b.pending
    }
}

/// Waits until the device's decoy vault has been brought up to date.
func decoyKept(_ d: UnlockedDevice) async -> Bool {
    let before = await d.session.decoyRuns
    return await eventually { await d.session.decoyRuns > before }
}

// ---------------------------------------------------------------- ending unlocked

/// What a run's end opened on a device (docs/APP-PROTOCOL.md "Ending
/// unlocked"): its name, decoy or not, and its live entries' ids.
struct OpenedView: Equatable, CustomStringConvertible {
    let name: String
    let isDecoy: Bool
    let entries: Set<String>
    var description: String { "\(name)\(isDecoy ? " (decoy)" : ""): \(entries.count) entries" }
}

func openedView(_ o: Reopened?) -> OpenedView? {
    guard let o, let c = try? o.unlocked.reconcile(vault: o.stored.vault, log: o.stored.log, now: VaultOps.now()) else { return nil }
    return OpenedView(name: o.stored.name, isDecoy: o.stored.isDecoy, entries: Set(c.entries.filter { !$0.deleted }.map(\.id)))
}

/// The last run's, host first, then the others in scan order; nil where it was left locked.
let lastOpened = Box<[OpenedView?]>()
/// The joining steps the new device showed last in `EmergencyTest.addWithKeyShown`.
let lastSteps = Box<[JoinProgress.Step]>()

/// A login in the main vault, on the Mac and the phone, for the sections that start from a bare setup.
func seed() async throws {
    let p = try await unlock(host: mac, guest: phone)
    try await p.host.save(EntryList.new(site: "seed.example", username: "s", password: "s33d"))
    check(await settled(p), "a login in the vault, on the Mac and the phone")
    p.lock()
}

// ---------------------------------------------------------------- add device

/// How an Add device run went, seen from each side.
struct AddRun {
    /// The new device's id, from a host that finished.
    var id: UInt8?
    /// What the host, the other device and the new device ended with.
    var hostError: Error?, survivorError: Error?, newError: Error?
    /// The new device was taken in (`assigned`), and how often it heard who joined.
    var assigned = false
    var heard = 0
    /// The host got as far as "Adding the new device": the new device connected.
    var hostWorking = false
    /// Where the new device stopped and why, to compare two refusals.
    var refusal: String { "assigned \(assigned), heard \(heard), host working \(hostWorking), \(newError.map { "\($0)" } ?? "none")" }
    /// What the host saw of it.
    var hostSaw: String { hostError.map { "\($0)" } ?? "none" }
    /// What each ended with open (docs/APP-PROTOCOL.md "Ending unlocked"); nil: left locked, or it failed.
    var hostOpened: OpenedView?, survivorOpened: OpenedView?, newOpened: OpenedView?
    /// Seconds from the new device's code being shown to the host's end.
    var hostTook = 0.0
}

/// `host` adds `newPhone` with `survivor`, from the vault opened as `typed`:
/// every side run to its end, whatever that is.
/// `afterPeek`: run once the host has read its decoy vault, before the run.
func addDeviceRun(host hostDevice: Device, typed: String, survivor: Device, newPhone: Device,
                  afterPeek: () throws -> Void = {}) async throws -> AddRun {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    defer { server.stop() }
    let loc = FixedHosts(hosts: [("host", ep(p))])
    let stored = try hostDevice.find(typed).vault!
    // The decoy vault's public material, as the unlocked host has it.
    let peek = try await unlock(host: hostDevice, guest: survivor, vault: typed)
    let decoyVault = await peek.host.session.contents.decoy?.vault
    peek.lock()
    try afterPeek()
    let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
    let seen = [hostDevice.name: Joins(), survivor.name: Joins(), newPhone.name: Joins()]
    joins.value = seen
    let working = Box<Bool>(), assigned = Box<Bool>(), heard = Box<Int>(), secondShown = Box<Date>()
    heard.value = 0
    let host = Task { try await AddDeviceHost.run(server: server, identity: hostDevice.identity, stored: stored,
                                                  store: hostDevice.store, decoyVault: decoyVault, name: hostDevice.name,
                                                  showQR: { n, q in if n == 2 { secondShown.value = Date() }; qrs[n]!.resolve(q) },
                                                  working: { _ in working.value = true },
                                                  progress: { seen[hostDevice.name]!.add($0) }) }
    let s = Task {
        let scanned = try splitQr(text: try await qrs[1]!.wait())
        guard let st = try survivor.find(scanned.vaultName).vault else { throw VaultNameError.missing }
        let add = AddDeviceGuest.Survivor(store: survivor.store, identity: survivor.identity, adding: { _ in },
                                          name: survivor.name, progress: { seen[survivor.name]!.add($0) })
        let answer = try await UnlockGuest.answer(qr: scanned.qr, identity: survivor.identity, stored: st,
                                                  name: survivor.name, locator: loc, approve: { _ in true },
                                                  rename: nil, add: add)
        guard case .added(let opened) = answer else { throw ProtocolError.unexpected("unlocked") }
        return openedView(opened)
    }
    let n = Task { () -> OpenedView? in
        do {
            let scanned = try splitQr(text: try await qrs[2]!.wait())
            let found = try newPhone.find(scanned.vaultName)
            // As the app: whatever the name finds here goes in (the vault rejoins; the decoy is refused in the run).
            let opened = Box<Reopened>()
            let v = try await AddDeviceGuest.join(qr: scanned.qr, name: scanned.vaultName, slot: found.slot,
                                                  decoySlot: found.decoySlot, store: newPhone.store,
                                                  identity: newPhone.identity, locator: loc, deviceName: newPhone.name,
                                                  existing: found.vault,
                                                  hooks: .init(assigned: { _ in assigned.value = true },
                                                               progress: { heard.value = (heard.value ?? 0) + 1; seen[newPhone.name]!.add($0) },
                                                               opened: { opened.value = $0 }))
            if !newPhone.store.hasVault { try newPhone.store.setVault(v.vault) }
            return openedView(opened.value)
        } catch {
            // A new device that never connected leaves the host waiting: the user cancels there.
            if assigned.value != true { host.cancel(); server.stop() }
            throw error
        }
    }
    func end<T: Sendable>(_ t: Task<T, Error>, _ seconds: Double) async -> (T?, Error?) {
        do { return (try await withTimeout(seconds) { try await t.value }, nil) } catch { return (nil, error) }
    }
    var run = AddRun()
    let (added, hostError) = await end(host, 30)
    (run.id, run.hostError) = (added?.lost, hostError)
    run.hostTook = secondShown.value.map { Date().timeIntervalSince($0) } ?? 0
    if run.hostError != nil { qrs.values.forEach { $0.fail(run.hostError!) } }
    let (sv, survivorError) = await end(s, 10)
    let (nv, newError) = await end(n, 10)
    (run.survivorError, run.newError) = (survivorError, newError)
    (run.hostOpened, run.survivorOpened, run.newOpened) = (openedView(added?.opened), sv ?? nil, nv ?? nil)
    // Every side ended well: what each opened (docs/APP-PROTOCOL.md "Ending unlocked").
    if let added, survivorError == nil, newError == nil { lastOpened.value = [openedView(added.opened), sv ?? nil, nv ?? nil] }
    run.assigned = assigned.value == true
    run.heard = heard.value ?? 0
    run.hostWorking = working.value == true
    return run
}

/// `host` (the Mac unless named) adds `newPhone` with `survivor`, from the
/// vault opened as `typed`. Returns the new device's id.
func addDevice(host hostDevice: Device = mac, typed: String, survivor: Device, newPhone: Device) async throws -> UInt8 {
    let run = try await addDeviceRun(host: hostDevice, typed: typed, survivor: survivor, newPhone: newPhone)
    // A new device that refused says why; the host only that it stopped.
    if let refused = run.newError as? VaultNameError { throw refused }
    if let e = run.hostError ?? run.survivorError ?? run.newError { throw e }
    return run.id!
}

// ---------------------------------------------------------------- emergency key

/// Export emergency key from `host` (the vault opened as `typed`): `guests`
/// scan in turn, one QR each. The key, and its check for a two-device vault.
/// A picture key's links are ended (the key screens closed at once).
func exportKey(host: Device, typed: String, guests: [Device], form: EmergencyForm) async throws -> EmergencyMade {
    let live = try await exportKeyLive(host: host, typed: typed, guests: guests, form: form)
    live.made.link?.end()
    live.guests.forEach { $0.link?.end() }
    return live.made
}

/// Every event a picture key's link reported, in order.
final class LinkEvents: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [PictureKeyLink.Event] = []
    init(_ link: PictureKeyLink?) {
        link?.attach { [weak self] e in self?.add(e) }
    }
    private func add(_ e: PictureKeyLink.Event) { lock.withLock { all.append(e) } }
    /// Every event but `.everywhere` (its own list: it comes in between).
    var seen: [PictureKeyLink.Event] {
        lock.withLock { all.filter { if case .everywhere = $0 { return false } else { return true } } }
    }
    /// The `n` of each `.everywhere`, in order.
    var everywhere: [Int] { lock.withLock { all.compactMap { if case .everywhere(let n) = $0 { return n } else { return nil } } } }
}

/// The picture screen on a device with the link: `K` hidden in a gallery
/// picture, as `hideIn` does it, and sent to the other devices. The PNG,
/// or nil if `K` was gone.
func makePicture(on link: PictureKeyLink, gallery: Int = 1) throws -> Data? {
    guard let k = link.beginHiding() else { return nil }
    do {
        let png = try EmergencyTest.hiddenPNG(k, gallery: gallery)
        return link.endHiding(made: true, png: png) ? png : nil
    } catch {
        link.endHiding(made: false)
        throw error
    }
}

/// An export run to every side's end, whatever that is: the host's key or
/// error, how long the host took from its last code being shown, and each
/// guest's end, in scan order. For runs in which a device does not answer.
struct ExportRun {
    var made: EmergencyMade?
    var hostError: Error?
    var hostTook = 0.0
    var guests: [Result<EmergencyMade?, Error>] = []
    /// The QR text the host made.
    var text: String? {
        if case .qr(let t)? = made?.key { return t }
        return nil
    }
}

func exportRun(host: Device, typed: String, guests: [Device], form: EmergencyForm) async throws -> ExportRun {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let port = try await server.start()
    defer { server.stop() }
    let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (host.name, ep(port))])
    let stored = try host.find(typed).vault!
    let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
    let lastShown = Box<Date>()
    let last = UInt8(guests.count)
    let h = Task {
        try await EmergencyHost.export(server: server, identity: host.identity, stored: stored, store: host.store,
                                       form: form, name: host.name,
                                       showQR: { n, q in if n == last { lastShown.value = Date() }; qrs[n]!.resolve(q) })
    }
    let scans = guests.enumerated().map { i, g in
        Task { () -> EmergencyMade? in
            let s = try splitQr(text: try await qrs[UInt8(i + 1)]!.wait())
            guard let st = try g.find(s.vaultName).vault else { throw VaultNameError.missing }
            let answer = try await UnlockGuest.answer(
                qr: s.qr, identity: g.identity, stored: st, name: g.name, locator: loc, approve: { _ in true },
                rename: nil, add: nil, emergency: EmergencyGuest.Hooks(store: g.store, making: { _ in }))
            guard case .emergencyMade(let key) = answer else { throw ProtocolError.unexpected("not an export") }
            return key
        }
    }
    var run = ExportRun()
    do { run.made = try await withTimeout(60) { try await h.value } } catch {
        run.hostError = error
        qrs.values.forEach { $0.fail(error) }
    }
    run.hostTook = lastShown.value.map { Date().timeIntervalSince($0) } ?? 0
    for s in scans {
        do { run.guests.append(.success(try await withTimeout(20) { try await s.value })) } catch { run.guests.append(.failure(error)) }
    }
    run.made?.link?.end()
    for case .success(let g?) in run.guests { g.link?.end() }
    return run
}

/// The same, keeping a picture key's links open (the key screens up on
/// every device): the host's result, and each guest's, in scan order.
func exportKeyLive(host: Device, typed: String, guests: [Device], form: EmergencyForm) async throws
    -> (made: EmergencyMade, guests: [EmergencyMade]) {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let port = try await server.start()
    defer { server.stop() }
    let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (host.name, ep(port))])
    let stored = try host.find(typed).vault!
    let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
    let shown = Box<[UInt8]>()
    shown.value = []
    let h = Task {
        try await EmergencyHost.export(server: server, identity: host.identity, stored: stored, store: host.store,
                                       form: form, name: host.name,
                                       showQR: { n, q in shown.value?.append(n); qrs[n]!.resolve(q) })
    }
    let scans = guests.enumerated().map { i, g in
        Task {
            let s = try splitQr(text: try await qrs[UInt8(i + 1)]!.wait())
            guard let st = try g.find(s.vaultName).vault else { throw VaultNameError.missing }
            let answer = try await UnlockGuest.answer(
                qr: s.qr, identity: g.identity, stored: st, name: g.name, locator: loc, approve: { _ in true },
                rename: nil, add: nil, emergency: EmergencyGuest.Hooks(store: g.store, making: { _ in }))
            guard case .emergencyMade(let key) = answer else { throw ProtocolError.unexpected("not an export") }
            return key
        }
    }
    /// The same key: the same QR text, or the same picture key.
    func same(_ a: EmergencyExport, _ b: EmergencyExport) -> Bool {
        switch (a, b) {
        case (.qr(let x), .qr(let y)): return x == y
        default: return false
        }
    }
    do {
        let made = try await withTimeout(60) { try await h.value }
        var theirs: [EmergencyMade?] = []
        // A guest that did not confirm ended with an error: only the others have the key.
        if made.notConfirmed != nil {
            for s in scans { if let m = try? await withTimeout(10, { try await s.value }) { theirs.append(m) } }
            return (made, theirs.compactMap { $0 })
        }
        for s in scans { theirs.append(try await withTimeout(10) { try await s.value }) }
        lastOpened.value = [openedView(made.opened)] + theirs.map { openedView($0?.opened) }
        check(shown.value == Array(1 ... UInt8(guests.count)), "the export showed \(guests.count) QR(s), one per other device")
        if case .picture(let k) = made.key {
            let two = guests.count == 1
            check(made.link != nil && theirs.allSatisfy {
                guard let g = $0, case .picture(let gk) = g.key, let link = g.link else { return false }
                return gk.bytes() == k.bytes() && link.key?.bytes() == k.bytes() && !link.isHost
                    && link.hostName == host.name && (g.checkIfMade != nil) == two && g.check == nil
            }, "every device that took part got the host's picture key and offers the picture choice, over an open link")
        } else {
            check(made.link == nil && theirs.allSatisfy { $0.map { same($0.key, made.key) && $0.link == nil } ?? false },
                  "every device that took part got the key the host shows")
        }
        return (made, theirs.compactMap { $0 })
    } catch {
        qrs.values.forEach { $0.fail(error) }
        for s in scans { _ = try? await withTimeout(10) { try await s.value } }
        throw error
    }
}

/// The harness only: test devices are made without the app's flows, and
/// some tests give a device another vault's public bytes. A home's vault
/// is the vault saved in it (docs/APP-PROTOCOL.md "No main vault"); these
/// put a fixture's there by hand.
extension VaultStore {
    /// `vault` is this store's vault from now on: the files kept for the
    /// one before go, as when a home is made again.
    func setVault(_ vault: Vault) throws {
        guard !isVault(vault) else { return }
        try? FileManager.default.removeItem(at: main.quickURL)
        try? FileManager.default.removeItem(at: main.decoyQuickURL)
        main.removeNotes()
        main.clearSyncFiles()
        try main.publish(vault)
        main.keepEmptyLogCopy()
    }

    func setVault(_ v: StoredVault) throws {
        try setVault(v.vault)
        noteVault(v)
    }

    func clearVault() {
        for u in [main.quickURL, main.decoyQuickURL, main.vaultURL, main.activityURL, main.usesURL] {
            try? FileManager.default.removeItem(at: u)
        }
        main.clearSyncFiles()
    }
}
