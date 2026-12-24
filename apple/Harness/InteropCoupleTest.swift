// A couple across the two implementations (docs/SPEC.md 6.37,
// docs/APP-PROTOCOL.md "Homes"): this harness is device S (the Swift apps'
// code), the Kotlin engine is device K (android/engine-test,
// `interop-couple <dir>`, InteropCoupleTest.kt), each in its own process,
// over real TCP on 127.0.0.1. They take turns through files in a shared
// folder, as `--interop` does (InteropTest.put / take).
//
// Each device is in BOTH vaults: "alpha" (A) is made on S with K as its
// other device; "beta" (B) is made on K, in a home (+) made there, with S
// joining in a home (+) made here. The same site and username are in both,
// with different passwords and different one-time code secrets.
//
// S runs automatic sync as the app does (Shared/UI/AutoSyncModel.swift,
// which the harness does not compile): one door, behind it a room for each
// home (the open vault's host, a locked home's host), and one guest for each
// home dialing K's host. K's one AutoSync dials the door and hosts.
import CryptoKit
import Foundation
import Network

enum InteropCoupleTest {
    static let site = "couple.example", user = "sam"
    static let secretA = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", secretB = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
    /// The sites saved while locked, by the vault they are saved in.
    static let sitesA: Set<String> = ["k-in-a.example", "s-in-a.example", "s-f-a.example", "k-f-a.example"]
    static let sitesB: Set<String> = ["k-in-b.example", "s-in-b.example", "k-f-b.example", "k-d-b.example", "s-d-b.example"]

    static func put(_ name: String, _ text: String) throws { try InteropTest.put(name, text) }
    static func take(_ name: String) async throws -> String { try await InteropTest.take(name) }

    /// Automatic sync on S, as `AppModel` composes it (AutoSyncModel.swift).
    final class Side: @unchecked Sendable {
        let homes: Homes
        let identity: IdentityKeyProvider
        let key: SoftwareQuickKey
        let name: String
        let door: SyncDoor
        private let lock = NSLock()
        private var lockedHosts: [Int: LockedSyncHost] = [:]
        private var host: AutoSyncHost?
        private var hostHome = 0
        private var unlocked: UnlockedDevice?
        private var unlockedHome = 0
        private var guests: [Int: AutoSyncGuest] = [:]
        private var showing = false
        /// K's automatic-sync host, as browsing would find it.
        private var kotlin: NWEndpoint?
        let events = [0: AutoSyncTest.Events(), 1: AutoSyncTest.Events()]

        init(homes: Homes, identity: IdentityKeyProvider, key: SoftwareQuickKey, name: String) throws {
            self.homes = homes
            self.identity = identity
            self.key = key
            self.name = name
            door = try SyncDoor(identity: identity, advertise: false, loopbackOnly: true, tailcat: nil)
        }

        func unlocked(in n: Int) -> UnlockedDevice? { lock.withLock { unlockedHome == n ? unlocked : nil } }
        func lockedHost(_ n: Int) -> LockedSyncHost? { lock.withLock { lockedHosts[n] } }
        func guest(_ n: Int) -> AutoSyncGuest? { lock.withLock { guests[n] } }
        var isShowing: Bool { lock.withLock { showing } }
        var hosts: [NWEndpoint] { lock.withLock { kotlin.map { [$0] } ?? [] } }
        func found(_ k: NWEndpoint) { lock.withLock { kotlin = k } }

        /// A QR session is on screen: automatic connections wait (`AutoSyncState.qrShowing`).
        func show(_ on: Bool) {
            let (h, l): (AutoSyncHost?, [LockedSyncHost]) = lock.withLock { showing = on; return (host, Array(lockedHosts.values)) }
            door.paused = on
            h?.paused = on
            l.forEach { $0.paused = on }
        }

        private func openDoor() {
            let rooms: [(Int, any SyncRoom)] = lock.withLock {
                lockedHosts.map { ($0.key, $0.value as any SyncRoom) } + (host.map { [(hostHome, $0 as any SyncRoom)] } ?? [])
            }
            for n in 0..<2 { door.set(rooms.first { $0.0 == n }?.1, home: n) }
        }

        private func stopLockedHosts() {
            let all: [LockedSyncHost] = lock.withLock { defer { lockedHosts = [:] }; return Array(lockedHosts.values) }
            all.forEach { $0.stop() }
            openDoor()
        }

