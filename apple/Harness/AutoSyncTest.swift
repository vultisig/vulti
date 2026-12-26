// Automatic sync (docs/APP-PROTOCOL.md "Automatic sync (no QR)"), with the
// real engines: hosts listen on loopback and guests connect to them
// directly. Bonjour advertising and browsing is tried once on its own
// (whether it works inside one process depends on the machine).
import CryptoKit
import Foundation
import Network

enum AutoSyncTest {
    /// What a guest reported, in order.
    final class Events: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [AutoSyncGuest.Event] = []
        func add(_ e: AutoSyncGuest.Event) { lock.withLock { all.append(e) } }
        var seen: [AutoSyncGuest.Event] { lock.withLock { all } }
        func count(_ e: AutoSyncGuest.Event) -> Int { seen.filter { $0 == e }.count }
    }

    static func host(_ d: UnlockedDevice, _ owner: Device, timing: Link.Timing = Link.Timing()) async throws -> (AutoSyncHost, NWEndpoint) {
        let h = try AutoSyncHost(device: d, identity: owner.identity, from: owner.name, advertise: false,
                                 loopbackOnly: true, timing: timing)
        let p = try await h.start()
        return (h, ep(p))
    }

    static func guest(_ d: Device, unlocked: UnlockedDevice? = nil, timing: Link.Timing = Link.Timing(),
                      yield: TimeInterval = 3) -> (AutoSyncGuest, Events) {
        let events = Events()
        let key = try! d.key.publicKey()
        let g = AutoSyncGuest(timing: timing, yield: yield, context: {
            AutoSyncContext(identity: d.identity, name: d.name, main: d.store.main, ownKey: key, unlocked: unlocked,
                            memberBlobs: d.store.memberBlobs)
        }, events: { events.add($0) })
        return (g, events)
    }

    /// Devices' own `CodePieces`, wired as their sessions would be: what
    /// one sends goes, through the wire format, to each other open one.
    final class CodeNet: @unchecked Sendable {
        private let lock = NSLock()
        private(set) var nodes: [UInt8: CodePieces] = [:]
        /// Each device's own `CodeAsks` over its `CodePieces`.
        private(set) var asks: [UInt8: CodeAsks] = [:]
        private var up: Set<UInt8> = []
        private var arrivals: [UInt8: [CodePieces.Piece]] = [:]
        private var tokens: [UInt8: [UInt8: UUID]] = [:]
        private var sentMessages: [JSON] = []

        init(_ ids: [UInt8], roster: Bool = true) {
            let all = Set(ids)
            for id in ids {
                let n = CodePieces()
                if roster { n.useRoster { (id, all) } }
                n.onArrived { [weak self] p in self?.lock.withLock { self?.arrivals[id, default: []].append(p) } }
                nodes[id] = n
                asks[id] = CodeAsks(pieces: n)
                up.insert(id)
            }
            for a in ids {
                for b in ids where b != a {
                    tokens[a, default: [:]][b] = nodes[a]!.register(
                        send: { [weak self] m in self?.deliver(from: a, to: b, m) },
                        isOpen: { [weak self] in self?.lock.withLock { self?.up.contains(a) == true && self?.up.contains(b) == true } ?? false })
                }
            }
        }

        subscript(_ id: UInt8) -> CodePieces { nodes[id]! }
        func arrived(_ id: UInt8) -> [CodePieces.Piece] { lock.withLock { arrivals[id] ?? [] } }
        var sent: [JSON] { lock.withLock { sentMessages } }
        func set(_ id: UInt8, up isUp: Bool) { _ = lock.withLock { isUp ? up.insert(id).inserted : (up.remove(id) != nil) } }
        /// A session between `a` and `b` starts: each sends what waits.
        func open(_ a: UInt8, _ b: UInt8) {
            nodes[a]!.opened(tokens[a]![b]!)
            nodes[b]!.opened(tokens[b]![a]!)
        }

        private func deliver(from a: UInt8, to b: UInt8, _ m: JSON) {
            guard let w = try? Wire.json(m), let m = try? Wire.parse(w) else { return }
            // A cut session carries nothing, a reply on it included.
            guard lock.withLock({ up.contains(a) && up.contains(b) }) else { return }
            lock.withLock { sentMessages.append(m) }
            nodes[b]!.handle(m) { [weak self] r in self?.deliver(from: b, to: a, r) }
        }
    }

    /// A member's session with one owner device, in memory, through the
    /// wire format: the member's `CodeAsks` on one side, the owner device's
    /// on the other.
    final class AskPipe: @unchecked Sendable {
        let member: CodeAsks, owner: CodeAsks
        let memberId: String, name: String
        let allowed: @Sendable (String, String) -> Bool
        private let lock = NSLock()
        private var open = true
        private var log: [JSON] = []
        private let mt = Box<UUID>(), ot = Box<UUID>()

        init(member: CodeAsks, owner: CodeAsks, memberId: String = "member-1", name: String = "Mia",
             allowed: @escaping @Sendable (String, String) -> Bool) {
            self.member = member; self.owner = owner; self.memberId = memberId; self.name = name; self.allowed = allowed
            let isOpen: @Sendable () -> Bool = { [weak self] in self?.lock.withLock { self?.open } ?? false }
            mt.value = member.registerMember(send: { [weak self] m in
                guard let self, let m = self.wire(m) else { return }
                self.owner.ownerReceived(m, session: self.ot.value!, member: self.memberId, name: self.name, allowed: self.allowed)
            }, isOpen: isOpen)
            ot.value = owner.registerOwner(member: memberId, send: { [weak self] m in
                guard let self, let m = self.wire(m) else { return }
                self.member.memberReceived(m, from: self.mt.value!)
            }, isOpen: isOpen)
        }

        private func wire(_ m: JSON) -> JSON? {
            guard let w = try? Wire.json(m), let m = try? Wire.parse(w) else { return nil }
            lock.withLock { log.append(m) }
            return m
        }

        /// The member's `share_hello` with its open asks: what the owner took.
        @discardableResult func hello() -> [String] {
            guard let m = wire(["t": "share_hello", "asks": member.openAsks()]) else { return [] }
            return owner.take(m["asks"], member: memberId, name: name, session: ot.value!, allowed: allowed)
        }

        func close() {
            lock.withLock { open = false }
            member.unregisterMember(mt.value!)
            owner.unregisterOwner(ot.value!)
        }

        func sent(_ t: String) -> [JSON] { lock.withLock { log.filter { $0["t"] as? String == t } } }
        var ownerToken: UUID { ot.value! }
    }

    /// A member asking for a code (SPEC.md 6.30), in memory: an unlocked
    /// owner device gives it, or declines; the limits; the answer leaving
    /// the other devices; `next` near a period's end.
    /// A member's ask passed on (`code_ask_fwd`): the member reaches only
    /// device 1; device 2 shows the ask at once, device 3 (away) when it
    /// comes back, and its Send code reaches the member through device 1.
    static func passedOn() async throws {
        print("-- a member's ask passed on to the owner's other devices")
        let code = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "otto")
        let net = CodeNet([1, 2, 3])
        let shared: @Sendable (String, String) -> Bool = { h, u in h == "ask.example" && u == "otto" }
        for id in [UInt8(1), 2, 3] { net.asks[id]!.allowForwarded { h, u, _ in shared(h, u) } }
        net.set(3, up: false)
        let member = CodeAsks(pieces: CodePieces())
        let to1 = AskPipe(member: member, owner: net.asks[1]!, allowed: shared)
        let id = member.ask(host: "ask.example", username: "otto")
        let fwd = net.sent.first { $0["t"] as? String == "code_ask_fwd" }
        check(fwd?["id"] as? String == id && fwd?["host"] as? String == "ask.example" && fwd?["username"] as? String == "otto"
              && fwd?["member"] as? String == "Mia" && ((fwd?["left"] as? NSNumber)?.intValue ?? 0) > 100,
              "passed on: device 1 sends code_ask_fwd {id, host, username, member, left}")
        check(net.asks[2]!.asks().map(\.id) == [id] && net.asks[2]!.asks()[0].member == "Mia" && net.asks[3]!.asks().isEmpty,
              "passed on: device 2 shows \"Mia asks for the 2FA code\"; device 3, away, not yet")
        net.set(3, up: true)
        net.open(1, 3)
        check(net.asks[3]!.asks().map(\.id) == [id], "passed on: device 3 shows it when it next connects")
        let now = Date()
        check(net.asks[3]!.give(id, totp: code, now: now), "passed on: Send code on device 3")
        let want = try totpCode(totp: code, unixSeconds: UInt64(now.timeIntervalSince1970))
        check(member.status(id)?.state == .given && member.status(id)?.code == want.code && to1.sent("code_give").count == 1,
              "passed on: the code reaches the member through device 1, which holds its session")
        check(net.asks[1]!.asks().isEmpty && net.asks[2]!.asks().isEmpty, "passed on: and the ask leaves every device")
        // Passed on again once answered: nothing.
        net.open(1, 2)
        check(net.asks[2]!.asks().isEmpty, "passed on: an answered ask is not passed on again")

        // The member gives up (or another device answered it): code_ask_end leaves the passed-on copies too.
        let id2 = member.ask(host: "ask.example", username: "otto")
        check(net.asks[2]!.asks().map(\.id) == [id2], "passed on: a second ask, on device 2")
        net.asks[1]!.ownerReceived(["t": "code_ask_end", "id": id2], session: to1.ownerToken, member: "member-1", name: "Mia", allowed: shared)
        check(net.asks[2]!.asks().isEmpty && net.asks[3]!.asks().isEmpty, "passed on: ended by the member, it leaves the other devices")

        // A device that does not share that login with a code ignores it.
        let strict = CodeNet([1, 2])
        strict.asks[1]!.allowForwarded { h, u, _ in shared(h, u) }
        strict.asks[2]!.allowForwarded { _, _, _ in false }
        let m2 = CodeAsks(pieces: CodePieces())
        let p2 = AskPipe(member: m2, owner: strict.asks[1]!, allowed: shared)
        _ = m2.ask(host: "ask.example", username: "otto")
        check(strict.asks[1]!.asks().count == 1 && strict.asks[2]!.asks().isEmpty,
              "passed on: a device that does not list the login as shared with a code shows nothing")
        to1.close(); p2.close()

        // Declined on a device that had the ask only from device 1, before the member itself comes there.
        let late = CodeNet([1, 2, 3])
        late.asks[1]!.allowForwarded { h, u, _ in shared(h, u) }; late.asks[2]!.allowForwarded { h, u, _ in shared(h, u) }
        for (n, what) in [(UInt8(2), "device 2, which declined it"), (3, "device 3, which only heard it was declined")] {
            let m3 = CodeAsks(pieces: CodePieces())
            late.set(1, up: true)
            let first = AskPipe(member: m3, owner: late.asks[1]!, memberId: "member-\(n)", allowed: shared)
            let ask = m3.ask(host: "ask.example", username: "otto")
            first.close()
            late.set(1, up: false)
            check(late.asks[2]!.asks().map(\.id) == [ask] && late.asks[3]!.asks().isEmpty, "passed on: device 2 has the ask from device 1 only")
            late.asks[2]!.decline(ask)
            check(m3.status(ask)?.state == .asking, "passed on: the member, away, has not heard the decline")
            let then = AskPipe(member: m3, owner: late.asks[n]!, memberId: "member-\(n)", allowed: shared)
            then.hello()
            check(m3.status(ask)?.state == .declined, "passed on: it hears the decline when it reaches \(what)")
            let stray = AskPipe(member: m3, owner: late.asks[n]!, memberId: "member-9", name: "Eve", allowed: shared)
            late.asks[n]!.take([["id": ask, "host": "ask.example", "username": "otto"]], member: "member-9", name: "Eve", session: stray.ownerToken, allowed: shared)
            check(stray.sent("code_declined").isEmpty && late.asks[n]!.asks().isEmpty, "passed on: another member hears nothing")
            then.close(); stray.close()
        }

        // A code sent on device 2 before the member came there: only for that login, and only while it is shared with that member.
        let both: @Sendable (String, String) -> Bool = { h, u in (h == "ask.example" || h == "twin.example") && u == "otto" }
        let m4 = CodeAsks(pieces: CodePieces())
        late.set(1, up: true)
        let via1 = AskPipe(member: m4, owner: late.asks[1]!, memberId: "member-4", allowed: shared)
        let ask4 = m4.ask(host: "ask.example", username: "otto")
        via1.close()
        late.set(1, up: false)
        check(late.asks[2]!.give(ask4, totp: code), "passed on: device 2 sends the code while the member is away")
        let unshared = AskPipe(member: m4, owner: late.asks[2]!, memberId: "member-4", allowed: { _, _ in false })
        unshared.hello()
        check(unshared.sent("code_give").isEmpty && m4.status(ask4)?.state == .asking, "passed on: with the share gone, the member does not get the code")
        unshared.close()
        let twin = AskPipe(member: m4, owner: late.asks[2]!, memberId: "member-4", allowed: both)
        late.asks[2]!.take([["id": ask4, "host": "twin.example", "username": "otto"]], member: "member-4", name: "Mia", session: twin.ownerToken, allowed: both)
        check(twin.sent("code_give").isEmpty, "passed on: the same id for another login does not get the code")
        twin.hello()
        check(twin.sent("code_give").count == 1 && m4.status(ask4)?.state == .given, "passed on: the member that asked does, while it has the share")
        twin.close()
    }

    /// A bot asks for the code of a login saved on a subdomain, with the same
    /// username on another subdomain of the site, and on one not shared:
    /// device 1 is unlocked, 2 and 3 are locked. Its own login's code goes.
    static func subdomainAsks() throws {
        print("-- a member's ask for a login on a subdomain")
        func login(_ id: String, _ host: String, _ secret: String, user: String = "otto") throws -> Entry {
            var e = EntryList.new(site: host, username: user, password: "pw")
            e.id = id
            e.totp = try totpFromSecret(secret: secret, issuer: "", account: "")
            return e
        }
        func vault(_ entries: [Entry], shared: [String]) -> VaultContents {
            VaultContents(entries: entries, pending: [], accepted: 0, dropped: 0,
                          shared: SharedState(all: false, ids: shared, members: [], createdAt: 1, updatedAt: 1))
        }
        let accounts = try login("a", "accounts.google.com", "JBSWY3DPEHPK3PXP"), admin = try login("b", "admin.google.com", "GEZDGNBVGY3TQOJQ")
        let hidden = try login("c", "mail.google.com", "GEZDGNBVGY3TQOJQ")
        let c = vault([accounts, admin, hidden], shared: ["a", "b"])
        let known = Set(CodeAsks.codeLogins(c))
        let unlocked: @Sendable (String, String) -> Bool = { h, u in CodeAsks.sharedWithCode(c, host: h, username: u, member: "bot-1") }
        let locked: @Sendable (String, String) -> Bool = { h, u in CodeAsks.isKnown(known, host: h, username: u) }

        let net = CodeNet([1, 2, 3])
        for id in [UInt8(2), 3] { net.asks[id]!.allowForwarded { h, u, _ in locked(h, u) } }
        let member = CodeAsks(pieces: CodePieces())
        let pipe = AskPipe(member: member, owner: net.asks[1]!, memberId: "bot-1", name: "Bot", allowed: unlocked)
        // As vulti-agent sends it: the login's own host.
        func ask(_ id: String, _ host: String, on n: UInt8 = 1, allowed: @escaping (String, String) -> Bool) {
            net.asks[n]!.ownerReceived(["t": "code_ask", "id": id, "host": host, "username": "otto"], session: pipe.ownerToken,
                                       member: "bot-1", name: "Bot", allowed: allowed)
        }
        for (id, e) in [("ask-b", admin), ("ask-a", accounts)] {
            ask(id, e.host, allowed: unlocked)
            check([UInt8(1), 2, 3].allSatisfy { net.asks[$0]!.asks().map(\.host) == [e.host] },
                  "subdomains: every device, locked ones by the passed-on ask, asks about \(e.host)")
            let p = net.asks[1]!.asks().first
            let found = p.flatMap { CodeAsks.login(c, host: $0.host, username: $0.username, member: $0.memberId) }
            check(found?.id == e.id, "subdomains: Send code, unlocked, finds \(e.host)'s own login")
            // A locked device sends its piece: another one's ask is still for that host.
            var piece = e.totp!
            piece.piece = 2
            check(net.asks[2]!.sendPiece(id, piece: piece) && net.asks[3]!.asks().first.map { $0.host == e.host && $0.theirs == piece } == true,
                  "subdomains: a locked device's piece joins the ask for \(e.host)")
            check(net.asks[1]!.give(id, totp: e.totp!) && pipe.sent("code_give").last?["id"] as? String == id
                  && net.asks[2]!.asks().isEmpty && net.asks[3]!.asks().isEmpty, "subdomains: the bot gets the code, and the ask leaves")
        }
        ask("ask-c", hidden.host, allowed: unlocked)
        ask("ask-d", hidden.host, on: 2, allowed: locked)
        check(net.asks.values.allSatisfy { $0.asks().isEmpty }, "subdomains: a share of the others does not cover one that is not shared, unlocked or locked")
        // A person's Get names the site only.
        ask("ask-e", "google.com", allowed: unlocked)
        ask("ask-f", "google.com", on: 2, allowed: locked)
        check(net.asks.values.allSatisfy { $0.asks().isEmpty }, "subdomains: the site alone, which could be either, is not guessed")
        let one = vault([accounts, hidden], shared: ["a"]), oneKnown = Set(CodeAsks.codeLogins(one))
        check(CodeAsks.login(one, host: "google.com", username: "otto", member: "")?.id == "a" && CodeAsks.isKnown(oneKnown, host: "google.com", username: "otto")
              && !CodeAsks.isKnown(oneKnown, host: "admin.google.com", username: "otto") && !CodeAsks.isKnown(oneKnown, host: "google.com", username: "nat"),
              "subdomains: with one shared login on the site, the site alone finds it")
        // Hosts where each subdomain is someone else's.
        let pages = vault([try login("p", "alice.github.io", "JBSWY3DPEHPK3PXP")], shared: ["p"]), pagesKnown = Set(CodeAsks.codeLogins(pages))
        check(["bob.github.io", "github.io"].allSatisfy {
            CodeAsks.login(pages, host: $0, username: "otto", member: "") == nil && !CodeAsks.isKnown(pagesKnown, host: $0, username: "otto")
        } && CodeAsks.isKnown(pagesKnown, host: "alice.github.io", username: "otto"), "subdomains: alice.github.io's share is not bob.github.io's")
        pipe.close()
    }

    static func asks() async throws {
        print("-- a member asking for a code")
        let code = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "otto")
        let net = CodeNet([1, 2])
        let member = CodeAsks(pieces: CodePieces())
        let given = Box<[String]>()
        given.value = []
        for id in [UInt8(1), 2] {
            net.asks[id]!.onGiven { site, m, _ in given.value = (given.value ?? []) + ["\(id) \(site) \(m)"] }
        }
        let shared: @Sendable (String, String) -> Bool = { h, u in h == "ask.example" && (u == "otto" || u.hasPrefix("rate")) }
        let to1 = AskPipe(member: member, owner: net.asks[1]!, allowed: shared)
        let to2 = AskPipe(member: member, owner: net.asks[2]!, allowed: shared)
        let dialed = Box<Int>()
        dialed.value = 0
        member.onAsk { dialed.value = (dialed.value ?? 0) + 1 }

        // The ask: code_ask on the open sessions, and the owner device shows it.
        let id = member.ask(host: "https://ask.example/login", username: "otto")
        check(member.status(id)?.state == .asking && dialed.value == 1, "ask: the member's ask is open, and it dials its owner devices")
        check(member.ask(host: "ask.example", username: "otto") == id, "ask: the same login again while open: the same ask")
        let sent = to1.sent("code_ask").first
        check(sent?["id"] as? String == id && sent?["host"] as? String == "ask.example" && sent?["username"] as? String == "otto"
              && sent?["agent"] == nil, "ask: code_ask {t,id,host,username} on each open owner session")
        let waiting = net.asks[1]!.asks()
        check(waiting.count == 1 && waiting[0].member == "Mia" && waiting[0].host == "ask.example" && net.asks[2]!.asks().count == 1,
              "ask: every owner device the member reaches shows \"Mia asks for the 2FA code\"")
        check(member.openAsks().count == 1 && member.openAsks()[0]["id"] as? String == id,
              "ask: it goes in share_hello's asks while open")

        // Send code on the unlocked device 1.
        let now = Date()
        check(net.asks[1]!.give(id, totp: code, now: now), "give: Send code on an unlocked device")
        let want = try totpCode(totp: code, unixSeconds: UInt64(now.timeIntervalSince1970))
        let gave = to1.sent("code_give").first
        let st = member.status(id)
        check(gave?["code"] as? String == want.code && (gave?["until"] as? NSNumber)?.intValue == Int(now.timeIntervalSince1970) + Int(want.secondsRemaining)
              && (gave?["period"] as? NSNumber)?.intValue == 30 && gave?["secret"] == nil,
              "give: code_give {id, code, until, period}, never the secret")
        check(st?.state == .given && st?.code == want.code && (st?.remaining ?? 0) > 0, "give: the member has the code and its seconds left")
        check(given.value == ["1 ask.example Mia"], "give: the device that made the code records code_given (site, member)")
        let done = net.sent.first { $0["t"] as? String == "code_ask_done" && $0["code"] != nil }
        check(done?["id"] as? String == id && done?["code"] as? String == want.code, "give: code_ask_done goes to the vault's other devices")
        check(net.asks[1]!.asks().isEmpty && net.asks[2]!.asks().isEmpty, "give: answered on one device, the ask leaves the others")
        check(to2.sent("code_ask_end").first?["id"] as? String == id, "give: the member sends code_ask_end on its other owner session")
        check(to2.sent("code_give").count <= 1 && member.status(id)?.code == want.code, "give: a second answer changes nothing")
        check(member.openAsks().isEmpty, "give: an answered ask is not sent again")

        // Decline.
        let id2 = member.ask(host: "ask.example", username: "otto")
        check(id2 != id && net.asks[2]!.asks().count == 1, "decline: a new ask after the answer")
        net.asks[2]!.decline(id2)
        check(member.status(id2)?.state == .declined && to2.sent("code_declined").first?["id"] as? String == id2,
              "decline: code_declined to the member")
        check(net.sent.contains { $0["t"] as? String == "code_ask_done" && $0["id"] as? String == id2 && $0["declined"] as? Bool == true }
              && net.asks[1]!.asks().isEmpty, "decline: code_ask_done declined to the other devices, and the ask leaves them")
        check(given.value?.count == 1, "decline: nothing in the activity log")
        // The member was away when it was declined: asking again on a new session, it hears the answer again; another member does not.
        let back = Box<[JSON]>(), stray = Box<[JSON]>()
        back.value = []; stray.value = []
        let again = net.asks[2]!.registerOwner(member: "member-1", send: { m in back.value = (back.value ?? []) + [m] }, isOpen: { true })
        let other = net.asks[2]!.registerOwner(member: "member-9", send: { m in stray.value = (stray.value ?? []) + [m] }, isOpen: { true })
        net.asks[2]!.take([["id": id2, "host": "ask.example", "username": "otto"]], member: "member-1", name: "Mia", session: again, allowed: shared)
        net.asks[2]!.take([["id": id2, "host": "ask.example", "username": "otto"]], member: "member-9", name: "Eve", session: other, allowed: shared)
        check(back.value?.count == 1 && back.value?.first?["t"] as? String == "code_declined" && back.value?.first?["id"] as? String == id2
              && stray.value?.isEmpty == true && net.asks[2]!.asks().isEmpty,
              "decline: asked again on a new session, the member hears the decline again; another member hears nothing")
        net.asks[2]!.unregisterOwner(again); net.asks[2]!.unregisterOwner(other)

        // What an owner device drops.
        let before = net.asks[1]!.asks().count
        member.ask(host: "other.example", username: "otto")
        check(net.asks[1]!.asks().count == before, "drop: a login not shared with a code gets no ask and no answer")
        let stranger = CodeAsks(pieces: CodePieces())
        let rate = AskPipe(member: stranger, owner: net.asks[1]!, memberId: "member-2", name: "Rae", allowed: shared)
        for i in 0..<12 { stranger.ask(host: "ask.example", username: "rate\(i)") }
        check(net.asks[1]!.asks().filter { $0.memberId == "member-2" }.count == CodeAsks.perHour,
              "limits: 10 asks per member an hour, the rest dropped")
        check(rate.sent("code_ask").count == 12 && rate.sent("code_give").isEmpty && rate.sent("code_declined").isEmpty,
              "limits: dropped with no answer")
        let dup = net.asks[1]!.take([["id": UUID().uuidString, "host": "ask.example", "username": "otto"],
                                     ["id": UUID().uuidString, "host": "ask.example", "username": "otto"]],
                                    member: "member-3", name: "Tom", session: nil, allowed: shared)
        check(dup.count == 1, "limits: one open ask per member and login")
        check(net.asks[1]!.asks(now: Date().addingTimeInterval(CodeAsks.lifetime + 1)).isEmpty,
              "an ask unanswered for 2 minutes leaves")
        let old = member.ask(host: "ask.example", username: "late")
        check(member.status(old, now: Date().addingTimeInterval(CodeAsks.lifetime + 1))?.state == .noAnswer,
              "the member: no answer in 2 minutes")
        rate.close()

        // Send code always gives the current code, the end of its period, and the next period's code.
        let current = try totpCode(totp: code, unixSeconds: 1_000_000_031).code
        let following = try totpCode(totp: code, unixSeconds: 1_000_000_050).code
        let early = CodeAsks.answer(code, now: Date(timeIntervalSince1970: 1_000_000_031))!
        let late = CodeAsks.answer(code, now: Date(timeIntervalSince1970: 1_000_000_047))!
        check(early["code"] as? String == current && (early["until"] as? Int) == 1_000_000_050 && early["next"] as? String == following,
              "send: the current code, its period's end and the next code, with 19 s left")
        check(late["code"] as? String == current && late["until"] as? Int == 1_000_000_050 && late["next"] as? String == following,
              "send: the same with 3 s left")
        let id3 = member.ask(host: "ask.example", username: "otto")
        _ = to1.hello()
        let at = Date(timeIntervalSince1970: 1_000_000_047)
        check(member.memberReceived(["t": "code_give", "id": id3, "code": current, "until": 1_000_000_050,
                                     "next": following, "period": 30], now: at), "next: taken")
        check(member.status(id3, now: Date(timeIntervalSince1970: 1_000_000_049))?.code == current
              && member.status(id3, now: Date(timeIntervalSince1970: 1_000_000_049))?.next == following
              && member.status(id3, now: Date(timeIntervalSince1970: 1_000_000_055))?.code == following
              && member.status(id3, now: Date(timeIntervalSince1970: 1_000_000_055))?.next == nil
              && member.status(id3, now: Date(timeIntervalSince1970: 1_000_000_081))?.state == .expired,
              "next: shown until the next period's end, then expired")
        check(!member.memberReceived(["t": "code_piece"]) && member.memberReceived(["t": "code_give", "id": "nope", "code": "12"]),
              "member: other messages are not its; a malformed answer is dropped")

        // The roster copy's list of shared logins with a code.
        check(CodeAsks.loginHash(host: "ask.example", username: "otto")
              == Wire.hex(Data(SHA256.hash(data: Data("ask.example\u{0}otto".utf8)))),
              "codeLogins: hex SHA-256 of host, NUL, username")
        to1.close(); to2.close()
        try await bridge()
    }

    /// The browser extension's `code-ask` and `code-ask-status` (SPEC.md 8.4).
    static func bridge() async throws {
        struct NoActions: BrowserActions {
            func query(host: String) async -> Result<[Credential], BrowserFailure> { .success([]) }
            func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> { .success(false) }
        }
        let a = NoActions()
        let refused = await BrowserRequests.handle(["type": "code-ask", "host": "bridge.example", "username": "bo"], a)
        check(refused["ok"] as? Bool == false && refused["error"] is String,
              "bridge: code-ask for a login no query gave with ownerCode fails")
        CodeAsks.shared.noteAskable(host: "https://bridge.example/", username: "bo")
        let r = await BrowserRequests.handle(["type": "code-ask", "host": "bridge.example", "username": "bo"], a)
        let id = r["id"] as? String ?? ""
        check(r["ok"] as? Bool == true && !id.isEmpty, "bridge: code-ask -> {ok, id}")
        let asking = await BrowserRequests.handle(["type": "code-ask-status", "id": id], a)
        check(asking["ok"] as? Bool == true && asking["state"] as? String == "asking" && asking["code"] == nil,
              "bridge: code-ask-status: asking")
        let until = Int(Date().timeIntervalSince1970) + 20
        CodeAsks.shared.memberReceived(["t": "code_give", "id": id, "code": "123456", "until": until, "period": 30])
        let gave = await BrowserRequests.handle(["type": "code-ask-status", "id": id], a)
        check(gave["state"] as? String == "given" && gave["code"] as? String == "123456"
              && ((gave["remaining"] as? Int) ?? 0) >= 18, "bridge: code-ask-status: given, with the code and its seconds left")
        check(BrowserRequests.status(CodeAsks.Status(state: .noAnswer, code: nil, remaining: nil, host: "", username: ""))["state"] as? String == "ended"
              && BrowserRequests.status(CodeAsks.Status(state: .expired, code: nil, remaining: nil, host: "", username: ""))["state"] as? String == "ended"
              && BrowserRequests.status(CodeAsks.Status(state: .declined, code: nil, remaining: nil, host: "", username: ""))["state"] as? String == "declined",
              "bridge: no answer or run out: ended; declined")
        let unknown = await BrowserRequests.handle(["type": "code-ask-status", "id": "nope"], a)
        check(unknown["ok"] as? Bool == false, "bridge: an unknown ask fails")
    }

    /// A locked owner's Send code: its piece goes to another device of the
    /// vault with the ask, whose Send code joins the two; the device holding
    /// the member's session gives it the code from `code_ask_done`.
    static func askPieces(_ a: Totp, _ b: Totp, whole: Totp) {
        print("-- a member asking for a code: two locked devices")
        let net = CodeNet([1, 3])
        let member = CodeAsks(pieces: CodePieces())
        let given = Box<[String]>()
        given.value = []
        for id in [UInt8(1), 3] { net.asks[id]!.onGiven { site, m, _ in given.value = (given.value ?? []) + ["\(id) \(site) \(m)"] } }
        let pipe = AskPipe(member: member, owner: net.asks[3]!, allowed: { h, u in h == "auto-code.example" && u == "otto" })
        let id = member.ask(host: "auto-code.example", username: "otto")
        check(net.asks[3]!.asks().count == 1 && net.asks[1]!.asks().isEmpty, "locked: the ask reaches the device the member reached")
        check(net.asks[3]!.sendPiece(id, piece: b), "locked: Send code sends this device's piece to the vault's other device")
        let piece = net.sent.first { $0["t"] as? String == "code_piece" }
        let ask = piece?["ask"] as? JSON
        check(ask?["id"] as? String == id && ask?["member"] as? String == "Mia" && ask?["agent"] == nil,
              "locked: code_piece carries \"ask\":{id, member}")
        check(net.asks[3]!.asks().first?.pieceSent == true && member.status(id)?.state == .asking,
              "locked: one device alone gives no code")
        let other = net.asks[1]!.asks()
        check(other.count == 1 && other[0].theirs == b && other[0].member == "Mia" && net.arrived(1).isEmpty,
              "locked: the other device shows \"Send Mia the 2FA code?\", not a plain Show code")
        let joined = try? totpJoin(mine: a, theirs: other[0].theirs!)
        check(joined.map { net.asks[1]!.give(id, totp: $0) } == true, "locked: its Send code joins the two pieces")
        let want = try? totpCode(totp: whole, unixSeconds: UInt64(Date().timeIntervalSince1970)).code
        check(member.status(id)?.state == .given && member.status(id)?.code == want,
              "locked: the device holding the member's session gives it the code (code_ask_done -> code_give)")
        check(given.value == ["1 auto-code.example Mia"], "locked: the device that made the code records code_given")
        check(net.asks[3]!.asks().isEmpty && net.asks[1]!.asks().isEmpty, "locked: the ask leaves both devices")
        check(net[3].unacked == 0, "locked: the piece is acknowledged once used")
        pipe.close()
    }

    /// Codes need two devices (SPEC.md 6.23): a piece is sent until every
    /// other device of the roster has shown it; and the AutoFill
    /// extension's handoff through the shared container.
    /// What `CodePieces.onScanAsk` gave a device, in order.
    final class ScanAsksSeen: @unchecked Sendable {
        private let lock = NSLock()
        private var asks: [CodePieces.ScanAsk] = []
        private var ends: [String] = []
        func ask(_ a: CodePieces.ScanAsk) { lock.withLock { asks.append(a) } }
        func end(_ id: String) { lock.withLock { ends.append(id) } }
        var asked: [CodePieces.ScanAsk] { lock.withLock { asks } }
        var ended: [String] { lock.withLock { ends } }
    }

    /// A device showing a code the others scan asks them to open their
    /// scanners (`scan_ask`), and says when it is no longer shown
    /// (`scan_ask_end`): each id is taken once, sent again with what it has
    /// left to a device that comes back, and not sent after its end.
    static func scanAsks() {
        print("-- automatic sync: asks to scan")
        let net = CodeNet([1, 2, 3])
        let seen: [UInt8: ScanAsksSeen] = [1: ScanAsksSeen(), 2: ScanAsksSeen(), 3: ScanAsksSeen()]
        for (d, s) in seen { net[d].onScanAsk({ s.ask($0) }, end: { s.end($0) }) }
        net.set(3, up: false)
        let id = net[1].askScan(for: "export", by: "Mac")
        let first = seen[2]!.asked
        check(first.count == 1 && first.first == CodePieces.ScanAsk(id: id, what: "export", by: "Mac", left: 120)
              && seen[3]!.asked.isEmpty && seen[1]!.asked.isEmpty,
              "scan ask: reaches the open device once, with what, who and the seconds left ({t, id, for, by, left})")
        net.open(1, 2)
        check(seen[2]!.asked.count == 1, "scan ask: sent again on a session that opens, the same id is not taken twice")
        net.set(3, up: true)
        net.open(1, 3)
        check(seen[3]!.asked.count == 1 && seen[3]!.asked.first?.id == id && (seen[3]!.asked.first?.left ?? 0) <= 120,
              "scan ask: a device back later gets it, with what it has left")
        net[2].handle(["t": "scan_ask", "id": "late", "for": "unlock", "by": "Mac", "left": 1]) { _ in }
        net[2].handle(["t": "scan_ask", "id": "odd", "for": "share", "by": "Mac", "left": 60]) { _ in }
        check(seen[2]!.asked.count == 1, "scan ask: one with a second or less left, or for anything else, is ignored")
        net[1].endScanAsk(id)
        check(seen[2]!.ended == [id] && seen[3]!.ended == [id] && net[1].scanAsksOpen == 0,
              "scan ask: its end reaches every open device (scan_ask_end)")
        let before = net.sent.filter { $0["t"] as? String == "scan_ask" }.count
        net.open(1, 2)
        check(net.sent.filter { $0["t"] as? String == "scan_ask" }.count == before, "scan ask: once ended, not sent again")
        // An ask still on its way by a slower path when its end came.
        net[2].handle(["t": "scan_ask_end", "id": "slow"]) { _ in }
        net[2].handle(["t": "scan_ask", "id": "slow", "for": "unlock", "by": "Mac", "left": 100]) { _ in }
        check(seen[2]!.asked.count == 1 && seen[2]!.ended.contains("slow"), "scan ask: one that comes after its end is not taken")
    }

    /// Scan-only connections (`ScanDial`): an ask to scan reaches a device
    /// that has no session with the asker, locked (`lockedHost`, the
    /// Android) or unlocked (`unlockedHost`, the Mac), and so does its end;
    /// a member's is not taken. The ask's own dials: each host once per
    /// message, and a host that appears later while the ask is open.
    static func scanOnly(lockedHost: NWEndpoint, unlockedHost: NWEndpoint, member: Device, owner: UnlockedDevice) async throws {
        print("-- automatic sync: asks to scan by a scan-only connection")
        let seen = ScanAsksSeen()
        CodePieces.shared.onScanAsk({ seen.ask($0) }, end: { seen.end($0) })
        defer { CodePieces.shared.onScanAsk({ _ in }, end: { _ in }) }
        func ask(_ id: String) -> JSON { ["t": "scan_ask", "id": id, "for": "export", "by": "Dialler", "left": 100] }
        func dial(_ m: JSON, _ to: NWEndpoint, _ d: Device, pinned: [Data]? = nil) async -> Bool {
            await ScanDial.send(m, over: FramedConnection(endpoint: to), identity: d.identity,
                                pinned: pinned ?? ScanDial.peers(d.store.main, identity: d.identity))
        }
        // The Mac to the locked Android; the Android to the unlocked Mac.
        let toLocked = UUID().uuidString, toUnlocked = UUID().uuidString
        let sentLocked = await dial(ask(toLocked), lockedHost, mac)
        let gotLocked = await eventually(5) { seen.asked.contains { $0.id == toLocked && $0.by == "Dialler" } }
        check(sentLocked && gotLocked, "scan-only: a scan ask reaches a locked host it has no session with")
        let sentUnlocked = await dial(ask(toUnlocked), unlockedHost, android)
        let gotUnlocked = await eventually(5) { seen.asked.contains { $0.id == toUnlocked } }
        check(sentUnlocked && gotUnlocked, "scan-only: and an unlocked host")
        _ = await dial(ask(toLocked), lockedHost, mac)
        try await Task.sleep(nanoseconds: 300_000_000)
        check(seen.asked.filter { $0.id == toLocked }.count == 1, "scan-only: the same id again is not taken twice")
        _ = await dial(["t": "scan_ask_end", "id": toLocked], lockedHost, mac)
        _ = await dial(["t": "scan_ask_end", "id": toUnlocked], unlockedHost, android)
        check(await eventually(5) { seen.ended.contains(toLocked) && seen.ended.contains(toUnlocked) },
              "scan-only: scan_ask_end reaches both the same way")
        // A member pins the owner's devices too, and gets through the handshake: its ask is not taken.
        let fromMember = UUID().uuidString
        let memberPins = member.store.main.member.membership()?.roster.sorted { $0.key < $1.key }.map(\.value) ?? []
        let sentMember = await dial(ask(fromMember), unlockedHost, member, pinned: memberPins)
        try await Task.sleep(nanoseconds: 500_000_000)
        check(sentMember && !seen.asked.contains { $0.id == fromMember }, "scan-only: a member's scan ask is not taken")

        // A code piece the same way (the AutoFill code sheet, `ExtensionPiece`): it shows on a
        // locked and an unlocked host, once; a member's is not taken.
        do {
            var piece = try totpFromSecret(secret: "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", issuer: "X", account: "aj")
            piece.alone = false
            piece.piece = 1
            // (Two hosts take a piece at the same moment below: each is added under one lock, so none is lost.)
            let arrived = Gathered<CodePieces.Piece>()
            CodePieces.shared.onArrived { p in arrived.add(p) }
            defer { CodePieces.shared.onArrived { _ in } }
            func codeOnly(_ id: String, _ host: String) -> JSON { CodePieces.pieceMessage(id: id, host: host, username: "aj", totp: piece) }
            let toLockedId = UUID().uuidString, toUnlockedId = UUID().uuidString, memberId = UUID().uuidString
            let a = await dial(codeOnly(toLockedId, "x-locked.example"), lockedHost, mac)
            let b = await dial(codeOnly(toUnlockedId, "x-unlocked.example"), unlockedHost, android)
            check(a && b, "scan-only: a code piece goes on a connection of its own")
            check(await eventually(5) {
                let hosts = arrived.all.map(\.host)
                return hosts.contains("x-locked.example") && hosts.contains("x-unlocked.example")
            }, "scan-only: a code piece from an AutoFill sheet shows on a locked and an unlocked host")
            _ = await dial(codeOnly(toLockedId, "x-locked.example"), lockedHost, mac)
            _ = await dial(codeOnly(memberId, "x-member.example"), unlockedHost, member, pinned: memberPins)
            try await Task.sleep(nanoseconds: 500_000_000)
            check(arrived.all.filter { $0.host == "x-locked.example" }.count == 1
                  && !arrived.all.contains { $0.host == "x-member.example" },
                  "scan-only: the same piece again shows once, and a member's is not taken")

            // With the ask to send the code back (an iPhone's AutoFill sheet, whose app is asleep):
            // the connection stays open, and Send code or Deny answers over it.
            func asks(_ id: String, _ host: String, _ to: NWEndpoint, _ d: Device) -> Task<CodePieces.CodeBack?, Never> {
                let m = CodePieces.pieceMessage(id: id, host: host, username: "aj", totp: piece, back: true)
                return Task {
                    await ScanDial.ask(m, over: FramedConnection(endpoint: to), identity: d.identity,
                                       pinned: ScanDial.peers(d.store.main, identity: d.identity), wait: 10)
                }
            }
            let whole = try totpFromSecret(secret: "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", issuer: "X", account: "aj")
            let sendId = UUID().uuidString, denyId = UUID().uuidString
            let wantsCode = asks(sendId, "x-back.example", unlockedHost, android)
            let wantsDenied = asks(denyId, "x-deny.example", lockedHost, mac)
            check(await eventually(5) {
                let got = arrived.all
                return got.contains { $0.wireId == sendId && $0.back } && got.contains { $0.wireId == denyId && $0.back }
            }, "scan-only: a piece that asks for the code back arrives so, on an unlocked and a locked host")
            try await Task.sleep(nanoseconds: 300_000_000) // the connections are kept by now
            let gave = CodePieces.shared.giveBack(id: sendId, totp: whole)
            CodePieces.shared.denyBack(id: denyId)
            let code = await wantsCode.value, denied = await wantsDenied.value
            check(gave && code?.id == sendId && code?.declined == false && code?.code.count == 6 && code?.code == OneTimeCode.now(whole),
                  "scan-only: Send code goes back over the sheet's own connection")
            check(denied?.id == denyId && denied?.declined == true, "scan-only: and so does Deny")
            // An answer given before the connection came (the piece arrived by another path first).
            let late = asks(sendId, "x-back.example", unlockedHost, android)
            let lateCode = await late.value
            check(lateCode?.code == code?.code, "scan-only: a connection that comes after Send code gets the code at once")
            // Not left waiting to go: the sections after this one count on nothing urgent.
            CodePieces.shared.forgetBack([sendId, denyId])
        }

        // The relay's targets: the own devices' kept addresses, locked (beside the roster) or
        // unlocked (the slot's); a member's owner devices never.
        let kept = "tc" + String(repeating: "k", count: 100)
        let before = android.store.main.mainRoster()?.tcs[1]
        android.store.main.rememberTailcat(kept, for: 1)
        let lockedTargets = ScanRelay.targets(main: android.store.main, unlocked: nil)
        if let before { android.store.main.rememberTailcat(before, for: 1) }
        check(lockedTargets.contains(ScanRelay.Target(id: 1, address: kept)) && !lockedTargets.contains { $0.id == 3 },
              "relay targets: a locked device dials the addresses kept beside its roster, not its own")
        owner.rememberTailcat(kept, for: 3)
        let unlockedTargets = ScanRelay.targets(main: mac.store.main, unlocked: owner)
        check(unlockedTargets.contains(ScanRelay.Target(id: 3, address: kept))
              && !unlockedTargets.contains { $0.id == owner.session.stored.deviceId },
              "relay targets: an unlocked device dials the addresses in its slot, not its own")
        check(ScanRelay.targets(main: member.store.main, unlocked: nil).isEmpty,
              "relay targets: a member dials none of its owner's devices")

        // The ask's own dials, recorded instead of made.
        let dials = ScanAsksSeen()
        let hosts = Box<[NWEndpoint]>()
        hosts.value = [lockedHost]
        CodePieces.shared.useScanDial({ m, e in
            dials.ask(CodePieces.ScanAsk(id: "\(e)", what: m.t, by: m["id"] as? String ?? "",
                                         left: (m["left"] as? NSNumber)?.intValue ?? 0))
        }, hosts: { hosts.value ?? [] })
        defer { CodePieces.shared.useScanDial(nil, hosts: nil) }
        let id = CodePieces.shared.askScan(for: "add", by: "Mac")
        CodePieces.shared.scanHostAppeared(lockedHost)
        CodePieces.shared.scanHostAppeared(unlockedHost)
        let asks = dials.asked.filter { $0.what == "scan_ask" && $0.by == id }
        check(asks.map(\.id) == ["\(lockedHost)", "\(unlockedHost)"] && asks.allSatisfy { $0.left > 1 && $0.left <= 120 },
              "scan-only: an ask goes to each host seen, once, and to one that appears while it is open, with what it has left")
        CodePieces.shared.endScanAsk(id)
        CodePieces.shared.scanHostAppeared(unlockedHost)
        let ends = dials.asked.filter { $0.what == "scan_ask_end" && $0.by == id }
        check(ends.map(\.id) == ["\(lockedHost)"] && dials.asked.filter { $0.what == "scan_ask" }.count == 2,
              "scan-only: its end goes to the hosts seen now; once ended, a host that appears gets nothing")
    }

    /// Asks to scan over tailcat (`ScanRelay`), dials recorded instead of
    /// made: each own device's kept address, again every `retry` until it
    /// takes it, one in flight per device; the end once to each.
    static func scanRelay() async {
        print("-- automatic sync: asks to scan over tailcat (dials recorded)")
        final class Dials: @unchecked Sendable {
            private let lock = NSLock()
            private var all: [(address: String, t: String, left: Int)] = []
            private var flying: [String: Int] = [:]
            private(set) var overlap = false
            func begin(_ a: String, _ m: JSON) {
                lock.withLock {
                    all.append((a, m.t, (m["left"] as? NSNumber)?.intValue ?? 0))
                    flying[a, default: 0] += 1
                    if flying[a]! > 1 { overlap = true }
                }
            }
            func done(_ a: String) { lock.withLock { flying[a, default: 1] -= 1 } }
            func count(_ a: String, _ t: String) -> Int { lock.withLock { all.filter { $0.address == a && $0.t == t }.count } }
            var lefts: [Int] { lock.withLock { all.filter { $0.t == "scan_ask" }.map(\.left) } }
        }
        let dials = Dials()
        let refusals = Box<Int>()
        refusals.value = 0
        let relay = ScanRelay(retry: 0.2, targets: {
            [ScanRelay.Target(id: 1, address: "tcA"), ScanRelay.Target(id: 2, address: "tcB"), ScanRelay.Target(id: 3, address: "tcSlow")]
        }, dial: { m, a in
            dials.begin(a, m)
            defer { dials.done(a) }
            if a == "tcSlow" { try? await Task.sleep(nanoseconds: 700_000_000) }
            if a == "tcB", m.t == "scan_ask", (refusals.value ?? 0) < 2 { refusals.value = (refusals.value ?? 0) + 1; return false }
            return true
        })
        let pieces = CodePieces()
        pieces.useScanRelay(relay)
        let id = pieces.askScan(for: "unlock", by: "Mac")
        let allTaken = await eventually(5) { relay.taken(id) == [1, 2, 3] }
        try? await Task.sleep(nanoseconds: 500_000_000)
        check(allTaken && dials.count("tcA", "scan_ask") == 1 && dials.count("tcB", "scan_ask") == 3
              && dials.count("tcSlow", "scan_ask") == 1,
              "relay: each own device's address is dialled, one that has not taken it again every 10 s (here 0.2 s), none once taken")
        check(!dials.overlap && dials.lefts.allSatisfy { $0 > 1 && $0 <= 120 },
              "relay: one dial in flight per device, each with the seconds left")
        pieces.endScanAsk(id)
        let ended = await eventually(3) { ["tcA", "tcB", "tcSlow"].allSatisfy { dials.count($0, "scan_ask_end") == 1 } }
        try? await Task.sleep(nanoseconds: 500_000_000)
        check(ended && ["tcA", "tcB", "tcSlow"].allSatisfy { dials.count($0, "scan_ask_end") == 1 }
              && dials.count("tcA", "scan_ask") == 1,
              "relay: its end goes once to each address, no retries, and the ask is not sent again")
        // A device away: tried until the ask ends, then not.
        let away = ScanRelay(retry: 0.1, targets: { [ScanRelay.Target(id: 2, address: "tcAway")] }, dial: { m, a in
            dials.begin(a, m); dials.done(a); return false
        })
        pieces.useScanRelay(away)
        let id2 = pieces.askScan(for: "rename", by: "Mac")
        try? await Task.sleep(nanoseconds: 450_000_000)
        pieces.endScanAsk(id2)
        let tries = dials.count("tcAway", "scan_ask")
        try? await Task.sleep(nanoseconds: 400_000_000)
        check(tries >= 3 && dials.count("tcAway", "scan_ask") == tries && dials.count("tcAway", "scan_ask_end") == 1,
              "relay: a device that does not answer is tried while the ask is open (\(tries) tries), then only the end")
    }

    static func codes() async throws {
        try await asks()
        try subdomainAsks()
        try await passedOn()
        scanAsks()
        await scanRelay()
        print("-- automatic sync: code pieces")
        var t = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "otto")
        t.piece = 3
        let login = FoundLogin(site: "codes.example", username: "otto", password: "", totp: t, file: nil, notes: "", shared: false)

        // The Android (3) fills; the Mac (1) is up, the phone (2) is away.
        let net = CodeNet([1, 2, 3])
        net.set(2, up: false)
        check(net[3].send([login]) && net.arrived(1).count == 1 && net.arrived(2).isEmpty,
              "codes: a piece goes to the open device, once")
        check(net[3].unacked == 1 && !net.sent.contains { $0["t"] as? String == "code_piece_ack" },
              "codes: arrival alone is not acknowledged")
        net.open(3, 1)
        check(net.arrived(1).count == 1 && net[3].unacked == 1 && !net.sent.contains { $0["t"] as? String == "code_piece_ack" },
              "codes: sent again before it is shown: no second ask, no acknowledgement")
        let p = net.arrived(1)[0]
        net[1].shown(host: p.host, username: p.username)
        let ack = net.sent.last { $0["t"] as? String == "code_piece_ack" }
        check(ack?["device"] as? Int == 1 && ack?["id"] as? String == net.sent.first?["id"] as? String,
              "codes: shown, the Mac acknowledges with its roster id ({t, id, device})")
        check(net[3].unacked == 1, "codes: shown on one device, it still waits for the other")
        let acksBefore = net.sent.filter { $0["t"] as? String == "code_piece_ack" }.count
        net.open(3, 1)
        check(net.arrived(1).count == 1 && net.sent.filter { $0["t"] as? String == "code_piece_ack" }.count == acksBefore + 1,
              "codes: sent again after it was shown: acknowledged again, no ask")
        net.set(2, up: true)
        net.open(3, 2)
        check(net.arrived(2).count == 1 && net.arrived(2)[0].username == "otto", "codes: a device back later still gets it")
        check(net[3].unacked == 1, "codes: and until it shows it, it is still sent")
        net[2].shown(host: "codes.example", username: "otto")
        check(net[3].unacked == 0, "codes: done once every other device has shown it")
        net.open(3, 2)
        check(net.arrived(2).count == 1, "codes: and not sent again")

        // An older app acknowledges without `device`; a sender with no roster takes any acknowledgement.
        check(net[3].send([login]) && net[3].unacked == 1, "codes: another Get sends a new piece")
        let id = net.sent.last { $0["t"] as? String == "code_piece" }?["id"] as? String ?? ""
        net[3].acked(["t": "code_piece_ack", "id": id])
        check(net[3].unacked == 0, "codes: an acknowledgement without device (an older app) ends it")
        let blind = CodeNet([1, 2, 3], roster: false)
        blind.set(2, up: false)
        blind[3].send([login])
        blind[3].acked(["t": "code_piece_ack", "id": blind.sent.first?["id"] as? String ?? "", "device": 1])
        check(blind[3].unacked == 0, "codes: sent without a known roster, any acknowledgement ends it")
        check(!net[3].send([FoundLogin(site: "codes.example", username: "otto", password: "", totp: try totpFromSecret(
            secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "otto"), file: nil, notes: "", shared: false)]) && net[3].unacked == 0,
              "codes: a whole code is never sent")

        // The AutoFill extension's handoff through the shared container.
        let box = SharedContainer(dir: tmp.appendingPathComponent("codes-out", isDirectory: true))
        let name = "org.vulti.harness.codes-out.\(UUID().uuidString)"
        let posted = Box<Int>()
        posted.value = 0
        let watch = SharedContainer.watchCodesOut(name) { posted.value = (posted.value ?? 0) + 1 }
        var logins = (0..<5).map { i in
            FoundLogin(site: "https://www.fill\(i).example/login", username: "u\(i)", password: "pw", totp: t, file: nil, notes: "", shared: false)
        }
        logins.insert(FoundLogin(site: "shared.example", username: "s", password: "", totp: t, file: nil, notes: "", shared: true), at: 0)
        check(box.addCodesOut(logins, notify: name) == 3 && exists(box.codesOutURL),
              "codes out: a fill leaves at most 3 pieces, never a shared login's")
        check(await eventually(5) { posted.value == 1 }, "codes out: and posts a Darwin notification for the app (\(posted.value ?? 0))")
        let raw = (try? Wire.parse(Data(contentsOf: box.codesOutURL)))?["codes"] as? [JSON] ?? []
        check(raw.first.flatMap { CodePieces.totp($0["totp"]) } == t && raw.first?["host"] as? String == "fill0.example",
              "codes out: each with its site and the code_piece totp")
        let net2 = CodeNet([1, 3])
        let taken = box.takeCodesOut()
        check(taken.count == 3 && !exists(box.codesOutURL), "codes out: the app takes them, and the file is deleted")
        check(net2[3].send(taken) && net2.arrived(1).map(\.username) == ["u0", "u1", "u2"] && net2[3].unacked == 3,
              "codes out: sent as after a Get, each kept until shown")
        check(net2.sent.compactMap { $0["id"] as? String } == taken.map(\.id), "codes out: under the ids the extension gave them")
        for _ in 0..<4 { box.addCodesOut(logins, notify: nil) }
        check(box.takeCodesOut().count == SharedContainer.maxCodesOut, "codes out: at most 10 kept")
        box.addCodesOut(logins, now: Date().addingTimeInterval(-CodePieces.keepFor - 1), notify: nil)
        check(box.takeCodesOut().isEmpty, "codes out: older than the keep time, dropped")
        check(box.takeCodesOut().isEmpty, "codes out: nothing left: nothing taken")

        // A code field waits on the device that sent the piece (`back`):
        // Send code on another device returns the code; Deny, none.
        let net3 = CodeNet([1, 3])
        let backs = Box<[CodePieces.CodeBack]>()
        backs.value = []
        net3[3].onCodeBack { b in backs.value = (backs.value ?? []) + [b] }
        let outs = box.addedCodesOut([logins[1]], back: true, notify: nil)
        let kept = box.takeCodesOut()
        check(outs.count == 1 && outs[0].back && kept.first?.back == true && kept.first?.id == outs[0].id,
              "code back: the extension's piece keeps its ask for the code through the container")
        net3[3].send(kept)
        let got = net3.arrived(1).first
        check(got?.back == true && got?.wireId == outs[0].id, "code back: the piece arrives marked, under its id")
        check(net3[3].backState(outs[0].id) == .asking && net3[3].backState("no-such-id") == nil,
              "code back: the asking device waits; an id it never sent is unknown")
        let whole = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "otto")
        let fresh = CodeAsks.answer(whole)
        let good = [fresh?["code"] as? String, fresh?["next"] as? String].compactMap { $0 }
        // Shown first, as the app does: the acknowledgement must not end the wait for the code.
        if let got { net3[1].shown(host: got.host, username: got.username) }
        check(net3[3].unacked == 0, "code back: shown there, the piece is acknowledged")
        check(net3[1].giveBack(id: outs[0].id, totp: whole), "code back: Send code makes the code from the whole secret")
        check(backs.value?.count == 1 && good.contains(backs.value?.first?.code ?? "") && backs.value?.first?.declined == false,
              "code back: the code reaches the device that asked, after the acknowledgement (\(backs.value?.count ?? 0))")
        if case .given(let code, let left, _)? = net3[3].backState(outs[0].id) {
            // (In a period's last 3 s the next code is the one to use, with the rest of this period and all of its own.)
            check(good.contains(code) && left > 0 && left <= 33, "code back: given, with the seconds it has left (\(left))")
            // The same at chosen instants, whatever the clock says now (docs/APP-PROTOCOL.md: `code` while it has more than 3 s left, then `next`).
            if let until = (fresh?["until"] as? Int).map({ Date(timeIntervalSince1970: TimeInterval($0)) }), good.count == 2 {
                check(net3[3].backState(outs[0].id, now: until.addingTimeInterval(-10)) == .given(code: good[0], remaining: 10, next: good[1]),
                      "code back: 10 s before its period ends, the code with 10 s left")
                check(net3[3].backState(outs[0].id, now: until.addingTimeInterval(-2)) == .given(code: good[1], remaining: 32, next: nil),
                      "code back: 2 s before, the next code, with the 32 s until it ends (more than a period: the old bound of 30 failed here)")
                check(net3[3].backState(outs[0].id, now: until.addingTimeInterval(20)) == .given(code: good[1], remaining: 10, next: nil)
                      && net3[3].backState(outs[0].id, now: until.addingTimeInterval(28)) == .ended,
                      "code back: the next code until 3 s before its own end, then none")
            } else { check(false, "code back: the answer has its period's end and the next code") }
        } else {
            check(false, "code back: the asking device has the code")
        }
        check(net3.sent.contains { $0.t == "code_piece_code" && $0["secret"] == nil && $0["totp"] == nil },
              "code back: only the code goes back, never a secret")
        check(!net3[1].giveBack(id: outs[0].id, totp: t), "code back: a piece alone gives no code")
        // A code for a piece sent without the ask is not taken.
        net3[3].send([login])
        let plainId = net3.sent.last { $0.t == "code_piece" }?["id"] as? String ?? ""
        net3[1].giveBack(id: plainId, totp: whole)
        check(backs.value?.count == 1 && net3[3].backState(plainId) == nil, "code back: not for a piece sent without the ask")
        // Deny.
        _ = box.addedCodesOut([logins[2]], back: true, notify: nil)
        let kept2 = box.takeCodesOut()
        net3[3].send(kept2)
        net3[1].denyBack(id: kept2[0].id)
        check(net3[3].backState(kept2[0].id) == .declined && backs.value?.last?.declined == true,
              "code back: Deny there tells the device that asked")
        let good2: (Totp) -> [String] = { w in
            let n = Date().timeIntervalSince1970
            return [n - 30, n, n + 30].compactMap { try? totpCode(totp: w, unixSeconds: UInt64($0)).code }
        }
        // A card's CVV: Show CVV on 1 shows it there, and on 3, whose Get asked; on no other device.
        let net4 = CodeNet([1, 2, 3])
        let cvv = totpFixedValue(value: "123")!
        var from3 = cvv, from2 = cvv
        from3.secret = t.secret; from3.piece = 3
        from2.secret = t.secret; from2.piece = 2
        let card: (Totp) -> FoundLogin = { FoundLogin(site: "Visa Gold", username: "JO", password: "", totp: $0) }
        net4[3].send([card(from3)]); net4[2].send([card(from2)])
        check(net4.arrived(1).count == 2 && net4.arrived(1).allSatisfy { !$0.back } && net4[3].shownThere(from3) == nil,
              "cvv: two devices' Gets arrive as Show CVV, and neither has it yet")
        check(!net4[1].showThere(from3, theirs: from3), "cvv: a piece is never sent back")
        // The session is cut as Show CVV is pressed: it goes when the next one opens.
        net4.set(3, up: false)
        check(net4[1].showThere(cvv, theirs: from3), "cvv: Show CVV answers the piece shown")
        check(net4[3].shownThere(from3) == nil, "cvv: a cut session carries none")
        net4.set(3, up: true)
        net4.open(3, 1)
        check(net4[3].shownThere(from3)?.current()?.code == "123" && net4[3].shownThere(from3)?.current()?.left == nil && net4[2].shownThere(from2) == nil && net4[2].shownThere(from3) == nil,
              "cvv: once it is back, it shows on the device that asked, and on no other")
        check(net4.sent.filter { $0.t == "code_piece_code" }.count == 1, "cvv: sent to that device only")
        net4[3].send([card(from3)])
        check(net4[3].shownThere(from3) == nil, "cvv: a new Get asks again")
        // And a 2FA code: the current one and the next, never the secret.
        let otp = login.totp!
        net4[3].send([login])
        check(net4[3].shownThere(otp) == nil, "both: not shown there yet")
        check(net4[1].showThere(whole, theirs: otp), "both: Show code answers the device that asked")
        let there = net4[3].shownThere(otp)?.current()
        check(there.map { good2(whole).contains($0.code) && (1...30).contains($0.left ?? 0) } == true, "both: the code shows there too, with its seconds left")
        check(net4[3].shownThere(otp)?.current(Date().addingTimeInterval(61)) == nil, "both: and runs out")
        check(net4.sent.allSatisfy { $0.t != "code_piece_code" || ($0["secret"] == nil && $0["totp"] == nil) }, "both: never the secret")
        // Answered with its vault's mark, also when it goes again.
        let marked = CodePieces()
        let said = Box<[JSON]>(); said.value = []
        var asked = CodePieces.pieceMessage(id: "both-mark", host: "a.example", username: "u", totp: otp)
        asked["both"] = true
        asked["mark"] = "vault-b"
        let hear: @Sendable (JSON) -> Void = { said.value?.append($0) }
        marked.handle(asked, reply: hear)
        check(marked.showThere(whole, theirs: otp), "both: a piece of a named vault is answered")
        marked.handle(asked, reply: hear)
        let answers = (said.value ?? []).filter { $0.t == "code_piece_code" }
        check(answers.count == 2 && answers.allSatisfy { $0["mark"] as? String == "vault-b" }, "both: each answer names the piece's vault")
        // What the app leaves for its extension's waiting sheet.
        let soon = Date().addingTimeInterval(20)
        box.addCodeIn(CodeIn(id: "a", code: "123456", next: "654321", until: soon))
        check(box.codeIn(id: "a")?.usable() == "123456" && box.codeIn(id: "b") == nil,
              "code in: the extension finds the code left for its piece, and only that one")
        check(CodeIn(id: "a", code: "123456", next: "654321", until: Date().addingTimeInterval(1)).usable() == "654321",
              "code in: about to run out, the next period's code is used")
        check(CodeIn(id: "a", code: "123456", next: "654321", until: Date().addingTimeInterval(-40)).usable() == nil,
              "code in: both spent, none")
        box.addCodeIn(CodeIn(id: "d", code: "", next: nil, until: Date(), declined: true))
        check(box.codeIn(id: "d")?.declined == true && box.codeIn(id: "d")?.usable() == nil && box.codeIn(id: "a") != nil,
              "code in: a decline is kept as one, beside the others")
        withExtendedLifetime(watch) {}
    }

    static func exists(_ u: URL) -> Bool { FileManager.default.fileExists(atPath: u.path) }

    static func hosts(_ d: UnlockedDevice) async -> [String] { await d.session.contents.entries.filter { !$0.deleted }.map(\.host) }

    static func run() async throws {
        try await codes()
        print("-- automatic sync: Bonjour")
        // As the apps do at an unlock: a device's real vault is its main
        // vault, with its roster beside it.
        for d in [mac, phone, android] { try d.store.setVault(d.stored) }
        try await bonjour()

        print("-- automatic sync: a locked device of the vault")
        let a = try await unlock(host: mac, guest: phone)
        check(await settled(a), "the Mac and the phone are unlocked and linked")
        let owner = a.host
        check(android.store.main.mainRoster()?.device == 3
              && android.store.main.mainRoster()?.roster == android.stored.roster,
              "a locked device keeps its main vault's roster beside it (public keys only)")
        let (h, hostAt) = try await host(owner, mac)
        try await android.quick.lockedAdd(EntryList.new(site: "auto-inbox.example", username: "ivy", password: "inbox-pw"),
                                          main: android.store.main)
        check(android.store.main.inboxItems().count >= 1, "the locked device has a save waiting in its inbox")
        check(android.store.main.seenAndMine()?.mine.count == 3,
              "news: it keeps the id its save will have (as a login, and its own), and its record id")
        let unsyncedNow = android.store.unsyncedCount()
        check(unsyncedNow >= 1 && UnsyncedTest.files(android.store.main, "note").count >= 1
              && UnsyncedReminder.plan(android.store.main)?.count == unsyncedNow,
              "it is an unsynced change with its note, and the reminder counts the same (\(unsyncedNow))")
        try await Task.sleep(nanoseconds: 1_100_000_000) // a change in the second it last saved its vault counts as seen
        try await owner.save(EntryList.new(site: "auto-new.example", username: "nat", password: "new-pw"))
        check(try await ShareTest.found(android, "auto-new.example").isEmpty, "before it syncs, the locked device has nothing new")
        var authBefore = android.auth.count
        let (ag, ae) = guest(android)
        await ag.connect(hostAt)
        check(await eventually { ae.count(.synced) == 1 && exists(android.store.main.devicePackageURL) },
              "the locked device gets a device package, with no question asked")
        check(android.auth.count == authBefore, "no approval during the session")
        let newsAfter = android.store.main.news
        check(newsAfter >= 1, "news: the package says how many changes the other devices made (\(newsAfter)), its own save not among them")
        // What those changes are: notes sealed to the locked device, listed under one check.
        let newsList = try await android.quick.news(main: android.store.main)
        check(newsList.changes.contains { $0.site == "auto-new.example" && $0.username == "nat" && $0.kind == "add" },
              "news: the list names the login the other device added (\(newsList.changes.map { "\($0.title) \($0.kind)" }))")
        check(!newsList.changes.contains { $0.site == "auto-inbox.example" } && !newsList.used.contains { $0.site == "auto-inbox.example" },
              "news: its own save is not in the list")
        check(android.auth.count == authBefore + 1, "news: one approval for the list")
        // The Inbox opens the same list, and what waits here, under one user check.
        let inbox = try await android.quick.inbox(main: android.store.main)
        check(inbox.arrived.changes.map(\.site) == newsList.changes.map(\.site) && inbox.waiting.changes.count == android.store.unsyncedCount(),
              "inbox: one check opens what arrived and what waits (\(inbox.arrived.changes.count), \(inbox.waiting.changes.count))")
        check(android.auth.count == authBefore + 2, "inbox: one approval for both lists")
        authBefore = android.auth.count
        check(android.store.main.inboxItems().isEmpty, "the inbox items the host took are deleted")
        check(android.store.unsyncedCount() == 0 && UnsyncedTest.files(android.store.main, "note").isEmpty
              && UnsyncedReminder.plan(android.store.main) == nil,
              "their notes went with them: nothing is unsynced, and nothing to remind about")
        check(await hosts(owner).contains("auto-inbox.example"), "its inbox save reached the vault")
        check(await settled(a), "and the owner's linked phone has it too")
        check(await eventually { await owner.session.contents.devices.contains { $0.id == 3 && $0.syncedAt + 60 >= VaultOps.now() } },
              "the host records the device's last sync (Settings)")
        let found = try await ShareTest.found(android, "auto-new.example")
        check(found.map(\.password) == ["new-pw"] && android.auth.count == authBefore + 1,
              "its next Get opens the package and finds the new login, under the Get's one approval")
        check(!exists(android.store.main.devicePackageURL) && android.store.main.usedDeviceSeq > 0,
              "the package is deleted once used")
        check(try await ShareTest.found(android, "auto-inbox.example").count == 1, "and its own save is still found")

        // The session stays open: changes follow.
        try await owner.save(EntryList.new(site: "auto-live.example", username: "liv", password: "live-pw"))
        check(await eventually { exists(android.store.main.devicePackageURL) }, "a change on the host sends a new package")
        check(await eventually { android.store.main.news == newsAfter + 1 }, "news: and one more change (\(android.store.main.news))")
        check(await eventually { android.store.main.newsNotes().count > newsList.changes.count + newsList.used.count },
              "news: and one more note for the list")
        let livePackage = try Data(contentsOf: android.store.main.devicePackageURL)
        check(try await ShareTest.found(android, "auto-live.example").count == 1, "and the next Get finds it")

        // Recent opened on the unlocked device reaches the locked one's Get.
        let ra = EntryList.new(site: "auto-recent.example", username: "ann", password: "r-a")
        try await owner.save(ra)
        try await Task.sleep(nanoseconds: 1_100_000_000) // bob is added later: first in Recent until ann is opened
        let rb = EntryList.new(site: "auto-recent.example", username: "bob", password: "r-b")
        try await owner.save(rb)
        // Both, however the two saves fall into packages: a package that
        // arrives while a Get uses the one before must not be lost.
        check(await eventually { (try? await ShareTest.found(android, "auto-recent.example"))?.count == 2 },
              "recent: the new logins send a package")
        try await Task.sleep(nanoseconds: 1_100_000_000) // an open after the adds (each add is a use too)
        owner.shareRecent([ra.id: VaultOps.now()])
        check(await eventually { exists(android.store.main.devicePackageURL) }, "recent: a Recent change alone sends a new package")
        let byRecent = try await ShareTest.found(android, "auto-recent.example")
        check(byRecent.map(\.username) == ["ann", "bob"] && byRecent.map(\.recent) == [true, true],
              "recent: the locked device's Get lists the one opened elsewhere first, then the one added after it, both marked (\(byRecent.map { ($0.username, $0.recent) }))")

        // Codes need two devices (SPEC.md 6.23).
        var withCode = EntryList.new(site: "auto-code.example", username: "otto", password: "otp-pw")
        let code = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Otp", account: "otto")
        withCode.totp = code
        try await owner.save(withCode)
        check(await eventually { exists(android.store.main.devicePackageURL) }, "codes: a login with a code sends a new package")
        let gotCode = try await ShareTest.found(android, "auto-code.example")
        let mine = gotCode.first?.totp
        check(mine?.piece == 3 && mine?.alone == false && OneTimeCode.now(mine) == nil,
              "codes: the locked device's package holds its own piece (device 3), which alone gives no code")
        // An ask to scan goes over the same session, and leaves it open (the locked side's reader).
        let lockedScan = ScanAsksSeen()
        CodePieces.shared.onScanAsk({ lockedScan.ask($0) }, end: { lockedScan.end($0) })
        let lockedAsk = CodePieces.shared.askScan(for: "unlock", by: "Mac")
        let lockedGot = await eventually { lockedScan.asked.contains { $0.id == lockedAsk } }
        CodePieces.shared.endScanAsk(lockedAsk)
        let lockedEnd = await eventually { lockedScan.ended.contains(lockedAsk) }
        check(lockedGot && lockedEnd && lockedScan.asked.count == 1,
              "scan ask: over a locked device's session, once, and its end (scan_ask, scan_ask_end)")
        CodePieces.shared.onScanAsk({ _ in }, end: { _ in })
        let arrived = Box<[CodePieces.Piece]>()
        arrived.value = []
        CodePieces.shared.onArrived { p in arrived.value = (arrived.value ?? []) + [p] }
        let sentPiece = CodePieces.shared.send(gotCode)
        let gotPiece = await eventually {
            (arrived.value ?? []).contains { $0.host == "auto-code.example" && $0.username == "otto" && $0.totp == mine }
        }
        check(sentPiece && gotPiece, "codes: after its Get the locked device sends its piece over the open session (code_piece)")
        try await Task.sleep(nanoseconds: 300_000_000)
        check(CodePieces.shared.unacked >= 1 && arrived.value?.count == 1,
              "codes: arrival alone is not acknowledged, and it shows once (\(CodePieces.shared.unacked) waiting)")
        let waitingBefore = CodePieces.shared.unacked
        if let p = arrived.value?.first { CodePieces.shared.shown(host: p.host, username: p.username) }
        check(await eventually { CodePieces.shared.unacked == waitingBefore - 1 },
              "codes: once shown there, the acknowledgement (no roster: any device) ends the resending")
        let entry = await owner.session.contents.entries.first { $0.host == "auto-code.example" && !$0.deleted }!
        let macPiece = try owner.session.unlocked.codePieces(entries: [entry], me: 1).first!.totp!
        let whole = try totpCode(totp: code, unixSeconds: 59).code
        let authCode = android.auth.count
        let shown = try await android.quick.codeWith(site: "auto-code.example", username: "otto", theirs: macPiece)
        check(shown.map { try? totpCode(totp: $0, unixSeconds: 59).code } == whole && android.auth.count == authCode + 1,
              "codes: Show code on the locked device joins its piece with the Mac's, under one approval")
        let twice = try await android.quick.codeWith(site: "auto-code.example", username: "otto", theirs: mine!)
        let other = try await android.quick.codeWith(site: "auto-code.example", username: "nobody", theirs: macPiece)
        check(twice == nil && other == nil, "codes: its own piece twice, or another login, is no code")
        check(!CodePieces.shared.send([FoundLogin(site: "auto-code.example", username: "otto", password: "", totp: code,
                                                  file: nil, notes: "", shared: false)]),
              "codes: a whole code is never sent")
        CodePieces.shared.onArrived { _ in }
        askPieces(macPiece, mine!, whole: code)
        // A package not newer than the last one used is dropped.
        try livePackage.write(to: android.store.main.devicePackageURL)
        _ = try await ShareTest.found(android, "nothing.example")
        let stillLive = try await ShareTest.found(android, "auto-live.example").count
        check(!exists(android.store.main.devicePackageURL) && stillLive == 1,
              "an old package is deleted and changes nothing")
        // Stored for another main vault: deleted unopened.
        try livePackage.write(to: android.store.main.devicePackageURL)
        try Wire.json(["v": 1, "mark": "0000000000000000", "used": android.store.main.usedDeviceSeq,
                       "usedMark": android.store.main.mainMark!]).write(to: android.store.main.deviceSyncURL)
        _ = try await ShareTest.found(android, "nothing.example")
        check(!exists(android.store.main.devicePackageURL), "a package stored for another main vault is deleted unopened")
        ag.closeAll()
        check(await eventually { ag.openSessions == 0 }, "the guest ends its sessions (bye) when it goes to the background")
        // Nothing changed since: device_same, nothing stored.
        let (ag2, ae2) = guest(android)
        await ag2.connect(hostAt)
        check(await eventually { ae2.count(.synced) == 1 }, "a sync with nothing new shows the same \"Synced\"")
        check(!exists(android.store.main.devicePackageURL), "nothing changed: device_same, no package stored")
        ag2.closeAll()

        print("-- automatic sync: a member")
        let m = Device("Auto Member")
        let join = try await ShareTest.scan(owner, identity: mac.identity, m)
        if case .success(.shared) = join.guest {} else { check(false, "a phone joins by the share QR (\(join.guest))") }
        let entries = await owner.session.contents.entries
        let toShare = entries.first { $0.host == "auto-new.example" }!
        try await owner.setShared(toShare.id, true)
        check(try await ShareTest.found(m, "auto-new.example").isEmpty, "a newly shared login is not on the member yet")
        try await m.quick.lockedAdd(EntryList.new(site: "auto-member.example", username: "mem", password: "mem-pw"),
                                    main: m.store.main)
        check(m.store.unsyncedCount() == 1 && UnsyncedTest.files(m.store.member, "note").count == 1,
              "the member's save is its one unsynced change")
        let seqBefore = m.store.member.membership()!.seq
        let (mg, me) = guest(m)
        await mg.connect(hostAt)
        check(await eventually { me.count(.updated) == 1 && exists(m.store.member.pendingURL) },
              "the member gets an update without scanning; the package is stored, not opened")
        check(m.store.member.lastUpdated() != nil, "it shows \"Updated <time>\"")
        check(await eventually { await hosts(owner).contains("auto-member.example") } && m.store.member.queuedSaves().isEmpty,
              "its save reached the owner and left its inbox")
        check(m.store.unsyncedCount() == 0 && UnsyncedTest.files(m.store.member, "note").isEmpty,
              "with its note: the member has nothing unsynced")
        let memberId = m.store.member.membership()!.member
        check(await eventually {
            let c = await owner.session.contents
            let mm = ShareOps.state(c).members.first { $0.id == memberId }
            return mm != nil && mm!.lastSeen > 0 && mm!.synced == ShareOps.digest(c)
        }, "on share_done the owner records Last connected and Up to date")
        let mAuth = m.auth.count
        check(try await ShareTest.found(m, "auto-new.example").map(\.password) == ["new-pw"] && m.auth.count == mAuth + 1,
              "the member's next Get opens it under its own approval and finds the shared login")
        check(!exists(m.store.member.pendingURL) && m.store.member.membership()!.seq > seqBefore,
              "the package is taken and deleted")
        let live = entries.first { $0.host == "auto-live.example" }!
        try await owner.setShared(live.id, true)
        check(await eventually { exists(m.store.member.pendingURL) }, "a change to what is shared sends a new package")
        let held = m.store.member.pending()!
        let olderTaken = try m.store.member.storePending(Data([1, 2, 3]), version: held.version - 1, seq: VaultOps.now() + 1000)
        check(held.version > 0 && !olderTaken && m.store.member.pending()!.sealed == held.sealed,
              "a later package with older content (lower version) does not replace the waiting one (version \(held.version))")
        let sameTaken = try m.store.member.storePending(Data([1, 2, 3]), version: held.version, seq: held.seq)
        check(!sameTaken && m.store.member.pending()!.sealed == held.sealed, "nor does one of the same version and seq")
        check(try await ShareTest.found(m, "auto-live.example").count == 1, "and the member's next Get has it")

        print("-- automatic sync: a shared file")
        check(m.store.memberBlobs.all.count == 1, "the file shared before came with the share code's session")
        let autoBytes = FilesTest.randomBytes(600_000)
        let autoFile = try await owner.addFile(autoBytes, name: "auto.bin", mime: "application/octet-stream", label: "Autofile", notes: "")
        let autoKept = try await owner.addFile(Data("not shared".utf8), name: "kept.txt", mime: "text/plain", label: "Autokept", notes: "")
        let autoBlob = autoFile.file!.blob, keptBlob = autoKept.file!.blob
        let updatesBefore = me.count(.updated)
        try await owner.setShared(autoFile.id, true)
        check(await eventually { m.store.memberBlobs.has(autoBlob) },
              "a file newly shared: its blob comes on the open session (blobs in share_package, blob_want), with no Get")
        check(await eventually { me.count(.updated) > updatesBefore } && exists(m.store.member.pendingURL)
              && m.store.memberBlobs.read(autoBlob) == mac.store.blobs.read(autoBlob),
              "share_done goes once the blob is whole; the package waits, stored and not opened")
        check(!m.store.memberBlobs.has(keptBlob) && m.store.blobs.all.isEmpty,
              "a file that is not shared does not come, and nothing goes into the device's own blob store")
        check(owner.sharedBlob(autoBlob) != nil && owner.sharedBlob(keptBlob) == nil,
              "the host gives a member only a blob in sharedBlobs (blob_none for one it merely holds)")
        let autoGot = try await ShareTest.get(m, "autofile")
        check(autoGot.count == 1 && autoGot[0].shared && autoGot[0].fileRef?.blob == autoBlob
              && (try? ShareTest.files(m).open(autoGot[0].fileRef!)) == autoBytes,
              "the member's next Get finds the file and opens it to the same bytes")
        check(m.store.memberBlobs.all.count == 2, "accepting that package keeps both shared files' blobs")
        try await owner.setShared(autoFile.id, false)
        check(await eventually { exists(m.store.member.pendingURL) } && m.store.memberBlobs.has(autoBlob),
              "no longer shared: a new package waits; the blob stays until a Get opens it")
        let autoGone = try await ShareTest.get(m, "autofile")
        check(autoGone.isEmpty && !m.store.memberBlobs.has(autoBlob) && m.store.memberBlobs.all.count == 1,
              "the Get that opens the package deletes the blob it no longer names")
        // Accepted where member/blobs cannot be reached (the AutoFill extension): the app drops them after.
        try m.store.memberBlobs.write(autoBlob, mac.store.blobs.read(autoBlob)!)
        try JSONSerialization.data(withJSONObject: m.store.memberBlobs.all.filter { $0 != autoBlob })
            .write(to: m.store.member.keepBlobsURL)
        MemberOps.prune(member: m.store.member, blobs: m.store.memberBlobs)
        check(!m.store.memberBlobs.has(autoBlob) && m.store.memberBlobs.all.count == 1 && !exists(m.store.member.keepBlobsURL),
              "a package accepted by the AutoFill extension: the app drops the blobs it no longer names")

        print("-- automatic sync: a member asks for a code")
        let codeEntry = await owner.session.contents.entries.first { $0.host == "auto-code.example" && !$0.deleted }!
        try await owner.setShared(codeEntry.id, true)
        check(await eventually { exists(m.store.member.pendingURL) }, "asks: a shared login with a code sends a new package")
        let withOwner = try await ShareTest.found(m, "auto-code.example")
        check(withOwner.count == 1 && withOwner[0].ownerCode, "asks: the member's Get says only the owner has its code")
        var marker = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "", account: "")
        marker.secret = ""; marker.alone = true
        let bridged = BrowserRequests.credential(Credential(username: "otto", password: "p", totp: marker, notes: "", passkey: nil, recent: false))
        check(bridged["ownerCode"] as? Bool == true && bridged["totp"] == nil && bridged["codeElsewhere"] == nil,
              "asks: the browser's query says ownerCode:true for it, and no totp")
        let memberName = ShareOps.state(await owner.session.contents).members.first { $0.id == memberId }!.name
        let given = Box<[String]>()
        given.value = []
        CodeAsks.shared.onGiven { site, n, _ in given.value = (given.value ?? []) + ["\(site) \(n)"] }
        let ask1 = CodeAsks.shared.ask(host: "auto-code.example", username: "otto")
        check(await eventually { CodeAsks.shared.asks().contains { $0.id == ask1 && $0.member == memberName && $0.memberId == memberId } },
              "asks: the ask reaches the unlocked owner over the open member session (code_ask), with the member's name")
        let gaveAt = Date()
        check(CodeAsks.shared.give(ask1, totp: code, now: gaveAt), "asks: Send code on the unlocked owner")
        let want = try totpCode(totp: code, unixSeconds: UInt64(gaveAt.timeIntervalSince1970)).code
        check(await eventually { CodeAsks.shared.status(ask1)?.state == .given } && CodeAsks.shared.status(ask1)?.code == want,
              "asks: the member gets the code (code_give)")
        check(given.value == ["auto-code.example \(memberName)"], "asks: code_given (site, member) is recorded")
        let ask2 = CodeAsks.shared.ask(host: "auto-code.example", username: "otto")
        check(await eventually { CodeAsks.shared.asks().contains { $0.id == ask2 } }, "asks: a second ask reaches the owner")
        CodeAsks.shared.decline(ask2)
        check(await eventually { CodeAsks.shared.status(ask2)?.state == .declined }, "asks: Decline: the member hears code_declined")
        let ask3 = CodeAsks.shared.ask(host: "auto-new.example", username: "nat")
        try await Task.sleep(nanoseconds: 300_000_000)
        check(!CodeAsks.shared.asks().contains { $0.id == ask3 } && CodeAsks.shared.status(ask3)?.state == .asking,
              "asks: a shared login without a code: dropped, no answer")

        // A locked owner device: it validates by the roster copy's codeLogins.
        mg.closeAll()
        check(await eventually { mg.openSessions == 0 }, "asks: the member's session with the unlocked owner ends")
        let hash = CodeAsks.loginHash(host: "auto-code.example", username: "otto")
        let (ag3, _) = guest(android)
        await ag3.connect(hostAt)
        check(await eventually { android.store.main.codeLogins() == [hash] && android.store.main.keptMembers().contains { $0.id == memberId } },
              "asks: codeLogins come with device_package / device_same and are kept beside members")
        ag3.closeAll()
        let lh = try LockedSyncHost(identity: android.identity, main: android.store.main, blobs: nil,
                                    noteKey: try android.key.publicKey(), name: android.name, advertise: false,
                                    loopbackOnly: true, tailcat: nil)
        let lockedAt = ep(try await lh.start())
        try await scanOnly(lockedHost: lockedAt, unlockedHost: hostAt, member: m, owner: owner)
        let ask4 = CodeAsks.shared.ask(host: "auto-code.example", username: "otto")
        let (askG, _) = guest(m)
        await askG.connect(lockedAt)
        check(await eventually { CodeAsks.shared.asks().contains { $0.id == ask4 && $0.member == m.name } },
              "asks: a locked owner takes the ask from share_hello")
        try await Task.sleep(nanoseconds: 500_000_000)
        check(askG.openSessions == 1, "asks: share_held with the ask keeps the session open")
        let lockedAuth = android.auth.count
        let own = try await android.quick.codeForAsk(site: "auto-code.example", username: "otto", member: m.name, theirs: nil)
        let joined = try await android.quick.codeForAsk(site: "auto-code.example", username: "otto", member: m.name, theirs: macPiece)
        check(own?.piece == 3 && joined.map { try? totpCode(totp: $0, unixSeconds: 59).code } == whole
              && android.auth.count == lockedAuth + 2,
              "asks: a locked Send code (one check each): its own piece alone, or joined with another device's piece")
        check(CodeAsks.shared.give(ask4, totp: joined!), "asks: the joined code goes")
        check(await eventually { CodeAsks.shared.status(ask4)?.state == .given }, "asks: the member gets it from the locked host's session")
        check(await eventually { askG.openSessions == 0 }, "asks: answered, the session closes")
        let ask5 = CodeAsks.shared.ask(host: "auto-new.example", username: "nat")
        await askG.connect(lockedAt)
        try await Task.sleep(nanoseconds: 500_000_000)
        check(!CodeAsks.shared.asks().contains { $0.id == ask5 } && askG.openSessions == 0,
              "asks: a locked owner drops an ask for a login not in codeLogins: share_held, closed")
        lh.stop()
        CodeAsks.shared.onGiven(nil)
        await mg.connect(hostAt)
        check(await eventually { mg.openSessions == 1 }, "the member connects to the owner again")

        print("-- automatic sync: the decoy, a stranger, a QR meanwhile")
        // A stranger: pins the owner, but is not in its roster nor a member.
        let stranger = Device("Stranger")
        try stranger.store.main.publish(mac.stored.vault)
        try stranger.store.main.saveRoster(device: 2, roster: [1: try mac.identity.publicKey(), 2: try stranger.identity.publicKey()])
        let servedBefore = h.servedCount
        let (sg, se) = guest(stranger)
        await sg.connect(hostAt)
        try await Task.sleep(nanoseconds: 300_000_000)
        check(se.seen.isEmpty && sg.openSessions == 0 && !exists(stranger.store.main.devicePackageURL)
              && h.servedCount == servedBefore, "a stranger is refused at the handshake, nothing shown")
        // A QR session on screen comes first.
        h.paused = true
        let (pg, pe) = guest(android)
        await pg.connect(hostAt)
        check(pe.seen.isEmpty, "while a QR is hosted, automatic connections are refused")
        h.paused = false
        // Added again on another of the owner's devices, under an id this one has not heard of.
        mg.closeAll()
        check(await eventually { mg.openSessions == 0 }, "added again: the member's session ends")
        let known = m.store.member.membership()!
        var newer = known
        newer.member = "a0b1c2d3e4f5a6b7c8d9e0f1a2b3c4d5"
        try m.store.member.saveMembership(newer)
        let (ng, ne) = guest(m)
        await ng.connect(hostAt)
        check(await eventually { ng.openSessions == 0 } && ne.count(.removed) == 0
              && m.store.member.membership()?.member == newer.member && exists(m.store.member.quickURL),
              "added again: an owner's device that has not heard of it does not say it was removed; it keeps everything")
        try m.store.member.saveMembership(known)
        await mg.connect(hostAt)
        check(await eventually { mg.openSessions == 1 }, "added again: known, it connects as before")
        // Removed while connected.
        try await owner.removeMember(memberId)
        check(await eventually { me.count(.removed) == 1 && m.store.member.membership() == nil },
              "a removed member gets share_removed and leaves (\"No longer shared\")")
        check(!exists(m.store.member.quickURL), "its shared logins are gone")
        check(m.store.memberBlobs.all.isEmpty, "and its shared files")
        mg.closeAll()

        // The decoy: a real member and a real device keep everything.
        let rm = Device("Auto Real Member")
        let rj = try await ShareTest.scan(owner, identity: mac.identity, rm)
        if case .success(.shared) = rj.guest {} else { check(false, "another member joins (\(rj.guest))") }
        try await rm.quick.lockedAdd(EntryList.new(site: "rm-save.example", username: "r", password: "r"), main: rm.store.main)
        try await android.quick.lockedAdd(EntryList.new(site: "android-save.example", username: "a", password: "a"),
                                          main: android.store.main)
        h.stop()
        a.lock()
        try mac.reload(); try phone.reload()
        let rmShip = rm.store.member.membership(), rmQuick = try Data(contentsOf: rm.store.member.quickURL)
        let dq = try await unlock(host: mac, guest: phone, vault: "not the name")
        check(await settled(dq) && dq.host.session.stored.isDecoy, "the Mac and the phone are in the decoy vault")
        let (dh, dAt) = try await host(dq.host, mac)
        let (dmg, dme) = guest(rm)
        await dmg.connect(dAt)
        // The decoy's own state has other members: the real member is not
        // pinned, so the handshake fails (nothing shown), as when the
        // owner is not on the network.
        try await Task.sleep(nanoseconds: 300_000_000)
        check(dme.seen.isEmpty && dmg.openSessions == 0, "a real member of a host in its decoy is not pinned there: nothing shown")
        let rmQuickNow = try Data(contentsOf: rm.store.member.quickURL)
        check(rm.store.member.membership() == rmShip && rmQuickNow == rmQuick
              && rm.store.member.queuedSaves().count == 1 && !exists(rm.store.member.pendingURL),
              "and keeps its membership, quick store and saves")
        let (dag, dae) = guest(android)
        await dag.connect(dAt)
        check(await eventually { dae.count(.synced) == 1 }, "a real locked device gets sync_none and sees the usual \"Synced\"")
        check(android.store.main.inboxItems().count == 1 && !exists(android.store.main.devicePackageURL),
              "and keeps its saves; no package")
        // [P4] The room of a home whose decoy is open answers the home's vault's mark and the decoy's:
        // the decoy's own devices and members say the decoy's.
        let decoyMark = ShareOps.mark(try dq.host.session.stored.vault.toBytes()), homeMark = dq.host.homeMark
        let decoyPeer = dq.host.session.stored.peers(except: dq.host.session.stored.deviceId).first
        check(homeMark != nil && homeMark != decoyMark && decoyPeer != nil, "the open decoy's mark is not the home's vault's")
        if let decoyPeer, let homeMark {
            check(SyncDoor.pick([dh], mark: decoyMark, peer: decoyPeer) === dh,
                  "[P4] a first message with the open decoy's mark, from a device of the decoy, is taken by that home's room")
            check(SyncDoor.pick([dh], mark: homeMark, peer: decoyPeer) === dh && SyncDoor.pick([dh], mark: "0000000000000000", peer: decoyPeer) == nil
                  && SyncDoor.pick([dh], mark: decoyMark, peer: Data(repeating: 7, count: decoyPeer.count)) == nil,
                  "[P4] the home's own mark is answered too; another mark, or a device the room does not know, is not")
        }
        let decoyHosts = await hosts(dq.host)
        check(!decoyHosts.contains("android-save.example") && !decoyHosts.contains("rm-save.example"),
              "the decoy took nothing in")
        // [R6] The Mac and the phone, linked with the decoy open on both: what goes between a vault's own
        // devices names the home (its real vault's mark), and is delivered as with the real vault open.
        if let homeMark {
            let dScan = ScanAsksSeen()
            CodePieces.shared.onScanAsk({ dScan.ask($0) }, end: { dScan.end($0) })
            let dAsk = CodePieces.shared.askScan(for: "rename", by: "Mac", mark: homeMark)
            let dScanGot = await eventually { dScan.asked.contains { $0.id == dAsk } }
            CodePieces.shared.endScanAsk(dAsk)
            let dScanEnd = await eventually { dScan.ended.contains(dAsk) }
            CodePieces.shared.onScanAsk({ _ in }, end: { _ in })
            check(dScanGot && dScanEnd, "[R6] decoy open on both: an ask to scan goes over their link (\(dScanGot), \(dScanEnd))")
            let dArrived = Gathered<CodePieces.Piece>()
            CodePieces.shared.onArrived { p in dArrived.add(p) }
            var dPiece = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Dl", account: "u")
            dPiece.piece = 1
            let dSent = CodePieces.shared.send([Credential(username: "u", password: "p", totp: dPiece)], host: "decoy-link.example", mark: homeMark)
            let dGot = await eventually { dArrived.all.contains { $0.host == "decoy-link.example" && $0.totp == dPiece && $0.mark == homeMark } }
            CodePieces.shared.onArrived { _ in }
            check(dSent && dGot, "[R6] decoy open on both: a code piece goes over their link, under the home's mark")
            CodePieces.shared.shown(host: "decoy-link.example", username: "u", mark: homeMark)
            let fwdId = UUID().uuidString
            CodeAsks.shared.allowForwarded { _, _, _ in true }
            CodePieces.shared.broadcastAsk(["t": "code_ask_fwd", "id": fwdId, "host": "decoy-ask.example", "username": "u", "member": "Pat",
                                            "left": 60, "mark": homeMark], id: fwdId)
            let fwdGot = await eventually(5) { CodeAsks.shared.asks().contains { $0.id == fwdId } }
            CodeAsks.shared.allowForwarded(nil)
            CodeAsks.shared.decline(fwdId)
            check(fwdGot, "[R6] decoy open on both: a member's ask for a code passed on reaches the other device")
        }
        // [P5-4] A bot that is a member of the decoy: what it is sent names the decoy (the session's own
        // vault), never the home's vault, and so it takes its grant.
        if let homeMark {
            let lure = EntryList.new(site: "decoybot.example", username: "d", password: "decoy-pass")
            try await dq.host.save(lure)
            try await dq.host.setShareKind("login", true)
            let dbot = Device("Auto Decoy Bot")
            let (_, dbotId) = try await LoginAsksTest.join(dq.host, dbot)
            let dask = LoginAsksTest.ask([lure.id])
            let daskId = dask["id"] as! String
            let db = try await LoginAsksTest.dial(dAt, dbot, member: dbotId, mark: decoyMark, extra: ["login_asks": [dask]])
            _ = try await db.next("share_package", 20)
            try db.send(["t": "share_done"])
            check(await eventually { LoginAsks.shared.asks().contains { $0.id == daskId } }, "[P5-4] a decoy's bot's ask reaches the device with the decoy open")
            _ = try LoginAsks.shared.allow(daskId, ids: [lure.id], minutes: 60, entries: dq.host.state.contents.entries,
                                           memberKey: try dbot.key.publicKey())
            let dgrant = try await db.next("login_grant")
            check(dgrant["mark"] as? String == decoyMark && dgrant["mark"] as? String != homeMark,
                  "[P5-4] its login_grant says the decoy's mark, the session's own vault's: a decoy's member gets its grant (\(dgrant["mark"] as? String == homeMark ? "the home's vault's mark" : "the decoy's"))")
            let dask2 = LoginAsksTest.ask([lure.id])
            try db.send(["t": "login_ask"].merging(dask2) { a, _ in a })
            let dask2Id = dask2["id"] as! String
            let taken2 = await eventually { LoginAsks.shared.asks().contains { $0.id == dask2Id } }
            if taken2 {
                LoginAsks.shared.decline(dask2Id)
                let dno = try await db.next("login_declined")
                check(dno["mark"] as? String == decoyMark, "[P5-4] and its login_declined the same")
            } else { check(false, "[P5-4] a second ask from the decoy's bot is taken") }
            db.ch.close()
            let marks = SessionMark(home: homeMark, session: decoyMark)
            check(marks.out(["t": "login_grant", "mark": homeMark])["mark"] as? String == decoyMark
                  && marks.out(["t": "x", "mark": "0000000000000000"])["mark"] as? String == "0000000000000000"
                  && marks.out(["t": "x"])["mark"] == nil
                  && SessionMark(home: homeMark, session: homeMark).out(["t": "x", "mark": homeMark])["mark"] as? String == homeMark
                  && SessionMark(home: homeMark, session: nil).out(["t": "x", "mark": homeMark])["mark"] as? String == homeMark,
                  "[P5-4] to a member the home's mark becomes the one its sync_hello said; another mark, none, and a member of the home's own vault are left as they are")
        }
        dh.stop()
        dq.lock()
        try mac.reload(); try phone.reload()

        print("-- automatic sync: two unlocked devices link")
        // The Mac unlocked on its own (its phone locks again); then the two
        // phones unlock together by QR while the Mac hosts automatic sync.
        let b = try await unlock(host: mac, guest: phone)
        check(await settled(b), "the Mac unlocks with the phone")
        b.guest.lock()
        let macAlone = b.host
        check(await eventually { b.hostState.value?.linkedTo == nil }, "the phone locks; the Mac stays unlocked")
        let (mh, macAt) = try await host(macAlone, mac)
        // An earlier section deleted the vault from the Android's slots
        // (its main vault's files stayed): put its copy back.
        if try android.load("main") == nil { try android.store.save(android.stored) }
        try phone.reload(); try android.reload()
        let c = try await unlock(host: phone, guest: android)
        check(await settled(c), "a QR unlock still works while automatic sync runs")
        // The Android (id 3) waits before it connects to the Mac (id 1); the
        // Mac connects to it at once meanwhile, so the Android does not link.
        let (ah, androidAt) = try await host(c.guest, android)
        let (hg, he) = guest(android, unlocked: c.guest, yield: 2)
        let waiting = Task { await hg.connect(macAt) }
        try await Task.sleep(nanoseconds: 300_000_000)
        check(he.seen.isEmpty && !c.guest.isLinked(to: 1), "the higher device id does not connect at once")
        let (lg, le) = guest(mac, unlocked: macAlone)
        await lg.connect(androidAt)
        check(await eventually { le.count(.linked) == 1 && macAlone.isLinked(to: 3) && c.guest.isLinked(to: 1) },
              "the lower id connects at once and the two unlocked devices link")
        // An ask to scan goes over a link between unlocked devices too.
        let linkScan = ScanAsksSeen()
        CodePieces.shared.onScanAsk({ linkScan.ask($0) }, end: { linkScan.end($0) })
        let linkAsk = CodePieces.shared.askScan(for: "rename", by: "Mac")
        let linkScanGot = await eventually { linkScan.asked.contains { $0.id == linkAsk } }
        CodePieces.shared.endScanAsk(linkAsk)
        let linkScanEnd = await eventually { linkScan.ended.contains(linkAsk) }
        check(linkScanGot && linkScanEnd && linkScan.asked.count == 1,
              "scan ask: over a link, once, and its end (scan_ask, scan_ask_end)")
        CodePieces.shared.onScanAsk({ _ in }, end: { _ in })
        // Codes need two devices (SPEC.md 6.23): a piece goes over a link between unlocked devices too.
        let linkArrived = Box<[CodePieces.Piece]>()
        linkArrived.value = []
        CodePieces.shared.onArrived { p in linkArrived.value = (linkArrived.value ?? []) + [p] }
        var linkPiece = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Gh", account: "u")
        linkPiece.piece = 1
        let linkSent = CodePieces.shared.send([Credential(username: "u", password: "p", totp: linkPiece)], host: "link-code.example")
        let linkGot = await eventually { (linkArrived.value ?? []).contains { $0.host == "link-code.example" && $0.totp == linkPiece } }
        check(linkSent && linkGot, "codes: a piece sent after a browser Get goes over the link between two unlocked devices")
        let linkWaiting = CodePieces.shared.unacked
        CodePieces.shared.shown(host: "link-code.example", username: "u")
        let linkAcked = await eventually { CodePieces.shared.unacked == linkWaiting - 1 }
        check(linkWaiting >= 1 && linkAcked,
              "codes: shown there, its acknowledgement comes back over the link")
        CodePieces.shared.onArrived { _ in }
        _ = await waiting.value
        check(he.seen.isEmpty && hg.openSessions == 0, "the higher id, after its wait, finds the link and does not connect")
        // The phone (id 2) and the Mac (id 1): the Mac does not connect, so
        // the phone links after its wait.
        let (ph, phoneAt) = try await host(c.host, phone)
        let (yg, ye) = guest(phone, unlocked: c.host, yield: 1)
        let started = Date()
        await yg.connect(macAt)
        check(Date().timeIntervalSince(started) >= 1 && ye.count(.linked) == 1
              && macAlone.isLinked(to: 2) && c.host.isLinked(to: 1),
              "the higher id links after its wait when no link exists by then")
        try await macAlone.save(EntryList.new(site: "auto-link.example", username: "l", password: "link-pw"))
        check(await eventually {
            let x = await hosts(c.host), y = await hosts(c.guest)
            return x.contains("auto-link.example") && y.contains("auto-link.example")
        },
              "a change on the Mac reaches the phone over the automatic link, and the phone's QR peer")
        check(await eventually { await hosts(macAlone).contains("android-save.example") },
              "and the Mac gets what the phones had")
        let (lg2, le2) = guest(mac, unlocked: macAlone)
        await lg2.connect(phoneAt)
        check(le2.seen.isEmpty, "an already linked device does not connect again")
        mh.stop(); ph.stop(); ah.stop()
        macAlone.lock()
        c.lock()
        b.server.stop()
        try mac.reload(); try phone.reload(); try android.reload()

        try await reminder()
    }

    /// The daily reminder about saves that have not synced yet.
    static func reminder() async throws {
        print("-- daily reminder: saves not synced yet")
        check(UnsyncedReminder.text(1, device: "phone")
              == "1 password saved on this phone hasn't synced yet. Open Vulti near your other devices to sync them."
              && UnsyncedReminder.text(3, device: "Mac")
              == "3 passwords saved on this Mac haven't synced yet. Open Vulti near your other devices to sync them.",
              "the reminder's text, one and many")
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: "Europe/Berlin")!
        func at(_ d: Int, _ h: Int) -> Date { cal.date(from: DateComponents(year: 2026, month: 3, day: d, hour: h))! }
        let late = UnsyncedReminder.fireDates(oldest: at(2, 9), now: at(2, 9), calendar: cal)
        check(late.first == at(3, 10) && late.count == UnsyncedReminder.days && late[1] == at(4, 10),
              "a save at 09:00 is reminded at 10:00 the next day (12 hours old), then daily")
        let early = UnsyncedReminder.fireDates(oldest: at(1, 20), now: at(2, 9), calendar: cal)
        check(early.first == at(2, 10), "a save from 20:00 the evening before is reminded at 10:00")
        let old = UnsyncedReminder.fireDates(oldest: at(1, 8), now: at(5, 11), calendar: cal)
        check(old.first == at(6, 10), "never in the past: the next 10:00")
        let d = Device("Reminder Phone")
        try d.store.main.publish(mac.stored.vault)
        check(UnsyncedReminder.plan(d.store.main) == nil, "an empty inbox reminds nothing")
        try await d.quick.lockedAdd(EntryList.new(site: "remind.example", username: "r", password: "r"), main: d.store.main)
        try await d.quick.lockedAdd(EntryList.new(site: "remind2.example", username: "r", password: "r"), main: d.store.main)
        check(UnsyncedReminder.plan(d.store.main)?.count == 2 && d.auth.count == 2,
              "an owner device with saves waiting is reminded, counting them without an approval")
        UnsyncedReminder.setOn(false, main: d.store.main)
        check(UnsyncedReminder.plan(d.store.main) == nil && !UnsyncedReminder.isOn(d.store.main), "the setting turns it off")
        UnsyncedReminder.setOn(true, main: d.store.main)
        check(UnsyncedReminder.isOn(d.store.main) && UnsyncedReminder.plan(d.store.main) != nil, "and on again (the default)")
        try FileManager.default.createDirectory(at: d.store.member.dir, withIntermediateDirectories: true)
        try FileManager.default.copyItem(at: phone.store.main.vaultURL, to: d.store.member.vaultURL)
        try Membership(member: "m", from: "x", seq: 1, key: Data(), roster: [:], owner: nil, mark: "0000000000000000")
            .json().write(to: d.store.member.membershipURL)
        check(UnsyncedReminder.plan(d.store.main) == nil, "a device with a membership is not reminded")
    }

    /// Advertising and browsing for `auto=1`, on the real network stack.
    static func bonjour() async throws {
        let s = try await unlock(host: mac, guest: phone)
        _ = await settled(s)
        let h = try AutoSyncHost(device: s.host, identity: mac.identity, from: mac.name)
        _ = try await h.start()
        let seen = Box<NWEndpoint>()
        // Only this host: a Vulti app running on the same network advertises too.
        let mine = h.serviceName
        let browser = AutoSyncBrowser { e in
            if case .service(let name, _, _, _) = e, name == mine { seen.value = e }
        }
        browser.start()
        let found = await eventually(8) { seen.value != nil }
        browser.stop()
        if let e = seen.value, case .service(let name, _, _, _) = e {
            check(name.count == 16 && name.allSatisfy { "0123456789abcdef".contains($0) },
                  "Bonjour: an automatic host is found by its auto=1 record, named by 16 random hex characters")
            let (g, ev) = guest(android)
            await g.connect(e)
            check(await eventually { ev.count(.synced) == 1 }, "Bonjour: a locked device syncs with the host it found")
            check(ev.count(.route("local")) == 1, "and its \"Synced\" line says local")
            g.closeAll()
        } else {
            print("note Bonjour browsing found nothing here (found=\(found)); the rest connects directly")
        }
        h.stop()
        s.lock()
        try mac.reload(); try phone.reload()
    }
}
