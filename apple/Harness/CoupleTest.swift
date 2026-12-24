// A couple (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"): two devices,
// each in BOTH of two vaults ("alpha" in their first homes, "beta" in their
// second), with the same site, username and one-time code set up in both,
// under different passwords and secrets. Nothing of one vault may reach the
// other: not a login, a code, a piece, a co-signer's share or a save.
// Outside the app (the browser bridge, AutoFill, the SSH agent) only the
// active vault, the one in front, is looked in or saved to.
import CryptoKit
import Foundation
import Network

enum CoupleTest {
    static let site = "couple.example", user = "sam"
    static let secretA = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", secretB = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"

    final class Sent: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [JSON] = []
        func add(_ m: JSON) { lock.withLock { all.append(m) } }
        func of(_ t: String) -> [JSON] { lock.withLock { all.filter { $0["t"] as? String == t } } }
        var everything: [JSON] { lock.withLock { all } }
    }

    /// A user check that runs `before` first: what happens while the user is asked.
    final class HookAuth: Authenticator, @unchecked Sendable {
        private let lock = NSLock()
        private var hook: (@Sendable () async -> Void)?
        func before(_ f: (@Sendable () async -> Void)?) { lock.withLock { hook = f } }
        func authenticate(reason: String) async throws -> AuthGrant {
            await lock.withLock { hook }?()
            return AuthGrant(context: nil)
        }
    }

    /// The app's model as far as the browser's requests need it
    /// (`BrowserModel`), over a device's real homes and quick tiers: the
    /// requests are answered by the app's own handlers (`BrowserDesk.swift`),
    /// through the bridge's own request handling. Nothing of them is copied
    /// here; only what the screen does (the Add flow, coming forward) is not.
    @MainActor final class Desk: BrowserModel {
        let homes: Homes
        let key: QuickKey
        nonisolated let auth = HookAuth()
        nonisolated let secrets = MemorySecrets()
        private(set) var home: Home
        private var tiers: [ObjectIdentifier: QuickTier] = [:]
        var vaultOpen = false
        var frontHolds = 0
        /// The most `frontHolds` was: a request held the front during its check.
        var mostHeld = 0

        init(homes: Homes, key: QuickKey) { self.homes = homes; self.key = key; home = homes.front }

        func quick(of h: Home) -> QuickTier? {
            if let t = tiers[ObjectIdentifier(h)] { return t }
            let t = QuickTier(url: h.store.quickURL, sharedURL: h.store.member.quickURL, key: key, auth: auth,
                              throttle: GetThrottle(secrets: secrets), activity: h.main)
            tiers[ObjectIdentifier(h)] = t
            return t
        }

        var browserAuth: any Authenticator { auth }
        /// The vault open here, if any.
        var open: UnlockedDevice?
        /// How many times the open vault was read with nothing holding the front.
        var unheldReads = 0
        var device: UnlockedDevice? {
            if frontHolds == 0 { unheldReads += 1 }
            return open
        }
        var browserEntries: [Entry] { [] }
        var hasAnyVault: Bool { home.store.hasVault }
        var browserIdle: Bool { true }
        var frontBusy: Bool { mostHeld = max(mostHeld, frontHolds); return frontHolds > 0 }
        var browserAgent: AgentRotations? { nil }

        @discardableResult func bringToFront(_ h: Home) -> Bool {
            guard !frontBusy else { return false }
            force(h)
            return true
        }

        /// The front changed under the model (nothing in the app does this while a request is held).
        func force(_ h: Home) {
            homes.bringToFront(h)
            home = h
        }

        /// The model's Add on a locked device: a locked Add in the home in front (`AppModel.add`).
        func browserAdd(site: String, username: String, password: String, loginPage: String) async -> Bool {
            guard let quick = quick(of: home) else { return false }
            let entry = EntryList.new(site: site, username: username, password: password, loginPage: loginPage)
            return (try? await quick.lockedAdd(entry, main: home.store.main, toShared: false)) != nil
        }
        func browserSaved() {}
        func browserShow(entry id: String) {}
    }

    static func files(_ dir: URL) -> [String: Data] { HomesTest.files(dir) }

    static func run() async throws {
        print("-- couple: two devices, each in both vaults")
        let xDir = tmp.appendingPathComponent("couple-x"), yDir = tmp.appendingPathComponent("couple-y")
        let xHomes = Homes(dir: xDir, secrets: MemorySecrets()), yHomes = Homes(dir: yDir, secrets: MemorySecrets())
        let x0 = Device("Couple X", home: xHomes.front), y0 = Device("Couple Y", home: yHomes.front)
        try await setUp("alpha", host: x0, guests: [y0], devices: 2)
        let xNew = try xHomes.addNew(), yNew = try yHomes.addNew()
        let x1 = Device("Couple X", home: xNew, like: x0), y1 = Device("Couple Y", home: yNew, like: y0)
        try await setUp("beta", host: y1, guests: [x1], devices: 2)
        xHomes.keep(xNew); yHomes.keep(yNew)
        guard let alpha = xHomes.home(0)?.mark, let beta = xHomes.home(1)?.mark else { check(false, "couple: both homes have a vault"); return }
        check(alpha != beta && yHomes.home(0)?.mark == alpha && yHomes.home(1)?.mark == beta && xHomes.front.number == 1,
              "couple: both devices hold both vaults, each in its own home; beta is in front")

        // The same site, username and code in both, with different passwords and secrets.
        var la = EntryList.new(site: site, username: user, password: "pw-alpha")
        la.totp = try totpFromSecret(secret: secretA, issuer: "Couple", account: user)
        var lb = EntryList.new(site: site, username: user, password: "pw-beta")
        lb.totp = try totpFromSecret(secret: secretB, issuer: "Couple", account: user)
        let wholeA = la.totp!, wholeB = lb.totp!
        let ua = try await unlock(host: x0, guest: y0, vault: "alpha")
        try await ua.host.save(la)
        check(await settled(ua), "couple: alpha's login, saved on X, syncs to Y")
        let alphaEntries = await ua.host.session.contents.entries, alphaUnlocked = ua.host.session.unlocked
        let alphaDecoy = await ua.host.session.contents.decoy.flatMap { try? Vault.fromBytes(bytes: $0.vault) }
        let gotA = await eventually {
            let a = (try? await x0.quick.get(site: site))?.count, b = (try? await y0.quick.get(site: site))?.count
            return a == 1 && b == 1
        }
        ua.lock()
        let ub = try await unlock(host: y1, guest: x1, vault: "beta")
        try await ub.host.save(lb)
        check(await settled(ub), "couple: beta's login, saved on Y, syncs to X")
        let betaEntries = await ub.guest.session.contents.entries, betaUnlocked = ub.guest.session.unlocked
        let betaDecoy = await ub.guest.session.contents.decoy.flatMap { try? Vault.fromBytes(bytes: $0.vault) }
        let gotB = await eventually {
            let a = (try? await x1.quick.get(site: site))?.count, b = (try? await y1.quick.get(site: site))?.count
            return a == 1 && b == 1
        }
        ub.lock()
        check(gotA && gotB, "couple: each home's quick store has its vault's login")
        func passwords(_ d: Device) async -> [String] { ((try? await d.quick.get(site: site)) ?? nil)?.map(\.password) ?? [] }
        let px0 = await passwords(x0), px1 = await passwords(x1), py0 = await passwords(y0), py1 = await passwords(y1)
        check(px0 == ["pw-alpha"] && py0 == ["pw-alpha"] && px1 == ["pw-beta"] && py1 == ["pw-beta"],
              "couple: Get in each home gives that vault's password, on both devices, and never the other's")
        let pieceA = (try await x0.quick.get(site: site))?.first?.totp, pieceB = (try await x1.quick.get(site: site))?.first?.totp
        guard let pieceA, let pieceB, pieceA.isPiece, pieceB.isPiece else { check(false, "couple: each home holds this device's piece of its vault's code"); return }
        check(pieceA.secret != pieceB.secret, "couple: the two pieces differ")

        // Locked saves in each home of X reach Y's inbox of the same vault, by one door.
        try await x0.quick.lockedAdd(EntryList.new(site: "alpha-only.example", username: "a", password: "a-save"), main: x0.store.main)
        try await x1.quick.lockedAdd(EntryList.new(site: "beta-only.example", username: "b", password: "b-save"), main: x1.store.main)
        let alphaSave = Set(x0.store.main.inboxEntries().filter { !$0.meta.carried }.map(\.hash))
        let betaSave = Set(x1.store.main.inboxEntries().filter { !$0.meta.carried }.map(\.hash))
        let door = try SyncDoor(identity: y0.identity, advertise: false, loopbackOnly: true, tailcat: nil)
        func room(_ d: Device) throws -> LockedSyncHost {
            try LockedSyncHost(identity: d.identity, main: d.store.main, blobs: d.store.blobs, noteKey: try d.key.publicKey(),
                               name: d.name, advertise: false, loopbackOnly: true, pollInterval: 0.3, tailcat: nil, room: true)
        }
        let r0 = try room(y0), r1 = try room(y1)
        door.set(r0, home: 0); door.set(r1, home: 1)
        doorChoice(alpha: alpha, beta: beta, peer: try ownIdentity(identity: x0.identity), rooms: [r0, r1])
        let at = ep(try await door.start())
        func guest(_ d: Device) -> AutoSyncGuest {
            let key = try! d.key.publicKey()
            return AutoSyncGuest(context: {
                AutoSyncContext(identity: d.identity, name: d.name, main: d.store.main, ownKey: key, unlocked: nil,
                                blobs: d.store.blobs, lockedSession: { _ in false }, pollInterval: 0.3)
            }, events: { _ in })
        }
        let g0 = guest(x0), g1 = guest(x1)
        await g1.connect(at)
        await g0.connect(at)
        let synced = await eventually {
            Set(y0.store.main.inboxEntries().map(\.hash)).isSuperset(of: alphaSave) && Set(y1.store.main.inboxEntries().map(\.hash)).isSuperset(of: betaSave)
        }
        check(synced && !alphaSave.isEmpty && !betaSave.isEmpty
              && y0.store.main.inboxEntries().allSatisfy { !betaSave.contains($0.hash) }
              && y1.store.main.inboxEntries().allSatisfy { !alphaSave.contains($0.hash) },
              "couple: a locked save of each vault reaches the other device's inbox of that vault, and not the other inbox")
        g0.closeAll(); g1.closeAll()

        try await pieces(x0: x0, x1: x1, at: at, alpha: alpha, beta: beta, pieceA: pieceA, pieceB: pieceB, wholeA: wholeA, wholeB: wholeB)
        door.stop()
        memberAsks(alpha: alpha, beta: beta, wholeA: wholeA, wholeB: wholeB)
        memberSide(alpha: alpha, beta: beta, wholeA: wholeA, wholeB: wholeB)
        connections(alpha: alpha, beta: beta, peer: y0.pin)
        try await cosigner(x0: x0, x1: x1, y0: y0, y1: y1, la: la, lb: lb,
                           alphaEntries: alphaEntries, betaEntries: betaEntries, alphaUnlocked: alphaUnlocked, betaUnlocked: betaUnlocked,
                           alphaDecoy: alphaDecoy, betaDecoy: betaDecoy)
        try await share(x0: x0, x1: x1, y1: y1)
        try await restore()
        try await outside(xHomes: xHomes, xDir: xDir, x0: x0, x1: x1, alpha: alpha, beta: beta)
        try await openGet(xHomes: xHomes, x1: x1, y1: y1, beta: beta)
        try await deleted(xHomes: xHomes, xDir: xDir, x0: x0, x1: x1, alpha: alpha, beta: beta)
    }

    // MARK: the browser's Get with the vault open (round 3, P-E)

    static func openGet(xHomes: Homes, x1: Device, y1: Device, beta: String) async throws {
        print("-- couple: the browser's Get with the vault open")
        let browser = await Desk(homes: xHomes, key: x1.key)
        let actions = BrowserModelActions(model: browser)
        @Sendable func ask(_ req: JSON) async -> JSON { await BrowserRequests.handle(req, actions) }
        func rows(_ r: JSON) -> [JSON] { r["credentials"] as? [JSON] ?? [] }
        await browser.force(xHomes.home(1)!)
        let ub = try await unlock(host: y1, guest: x1, vault: "beta")
        await MainActor.run { browser.open = ub.guest; browser.vaultOpen = true }
        let whole = rows(await ask(["type": "query", "host": site]))
        // The vault locks while the Get waits on its user check.
        browser.auth.before { await MainActor.run { browser.open = nil; browser.vaultOpen = false } }
        let after = rows(await ask(["type": "query", "host": site]))
        browser.auth.before(nil)
        check(whole.count == 1 && whole.first?["totp"] != nil && after.count == 1 && after.first?["totp"] == nil
              && after.first?["codeElsewhere"] as? Bool == true && after.first?["mark"] as? String == beta,
              "couple [P-E]: a Get whose vault locked during the user check gives no whole code, only what a locked Get gives (open: \(whole.first?["totp"] != nil), after the lock: \(after.first?["totp"] != nil))")
        // `used`: what it reads of the open vault after its wait is read with the front held.
        await MainActor.run { browser.open = ub.guest; browser.vaultOpen = true; browser.unheldReads = 0 }
        let used = await ask(["type": "used", "host": site, "username": user, "on": "couple-alt.example", "mark": beta])
        let unheld = await browser.unheldReads
        check(used["ok"] as? Bool == true && unheld == 0,
              "couple [P-E]: used holds the home in front while it works (\(unheld) reads of the open vault with nothing held)")
        await MainActor.run { browser.open = nil; browser.vaultOpen = false }
        ub.lock()
        // (What the open vault was still saving lands before the next part reads its files.)
        var last = files(Homes.folder(xHomes.dir, 1))
        _ = await eventually(10) {
            try? await Task.sleep(nanoseconds: 400_000_000)
            let now = files(Homes.folder(xHomes.dir, 1))
            defer { last = now }
            return now == last
        }
    }

    // MARK: code pieces (finding 3, and the pieces' minors)

    static func pieces(x0: Device, x1: Device, at: NWEndpoint, alpha: String, beta: String, pieceA: Totp, pieceB: Totp,
                       wholeA: Totp, wholeB: Totp) async throws {
        print("-- couple: code pieces")
        let arrived = Box<[CodePieces.Piece]>()
        arrived.value = []
        CodePieces.shared.onArrived { p in arrived.value = (arrived.value ?? []) + [p] }
        defer { CodePieces.shared.onArrived { _ in } }
        func out(_ t: Totp, back: Bool = false) -> CodeOut { CodeOut(id: UUID().uuidString, host: site, username: user, totp: t, at: Date(), back: back) }
        func dial(_ m: JSON, _ d: Device) async -> Bool {
            await ScanDial.send(m, over: FramedConnection(endpoint: at), identity: d.identity, pinned: ScanDial.peers(d.store.main, identity: d.identity))
        }
        // As the AutoFill sheet sends it (`ExtensionPiece`): a connection of its own, to the other device's one door.
        let outB = out(pieceB), outA = out(pieceA)
        let mB = ExtensionPiece.message(outB, main: x1.store.main), mA = ExtensionPiece.message(outA, main: x0.store.main)
        check(mB["mark"] as? String == beta && mA["mark"] as? String == alpha,
              "couple [3]: the piece the AutoFill sheet sends carries the mark of the vault its login is in")
        let sentB = await dial(mB, x1), sentA = await dial(mA, x0)
        let both = await eventually(5) {
            let got = arrived.value ?? []
            return got.contains { $0.wireId == outB.id } && got.contains { $0.wireId == outA.id }
        }
        let atB = (arrived.value ?? []).first { $0.wireId == outB.id }, atA = (arrived.value ?? []).first { $0.wireId == outA.id }
        check(sentB && sentA && both, "couple: both pieces are taken")
        check(atB?.mark == beta && atB?.totp == pieceB, "couple [3]: beta's piece from the AutoFill sheet arrives for beta, with beta's piece (\(atB?.mark == alpha ? "given to alpha" : "ok"))")
        check(atA?.mark == alpha && atA?.totp == pieceA, "couple: alpha's piece arrives for alpha")
        check(!(arrived.value ?? []).contains { ($0.mark == alpha && $0.totp == pieceB) || ($0.mark == beta && $0.totp == pieceA) },
              "couple [3]: no piece of one vault is shown for the other")

        // With the ask to send the code back: the device that got it answers with the code of the vault the piece is of.
        func asks(_ o: CodeOut, _ d: Device) -> Task<CodePieces.CodeBack?, Never> {
            let m = ExtensionPiece.message(o, main: d.store.main, back: true)
            return Task {
                await ScanDial.ask(m, over: FramedConnection(endpoint: at), identity: d.identity,
                                   pinned: ScanDial.peers(d.store.main, identity: d.identity), wait: 10)
            }
        }
        func answer(_ id: String) async -> Bool {
            guard await eventually(5, { (arrived.value ?? []).contains { $0.wireId == id && $0.back } }) else { return false }
            try? await Task.sleep(nanoseconds: 300_000_000)
            let p = (arrived.value ?? []).last { $0.wireId == id }
            // As the app: the login is looked for in the vault the piece names.
            return CodePieces.shared.giveBack(id: id, totp: p?.mark == beta ? wholeB : wholeA)
        }
        let backB = out(pieceB, back: true), backA = out(pieceA, back: true)
        let wantsB = asks(backB, x1)
        let gaveB = await answer(backB.id)
        let codeB = await wantsB.value
        let wantsA = asks(backA, x0)
        let gaveA = await answer(backA.id)
        let codeA = await wantsA.value
        let nowA = OneTimeCode.now(wholeA), nowB = OneTimeCode.now(wholeB)
        check(gaveB && codeB?.code != nil && [nowB, OneTimeCode.now(wholeB, at: Date().addingTimeInterval(-30))].contains(codeB?.code) && codeB?.code != nowA,
              "couple [3]: the code that comes back for beta's piece is beta's code, not alpha's")
        check(gaveA && codeA?.code != nil && [nowA, OneTimeCode.now(wholeA, at: Date().addingTimeInterval(-30))].contains(codeA?.code) && codeA?.code != nowB,
              "couple: the code that comes back for alpha's piece is alpha's")
        CodePieces.shared.forgetBack([backA.id, backB.id])

        // A piece that came first by a connection that named no vault (an older build) was given to the
        // first home that knows the sender; the same piece then comes by its vault's own session.
        let p = CodePieces()
        let got = Box<[CodePieces.Piece]>()
        got.value = []
        p.onArrived { x in got.value = (got.value ?? []) + [x] }
        let late = UUID().uuidString
        let bare = CodePieces.pieceMessage(id: late, host: site, username: user, totp: pieceB)
        p.takeScanOnly(bare, mark: alpha, peer: x0.pin)
        var marked = bare
        marked["mark"] = beta
        p.handle(marked, mark: beta, peer: x0.pin) { _ in }
        p.handle(marked, mark: beta, peer: x0.pin) { _ in }
        let lateMarks = (got.value ?? []).filter { $0.wireId == late }.map { $0.mark ?? "none" }
        check(lateMarks == [alpha, beta],
              "couple [3]: a piece first given to a home by guess is shown again for its own vault when it says which (\(lateMarks.count) shown)")
        // On a session the session's vault wins.
        let cross = UUID().uuidString
        var wrong = CodePieces.pieceMessage(id: cross, host: site, username: user, totp: pieceA)
        wrong["mark"] = alpha
        p.handle(wrong, mark: beta, peer: x0.pin) { _ in }
        check(!(got.value ?? []).contains { $0.wireId == cross },
              "couple [minor]: a piece that names another vault than its session's is dropped")
        // Shown: only that vault's piece is acknowledged, though the other vault has the same site and username.
        let q = CodePieces()
        let acks = Sent()
        _ = q.register(send: { acks.add($0) }, isOpen: { true }, mark: alpha)
        _ = q.register(send: { acks.add($0) }, isOpen: { true }, mark: beta)
        let idA = UUID().uuidString, idB = UUID().uuidString
        q.handle(CodePieces.pieceMessage(id: idA, host: site, username: user, totp: pieceA), mark: alpha, peer: x0.pin) { _ in }
        q.handle(CodePieces.pieceMessage(id: idB, host: site, username: user, totp: pieceB), mark: beta, peer: x0.pin) { _ in }
        q.shown(host: site, username: user, mark: alpha)
        let acked = Set(acks.of("code_piece_ack").compactMap { $0["id"] as? String })
        check(acked == [idA], "couple [minor]: showing alpha's code acknowledges alpha's piece only (\(acked.count) acknowledged)")
        check(acks.everything.allSatisfy { m in
            guard let id = m["id"] as? String, let mark = m["mark"] as? String else { return true }
            return (id != idA || mark == alpha) && (id != idB || mark == beta)
        }, "couple: no message about one vault's piece names the other vault")
    }

    // MARK: a member's ask for a code, for each vault

    static func memberAsks(alpha: String, beta: String, wholeA: Totp, wholeB: Totp) {
        print("-- couple: a member's ask for a code")
        let pieces = CodePieces()
        let toAlpha = Sent(), toBeta = Sent()
        _ = pieces.register(send: { toAlpha.add($0) }, isOpen: { true }, mark: alpha)
        _ = pieces.register(send: { toBeta.add($0) }, isOpen: { true }, mark: beta)
        let codes = CodeAsks(pieces: pieces)
        let memberA = Sent(), memberB = Sent()
        let sa = codes.registerOwner(member: "m-alpha", mark: alpha, send: { memberA.add($0) }, isOpen: { true })
        let sb = codes.registerOwner(member: "m-beta", mark: beta, send: { memberB.add($0) }, isOpen: { true })
        codes.take([["id": "ask-a", "host": site, "username": user]], member: "m-alpha", name: "Ann", session: sa, allowed: { _, _ in true })
        codes.take([["id": "ask-b", "host": site, "username": user]], member: "m-beta", name: "Ben", session: sb, allowed: { _, _ in true })
        let marks = Dictionary(uniqueKeysWithValues: codes.asks().map { ($0.id, $0.mark ?? "none") })
        check(marks == ["ask-a": alpha, "ask-b": beta], "couple: each member's ask is of the vault of the session it came over")
        check(toAlpha.of("code_ask_fwd").compactMap { $0["id"] as? String } == ["ask-a"]
              && toBeta.of("code_ask_fwd").compactMap { $0["id"] as? String } == ["ask-b"],
              "couple: each is passed on to its own vault's devices only")
        // As the app: the code is made from the login of the vault the ask names.
        for a in codes.asks() { codes.give(a.id, totp: a.mark == beta ? wholeB : wholeA) }
        let gaveA = memberA.of("code_give").first?["code"] as? String, gaveB = memberB.of("code_give").first?["code"] as? String
        let nowA = OneTimeCode.now(wholeA), nowB = OneTimeCode.now(wholeB)
        check(gaveA != nil && gaveA == nowA && gaveB != nil && gaveB == nowB && gaveA != gaveB
              && memberA.of("code_give").count == 1 && memberB.of("code_give").count == 1,
              "couple: alpha's member gets alpha's code and beta's member beta's, for the same site and username")
        check(toAlpha.of("code_ask_done").compactMap { $0["id"] as? String } == ["ask-a"]
              && toBeta.of("code_ask_done").compactMap { $0["id"] as? String } == ["ask-b"],
              "couple: and the end of each ask stays on its vault's sessions")
    }

    // MARK: the Inbox's "not connected" rows (minor)

    static func connections(alpha: String, beta: String, peer: Data) {
        final class Session {}
        let c = Connections.shared
        let s = Session()
        let key = AutoSyncDialer.homeKeys + 2
        c.learn(peer, name: "Couple Y")
        c.set(s, name: "Couple Y", way: "local", mark: alpha)
        c.attempt(key, identity: peer, .noAnswer, mark: beta)
        check(c.waiting.contains { $0.key == key },
              "couple [minor]: a session of alpha with a device does not hide that beta's try to reach it failed")
        c.attempt(2, identity: peer, .noAnswer, mark: alpha)
        check(!c.waiting.contains { $0.key == 2 }, "couple: and it does hide alpha's own")
        c.remove(s)
    }

    // MARK: one watch, the co-signer of both vaults (finding 4)

    static func cosigner(x0: Device, x1: Device, y0: Device, y1: Device, la: Entry, lb: Entry,
                         alphaEntries: [Entry], betaEntries: [Entry], alphaUnlocked: UnlockedVault, betaUnlocked: UnlockedVault,
                         alphaDecoy: Vault?, betaDecoy: Vault?) async throws {
        print("-- couple: one watch in both vaults")
        let watch = Device("Couple Watch")
        let toWatch = WatchTest.MemoryLink(), toPhone = WatchTest.MemoryLink()
        let phoneLink = WatchLink(toWatch), watchLink = WatchLink(toPhone)
        toWatch.to = watchLink; toPhone.to = phoneLink
        let room = WatchTest.Room(), phoneRadio = WatchTest.Radio(room), watchRadio = WatchTest.Radio(room), seen = WatchTest.Seen()
        let joins = Box<Int>()
        joins.value = 0
        let watchStore = CosignerStore(secrets: MemorySecrets())
        let wrist = CosignWatch(link: watchLink, identity: { watch.identity }, store: watchStore, radio: watchRadio,
                                hooks: CosignWatch.Hooks(ask: { host in seen.asked(host); return "Our watch" },
                                                         joined: { e in if e == nil { joins.value = (joins.value ?? 0) + 1 } },
                                                         changed: {}, event: { seen.add($0) },
                                                         foreground: { seen.front }))
        let link = try CosignPhone(link: phoneLink, identity: x0.identity, main: x0.store.main, radio: phoneRadio, name: x0.name)
        link.setActive(true)
        watchLink.here()

        func enroll(_ vault: String, _ x: Device, _ y: Device, entries: [Entry], unlocked: UnlockedVault, decoy: Vault?) async throws -> StoredVault {
            link.use(x.store.main)
            let server = try HostServer(bonjourName: nil, loopbackOnly: true)
            let p = try await server.start()
            link.host(server)
            let qr = OneShot<String>()
            let stored = try x.find(vault).vault!
            let before = joins.value ?? 0
            let host = Task {
                try await CosignHost.run(server: server, identity: x.identity, stored: stored, name: x.name,
                                         decoy: decoy, entries: entries, unlocked: unlocked, kept: [],
                                         showOtherQR: { qr.resolve($0) }, showQR: { link.sendOffer($0) })
            }
            let other = Task { () -> CosignerEntry in
                let s = try splitQr(text: try await qr.wait())
                let a = try await UnlockGuest.answer(qr: s.qr, identity: y.identity, stored: try y.find(vault).vault!, name: y.name,
                                                     locator: FixedHosts(hosts: [("phone", ep(p))]), approve: { _ in true }, rename: nil,
                                                     cosign: { _ in true })
                guard case .cosignerAdded(let e) = a else { throw ProtocolError.unexpected("not a co-signer") }
                return e
            }
            let added = try await withTimeout(30) { try await host.value }.entry
            _ = try await withTimeout(10) { try await other.value }
            _ = await eventually { (joins.value ?? 0) > before }
            link.host(nil)
            server.stop()
            x.store.main.keepCosigners([added])
            return stored
        }
        let alphaStored = try await enroll("alpha", x0, y0, entries: alphaEntries, unlocked: alphaUnlocked, decoy: alphaDecoy)
        let betaStored = try await enroll("beta", x1, y1, entries: betaEntries, unlocked: betaUnlocked, decoy: betaDecoy)
        let stateA = watchStore.find(vaultKey: alphaStored.vaultPublicKey), stateB = watchStore.find(vaultKey: betaStored.vaultPublicKey)
        check(stateA != nil && stateB != nil && watchStore.all().count == 2, "couple: the watch is the co-signer of both vaults")
        func session(_ d: Device) async -> Bool {
            link.use(d.store.main)
            watchLink.here()
            return await eventually { link.connected != nil && wrist.connected }
        }
        func opens(_ got: UnlockedVault?, _ entries: [Entry], _ stored: StoredVault) -> Bool {
            got.map { (try? $0.codePieces(entries: entries, me: stored.deviceId))?.isEmpty == false } == true
        }
        // Each vault unlocks with the watch, whichever it took the session for.
        let onA = await session(x0)
        let openA = await link.unlock(alphaStored)
        link.sendPieces(alphaUnlocked, entries: alphaEntries, me: alphaStored.deviceId, of: x0.store.main)
        let keptA = await eventually(5) { watchStore.find(vaultKey: alphaStored.vaultPublicKey)?.pieces[la.id] != nil }
        let onB = await session(x1)
        let openB = await link.unlock(betaStored)
        link.sendPieces(betaUnlocked, entries: betaEntries, me: betaStored.deviceId, of: x1.store.main)
        let keptB = await eventually(5) { watchStore.find(vaultKey: betaStored.vaultPublicKey)?.pieces[lb.id] != nil }
        check(onA && onB && opens(openA?.unlocked, alphaEntries, alphaStored) && opens(openB?.unlocked, betaEntries, betaStored),
              "couple [4]: the phone unlocks alpha and then beta with the one watch (alpha \(openA != nil), beta \(openB != nil))")
        let piecesA = Set(watchStore.find(vaultKey: alphaStored.vaultPublicKey)?.pieces.keys.map { $0 } ?? [])
        let piecesB = Set(watchStore.find(vaultKey: betaStored.vaultPublicKey)?.pieces.keys.map { $0 } ?? [])
        check(keptA && keptB && piecesA == [la.id] && piecesB == [lb.id],
              "couple [4]: the watch keeps each vault's pieces for that vault; beta's never replace alpha's (alpha \(piecesA.count), beta \(piecesB.count))")
        // The code of each vault, from a locked Get's piece.
        let mineA = try alphaUnlocked.codePieces(entries: alphaEntries, me: alphaStored.deviceId).first { $0.id == la.id }!.totp!
        let mineB = try betaUnlocked.codePieces(entries: betaEntries, me: betaStored.deviceId).first { $0.id == lb.id }!.totp!
        let codeB = await link.code(mineB)
        check(codeB?.totp.secret == lb.totp?.secret, "couple [4]: beta's code with the watch's piece is beta's whole code")
        _ = await session(x0)
        let codeA = await link.code(mineA)
        check(codeA?.totp.secret == la.totp?.secret, "couple [4]: alpha's code with the watch's piece is alpha's whole code")
        check(codeA?.totp.secret != lb.totp?.secret && codeB?.totp.secret != la.totp?.secret, "couple: neither vault gets the other's code")
        // Pieces sent late, for a vault that is no longer in front (the phone, beyond the list): nothing of
        // beta is noted in alpha's roster file or sent over alpha's session.
        let codesBefore = x0.store.main.rosterValue("cosign_codes") as? [String: String]
        link.sendPieces(betaUnlocked, entries: betaEntries, me: betaStored.deviceId, of: x1.store.main)
        try await Task.sleep(nanoseconds: 500_000_000)
        check(x0.store.main.rosterValue("cosign_codes") as? [String: String] == codesBefore
              && Set(watchStore.find(vaultKey: alphaStored.vaultPublicKey)?.pieces.keys.map { $0 } ?? []) == [la.id],
              "couple [beyond the list]: pieces of beta sent after alpha came to the front change nothing of alpha's")
        // The watch stops helping beta while its session is alpha's: `cosign_left` names beta,
        // and only beta's co-signer goes from the phone.
        let betaCosigner = CosignerBook.live(x1.store.main.keptCosigners()).first
        wrist.stop(vaultKey: betaStored.vaultPublicKey)
        let leftB = await eventually(5) { CosignerBook.live(x1.store.main.keptCosigners()).isEmpty }
        check(leftB && CosignerBook.live(x0.store.main.keptCosigners()).count == 1
              && watchStore.find(vaultKey: alphaStored.vaultPublicKey) != nil,
              "couple [4]: the watch leaving beta over alpha's session removes beta's co-signer on the phone and leaves alpha's")
        // The same while alpha's session is still opening: the phone has it, the watch has not read its last message.
        if let helping = stateB, let its = betaCosigner {
            try watchStore.save(helping)
            x1.store.main.keepCosigners([its])
            link.setActive(false); wrist.close()
            let none = await eventually { link.connected == nil && !wrist.connected }
            link.use(x0.store.main)
            toWatch.hold = true
            link.setActive(true)
            let opening = await eventually { link.connected != nil } && !wrist.connected
            wrist.stop(vaultKey: betaStored.vaultPublicKey)
            toWatch.hold = false
            let heard = await eventually(5) { CosignerBook.live(x1.store.main.keptCosigners()).isEmpty }
            check(none && opening && heard && CosignerBook.live(x0.store.main.keptCosigners()).count == 1
                  && watchStore.find(vaultKey: alphaStored.vaultPublicKey) != nil,
                  "couple [4]: left while alpha's session was opening, only beta's co-signer goes (none \(none), opening \(opening), heard \(heard))")
            // Once that session has ended: while it is open the phone offers no other (WatchTest, the same).
            check(await eventually { link.connected == nil }, "couple [4]: and that session ends")
            let back = await session(x0)
            check(back, "couple [4]: and the watch and the phone meet again for alpha")
        } else { check(false, "couple [4]: beta's co-signer was kept") }
        // [P-C] A watch that has no mark for its vault yet (it became a co-signer before marks) is asked
        // to unlock with the decoy's mark first: no mark is kept from that, and the vault's own ask for a code is answered.
        if var s = watchStore.find(vaultKey: alphaStored.vaultPublicKey), let challenge = s.challenges.first, let real = x0.store.main.mainMark {
            let alone = CosignerStore(secrets: MemorySecrets())
            s.marks = []
            try alone.save(s)
            let decoyMark = String(repeating: "d", count: 16)
            var unlocked = false, coded = false
            if case .one = CosignerServe.which(["t": "cosign_unlock", "id": "u", "challenge": Wire.b64(challenge), "mark": decoyMark],
                                               among: [(s, 1)], store: alone) { unlocked = true }
            let afterUnlock = alone.find(vaultKey: s.vaultKey)?.marks ?? ["none"]
            if let now = alone.find(vaultKey: s.vaultKey),
               case .one = CosignerServe.which(["t": "cosign_code", "id": "c", "entry": la.id, "mark": real], among: [(now, 1)], store: alone) { coded = true }
            check(unlocked && afterUnlock.isEmpty && coded && alone.find(vaultKey: s.vaultKey)?.marks == [real],
                  "couple [P-C]: an unlock that names the decoy's mark binds no mark on the watch; the vault's ask for a code is answered, and its mark is the one kept (unlock \(unlocked), marks after it \(afterUnlock.count), code \(coded))")
            // A watch that an older build left with the decoy's mark as its newest: the mark the owner says
            // with the vault's key becomes the newest again, which is the one `cosign_left` names in `mark`.
            var legacy = s
            legacy.marks = [real, decoyMark]
            try alone.save(legacy)
            _ = CosignerServe.which(["t": "cosign_pieces", "vault_key": legacy.vaultKey.base64EncodedString(), "mark": real],
                                    among: [(legacy, 1)], store: alone)
            let kept = alone.find(vaultKey: s.vaultKey)?.marks ?? []
            check(kept.last == real && Set(kept) == [real, decoyMark],
                  "couple [P-C]: the mark said with the vault's key is the newest the watch keeps: `cosign_left` names the real vault in `mark`, and `marks` keeps all")
        } else { check(false, "couple [P-C]: the watch keeps alpha's share") }
        link.setActive(false)
        wrist.close()
    }

    // MARK: Share of a vault this device holds in its other home (finding 5)

    static func share(x0: Device, x1: Device, y1: Device) async throws {
        print("-- couple: Share of a vault held in the other home")
        // Y has beta open and shows its Share code; X scans it with alpha's home.
        let opened = try await unlock(host: y1, guest: x1, vault: "beta")
        try await opened.host.save(EntryList.new(site: "shared-couple.example", username: "s", password: "shared-pw"))
        let all = await opened.host.session.contents.entries
        try await opened.host.setShared(all.first { $0.host == "shared-couple.example" }!.id, true)
        _ = await settled(opened)
        let scan = try await ShareTest.scan(opened.host, identity: y1.identity, from: y1.name, x0)
        let members = ShareOps.state(await opened.host.session.contents).members.count
        opened.lock()
        let refused = ShareTest.shareError(scan.guest)
        check((refused == .ownVault || refused == .denied) && x0.store.member.membership() == nil,
              "couple [5]: a device does not become a member of the vault it holds in its other home (\(scan.guest))")
        check(try await x0.quick.find(site: "shared-couple.example") ?? [] == [],
              "couple [5]: and nothing of that vault is in this home's Get")
        check(scan.asked == nil && members == 0 && refused == .denied,
              "couple [5]: the host, named in `holds_also`, denies it without asking its owner and keeps no member")
    }

    // MARK: a restore from (+) of the vault the other home holds (finding 11)

    static func restore() async throws {
        print("-- couple: a restore of the vault the other home holds")
        let wDir = tmp.appendingPathComponent("couple-w")
        let wHomes = Homes(dir: wDir, secrets: MemorySecrets())
        let w0 = Device("Couple W", home: wHomes.front), v0 = Device("Couple V")
        try await setUp("gamma", host: w0, guests: [v0], devices: 2)
        let stored = try w0.load("gamma")!
        let new = try wHomes.addNew()
        let w1 = Device("Couple W", home: new, like: w0)
        let refused = await thrown { try w1.store.save(stored) }
        check(refused != nil && !w1.store.hasVault && !Homes.holdsVault(wDir, 1),
              "couple [11]: the vault of the first home cannot be saved in the second (\(refused.map { "\($0)" } ?? "saved"))")
        check(try w0.load("gamma") != nil, "couple: and the first home's vault is as it was")

        // [P12] Restore on a new device through (+): a one-device vault's backup with its code and key,
        // into the home (+) made, on the device whose first home holds that vault. Typed under another
        // name, so no lookup by name finds it. Refused when the backup's vault is known, before a new key is made.
        let sDir = tmp.appendingPathComponent("couple-s")
        let sHomes = Homes(dir: sDir, secrets: MemorySecrets())
        let s0 = Device("Couple S", home: sHomes.front)
        let solo = "solo couple", pass = "copper lantern 43"
        let f = try s0.find(solo)
        let alone = try SetupHost.prepareAlone(identity: s0.identity, name: solo, slot: f.slot, decoySlot: f.decoySlot)
        try SetupHost.commit(alone, store: s0.store)
        let r = alone.result
        let file = try r.unlocked.backupHeader(vault: r.stored.vault, share: r.stored.share, log: r.stored.log,
                                               blobs: [], withFiles: true, now: VaultOps.now())
        let head = try OneDeviceTest.restoreHead(file)
        let qr = try EmergencyKeys.sealCode(r.emergency!, spare: r.sealedSpare, decoyEpoch: 0, passphrase: pass, name: solo)
        let kQR = try EmergencyKeys.open(qr, passphrase: pass), kPic = try EmergencyKeys.open(picture: try OneDeviceTest.pictureKey(r.picture!))
        let plus = try sHomes.addNew()
        let s1 = Device("Couple S", home: plus, like: s0)
        let typed = "some other name"
        let ff = try s1.find(typed)
        check(sHomes.home(0)?.mark != nil && ff.vault == nil && (try? s0.find(typed).vault?.isDecoy) != false,
              "couple: the first home holds the one-device vault; the name typed for the restore opens no vault in either home")
        let plusBefore = files(plus.store.dir)
        let early = await thrown {
            _ = try RestoreOnNewDevice.prepare(head: head, kPic, kQR, identity: s1.identity, name: typed, slot: ff.slot,
                                               decoySlot: ff.decoySlot, main: s1.store.main)
        }
        check(early.map(FailureText.describe) == "Already set up",
              "couple [P12]: a restore through (+) of the vault the other home holds is refused when the backup is read, before any new key is made (\(early.map(FailureText.describe) ?? "prepared: new keys made"))")
        check(files(plus.store.dir) == plusBefore && !s1.store.hasVault && (try? s0.load(solo)) != nil,
              "couple [P12]: nothing is written in the new home and the first home's vault is as it was")
        // The same backup on a device that does not hold the vault is restored.
        let tHomes = Homes(dir: tmp.appendingPathComponent("couple-t"), secrets: MemorySecrets())
        let t0 = Device("Couple T", home: tHomes.front)
        let tf = try t0.find(solo)
        let fine = await thrown {
            _ = try RestoreOnNewDevice.prepare(head: head, kPic, kQR, identity: t0.identity, name: solo, slot: tf.slot,
                                               decoySlot: tf.decoySlot, main: t0.store.main)
        }
        check(fine == nil, "couple [P12]: the same backup and keys on a device that does not hold the vault are accepted")
    }

    // MARK: outside the app: the active vault only (findings 6, 8, 9)

    static func outside(xHomes: Homes, xDir: URL, x0: Device, x1: Device, alpha: String, beta: String) async throws {
        print("-- couple: outside the app, the active vault only")
        let browser = await Desk(homes: xHomes, key: x0.key)
        let actions = BrowserModelActions(model: browser)
        @Sendable func ask(_ req: JSON) async -> JSON { await BrowserRequests.handle(req, actions) }
        func front(_ n: Int) async { await browser.force(xHomes.home(n)!) }
        func rows(_ r: JSON, _ k: String) -> [JSON] { r[k] as? [JSON] ?? [] }
        let dir0 = Homes.folder(xDir, 0), dir1 = Homes.folder(xDir, 1)
        await front(1)
        var inactive = files(dir0)

        let status = await ask(["type": "status"])
        let listed = rows(status, "homes")
        check(listed.count == 2 && listed[0]["mark"] as? String == beta && listed[0]["active"] as? Bool == true
              && listed[1]["mark"] as? String == alpha && listed[1]["active"] as? Bool == false
              && listed.allSatisfy { $0["colour"] is String && $0["home"] is Int },
              "couple: status lists both vaults, the active one first, each with its colour, mark and whether it is active")
        let q = rows(await ask(["type": "query", "host": site]), "credentials")
        check(q.map { $0["password"] as? String } == ["pw-beta"] && q.first?["mark"] as? String == beta
              && q.allSatisfy { $0["home"] == nil && $0["colour"] == nil },
              "couple [6/9]: a query gives the active vault's login only, with its mark and nothing else about vaults")
        let f = rows(await ask(["type": "find", "query": site]), "logins")
        check(f.map { $0["password"] as? String } == ["pw-beta"] && f.first?["mark"] as? String == beta, "couple: and so does the popup's search")
        let none = await ask(["type": "query", "host": "nowhere-couple.example"])
        check(none["ok"] as? Bool == true && rows(none, "credentials").isEmpty, "couple: a site in neither vault finds nothing")
        let goneUsed = await ask(["type": "used", "host": site, "username": user, "mark": alpha])
        let goneEdit = await ask(["type": "edit", "host": site, "username": user, "new_username": user, "password": "changed", "mark": alpha])
        let goneAsk = await ask(["type": "code-ask", "host": site, "username": user, "mark": alpha])
        check([goneUsed, goneEdit, goneAsk].allSatisfy { $0["ok"] as? Bool == false && $0["error"] as? String == "gone" },
              "couple [6]: a request about a row of the vault that is not active gets \"gone\"")
        // [P10] What became of an ask made for another vault (a membership the active vault does not have): "gone".
        let foreign = CodeAsks.shared.ask(host: "asked-couple.example", username: user, mark: "feedfacefeedface")
        let foreignStatus = await ask(["type": "code-ask-status", "id": foreign])
        check(foreignStatus["ok"] as? Bool == false && foreignStatus["error"] as? String == "gone",
              "couple [P10]: code-ask-status for an ask of another vault answers \"gone\" (\(foreignStatus["error"] as? String ?? (foreignStatus["state"] as? String ?? "?")))")
        let unknownStatus = await ask(["type": "code-ask-status", "id": "no-such-ask"])
        check(unknownStatus["ok"] as? Bool == false && unknownStatus["error"] as? String == "unknown ask", "couple: and for no ask at all, \"unknown ask\"")
        var unmarked: [JSON] = []
        for t in ["used", "edit", "code-ask", "add-code"] {
            unmarked.append(await ask(["type": t, "host": site, "username": user, "new_username": user, "password": "changed", "text": "otpauth://totp/x?secret=GEZDGNBVGY3TQOJQ"]))
        }
        check(unmarked.allSatisfy { $0["ok"] as? Bool == false && $0["error"] as? String == "gone" } && files(dir0) == inactive,
              "couple [6]: with two vaults a request about a row that names no vault gets \"gone\" and does nothing")
        let okUsed = await ask(["type": "used", "host": site, "username": user, "mark": beta])
        check(okUsed["ok"] as? Bool == true, "couple: the same about the active vault's row is done")
        check(files(dir0) == inactive,
              "couple [9]: the other vault's files (stores, inbox, activity box) are byte for byte unchanged by all of it")

        // While a request waits on its user check, nothing brings the other vault forward: `front` is refused, "busy".
        let inboxA = x0.store.main.inboxEntries().count, inboxB = x1.store.main.inboxEntries().count
        let during = Box<JSON>()
        browser.auth.before { during.value = await ask(["type": "front", "mark": alpha]) }
        let held = await ask(["type": "query", "host": site])
        browser.auth.before(nil)
        let heldMost = await browser.mostHeld
        check(during.value?["ok"] as? Bool == false && during.value?["error"] as? String == "busy" && xHomes.front.mark == beta,
              "couple [P7]: front asked while a Get waits on its user check is refused with \"busy\" (\(during.value?["error"] as? String ?? "done")); the vault in front stays")
        check(rows(held, "credentials").map { $0["password"] as? String } == ["pw-beta"] && rows(held, "credentials").first?["mark"] as? String == beta
              && heldMost == 1 && files(dir0) == inactive,
              "couple [P7]: and that Get answers with its own vault's password and mark, the other vault's files unchanged")
        for kind in ["save", "edit", "find"] {
            during.value = nil
            browser.auth.before { during.value = await ask(["type": "front", "mark": alpha]) }
            let req: JSON = kind == "save" ? ["type": "save", "host": "held-couple.example", "username": "held", "password": "held-pw"]
                : kind == "edit" ? ["type": "edit", "host": site, "username": user, "new_username": user, "password": "pw-beta", "mark": beta]
                : ["type": "find", "query": site]
            let answer = await ask(req)
            browser.auth.before(nil)
            check(answer["ok"] as? Bool == true && during.value?["error"] as? String == "busy" && xHomes.front.mark == beta,
                  "couple [P7]: front asked during the user check of a \(kind) is refused with \"busy\" (\(answer["error"] as? String ?? "ok"), \(during.value?["error"] as? String ?? "none"))")
        }
        let afterHeld = await ask(["type": "front", "mark": alpha])
        check(afterHeld["ok"] as? Bool == true && xHomes.front.mark == alpha, "couple [P7]: once no request is waiting, front is done")
        await front(1)
        let inboxB2 = x1.store.main.inboxEntries().count
        check(inboxB2 == inboxB + 2 && x0.store.main.inboxEntries().count == inboxA && files(dir0) == inactive,
              "couple: the held save and edit went to the vault they were asked in")

        // A save: where it goes is settled when the request arrives, though the front changed under it during the user check.
        browser.auth.before { await browser.force(xHomes.home(0)!) }
        let saved = await ask(["type": "save", "host": "saved-couple.example", "username": "new", "password": "saved-pw"])
        browser.auth.before(nil)
        check(saved["ok"] as? Bool == true && xHomes.front.number == 0
              && x1.store.main.inboxEntries().count == inboxB2 + 1 && x0.store.main.inboxEntries().count == inboxA,
              "couple [8]: a save goes to the vault that was active when it was asked, not the one in front when the check ended")
        check(files(dir0) == inactive, "couple [8]: and the other vault's files are unchanged")

        // Alpha is the active one now: only alpha, and beta's rows are gone.
        inactive = files(dir1)
        let q2 = rows(await ask(["type": "query", "host": site]), "credentials")
        check(q2.map { $0["password"] as? String } == ["pw-alpha"] && q2.first?["mark"] as? String == alpha,
              "couple: after the switch a query gives the other vault's login only")
        let stale = await ask(["type": "used", "host": site, "username": user, "mark": beta])
        check(stale["error"] as? String == "gone", "couple [6]: a row request with the previous vault's mark gets \"gone\"")
        let edited = await ask(["type": "edit", "host": site, "username": user, "new_username": user, "password": "alpha-edited", "mark": alpha])
        check(edited["ok"] as? Bool == true && x0.store.main.inboxEntries().count == inboxA + 1 && x1.store.main.inboxEntries().count == inboxB2 + 1,
              "couple: an edit of the active vault's row is a locked Edit in that vault")
        check(files(dir1) == inactive, "couple: beta's files are byte for byte unchanged while alpha is the active one")

        // `front`.
        await MainActor.run { browser.vaultOpen = true }
        let whileOpen = await ask(["type": "front", "mark": beta])
        await MainActor.run { browser.vaultOpen = false }
        let unknown = await ask(["type": "front", "mark": "0000000000000000"])
        check(whileOpen["error"] as? String == "open" && unknown["error"] as? String == "gone" && xHomes.front.number == 0,
              "couple: front is refused while a vault is open (\"open\") and for a mark no vault here has (\"gone\")")
        let noMark = await ask(["type": "front"])
        check(noMark["error"] as? String == "gone", "couple: front with no mark is \"gone\"")
        // (The request was first written with "t": that is accepted too.)
        let fronted = await ask(["t": "front", "mark": beta])
        let now = rows(fronted, "homes")
        check(fronted["ok"] as? Bool == true && xHomes.front.mark == beta && now.first?["mark"] as? String == beta && now.first?["active"] as? Bool == true,
              "couple: front makes that vault the active one and answers with a fresh status")

        // The extensions' lookups (AutoFill, the share sheet).
        func active() -> ActiveQuick? {
            ActiveQuick(xHomes) { h in
                QuickTier(url: h.store.quickURL, sharedURL: h.store.member.quickURL, key: x0.key, auth: browser.auth,
                          throttle: GetThrottle(secrets: browser.secrets), activity: h.main)
            }
        }

        inactive = files(dir0)
        let sheet = active()
        let fill = try await sheet?.fill(site: site)
        check(fill?.exact.map(\.password) == ["pw-beta"] && sheet?.mark == beta && sheet?.colour == xHomes.colour(of: xHomes.front),
              "couple: an AutoFill sheet lists the active vault's login only, in its colour")
        // The sheet is of the vault that was active when it opened, though the other comes to the front under it.
        xHomes.bringToFront(xHomes.home(0)!)
        let still = try await sheet?.find(site: site)
        check(still?.map(\.password) == ["pw-beta"], "couple: a sheet open while the other vault comes to the front stays its own vault's")
        xHomes.bringToFront(xHomes.home(1)!)
        check(files(dir0) == inactive, "couple: and the other vault's files are unchanged by the sheet")
        let after = try await { xHomes.bringToFront(xHomes.home(0)!); return try await active()?.fill(site: site) }()
        // (Alpha's login has a locked Edit waiting by now: its own password either way, never beta's.)
        let afterPw = after?.exact.map(\.password) ?? []
        check(afterPw.count == 1 && ["pw-alpha", "alpha-edited"].contains(afterPw[0]), "couple: a sheet opened after the switch lists the other vault's only")
        xHomes.bringToFront(xHomes.home(1)!)

        // The SSH agent offers the active vault's keys only.
        let keyA = SshListedKey(blob: Data([1, 2, 3]), name: "alpha-key", signer: sshSignerTwo(), keyId: Data([1]))
        let keyB = SshListedKey(blob: Data([4, 5, 6]), name: "beta-key", signer: sshSignerTwo(), keyId: Data([2]))
        SshKeyList.save([keyA], home: 0, mark: xHomes.home(0)?.mark, dir: xDir)
        SshKeyList.save([keyB], home: 1, mark: xHomes.home(1)?.mark, dir: xDir)
        check(SshKeyList.load(xDir, active: xHomes.front.number, mark: xHomes.front.mark).map(\.name) == ["beta-key"]
              && SshKeyList.load(xDir, active: 0, mark: xHomes.home(0)?.mark).map(\.name) == ["alpha-key"] && SshKeyList.load(xDir).count == 2,
              "couple: the SSH agent's keys are the active vault's only; the other vault's stay listed for its own devices' asks")
        // The inactive vault still takes a marked message from its own device.
        let p = CodePieces()
        let got = Box<[String]>()
        got.value = []
        p.onScanAskOf({ a, mark, peer in got.value = (got.value ?? []) + [xHomes.home(mark: mark, peer: peer).map { "\($0.number)" } ?? "none"] }, end: { _ in })
        p.handle(["t": "scan_ask", "id": "to-inactive", "for": "unlock", "by": "Couple Y", "left": 60, "mark": alpha], mark: nil, peer: nil) { _ in }
        p.handle(["t": "scan_ask", "id": "to-nobody", "for": "unlock", "by": "Couple Y", "left": 60, "mark": "0000000000000000"], mark: nil, peer: nil) { _ in }
        check(got.value == ["0", "none"],
              "couple: a marked message for the vault that is not active reaches its home; one whose mark no home has reaches none")
    }

    // MARK: Delete vault with two homes (finding 10)

    static func deleted(xHomes: Homes, xDir: URL, x0: Device, x1: Device, alpha: String, beta: String) async throws {
        print("-- couple: Delete vault of home 0, then home 1's data")
        let fm = FileManager.default
        // [P8] What this device holds of a vault (its log summary) is kept by vault, not by folder:
        // a folder that comes to hold another vault's files never answers with the summary of the one before.
        let sumA = xHomes.home(0)!.main.heldSummary(), sumB = xHomes.home(1)!.main.heldSummary()
        let scratch = tmp.appendingPathComponent("couple-held")
        try? fm.removeItem(at: scratch)
        try fm.copyItem(at: Homes.folder(xDir, 0), to: scratch)
        let first = SharedContainer(dir: scratch).heldSummary()
        try fm.removeItem(at: scratch)
        try fm.copyItem(at: Homes.folder(xDir, 1), to: scratch)
        let second = SharedContainer(dir: scratch).heldSummary()
        check(sumA != nil && sumB != nil && sumA != sumB && first == sumA && second == sumB,
              "couple [P8]: a folder that held alpha's files and now holds beta's gives beta's log summary, not the one kept for alpha (\(second == sumA ? "alpha's" : second == sumB ? "beta's" : "neither"))")

        let from = CodesFrom()
        from.note(["code-of-alpha"], home: xHomes.home(0)!)
        from.note(["code-of-beta"], home: xHomes.home(1)!)
        let betaFiles = files(Homes.folder(xDir, 1))
        let gone = xHomes.home(0)!
        // Everything made for alpha's home before the delete, as the app holds it.
        let staleBlobs = gone.store.blobs, staleMemberBlobs = gone.store.memberBlobs
        let blob = Data("a late blob of the deleted vault".utf8), blobId = fileBlobId(blob: blob)
        let late = [EntryList.new(site: "late-alpha.example", username: "z", password: "late-pw")]
        let session = SessionGrant(AuthGrant(context: nil))
        let storedA = try x0.load("alpha")!
        // [P1] A rebuild of alpha's quick store is in flight when its vault is deleted.
        let inFlight = Task { _ = try? await x0.quick.rebuild(entries: late, session: session) }
        xHomes.remove(gone)
        await inFlight.value
        await x0.quick.settled()
        check(xHomes.count == 1 && xHomes.front.mark == beta && xHomes.front.number == 1 && files(Homes.folder(xDir, 1)) == betaFiles,
              "couple: alpha's home is gone; beta's stays where it was, homes/1, with every file")
        check(!exists(Homes.folder(xDir, 0)),
              "couple [P1]: the rebuild that was in flight wrote nothing: there is no homes/0 (\((try? fm.subpathsOfDirectory(atPath: Homes.folder(xDir, 0).path).count) ?? 0) paths)")
        // And every writer made for the deleted home, run after it went, is refused and makes nothing.
        let w1 = await thrown { try await x0.quick.rebuild(entries: late, session: session) }
        let w2 = await thrown { try staleBlobs.write(blobId, blob) }
        let w3 = await thrown { try staleMemberBlobs.write(blobId, blob) }
        let w4 = await thrown {
            try await x0.quick.lockedAdd(EntryList.new(site: "stale-alpha.example", username: "z", password: "stale"), main: x0.store.main)
        }
        let w5 = await thrown { try x0.store.save(storedA) }
        check(w1 != nil && w2 != nil && w3 != nil && w4 != nil && w5 != nil,
              "couple [P1]: a rebuild, a blob, a member's blob, a locked save and a vault save for the deleted home are each refused (\([w1, w2, w3, w4, w5].map { $0 == nil ? "wrote" : "refused" }))")
        check(!exists(Homes.folder(xDir, 0)) && files(Homes.folder(xDir, 1)) == betaFiles && !staleBlobs.has(blobId),
              "couple [P1]: none of them made homes/0 again, and the other vault's files are byte for byte unchanged")
        let staleGet = try? await x0.quick.get(site: site)
        check((staleGet ?? nil)?.isEmpty != false, "couple [10]: and what was kept for the deleted home reads nothing")
        // What was kept for the old homes: a code back for alpha's piece has no home; beta's finds beta.
        check(from.home(of: "code-of-alpha", in: xHomes) == nil,
              "couple [10]: a code that comes back for the deleted vault's piece is given to no home (not to the other vault)")
        check(from.home(of: "code-of-beta", in: xHomes)?.mark == beta, "couple [10]: one for the vault that stays finds its home")
        // [P9] A start: one home, the one that stayed. A bare folder (as a late write could leave) is no home.
        let restarted = Homes(dir: xDir, secrets: MemorySecrets())
        check(restarted.count == 1 && restarted.front.number == 1 && restarted.front.mark == beta && !exists(Homes.folder(xDir, 0)),
              "couple [P9]: started again, the device has one home, beta's")
        try fm.createDirectory(at: Homes.folder(xDir, 0).appendingPathComponent("blobs"), withIntermediateDirectories: true)
        try blob.write(to: Homes.folder(xDir, 0).appendingPathComponent("blobs/\(blobId)"))
        let phantom = Homes(dir: xDir, secrets: MemorySecrets())
        check(phantom.count == 1 && phantom.front.mark == beta && phantom.all.allSatisfy { $0.number == 1 },
              "couple [P9]: a homes/0 that holds only a blob (no slots, no home.json, no vault) is not counted as a home (\(phantom.count) homes)")
        try fm.removeItem(at: Homes.folder(xDir, 0))
        let kept = Device("Couple X", home: xHomes.front, like: x0)
        let pw = try await kept.quick.get(site: site)?.map(\.password)
        check(try kept.load("beta") != nil && kept.load("alpha") == nil && pw == ["pw-beta"],
              "couple: the vault that stays opens by its name and its Get gives its own password")
        _ = x1
    }

    static func exists(_ u: URL) -> Bool { FileManager.default.fileExists(atPath: u.path) }

    // MARK: this device as a member of two vaults (P6), and the door's choice of a home (P11)

    static func memberSide(alpha: String, beta: String, wholeA: Totp, wholeB: Totp) {
        print("-- couple: this device, a member of two vaults, asks for a code")
        let codes = CodeAsks(pieces: CodePieces())
        let toA = Sent(), toB = Sent()
        let sa = codes.registerMember(mark: alpha, send: { toA.add($0) }, isOpen: { true })
        let sb = codes.registerMember(mark: beta, send: { toB.add($0) }, isOpen: { true })
        let idB = codes.ask(host: site, username: user, mark: beta)
        check(toB.of("code_ask").compactMap { $0["id"] as? String } == [idB] && toA.of("code_ask").isEmpty,
              "couple [P6]: an ask about beta's shared login goes to beta's owner only (alpha's owner got \(toA.of("code_ask").count))")
        check(codes.openAsks(mark: alpha).isEmpty && codes.openAsks(mark: beta).compactMap { $0["id"] as? String } == [idB],
              "couple [P6]: and only the hello to beta's owner carries it")
        // Both vaults have a login for this site and username, with different secrets.
        let nowA = OneTimeCode.now(wholeA) ?? "", nowB = OneTimeCode.now(wholeB) ?? ""
        let until = Date().timeIntervalSince1970 + 30
        codes.memberReceived(["t": "code_give", "id": idB, "code": nowA, "until": until, "period": 30], from: sa)
        let afterWrong = codes.status(idB)
        check(nowA != nowB && !nowA.isEmpty && afterWrong?.state == .asking && afterWrong?.code == nil,
              "couple [P6]: alpha's owner answering that id with alpha's code is dropped: still asking, no code (\(afterWrong?.code == nil ? "none" : "a code"))")
        codes.memberReceived(["t": "code_declined", "id": idB], from: sa)
        check(codes.status(idB)?.state == .asking, "couple [P6]: and so is its Decline")
        codes.memberReceived(["t": "code_give", "id": idB, "code": nowB, "until": until, "period": 30], from: sb)
        check(codes.status(idB)?.state == .given && codes.status(idB)?.code == nowB,
              "couple [P6]: beta's owner's answer is taken: the code made from beta's own secret")
        let idA = codes.ask(host: site, username: user, mark: alpha)
        check(idA != idB && toA.of("code_ask").compactMap { $0["id"] as? String } == [idA] && toB.of("code_ask").count == 1,
              "couple [P6]: the same site and username asked of alpha is its own ask, sent to alpha's owner only")
        codes.noteAskable(host: site, username: user, mark: beta)
        check(codes.isAskable(host: site, username: user, mark: beta) && !codes.isAskable(host: site, username: user, mark: alpha),
              "couple [P6]: a login a Get of beta gave may be asked about in beta only")
        codes.unregisterMember(sa); codes.unregisterMember(sb)
    }

    final class Room: SyncRoom, @unchecked Sendable {
        let roomMark: String?
        let devices: [Data], members: [Data]
        init(mark: String, devices: [Data], members: [Data]) { roomMark = mark; self.devices = devices; self.members = members }
        func roomPeers() -> [Data]? { devices + members }
        func roomKnows(_ peer: Data) -> Bool { (devices + members).contains(peer) }
        func roomHasDevice(_ peer: Data) -> Bool { devices.contains(peer) }
        func serve(_ ch: SecureChannel, hello: JSON) async {}
    }

    static func doorChoice(alpha: String, beta: String, peer: Data, rooms real: [LockedSyncHost]) {
        print("-- couple: the door's choice of a home for a first message")
        // The peer is a member kept beside home 0's vault and a device of home 1's vault.
        let r0 = Room(mark: alpha, devices: [Data([9])], members: [peer]), r1 = Room(mark: beta, devices: [peer], members: [])
        let unmarked = SyncDoor.pick([r0, r1], mark: nil, peer: peer)
        check(unmarked === r1, "couple [P11]: a first message with no mark goes to the home whose roster has the sender, before one that knows it as a member (home \(unmarked === r0 ? 0 : unmarked === r1 ? 1 : -1))")
        check(SyncDoor.pick([r0, r1], mark: alpha, peer: peer) === r0 && SyncDoor.pick([r0, r1], mark: beta, peer: peer) === r1,
              "couple [P11]: with a mark it goes to that vault's home")
        check(SyncDoor.pick([r0, r1], mark: "0000000000000000", peer: peer) == nil && SyncDoor.pick([r0, r1], mark: nil, peer: Data([7])) == nil,
              "couple [P11]: a mark no home has, or a sender no home knows, gets no home")
        let m0 = Room(mark: alpha, devices: [], members: [peer]), m1 = Room(mark: beta, devices: [], members: [peer])
        let d0 = Room(mark: alpha, devices: [peer], members: []), d1 = Room(mark: beta, devices: [peer], members: [])
        check(SyncDoor.pick([m0, m1], mark: nil, peer: peer) === m0 && SyncDoor.pick([d0, d1], mark: nil, peer: peer) === d0,
              "couple [P11]: home 0 first within each")
        // The locked homes' own rooms: a device of the vault's roster is one of its devices.
        check(real.allSatisfy { $0.roomHasDevice(peer) && !$0.roomHasDevice(Data(repeating: 7, count: peer.count)) },
              "couple [P11]: each locked home's room tells its vault's devices from the roster it keeps")
    }
}
