// Loopback protocol test (docs/APP-PROTOCOL.md v3): the Mac and two phones
// in one process, over real TCP on 127.0.0.1 with the apps' engines,
// framing and software keys. Exits non-zero on the first failed check.
//
//   VultiHarness            run everything
//   VultiHarness -v         with a frame log
//   VultiHarness --probe    find running hosts over Bonjour
//   VultiHarness --helper <path to vulti-native-host>   also test the
//                           browser relay end to end through the real helper
import AuthenticationServices
import CryptoKit
import Foundation
import Network

// Line-buffered, so a crash shows the last check.
setvbuf(stdout, nil, _IOLBF, 0)
// No provider extension here: leave the system's passkey list alone.
PasskeyList.enabled = false
UnsyncedReminder.enabled = false

func check(_ ok: Bool, _ what: String) {
    print(ok ? "ok   " : "FAIL ", what)
    if !ok { exit(1) }
}

if !CommandLine.arguments.contains("-v") { Log.enabled = false }

// `--probe`: find running hosts over Bonjour (as a guest does) and send each
// a hello for a session it does not own; a host must answer `error`.
if CommandLine.arguments.contains("--probe") {
    let hosts = BonjourHosts()
    hosts.start()
    try await Task.sleep(nanoseconds: 4_000_000_000)
    let found = hosts.current()
    hosts.stop()
    print("bonjour: found \(found.count) host(s): \(found.map(\.name))")
    for host in found {
        let conn = FramedConnection(endpoint: host.endpoint)
        try await conn.start()
        try conn.send(["t": "hello", "sid": Wire.hex(Wire.random(16)), "response": Wire.b64(Data([1, 2, 3]))])
        let reply = try await withTimeout(10) { try await conn.receive() }
        print("\(host.name) answered: \(reply)")
        conn.close()
    }
    exit(found.isEmpty ? 1 : 0)
}


/// Every join picture a device was given, in order.
final class Joins: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [JoinProgress] = []
    func add(_ p: JoinProgress) { lock.withLock { all.append(p) } }
    var seen: [JoinProgress] { lock.withLock { all } }
    var last: JoinProgress? { seen.last }
}
/// The join pictures of the last `setup` and `addDevice`, by device name.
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

/// Polls until `cond` holds.
func eventually(_ seconds: Double = 10, _ cond: () async -> Bool) async -> Bool {
    let end = Date().addingTimeInterval(seconds)
    while Date() < end {
        if await cond() { return true }
        try? await Task.sleep(nanoseconds: 50_000_000)
    }
    return await cond()
}

let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("vulti-harness-\(UUID().uuidString)")

/// One simulated device.
final class Device: @unchecked Sendable {
    let name: String
    let store: VaultStore
    let identity = SoftwareIdentity()
    let key = SoftwareQuickKey()
    let auth = CountingAuth()
    let quick: QuickTier
    /// The vault called "main", as last read from its slot.
    var stored: StoredVault!
    let dir: URL
    init(_ name: String) {
        self.name = name
        dir = tmp.appendingPathComponent(name)
        store = VaultStore(dir: dir, secrets: MemorySecrets())
        quick = QuickTier(url: store.quickURL, sharedURL: store.member.quickURL, key: key, auth: auth, packages: store.main)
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
    /// Files in `slots/` (vaults and decoys alike).
    var slotFiles: [String] {
        ((try? FileManager.default.contentsOfDirectory(atPath: dir.appendingPathComponent("slots").path)) ?? []).sorted()
    }
}

let mac = Device("Test Mac"), phone = Device("Test Phone"), android = Device("Test Android")

let loop = try HostServer(bonjourName: nil, loopbackOnly: true)
let port = try await loop.start()
// A decoy host listed first that owns no sessions: guests must try it,
// get `error`, and move on.
let decoy = try HostServer(bonjourName: nil, loopbackOnly: true)
let decoyPort = try await decoy.start()
func ep(_ p: UInt16) -> NWEndpoint { .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: p)!) }
let locator = FixedHosts(hosts: [("decoy", ep(decoyPort)), ("loop", ep(port))])
print("host listening on 127.0.0.1:\(port), decoy on \(decoyPort)")

// ---------------------------------------------------------------- setup
print("-- setup (Mac hosts)")
/// Three-device setup of the vault `typed` (as typed on the Mac). The
/// phones take the name from the QR. Saves on all three, as the apps do.
func setup(_ typed: String, decoy: Bool = true) async throws -> SetupHost.Result {
    let setupQR = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
    var hostHooks = SetupHostHooks()
    hostHooks.showQR = { slot, q in setupQR[slot]!.resolve(q) }
    let seen = [mac.name: Joins(), phone.name: Joins(), android.name: Joins()]
    joins.value = seen
    hostHooks.progress = { seen[mac.name]!.add($0) }
    let macFound = try mac.find(typed)
    let setupTask = Task { try await SetupHost.run(server: loop, identity: mac.identity, store: mac.store,
                                                   name: typed, slot: macFound.slot,
                                                   decoySlot: decoy ? macFound.decoySlot : nil, deviceName: mac.name,
                                                   hooks: hostHooks) }
    func guest(_ d: Device, _ n: UInt8) -> Task<SetupGuest.Result, Error> {
        Task {
            let scanned = try splitQr(text: try await setupQR[n]!.wait())
            let found = try d.find(scanned.vaultName)
            var hooks = SetupGuestHooks()
            hooks.progress = { seen[d.name]!.add($0) }
            return try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: found.slot,
                                            decoySlot: decoy ? found.decoySlot : nil, deviceName: d.name,
                                            identity: d.identity, locator: locator, hooks: hooks)
        }
    }
    let phoneSetup = guest(phone, 2), androidSetup = guest(android, 3)
    let (macSetup, phoneNew, androidNew) = try await withTimeout(60) {
        try await (setupTask.value, phoneSetup.value, androidSetup.value)
    }
    try phone.store.saveSetup(phoneNew.stored, decoy: phoneNew.decoy)
    try android.store.saveSetup(androidNew.stored, decoy: androidNew.decoy)
    // The first vault on a device becomes its main vault.
    for (d, v) in [(mac, macSetup.stored), (phone, phoneNew.stored), (android, androidNew.stored)] where !d.store.hasMain {
        try d.store.setMain(v.vault)
    }
    return macSetup
}
check(mac.slotFiles.isEmpty && !mac.store.hasMain, "a new device has no slots and no main vault")
check(try mac.find("main").vault == nil, "a device with no vault opens nothing, whatever the name")
let macSetup = try await setup(" Main ")
try mac.reload(); try phone.reload(); try android.reload()
check(phone.stored.deviceId == 2 && android.stored.deviceId == 3, "phones got ids 2 and 3 in scan order")
do {
    let all: [UInt8: String] = [1: mac.name, 2: phone.name, 3: android.name]
    let j = joins.value!
    check([mac.name, phone.name, android.name].allSatisfy { j[$0]!.last == JoinProgress(joined: all, complete: true) },
          "the join picture ends with all three names on every device")
    check(j[mac.name]!.seen.first == JoinProgress(joined: [1: mac.name])
          && j[mac.name]!.seen.map(\.joined.count) == [1, 2, 3, 3],
          "on the Mac the dots fill one by one, the Mac's first")
    check(j[phone.name]!.seen.first?.joined == [1: mac.name, 2: phone.name],
          "the first phone sees the Mac and itself, then the second phone")
    check(JoinProgress(joined: [1: "a", 2: "b"]).edge(1, 2) && !JoinProgress(joined: [1: "a", 2: "b"]).edge(1, 3)
          && !JoinProgress(joined: all, newcomer: 3).edge(1, 3) && JoinProgress(joined: all, newcomer: 3).edge(1, 2)
          && JoinProgress(joined: all, newcomer: 3, complete: true).edge(2, 3),
          "a line fills when both ends joined, the new device's only when complete")
    check(JoinProgress.parse(["1": " Mac ", "4": "x", "2": "", "3": 5]) == [1: "Mac"],
          "received names: ids 1 to 3, trimmed, empty dropped")
    check(mac.stored.names[2] == phone.name && phone.stored.names[3] == android.name,
          "setup keeps the names the devices sent")
}
check(mac.stored.roster == phone.stored.roster && mac.stored.roster == android.stored.roster, "all three store the same roster")
check(mac.stored.vaultPublicKey == phone.stored.vaultPublicKey && mac.stored.vaultPublicKey == android.stored.vaultPublicKey,
      "all three derived the same vault key")
check(try mac.stored.vault.toBytes() == phone.stored.vault.toBytes(), "all three store the same vault")
check(mac.stored.name == "main" && phone.stored.name == "main", "the phones took the vault's name from the QR")
check(mac.store.isMain(mac.stored.vault) && phone.store.hasMain && android.store.hasMain, "the first vault is each device's main vault")
let decoysAtStart = mac.slotFiles.count - 2
check((5...11).contains(decoysAtStart) && mac.slotFiles.allSatisfy { $0.count == 64 },
      "the Mac's slots: the vault and its decoy vault among \(decoysAtStart) fillers, all named alike")

// The Mac lands unlocked: open its session straight from setup.
let macStates = Box<UnlockedDevice.State>()
let macAfterSetup = try await UnlockedDevice.start(stored: macSetup.stored, unlocked: macSetup.unlocked, store: mac.store,
                                                   outcome: nil, quick: mac.quick, grant: nil,
                                                   onState: { macStates.value = $0 })
check(await macAfterSetup.session.contents.entries.isEmpty && macStates.value?.linkedTo == nil,
      "Mac lands unlocked on an empty vault, not linked")
check(await eventually { macStates.value?.rebuilds == 1 } && mac.auth.count == 0,
      "empty quick-store rebuild needs no user check")
try await macAfterSetup.save(EntryList.new(site: "first.example", username: "u", password: "p1", notes: "n"))
check(await macAfterSetup.session.contents.entries.map(\.host) == ["first.example"], "Mac saves an entry straight after setup")
check(await eventually { macStates.value?.rebuilds == 2 } && mac.auth.count == 1,
      "Mac's first rebuild with a site asks once (\(mac.auth.count))")
let firstGet = try await mac.quick.get(site: "https://first.example/login")
check(firstGet == [Credential(username: "u", password: "p1", notes: "n")]
      && mac.auth.count == 2, "Get on the Mac finds it, with a fresh user check (\(firstGet), \(mac.auth.count) checks)")
macAfterSetup.lock()
try mac.reload()

// ---------------------------------------------------------------- locked saves
print("-- locked Get / Add")
let phoneGetsBefore = phone.auth.count
try await phone.quick.lockedAdd(EntryList.new(site: "login.bank.com", username: "alice", password: "hunter2"),
                                main: phone.store.main)
check(phone.auth.count == phoneGetsBefore + 1, "locked Add asks once")
check(try phone.load("main")!.log.toBytes() == phone.stored.log.toBytes(), "a locked save waits in the inbox, not in the slot")
check(try await phone.quick.get(site: "www.bank.com") == [Credential(username: "alice", password: "hunter2")],
      "Get finds the locked save at once on the same device")
check(try await phone.quick.get(site: "other.org") == [], "Get for an unknown site returns none")
check(try await phone.quick.get(site: "  ") == nil, "Get for something that is not a site returns nil")
check(phone.auth.count == phoneGetsBefore + 4 - 1, "each Get asks once (\(phone.auth.count - phoneGetsBefore) checks)")
try await android.quick.lockedAdd(EntryList.new(site: "mail.example", username: "alice", password: "mail-pw"),
                                  main: android.store.main)
android.auth.refuse = true
do {
    _ = try await android.quick.get(site: "mail.example")
    check(false, "a cancelled user check must fail the Get")
} catch {
    check(error is AuthCancelled, "a cancelled user check fails the Get")
}
android.auth.refuse = false
try phone.reload(); try android.reload()

// ---------------------------------------------------------------- unlock
struct Pair {
    let host: UnlockedDevice, guest: UnlockedDevice
    let hostState: Box<UnlockedDevice.State>, guestState: Box<UnlockedDevice.State>
    let askedName: String
    /// The host keeps listening while linked.
    let server: HostServer
    let port: UInt16
    func lock() { guest.lock(); host.lock(); server.stop() }
}

/// `host` shows the unlock QR, `guest` scans it. `vault` is what the host's
/// user typed; the guest takes it from the QR.
func unlock(host: Device, guest: Device, vault: String = "main", approve: Bool = true,
            hostTiming: Link.Timing = Link.Timing(), guestTiming: Link.Timing = Link.Timing(),
            guestPausesPings: Bool = false) async throws -> Pair {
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
    do { (ho, go) = try await withTimeout(30) { try await (h.value, g.value) } } catch { server.stop(); throw error }
    let hs = Box<UnlockedDevice.State>(), gs = Box<UnlockedDevice.State>()
    // As the apps do: only the main vault takes the inbox and feeds the quick store.
    let hostMain = host.store.isMain(hostStored.vault), guestMain = guest.store.isMain(guestStored.vault)
    if hostMain { try host.store.main.importProposals(into: hostStored, store: host.store) }
    if guestMain { try guest.store.main.importProposals(into: guestStored, store: guest.store) }
    let hd = try await UnlockedDevice.start(stored: hostStored, unlocked: ho.unlocked, store: host.store, outcome: ho,
                                            quick: hostMain ? host.quick : nil, grant: nil, linkTiming: hostTiming,
                                            onState: { hs.value = $0 })
    // The guest's approval check covers its rebuilds.
    let gd = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: guest.store, outcome: go,
                                            quick: guestMain ? guest.quick : nil, grant: AuthGrant(context: nil), linkTiming: guestTiming,
                                            onState: { gs.value = $0 })
    if guestPausesPings { gd.currentLink?.pausePings = true }
    return Pair(host: hd, guest: gd, hostState: hs, guestState: gs, askedName: asked.value ?? "", server: server, port: p)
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

print("-- Mac hosts, phone scans")
let macGuestAuthBefore = phone.auth.count
let a = try await unlock(host: mac, guest: phone)
check(a.askedName == "Test Mac", "phone asks \"Unlock with \(a.askedName)?\"")
check(a.hostState.value?.linkedTo == "Test Phone" && a.guestState.value?.linkedTo == "Test Mac",
      "both show linked: Mac \"Linked to \(a.hostState.value?.linkedTo ?? "-")\", phone \"Linked to \(a.guestState.value?.linkedTo ?? "-")\"")
check(await settled(a), "both unlocked with identical entries and logs")
let aHosts = await a.host.session.contents.entries.map(\.host)
check(aHosts == ["first.example", "login.bank.com"], "the list has the Mac's entry and the phone's accepted locked save: \(aHosts)")
check(await eventually { a.hostState.value?.lastSync != nil && a.guestState.value?.lastSync != nil }, "both record a sync time")
check(try mac.load("main")!.names[2] == "Test Phone" && phone.load("main")!.names[1] == "Test Mac",
      "both remember the other's name, inside the slot")
