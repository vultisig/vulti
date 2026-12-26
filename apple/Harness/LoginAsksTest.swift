// Ask first (SPEC.md 6.33, docs/APP-PROTOCOL.md "A member asking for
// logins"), the owner side: a fake bot member speaking the wire protocol
// joins with `"agent":true` over the share session, then asks for logins on
// an automatic session with the unlocked owner, which allows, declines and
// ends access; then the same with the vault locked. Then the model alone:
// limits, two owner devices, uses.
import Foundation
import Network

enum LoginAsksTest {
    /// What the bot does on a channel to an owner device, by hand.
    final class Bot: @unchecked Sendable {
        let d: Device
        let ch: SecureChannel
        init(_ d: Device, _ ch: SecureChannel) { self.d = d; self.ch = ch }
        func next(_ t: String, _ seconds: Double = 10) async throws -> JSON {
            try await withTimeout(seconds) { try await self.ch.next(t) }
        }
        func send(_ m: JSON) throws { try ch.send(m) }
    }

    /// Activity the model records, in order.
    final class Log: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [LoginAsks.Activity] = []
        func add(_ a: LoginAsks.Activity) { lock.withLock { all.append(a) } }
        var seen: [LoginAsks.Activity] { lock.withLock { all } }
        func kinds() -> [String] { seen.map(\.kind) }
    }

    /// Messages a session with another of the owner's devices carried.
    final class Own: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [JSON] = []
        func add(_ m: JSON) { lock.withLock { all.append(m) } }
        func sent(_ t: String) -> [JSON] { lock.withLock { all.filter { $0.t == t } } }
    }

    /// The bot joins: the share session by hand, with `"agent":true`.
    static func join(_ owner: UnlockedDevice, _ bot: Device) async throws -> (SharePackage, String) {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        defer { server.stop() }
        let shown = OneShot<String>()
        let h = Task {
            try await ShareHost.run(server: server, identity: mac.identity, device: owner, from: "Test Mac",
                                    showQR: { shown.resolve($0) }, ask: { _ in true })
        }
        let qr = try await shown.wait()
        let info = try readOffer(qr: qr)
        let responder = try SessionResponder(qr: qr, identity: bot.identity, allowedPeers: nil)
        let ch = try await HostConnector.connect(locator: FixedHosts(hosts: [("owner", ep(p))]), sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        let key = try bot.key.publicKey()
        try ch.send(["t": "share_hello", "name": bot.name, "key": Wire.b64(key), "member": "", "mark": "", "holds": "",
                     "seq": 0, "saves": [String](), "notes": [String](), "agent": true])
        let pkg = try await withTimeout(20) { try await ch.next("share_package") }
        let opened = try openSharePackage(key: bot.key.provider(AuthGrant(context: nil)), ownKey: key, sealed: try pkg.bytes("package"))
        try ch.send(["t": "share_done"])
        ch.closeSoon()
        _ = try await h.value
        return (opened, opened.member)
    }

    /// The bot's automatic session with the owner's host: `sync_hello`,
    /// then `share_hello` with `extra` (`login_asks`, `login_used`).
    static func dial(_ at: NWEndpoint, _ bot: Device, member: String, mark: String, extra: JSON = [:]) async throws -> Bot {
        let conn = FramedConnection(endpoint: at)
        try await conn.start()
        let offer = try await withTimeout(10) { try await conn.receive() }
        let qr = try offer.string("qr")
        let info = try readOffer(qr: qr)
        let pinned = [mac.pin]
        let responder = try SessionResponder(qr: qr, identity: bot.identity, allowedPeers: pinned)
        try conn.send(["t": "hello", "sid": Wire.hex(info.sessionId), "response": Wire.b64(responder.response()),
                       Wire.rawKey: 1, Wire.packKey: 1])
        let reply = try await withTimeout(15) { try await conn.receive() }
        let ch = SecureChannel(conn: conn, session: try responder.complete(finishMessage: try reply.bytes("finish")),
                               peerName: "bot", raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply))
        try ch.send(["t": "sync_hello", "mark": mark, "device": 0, "unlocked": false, "member": member])
        var hello: JSON = ["t": "share_hello", "name": bot.name, "key": Wire.b64(try bot.key.publicKey()), "member": member,
                           "mark": mark, "seq": 0, "saves": [String](), "notes": [String]()]
        for (k, v) in extra { hello[k] = v }
        try ch.send(hello)
        return Bot(bot, ch)
    }

    static func ask(_ ids: [String], purpose: String = "use", reason: String = "pay the electricity bill",
                    id: String = UUID().uuidString) -> JSON {
        ["id": id, "logins": ids, "purpose": purpose, "reason": reason, "agent": "Helper"]
    }

    static func run() async throws {
        try await wire()
        try model()
    }

    // MARK: over the wire, with the real owner

    static func wire() async throws {
        print("-- ask first: a bot joins")
        let pair = try await unlock(host: mac, guest: phone)
        check(await settled(pair), "the Mac and the phone are unlocked and linked")
        let owner = pair.host
        let log = Log()
        LoginAsks.shared.onActivity { log.add($0) }
        defer { LoginAsks.shared.onActivity(nil) }
        // Three logins: a weak one, two sharing a password; one with a code; all logins shared.
        let bank = EntryList.new(site: "bank.example", username: "ann", password: "abc")
        let mail = EntryList.new(site: "mail.example", username: "ann", password: "Same-pass-9x!Q")
        let shop = EntryList.new(site: "shop.example", username: "ann", password: "Same-pass-9x!Q")
        var otp = EntryList.new(site: "otp.example", username: "ann", password: "Otp-pass-7k#R")
        otp.notes = "otp note"
        otp.totp = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "ann")
        for e in [bank, mail, shop, otp] { try await owner.save(e) }
        try await owner.setShareKind("login", true)
        let bot = Device("Test Bot")
        let (pkg, botId) = try await join(owner, bot)
        let botKey = try bot.key.publicKey()
        var c = owner.state.contents
        let m = ShareOps.state(c).members.first { $0.id == botId }
        check(m?.agent == true && m?.ask == true && m?.kind == "phone",
              "join: share_hello with \"agent\":true adds a bot on Ask first")
        let asked = Set(pkg.askFirst.map(\.id))
        check([bank.id, mail.id, shop.id, otp.id].allSatisfy(asked.contains),
              "join: its package lists every login as ask first (askFirst)")
        check(!pkg.logins.contains { asked.contains($0.id) } && !pkg.logins.contains { $0.password == "abc" || $0.password == "Same-pass-9x!Q" },
              "join: and has none of their passwords")
        let weak = pkg.askFirst.first { $0.id == bank.id }?.health
        let reusedM = pkg.askFirst.first { $0.id == mail.id }?.health, reusedS = pkg.askFirst.first { $0.id == shop.id }?.health
        check(weak?.why.contains("weak") == true && reusedM?.why.contains("reused") == true
              && reusedM?.group ?? 0 > 0 && reusedM?.group == reusedS?.group,
              "join: health lines: weak, and reused with one group number")
        check(pkg.askFirst.first { $0.id == otp.id }?.ownerCode == true, "join: a login with a code says the owner keeps it")

        // A person's device stays as it was.
        let pat = try await owner.addMember(ShareOps.newMember(name: "Pat", kind: "phone", key: try android.key.publicKey(),
                                                              identity: android.pin, uid: 0))
        c = owner.state.contents
        let forPat = ShareOps.forMember(c, member: pat.id)
        check(!pat.agent && forPat.askFirst.isEmpty && forPat.logins.contains { $0.id == bank.id && $0.password == "abc" },
              "a phone member: no Ask first, every password as before")

        // Always available, one by one.
        try await owner.setAlwaysAvailable(botId, id: shop.id, true)
        c = owner.state.contents
        let mixed = ShareOps.forMember(c, member: botId)
        check(mixed.logins.contains { $0.id == shop.id && $0.password == "Same-pass-9x!Q" } && !mixed.askFirst.contains { $0.id == shop.id }
              && mixed.askFirst.contains { $0.id == mail.id },
              "always available: that login goes whole, the rest stay ask first")
        let askedDigest = ShareOps.askDigest(c, member: ShareOps.state(c).members.first { $0.id == botId }!)
        try await owner.setAskFirst(botId, false)
        c = owner.state.contents
        let whole = ShareOps.state(c).members.first { $0.id == botId }!
        check(!whole.ask && whole.agent && ShareOps.forMember(c, member: botId).askFirst.isEmpty
              && ShareOps.forMember(c, member: botId).logins.contains { $0.id == bank.id && $0.password == "abc" }
              && ShareOps.askDigest(c, member: whole).isEmpty && !askedDigest.isEmpty,
              "always available for the whole bot: every password, as a person's device (and a new package: askDigest)")
        try await owner.setAskFirst(botId, true)

        print("-- ask first: a bot asks for logins")
        let own = Own()
        let ownToken = CodePieces.shared.register(send: { own.add($0) }, isOpen: { true })
        defer { CodePieces.shared.unregister(ownToken) }
        let (host, at) = try await AutoSyncTest.host(owner, mac)
        defer { host.stop() }
        let mark = ShareOps.mark(try owner.session.stored.vault.toBytes())
        let first = ask([bank.id, mail.id, shop.id, "no-such-login"])
        let b = try await dial(at, bot, member: botId, mark: mark, extra: ["login_asks": [first]])
        let sharePkg = try await b.next("share_package", 20)
        let again = try openSharePackage(key: bot.key.provider(AuthGrant(context: nil)), ownKey: botKey, sealed: try sharePkg.bytes("package"))
        check(again.askFirst.contains { $0.id == bank.id } && again.logins.contains { $0.id == shop.id && !$0.password.isEmpty },
              "session: the package has Ask first and the always-available login whole")
        try b.send(["t": "share_done"])
        let firstId = first["id"] as! String
        check(await eventually { LoginAsks.shared.asks().contains { $0.id == firstId } },
              "ask: share_hello's login_asks reaches the unlocked owner")
        let p1 = LoginAsks.shared.asks().first { $0.id == firstId }!
        check(Set(p1.logins.map(\.id)) == [bank.id, mail.id] && p1.member == bot.name && p1.reason == "pay the electricity bill"
              && p1.purpose == "use", "ask: only its ask-first logins (not the always-available one, not an unknown id), with the reason")
        check(LoginAsks.title(p1) == "\(bot.name) wants 2 logins", "ask: \"<name> wants 2 logins\"")
        check(log.kinds() == ["login_ask"] && log.seen.first?.count == 2 && log.seen.first?.name == bot.name,
              "ask: login_ask in the activity log (the member, the count)")

        // Allow, one of the two ticked, for 1 day.
        let allowedAt = Date()
        let g = try LoginAsks.shared.allow(firstId, ids: [bank.id], minutes: 1_440, entries: owner.state.contents.entries,
                                           memberKey: botKey, now: allowedAt)
        let msg = try await b.next("login_grant")
        let grant = try openLoginGrant(key: bot.key.provider(AuthGrant(context: nil)), ownKey: botKey, sealed: try msg.bytes("grant"))
        check(msg["id"] as? String == firstId && grant.id == firstId && grant.member == botId && grant.purpose == "use"
              && grant.logins.map(\.id) == [bank.id] && grant.logins.first?.password == "abc"
              && grant.until == UInt64(allowedAt.timeIntervalSince1970) + 86_400,
              "allow: login_grant, sealed to the bot's key: the ticked login's password, until 1 day from now")
        check(g?.ids == [bank.id] && LoginAsks.shared.asks().isEmpty && LoginAsks.shared.grants(member: botId).map(\.id) == [firstId],
              "allow: the ask closes, the grant runs")
        let done = own.sent("login_ask_done").first { $0["id"] as? String == firstId }
        check(done?["member"] as? String == botId && done?["logins"] as? [String] == [bank.id]
              && (done?["until"] as? Int) == Int(grant.until) && done?["declined"] == nil,
              "allow: login_ask_done {id, member, until, logins} to the vault's own devices")
        check(LoginAsks.line(g!).hasPrefix("Using 1 login until "), "allow: the member's page: \"Using 1 login until …\"")
        check(log.kinds() == ["login_ask", "login_allowed"] && log.seen.last?.count == 1 && log.seen.last?.site == "1440"
              && LoginAsks.activityText(activityEvent(kind: "login_allowed", site: "1440", name: "Helper", count: 3, at: 0))
                == "3 logins allowed for Helper for 1 day",
              "allow: login_allowed (the member, the count, the minutes): \"3 logins allowed for Helper for 1 day\"")

        // Used.
        try b.send(["t": "login_used", "used": [["id": bank.id, "at": VaultOps.now()], ["id": bank.id, "at": VaultOps.now()]]])
        check(await eventually { log.kinds().contains("login_used") }, "used: login_used reaches the owner")
        try await Task.sleep(nanoseconds: 300_000_000)
        check(log.seen.filter { $0.kind == "login_used" }.map(\.site) == ["bank.example"],
              "used: \"Helper used bank.example\", once per login an hour")

        // Decline.
        let second = ask([mail.id])
        let secondId = second["id"] as! String
        var m2 = second
        m2["t"] = "login_ask"
        try b.send(m2)
        check(await eventually { LoginAsks.shared.asks().contains { $0.id == secondId } }, "decline: a login_ask on the open session")
        LoginAsks.shared.decline(secondId)
        let declined = try await b.next("login_declined")
        check(declined["id"] as? String == secondId && LoginAsks.shared.asks().isEmpty
              && own.sent("login_ask_done").contains { $0["id"] as? String == secondId && $0["declined"] as? Bool == true },
              "decline: login_declined to the bot, login_ask_done declined to the vault's devices")

        // A change grant answers the bot's code asks for its logins.
        LoginAsks.shared.useVault { owner.state.contents }
        CodeAsks.shared.answerAutomatically { m, h, u in LoginAsks.shared.codeForChange(member: m, host: h, username: u) }
        defer { CodeAsks.shared.answerAutomatically(nil); LoginAsks.shared.useVault(nil) }
        let third = ask([otp.id], purpose: "change", reason: "rotate")
        let thirdId = third["id"] as! String
        var m3 = third
        m3["t"] = "login_ask"
        try b.send(m3)
        check(await eventually { LoginAsks.shared.asks().contains { $0.id == thirdId && $0.change } },
              "change: an ask to change passwords")
        check(LoginAsks.title(LoginAsks.shared.asks().first { $0.id == thirdId }!) == "\(bot.name) wants 1 login",
              "change: \"<name> wants 1 login\", as for use")
        let g3 = try LoginAsks.shared.allow(thirdId, ids: [otp.id], minutes: 1_440, entries: owner.state.contents.entries, memberKey: botKey)
        let changeGrant = try openLoginGrant(key: bot.key.provider(AuthGrant(context: nil)), ownKey: botKey,
                                             sealed: try (try await b.next("login_grant")).bytes("grant"))
        check(changeGrant.purpose == "change" && changeGrant.logins.first?.notes == "otp note", "change: granted with its notes")
        try b.send(["t": "code_ask", "id": UUID().uuidString, "host": "otp.example", "username": "ann"])
        let code = try await b.next("code_give")
        check((code["code"] as? String)?.count == 6 && CodeAsks.shared.asks().isEmpty,
              "change: the bot's code ask is answered at once, with no prompt")

        // End access.
        LoginAsks.shared.end(firstId, name: bot.name)
        let end = try await b.next("login_end")
        check(end["id"] as? String == firstId && !LoginAsks.shared.grants(member: botId).contains { $0.id == firstId },
              "end access: login_end to the bot, and the grant is gone here")
        check(own.sent("login_end").contains { $0["id"] as? String == firstId && $0["member"] as? String == botId },
              "end access: login_end to the vault's own devices")
        check(log.kinds().last == "login_ended", "end access: login_ended in the activity log")
        b.ch.close()
        let b2 = try await dial(at, bot, member: botId, mark: mark)
        let endAgain = try await b2.next("login_end")
        check(endAgain["id"] as? String == firstId, "end access: sent again on the bot's next session, before the grant's end")

        // Kept in the vault: after a restart (a new LoginAsks) it runs and can be ended; new values reach the bot.
        try await owner.saveGrant(botId, g3!)
        _ = try await b2.next("login_grant")
        var newer = owner.state.contents.entries.first { $0.id == otp.id }!
        newer.password = "Otp-pass-new#1"
        try await owner.save(newer)
        let refreshed = try openLoginGrant(key: bot.key.provider(AuthGrant(context: nil)), ownKey: botKey,
                                           sealed: try (try await b2.next("login_grant")).bytes("grant"))
        check(refreshed.id == thirdId && refreshed.until == changeGrant.until && refreshed.logins.map(\.password) == ["Otp-pass-new#1"],
              "a running grant: a password the owner changes goes to the bot, same grant, same end")
        let restarted = LoginAsks(pieces: CodePieces())
        check(restarted.adopt(owner.state.contents).isEmpty && restarted.grants(member: botId).map(\.id) == [thirdId]
              && restarted.changing(member: botId, login: otp.id)
              && !restarted.changing(member: botId, login: otp.id, now: Date().addingTimeInterval(LoginAsks.changeCodes + 1)),
              "after a restart: the vault's grant runs, and answers code asks for its first 8 hours only")
        // Two vaults on the device: the grants a vault keeps are that vault's, and not the other's.
        let homed = LoginAsks(pieces: CodePieces())
        check(homed.adopt(owner.state.contents, mark: "mark-one").isEmpty
              && homed.grants(member: botId, mark: "mark-one").map(\.id) == [thirdId]
              && homed.grants(member: botId, mark: "mark-two").isEmpty,
              "after a restart with two vaults: the vault's grant runs under its own mark, and is not the other vault's")
        restarted.end(thirdId, name: bot.name)
        check(restarted.adopt(owner.state.contents) == [thirdId], "ended while the vault was locked: to be ended in the vault")
        try await owner.endGrant(thirdId)
        _ = LoginAsks.shared.adopt(owner.state.contents)
        let ended3 = try await b2.next("login_end")
        check(ended3["id"] as? String == thirdId || ended3["id"] as? String == firstId, "ended in the vault: the bot hears it")
        check(!LoginAsks.shared.grants(member: botId).contains { $0.id == thirdId }, "ended in the vault: gone here too")

        // Locked, or not a bot on Ask first: nothing taken.
        check(LoginAsks.shared.take([ask([mail.id])], member: nil, session: nil).isEmpty
              && LoginAsks.member(owner.state.contents, id: pat.id) == nil && LoginAsks.member(owner.state.contents, id: botId) != nil,
              "only a bot on Ask first, on an unlocked device, has its asks taken")
        b2.ch.close()
        try await whileLocked(pair, bot, botId: botId, mark: mark, bank: bank, mail: mail, pat: pat.id)
    }

    /// The same bot asks while the vault is locked: a user check opens who
    /// and what, Allow gives the quick access logins, and the next unlock
    /// puts the grant in the vault.
    static func whileLocked(_ pair: Pair, _ bot: Device, botId: String, mark: String, bank: Entry, mail: Entry, pat: String) async throws {
        print("-- ask first: while the vault is locked")
        let owner = pair.host, main = mac.store.main
        let mailSlow = EntryList.new(site: "slow.example", username: "ann", password: "Slow-pass-3v!T", quick: false)
        try await owner.save(mailSlow)
        check(await eventually { main.hasLockedBots && main.keptMembers().contains { $0.id == botId && $0.bot } && !main.keptMembers().contains { $0.id == pat && $0.bot } },
              "the unlocked device keeps what its bots may ask for, and which member is a bot")
        func opened() throws -> [LockedBot] {
            try openLockedBots(key: mac.key.provider(AuthGrant(context: nil)), ownKey: try mac.key.publicKey(), mark: mark, sealed: main.lockedBots() ?? Data())
        }
        let came = await eventually { (try? opened())?.first?.logins.contains { $0.id == bank.id && $0.password == "abc" } == true }
        let held = try opened()
        check(came && held.map(\.id) == [botId] && held.first?.logins.contains { $0.id == mailSlow.id } == false,
              "with its quick access logins, not one outside quick access, and no member who is not a bot")
        let raw = main.lockedBots() ?? Data()
        check(raw.range(of: Data(bot.name.utf8)) == nil && raw.range(of: Data("bank.example".utf8)) == nil,
              "sealed to the device: neither the bot's name nor a site can be read")
        // Another locked device of the vault gets the same, sealed to itself.
        pair.guest.lock()
        let hostAt = try await AutoSyncTest.host(owner, mac)
        let (g, _) = AutoSyncTest.guest(phone)
        phone.store.main.keepLockedBots(nil)
        await g.connect(hostAt.1)
        check(await eventually { phone.store.main.hasLockedBots }, "device_bots: a locked device of the vault keeps them too")
        g.closeAll()
        hostAt.0.stop()
        pair.lock()
        LoginAsks.shared.locked()
        let after = try opened()
        check(after.first?.logins.isEmpty == false, "locking leaves them")

        let lh = try LockedSyncHost(identity: mac.identity, main: main, blobs: nil, noteKey: try mac.key.publicKey(), name: mac.name,
                                    advertise: false, loopbackOnly: true, tailcat: nil)
        let at = ep(try await lh.start())
        defer { lh.stop() }
        let one = ask([bank.id, mailSlow.id]), oneId = one["id"] as! String
        let b = try await dial(at, bot, member: botId, mark: mark, extra: ["login_asks": [one]])
        check(await eventually { LoginAsks.shared.lockedAsks(mark: mark).map(\.id) == [oneId] } && LoginAsks.shared.asks().isEmpty,
              "locked: the ask waits, and says no name")
        let told = try? await b.next("share_held", 1.5)
        check(told == nil, "locked: the bot is not told that a device holds it")
        let p = LoginAsks.shared.lockedAsks(mark: mark)[0]
        let before = mac.auth.count
        let bots = try await mac.quick.lockedBots(in: main)
        check(mac.auth.count == before + 1, "review: one user check")
        let shown = p.reviewed(bots)
        check(shown?.member == bot.name && shown?.logins.map(\.id) == [bank.id] && p.needUnlock(bots) == 1
              && shown.map { LoginAsks.codesLine($0, ticked: [bank.id]) == nil } == true,
              "review: who asks, the login in quick access, and that one more needs an unlock")
        let given = try LoginAsks.shared.allowLocked(oneId, bots: bots, ids: [bank.id, mailSlow.id], minutes: 10_080, main: main)
        let got: JSON = try await b.next("login_grant")
        let opens: LoginGrant = try openLoginGrant(key: bot.key.provider(AuthGrant(context: nil)), ownKey: try bot.key.publicKey(), sealed: try got.bytes("grant"))
        check(opens.logins.map(\.id) == [bank.id] && opens.logins.first?.password == "abc" && got["codes"] == nil,
              "allow, locked: that login's password goes to the bot, with no unlock and no code")
        check((try? await b.next("share_held", 5)) != nil && LoginAsks.shared.lockedAsks(mark: mark).isEmpty, "allow, locked: then share_held, and the ask is over")
        check(main.lockedGrants().map(\.id) == [oneId] && given?.ids == [bank.id], "allow, locked: the grant is kept for the next unlock")
        b.ch.close()

        // Asked again on its next session: the same answer. Then one declined; one not from a bot.
        let again = try await dial(at, bot, member: botId, mark: mark, extra: ["login_asks": [one]])
        let repeated: JSON = try await again.next("login_grant", 5)
        check(repeated["id"] as? String == oneId, "asked again: the same answer, no new ask")
        again.ch.close()
        let two = ask([mail.id]), twoId = two["id"] as! String
        let b2 = try await dial(at, bot, member: botId, mark: mark, extra: ["login_asks": [two]])
        check(await eventually { LoginAsks.shared.lockedAsks(mark: mark).map(\.id) == [twoId] }, "locked: the next ask")
        check(LoginAsks.shared.lockedAsks(mark: "another-vault").isEmpty, "locked: and not for another vault of the device")
        LoginAsks.shared.declineLocked(twoId)
        let refused: JSON = try await b2.next("login_declined", 5)
        check(refused["id"] as? String == twoId, "decline, locked: the bot hears it")
        b2.ch.close()
        let person = LoginAsks(pieces: CodePieces())
        let s = person.registerOwner(member: pat, mark: mark, send: { _ in }, isOpen: { true })
        person.takeLocked([ask([bank.id])], member: KeptMember(id: pat, identity: android.pin, key: try android.key.publicKey()), session: s, ready: true)
        check(person.lockedAsks(mark: mark).isEmpty, "locked: only a bot's ask is taken")
        let log = Log()
        person.onActivity { log.add($0) }
        let earlier = Date().addingTimeInterval(-600)
        person.recordAllowed(LoginAsks.Grant(id: oneId, memberId: botId, purpose: "use", ids: [bank.id], until: earlier.addingTimeInterval(86_400), at: earlier), name: bot.name)
        check(log.seen.first?.at == earlier && log.seen.first?.site == "1440", "the activity log has the time of the Allow, not of the unlock")
        main.dropLockedGrant(oneId)
        check(main.lockedGrants().isEmpty, "a grant put in the vault leaves the device's list")
    }

    // MARK: the model alone

    static func model() throws {
        print("-- ask first: limits, and the owner's other devices")
        let bot = Device("Test Bot 2")
        let key = try bot.key.publicKey()
        let ids = (0..<60).map { "login-\($0)" }
        let member = LoginAsks.Member(id: "bot-1", name: "Helper", key: key,
                                      askFirst: ids.map { AskFirstLogin(id: $0, host: "\($0).example", username: "u", ownerCode: false, health: nil) })
        let piecesA = CodePieces(), piecesB = CodePieces()
        let a = LoginAsks(pieces: piecesA), b = LoginAsks(pieces: piecesB)
        // A's own-device messages reach B (and back), as over a session.
        _ = piecesA.register(send: { b.handleOwn($0) }, isOpen: { true })
        _ = piecesB.register(send: { a.handleOwn($0) }, isOpen: { true })
        let toBot = Own()
        let s = a.registerOwner(member: "bot-1", send: { toBot.add($0) }, isOpen: { true })

        check(a.take([ask(Array(ids.prefix(51)))], member: member, session: s).isEmpty, "limits: more than 50 logins: dropped")
        check(a.take([ask([])], member: member, session: s).isEmpty, "limits: no login: dropped")
        check(a.take([ask(["nope"])], member: member, session: s).isEmpty, "limits: none it has ask first: dropped")
        check(a.take([["id": "x", "logins": ["login-1"], "purpose": "delete"]], member: member, session: s).isEmpty,
              "limits: a purpose other than use or change: dropped")
        let one = ask(["login-1"]), two = ask(["login-2"])
        a.take([one], member: member, session: s)
        a.take([two], member: member, session: s)
        check(a.asks().map(\.id) == [two["id"] as! String], "limits: one open ask per bot: a new one replaces it")
        check(a.asks(now: Date().addingTimeInterval(LoginAsks.lifetime + 1)).isEmpty, "limits: an ask unanswered for 10 minutes leaves")
        for _ in 0..<10 { a.take([ask(["login-3"])], member: member, session: s) }
        check(a.take([ask(["login-4"])], member: member, session: s).isEmpty, "limits: 10 asks per bot an hour, the rest dropped")
        let long = ask(["login-5"], reason: String(repeating: "x", count: 300) + "\u{7}")
        let other = LoginAsks.Member(id: "bot-2", name: "Other", key: key, askFirst: member.askFirst)
        a.take([long], member: other, session: nil)
        check(a.asks().first { $0.memberId == "bot-2" }?.reason.count == LoginAsks.maxReason, "the reason: at most 200 characters")

        // The vault locks before an answer: the same ask, said again after the unlock, shows, and is counted and logged once.
        let c = LoginAsks(pieces: CodePieces())
        let lockLog = Log()
        c.onActivity { lockLog.add($0) }
        let waiting = ask(["login-7"])
        for _ in 0..<12 {
            c.take([waiting], member: member, session: nil)
            c.locked()
        }
        check(c.asks().isEmpty, "lock: the ask leaves")
        c.take([waiting], member: member, session: nil)
        check(c.asks().map(\.id) == [waiting["id"] as! String], "lock: still open after the unlock, it shows again")
        check(lockLog.kinds() == ["login_ask"], "lock: the ask is logged once, not at each unlock")
        c.locked()
        check(c.take([waiting], member: member, session: nil, now: Date().addingTimeInterval(LoginAsks.lifetime + 1)).isEmpty,
              "lock: past its 10 minutes it is not taken again")

        // Allow on A: B drops the ask and keeps the grant; End access on B ends it on A.
        let shared = ask(["login-6"])
        let sharedId = shared["id"] as! String
        a.take([shared], member: other, session: nil)
        b.take([shared], member: other, session: nil)
        let entry = EntryList.new(site: "login-6.example", username: "u", password: "pw6")
        var e6 = entry
        e6.id = "login-6"
        try a.allow(sharedId, ids: ["login-6"], minutes: 525_600, entries: [e6], memberKey: key)
        check(b.asks().isEmpty && b.grants(member: "bot-2").first?.ids == ["login-6"]
              && b.grants(member: "bot-2").first.map { $0.until.timeIntervalSinceNow > 365 * 86_400 - 60 } == true,
              "own devices: login_ask_done drops the ask there, which keeps the grant's ids and end")
        let s2 = b.registerOwner(member: "bot-2", send: { toBot.add($0) }, isOpen: { true })
        b.end(sharedId, name: "Other")
        check(a.grants(member: "bot-2").isEmpty && b.grants(member: "bot-2").isEmpty,
              "own devices: End access on one ends it on the other")
        check(toBot.sent("login_end").filter { $0["id"] as? String == sharedId }.count >= 1,
              "own devices: the member hears login_end from the devices it has sessions with")
        let late = Own()
        _ = a.registerOwner(member: "bot-2", send: { late.add($0) }, isOpen: { true })
        check(late.sent("login_end").map { $0["id"] as? String } == [sharedId],
              "own devices: the device that heard it sends it again on the bot's next session")
        b.unregisterOwner(s2)
        // No box ticked: Decline.
        let none = ask(["login-7"])
        a.take([none], member: other, session: s)
        check(try a.allow(none["id"] as! String, ids: [], minutes: 1_440, entries: [], memberKey: key) == nil
              && toBot.sent("login_declined").contains { $0["id"] as? String == none["id"] as? String }
              && !a.asks().contains { $0.id == none["id"] as? String }, "allow with no box ticked is Decline")

        // A login with a 2FA code: the prompt says so, and the codes of the next minutes go with the Allow.
        let otpBot = LoginAsks.Member(id: "bot-4", name: "Codes", key: key, askFirst: [
            AskFirstLogin(id: "otp-1", host: "otp.example", username: "ann", ownerCode: true, health: nil),
            AskFirstLogin(id: "plain-1", host: "admin.plain.example", username: "ann", ownerCode: false, health: nil)])
        let otpAsk = ask(["otp-1", "plain-1"])
        let otpId = otpAsk["id"] as! String
        let toOtpBot = Own()
        let s4 = a.registerOwner(member: "bot-4", send: { toOtpBot.add($0) }, isOpen: { true })
        a.take([otpAsk], member: otpBot, session: s4)
        b.take([otpAsk], member: otpBot, session: nil)
        let otpShown = a.asks().first { $0.memberId == "bot-4" }!
        check(otpShown.logins.map(\.rowTitle) == ["otp.example", "admin.plain.example"], "the prompt names each site whole")
        check(otpShown.logins.map(\.rowDetail) == ["ann · 2FA", "ann"]
              && LoginAsks.codesLine(otpShown, ticked: ["otp-1", "plain-1"]) != nil && LoginAsks.codesLine(otpShown, ticked: ["plain-1"]) == nil,
              "codes: the prompt says which login has a 2FA code, and that Allow covers it")
        var o1 = EntryList.new(site: "otp.example", username: "ann", password: "pw")
        o1.id = "otp-1"
        let secret = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "", account: "")
        o1.totp = secret
        var o2 = EntryList.new(site: "plain.example", username: "ann", password: "pw")
        o2.id = "plain-1"
        let at = Date()
        let og = try a.allow(otpId, ids: ["otp-1", "plain-1"], minutes: 10_080, entries: [o1, o2], memberKey: key, now: at)
        let sent = (toOtpBot.sent("login_grant").last?["codes"] as? [JSON]) ?? []
        let codes = (sent.first?["codes"] as? [String]) ?? []
        let secs = UInt64(at.timeIntervalSince1970)
        let first = try totpCode(totp: secret, unixSeconds: secs).code
        let second = try totpCode(totp: secret, unixSeconds: UInt64(sent.first?["until"] as? Int ?? 0)).code
        check(sent.count == 1 && sent.first?["id"] as? String == "otp-1" && codes.count >= 10
              && codes.first == first
              && codes[1] == second,
              "codes: the codes of the next five minutes go with the grant, for that login only")
        // Sent again on the bot's next session: with the time of that send, as the bot may have a wrong clock.
        a.take([otpAsk], member: otpBot, session: s4, now: at.addingTimeInterval(100))
        let grants = toOtpBot.sent("login_grant")
        check(grants.count == 2 && grants.first?["now"] as? Int == Int(secs) && grants.last?["now"] as? Int == Int(secs) + 100,
              "codes: each send of the grant says this device's time")
        check(og?.ids == ["otp-1", "plain-1"] && [a, b].allSatisfy { !$0.changing(member: "bot-4", login: "otp-1") },
              "codes: after those, a grant to use answers no code ask: the owner is asked")

        // A secret key: asked by id, shown by title and type, granted with its fields; the other device counts it as a key.
        let keyBot = LoginAsks.Member(id: "bot-3", name: "Keys", key: key, askFirst: [
            AskFirstLogin(id: "key-1", host: "", username: "", ownerCode: false, health: nil, kind: "secret", title: "OpenAI", keyType: "API key")])
        let keyAsk = ask(["key-1"])
        a.take([keyAsk], member: keyBot, session: nil)
        b.take([keyAsk], member: keyBot, session: nil)
        let shown = a.asks().first { $0.memberId == "bot-3" }
        check(shown.map(LoginAsks.title) == "Keys wants 1 secret key"
              && shown?.logins.first.map { "\($0.rowTitle) · \($0.rowDetail)" } == "OpenAI · API key",
              "a secret key: the ask says it by title and type")
        var k1 = EntryList.new(site: "", username: "", password: "")
        k1.id = "key-1"
        k1.item = Item(kind: "secret", title: "OpenAI", fields: ["type": "API key", "secret": "sk-zz9"], folder: "")
        let kg = try a.allow(keyAsk["id"] as! String, ids: ["key-1"], minutes: 1_440, entries: [k1], memberKey: key)
        check(kg?.keys == 1 && kg.map(LoginAsks.line)?.hasPrefix("Using 1 secret key until") == true
              && b.grants(member: "bot-3").first?.keys == 1,
              "a secret key: the grant counts it as a key, on the owner's other device too")
        let sealedKey = toBot.sent("login_grant").last { $0["id"] as? String == keyAsk["id"] as? String }
        check(sealedKey == nil || !(sealedKey.map { "\($0)" }?.contains("sk-zz9") ?? false), "a secret key: sealed, never in the clear on the wire")
    }
}