        /// `AppModel.startAutoSync`: from scratch, each home in its current role.
        func start() {
            say("start")
            stopLockedHosts()
            let old: [AutoSyncGuest] = lock.withLock {
                defer { guests = [:] }
                for (n, g) in guests { retired[n, default: []].append(g) }
                return Array(guests.values)
            }
            old.forEach { $0.end() }
            let all = homes.all.filter { h in !homes.isNew(h) && (h.store.hasVault || h.store.member.membership() != nil) }
            guard !all.isEmpty, let ownKey = try? key.publicKey() else { return }
            let (h, hh, qr): (AutoSyncHost?, Int, Bool) = lock.withLock { (host, hostHome, showing) }
            var lhs: [Int: LockedSyncHost] = [:]
            for x in all where !(h != nil && hh == x.number) && LockedSyncHost.canHost(x.main) {
                guard let lh = try? LockedSyncHost(identity: identity, main: x.main, blobs: x.store.blobs, noteKey: ownKey, name: name,
                                                   advertise: false, loopbackOnly: true, pollInterval: 0.5, tailcat: nil, room: true)
                else { continue }
                lh.paused = qr
                lhs[x.number] = lh
            }
            lock.withLock { lockedHosts = lhs }
            openDoor()
            var gs: [Int: AutoSyncGuest] = [:]
            let identity = self.identity, name = self.name
            for x in all {
                let n = x.number, main = x.main, blobs = x.store.blobs, memberBlobs = x.store.memberBlobs
                let ev = events[n]!
                gs[n] = AutoSyncGuest(context: { [weak self] in
                    guard let self, !self.isShowing else { return nil }
                    let u = self.unlocked(in: n)
                    let locked = u == nil ? self.lockedHost(n) : nil
                    return AutoSyncContext(identity: identity, name: name, main: main, ownKey: ownKey, unlocked: u,
                                           blobs: blobs, memberBlobs: memberBlobs,
                                           lockedSession: locked.map { lh in { id in lh.hasSession(with: id) } }, pollInterval: 0.5)
                }, events: { ev.add($0) })
            }
            lock.withLock { guests = gs }
            // What the browser does for each host it sees: once for each home, and again while
            // `connect` says when (capped at 3 s here: the app looks at its own hosts every 30 s).
            for endpoint in hosts {
                CodePieces.shared.scanHostAppeared(endpoint)
                for (n, g) in gs {
                    Task.detached { [weak self] in
                        while let wait = await g.connect(endpoint) {
                            try? await Task.sleep(nanoseconds: min(wait, 3) * 1_000_000_000)
                            guard let self, self.guest(n) === g else { return }
                        }
                    }
                }
            }
        }

        /// `AppModel.unlockedForAutoSync`.
        func unlockedNow(_ d: UnlockedDevice, home n: Int) throws {
            stopLockedHosts()
            let h = try AutoSyncHost(device: d, identity: identity, from: name, advertise: false, loopbackOnly: true, tailcat: nil, room: true)
            h.paused = isShowing
            lock.withLock { unlocked = d; unlockedHome = n; host = h; hostHome = n }
            openDoor()
            start()
        }

        /// `AppModel.lockedForAutoSync`.
        func lockedNow() {
            let h: AutoSyncHost? = lock.withLock { defer { host = nil; unlocked = nil }; return host }
            h?.stop()
            openDoor()
            start()
        }

        /// Samples in which home `n` had a session with device `id` both ways at once: one K dialed
        /// to the door and one this device's guest dialed ("one session per pair and mark").
        private var twice: [Int: Int] = [:]
        /// The guests an earlier `start` made, by home: closed (`closeAll`) and no longer held, as the app's are.
        private var retired: [Int: [AutoSyncGuest]] = [:]
        /// Sessions open now on guests that were closed and replaced.
        func leftOpen(_ n: Int) -> Int { lock.withLock { retired[n] ?? [] }.reduce(0) { $0 + $1.openSessions } }
        func bothWays(_ n: Int) -> Int { lock.withLock { twice[n] ?? 0 } }
        /// What happened when, for a failed check's message: each start, and each change in a home's
        /// sessions (door / guest) and in how many copies its inbox carries.
        let timeline = Gathered<String>()
        private let began = Date()
        func say(_ what: String) { timeline.add(String(format: "%.3f %@", Date().timeIntervalSince(began), what)) }
        func watch(_ peers: [Int: UInt8]) {
            Task.detached { [weak self] in
                var last: [Int: String] = [:]
                while let self, !Task.isCancelled {
                    for (n, id) in peers.sorted(by: { $0.key < $1.key }) {
                        let door = self.lockedHost(n)?.hasSession(with: id) == true, dialed = self.guest(n)?.openSessions ?? 0
                        if door && dialed > 0 { self.lock.withLock { self.twice[n, default: 0] += 1 } }
                        let carried = self.homes.home(n)?.main.inboxEntries().filter(\.meta.carried).count ?? 0
                        let now = "home \(n): door \(door ? 1 : 0) guest \(dialed) on closed guests \(self.leftOpen(n)) carried \(carried)"
                        if last[n] != now { last[n] = now; self.say(now) }
                    }
                    try? await Task.sleep(nanoseconds: 2_000_000)
                }
            }
        }

        func stop() {
            let (h, gs): (AutoSyncHost?, [AutoSyncGuest]) = lock.withLock { defer { host = nil; guests = [:] }; return (host, Array(guests.values)) }
            stopLockedHosts()
            h?.stop()
            gs.forEach { $0.end() }
            door.stop()
        }
    }