check(try mac.load("main")!.addrs.all.isEmpty && phone.load("main")!.addrs.all.isEmpty,
      "without Tailscale no addresses are sent or kept")
do {
    // While linked the host still listens: a second scanner's hello gets a plain error.
    let probe = FramedConnection(endpoint: ep(a.port))
    try await probe.start()
    try probe.send(["t": "hello", "sid": Wire.hex(Wire.random(16)), "response": Wire.b64(Data([1]))])
    let reply = try await withTimeout(5) { try await probe.receive() }
    probe.close()
    check(reply.t == "error" && reply["reason"] as? String == "unknown session",
          "while linked, the host answers another hello with plain error \"unknown session\"")
}

// Edit on the Mac -> appears on the phone through `changed`.
try await a.host.save(EntryList.new(site: "shop.example", username: "bob", password: "shop-pw"))
let aSettled1 = await settled(a)
let phoneHasShop = await a.guest.session.contents.entries.contains { $0.host == "shop.example" }
check(aSettled1 && phoneHasShop, "an add on the Mac appears on the phone")
// Edit on the phone -> appears on the Mac.
let bank = await a.guest.session.contents.entries.first { $0.host == "login.bank.com" }!
try await a.guest.save(EntryList.edited(bank, site: bank.host, username: "alice", password: "hunter3", notes: "edited", quick: true))
check(await settled(a), "logs converge after a phone edit")
let macBank = await a.host.session.contents.entries.first { $0.id == bank.id }
check(macBank?.password == "hunter3" && macBank?.notes == "edited" && macBank?.createdAt == bank.createdAt,
      "an edit on the phone appears on the Mac, keeping id and date added")
// Delete on the phone -> gone on the Mac.
let first = await a.guest.session.contents.entries.first { $0.host == "first.example" }!
try await a.guest.delete(first)
let aSettled2 = await settled(a)
let macHasFirst = await a.host.session.contents.entries.contains { $0.host == "first.example" }
check(aSettled2 && !macHasFirst, "a delete on the phone removes it on the Mac")
let marker = VaultOps.deletionMarker(first)
check(marker.id == first.id && marker.deleted && marker.host.isEmpty && marker.username.isEmpty && marker.password.isEmpty
      && marker.notes.isEmpty && !marker.quick && marker.createdAt == first.createdAt,
      "a delete marker keeps the id and blanks host, username, password, notes and quick")
let future = EntryList.new(site: "future.example", username: "f", password: "f", now: VaultOps.now() + 1000)
try await a.host.save(future)
let futureSaved = await a.host.session.contents.entries.first { $0.id == future.id }
check(futureSaved?.updatedAt == future.updatedAt + 1, "an edit sets updatedAt = max(now, old + 1)")
try await a.host.delete(futureSaved!)
check(await eventually { await !a.guest.session.contents.entries.contains { $0.host == "future.example" } }, "a delete on the Mac reaches the phone")
check(await eventually { a.guestState.value.map { $0.rebuilds >= 4 } ?? false },
      "the phone rebuilt its quick store after each change (\(a.guestState.value?.rebuilds ?? 0) rebuilds)")
check(phone.auth.count == macGuestAuthBefore, "phone rebuilds ran under the unlock approval's check: no extra prompt")
let macAuthBeforeGet = mac.auth.count
check(await eventually { (try? await mac.quick.get(site: "bank.com")) == [Credential(username: "alice", password: "hunter3", notes: "edited")] },
      "the Mac's quick store follows the synced edit")
check(await eventually { (try? await phone.quick.get(site: "first.example")) == [] }, "the phone's quick store drops the deleted site")
check(mac.auth.count > macAuthBeforeGet, "every Get asks again (\(mac.auth.count - macAuthBeforeGet) Gets, \(mac.auth.count - macAuthBeforeGet) checks)")

// A rebuild the user declines leaves the store stale; the next Get
// rebuilds it under its own single check.
do {
    let staleDev = Device("Stale")
    staleDev.auth.refuse = true
    let st = Box<UnlockedDevice.State>()
    let sd = try await UnlockedDevice.start(stored: try mac.load("main")!, unlocked: a.host.session.unlocked, store: nil, outcome: nil,
                                            quick: staleDev.quick, grant: nil, onState: { st.value = $0 })
    check(await eventually { sd.staleEntries() != nil }, "a declined rebuild marks the quick store stale")
    staleDev.auth.refuse = false
    let before = staleDev.auth.count
    let got = try await staleDev.quick.get(site: "bank.com", rebuildFirst: sd.staleEntries())
    sd.markFresh()
    check(got == [Credential(username: "alice", password: "hunter3", notes: "edited")] && staleDev.auth.count == before + 1,
          "the next Get rebuilds and finds the login with one check")
    sd.lock(sendBye: false)
}

// `bye`: the phone locks; the Mac stays unlocked but not linked.
a.guest.lock()
check(await eventually { a.hostState.value?.linkEnd == .bye && a.hostState.value?.linkedTo == nil },
      "phone locks: Mac shows not linked (\(String(describing: a.hostState.value?.linkEnd)))")
try await a.host.save(EntryList.new(site: "after.example", username: "c", password: "after-pw"))
check(await a.host.session.contents.entries.contains { $0.host == "after.example" }, "Mac is still unlocked and can save")
a.lock()
try mac.reload(); try phone.reload()

print("-- phone hosts, phone scans")
let b = try await unlock(host: phone, guest: android)
check(b.askedName == "Test Phone" && b.hostState.value?.linkedTo == "Test Android", "phone host and phone guest link by name")
check(await settled(b), "both phones unlocked with identical entries")
let bHosts = Set(await b.guest.session.contents.entries.map(\.host))
check(bHosts == ["login.bank.com", "shop.example", "mail.example"],
      "the second phone gets the first phone's synced entries and its own locked save: \(bHosts.sorted())")
let shop = await b.guest.session.contents.entries.first { $0.host == "shop.example" }!
try await b.guest.save(EntryList.edited(shop, site: shop.host, username: "bob", password: "shop-2", notes: "", quick: false))
let bSettled = await settled(b)
let hostShop = await b.host.session.contents.entries.first { $0.id == shop.id }
check(bSettled && hostShop?.password == "shop-2", "an edit on the guest phone appears on the host phone")
// Dropped connection: the guest's socket closes without `bye`.
b.guest.currentLink?.channel.conn.close()
check(await eventually { b.hostState.value?.linkEnd == .lost && b.guestState.value?.linkEnd == .lost },
      "dropped connection: both show not linked (host \(String(describing: b.hostState.value?.linkEnd)))")
check((await b.host.session.contents.entries.count) == 3, "the host phone stays unlocked")
b.lock()
try phone.reload(); try android.reload()

print("-- ping keeps an idle link up; silence loses it (timers scaled down)")
let fast = Link.Timing(ping: 0.3, lost: 1.5, tick: 0.1)
let k = try await unlock(host: mac, guest: phone, hostTiming: fast, guestTiming: fast)
check(await settled(k), "Mac and phone link again")
try await Task.sleep(nanoseconds: 3_500_000_000)
check(k.hostState.value?.linkedTo != nil && k.guestState.value?.linkedTo != nil,
      "with pings both ways the link stays up past twice the lost time")
k.lock()
try mac.reload(); try phone.reload()
let c = try await unlock(host: mac, guest: android, hostTiming: fast, guestTiming: Link.Timing(), guestPausesPings: true)
check(await settled(c), "Mac and second phone sync (Mac gets the phones' changes)")
check(await c.host.session.contents.entries.first { $0.id == shop.id }?.password == "shop-2",
      "a change made between the two phones reaches the Mac at its next unlock")
try await Task.sleep(nanoseconds: 1_000_000_000)
check(c.hostState.value?.linkedTo != nil, "still linked before the lost time")
check(await eventually(5) { c.hostState.value?.linkEnd == .lost }, "no frame for the lost time: Mac shows not linked")
c.lock()
try mac.reload(); try android.reload()

print("-- pending saves through the link")
try await phone.quick.lockedAdd(EntryList.new(site: "bank.com", username: "alice", password: "new-pw"),
                                main: phone.store.main)
try phone.reload()
let d = try await unlock(host: mac, guest: phone)
check(await settled(d), "Mac and phone settle")
let pend = await d.host.session.contents.pending
check(pend.count == 1 && pend[0].username == "alice" && pend[0].password == "new-pw",
      "a locked change to an existing login is a pending save on both: \(EntryList.pendingTitle(pend.count))")
check(await d.guest.session.contents.pending.count == 1, "the phone shows the same pending save")
try await d.guest.resolve(pend[0], .update(entryId: pend[0].matches[0]))
check(await settled(d), "both settle after Update")
let updated = await d.host.session.contents
check(updated.pending.isEmpty && updated.entries.first { $0.id == pend[0].matches[0] }?.password == "new-pw",
      "Update on the phone updates the entry on the Mac and clears the banner")
d.lock()
try mac.reload(); try phone.reload()

print("-- AutoFill extension: Get and Save through the shared container")
let group = SharedContainer(dir: tmp.appendingPathComponent("group"))
try group.publish(android.stored.vault)
check(QuickKeyLoader.load(MemorySecrets(), create: false) == nil, "the extension never creates a device key")
let extSecrets = MemorySecrets()
let extKey = QuickKeyLoader.load(extSecrets, create: true)!
check(QuickKeyLoader.load(extSecrets, create: false)?.storage == extKey.storage, "the extension loads the app's device key")
let extTier = QuickTier(url: group.quickURL, key: android.key, auth: android.auth)
// As the share sheet's New login saves it: the shared address is the login page.
try await extTier.lockedAdd(EntryList.new(site: "https://news.example/login", username: "dan", password: "news-pw",
                                          loginPage: "https://jo:pw@News.example/login?next=/home#form"), main: group)
check(try await extTier.get(site: "news.example") == [Credential(username: "dan", password: "news-pw")],
      "a save from the extension is fillable at once")
check(try group.importProposals(into: android.stored, store: android.store) == 1, "the app imports the extension's save")
check(try group.importProposals(into: android.stored, store: android.store) == 0, "and only once")
try android.reload()
let x = try await unlock(host: mac, guest: android)
let xSettled = await settled(x)
let macHasNews = await x.host.session.contents.entries.contains { $0.host == "news.example" && $0.username == "dan" }
check(xSettled && macHasNews, "the extension's save joins the vault at the next unlock, on both devices")
let newsPages = await [x.host.session.contents.entries, x.guest.session.contents.entries]
    .map { $0.first { $0.host == "news.example" }?.loginUrl }
check(newsPages == ["https://news.example/login", "https://news.example/login"],
      "its login page comes with it, without the query, fragment or credentials (\(newsPages))")
x.lock()
try mac.reload(); try android.reload()

print("-- a locked change from a device that has not seen the entry yet")
// The Mac adds a login while linked only to the phone; the second phone
// has never seen it, then saves a different password for it while locked.
let y1 = try await unlock(host: mac, guest: phone)
_ = await settled(y1)
try await y1.host.save(EntryList.new(site: "solo.example", username: "zoe", password: "old-solo"))
_ = await settled(y1)
y1.lock()
try mac.reload(); try phone.reload()
try await android.quick.lockedAdd(EntryList.new(site: "solo.example", username: "zoe", password: "new-solo"),
                                  main: android.store.main)
try android.reload()
let y2 = try await unlock(host: mac, guest: android)
let y2Settled = await settled(y2)
let solo = await y2.host.session.contents.entries.filter { $0.host == "solo.example" }
let soloPending = await y2.host.session.contents.pending.filter { $0.host == "solo.example" }
check(y2Settled && solo.count == 1 && solo[0].password == "old-solo" && soloPending.count == 1,
      "it is a pending save on both, not a second entry (\(solo.count) entries, \(soloPending.count) pending)")
y2.lock()
try mac.reload(); try android.reload()

print("-- denied, unknown device")
do {
    _ = try await unlock(host: mac, guest: phone, approve: false)
    check(false, "a denied unlock must fail")
} catch {
    check(FailureText.describe(error) == "Denied", "phone denies: the unlock fails with \"\(FailureText.describe(error))\"")
}
let strangerQR = try SessionInitiator(purpose: .unlock, identity: SoftwareIdentity()).qr()
do {
    _ = try await UnlockGuest.run(qr: strangerQR, identity: phone.identity, stored: phone.stored, name: "x",
                                  locator: locator, approve: { _ in true })
    check(false, "a stranger's QR must be refused")
} catch {
    check(FailureText.describe(error) == "Not one of your devices", "guest refuses an unlock QR from an unknown device")
}
do {
    // A stranger answers the Mac's unlock QR.
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    let shown = OneShot<String>()
    let host = Task { try await UnlockHost.run(server: server, identity: mac.identity, stored: mac.stored, name: "m",
                                               showQR: { shown.resolve($0) }) }
    let q = try splitQr(text: try await shown.wait()).qr
    let responder = try SessionResponder(qr: q, identity: SoftwareIdentity(), allowedPeers: nil)
    let info = try readOffer(qr: q)
    do {
        _ = try await HostConnector.connect(locator: FixedHosts(hosts: [("m", ep(p))]), sid: info.sessionId,
                                            response: responder.response(),
                                            complete: { try responder.complete(finishMessage: $0) }, timeout: 3)
        check(false, "the host must refuse a stranger")
    } catch {
        check((error as? ProtocolError) == .remote("unknown device"), "the stranger gets error \"unknown device\" (\(error))")
    }
    check(true, "stranger's hello is refused")
    do { _ = try await host.value; check(false, "host must fail") } catch {
        check(FailureText.describe(error) == "Not one of your devices", "host refuses an unknown device")
    }
    server.stop()
}

print("-- setup failure")
do {
    let q = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
    var h = SetupHostHooks()
    h.showQR = { slot, x in q[slot]!.resolve(x) }
    let failStore = VaultStore(dir: tmp.appendingPathComponent("fail"), secrets: MemorySecrets())
    let failKey = SoftwareQuickKey().provider(AuthGrant(context: nil))
    let failSlot = try failStore.slot(name: "fail", key: failKey)
    let host = Task { try await SetupHost.run(server: loop, identity: SoftwareIdentity(), store: failStore,
                                              name: "fail", slot: failSlot, hooks: h) }
    let first = Task {
        let scanned = try splitQr(text: try await q[2]!.wait())
        return try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: try phone.slot("fail"),
                                        identity: SoftwareIdentity(), locator: locator, hooks: SetupGuestHooks())
    }
    // The second phone connects and then drops before `confirmed`.
    let second = Task {
        let qr = try splitQr(text: try await q[3]!.wait()).qr
        let r = try SessionResponder(qr: qr, identity: SoftwareIdentity(), allowedPeers: nil)
        let ch = try await HostConnector.connect(locator: locator, sid: try readOffer(qr: qr).sessionId,
                                                 response: r.response(), complete: { try r.complete(finishMessage: $0) })
        ch.close()
    }
    _ = try? await second.value
    var errors = 0
    do { _ = try await withTimeout(20) { try await host.value } } catch { errors += 1 }
    do { _ = try await withTimeout(20) { try await first.value } } catch { errors += 1 }
    check(errors == 2, "a phone dropping mid-setup fails setup on the Mac and the other phone")
    check((try failStore.load(failSlot, name: "fail")) == nil && !failStore.hasMain, "failed setup leaves nothing stored")
}

