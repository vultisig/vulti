// Loopback protocol test (docs/APP-PROTOCOL.md v2): the Mac and two phones
// in one process, over real TCP on 127.0.0.1 with the apps' engines,
// framing and software keys. Exits non-zero on the first failed check.
//
//   VultiHarness            run everything
//   VultiHarness -v         with a frame log
//   VultiHarness --probe    find running hosts over Bonjour
//   VultiHarness --helper <path to vulti-native-host>   also test the
//                           browser relay end to end through the real helper
import CryptoKit
import Foundation
import Network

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

final class Box<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var _value: T?
    var value: T? {
        get { lock.withLock { _value } }
        set { lock.withLock { _value = newValue } }
    }
}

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
    var stored: StoredVault!
    init(_ name: String) {
        self.name = name
        let dir = tmp.appendingPathComponent(name)
        store = VaultStore(dir: dir, secrets: MemorySecrets())
        quick = QuickTier(url: dir.appendingPathComponent("quick.bin"), key: key, auth: auth)
    }
    func reload() throws { stored = try store.load()! }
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
let setupQR = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
var hostHooks = SetupHostHooks()
hostHooks.showQR = { slot, q in setupQR[slot]!.resolve(q) }
let setupTask = Task { try await SetupHost.run(server: loop, identity: mac.identity, store: mac.store, hooks: hostHooks) }
let phoneSetup = Task { try await SetupGuest.run(qr: try await setupQR[2]!.wait(), identity: phone.identity,
                                                 locator: locator, hooks: SetupGuestHooks()) }
let androidSetup = Task { try await SetupGuest.run(qr: try await setupQR[3]!.wait(), identity: android.identity,
                                                   locator: locator, hooks: SetupGuestHooks()) }
let (macSetup, phoneNew, androidNew) = try await withTimeout(60) {
    try await (setupTask.value, phoneSetup.value, androidSetup.value)
}
try phone.store.save(phoneNew)
try android.store.save(androidNew)
try mac.reload(); try phone.reload(); try android.reload()
check(phone.stored.deviceId == 2 && android.stored.deviceId == 3, "phones got ids 2 and 3 in scan order")
check(mac.stored.roster == phone.stored.roster && mac.stored.roster == android.stored.roster, "all three store the same roster")
check(mac.stored.vaultPublicKey == phone.stored.vaultPublicKey && mac.stored.vaultPublicKey == android.stored.vaultPublicKey,
      "all three derived the same vault key")
check(try mac.stored.vault.toBytes() == phone.stored.vault.toBytes(), "all three store the same vault")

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
check(try await mac.quick.get(site: "https://first.example/login") == [Credential(username: "u", password: "p1")]
      && mac.auth.count == 2, "Get on the Mac finds it, with a fresh user check")
macAfterSetup.lock()
try mac.reload()

// ---------------------------------------------------------------- locked saves
print("-- locked Get / Add")
let phoneGetsBefore = phone.auth.count
try await phone.quick.lockedAdd(EntryList.new(site: "login.bank.com", username: "alice", password: "hunter2"),
                                stored: phone.stored, store: phone.store)
check(phone.auth.count == phoneGetsBefore + 1, "locked Add asks once")
check(try await phone.quick.get(site: "www.bank.com") == [Credential(username: "alice", password: "hunter2")],
      "Get finds the locked save at once on the same device")
check(try await phone.quick.get(site: "other.org") == [], "Get for an unknown site returns none")
check(try await phone.quick.get(site: "  ") == nil, "Get for something that is not a site returns nil")
check(phone.auth.count == phoneGetsBefore + 4 - 1, "each Get asks once (\(phone.auth.count - phoneGetsBefore) checks)")
try await android.quick.lockedAdd(EntryList.new(site: "mail.example", username: "alice", password: "mail-pw"),
                                  stored: android.stored, store: android.store)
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