    /// What `AppModel.enterUnlocked` does with an unlock's outcome, in the home `d` is of.
    static func open(_ d: Device, _ stored: StoredVault, _ o: UnlockOutcome, grant: AuthGrant?) async throws -> UnlockedDevice {
        if !stored.isDecoy, d.store.holds(stored.slot) { d.store.takeOpened(stored) }
        if d.store.isVault(stored.vault) { try d.store.main.importProposals(into: stored, store: d.store) }
        let u = try await UnlockedDevice.start(stored: stored, unlocked: o.unlocked, store: d.store, outcome: o,
                                               quick: d.quick, grant: grant, onState: { _ in })
        d.store.clearUnopened()
        return u
    }

    /// The sites of what waits in a home's inbox, this device's saves and the copies it carries.
    static func rows(_ d: Device) async -> Set<String> {
        Set(((try? await d.quick.unsynced(main: d.store.main))?.changes ?? []).compactMap(\.site))
    }
    static func own(_ d: Device) -> Int { d.store.main.inboxEntries().filter { !$0.meta.carried }.count }
    static func carried(_ d: Device) -> Int { d.store.main.inboxEntries().filter(\.meta.carried).count }
    /// A home's inbox for a failed check's message: each item's hash (its start), size, and whether its note is kept.
    static func inbox(_ d: Device) -> String {
        d.store.main.inboxEntries().map { e in
            let note = FileManager.default.fileExists(atPath: e.url.deletingPathExtension().appendingPathExtension("note").path)
            return "\(e.meta.carried ? "carried" : "own") \(e.hash.prefix(8)) \(e.item.count)b\(note ? " note" : "")\(e.meta.id.isEmpty ? "" : " id")\(e.meta.blob.isEmpty ? "" : " blob")"
        }.sorted().joined(separator: ", ")
    }
    static func passwords(_ d: Device) async -> [String] { ((try? await d.quick.get(site: site)) ?? nil)?.map(\.password) ?? [] }

    /// A connection to K's automatic-sync host as a guest opens one, then
    /// `first` as its first message: the type of what K answers, "closed"
    /// when K closes it with no answer, "timeout" when neither comes.
    /// `until`: answers of other types are passed over.
    static func probe(_ at: NWEndpoint, as d: Device, first: JSON, until: String? = nil) async -> String {
        await probed(at, as: d, first: first, until: until).0
    }