print("-- the decoy vault")
try mac.reload(); try phone.reload(); try android.reload()
/// Waits until the device's decoy vault has been brought up to date.
func decoyKept(_ d: UnlockedDevice) async -> Bool {
    let before = await d.session.decoyRuns
    return await eventually { await d.session.decoyRuns > before }
}
do {
    let wrong = try mac.find("not the name")
    check(try wrong.vault?.isDecoy == true && wrong.vault?.vault.toBytes() != mac.stored.vault.toBytes()
          && mac.find(" MAIN ").vault?.isDecoy == false, "the right name opens the vault, any other name the decoy vault")
    check(try phone.find("x").vault?.isDecoy == true && android.find("y").vault?.isDecoy == true,
          "both phones have held the decoy vault since setup")
    check(try !mac.store.isMain(wrong.vault!.vault), "the decoy vault is never the main vault")
}
do {
    // Fillers are written once, a vault's slot often: times and file ids
    // must not single out the live slots (VaultStore.level).
    let fm = FileManager.default
    let slots = mac.dir.appendingPathComponent("slots")
    func look() throws -> (times: Set<[Date?]>, ids: Set<Int>) {
        let attrs = try fm.contentsOfDirectory(at: slots, includingPropertiesForKeys: nil)
            .map { try fm.attributesOfItem(atPath: $0.path) }
        return (Set(attrs.map { [$0[.modificationDate] as? Date, $0[.creationDate] as? Date] }),
                Set(attrs.compactMap { ($0[.systemFileNumber] as? NSNumber)?.intValue }))
    }
    let before = try look()
    try await Task.sleep(nanoseconds: 1_100_000_000)
    try mac.store.save(mac.stored)
    let saved = try look()
    check(saved.times.count == 1 && saved.ids.count == mac.slotFiles.count && saved.ids.isDisjoint(with: before.ids),
          "after a save every slot file is new and has the same creation and modification time")
    let quickWas = try? Data(contentsOf: mac.store.quickURL)
    try (quickWas ?? Data([1])).write(to: mac.store.quickURL)
    try await Task.sleep(nanoseconds: 1_100_000_000)
    mac.store.level()
    let q = try fm.attributesOfItem(atPath: mac.store.quickURL.path)
    check(try look().times == [[q[.modificationDate] as? Date, q[.creationDate] as? Date]],
          "an unlock gives the quick store the slots' times")
    if quickWas == nil { try fm.removeItem(at: mac.store.quickURL) }
}
// A wrong name on the host: the QR carries it, so the guest opens its decoy too.
let dq = try await unlock(host: mac, guest: phone, vault: "wrong name")
check(await settled(dq), "a wrong name unlocks like any name")
let dqEntries = await dq.host.session.contents.entries
check(dqEntries.isEmpty && dq.host.session.stored.isDecoy && dq.guest.session.stored.isDecoy,
      "both are in the decoy vault, which starts empty")
let dqLooksReal = await eventually {
    let h = await dq.host.session.contents.decoy, g = await dq.guest.session.contents.decoy
    return h?.ids == [] && g?.ids == []
}
let dqSlots = mac.slotFiles
check(dqLooksReal && dq.hostState.value?.rebuilds == 0 && dqSlots == mac.slotFiles,
      "like any vault it has a decoy state, with nothing in it; it makes no vault of its own and leaves the quick store alone")
dq.lock()

// The real vault chooses what the decoy shows.
let r1 = try await unlock(host: mac, guest: phone)
_ = await settled(r1)
let harmless = await r1.host.session.contents.entries.first { $0.host == "login.bank.com" }!
let r1Count = await r1.host.session.contents.entries.count
let r1Ids = await r1.host.session.contents.decoy?.ids
check(r1Ids == [], "the real vault has a decoy with nothing in it yet")
try await r1.host.setDecoy(harmless.id, true)
check(await settled(r1), "choosing an item syncs")
let r1Guest = await r1.guest.session.contents
check(r1Guest.decoy?.ids == [harmless.id] && r1Guest.entries.count == r1Count,
      "the linked phone sees the item marked for the decoy; the list itself is unchanged")
_ = await decoyKept(r1.host); _ = await decoyKept(r1.guest)
r1.lock()
// The Mac and the third device open the decoy: the Mac has the copy, the
// third device gets it over the link.
let d2 = try await unlock(host: mac, guest: android, vault: "anything else")
check(await settled(d2), "the decoy vault syncs like any vault")
let d2Entries = await d2.guest.session.contents.entries
check(d2Entries.map(\.id) == [harmless.id] && d2Entries[0].host == "login.bank.com"
      && d2Entries[0].password == harmless.password && !d2Entries[0].quick,
      "the decoy holds the chosen login and nothing else: \(d2Entries.map(\.host))")
d2.lock()
// Changing the login in the real vault changes its decoy copy; taking it out removes it.
let r2 = try await unlock(host: phone, guest: mac)
_ = await settled(r2)
try await r2.host.save(EntryList.edited(harmless, site: harmless.host, username: harmless.username, password: "changed-pw",
                                        notes: harmless.notes, quick: harmless.quick))
check(await settled(r2), "an edit in the real vault syncs")
_ = await decoyKept(r2.host); _ = await decoyKept(r2.guest)
r2.lock()
let d3 = try await unlock(host: phone, guest: mac, vault: "nope")
_ = await settled(d3)
let d3Password = await d3.host.session.contents.entries.first?.password
check(d3Password == "changed-pw", "the decoy copy follows an edit made in the real vault")
let d3History = await d3.host.session.contents.entries.first?.passwordHistory
check(d3History?.isEmpty == true, "and has no password history: the real vault's earlier password stays out of the decoy")
// The decoy's own "Show in decoy" works on its screen, and changes nothing real.
let d3Entry = await d3.host.session.contents.entries[0]
try await d3.host.setDecoy(d3Entry.id, true)
_ = await settled(d3)
let d3Marked = await d3.guest.session.contents.decoy?.ids
check(d3Marked == [d3Entry.id], "inside the decoy vault, marking an item for the decoy behaves as in a real vault")
// An edit made inside the decoy is undone by the next real unlock.
try await d3.host.save(EntryList.new(site: "made-in-decoy.example", username: "x", password: "y"))
_ = await settled(d3)
d3.lock()
let r3 = try await unlock(host: mac, guest: phone)
_ = await settled(r3)
_ = await decoyKept(r3.host); _ = await decoyKept(r3.guest)
try await r3.guest.setDecoy(harmless.id, false)
check(await settled(r3), "taking the item out syncs")
_ = await decoyKept(r3.host); _ = await decoyKept(r3.guest)
let r3Entries = await r3.host.session.contents.entries
check(r3Entries.contains { $0.id == harmless.id && $0.password == "changed-pw" }
      && !r3Entries.contains { $0.host == "made-in-decoy.example" },
      "the real vault keeps the login and never sees what was typed into the decoy")
check(r3Entries.first { $0.id == harmless.id }?.passwordHistory.first?.password == harmless.password,
      "the real vault keeps the replaced password in the login's history")
r3.lock()
let d4 = try await unlock(host: mac, guest: phone, vault: "x")
_ = await settled(d4)
let d4Entries = await d4.host.session.contents.entries
check(d4Entries.isEmpty, "the decoy is empty again: \(d4Entries.map(\.host))")
d4.lock()
do {
    // A vault from before the decoy existed gets one at its first unlock.
    let pre = Device("Pre")
    let nv = try createVaultUnlocked(share: mac.stored.share)
    let found = try pre.find("before")
    let stored = StoredVault(name: "before", slot: found.slot, deviceId: 1, roster: mac.stored.roster, vault: nv.vault,
                             share: mac.stored.share, log: VaultLog(), decoySlot: found.decoySlot)
    try pre.store.save(stored)
    check(try pre.find("other").vault == nil, "before its first unlock such a device has no decoy vault")
    let u = try await UnlockedDevice.start(stored: stored, unlocked: nv.unlocked, store: pre.store, outcome: nil,
                                           quick: nil, grant: nil, onState: { _ in })
    let made = await eventually { (try? pre.find("other").vault?.isDecoy) == true }
    let preState = await u.session.contents
    check(made && preState.decoy?.ids == [] && preState.entries.isEmpty, "its first unlock creates the decoy vault")
    let count = pre.slotFiles.count
    u.lock()
    // Delete vault pressed inside the decoy: everything goes.
    try pre.store.setMain(nv.vault)
    check(try pre.find("whatever").vault?.isDecoy == true && pre.store.hasMain, "the decoy opens; the device has a main vault")
    pre.store.deleteEverything()
    check(try pre.find("before").vault == nil && pre.find("whatever").vault == nil && !pre.store.hasMain
          && (5...11).contains(pre.slotFiles.count),
          "Delete vault in the decoy leaves no vault under any name, only new fillers")
    _ = count
}

print("-- activity")
do {
    // docs/SPEC.md 6.19: locked events sealed into the box, read only by an
    // unlocked vault; the decoy shows only what it may, and looks the same.
    try phone.reload()
    final class ActivityClock: @unchecked Sendable { var t = 1000.0 }
    let clock = ActivityClock()
    let tier = QuickTier(url: phone.store.quickURL, key: phone.key, auth: phone.auth,
                         throttle: GetThrottle(secrets: MemorySecrets(), clock: { clock.t }), activity: phone.store.main)
    let boxURL = phone.store.main.activityURL
    let size = Int(activityBoxSize())
    check((try? Data(contentsOf: boxURL))?.count == size && (try? Data(contentsOf: mac.store.main.activityURL))?.count == size,
          "every device with a main vault has an activity box, all of one size")
    // Locked: a Get that finds, Gets that find nothing, a locked Add, a refused Get.
    let found = try await tier.findWithFiles(site: "bank.com") ?? []
    _ = try await tier.findWithFiles(site: "nowhere-at-all.example")
    try await tier.lockedAdd(EntryList.new(site: "activity-add.example", username: "act", password: "act-pw"),
                             main: phone.store.main)
    for i in 0..<4 { _ = try? await tier.findWithFiles(site: "miss\(i).example") }
    var refused = false
    do { _ = try await tier.findWithFiles(site: "one-more.example") } catch is GetThrottled { refused = true }
    _ = try? await tier.findWithFiles(site: "and-another.example") // refused again at once: not recorded twice
    let locked = try Data(contentsOf: boxURL)
    let lockedText = String(decoding: locked, as: UTF8.self)
    check(!found.isEmpty && refused && locked.count == size
          && !lockedText.contains("bank.com") && !lockedText.contains("activity-add") && !lockedText.contains("get"),
          "locked events go into the box sealed: the same size, nothing readable")

    /// The lines a device's vault shows.
    func lines(_ d: UnlockedDevice) async -> [String] { await d.session.contents.activity.map { activityLine(event: $0) } }
    /// What this device's decoy slot holds, read with the real vault's session.
    func decoyLines(_ d: Device, _ u: UnlockedDevice) async -> [String] {
        let s = u.session.stored
        guard let state = await u.session.contents.decoy, let dv = try? Vault.fromBytes(bytes: state.vault),
              let held = try? d.store.loadDecoy(of: s, vault: state.vault),
              let c = try? u.session.unlocked.openDecoy(decoy: dv).reconcile(vault: dv, log: held.log, now: VaultOps.now())
        else { return [] }
        return c.activity.map { activityLine(event: $0) }
    }
    func count(_ l: [String], _ s: String) -> Int { l.filter { $0 == s }.count }

    let ra = try await unlock(host: mac, guest: phone)
    _ = await settled(ra)
    let want = ["Get for bank.com", "Get found nothing", "Locked Add for activity-add.example",
                "Get refused (too many tries)", "Unlocked with Test Mac"]
    check(await eventually { let l = await lines(ra.guest); return want.allSatisfy(l.contains) },
          "the phone's unlock reads what happened while it was locked")
    check(await eventually { let l = await lines(ra.host); return want.allSatisfy(l.contains) && l.contains("Unlocked with Test Phone") },
          "the Mac shows the phone's events too (synced), and its own unlock")
    let raEvents = await ra.host.session.contents.activity
    check(raEvents.filter { $0.kind == "get_refused" }.count == 1, "a refusal is recorded once per 10 minutes")
    check(raEvents.filter { $0.kind == "add" }.map(\.device) == [2] && raEvents.contains { $0.kind == "unlock" && $0.device == 1 },
          "each event says which device it happened on")
    check(zip(raEvents, raEvents.dropFirst()).allSatisfy { $0.at >= $1.at }, "newest first")
    // The real vault writes the decoy's activity: what it may show, never a real site.
    check(await eventually { await decoyLines(phone, ra.guest).contains("Get refused (too many tries)") },
          "the real unlock gives the decoy vault the refusal")
    let raDecoy = await decoyLines(phone, ra.guest)
    check(!raDecoy.contains { $0.contains("bank.com") || $0.contains("activity-add") || $0.contains("Locked") }
          && raDecoy.contains("Unlocked with Test Mac"),
          "the decoy vault gets the unlocks, never a site it does not hold or a locked Add: \(raDecoy)")
    try await Task.sleep(nanoseconds: 500_000_000)
    ra.lock()
    let afterReal = try Data(contentsOf: boxURL)

    // A wrong name: the decoy vault, which leaves the box exactly as it was.
    let da = try await unlock(host: phone, guest: mac, vault: "a wrong name")
    _ = await settled(da)
    check(await eventually { await lines(da.host).contains("Unlocked with Test Mac") }, "the decoy vault records its own unlock")
    let dl = await lines(da.host)
    check(!dl.contains { $0.contains("bank.com") || $0.contains("activity-add") || $0.contains("Locked") || $0.contains("decoy") }
          && dl.contains("Get refused (too many tries)") && dl.contains("Get found nothing"),
          "inside the decoy the list has the same kind of rows, and no real site: \(dl)")
    try await Task.sleep(nanoseconds: 500_000_000)
    da.lock()
    check(try Data(contentsOf: boxURL) == afterReal, "a decoy unlock does not change the box")

    // A refusal made now reaches the decoy straight from the box, as the real vault's.
    clock.t += 700
    _ = try? await tier.findWithFiles(site: "late.example") // one more miss is allowed by now
    _ = try? await tier.findWithFiles(site: "later.example") // refused, and recorded: 10 minutes since the last
    let db = try await unlock(host: phone, guest: mac, vault: "another wrong name")
    _ = await settled(db)
    check(await eventually { count(await lines(db.host), "Get refused (too many tries)") == 2 },
          "the decoy reads the new refusal from the box itself")
    try await Task.sleep(nanoseconds: 300_000_000)
    db.lock()
    let boxBefore = try Data(contentsOf: boxURL)
    let rb = try await unlock(host: mac, guest: phone)
    _ = await settled(rb)
    check(await eventually { count(await lines(rb.guest), "Get refused (too many tries)") == 2 },
          "the real vault shows the same refusals: \(await lines(rb.guest).filter { $0.contains("refused") })")
    check(await eventually { await lines(rb.host).contains("In the decoy vault: Unlocked with Test Mac") },
          "the owner sees that the decoy vault was opened, and with which device")
    try await Task.sleep(nanoseconds: 500_000_000)
    rb.lock()
    check(try Data(contentsOf: boxURL) == boxBefore, "a real unlock that changes nothing in the decoy leaves the box as it was")

    // The bound: the box keeps its size, the list its length.
    for _ in 0..<(Int(activityBoxCells()) + 30) { phone.store.main.recordActivity("get_none") }
    check((try Data(contentsOf: boxURL)).count == size, "the box keeps its size however much happens")
    let rc = try await unlock(host: mac, guest: phone)
    _ = await settled(rc)
    let inBox = try rc.guest.session.unlocked.openActivityBox(activityBox: ActivityBox.fromBytes(bytes: Data(contentsOf: boxURL)),
                                                              device: 2)
    check(inBox.count == Int(activityBoxCells()) && !inBox.contains { $0.kind == "add" },
          "the box holds the newest \(activityBoxCells()) events; older ones were pushed out")
    let shown = await rc.guest.session.contents.activity.count
    check(shown <= Int(activityMaxShown()), "at most \(activityMaxShown()) events are kept: \(shown)")
    try await Task.sleep(nanoseconds: 300_000_000)
    rc.lock()
}