/// `host` shows the unlock QR, `guest` scans it.
func unlock(host: Device, guest: Device, approve: Bool = true,
            hostTiming: Link.Timing = Link.Timing(), guestTiming: Link.Timing = Link.Timing(),
            guestPausesPings: Bool = false) async throws -> Pair {
    let server = try HostServer(bonjourName: nil, loopbackOnly: true)
    let p = try await server.start()
    let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (host.name, ep(p))])
    let shown = OneShot<String>()
    let asked = Box<String>()
    let hostStored = host.stored!, guestStored = guest.stored!
    let h = Task {
        try await UnlockHost.run(server: server, identity: host.identity, stored: hostStored, name: host.name,
                                 showQR: { shown.resolve($0) })
    }
    let g = Task {
        try await UnlockGuest.run(qr: try await shown.wait(), identity: guest.identity, stored: guestStored,
                                  name: guest.name, locator: loc,
                                  approve: { name in asked.value = name; return approve })
    }
    let (ho, go): (UnlockOutcome, UnlockOutcome)
    do { (ho, go) = try await withTimeout(30) { try await (h.value, g.value) } } catch { server.stop(); throw error }
    let hs = Box<UnlockedDevice.State>(), gs = Box<UnlockedDevice.State>()
    let hd = try await UnlockedDevice.start(stored: hostStored, unlocked: ho.unlocked, store: host.store, outcome: ho,
                                            quick: host.quick, grant: nil, linkTiming: hostTiming,
                                            onState: { hs.value = $0 })
    // The guest's approval check covers its rebuilds.
    let gd = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: guest.store, outcome: go,
                                            quick: guest.quick, grant: AuthGrant(context: nil), linkTiming: guestTiming,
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
check(mac.store.loadNames()[2] == "Test Phone" && phone.store.loadNames()[1] == "Test Mac", "both remember the other's name")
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
check(await eventually { a.guestState.value.map { $0.rebuilds >= 4 } ?? false },
      "the phone rebuilt its quick store after each change (\(a.guestState.value?.rebuilds ?? 0) rebuilds)")
check(phone.auth.count == macGuestAuthBefore, "phone rebuilds ran under the unlock approval's check: no extra prompt")
let macAuthBeforeGet = mac.auth.count
check(await eventually { (try? await mac.quick.get(site: "bank.com")) == [Credential(username: "alice", password: "hunter3")] },
      "the Mac's quick store follows the synced edit")
check(await eventually { (try? await phone.quick.get(site: "first.example")) == [] }, "the phone's quick store drops the deleted site")
check(mac.auth.count > macAuthBeforeGet, "every Get asks again (\(mac.auth.count - macAuthBeforeGet) Gets, \(mac.auth.count - macAuthBeforeGet) checks)")

// A rebuild the user declines leaves the store stale; the next Get
// rebuilds it under its own single check.
do {
    let staleDev = Device("Stale")
    staleDev.auth.refuse = true
    let st = Box<UnlockedDevice.State>()
    let sd = try await UnlockedDevice.start(stored: try mac.store.load()!, unlocked: a.host.session.unlocked, store: nil, outcome: nil,
                                            quick: staleDev.quick, grant: nil, onState: { st.value = $0 })
    check(await eventually { sd.staleEntries() != nil }, "a declined rebuild marks the quick store stale")
    staleDev.auth.refuse = false
    let before = staleDev.auth.count
    let got = try await staleDev.quick.get(site: "bank.com", rebuildFirst: sd.staleEntries())
    sd.markFresh()
    check(got == [Credential(username: "alice", password: "hunter3")] && staleDev.auth.count == before + 1,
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
                                stored: phone.stored, store: phone.store)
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
let extVault = group.vault()!
try await extTier.lockedAdd(EntryList.new(site: "https://news.example/login", username: "dan", password: "news-pw")) {
    try group.addProposal(try extVault.sealEntry(entry: $0))
}
check(try await extTier.get(site: "news.example") == [Credential(username: "dan", password: "news-pw")],
      "a save from the extension is fillable at once")
check(try group.importProposals(into: android.stored, store: android.store) == 1, "the app imports the extension's save")
check(try group.importProposals(into: android.stored, store: android.store) == 0, "and only once")
try android.reload()
let x = try await unlock(host: mac, guest: android)
let xSettled = await settled(x)
let macHasNews = await x.host.session.contents.entries.contains { $0.host == "news.example" && $0.username == "dan" }
check(xSettled && macHasNews, "the extension's save joins the vault at the next unlock, on both devices")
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
                                  stored: android.stored, store: android.store)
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
    let q = try await shown.wait()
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
    let host = Task { try await SetupHost.run(server: loop, identity: SoftwareIdentity(), store: failStore, hooks: h) }
    let first = Task { try await SetupGuest.run(qr: try await q[2]!.wait(), identity: SoftwareIdentity(),
                                                locator: locator, hooks: SetupGuestHooks()) }
    // The second phone connects and then drops before `confirmed`.
    let second = Task {
        let qr = try await q[3]!.wait()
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
    check((try failStore.load()) == nil, "failed setup leaves nothing stored")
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

// Framing limits.
check((try? Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x01]))) == nil, "frames over 1 MiB are rejected")
check(try Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x00])) == 1 << 20, "a 1 MiB frame is accepted")

if let i = CommandLine.arguments.firstIndex(of: "--helper"), i + 1 < CommandLine.arguments.count {
    try await BrowserRelayTest.run(helper: CommandLine.arguments[i + 1], dir: tmp)
}

loop.stop(); decoy.stop()
try? FileManager.default.removeItem(at: tmp)
print("all checks passed")
exit(0)