    static func probed(_ at: NWEndpoint, as d: Device, first: JSON, until: String?) async -> (String, JSON?) {
        let conn = FramedConnection(endpoint: at)
        do {
            try await conn.start()
            let offer = try await withTimeout(10) { try await conn.receive() }
            guard offer.t == "offer", let qr = offer["qr"] as? String, let info = try? readOffer(qr: qr), info.purpose == .sync else {
                conn.close()
                return ("no offer", nil)
            }
            let responder = try SessionResponder(qr: qr, identity: d.identity, allowedPeers: ScanDial.peers(d.store.main, identity: d.identity))
            try conn.send(["t": "hello", "sid": Wire.hex(info.sessionId), "response": Wire.b64(responder.response()),
                           Wire.rawKey: 1, Wire.packKey: 1, Wire.sketchKey: Wire.sketchFlag])
            let reply = try await withTimeout(15) { try await conn.receive() }
            guard reply.t == "finish" else { conn.close(); return ("refused: \(reply["reason"] as? String ?? reply.t)", nil) }
            let ch = SecureChannel(conn: conn, session: try responder.complete(finishMessage: try reply.bytes("finish")),
                                   peerName: "probe", raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply), sketches: Wire.readsSketches(reply))
            try ch.send(first)
            do {
                let m = try await withTimeout(25) { try await ch.next { until == nil || $0.t == until } }
                ch.close()
                return (m.t, m)
            } catch ProtocolError.timeout {
                ch.close()
                return ("timeout", nil)
            } catch {
                ch.close()
                return ("closed", nil)
            }
        } catch {
            conn.close()
            return ("failed: \(error)", nil)
        }
    }

    struct Asked: Sendable {
        let ask: CodePieces.ScanAsk
        let mark: String?
        /// The home the app would open the camera for (`Homes.home(mark:peer:)`).
        let home: Int?
    }

    static func run(_ at: URL) async throws {
        InteropTest.dir = at
        let dir = tmp.appendingPathComponent("interop-couple-s")
        let homes = Homes(dir: dir, secrets: MemorySecrets())
        let s0 = Device("Interop S", home: homes.front)
        let wholeA = try totpFromSecret(secret: secretA, issuer: "Couple", account: user)
        let wholeB = try totpFromSecret(secret: secretB, issuer: "Couple", account: user)
        let fixed = Date(timeIntervalSince1970: 1_800_000_015)
        func code(_ t: Totp?, _ at: Date) -> String { OneTimeCode.now(t, at: at) ?? "none" }
        check(code(wholeA, fixed) != code(wholeB, fixed), "couple interop: the two vaults' code secrets give different codes")

        // ------------------------------------------------------------ setup
        print("-- couple interop: alpha is made on S, K scans")
        let qrA = OneShot<String>()
        var hooks = SetupHostHooks()
        hooks.showQR = { slot, q in if slot == 2 { qrA.resolve(q) } }
        let foundA = try s0.find("alpha")
        let hostA = Task { try await SetupHost.run(server: loop, identity: s0.identity, store: s0.store, name: "alpha",
                                                   slot: foundA.slot, decoySlot: foundA.decoySlot,
                                                   deviceName: s0.name, devices: 2, hooks: hooks) }
        try put("a.port", "\(port)")
        try put("a.qr", try await qrA.wait())
        let ra = try await withTimeout(90) { try await hostA.value }
        if !s0.store.hasVault { try s0.store.setVault(ra.stored.vault) }
        let kotlinA = try await take("a.done")
        ra.link?.end()
        check(kotlinA == "2" && ra.stored.roster.count == 2, "couple interop: K joined alpha, made on S, as device 2 (\(kotlinA))")

        print("-- couple interop: beta is made on K in a (+) home; S joins it in a (+) home")
        try put("b.go", "1")
        let kSetupPort = UInt16(try await take("b.port"))!
        let scannedB = try splitQr(text: try await take("b.qr"))
        let sNew = try homes.addNew()
        let s1 = Device("Interop S", home: sNew, like: s0)
        let fB = try s1.find(scannedB.vaultName)
        check(sNew.number == 1 && fB.vault == nil && !Homes.refusesAdd(in: sNew, found: fB),
              "couple interop: (+) on S makes home 1, which holds nothing under the scanned name")
        let rb = try await withTimeout(60) {
            try await SetupGuest.run(qr: scannedB.qr, name: scannedB.vaultName, slot: fB.slot, decoySlot: fB.decoySlot,
                                     deviceName: s1.name, identity: s1.identity,
                                     locator: FixedHosts(hosts: [("kotlin", ep(kSetupPort))]), hooks: SetupGuestHooks())
        }
        try s1.store.saveSetup(rb.stored, decoy: rb.decoy)
        rb.link?.clearFlag = PictureKeyLink.flagClearer(store: s1.store, vault: rb.stored)
        if !s1.store.hasVault { try s1.store.setVault(rb.stored.vault) }
        let kotlinB = try await take("b.done")
        rb.link?.end()
        homes.keep(sNew)
        guard let markA = homes.home(0)?.mark, let markB = homes.home(1)?.mark else { check(false, "couple interop: both homes hold a vault"); return }
        check(kotlinB == "ok" && rb.stored.roster.count == 2 && markA != markB && homes.count == 2 && homes.front.number == 1,
              "couple interop: S joined beta, made on K, in home 1; S holds both vaults, beta in front (\(kotlinB))")
        try put("marks", "\(markA) \(markB)")
        let kotlinMarks = try await take("marks.k")
        check(kotlinMarks == "ok", "couple interop: K holds the same two vaults, each in its own home (\(kotlinMarks))")
        func dev(_ h: Home) -> Device { h.number == 0 ? s0 : s1 }
        guard let homeA = homes.home(0), let homeB = homes.home(1) else { return }

        // ------------------------------------------------------- sync starts
        let side = try Side(homes: homes, identity: s0.identity, key: s0.key, name: s0.name)
        // As `AppModel.init` wires them.
        let arrived = Gathered<CodePieces.Piece>(), backs = Gathered<CodePieces.CodeBack>(), asks = Gathered<Asked>()
        CodePieces.shared.onArrived { arrived.add($0) }
        CodePieces.shared.onCodeBack { backs.add($0) }
        CodePieces.shared.useRosters { mark in
            let h = (mark ?? "").isEmpty ? homes.front : homes.home(mark: mark)
            return h?.main.mainRoster().map { ($0.device, Set($0.roster.keys)) }
        }
        CodePieces.shared.onScanAskOf({ a, mark, peer in
            if let mark, !mark.isEmpty, homes.home(mark: mark) == nil { return }
            asks.add(Asked(ask: a, mark: mark, home: homes.home(mark: mark, peer: peer)?.number))
        }, end: { _ in })
        let identity = s0.identity
        CodePieces.shared.useScanDial({ m, endpoint in
            let mark = (m["mark"] as? String) ?? ""
            guard let main = (mark.isEmpty ? homes.front : homes.home(mark: mark))?.main else { return }
            Task.detached {
                await ScanDial.send(m, over: FramedConnection(endpoint: endpoint), identity: identity,
                                    pinned: ScanDial.peers(main, identity: identity))
            }
        }, hosts: { side.hosts })
        try put("s.door", "\(try await side.door.start())")
        let kAuto = ep(UInt16(try await take("k.auto"))!)
        side.found(kAuto)
        side.start()
        // K's device id in each vault (for a failed check's message only).
        let kIn: [Int: UInt8] = [0: homeA.main.mainRoster()?.roster.keys.first { $0 != homeA.main.mainRoster()?.device } ?? 0,
                                 1: homeB.main.mainRoster()?.roster.keys.first { $0 != homeB.main.mainRoster()?.device } ?? 0]
        side.watch(kIn)
        /// The front changes, as `AppModel.setFront`: the file, then the sync sessions again.
        func toFront(_ h: Home) { homes.bringToFront(h); side.start() }

        // ---------------------------------------- 3 + 1: unlock alpha by scan
        /// S shows alpha's unlock code and asks K to scan it; K answers. The open vault.
        func unlockAlpha(_ step: String) async throws -> UnlockedDevice {
            if homes.front !== homeA { toFront(homeA) }
            side.show(true)
            let server = try HostServer(bonjourName: nil, loopbackOnly: true)
            let p = try await server.start()
            let shown = OneShot<String>()
            guard let stored = try s0.find("alpha").vault, !stored.isDecoy else { throw VaultNameError.missing }
            let h = Task { try await UnlockHost.run(server: server, identity: s0.identity, stored: stored, name: s0.name,
                                                    showQR: { shown.resolve($0) }) }
            let qr = try await shown.wait()
            let ask = CodePieces.shared.askScan(for: "unlock", by: s0.name, mark: markA)
            try put("\(step).port", "\(p)")
            try put("\(step).qr", qr)
            try put("\(step).ask", ask)
            let ho = try await withTimeout(60) { try await h.value }
            CodePieces.shared.endScanAsk(ask)
            side.show(false)
            let d = try await open(s0, stored, ho, grant: nil)
            server.stop()
            try side.unlockedNow(d, home: 0)
            let joined = try await take("\(step).joined")
            check(joined == "ok", "couple interop [3]: K, with beta in front, took S's ask to scan as alpha's, found alpha's home for the code and unlocked it (\(joined))")
            return d
        }
        print("-- couple interop: S shows alpha's unlock code; K scans with beta in front")
        var sd = try await unlockAlpha("u1")
        var la = EntryList.new(site: site, username: user, password: "pw-A")
        la.totp = wholeA
        try await sd.save(la)
        try put("u1.saved", "1")
        let k1 = try await take("u1.k")
        check(k1 == "ok", "couple interop [1]: alpha's login, saved on S, is in alpha on K (\(k1))")
        try put("u1.lock", "1")
        _ = try await take("u1.locked")
        sd.lock()
        side.lockedNow()
        // (The quick store is rebuilt after the vault's contents change, not with them.)
        _ = await eventually(10) { await passwords(s0) == ["pw-A"] }
        let pa0 = await passwords(s0), pa1 = await passwords(s1)
        check(pa0 == ["pw-A"] && pa1.isEmpty, "couple interop [1]: locked, S's alpha home gives the login and its beta home has none (\(pa0.count) / \(pa1.count))")

        // ------------------------------------------ 3 + 1: unlock beta by scan
        print("-- couple interop: K shows beta's unlock code; S scans with alpha in front")
        try put("u2.go", "1")
        let kUnlockPort = UInt16(try await take("u2.port"))!
        let scanned = try splitQr(text: try await take("u2.qr"))
        let kAsk = try await take("u2.ask")
        let came = await eventually(20) { asks.all.contains { $0.ask.id == kAsk } }
        let got = asks.all.filter { $0.ask.id == kAsk }
        check(came && got.count == 1 && got[0].mark == markB && got[0].home == 1 && got[0].ask.what == "unlock" && homes.front === homeA,
              "couple interop [3]: K's ask to scan is beta's, and reaches beta's home on S, once, though alpha is in front (\(got.map { $0.home ?? -1 }))")
        let shown = try readOffer(qr: scanned.qr).identity
        let (fScan, hScan) = try Homes.findScanned(name: scanned.vaultName, key: s0.key.provider(AuthGrant(context: nil)),
                                                   among: homes.frontFirst, shown: shown)
        guard hScan === homeB, let storedB = fScan.vault, !storedB.isDecoy else {
            check(false, "couple interop [3]: the scanned code finds beta's home on S, though alpha is in front (home \(hScan.number))")
            return
        }
        check(homes.front === homeA, "couple interop [3]: the scanned code finds beta's home on S, though alpha is in front")
        toFront(homeB)
        let go = try await withTimeout(30) {
            try await UnlockGuest.run(qr: scanned.qr, identity: s1.identity, stored: storedB, name: s1.name,
                                      locator: FixedHosts(hosts: [("kotlin", ep(kUnlockPort))]), approve: { _ in true })
        }
        let sb = try await open(s1, storedB, go, grant: AuthGrant(context: nil))
        try side.unlockedNow(sb, home: 1)
        try put("u2.joined", "ok")
        _ = try await take("u2.saved")
        let inB = await eventually(20) { await sb.session.contents.entries.contains { $0.host == site && $0.password == "pw-B" } }
        let entriesB = await sb.session.contents.entries.filter(\.isLive)
        check(inB && entriesB.filter { $0.host == site }.count == 1 && !entriesB.contains { $0.password == "pw-A" },
              "couple interop [1]: beta's login, saved on K, is in beta on S; nothing of alpha is in beta (\(entriesB.count) entries)")
        // 5, the other way: K shares from beta; S, with alpha in front, scans.
        sb.lock()
        side.lockedNow()
        toFront(homeA)
        try put("u2.share.go", "1")
        let kSharePort = UInt16(try await take("u2.share.port"))!
        let kShareQr = try await take("u2.share.qr")
        let grant = AuthGrant(context: nil)
        let joinB = Task {
            try await ShareGuest.run(qr: kShareQr, identity: s0.identity, name: s0.name,
                                     locator: FixedHosts(hosts: [("kotlin", ep(kSharePort))]),
                                     main: s0.store.main, quick: s0.quick, key: s0.key.provider(grant),
                                     ownKey: try s0.key.publicKey(), grant: grant, blobs: s0.store.memberBlobs)
        }
        let joinedB = await ShareTest.result(joinB)
        let kShare = try await take("u2.share.k")
        check(ShareTest.shareError(joinedB) == .denied && s0.store.member.membership() == nil && s1.store.member.membership() == nil,
              "couple interop [5]: S, which holds beta in its other home, is refused K's share of beta: no membership beside alpha (\(joinedB))")
        check(kShare == "ok", "couple interop [5]: K refused it as its own vault's device, without asking (\(kShare))")
        try put("u2.lock", "1")
        _ = try await take("u2.locked")
        _ = await eventually(10) { await passwords(s1) == ["pw-B"] }
        let pb0 = await passwords(s0), pb1 = await passwords(s1)
        check(pb0 == ["pw-A"] && pb1 == ["pw-B"],
              "couple interop [1]: a Get in each home on S gives that vault's password and never the other's (\(pb0.count) / \(pb1.count))")

        // ------------------------------------------------------ 2: locked saves
        print("-- couple interop: locked saves, each to the vault in front")
        try put("l.go", "1")
        _ = try await take("l.k.saved")
        func save(_ site: String) async throws {
            let d = dev(homes.front)
            try await d.quick.lockedAdd(EntryList.new(site: site, username: "sam", password: "pw-\(site)"), main: d.store.main)
        }
        try await save("s-in-a.example")
        toFront(homeB)
        try await save("s-in-b.example")
        let landed = await eventually(40) {
            let a = await rows(s0), b = await rows(s1)
            return a == ["s-in-a.example", "k-in-a.example"] && b == ["s-in-b.example", "k-in-b.example"]
        }
        let ra0 = await rows(s0), rb1 = await rows(s1)
        check(landed && own(s0) == 1 && carried(s0) == 1 && own(s1) == 1 && carried(s1) == 1,
              "couple interop [2]: K's locked save with alpha in front is in alpha's inbox on S, its save with beta in front in beta's, and S's own saves are where they were made (alpha \(ra0.sorted()), beta \(rb1.sorted()); alpha's inbox: \(inbox(s0)); beta's: \(inbox(s1)); samples with a session both ways at once: alpha \(side.bothWays(0)), beta \(side.bothWays(1)); the last of S's sync: \(side.timeline.all.suffix(40).joined(separator: " | ")))")
        try put("l.s", landed ? "ok" : "alpha \(ra0.sorted()) beta \(rb1.sorted())")
        let lk = try await take("l.k")
        check(lk == "ok", "couple interop [2]: the same on K: each of S's saves is in the inbox of the vault it was made in (\(lk))")

        // --------------------------------------------------------- 4: codes
        print("-- couple interop: a code piece that asks for the code back")
        /// K sent its piece of a vault's code and waits for the code: S makes it from its own piece of that vault.
        func answer(_ step: String, mark: String, home: Home, whole: Totp, other: Totp, what: String) async throws {
            let id = try await take("\(step).id")
            let cameP = await eventually(20) { arrived.all.contains { $0.wireId == id && $0.back } }
            guard cameP, let p = arrived.all.last(where: { $0.wireId == id }) else { check(false, "couple interop [4]: K's piece of \(what)'s code arrives on S"); return }
            // As the app: the home is the one the piece's mark names, never the one in front.
            let target = homes.home(mark: p.mark)
            check(p.mark == mark && target === home && homes.front !== home && p.host == site && p.username == user,
                  "couple interop [4]: K's piece of \(what)'s code arrives for \(what), whose home is not in front on S")
            let made = try await dev(home).quick.codeWith(site: p.host, username: p.username, theirs: p.totp)
            check(made != nil && code(made, fixed) == code(whole, fixed) && code(made, fixed) != code(other, fixed),
                  "couple interop [4]: joined with S's own piece from \(what)'s home it is \(what)'s code secret, not the other vault's")
            let gave = made.map { CodePieces.shared.giveBack(id: id, totp: $0) } ?? false
            try put("\(step).given", gave ? "ok" : "no")
            let k = try await take("\(step).k")
            check(gave && k == "ok", "couple interop [4]: the code K gets back is \(what)'s (\(k))")
        }
        // S has beta in front: K asks about alpha.
        try put("c1.go", "1")
        try await answer("c1", mark: markA, home: homeA, whole: wholeA, other: wholeB, what: "alpha")
        toFront(homeA)
        try put("c2.go", "1")
        try await answer("c2", mark: markB, home: homeB, whole: wholeB, other: wholeA, what: "beta")
        /// S sends its piece of a vault's code and waits for the code.
        func ask(_ step: String, from d: Device, mark: String, whole: Totp, other: Totp, what: String) async throws {
            guard let piece = (try await d.quick.get(site: site))?.first(where: { $0.username == user })?.totp, piece.isPiece else {
                check(false, "couple interop [4]: S's \(what) home holds its piece of the code")
                return
            }
            let id = UUID().uuidString
            CodePieces.shared.send([CodeOut(id: id, host: site, username: user, totp: piece, at: Date(), back: true)], mark: mark)
            try put("\(step).id", id)
            let k = try await take("\(step).given")
            let cameB = await eventually(20) { backs.all.contains { $0.id == id } }
            let b = backs.all.last { $0.id == id }
            let at = (b?.until ?? Date()).addingTimeInterval(-1)
            check(k == "ok" && cameB && b?.declined == false && b?.code == code(whole, at) && b?.code != code(other, at),
                  "couple interop [4]: the code S gets back for its piece of \(what)'s code is \(what)'s, made on K from K's piece of \(what) (\(k))")
        }
        // K has beta in front: S asks about alpha, then (K with alpha in front) about beta.
        try await ask("c3", from: s0, mark: markA, whole: wholeA, other: wholeB, what: "alpha")
        _ = try await take("c4.go")
        try await ask("c4", from: s1, mark: markB, whole: wholeB, other: wholeA, what: "beta")

        // -------------------------- 2, 5, 6: alpha open again; share; the front
        print("-- couple interop: alpha opens again; its inbox joined it; share; the front")
        sd = try await unlockAlpha("u3")
        let joinedA = await eventually(20) {
            let e = await sd.session.contents.entries.filter(\.isLive).map(\.host)
            return e.contains("k-in-a.example") && e.contains("s-in-a.example")
        }
        let hostsA = Set(await sd.session.contents.entries.filter(\.isLive).map(\.host))
        let rowsB = await rows(s1)
        check(joinedA && hostsA.isDisjoint(with: sitesB) && hostsA == [site, "k-in-a.example", "s-in-a.example"]
              && rowsB == ["s-in-b.example", "k-in-b.example"],
              "couple interop [2]: unlocked, alpha holds both devices' saves made with alpha in front and none made with beta in front; beta's inbox is as it was (\(hostsA.sorted()))")
        try put("u3.s", "ok")
        _ = try await take("u3.k.locked")
        // 5: S shares from alpha; K scans with beta in front, then with alpha in front.
        let all = await sd.session.contents.entries
        try await sd.setShared(all.first { $0.host == site }!.id, true)
        func share(_ step: String) async throws -> (error: ShareError?, asked: String?, members: Int, k: String) {
            let server = try HostServer(bonjourName: nil, loopbackOnly: true)
            let p = try await server.start()
            defer { server.stop() }
            let qr = OneShot<String>()
            let asked = Box<String>()
            let d = sd
            let h = Task { try await ShareHost.run(server: server, identity: s0.identity, device: d, from: s0.name,
                                                   showQR: { qr.resolve($0) }, tailcat: nil, ask: { asked.value = $0; return true }) }
            try put("\(step).port", "\(p)")
            try put("\(step).qr", try await qr.wait())
            let r = await ShareTest.result(h)
            let k = try await take("\(step).k")
            return (ShareTest.shareError(r), asked.value, ShareOps.state(await sd.session.contents).members.count, k)
        }
        let sh1 = try await share("sh1")
        check(sh1.error == .ownVault && sh1.asked == nil && sh1.members == 0,
              "couple interop [5]: K, which holds alpha in its other home, scans S's share of alpha with beta in front: refused as alpha's own device, no question asked, no member kept (\(String(describing: sh1.error)))")
        check(sh1.k == "ok", "couple interop [5]: and on K nothing of alpha is beside beta (\(sh1.k))")
        let sh2 = try await share("sh2")
        check(sh2.error == .ownVault && sh2.asked == nil && sh2.members == 0 && sh2.k == "ok",
              "couple interop [5]: with alpha in front on K too (\(String(describing: sh2.error)), \(sh2.k))")
        // 6: with a vault open, the browser's switch is refused.
        let desk = await CoupleTest.Desk(homes: homes, key: s0.key)
        let actions = BrowserModelActions(model: desk)
        await MainActor.run { desk.open = sd; desk.vaultOpen = true }
        let refused = await BrowserRequests.handle(["type": "front", "mark": markB], actions)
        check(refused["ok"] as? Bool == false && refused["error"] as? String == "open" && homes.front === homeA,
              "couple interop [6]: with alpha open on S, bringing beta to the front is refused \"open\" and alpha stays in front (\(refused["error"] as? String ?? "ok"))")
        sd.lock()
        side.lockedNow()
        await MainActor.run { desk.open = nil; desk.vaultOpen = false }

        // ------------------------------------------- 6: the front, once locked
        print("-- couple interop: the front changes; the vault left behind still syncs")
        try put("f.go", "1")
        _ = try await take("f.k.front")
        try await save("s-f-a.example")
        try put("f.s.saved", "1")
        _ = try await take("f.k.saved")
        // S switches (the browser's request, allowed now): alpha is left behind on S.
        let allowed = await BrowserRequests.handle(["type": "front", "mark": markB], actions)
        side.start()
        check(allowed["ok"] as? Bool == true && homes.front === homeB, "couple interop [6]: locked, the same request brings beta to the front on S")
        let gotFB = await eventually(40) { await rows(s1).contains("k-f-b.example") }
        check(gotFB, "couple interop [6]: K's save in beta, made after K went back and forth between its vaults, reaches beta on S")
        try put("f.s.switched", "1")
        _ = try await take("f.k.saved2")
        let gotFA = await eventually(40) { await rows(s0).contains("k-f-a.example") }
        let fa = await rows(s0), fb = await rows(s1)
        check(gotFA && homes.front === homeB && fa.isDisjoint(with: sitesB) && fb.isDisjoint(with: sitesA),
              "couple interop [6]: alpha, left behind on S when beta came to the front, still takes K's save for alpha, by its mark; neither inbox holds the other vault's saves (alpha \(fa.sorted()), beta \(fb.sorted()))")
        try put("f.done", "1")

        // ------------------------------------------------------------ 7: delete
        print("-- couple interop: K deletes alpha")
        let kd = try await take("d.deleted")
        check(kd == "ok", "couple interop [7]: K deleted alpha and keeps beta where it was (\(kd))")
        // Nothing of alpha is answered by K: its mark is no vault's there.
        let me = Int(homeA.main.mainRoster()?.device ?? 0)
        let none = await probe(kAuto, as: s0, first: ["t": "sync_hello", "mark": markA, "device": me, "unlocked": false, "member": ""])
        check(none == "sync_none", "couple interop [7]: a sync for alpha is refused by K with sync_none (\(none))")
        guard let pieceA = (try await s0.quick.get(site: site))?.first(where: { $0.username == user })?.totp else { return }
        let strayId = UUID().uuidString
        var stray = CodePieces.pieceMessage(id: strayId, host: site, username: user, totp: pieceA, back: true)
        stray["mark"] = markA
        let closed = await probe(kAuto, as: s0, first: stray)
        check(closed == "closed", "couple interop [7]: a piece of alpha's code, sent first on a connection, is refused: K closes it and answers nothing (\(closed))")
        // The same connection and first message for beta, which K still holds, is taken and answered: the
        // refusal above is of alpha, not of the way it was asked.
        guard let pieceB = (try await s1.quick.get(site: site))?.first(where: { $0.username == user })?.totp else { return }
        let controlId = UUID().uuidString
        var control = CodePieces.pieceMessage(id: controlId, host: site, username: user, totp: pieceB, back: true)
        control["mark"] = markB
        try put("d.control", controlId)
        let (answered, answer) = await probed(kAuto, as: s1, first: control, until: "code_piece_code")
        let cb = answer.flatMap { CodePieces.codeBack($0) }
        let cbAt = (cb?.until ?? Date()).addingTimeInterval(-1)
        let ck = try await take("d.control.k")
        check(answered == "code_piece_code" && cb?.id == controlId && cb?.code == code(wholeB, cbAt) && cb?.code != code(wholeA, cbAt) && ck == "ok",
              "couple interop [7]: the same for beta, which K still holds, is taken by beta's home and answered with beta's code (\(answered), \(ck))")
        try put("d.probed", strayId)
        _ = try await take("d.k.saved")
        try await save("s-d-b.example")
        let gotDB = await eventually(40) { await rows(s1).contains("k-d-b.example") }
        check(gotDB, "couple interop [7]: beta still syncs: K's save after the delete reaches beta on S")
        try put("d.s", "1")
        let dk = try await take("d.k")
        check(dk == "ok", "couple interop [7]: and S's reaches beta on K, which answers a Get with beta's password (\(dk))")
        let pd0 = await passwords(s0), pd1 = await passwords(s1)
        let da = await rows(s0)
        check(homes.count == 2 && homes.home(0)?.mark == markA && homes.home(1)?.mark == markB && pd0 == ["pw-A"] && pd1 == ["pw-B"]
              && da.isDisjoint(with: sitesB) && da == fa,
              "couple interop [7]: S still holds both vaults, each in its home, with its own login; alpha's inbox is as it was")
        try put("done", "1")
        check(side.leftOpen(0) == 0 && side.leftOpen(1) == 0,
              "couple interop: no session is open on a guest that was closed and replaced (alpha \(side.leftOpen(0)), beta \(side.leftOpen(1)))")
        print("      (samples in which S and K had a locked session both ways at once: alpha \(side.bothWays(0)), beta \(side.bothWays(1)); sessions open now on guests that were closed and replaced: alpha \(side.leftOpen(0)), beta \(side.leftOpen(1)))")
        side.stop()
    }
}