print("-- rename: the Mac hosts, both phones scan")
/// What `guest` does after scanning a rename QR; returns the new name.
func scanRename(_ d: Device, _ qr: String, _ loc: HostLocator) async throws -> String {
    let scanned = try splitQr(text: qr)
    guard let stored = try d.find(scanned.vaultName).vault else { throw VaultNameError.missing }
    let rename = UnlockGuest.Rename(store: d.store, slot: { try d.slot($0) }, renaming: { _ in })
    let answer = try await UnlockGuest.answer(qr: scanned.qr, identity: d.identity, stored: stored, name: d.name,
                                              locator: loc, approve: { _ in true }, rename: rename)
    guard case .renamed(let new) = answer else { throw ProtocolError.unexpected("unlocked") }
    return new
}
/// The Mac renames the vault it opened as `typed` to `new`; `phones` scan in order.
func rename(typed: String, to new: String, phones: [Device]) async throws {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    defer { server.stop() }
    let loc = FixedHosts(hosts: [("mac", ep(p))])
    let stored = try mac.find(typed).vault!
    let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
    let newSlot = try mac.slot(new)
    let host = Task { try await RenameHost.run(server: server, identity: mac.identity, stored: stored, store: mac.store,
                                               newName: new, newSlot: newSlot, name: mac.name,
                                               showQR: { n, q in qrs[n]!.resolve(q) }) }
    var guests: [Task<String, Error>] = []
    for (i, d) in phones.enumerated() {
        let qr = try await withTimeout(10) { try await qrs[UInt8(i + 1)]!.wait() }
        guests.append(Task { try await scanRename(d, qr, loc) })
        // The next QR only appears once this phone is ready.
        if i + 1 < phones.count { _ = try await withTimeout(10) { try await qrs[UInt8(i + 2)]!.wait() } }
    }
    if phones.count < 2 {
        // The second phone never scans: the user cancels on the Mac.
        try await Task.sleep(nanoseconds: 300_000_000)
        host.cancel(); server.stop()
        _ = try? await host.value
        for g in guests { _ = try? await withTimeout(10) { try await g.value } }
        throw ProtocolError.cancelled
    }
    try await withTimeout(20) { try await host.value }
    for g in guests { check(try await withTimeout(10) { try await g.value } == (try normalizeVaultName(name: new)), "a phone reports the new name") }
}
do {
    try mac.reload(); try phone.reload(); try android.reload()
    let logBefore = try mac.stored.log.toBytes()
    let counts = [mac, phone, android].map(\.slotFiles.count)
    // Cancelled after one phone: nothing changes anywhere.
    do { try await rename(typed: "main", to: "half", phones: [phone]); check(false, "a cancelled rename must fail") } catch {
        check(try mac.load("main") != nil && phone.load("main") != nil && mac.load("half") == nil && phone.load("half") == nil
              && [mac, phone, android].map(\.slotFiles.count) == counts, "a rename cancelled before the second phone changes nothing")
    }
    // The same phone twice is refused.
    do { try await rename(typed: "main", to: "twice", phones: [phone, phone]); check(false, "the same phone twice must fail") } catch {
        check(try phone.load("main") != nil && phone.load("twice") == nil, "the second scan must be the other phone")
    }
    try await rename(typed: "main", to: " New Name ", phones: [phone, android])
    let moved = try [mac, phone, android].map { try $0.load("new name") }
    check(try moved.allSatisfy { $0 != nil } && moved[0]!.log.toBytes() == logBefore
          && moved.map { $0!.deviceId } == [1, 2, 3], "all three devices hold the vault under the new name, unchanged")
    check(try [mac, phone, android].allSatisfy { try $0.find("main").vault?.isDecoy == true },
          "the old name now opens the decoy vault on all three")
    check([mac, phone, android].map(\.slotFiles.count) == counts, "the number of slots is unchanged on each")
    check(mac.store.isMain(moved[0]!.vault) && mac.store.hasMain, "it is still the main vault for Get and Add")
    let rn = try await unlock(host: mac, guest: phone, vault: "new name")
    check(await settled(rn) && !rn.host.session.stored.isDecoy, "it unlocks under the new name")
    rn.lock()
    // Rename pressed in the decoy vault: the same steps, and nothing moves.
    try await rename(typed: "some wrong name", to: "other", phones: [android, phone])
    check(try mac.load("other") == nil && phone.load("other") == nil && mac.load("new name") != nil
          && phone.load("new name") != nil && [mac, phone, android].map(\.slotFiles.count) == counts,
          "a rename from the decoy vault runs the same and changes nothing")
    // Back, so the rest of this run keeps its name.
    try await rename(typed: "new name", to: "main", phones: [android, phone])
    check(try mac.load("main") != nil && android.load("main") != nil && mac.load("new name") == nil, "and it can be renamed back")
}

print("-- a second vault, blind")
try mac.reload(); try phone.reload(); try android.reload()
let slotsBefore = (mac.slotFiles, phone.slotFiles)
let quickBefore = (try Data(contentsOf: mac.store.quickURL), try Data(contentsOf: phone.store.quickURL))
let second = try await setup("Second", decoy: false)
check(second.stored.name == "second" && mac.slotFiles.count == slotsBefore.0.count + 1
      && phone.slotFiles.count == slotsBefore.1.count + 1, "the second vault is one more slot on each device")
check(try second.stored.vault.toBytes() != mac.stored.vault.toBytes() && !mac.store.isMain(second.stored.vault)
      && mac.store.isMain(mac.stored.vault), "it is a different vault, and the first one stays the main vault")
check(try mac.load("secund") == nil && mac.load("main second") == nil, "a wrong name finds nothing")
check(try mac.load("  SECOND ")?.deviceId == 1, "the name is found however it is typed")
do {
    // Nothing on disk says "main" or "second", and no file names a vault.
    var all = Data()
    for d in [mac, phone] {
        let e = FileManager.default.enumerator(at: d.dir, includingPropertiesForKeys: nil)!
        for case let f as URL in e.allObjects { all.append(Data(f.lastPathComponent.utf8)); all.append((try? Data(contentsOf: f)) ?? Data()) }
    }
    check(all.range(of: Data("second".utf8)) == nil && all.range(of: Data("Second".utf8)) == nil,
          "no file name or file content holds the vault's name")
}
let secondUnlocked = try await UnlockedDevice.start(stored: second.stored, unlocked: second.unlocked, store: mac.store,
                                                    outcome: nil, quick: nil, grant: nil, onState: { _ in })
try await secondUnlocked.save(EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw"))
secondUnlocked.lock()
let z = try await unlock(host: mac, guest: phone, vault: " second")
check(await settled(z), "Mac and phone unlock the second vault by name")
let zHosts = await z.guest.session.contents.entries.map(\.host)
check(zHosts == ["hidden.example"], "it holds only its own logins: \(zHosts)")
try await z.guest.save(EntryList.new(site: "also-hidden.example", username: "h2", password: "pw2"))
check(await settled(z), "an edit in the second vault syncs")
try await Task.sleep(nanoseconds: 500_000_000)
check(z.hostState.value?.rebuilds == 0 && z.guestState.value?.rebuilds == 0, "a vault that is not the main vault never rebuilds the quick store")
z.lock()
check(try Data(contentsOf: mac.store.quickURL) == quickBefore.0 && Data(contentsOf: phone.store.quickURL) == quickBefore.1,
      "the quick store is untouched by the second vault")
check(try await mac.quick.get(site: "hidden.example") == [], "Get does not see the second vault's logins")

// ---------------------------------------------------------------- password import
print("-- password import")
do {
    let csv = "\u{FEFF}Title,URL,Username,Password,Notes,OTPAuth\r\n"
        + "Bank,https://www.Bank.example/login,alice,\"p,w\"\"1\",\"line one\nline two\",\r\n"
        + "Mail,https://mail.example,bob,  spaced  ,,otpauth://totp/Mail:bob?secret=GEZDGNBVGY3TQOJQ\r\n"
        + "Wi-Fi at home,,,hunter2,,\r\n"
        + "Dup,https://mail.example/inbox,BOB,  spaced  ,,\r\n"
        + ",,,,,\r\n"
        + "Known,https://hidden.example,h,hidden-pw,,\r\n"
    let rows = PasswordImport.parseCSV(csv)
    check(rows.count == 7 && rows[1][3] == "p,w\"1" && rows[1][4] == "line one\nline two",
          "CSV: quoted commas, quotes and line breaks")
    let existing = [EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw")]
    let plan = try PasswordImport.plan(Data(csv.utf8), existing: existing, now: 1000)
    check(plan.entries.map(\.host) == ["www.bank.example", "mail.example", ""] && plan.duplicates == 2 && plan.unusable == 1,
          "Apple Passwords export: 3 new, 2 duplicates, 1 empty (\(plan.entries.map(\.host)), \(plan.duplicates), \(plan.unusable))")
    check(plan.entries[1].password == "  spaced  " && plan.entries[1].notes.isEmpty
          && plan.entries[1].totp?.secret == "GEZDGNBVGY3TQOJQ" && plan.entries[1].totp?.account == "bob"
          && plan.entries[2].notes == "Wi-Fi at home" && !plan.entries[2].quick && plan.entries[0].quick && plan.entries[0].totp == nil
          && plan.entries.allSatisfy { $0.createdAt == 1000 }, "passwords keep spaces; OTP becomes the code; title goes to notes")
    check(PasswordImport.oneTimeCode("otpauth://hotp/x?secret=GEZDGNBVGY3TQOJQ", title: "", username: "") == nil
          && PasswordImport.oneTimeCode("gezd gnbv gy3t qojq", title: "Bank", username: "me")?.issuer == "Bank"
          && PasswordImport.oneTimeCode("not a key!", title: "", username: "") == nil,
          "import: an otpauth URI or a bare setup key becomes a code; HOTP and junk do not")
    let chrome = try PasswordImport.plan(Data("name,url,username,password,note\nGH,https://github.com/,me,pw,\n".utf8), existing: [])
    check(chrome.entries.map(\.host) == ["github.com"], "Chrome's column names work too")
    check(plan.entries.map(\.loginUrl) == ["https://www.bank.example/login", nil, nil] && chrome.entries[0].loginUrl == nil,
          "import: a row's URL with a page is the login page; the site alone is not (\(plan.entries.map(\.loginUrl)))")
    check((try? PasswordImport.plan(Data("a,b\n1,2\n".utf8), existing: [])) == nil, "a CSV without login columns is refused")

    let s = try VaultSession.open(stored: second.stored, unlocked: second.unlocked, store: nil)
    let before = await s.contents.entries.count
    let summary = try await s.summary()
    try await s.saveAll(plan.entries)
    let hosts = await s.contents.entries.map(\.host)
    check(hosts.count == before + 3 && hosts.contains("www.bank.example") && hosts.contains("mail.example"),
          "an import saves every entry in one batch")
    check(try await s.summary() != summary, "the batch changes the log")

    // The login page (SPEC 6.20): in the vault, through an edit, in the
    // CSV export, and never in the quick store.
    check(EntryList.loginPage("https://u:p@Accounts.Example.com/signin?next=1#top", site: "example.com") == "https://accounts.example.com/signin"
          && EntryList.loginPage("https://example.com/", site: "example.com") == nil
          && EntryList.loginPage("ftp://example.com/x", site: "example.com") == nil
          && EntryList.loginPage("javascript:alert(1)", site: "example.com") == nil,
          "login page: scheme, host and path only; https or http only; the site alone is nothing")
    var bank = await s.contents.entries.first { $0.host == "www.bank.example" }!
    check(bank.loginUrl == "https://www.bank.example/login", "the login page round trips through the vault")
    try await s.save(EntryList.edited(bank, site: bank.host, username: bank.username, password: "changed", notes: bank.notes,
                                      quick: bank.quick))
    bank = await s.contents.entries.first { $0.id == bank.id }!
    check(bank.password == "changed" && bank.loginUrl == "https://www.bank.example/login",
          "an edit that does not touch the login page keeps it")
    check(openSiteUrl(host: bank.host, loginUrl: bank.loginUrl) == "https://www.bank.example/login"
          && openSiteUrl(host: "mail.example", loginUrl: nil) == "https://mail.example/"
          && openSiteUrl(host: "mail.example", loginUrl: "javascript:alert(1)") == "https://mail.example/",
          "Open site opens the login page, or https://<site>/ without one")
    let exported = PasswordImport.parseCSV(loginsCsv(entries: await s.contents.entries))
    check(exported.first { $0[0] == "www.bank.example" }?[1] == "https://www.bank.example/login"
          && exported.first { $0[0] == "mail.example" }?[1] == "https://mail.example",
          "CSV export: the URL column is the login page when there is one")
    let pageStore = try QuickStore.rebuild(key: mac.key.provider(AuthGrant(context: nil)), entries: [bank], decoys: 0)
    let pageFound = try pageStore.find(key: mac.key.provider(AuthGrant(context: nil)), query: "www.bank.example")
    let pageBytes = try pageStore.toBytes()
    check(pageFound.map(\.password) == ["changed"] && pageFound.map(\.site) == ["bank.example"]
          && pageBytes.range(of: Data("/login".utf8)) == nil,
          "the quick store is built without the login page: Get returns the site, username and password only")
    try await s.save(EntryList.edited(bank, site: bank.host, username: bank.username, password: bank.password, notes: bank.notes,
                                      quick: bank.quick, loginPage: ""))
    check(await s.contents.entries.first { $0.id == bank.id }?.loginUrl == nil, "clearing the field removes the login page")
}

// Credential exchange (Passwords > Export to app): items to entries.
if #available(macOS 26.1, *) {
    func field(_ v: String, _ t: ASImportableEditableField.FieldType = .string) -> ASImportableEditableField {
        ASImportableEditableField(id: nil, fieldType: t, value: v)
    }
    func item(_ title: String, _ url: String?, _ creds: [ASImportableCredential]) -> ASImportableItem {
        ASImportableItem(id: Data(title.utf8), title: title,
                         scope: url.map { ASImportableCredentialScope(urls: [URL(string: $0)!]) }, credentials: creds)
    }
    let totp = ASImportableCredential.TOTP(secret: Data("12345678901234567890".utf8), period: 30, digits: 6,
                                           userName: "alice", algorithm: .sha1, issuer: "Bank")
    let items = [
        item("Bank", "https://www.bank.example/login", [
            .basicAuthentication(.init(userName: field("alice"), password: field("s3cret", .concealedString))),
            .totp(totp), .note(.init(content: field("pin is elsewhere"))),
        ]),
        item("Passkey only", "https://keys.example", []),
        item("Door code", nil, [.note(.init(content: field("4711")))]),
        item("Known", "https://hidden.example", [
            .basicAuthentication(.init(userName: field("h"), password: field("hidden-pw"))),
        ]),
    ]
    let data = ASExportedCredentialData(
        accounts: [ASImportableAccount(id: Data([1]), userName: "", email: "", collections: [], items: items)],
        formatVersion: .v1, exporterRelyingPartyIdentifier: "com.apple.Passwords", exporterDisplayName: "Passwords",
        timestamp: Date())
    let plan = CredentialExchange.plan(data, existing: [EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw")])
    check(plan.entries.map(\.host) == ["www.bank.example", ""] && plan.duplicates == 1 && plan.unsupported == 1,
          "exchange: a login, a note, one already in Vulti, one passkey-only item skipped (\(plan.entries.map(\.host)))")
    let bank = plan.entries[0]
    check(bank.username == "alice" && bank.password == "s3cret" && bank.notes == "pin is elsewhere"
          && bank.totp?.secret == "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ" && bank.totp?.issuer == "Bank" && bank.totp?.account == "alice"
          && OneTimeCode.now(bank.totp, at: Date(timeIntervalSince1970: 59)) == "287082",
          "exchange: password and note kept, the one-time code becomes the login's code (\(bank.notes))")
    check(plan.entries[1].notes == "Door code\n4711" && !plan.entries[1].quick, "exchange: a note becomes a note")
    check(CredentialExchange.base32(Data("foobar".utf8)) == "MZXW6YTBOI", "base32 matches RFC 4648")
    let act = NSUserActivity(activityType: "ASCredentialExchangeActivity")
    let tok = UUID()
    act.userInfo = ["ASCredentialImportToken": tok]
    check(CredentialExchange.token(act) == tok && CredentialExchange.token(NSUserActivity(activityType: "other")) == nil,
          "the exchange token is read from its launch activity only")
}

// AutoFill lookup: exact site first; similar sites (same name) only as a
// fallback, under one user check.
do {
    let auth = CountingAuth()
    let tier = QuickTier(url: tmp.appendingPathComponent("fill-quick.bin"), key: SoftwareQuickKey(), auth: auth)
    try await tier.rebuild(entries: [
        EntryList.new(site: "westpac.com.au", username: "jp", password: "wbc"),
        EntryList.new(site: "github.com", username: "me", password: "gh"),
        EntryList.new(site: "github.io", username: "pages", password: "ghio"),
    ], session: SessionGrant(AuthGrant(context: nil)))
    let before = auth.count
    let wbc = try await tier.fill(site: "https://banking.westpac.com.au/wbc/banking/handler")
    check(wbc?.exact.map(\.username) == ["jp"] && wbc?.similar.isEmpty == true && auth.count == before + 1,
          "fill: banking.westpac.com.au finds the login saved for westpac.com.au, one check")
    let net = try await tier.fill(site: "westpac.net")
    check(net?.exact.isEmpty == true && net?.similar.map(\.site) == ["westpac.com.au"] && auth.count == before + 2,
          "fill: another westpac site gets it only as a similar site, with its site shown")
    let gh = try await tier.fill(site: "gist.github.com")
    check(gh?.exact.map(\.username) == ["me"] && gh?.similar.isEmpty == true, "fill: an exact match hides similar sites")
    let none = try await tier.fill(site: "example.org")
    check(none?.exact.isEmpty == true && none?.similar.isEmpty == true, "fill: nothing for an unknown site")
    check(try await tier.find(site: "westpac")?.map(\.site) == ["westpac.com.au"], "a typed bare name finds the site")
    check(Sites.siteName("westpac.com.au") == "westpac" && Sites.siteName("10.0.0.1") == nil
          && Sites.siteName("[::1]") == nil, "site names, none for IP addresses")
}

// AutoFill of one-time codes: only logins with a code, a standalone code
// counts as a quick site, and the filled code is the current RFC 6238 one.
do {
    let auth = CountingAuth()
    let tier = QuickTier(url: tmp.appendingPathComponent("otp-quick.bin"), key: SoftwareQuickKey(), auth: auth)
    let rfc = try totpFromSecret(secret: "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", issuer: "Westpac", account: "jp@example.com")
    let entries = [
        EntryList.new(site: "westpac.com.au", username: "jp", password: "wbc", totp: rfc),
        EntryList.new(site: "westpac.com.au", username: "joint", password: "wbc2"),
        EntryList.new(site: "github.com", username: "", password: "", totp: rfc),
    ]
    check(QuickTier.quickSites(entries) == 2, "a site with only a one-time code is a quick site")
    try await tier.rebuild(entries: entries, session: SessionGrant(AuthGrant(context: nil)))
    let wbc = try await tier.fill(site: "banking.westpac.com.au")?.withCodes
    check(wbc?.exact.map(\.username) == ["jp"], "code fill: only the login with a code is offered")
    let gh = try await tier.fill(site: "github.com")?.withCodes
    check(gh?.exact.count == 1 && gh.map { FillLabel.title($0.exact[0], codes: true) } == "jp@example.com",
          "code fill: a standalone code is found and named by its account")
    let at59 = Date(timeIntervalSince1970: 59)
    check(OneTimeCode.now(wbc?.exact.first?.totp, at: at59) == "287082", "the filled code is the RFC 6238 code (6 digits)")
    check(OneTimeCode.now(nil) == nil, "no code for a login without one")
}

// Passkeys in the extensions (SPEC 6.13): saved while locked, signed in
// with one check, never seen by password fill.
do {
    final class Proposed: @unchecked Sendable { var entries: [Entry] = [] }
    let auth = CountingAuth()
    let tier = QuickTier(url: tmp.appendingPathComponent("passkey-quick.bin"), key: SoftwareQuickKey(), auth: auth)
    try await tier.rebuild(entries: [EntryList.new(site: "example.com", username: "jo", password: "pw")],
                           session: SessionGrant(AuthGrant(context: nil)))
    let proposed = Proposed()
    var before = auth.count
    let pk = try await tier.createPasskey(rpId: "Login.Example.com", userName: "jo", userHandle: Data("u1".utf8),
                                          excluded: []) { proposed.entries.append($0) }
    let made = proposed.entries.first
    check(auth.count == before + 1 && proposed.entries.count == 1 && made?.passkey == pk && made?.password == ""
          && made?.host == "login.example.com" && made?.username == "jo" && made?.quick == true,
          "save a passkey: one check, proposed as its own entry with no password")
    check(QuickTier.quickSites([made!]) == 1, "a passkey alone is a quick site")

    let cdh = Data(SHA256.hash(data: Data("{\"type\":\"webauthn.create\"}".utf8)))
    let reg = try PasskeyAnswer.registration(pk, clientDataHash: cdh)
    check(reg.relyingParty == "login.example.com" && reg.credentialID == pk.credentialId && reg.clientDataHash == cdh
          && !reg.attestationObject.isEmpty, "the registration answer names the site and the new passkey")

    before = auth.count
    let found = try await tier.passkeys(rpId: "login.example.com", allow: [])
    check(found == [pk] && auth.count == before + 1, "sign in: one check finds the passkey for its site")
    check(try await tier.passkeys(rpId: "example.com", allow: []).isEmpty, "never for another rpId, even in the same slot")
    check(try await tier.passkeys(rpId: "login.example.com", allow: [Data([1, 2])]).isEmpty, "the site's allow list is honoured")

    let getHash = Data(SHA256.hash(data: Data("{\"type\":\"webauthn.get\"}".utf8)))
    let a = try PasskeyAnswer.assertion(found[0], clientDataHash: getHash)
    let spki = try passkeyRegister(passkey: pk, clientDataHash: cdh).publicKeySpki
    let pub = try P256.Signing.PublicKey(derRepresentation: spki)
    let sig = try P256.Signing.ECDSASignature(derRepresentation: a.signature)
    check(pub.isValidSignature(sig, for: a.authenticatorData + getHash) && a.userHandle == Data("u1".utf8)
          && a.relyingParty == "login.example.com" && a.credentialID == pk.credentialId,
          "the sign-in signature verifies with CryptoKit against the registered key")

    let fill = try await tier.fill(site: "login.example.com")
    check(fill?.exact.map(\.password) == ["pw"], "password fill never shows the passkey as a login")
    let got = try await tier.get(site: "example.com") ?? []
    check(got.map(\.password) == ["pw"] && got.allSatisfy { $0.passkey == nil }, "Get never hands out a passkey")

    do {
        _ = try await tier.createPasskey(rpId: "login.example.com", userName: "jo", userHandle: Data("u1".utf8),
                                         excluded: [pk.credentialId]) { proposed.entries.append($0) }
        check(false, "a passkey the site excludes must not be made again")
    } catch is PasskeyExists {
        check(proposed.entries.count == 1, "the site already has this passkey: nothing new is made")
    }
    check(passkeyIdentities(entries: [made!]).map(\.rpId) == ["login.example.com"]
          && PasskeyList.identity(passkeyIdentities(entries: [made!])[0]).relyingPartyIdentifier == "login.example.com",
          "the passkey is what gets listed with the system")
}
check(try phone.load("second")!.log.toBytes() == mac.load("second")!.log.toBytes(), "the second vault's log is saved in its own slot")
do {
    _ = try await unlock(host: mac, guest: android, vault: "nope")
    check(false, "unlocking a name with no vault must fail")
} catch {
    check(true, "no vault under a name: nothing to unlock")
}
// The main vault is unchanged by all this.
let w = try await unlock(host: mac, guest: phone)
check(await settled(w), "the main vault still unlocks")
let wHasHidden = await w.host.session.contents.entries.contains { $0.host.contains("hidden") }
check(!wHasHidden, "and has none of the second vault's logins")
w.lock()

print("-- files")
func randomBytes(_ n: Int) -> Data {
    var g = SystemRandomNumberGenerator()
    return Data((0..<n).map { _ in UInt8.random(in: 0...255, using: &g) })
}
func fileEntry(_ dev: UnlockedDevice, _ label: String) async -> Entry? {
    await dev.session.contents.entries.first { $0.file?.label == label }
}
do {
    let f = try await unlock(host: mac, guest: phone, hostTiming: Link.Timing(pieceGap: 0.4))
    check(await settled(f), "Mac and phone link")
    check(mac.store.blobs.all.isEmpty && phone.store.blobs.all.isEmpty, "no blobs before the first file")

    // A file added on the Mac arrives on the phone.
    let passport = Data("%PDF-1.7 passport scan".utf8)
    let added = try await f.host.addFile(passport, name: "passport.pdf", mime: "application/pdf", label: "", notes: "renew 2031")
    let ref = added.file!
    check(added.host.isEmpty && added.username.isEmpty && added.password.isEmpty && !added.quick && ref.label == "passport"
          && ref.name == "passport.pdf" && ref.size == UInt64(passport.count),
          "a file entry has no site, is not quick, and its label starts as the file name without extension")
    check(mac.store.blobs.all == [ref.blob] && mac.store.blobs.read(ref.blob)!.range(of: Data("passport".utf8)) == nil,
          "the Mac stores it as one encrypted blob named by its id")
    check(await settled(f), "the file's entry syncs like a login")
    check(await eventually { phone.store.blobs.has(ref.blob) && f.guestState.value?.missingBlobs.isEmpty == true },
          "the phone asks for the blob and stores it")
    let onPhone = await fileEntry(f.guest, "passport")
    check(onPhone?.file == ref && onPhone?.notes == "renew 2031", "the phone has the same file entry")
    check(try await f.guest.fileData(onPhone!) == passport, "the phone opens it to the same bytes")
    check(try phone.store.blobs.read(ref.blob) == mac.store.blobs.read(ref.blob), "both hold the same blob")
    check(f.hostState.value?.linkedTo != nil && f.guestState.value?.linkedTo != nil, "the link is still up")

    // A blob of several pieces, with logins edited and added while it is
    // on its way (the Mac pauses between pieces so the transfer lasts).
    let big = randomBytes(700_000)
    let bigAdded = try await f.host.addFile(big, name: "scan.tiff", mime: "image/tiff", label: "Big scan", notes: "")
    check(await eventually { f.guest.currentLink?.receivingBlob == bigAdded.file!.blob },
          "the phone starts receiving a 700 kB blob (3 pieces)")
    let toEdit = await f.host.session.contents.entries.first { $0.file == nil && !$0.host.isEmpty }!
    try await f.host.save(EntryList.edited(toEdit, site: toEdit.host, username: toEdit.username, password: "edited-mid-transfer",
                                           notes: toEdit.notes, quick: toEdit.quick))
    try await f.host.save(EntryList.new(site: "during.example", username: "d", password: "during-pw"))
    try await f.guest.save(EntryList.new(site: "meanwhile.example", username: "m", password: "meanwhile-pw"))
    check(await settled(f), "logins edited and saved on both sides during the transfer sync")
    check(f.guest.currentLink?.receivingBlob == bigAdded.file!.blob, "while the blob is still on its way")
    let hostHasMeanwhile = await f.host.session.contents.entries.contains { $0.host == "meanwhile.example" }
    let guestHasDuring = await f.guest.session.contents.entries.contains { $0.host == "during.example" }
    let guestEdited = await f.guest.session.contents.entries.first { $0.id == toEdit.id }?.password == "edited-mid-transfer"
    check(hostHasMeanwhile && guestHasDuring && guestEdited, "each side has the other's changes")
    check(await eventually { phone.store.blobs.has(bigAdded.file!.blob) && f.guestState.value?.missingBlobs.isEmpty == true },
          "the 700 kB blob arrives and the phone's state no longer lists it as missing")
    check(try await f.guest.fileData(bigAdded) == big, "and opens intact on the phone")

    // Edit: label and notes only; the blob stays.
    let renamed = VaultFiles.edited(onPhone!, label: " Passport 2031 ", notes: "new note")
    try await f.guest.save(renamed)
    check(await settled(f), "a renamed file syncs")
    let macRenamed = await fileEntry(f.host, "Passport 2031")
    check(macRenamed?.id == added.id && macRenamed?.notes == "new note" && macRenamed?.file?.blob == ref.blob
          && macRenamed?.file?.name == "passport.pdf" && mac.store.blobs.has(ref.blob),
          "an edit changes label and notes and keeps the blob")

    // Delete on the phone: the blob leaves both devices.
    try await f.guest.delete(macRenamed!)
    check(await settled(f), "a deleted file syncs")
    check(await eventually { !mac.store.blobs.has(ref.blob) && !phone.store.blobs.has(ref.blob) },
          "delete removes the blob on both devices")
    check(mac.store.blobs.all == [bigAdded.file!.blob], "the other file's blob stays")
    check(VaultOps.deletionMarker(added).file == ref, "a file's delete marker keeps the file reference")

    // The link drops; the Mac, still unlocked, adds a file on its own.
    f.guest.currentLink?.channel.conn.close()
    check(await eventually { f.hostState.value?.linkedTo == nil }, "the link drops")
    let tax = Data("tax return 2026".utf8)
    let taxAdded = try await f.host.addFile(tax, name: "tax", mime: "", label: "Tax", notes: "")
    check(taxAdded.file?.name == "tax" && EntryList.fileSummary(taxAdded.file!) == "FILE · \(EntryList.fileSize(UInt64(tax.count)))",
          "a file with no extension is of kind FILE")
    f.lock()
    check(mac.store.blobs.has(taxAdded.file!.blob) && !phone.store.blobs.has(taxAdded.file!.blob),
          "a file added while not linked is not on the phone")

    // The phone learns of it at the next link, and gets the blob.
    let g = try await unlock(host: mac, guest: phone)
    check(await settled(g), "Mac and phone link again")
    check(await eventually { phone.store.blobs.has(taxAdded.file!.blob) }, "a file added while not linked arrives at the next link")
    g.lock()

    // A device whose peer does not hold the blob shows it as missing.
    phone.store.blobs.delete(taxAdded.file!.blob) // as if it had never reached the phone
    let h = try await unlock(host: phone, guest: android)
    check(await settled(h), "the two phones link")
    let androidTax = await fileEntry(h.guest, "Tax")
    check(androidTax != nil, "the second phone has the file's entry")
    check(await eventually { android.store.blobs.has(bigAdded.file!.blob) }, "it gets the blob the first phone holds")
    try await Task.sleep(nanoseconds: 500_000_000)
    check(h.guestState.value?.missingBlobs == [taxAdded.file!.blob] && h.hostState.value?.missingBlobs == [taxAdded.file!.blob],
          "the blob neither phone holds is missing on both (\"Not on this device yet\")")
    do {
        _ = try await h.guest.fileData(androidTax!)
        check(false, "a missing file must not open")
    } catch {
        check((error as? FileError) == .notHere && FailureText.describe(error) == "Not on this device yet", "a missing file does not open")
    }
    check(h.hostState.value?.linkedTo != nil && h.guestState.value?.linkedTo != nil, "blob_none leaves the link up")
    h.lock()
    let i = try await unlock(host: mac, guest: android)
    check(await settled(i), "the second phone links with the Mac")
    check(await eventually { android.store.blobs.has(taxAdded.file!.blob) && i.guestState.value?.missingBlobs.isEmpty == true },
          "linked to a device that has it, the missing blob arrives and the state says so")
    check(try await i.guest.fileData(androidTax!) == tax, "and opens")
    i.lock()

    check((try? VaultFiles.seal(Data(count: Int(maxFileSize()) + 1), name: "x", mime: "", label: "", notes: "", into: mac.store.blobs)) == nil
          && FailureText.describe(FileError.tooLarge) == "Too large. 16 MB at most" && mac.store.blobs.all.count == 2,
          "a file over 16 MB is refused and nothing is stored")
    check(!mac.store.blobs.has("../slots") && (try? mac.store.blobs.write("../x", Data([1]))) == nil,
          "the blob store refuses anything that is not a blob id")
}

print("-- cards, IDs, Wi-Fi, notes and SSH keys")
do {
    let it = try await unlock(host: mac, guest: phone)
    check(await settled(it), "Mac and phone link")
    let loginsBefore = await it.host.session.contents.entries
    check(!loginsBefore.isEmpty && loginsBefore.allSatisfy { $0.item == nil },
          "entries saved before items existed read with no item (\(loginsBefore.count))")
    let card = Items.new(kind: "card", title: "Visa", fields: ["cardholder": "A Smith", "number": "4111 1111 1111 1111",
                                                             "expiry": "08/29", "cvv": "123", "pin": "0000", "unused": ""],
                         notes: "travel card")
    let passport = Items.new(kind: "identity", title: "", fields: ["document": "Passport", "name": "Alice Smith",
                                                                 "number": "PA1234567", "issuer": "New Zealand",
                                                                 "issued": "2021-03-01", "expires": "2031-03-01"], notes: "")
    let wifi = Items.new(kind: "wifi", title: "", fields: ["ssid": "Home;5G", "password": "correct horse", "security": "WPA"], notes: "")
    let note = Items.new(kind: "note", title: "Safe", fields: [:], notes: "12-34-56\nturn left first")
    let ssh = Items.new(kind: "ssh", title: "github", fields: [
        "private_key": "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk\n-----END OPENSSH PRIVATE KEY-----\n",
        "public_key": "ssh-ed25519 AAAAC3NzaC1 alice@mac", "passphrase": "hunter2"], notes: "")
    let made = [card, passport, wifi, note, ssh]
    check(made.allSatisfy { $0.host.isEmpty && $0.username.isEmpty && $0.password.isEmpty && !$0.quick && $0.file == nil }
          && card.item?.fields["unused"] == nil,
          "an item entry has no site, username or password, is not quick, and keeps no empty field")
    check(Items.kinds.map(\.kind) == ["card", "identity", "wifi", "note", "ssh"]
          && Items.kind("card")!.fields.filter(\.secret).map(\.key) == ["number", "cvv", "pin"]
          && Items.kind("ssh")!.fields.filter(\.secret).map(\.key) == ["private_key", "passphrase"]
          && Items.kind("wifi")!.fields.filter(\.secret).map(\.key) == ["password"],
          "five kinds; card number, CVV, PIN, Wi-Fi password, private key and passphrase are secret")
    try await it.host.saveAll(made)
    check(await settled(it), "five items saved on the Mac sync")
    for e in made {
        let there = await it.guest.session.contents.entries.first { $0.id == e.id }
        check(there?.item == e.item && there?.notes == e.notes && there?.createdAt == e.createdAt && there?.quick == false,
              "the \(Items.kind(e.item!.kind)!.name) arrives on the phone unchanged")
    }
    let all = await it.guest.session.contents.entries
    check(EntryList.title(card) == "Visa" && EntryList.title(passport) == "Passport" && EntryList.title(wifi) == "Home;5G"
          && EntryList.title(note) == "Safe", "an item is called by its title, else its first field (an ID's kind, a network's name)")
    let byFilter: [EntryFilter: String] = [.cards: card.id, .ids: passport.id, .wifi: wifi.id, .notes: note.id, .ssh: ssh.id]
    check(byFilter.allSatisfy { EntryList.visible(all, query: "", sort: .name, filter: $0.key).map(\.id) == [$0.value] },
          "each item filter shows exactly its kind")
    check(EntryList.visible(all, query: "", sort: .name, filter: .passwords).allSatisfy { $0.item == nil }
          && EntryList.visible(all, query: "", sort: .name, filter: .files).allSatisfy { $0.item == nil },
          "Passwords and Files show no items")
    check(EntryFilter.offered(all) && EntryFilter.shown(all, current: .all).contains(.ssh)
          && !EntryFilter.shown(loginsBefore, current: .all).contains(.cards)
          && EntryFilter.cards.label == "Cards" && EntryFilter.ssh.label == "SSH keys",
          "the filter offers an item kind once the vault holds one")
    check(EntryList.visible(all, query: "new zealand", sort: .name).map(\.id) == [passport.id]
          && EntryList.visible(all, query: "wi-fi", sort: .name).map(\.id) == [wifi.id]
          && EntryList.visible(all, query: "turn left", sort: .name).map(\.id) == [note.id],
          "search finds an item by a field, its kind or its notes")
    check(EntryList.visible(all, query: "4111", sort: .name).isEmpty && EntryList.visible(all, query: "hunter2", sort: .name).isEmpty
          && EntryList.visible(all, query: "correct horse", sort: .name).isEmpty,
          "search never looks in a secret")
    let byName = EntryList.visible(made, query: "", sort: .name).map(EntryList.title)
    check(byName == ["github", "Home;5G", "Passport", "Safe", "Visa"], "items sort by their title: \(byName)")
    check(wifiQr(item: wifi.item!) == "WIFI:T:WPA;S:Home\\;5G;P:correct horse;;" && wifiQr(item: card.item!) == nil,
          "Show QR gives the standard Wi-Fi join code, escaped")

    // Nothing of an item reaches the quick tier, or a member.
    check(try QuickStore.rebuild(key: mac.key.provider(AuthGrant(context: nil)), entries: made, decoys: 0).count() == 0,
          "no item reaches the quick store")
    let everything = SharedState(all: true, ids: made.map(\.id), members: [], createdAt: 0, updatedAt: 0)
    check(sharedLogins(state: everything, entries: all).allSatisfy { $0.item == nil },
          "items are never shared, even with Share all logins")

    // An edit on the phone (a new CVV) reaches the Mac; a field this
    // version does not know is kept.
    var withUnknown = card
    withUnknown.item!.fields["billing_zip"] = "1010"
    let keep = Items.edited(withUnknown, title: "Visa", fields: ["number": "4111 1111 1111 1111", "cvv": "999"], notes: "x")
    check(keep.item?.fields["billing_zip"] == "1010" && keep.item?.fields["cardholder"] == nil && keep.item?.fields["cvv"] == "999",
          "an edit replaces the kind's fields and keeps unknown ones")
    let onPhone = await it.guest.session.contents.entries.first { $0.id == card.id }!
    var fields = onPhone.item!.fields
    fields["cvv"] = "999"
    let edited = Items.edited(onPhone, title: "Visa Gold", fields: fields, notes: onPhone.notes)
    try await it.guest.save(edited)
    check(await settled(it), "an edited card syncs")
    let onMac = await it.host.session.contents.entries.first { $0.id == card.id }
    check(onMac?.item?.fields["cvv"] == "999" && onMac?.item?.title == "Visa Gold" && onMac?.createdAt == card.createdAt
          && (onMac?.updatedAt ?? 0) > card.updatedAt, "the Mac has the edit, with the same id and date added")

    // In the decoy, like a login.
    try await it.host.setDecoy(wifi.id, true)
    check(await settled(it), "putting the Wi-Fi network in the decoy syncs")
    _ = await decoyKept(it.host)
    it.lock()
    let dv = try await unlock(host: mac, guest: android, vault: "not the name")
    check(await settled(dv), "the decoy vault opens")
    let inDecoy = await dv.guest.session.contents.entries.first { $0.id == wifi.id }
    check(inDecoy?.item == wifi.item && inDecoy?.quick == false, "the decoy holds a copy of the item")
    dv.lock()

    // Read back from storage at the next unlock, the other way round.
    let again = try await unlock(host: phone, guest: mac)
    check(await settled(again), "Mac and phone link again")
    let reread = await again.host.session.contents.entries
    for e in [edited, passport, wifi, note, ssh] {
        check(reread.first { $0.id == e.id }?.item == e.item, "the \(Items.kind(e.item!.kind)!.name) reads back from storage unchanged")
    }
    check(loginsBefore.allSatisfy { l in reread.contains { $0.id == l.id && $0.item == nil && $0.password == l.password } },
          "the logins are unchanged by all this")
    let marker = VaultOps.deletionMarker(ssh)
    check(marker.item == nil && marker.notes.isEmpty && marker.deleted, "a delete marker keeps nothing of the item")

    // Clean up for the sections that follow: out of the decoy, then delete.
    try await again.guest.setDecoy(wifi.id, false)
    for e in made {
        let current = await again.guest.session.contents.entries.first { $0.id == e.id }!
        try await again.guest.delete(current)
    }
    check(await settled(again), "deletes sync")
    let left = await again.host.session.contents.entries.filter { $0.item != nil }
    check(left.isEmpty, "a delete on the Mac removes every item on the phone")
    _ = await decoyKept(again.guest)
    again.lock()
}

print("-- blobs that must be dropped")
do {
    // The Mac gets three more files while only the phone is linked; then
    // the test plays the Mac's side of a link to the second phone by hand.
    let pre = try await unlock(host: mac, guest: phone)
    _ = await settled(pre)
    var refs: [FileRef] = []
    var plain: [Data] = []
    for n in 0..<3 {
        let d = randomBytes(600_000 + n)
        plain.append(d)
        refs.append(try await pre.host.addFile(d, name: "f\(n).bin", mime: "", label: "drop \(n)", notes: "").file!)
    }
    _ = await settled(pre)
    pre.lock()

    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    let shown = OneShot<String>()
    let hostStored = try mac.load("main")!
    let hostTask = Task { try await UnlockHost.run(server: server, identity: mac.identity, stored: hostStored, name: mac.name,
                                                   showQR: { shown.resolve($0) }) }
    let scanned = try splitQr(text: try await shown.wait())
    let guestStored = try android.load("main")!
    let guestTask = Task { try await UnlockGuest.run(qr: scanned.qr, identity: android.identity, stored: guestStored,
                                                     name: android.name, locator: FixedHosts(hosts: [(mac.name, ep(p))]),
                                                     approve: { _ in true }) }
    let (ho, go) = try await withTimeout(30) { try await (hostTask.value, guestTask.value) }
    let gs = Box<UnlockedDevice.State>()
    let guest = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: android.store, outcome: go,
                                               quick: nil, grant: nil, onState: { gs.value = $0 })
    // By hand: answer the guest's summary, and collect what it asks for.
    let ch = ho.channel
    var wanted: [String] = []
    while wanted.count < 3 {
        let m = try await withTimeout(10) { try await ch.next { _ in true } }
        switch m.t {
        case "summary": try ch.send(["t": "delta", "delta": Wire.b64(try hostStored.log.deltaFor(theirSummary: try m.bytes("summary")))])
        case "blob_want": wanted += (m["ids"] as? [String]) ?? []
        default: break
        }
    }
    check(Set(wanted) == Set(refs.map(\.blob)), "the guest asks for exactly the three blobs it is missing")
    func pieces(_ blob: Data) -> [Data] {
        stride(from: 0, to: blob.count, by: VaultFiles.pieceSize).map { blob.subdata(in: $0..<min($0 + VaultFiles.pieceSize, blob.count)) }
    }
    func send(_ id: String, _ parts: [Data], seqs: [Int]? = nil) throws {
        for (k, part) in parts.enumerated() {
            try ch.send(["t": "blob", "id": id, "seq": seqs?[k] ?? k, "last": k == parts.count - 1, "data": Wire.b64(part)])
        }
    }
    let blobs = refs.map { mac.store.blobs.read($0.blob)! }
    check(pieces(blobs[0]).count == 3, "each test blob is three pieces")
    // 1. A blob nobody asked for (well formed, and its id is its hash).
    let stray = try sealFile(plaintext: Data("stray".utf8))
    try send(stray.blobId, [stray.blob])
    // 2. The right id with the wrong bytes.
    var wrong = blobs[0]
    wrong[wrong.count / 2] ^= 1
    try send(refs[0].blob, pieces(wrong))
    // ... and the real bytes afterwards: too late, that id was answered.
    try send(refs[0].blob, pieces(blobs[0]))
    // 3. A gap in seq, then the pieces that would have completed it.
    let p1 = pieces(blobs[1])
    try send(refs[1].blob, [p1[0], p1[2]], seqs: [0, 2])
    try send(refs[1].blob, [p1[1], p1[2]], seqs: [1, 2])
    // 4. A good blob, with other messages between its pieces.
    let p2 = pieces(blobs[2])
    try ch.send(["t": "blob", "id": refs[2].blob, "seq": 0, "last": false, "data": Wire.b64(p2[0])])
    try ch.send(["t": "ping"])
    try ch.send(["t": "blob", "id": refs[2].blob, "seq": 1, "last": false, "data": Wire.b64(p2[1])])
    try ch.send(["t": "some_future_message", "x": 1])
    try ch.send(["t": "blob", "id": refs[2].blob, "seq": 2, "last": true, "data": Wire.b64(p2[2])])
    // 5. Nonsense.
    try ch.send(["t": "blob", "id": 7, "seq": "x"])
    try ch.send(["t": "blob_none", "id": "../../x"])
    try ch.send(["t": "blob_want", "ids": ["../../etc/passwd", String(repeating: "0", count: 64)]])
    check(await eventually { android.store.blobs.has(refs[2].blob) }, "a good blob is kept, with other messages between its pieces")
    var none = 0
    while none < 2 {
        let m = try await withTimeout(10) { try await ch.next { $0.t == "blob_none" } }
        if m.t == "blob_none" { none += 1 }
    }
    check(none == 2, "a bad id and an unknown id are both answered with blob_none")
    check(!android.store.blobs.has(stray.blobId), "a blob that was not asked for is dropped")
    check(!android.store.blobs.has(refs[0].blob), "a blob that does not match its id is dropped, and so is a late retry")
    check(!android.store.blobs.has(refs[1].blob), "a blob with a gap in seq is dropped, with the rest of its pieces")
    check(gs.value?.missingBlobs == [refs[0].blob, refs[1].blob] && gs.value?.linkedTo != nil && guest.currentLink?.isOpen == true,
          "the link stays up through all of it, and the two dropped blobs are still missing")
    let gf = await fileEntry(guest, "drop 2")
    check(try await guest.fileData(gf!) == plain[2], "the kept blob opens to the file")

    // The other way: the guest sends a blob of many pieces and goes on
    // answering meanwhile.
    let large = randomBytes(6_000_000)
    let largeRef = try await guest.addFile(large, name: "large.bin", mime: "", label: "Large", notes: "").file!
    let largeBlob = android.store.blobs.read(largeRef.blob)!
    try ch.send(["t": "blob_want", "ids": [largeRef.blob]])
    try ch.send(["t": "changed"])
    var got = Data(), seqs: [Int] = [], summaryAt: Int?, pieceCount = 0, lastSeen = false, onlyThat = true, small = true
    while !lastSeen {
        let m = try await withTimeout(30) { try await ch.next { $0.t == "blob" || $0.t == "summary" } }
        if m.t == "summary" { summaryAt = summaryAt ?? pieceCount; continue }
        if m["id"] as? String != largeRef.blob { onlyThat = false }
        seqs.append(try m.int("seq"))
        let part = try m.bytes("data")
        if part.count > VaultFiles.pieceSize { small = false }
        got.append(part)
        pieceCount += 1
        lastSeen = m["last"] as? Bool == true
    }
    let expectedPieces = (largeBlob.count + VaultFiles.pieceSize - 1) / VaultFiles.pieceSize
    check(onlyThat && small && seqs == Array(0..<expectedPieces) && got == largeBlob && fileBlobId(blob: got) == largeRef.blob,
          "a \(expectedPieces)-piece blob goes out in seq order, in pieces of at most 262144 bytes, last on the last")
    if summaryAt == nil { summaryAt = (try? await withTimeout(5) { try await ch.next { $0.t == "summary" } }).map { _ in pieceCount } }
    check((summaryAt ?? pieceCount) < pieceCount, "the sender answers `changed` between pieces (at piece \(summaryAt ?? -1) of \(pieceCount))")
    guest.lock()
    ch.close()
    server.stop()

    // The dropped blobs are asked for again on the next link.
    let again = try await unlock(host: mac, guest: android)
    check(await eventually { again.guestState.value?.missingBlobs.isEmpty == true && android.store.blobs.has(refs[0].blob)
                             && android.store.blobs.has(refs[1].blob) },
          "on the next link the dropped blobs are asked for again and arrive")
    let againContents = await again.guest.session.contents
    again.lock()

    // Delete vault: its files go with it; another vault's blob stays.
    let foreign = try sealFile(plaintext: Data("another vault's file".utf8))
    try android.store.blobs.write(foreign.blobId, foreign.blob)
    check(againContents.blobs.count == 6 && android.store.blobs.all.count == 7, "the second phone holds six files of this vault")
    android.store.delete(try android.load("main")!, blobs: againContents.blobs)
    check(try android.store.blobs.all == [foreign.blobId] && android.load("main") == nil,
          "Delete vault removes the vault's blobs and no others")
}

print("-- make another vault the main vault; delete a vault")
do {
    let s2 = try mac.load("second")!
    try mac.store.setMain(s2.vault)
    check(try mac.store.isMain(s2.vault) && !mac.store.isMain(mac.load("main")!.vault)
          && !FileManager.default.fileExists(atPath: mac.store.quickURL.path),
          "switching the main vault drops the old quick store")
    try await mac.quick.lockedAdd(EntryList.new(site: "late.example", username: "l", password: "late-pw"), main: mac.store.main)
    let m1 = try mac.load("main")!
    check(try mac.store.main.importProposals(into: m1, store: mac.store) == 0, "a locked save is not taken by a vault it was not made for")
    check(try mac.store.main.importProposals(into: s2, store: mac.store) == 1, "it joins the vault that was the main vault then")
    let count = mac.slotFiles.count
    mac.store.delete(s2)
    check(try mac.load("second") == nil && mac.slotFiles.count == count && !mac.store.hasMain,
          "Delete vault removes the slot and the main marker; a decoy keeps the slot count")
    check(try mac.load("main") != nil, "the other vault is still there")
}

print("-- a vault stored by the earlier version moves into a slot")
do {
    let old = Device("Old")
    let v = try mac.load("main")!
    try FileManager.default.createDirectory(at: old.dir, withIntermediateDirectories: true)
    try JSONSerialization.data(withJSONObject: Wire.idMap(v.roster)).write(to: old.dir.appendingPathComponent("roster.json"))
    try v.vault.toBytes().write(to: old.dir.appendingPathComponent("vault.json"))
    try v.log.toBytes().write(to: old.dir.appendingPathComponent("log.json"))
    try old.store.secrets.set("keyshare", try v.share.toBytes())
    check(try old.load("main") == nil, "before the move there is no slot")
    old.store.migrateLegacy(key: old.key.provider(AuthGrant(context: nil)))
    let moved = try old.load("main")
    check(try moved?.log.toBytes() == v.log.toBytes() && moved?.roster == v.roster && old.store.isMain(v.vault),
          "it becomes the vault \"main\" and the main vault")
    check(old.store.secrets.get("keyshare") == nil
          && !FileManager.default.fileExists(atPath: old.dir.appendingPathComponent("vault.json").path),
          "the key share and the plain files are gone")
}

print("-- list")
let e1 = Entry(id: "1", host: "b.com", username: "zed", password: "x", notes: "", quick: true, createdAt: 10, updatedAt: 50, deleted: false)
let e2 = Entry(id: "2", host: "A.com", username: "amy", password: "x", notes: "gym", quick: true, createdAt: 30, updatedAt: 20, deleted: false)
let e3 = Entry(id: "3", host: "c.org", username: "bob", password: "x", notes: "", quick: true, createdAt: 20, updatedAt: 40, deleted: false)
check(EntryList.visible([e1, e2, e3], query: "", sort: .name).map(\.id) == ["2", "1", "3"], "sort Name")
check(EntryList.visible([e1, e2, e3], query: "", sort: .newest).map(\.id) == ["2", "3", "1"], "sort Newest")
check(EntryList.visible([e1, e2, e3], query: "", sort: .changed).map(\.id) == ["1", "3", "2"], "sort Recently changed")
check(EntryList.visible([e1, e2, e3], query: " GYM", sort: .name).map(\.id) == ["2"], "search matches notes, case-insensitive")
check(EntryList.visible([e1, e2, e3], query: "bo", sort: .name).map(\.id) == ["3"], "search matches username")
let edited = EntryList.edited(e2, site: "https://Www.A.com/x", username: " amy ", password: "y", notes: "", quick: false)
check(edited.id == "2" && edited.createdAt == 30 && edited.host == "www.a.com" && edited.username == "amy" && !edited.quick,
      "edit keeps id and date added, cleans the site")
let n = EntryList.new(site: "x.com", username: "u", password: "p", now: 99)
check(n.quick && n.createdAt == 99, "new entries are quick and dated now")
check(Sites.clean("HTTPS://user@Login.Bank.com:8443/a?b") == "login.bank.com" && Sites.lookupHost("www.bank.co.uk") == "bank.co.uk",
      "site cleaning and lookup host")
check(EntryList.pendingTitle(2) == "2 saved logins to review", "pending banner text")
let f1 = Entry(id: "4", host: "", username: "", password: "", notes: "scan", quick: false, createdAt: 40, updatedAt: 60, deleted: false,
               file: FileRef(label: "Birth certificate", name: "cert-2019.PDF", mime: "application/pdf", size: 1_200_000, blob: "", key: ""))
check(EntryList.visible([e1, e2, e3, f1], query: "", sort: .name).map(\.id) == ["2", "1", "4", "3"], "sort Name uses a file's label")
check(EntryList.visible([e1, e2, e3, f1], query: "", sort: .name, filter: .files).map(\.id) == ["4"]
      && EntryList.visible([e1, e2, e3, f1], query: "", sort: .name, filter: .passwords).map(\.id) == ["2", "1", "3"], "filter Passwords / Files")
check(EntryList.visible([e1, e2, e3, f1], query: "birth", sort: .name).map(\.id) == ["4"]
      && EntryList.visible([e1, e2, e3, f1], query: "2019.pdf", sort: .name).map(\.id) == ["4"], "search matches a file's label and file name")
check(EntryList.fileSummary(f1.file!) == "PDF · 1.2 MB" && EntryList.title(f1) == "Birth certificate" && EntryList.title(e1) == "b.com",
      "a file's row: label, then type and size (\(EntryList.fileSummary(f1.file!)))")
check(VaultFiles.defaultLabel("passport.pdf") == "passport" && VaultFiles.defaultLabel("notes") == "notes" && VaultFiles.defaultLabel(".env") == ".env",
      "the label starts as the file name without its extension")
check(VaultFiles.safeName("../../etc/passwd") == "passwd" && VaultFiles.safeName("a/..") == "file" && VaultFiles.safeName("") == "file"
      && VaultFiles.safeName("scan.pdf") == "scan.pdf", "a file name from an entry cannot leave the preview directory")
check(EntryList.edited(f1, site: "", username: "", password: "", notes: "", quick: false).file == f1.file
      && VaultFiles.edited(f1, label: "  ", notes: "n").file?.label == "Birth certificate", "an edit keeps the file; an empty label is not taken")

// Framing limits.
check((try? Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x01]))) == nil, "frames over 1 MiB are rejected")
check(try Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x00])) == 1 << 20, "a 1 MiB frame is accepted")

print("-- Tailscale: addresses learned during an unlock")
do {
    check(Tailnet.isTailnet("100.64.0.1") && Tailnet.isTailnet("100.127.255.254") && !Tailnet.isTailnet("100.128.0.1")
          && !Tailnet.isTailnet("192.168.1.2") && Tailnet.isTailnet("fd7a:115c:a1e0::1") && !Tailnet.isTailnet("fd00::1")
          && !Tailnet.isTailnet("example.com"), "only Tailscale's address ranges count")
    check(Tailnet.parse(["100.64.0.1", "10.0.0.1", 5, "100.64.0.1", "100.64.0.2", "100.64.0.3", "100.64.0.4", "100.64.0.5"])
          == ["100.64.0.1", "100.64.0.2", "100.64.0.3", "100.64.0.4"], "received addresses: Tailscale only, no repeats, at most 4")
    Tailnet.testAddresses = ["100.100.1.2", "fd7a:115c:a1e0::12"]
    let t = try await unlock(host: mac, guest: phone)
    _ = await settled(t)
    t.lock()
    Tailnet.testAddresses = nil
    check(try mac.load("main")!.addrs[2] == ["100.100.1.2", "fd7a:115c:a1e0::12"]
          && phone.load("main")!.addrs[1] == ["100.100.1.2", "fd7a:115c:a1e0::12"],
          "an unlock leaves each device the other's Tailscale addresses, inside the slot")
    let t2 = try await unlock(host: mac, guest: phone)
    _ = await settled(t2)
    t2.lock()
    check(try mac.load("main")!.addrs[2] == ["100.100.1.2", "fd7a:115c:a1e0::12"],
          "an unlock without Tailscale keeps the addresses known")
    let hosts = Tailnet.hosts(try phone.load("main")!.addrs[1], name: "Test Mac")
    check(hosts.count == 2 && hosts.allSatisfy { if case .hostPort(_, let p) = $0.endpoint { return p.rawValue == Tailnet.port } else { return false } },
          "the phone would try the Mac at those addresses on port \(Tailnet.port)")
    let b = BonjourHosts(also: hosts, after: 0.3)
    b.start()
    let early = b.current().count
    try await Task.sleep(nanoseconds: 500_000_000)
    let late = b.current().filter { h in hosts.contains { "\($0.endpoint)" == "\(h.endpoint)" } }.count
    b.stop()
    check(early == 0 && late == 2, "known addresses are tried only after Bonjour has had a moment")
}

// Sharing with other people's phones and other Mac accounts (ShareTest.swift).
try await ShareTest.run()

// Password health and the breach check (HealthTest.swift).
try await HealthTest.run()
// Password history across two devices; photos without their metadata (HistoryPhotoTest.swift).
try await HistoryPhotoTest.run()

// The locked home's unsynced changes (UnsyncedTest.swift).
try await UnsyncedTest.run()

try await BackupTest.run()
// Automatic sync on the local network (AutoSyncTest.swift).
try await AutoSyncTest.run()

// Last, because the Android device is "lost" in it.
print("-- add device: a new phone takes the lost phone's place")
/// `host` (the Mac unless named) adds `newPhone` with `survivor`, from the
/// vault opened as `typed`.
func addDevice(host hostDevice: Device = mac, typed: String, survivor: Device, newPhone: Device) async throws -> UInt8 {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    defer { server.stop() }
    let loc = FixedHosts(hosts: [("host", ep(p))])
    let stored = try hostDevice.find(typed).vault!
    // The decoy vault's public material, as the unlocked host has it.
    let peek = try await unlock(host: hostDevice, guest: survivor, vault: typed)
    let decoyVault = await peek.host.session.contents.decoy?.vault
    peek.lock()
    let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
    let seen = [hostDevice.name: Joins(), survivor.name: Joins(), newPhone.name: Joins()]
    joins.value = seen
    let host = Task { try await AddDeviceHost.run(server: server, identity: hostDevice.identity, stored: stored,
                                                  store: hostDevice.store, decoyVault: decoyVault, name: hostDevice.name,
                                                  showQR: { n, q in qrs[n]!.resolve(q) },
                                                  progress: { seen[hostDevice.name]!.add($0) }) }
    let s = Task {
        let scanned = try splitQr(text: try await qrs[1]!.wait())
        guard let st = try survivor.find(scanned.vaultName).vault else { throw VaultNameError.missing }
        let add = AddDeviceGuest.Survivor(store: survivor.store, identity: survivor.identity, adding: { _ in },
                                          name: survivor.name, progress: { seen[survivor.name]!.add($0) })
        let answer = try await UnlockGuest.answer(qr: scanned.qr, identity: survivor.identity, stored: st,
                                                  name: survivor.name, locator: loc, approve: { _ in true },
                                                  rename: nil, add: add)
        guard case .added = answer else { throw ProtocolError.unexpected("unlocked") }
    }
    let n = Task {
        let scanned = try splitQr(text: try await qrs[2]!.wait())
        let found = try newPhone.find(scanned.vaultName)
        guard found.vault == nil else { throw VaultNameError.alreadySetUp }
        let v = try await AddDeviceGuest.join(qr: scanned.qr, name: scanned.vaultName, slot: found.slot,
                                              decoySlot: found.decoySlot, store: newPhone.store,
                                              identity: newPhone.identity, locator: loc, deviceName: newPhone.name,
                                              hooks: .init(progress: { seen[newPhone.name]!.add($0) }))
        if !newPhone.store.hasMain { try newPhone.store.setMain(v.vault) }
    }
    do {
        let id = try await withTimeout(30) { try await host.value }
        try await withTimeout(10) { try await s.value }
        try await withTimeout(10) { try await n.value }
        return id
    } catch {
        _ = try? await withTimeout(10) { try await s.value }
        _ = try? await withTimeout(10) { try await n.value }
        throw error
    }
}
do {
    try mac.reload(); try phone.reload()
    // An earlier section deleted the vault on the Android device; it comes
    // back as the lost phone, holding what it had.
    let lostCopy = android.stored!
    // Deleting the second vault above took the Mac's decoy slot with it; a
    // real unlock makes it again.
    let warm = try await unlock(host: mac, guest: phone)
    let warmed = await settled(warm)
    let decoyBack = await eventually { (try? mac.find("not the name").vault?.isDecoy) == true }
    check(warmed && decoyBack,
          "a real unlock gives the Mac its decoy vault back")
    warm.lock()
    try mac.reload(); try phone.reload()
    let epoch = mac.stored.share.epoch()
    let key = mac.stored.vaultPublicKey
    let spare = Device("Test Spare Phone")
    // From the decoy vault: the same steps, then a failure, and nothing changes.
    do { _ = try await addDevice(typed: "not the name", survivor: phone, newPhone: spare); check(false, "an add from the decoy must fail") } catch {
        check((error as? AddDeviceError) == .failed && FailureText.describe(error) == "Could not add the device",
              "Add device from the decoy vault ends with \"Could not add the device\"")
        check(try spare.find("main").vault == nil && spare.slotFiles.isEmpty && mac.load("main")!.share.epoch() == epoch
              && phone.load("main")!.share.epoch() == epoch, "and nothing was saved on any device")
    }
    let newPhone = Device("Test New Phone")
    let id = try await addDevice(typed: "main", survivor: phone, newPhone: newPhone)
    try mac.reload(); try phone.reload()
    let added = try newPhone.load("main")!
    check(id == 3 && added.deviceId == 3, "the new phone took the lost phone's id")
    do {
        let j = joins.value!
        let all: [UInt8: String] = [1: mac.name, 2: phone.name, 3: newPhone.name]
        check([mac.name, phone.name, newPhone.name].allSatisfy { j[$0]!.last == JoinProgress(joined: all, newcomer: 3, complete: true) },
              "Add device: the picture ends complete with the new phone's name on all three")
        check(j.values.allSatisfy { js in js.seen.dropLast().allSatisfy { !$0.complete && !$0.edge(1, 3) && !$0.edge(2, 3) } }
              && j[newPhone.name]!.seen.first?.joined == [3: newPhone.name],
              "the new phone's lines stay empty until the key pieces are handed out")
        check(!(j[mac.name]!.seen.contains { $0.joined[3] != nil && $0.joined[3] != newPhone.name }),
              "the lost phone's name is never shown")
        check(try mac.load("main")!.names[3] == newPhone.name && phone.load("main")!.names[3] == newPhone.name
              && added.names[1] == mac.name && added.names[2] == phone.name,
              "the new phone's name replaces the lost one's, and it learns the others'")
    }
    check(try mac.stored.roster == phone.stored.roster && mac.stored.roster == added.roster
          && mac.stored.roster[3] == (try newPhone.identity.publicKey()), "all three hold the new roster")
    check(try [mac.stored, phone.stored, added].allSatisfy { $0.share.epoch() == epoch + 1 && $0.vaultPublicKey == key },
          "the key shares moved to the next epoch; the vault key is the same")
    check(try added.vault.toBytes() == mac.stored.vault.toBytes() && newPhone.store.isMain(added.vault),
          "the new phone holds the same vault, as its main vault")
    check(try mac.find("not the name").vault?.share.epoch() == epoch + 1, "the decoy slot took the new share too")
    let fresh = try await unlock(host: mac, guest: newPhone)
    check(await settled(fresh), "the Mac and the new phone unlock together, and the entries reach the new phone")
    check(await !fresh.guest.session.contents.entries.isEmpty, "the new phone has the vault's entries")
    fresh.lock()
    let other = try await unlock(host: newPhone, guest: phone)
    check(await settled(other), "the other phone and the new phone unlock together")
    other.lock()
    let decoyRun = try await unlock(host: mac, guest: newPhone, vault: "not the name")
    check(decoyRun.host.session.stored.isDecoy && decoyRun.guest.session.stored.isDecoy,
          "the decoy vault opens with the new phone too")
    decoyRun.lock()
    try android.store.save(lostCopy)
    check(try android.load("main")?.share.epoch() == epoch, "the lost phone still holds its old share")
    do { _ = try await unlock(host: mac, guest: android); check(false, "the lost phone must not unlock") } catch {
        check(true, "the lost phone can no longer unlock with the Mac (\(FailureText.describe(error)))")
    }
    do { _ = try await unlock(host: phone, guest: android); check(false, "the lost phone must not unlock") } catch {
        check(true, "nor with the other phone")
    }

    print("-- add device, hosted by a phone: the Mac scans, a new phone replaces phone 2")
    let phoneCopy = phone.stored!
    let third = Device("Test Third Phone")
    let id2 = try await addDevice(host: newPhone, typed: "main", survivor: mac, newPhone: third)
    try mac.reload()
    let host3 = try newPhone.load("main")!
    let got2 = try third.load("main")!
    check(id2 == 2 && got2.deviceId == 2 && host3.deviceId == 3, "the new phone took id 2 from a phone-hosted run")
    check(try mac.stored.roster == host3.roster && got2.roster == host3.roster
          && host3.roster[2] == (try third.identity.publicKey()) && host3.roster[1] == (try mac.identity.publicKey()),
          "the phone host, the Mac and the new phone hold the same roster")
    check(try [mac.stored, host3, got2].allSatisfy { $0.share.epoch() == epoch + 2 && $0.vaultPublicKey == key },
          "a phone-hosted run moves the shares on once more, same vault key")
    let mt = try await unlock(host: mac, guest: third)
    check(await settled(mt), "the Mac and the newest phone unlock together")
    mt.lock()
    try phone.store.save(phoneCopy)
    do { _ = try await unlock(host: mac, guest: phone); check(false, "the replaced phone must not unlock") } catch {
        check(true, "the replaced phone can no longer unlock")
    }

    print("-- add device: two phones replace a lost Mac; the new Mac scans in")
    let macCopy = mac.stored!
    let newMac = Device("Test New Mac")
    let id1 = try await addDevice(host: third, typed: "main", survivor: newPhone, newPhone: newMac)
    let m = try newMac.load("main")!
    let p2 = try third.load("main")!
    let p3 = try newPhone.load("main")!
    check(id1 == 1 && m.deviceId == 1, "the new Mac took id 1")
    check(try m.roster == p2.roster && m.roster == p3.roster && m.roster[1] == (try newMac.identity.publicKey()),
          "all three hold the roster with the new Mac")
    check(try [m, p2, p3].allSatisfy { $0.share.epoch() == epoch + 3 && $0.vaultPublicKey == key },
          "the Mac's replacement keeps the vault key")
    let nm = try await unlock(host: newMac, guest: newPhone)
    check(await settled(nm), "the new Mac unlocks with a phone, and gets the entries")
    check(await !nm.host.session.contents.entries.isEmpty, "the new Mac has the vault's entries")
    nm.lock()
    try mac.store.save(macCopy)
    do { _ = try await unlock(host: third, guest: mac); check(false, "the lost Mac must not unlock") } catch {
        check(true, "the lost Mac can no longer unlock")
    }
}

// The emergency key, with its own three devices (EmergencyTest.swift).
try await EmergencyTest.run()
// Two-device vaults, and setups hosted by a phone (TwoDeviceTest.swift).
try await TwoDeviceTest.run()

print("-- Get rate limit")
do {
    // GetThrottle.swift: 5 misses then one every 10 minutes; 30 finds then
    // one every 2 minutes; the boot clock, so a restart refills nothing.
    final class FakeClock: @unchecked Sendable { var t = 1000.0 }
    let clock = FakeClock()
    let secrets = MemorySecrets()
    let limit = GetThrottle(secrets: secrets, clock: { clock.t })
    func refused() -> Int? { do { try limit.check(); return nil } catch { return (error as? GetThrottled)?.seconds } }
    for _ in 0..<5 { try limit.check(); limit.record(found: false) }
    check(refused() == 600, "after 5 lookups that found nothing, Get is refused for 10 minutes")
    limit.record(found: true)
    check(refused() != nil, "a find does not give the misses back")
    clock.t += 599
    check((1...2).contains(refused() ?? 0), "the wait counts down")
    clock.t += 1
    check(refused() == nil, "after 10 minutes one more lookup may run")
    limit.record(found: false)
    clock.t = 5 // the boot clock starts again: a restart
    check(refused() == 600, "a restart refills nothing: the wait starts again")
    check(GetThrottle(secrets: secrets, clock: { clock.t }).isRefused, "the app and its extension count together")
    clock.t += 86_400
    for _ in 0..<30 { try limit.check(); limit.record(found: true) }
    check(refused() == 120, "after 30 finds, Get is refused for 2 minutes")
    check(GetThrottled(seconds: 30).errorDescription == "Too many tries. Wait a minute."
          && GetThrottled(seconds: 541).errorDescription == "Too many tries. Wait 10 minutes.", "the refusal says how long")

    // Through the quick tier: refused before the user check.
    let auth = CountingAuth()
    let tier = QuickTier(url: tmp.appendingPathComponent("limit-quick.bin"), key: SoftwareQuickKey(), auth: auth,
                         throttle: GetThrottle(secrets: MemorySecrets(), clock: { 0 }))
    for i in 0..<5 { _ = try await tier.find(site: "nothing\(i).example") }
    let asked = auth.count
    var stopped = false
    do { _ = try await tier.find(site: "nothing6.example") } catch is GetThrottled { stopped = true }
    check(stopped && auth.count == asked, "the sixth miss in a row is refused without asking for Face ID")
}

if let i = CommandLine.arguments.firstIndex(of: "--helper"), i + 1 < CommandLine.arguments.count {
    try await BrowserRelayTest.run(helper: CommandLine.arguments[i + 1], dir: tmp)
}

loop.stop(); decoy.stop()
try? FileManager.default.removeItem(at: tmp)
print("all checks passed")
exit(0)
