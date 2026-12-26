// "Records while locked" and "A member, while locked" (docs/APP-PROTOCOL.md),
// as android/engine-test/RecordsTests.kt runs them: every change keeps going
// from device to device, locked or not; a locked device keeps what came in
// its inbox log, and its next unlock merges it; a member's saves reach a
// locked owner device, which carries them to an unlocked one.
import Foundation
import Network

enum RecordsTest {
    /// How many records of `log` the holder of `summary` lacks; -1: not known.
    static func lacking(_ log: Data?, _ summary: Data?) -> Int {
        guard let log, let summary, let l = try? VaultLog.fromBytes(bytes: log),
              let d = try? l.deltaFor(theirSummary: summary), let j = try? Wire.parse(d) else { return -1 }
        return (j["records"] as? [Any])?.count ?? -1
    }

    /// The same for an unlocked device's log.
    static func lacking(_ d: UnlockedDevice, _ summary: Data?) async -> Int {
        guard let summary, let delta = try? await d.session.delta(for: summary), let j = try? Wire.parse(delta) else { return -1 }
        return (j["records"] as? [Any])?.count ?? -1
    }

    static func mainLog(_ d: Device) -> Data? { try? Data(contentsOf: d.store.main.mainLogURL) }
    static func has(_ d: UnlockedDevice, _ site: String) async -> Bool { await AutoSyncTest.hosts(d).contains(site) }

    /// `log_more`: after its first summary a side says only the ids that are new, to a side that reads it.
    static func more() async {
        print("-- records while locked: log_more")
        final class Side: @unchecked Sendable {
            let lock = NSLock()
            var ids = RecordsExchange.Ids(records: [], retired: [])
            var out: [JSON] = []
            var asked: [RecordsExchange.Ids] = []
            lazy var exchange = RecordsExchange(
                send: { [unowned self] m in self.lock.withLock { self.out.append(m) } },
                mine: { [unowned self] in self.lock.withLock { self.ids.summary } },
                partsFor: { [unowned self] s in
                    self.lock.withLock { self.asked.append(RecordsExchange.Ids(s)!) }
                    return [Data(#"{"records":[],"retired":{}}"#.utf8)]
                },
                take: { _ in })
            func sent() -> [JSON] { lock.withLock { defer { out = [] }; return out } }
        }
        func id(_ n: Int) -> String { String(format: "%064x", n) }
        let a = Side(), b = Side()
        a.ids = .init(records: Set((1...500).map(id)), retired: Set((501...3000).map(id)))
        b.ids = a.ids
        await a.exchange.announce()
        let first = a.sent()
        check(first.count == 1 && first[0].t == "log_summary" && (first[0]["more"] as? NSNumber)?.intValue == 1,
              "the first is the whole summary, and says this side reads log_more")
        _ = await b.exchange.handle(first[0])
        check(b.sent().map(\.t) == ["records"] && b.asked.last == a.ids, "the other side answers it as before")
        // Before the other side has said it reads log_more, a change is the whole summary again.
        a.ids.records.insert(id(4000))
        await a.exchange.announce()
        check(a.sent().map(\.t) == ["log_summary"], "to a side that has not said so, a change is the whole summary")
        await b.exchange.announce()
        let theirs = b.sent()
        _ = await a.exchange.handle(theirs[0])
        _ = a.sent()
        // A save, and a reconcile that retires a record.
        a.ids.records.insert(id(4001))
        a.ids.records.remove(id(7))
        a.ids.retired.insert(id(7))
        await a.exchange.announce()
        let more = a.sent()
        let said = more.first.flatMap { try? $0.bytes("summary") }.flatMap(RecordsExchange.Ids.init)
        check(more.count == 1 && more[0].t == "log_more" && said == .init(records: [id(4001)], retired: [id(7)])
              && (said?.summary?.count ?? .max) < 400,
              "then a change is only the ids that are new: \(more.first?.t ?? "none"), \(said?.summary?.count ?? -1) bytes")
        _ = await b.exchange.handle(first[0])
        _ = b.sent()
        _ = await b.exchange.handle(more[0])
        var whole = RecordsExchange.Ids(records: Set((1...500).map(id)), retired: Set((501...3000).map(id)))
        whole.add(said!)
        check(b.asked.last == whole && b.sent().isEmpty,
              "the other side adds them to what it was told, and sends nothing when nothing is lacking")
        await a.exchange.announce()
        check(a.sent().isEmpty, "nothing is said when nothing changed")
        // Another log altogether (an id is gone): the whole summary.
        a.ids.retired.remove(id(600))
        await a.exchange.announce()
        check(a.sent().map(\.t) == ["log_summary"], "a summary that lost an id is said whole")
        // A side from before: its summary does not say it reads log_more.
        let c = Side(), old = Side()
        c.ids = .init(records: [id(1)], retired: [])
        old.ids = c.ids
        await old.exchange.announce()
        var from = old.sent()[0]
        from["more"] = nil
        _ = await c.exchange.handle(from)
        await c.exchange.announce()
        c.ids.records.insert(id(2))
        await c.exchange.announce()
        check(c.sent().map(\.t) == ["records", "log_summary", "log_summary"], "a side from before is always sent the whole summary")
        // log_more with no summary before it: nothing to add to.
        let d = Side()
        _ = await d.exchange.handle(more[0])
        check(d.asked.isEmpty && d.sent().isEmpty, "log_more with no summary before it is left alone")
    }

    /// A stream that hands each write to the network only when told to.
    final class HeldStream: ByteStream, @unchecked Sendable {
        let viaTailcat = false
        private let lock = NSLock()
        private var held: [(Data, @Sendable (Error?) -> Void)] = []
        private(set) var frames: [Data] = []
        func start(timeout: Double) async throws {}
        func write(_ data: Data, final: Bool, completion: @escaping @Sendable (Error?) -> Void) {
            lock.withLock { held.append((data, completion)) }
        }
        func read(_ count: Int) async throws -> Data { try await OneShot<Data>().wait() }
        /// When it was closed: what is still held then never leaves.
        private(set) var closed: Date?
        func cancel() { lock.withLock { if closed == nil { closed = Date() }; held = [] } }
        var closedAt: Date? { lock.withLock { closed } }
        var waiting: Int { lock.withLock { held.count } }
        /// The oldest write leaves.
        func release() {
            let next: (Data, @Sendable (Error?) -> Void)? = lock.withLock {
                guard !held.isEmpty else { return nil }
                let n = held.removeFirst()
                frames.append(n.0)
                return n
            }
            next?.1(nil)
        }
        var sent: [Data] { lock.withLock { frames } }
    }

    /// "Two queues": what a person waits on goes before sync, one frame at a time.
    static func queues() async throws {
        print("-- two queues: priority before sync")
        let a = SoftwareIdentity(), b = SoftwareIdentity()
        let initiator = try SessionInitiator(purpose: .sync, identity: a)
        let responder = try SessionResponder(qr: initiator.qr(), identity: b, allowedPeers: nil)
        let done = try initiator.finish(response: responder.response(), allowedPeers: nil)
        let reading = try responder.complete(finishMessage: done.finishMessage)
        let stream = HeldStream()
        let ch = SecureChannel(conn: FramedConnection(stream: stream), session: done.session, peerName: "test", raw: true, packs: true)
        try ch.send(["t": "inbox", "n": 1])
        check(stream.waiting == 1, "with nothing ahead of it a message goes to the network at once")
        try ch.send(["t": "log_summary", "n": 2])
        try ch.send(["t": "activity", "n": 3])
        try ch.send(["t": "code_piece", "n": 4])
        try ch.send(["t": "records", "n": 5])
        try ch.send(["t": "scan_ask", "n": 6])
        check(stream.waiting == 1, "behind a frame still going out, the rest wait: one frame is with the network at a time")
        for _ in 0..<6 {
            stream.release()
            _ = await eventually(2) { stream.waiting == 1 }
        }
        _ = await eventually(2) { stream.sent.count == 6 }
        // Opened in the order they left: seal order is still send order.
        let order: [String] = stream.sent.compactMap { frame in
            guard frame.count > 4, let plain = try? reading.open(ciphertext: frame.dropFirst(4)),
                  let m = try? Wire.parseRawPlain(plain) else { return nil }
            return m.t
        }
        check(order == ["inbox", "code_piece", "scan_ask", "log_summary", "activity", "records"],
              "a code's piece and an ask to scan go before every sync message that waits: \(order)")
        try ch.send(["t": "ping"])
        check(stream.waiting == 1, "and with the queues empty a message goes at once again")
        ch.close()
    }

    /// `closeSoon` with a slow network: what was queued still leaves, and the
    /// connection closes after it, though the flow that sent it has returned
    /// and nothing else keeps the channel.
    static func lastWord() async throws {
        print("-- closeSoon: the last message leaves first")
        func opened(_ stream: HeldStream) throws -> (SecureChannel, SecureSession) {
            let initiator = try SessionInitiator(purpose: .share, identity: SoftwareIdentity())
            let responder = try SessionResponder(qr: initiator.qr(), identity: SoftwareIdentity(), allowedPeers: nil)
            let done = try initiator.finish(response: responder.response(), allowedPeers: nil)
            return (SecureChannel(conn: FramedConnection(stream: stream), session: done.session, peerName: "test", raw: true),
                    try responder.complete(finishMessage: done.finishMessage))
        }
        let stream = HeldStream()
        weak var gone: SecureChannel?
        /// As a share's guest ends: the progress, `share_done`, closeSoon, return.
        func flow() throws -> SecureSession {
            let (ch, reading) = try opened(stream)
            gone = ch
            try ch.send(["t": "share_progress"])
            try ch.send(["t": "share_done"])
            ch.closeSoon()
            return reading
        }
        let reading = try flow()
        try await Task.sleep(nanoseconds: 1_500_000_000)
        check(stream.closedAt == nil && stream.waiting == 1, "the connection stays open while a message still waits to leave")
        stream.release()
        check(await eventually(2) { stream.waiting == 1 }, "the last message goes to the network once the one before it has left")
        let left = Date()
        stream.release()
        let order: [String] = stream.sent.compactMap { frame in
            (try? reading.open(ciphertext: frame.dropFirst(4))).flatMap { try? Wire.parseRawPlain($0) }?.t
        }
        check(order == ["share_progress", "share_done"], "both arrive, in order: \(order)")
        check(await eventually(5) { stream.closedAt != nil } && stream.closedAt!.timeIntervalSince(left) > 0.5,
              "then the connection closes, a moment after the last message left")
        check(await eventually(2) { gone == nil }, "and the channel is let go")

        // A network that takes nothing does not hold the connection for ever.
        let stuck = HeldStream()
        func stall() throws {
            let (ch, _) = try opened(stuck)
            gone = ch
            try ch.send(["t": "share_progress"])
            try ch.send(["t": "share_done"])
            ch.closeSoon(within: 1)
        }
        try stall()
        check(await eventually(4) { stuck.closedAt != nil && gone == nil }, "a network that takes nothing is closed in time, and the channel let go")
    }

    static func run() async throws {
        try await queues()
        try await lastWord()
        await more()
        print("-- records while locked")
        for d in [mac, phone, android] {
            try d.reload()
            try d.store.setVault(d.stored)
            d.store.main.removeItems(d.store.main.inboxEntries(limit: Int.max).map(\.url))
            d.store.main.dropInboxLog()
        }
        check([mac, phone, android].allSatisfy { d in
            let s = try? d.stored.log.summary()
            return lacking(try? d.stored.log.toBytes(), d.store.main.heldSummary()) == 0
                && lacking(mainLog(d), s) == 0 && (try? d.stored.log.count()) == (try? VaultLog.fromBytes(bytes: mainLog(d)!).count())
        },
              "each device keeps a plain copy of its main vault's log, written when the vault is saved")
        let fresh = Device("Records Fresh")
        try fresh.store.setVault(mac.stored.vault)
        check(mainLog(fresh).flatMap { try? VaultLog.fromBytes(bytes: $0).count() } == 0 && fresh.store.main.heldSummary() != nil,
              "a vault that just became the main vault has an empty copy")
        fresh.store.main.clearSyncFiles()
        check(fresh.store.main.heldSummary() == nil, "a device with no copy (an older install) sends no log_summary")

        // ---- a change on an unlocked device reaches a locked one, into its inbox log ----
        let a = try await unlock(host: mac, guest: phone)
        check(await settled(a), "the Mac and the phone unlock")
        try await Task.sleep(nanoseconds: 1_100_000_000) // a change in the second the Android last saved counts as seen
        let x = EntryList.new(site: "records-first.example", username: "x", password: "f1rst")
        try await a.host.save(x)
        check(await settled(a), "the phone has it")
        let (h, hAt) = try await AutoSyncTest.host(a.host, mac)
        let (ag, _) = LockedInboxTest.lockedGuest(android)
        await ag.connect(hAt)
        check(await eventually {
            let lack = await lacking(a.host, android.store.main.heldSummary())
            return android.store.main.inboxLogCount > 0 && lack == 0
        }, "the locked Android took what it lacked of the log into its inbox log (\(android.store.main.inboxLogCount) records)")
        check(await eventually { android.store.main.news >= 1 },
              "and the host counts the new login for its locked home (\(android.store.main.news))")

        // ---- a change made while the locked Android is connected reaches it at once, with no new session ----
        let inboxBefore = android.store.main.inboxLogCount
        try await a.host.save(EntryList.new(site: "records-pushed.example", username: "p", password: "pu5hed"))
        check(await eventually {
            let lack = await lacking(a.host, android.store.main.heldSummary())
            return android.store.main.inboxLogCount > inboxBefore && lack == 0
        }, "a change on the Mac while the locked Android is connected reaches its inbox log on the same session")
        ag.closeAll()

        // ---- the Mac and the phone lock: the Mac still sends what it holds, from its copy ----
        let y = EntryList.new(site: "records-second.example", username: "y", password: "s3cond")
        try await a.host.save(y)
        check(await settled(a), "the phone has the second")
        h.stop()
        a.lock()
        try mac.reload(); try phone.reload()
        check(lacking(mainLog(mac), android.store.main.heldSummary()) > 0,
              "the Android lacks the Mac's latest change while it is away")
        let (mh, mAt) = try await LockedInboxTest.lockedHost(mac)
        let (ag2, _) = LockedInboxTest.lockedGuest(android)
        await ag2.connect(mAt)
        check(await eventually { lacking(mainLog(mac), android.store.main.heldSummary()) == 0 },
              "two locked devices: the Mac sends the Android what it lacks, from the copy of its log")
        check(await eventually { lacking(mainLog(android), mac.store.main.heldSummary()) == 0 },
              "and the Mac lacks nothing of the Android's")
        let held = android.store.main.inboxLogCount
        ag2.closeAll()
        mh.stop()
        try await Task.sleep(nanoseconds: 200_000_000)

        // ---- the Android unlocks: the inbox log joins its vault and goes ----
        let b = try await unlock(host: phone, guest: android)
        check(await settled(b), "the phone and the Android unlock")
        check(!AutoSyncTest.exists(android.store.main.inboxLogURL), "the Android's unlock merged its inbox log (\(held) records) and deleted it")
        let first = await has(b.guest, "records-first.example"), second = await has(b.guest, "records-second.example")
        check(first && second, "both changes are in its vault")
        check(android.store.main.news == 0, "nothing is news after the unlock")
        check(android.store.main.newsNotes().isEmpty && !AutoSyncTest.exists(android.store.main.newsNotesURL),
              "and the list of what changed went with the count")
        b.lock()
        try await Task.sleep(nanoseconds: 300_000_000)
        android.store.level()
        let times = [android.store.main.mainLogURL, android.store.main.activityURL]
            .map { (try? FileManager.default.attributesOfItem(atPath: $0.path))?[.modificationDate] as? Date }
        check(times[0] != nil && times[0] == times[1], "the copy of the log is levelled with the other files beside the main vault")
        try phone.reload(); try android.reload()

        // ---- records that come in the locked role while the vault is open join it, not the next unlock ----
        let c = try await unlock(host: mac, guest: phone)
        check(await settled(c), "late: the Mac and the phone unlock")
        try await c.host.save(EntryList.new(site: "records-late.example", username: "l", password: "l4te"))
        check(await settled(c), "late: the phone has the Mac's newest login")
        let parts = (try? await c.host.session.deltaParts(for: android.store.main.heldSummary() ?? Data())) ?? []
        // The Android's vault open with no link, as just after an unlock with a device that lacks it.
        let solo = try await UnlockedDevice.start(stored: android.stored, unlocked: c.host.session.unlocked, store: android.store,
                                                  outcome: nil, quick: nil, grant: nil, onState: { _ in })
        let early = await has(solo, "records-late.example")
        check(!early && !parts.isEmpty, "late: the Android's open vault lacks it")
        // As a session the Android opened while locked does, still open after the unlock.
        for p in parts where android.store.main.takeRecords(p) > 0 { await OpenVault.drain(android.store.main.dir) }
        check(await eventually { await has(solo, "records-late.example") } && !AutoSyncTest.exists(android.store.main.inboxLogURL),
              "late: records that reach it in the locked role join the open vault at once, and the inbox log goes")
        solo.lock()
        c.lock()
        try await Task.sleep(nanoseconds: 300_000_000)
        try mac.reload(); try phone.reload(); try android.reload()

        try await activity(x)
        try await members(x)
    }

    /// Gets and fills of `site` in `d`'s activity list.
    static func gets(_ d: UnlockedDevice, _ site: String) async -> Int {
        await d.session.contents.activity.filter { ($0.kind == "get" || $0.kind == "fill") && $0.site.contains(site) }.count
    }

    /// "Activity while locked", as android/engine-test/RecordsTests.kt runs it:
    /// a locked Get and use on C (the Android) reach the vault before C unlocks.
    static func activity(_ x: Entry) async throws {
        print("-- activity while locked")
        let cId = android.stored.deviceId
        // C's quick tier as the apps and the AutoFill extensions have it: its Gets and uses go into its box.
        let cQuick = QuickTier(url: android.store.quickURL, sharedURL: android.store.member.quickURL, key: android.key,
                               auth: android.auth, activity: android.store.main)
        let heldBefore = phone.store.main.peerBoxes()[cId]?.seq ?? 0
        try await Task.sleep(nanoseconds: 1_100_000_000) // C's box changes in a later second: a higher number
        let usedAt = VaultOps.now()
        let found = try await cQuick.get(site: x.host) ?? []
        check(!found.isEmpty, "activity: locked C's Get finds the login")
        await cQuick.used(site: x.host, username: x.username)
        check(android.store.main.useNotes().count == 1, "activity: the use is noted for C's own Recent too")
        // Filled on a site it is not saved for (SPEC.md 6.32): noted in the box as well.
        let notedAlt = await cQuick.usedOn(site: x.host, username: x.username, page: "https://login.alt-site.example/signin")
        let notedOwn = await cQuick.usedOn(site: x.host, username: x.username, page: "www." + x.host)
        check(notedAlt && !notedOwn,
              "alternate site: a locked fill on another site is noted; on the login's own site, nothing")

        // Two locked devices: B keeps C's box.
        let (bh, bAt) = try await LockedInboxTest.lockedHost(phone)
        let (cg, _) = LockedInboxTest.lockedGuest(android)
        await cg.connect(bAt)
        check(await eventually { (phone.store.main.peerBoxes()[cId]?.seq ?? 0) > heldBefore },
              "activity: two locked devices: B keeps C's newer activity box (\(phone.store.main.peerBoxes().keys.sorted()))")
        check(await eventually { android.store.main.peerBoxes()[phone.stored.deviceId] != nil },
              "activity: and C keeps B's, to pass on")
        cg.closeAll()
        bh.stop()
        let size = Int(activityBoxSize())
        let anyBox = Data(repeating: 1, count: size)
        check(!phone.store.main.keepPeerBox(device: phone.stored.deviceId, seq: .max, box: anyBox, myId: phone.stored.deviceId)
              && !phone.store.main.keepPeerBox(device: 9, seq: .max, box: anyBox, myId: phone.stored.deviceId)
              && !phone.store.main.keepPeerBox(device: cId, seq: .max, box: Data(count: 10), myId: phone.stored.deviceId)
              && !phone.store.main.keepPeerBox(device: cId, seq: 1, box: anyBox, myId: phone.stored.deviceId),
              "activity: a box is kept only for another device of the roster, of the right size, and newer")
        let file = try Wire.parse(try Data(contentsOf: phone.store.main.peerActivityURL))
        check(Set(file.keys) == ["v", "boxes", "own"] && (file["boxes"] as? [String: Any])?[String(cId)] != nil,
              "activity: activity-peers.json holds the boxes by device id, and B's own seq")

        // A and B unlock, C still locked: B's upkeep reads C's box into the vault, and the link brings it to A.
        let a = try await unlock(host: mac, guest: phone)
        check(await settled(a), "activity: A and B unlock, C still locked")
        check(await eventually { await gets(a.host, x.host) == 1 }, "activity: A shows C's locked Get (B kept C's box)")
        check(await eventually { (a.host.recentUses()[x.id] ?? 0) >= usedAt },
              "activity: and C's locked use of the login is in A's Recent (\(a.host.recentUses()[x.id] ?? 0) >= \(usedAt))")
        let usedA = await a.host.session.contents.activity.contains { $0.kind == EntryList.usedEvent }
        let usedB = await a.guest.session.contents.activity.contains { $0.kind == EntryList.usedEvent }
        check(!usedA && !usedB, "activity: a use is Recent, never a line of activity")
        check(await eventually {
            let onA = await a.host.session.contents.entries.first { $0.id == x.id }?.altHosts
            let onB = await a.guest.session.contents.entries.first { $0.id == x.id }?.altHosts
            return onA == ["alt-site.example"] && onB == ["alt-site.example"]
        }, "alternate site: the unlock adds the site to the login, on both devices")
        let altA = await a.host.session.contents.activity.contains { $0.kind == EntryList.altSiteEvent }
        check(!altA, "alternate site: never a line of activity")

        // B locks; A stays unlocked. Another locked Get on C, carried by locked B to unlocked A.
        a.guest.lock()
        try phone.reload()
        // The same site again (C's quick store may still be the package an
        // unlocked host sent it, without the second login): a second Get.
        let seqBefore = phone.store.main.peerBoxes()[cId]?.seq ?? 0
        check(!(try await cQuick.get(site: x.host) ?? []).isEmpty, "activity: another locked Get on C")
        let (bh2, b2At) = try await LockedInboxTest.lockedHost(phone)
        let (cg2, _) = LockedInboxTest.lockedGuest(android)
        await cg2.connect(b2At)
        check(await eventually { (phone.store.main.peerBoxes()[cId]?.seq ?? 0) > seqBefore }, "activity: B keeps C's newer box")
        cg2.closeAll()
        bh2.stop()
        try await Task.sleep(nanoseconds: 300_000_000)
        let (h, hAt) = try await AutoSyncTest.host(a.host, mac)
        let (bg, _) = LockedInboxTest.lockedGuest(phone)
        await bg.connect(hAt)
        check(await eventually { await gets(a.host, x.host) == 2 }, "activity: locked B carried it to unlocked A, with C away")
        check(mac.store.main.peerBoxes()[cId] != nil, "activity: and A keeps it, to read again at its next unlock")
        bg.closeAll()
        h.stop()
        a.lock()
        try mac.reload(); try phone.reload()
        try await Task.sleep(nanoseconds: 300_000_000)

        // C unlocks: its own box holds the same Gets, each shown once.
        let c = try await unlock(host: mac, guest: android)
        check(await settled(c), "activity: C unlocks")
        try await Task.sleep(nanoseconds: 1_500_000_000)
        let cGets = await gets(c.guest, x.host), aGets = await gets(c.host, x.host)
        check(cGets == 2 && aGets == 2,
              "activity: C's own unlock reads the same Gets again: each shows once (\(cGets), \(aGets))")
        c.lock()
        try await Task.sleep(nanoseconds: 300_000_000)
        mac.store.level()
        let times = [mac.store.main.mainLogURL, mac.store.main.peerActivityURL]
            .map { (try? FileManager.default.attributesOfItem(atPath: $0.path))?[.modificationDate] as? Date }
        check(times[1] != nil && times[0] == times[1], "activity: the kept boxes are levelled with the other files beside the main vault")
        let other = Device("Records Boxes")
        try other.store.setVault(mac.stored.vault)
        try Data(contentsOf: mac.store.main.peerActivityURL).write(to: other.store.main.peerActivityURL)
        other.store.clearVault()
        check(!AutoSyncTest.exists(other.store.main.peerActivityURL), "activity: they go with the main vault's other files")
        try mac.reload(); try phone.reload(); try android.reload()
    }

    /// "A member, while locked".
    static func members(_ x: Entry) async throws {
        print("-- a member, while locked")
        let a = try await unlock(host: mac, guest: android)
        check(await settled(a), "the Mac and the Android unlock")
        let owner = a.host
        let m = Device("Rec Member")
        let join = try await ShareTest.scan(owner, identity: mac.identity, m)
        if case .success(.shared) = join.guest {} else { check(false, "a phone joins by the share QR (\(join.guest))") }
        let shared = await owner.session.contents.entries.first { $0.host == x.host && !$0.deleted }!
        try await owner.setShared(shared.id, true)
        let mId = m.store.member.membership()!.member
        check(await eventually { mac.store.main.keptMembers().contains { $0.id == mId } },
              "the unlocked main vault keeps its phone members beside the roster")
        let rosterJSON = try Wire.parse(try Data(contentsOf: mac.store.main.rosterURL))
        let kept = (rosterJSON["members"] as? [[String: Any]])?.first
        check(kept.map { Set($0.keys) } == ["id", "identity", "key", "at"], "id, identity, key and when it was added only: never a name")
        let (h, hAt) = try await AutoSyncTest.host(owner, mac)
        let (pg, _) = LockedInboxTest.lockedGuest(phone)
        await pg.connect(hAt)
        check(await eventually { phone.store.main.keptMembers().contains { $0.id == mId } },
              "the locked phone learned the member from the unlocked host's package")
        // Another of the vault's devices may not know yet of a member added or removed here: the later list counts.
        let main = phone.store.main
        let added = try Wire.parse(try Data(contentsOf: main.rosterURL))
        let at = (added["members"] as? [[String: Any]])?.first { $0["id"] as? String == mId }?["at"] as? NSNumber
        check((at?.uint64Value ?? 0) > 0 && added["membersGone"] != nil, "with when it was added, and who was removed")
        main.hearMembers(from: ["members": [JSON](), "membersGone": JSON()])
        check(main.keptMembers().contains { $0.id == mId }, "an older list of members, from another device, does not drop it")
        main.hearMembers(from: ["members": [JSON](), "membersGone": [mId: (at?.uint64Value ?? 0) + 1]])
        check(!main.keptMembers().contains { $0.id == mId }, "a later one that has it removed does")
        main.hearMembers(from: ["members": added["members"]!, "membersGone": added["membersGone"]!])
        main.hearMembers(from: ["members": added["members"]!])
        check(!main.keptMembers().contains { $0.id == mId }, "and an older one, or one from an older version, does not bring it back")
        try Wire.json(added).write(to: main.rosterURL, options: .atomic)
        // The member meets the unlocked Mac: its package carries the vault's devices' keys, the phone's too.
        let (mg0, _) = AutoSyncTest.guest(m)
        await mg0.connect(hAt)
        let phoneKey = try phone.key.publicKey()
        check(await eventually { m.store.member.peerKeys().contains(phoneKey) },
              "the member has the owner's devices' keys from the package (\(m.store.member.peerKeys().count))")
        mg0.closeAll()
        pg.closeAll()
        h.stop()
        a.lock()
        try mac.reload(); try android.reload()

        // A member's save reaches the locked phone, which keeps it as the member's.
        let (ph, pAt) = try await LockedInboxTest.lockedHost(phone)
        try await m.quick.lockedAdd(EntryList.new(site: "member.example", username: "mm", password: "m3mber"), main: m.store.main)
        let (mg, me) = AutoSyncTest.guest(m)
        await mg.connect(pAt)
        check(await eventually { phone.store.main.memberSaves().count == 1 } && phone.store.unsyncedCount() == 1,
              "the member's save reached the locked phone, kept as the member's (\(phone.store.main.memberSaves().count))")
        check(phone.store.main.memberSaves().first?.member == mId && phone.store.main.inboxEntries().first?.meta.carried == true,
              "marked with the member's id, as a carried copy")
        try await Task.sleep(nanoseconds: 500_000_000)
        check(m.store.member.queuedSaves().count == 1 && me.count(.removed) == 0 && mg.openSessions == 0,
              "the member keeps its own until an unlocked owner device takes it (share_held ends the session)")
        let changes = try await phone.quick.unsynced(main: phone.store.main).changes
        let rows = changes.map { "\($0.title)|\($0.username)|\($0.what)" }
        check(rows.contains("member.example|mm|Added") && changes.allSatisfy(\.carried),
              "the phone's locked home says what the member saved, from the note the member sealed to it: \(rows)")
        ph.stop()

        // At the phone's unlock the member's save waits for the member checks, then joins.
        let b = try await unlock(host: mac, guest: phone)
        check(await settled(b), "the Mac and the phone unlock")
        check(await eventually { await has(b.host, "member.example") && phone.store.main.memberSaves().isEmpty },
              "the phone's unlock takes the member's save in through the member checks, once the session is ready")
        let taken = await b.host.session.contents.entries.first { $0.host == "member.example" }
        check(await eventually {
            let s = ShareOps.state(await b.host.session.contents)
            return taken.map { s.all || s.ids.contains($0.id) } == true
        }, "the new login is shared at once, as a member's Add is")
        check(phone.store.unsyncedCount() == 0 && phone.store.main.doneList().count > 0, "and it is settled (done list)")
        b.lock()
        try mac.reload(); try phone.reload()

        // Carried by a locked device to an unlocked host.
        let (ah, aAt) = try await LockedInboxTest.lockedHost(android)
        try await m.quick.lockedAdd(EntryList.new(site: "member2.example", username: "m2", password: "m2-pw"), main: m.store.main)
        let (mg2, _) = AutoSyncTest.guest(m)
        await mg2.connect(aAt)
        // The member sends its first save again too: only an unlocked owner device's package lets it go.
        check(await eventually { android.store.main.memberSaves().count == 2 }, "a locked Android keeps the member's saves")
        check(m.store.member.queuedSaves().count == 2, "the member still has both")
        ah.stop()
        let c = try await unlock(host: mac, guest: phone)
        check(await settled(c), "the Mac and the phone unlock again")
        let (h2, h2At) = try await AutoSyncTest.host(c.host, mac)
        let (ag, _) = LockedInboxTest.lockedGuest(android)
        await ag.connect(h2At)
        check(await eventually { await has(c.host, "member2.example") && android.store.main.inboxEntries().isEmpty },
              "the locked Android hands the member's save to the unlocked host, which takes it in through the member checks")
        let (mg3, me3) = AutoSyncTest.guest(m)
        await mg3.connect(h2At)
        check(await eventually { me3.count(.updated) >= 1 && m.store.member.queuedSaves().isEmpty && m.store.unsyncedCount() == 0 },
              "the member meets an unlocked owner device and lets its saves go")

        // A member's edit is news for a locked owner device (a pending save).
        let before = android.store.main.news
        try await m.quick.lockedAdd(EntryList.new(site: x.host, username: x.username, password: "ch4nged"), main: m.store.main)
        mg3.closeAll()
        let (mg4, _) = AutoSyncTest.guest(m)
        await mg4.connect(h2At)
        check(await eventually { await c.host.session.contents.pending.contains { $0.host == x.host && $0.password == "ch4nged" } },
              "the member's edit waits on the Mac as a pending save")
        check(await eventually { android.store.main.news >= before + 1 },
              "and the locked Android's count of changes includes it (\(before) to \(android.store.main.news))")
        check(ag.openSessions == 1, "a new count alone is not answered with device_done, and the session stays open")

        // A locked save made while the session with an unlocked host is open goes in it (`device_more`).
        try await Task.sleep(nanoseconds: 1_100_000_000) // later than any use or change so far
        try await android.quick.lockedAdd(EntryList.new(site: "records-more.example", username: "z", password: "l0cked-add"),
                                          main: android.store.main)
        check(android.store.main.inboxEntries().count == 1, "more: the locked Android's Add waits in its inbox")
        check(await eventually(20) { await has(c.host, "records-more.example") && android.store.main.inboxEntries().isEmpty }
              && ag.openSessions == 1,
              "more: it reaches the unlocked Mac over the session already open, and leaves the Android's inbox")
        // Every change is a use: Recent lists it, wherever it was made.
        let z = await c.host.session.contents.entries.first { $0.host == "records-more.example" && !$0.deleted }
        check(await eventually {
            let top = await c.host.session.contents.recent.first?.id, topB = await c.guest.session.contents.recent.first?.id
            return z != nil && top == z?.id && topB == z?.id
        }, "recent: the locked Add tops Recent on the unlocked Mac and phone, with nobody opening it")
        mg4.closeAll(); ag.closeAll()
        h2.stop()
        c.lock()
        try mac.reload(); try phone.reload(); try android.reload()

        // A locked device carries each member's saves as that member's.
        /// The member saves `site` while the owner's other devices are locked: the locked Android keeps it.
        func keptByAndroid(_ site: String) async throws {
            let before = android.store.main.memberSaves().count
            let (host, at) = try await LockedInboxTest.lockedHost(android)
            try await m.quick.lockedAdd(EntryList.new(site: site, username: "mm", password: "c4rried"), main: m.store.main)
            let (g, _) = AutoSyncTest.guest(m)
            await g.connect(at)
            check(await eventually { android.store.main.memberSaves().count > before }, "carried: the locked Android keeps the member's save for \(site)")
            g.closeAll()
            host.stop()
        }
        try await keptByAndroid("own-choice.example")
        try await keptByAndroid("after-removal.example")
        let kept2 = android.store.main.memberSaves()
        let d = try await unlock(host: mac, guest: phone)
        check(await settled(d), "carried: the Mac and the phone unlock")
        // Handed over as the Android's `device_hello` does, one before the removal and one after.
        let sealed = d.host.session.unlocked
        let ownSaves = kept2.filter { (try? sealed.openEntry(sealed: $0.save))?.host == "own-choice.example" }
        let lateSaves = kept2.filter { (try? sealed.openEntry(sealed: $0.save))?.host == "after-removal.example" }
        try await d.host.session.setOwnChoice(mId, true)
        try await d.host.takeInCarried(ownSaves.map { ($0.member, $0.save) })
        let own = await d.host.session.contents.entries.first { $0.host == "own-choice.example" }
        let now = await d.host.session.contents
        check(own.map { ShareOps.state(now, member: mId).ids.contains($0.id) && !ShareOps.state(now).ids.contains($0.id) } == true,
              "carried: the new login is shared with the member alone, as when it brings it itself")
        try await d.host.removeMember(mId)
        try await d.host.takeInCarried(lateSaves.map { ($0.member, $0.save) })
        let after = await d.host.session.contents
        check(!lateSaves.isEmpty && !after.entries.contains { $0.host == "after-removal.example" }
              && !after.pending.contains { $0.host == "after-removal.example" },
              "carried: a removed member's save is not taken in")
        android.store.main.settle(kept2.map(\.entry))
        d.lock()
        try mac.reload(); try phone.reload(); try android.reload()

        // The membership keeps its owner's tailcat addresses.
        var ms = m.store.member.membership()!
        ms.tcs = [2: "tc1example"]
        check(Membership.parse(try ms.json())?.tcs == [2: "tc1example"], "a membership keeps the owner's tailcat addresses")
        m.store.member.rememberMemberTc("tc2example", identity: try phone.identity.publicKey())
        check(m.store.member.membership()?.tcs[2] == "tc2example", "an owner device's tc is kept by its device id")
    }
}

// "Changes by way of a locked device" (docs/APP-PROTOCOL.md), as
// android/engine-test/RelayTests.kt runs it: the locked Android never meets
// the unlocked Mac. The locked phone meets it, tells the Mac what it last
// saw, and carries the Mac's list back, so its locked home lists the change.
extension RecordsTest {
    static func relay() async throws {
        print("-- changes by way of a locked device")
        for d in [mac, phone, android] {
            try d.reload()
            try d.store.setVault(d.stored)
            d.store.main.removeItems(d.store.main.inboxEntries(limit: Int.max).map(\.url))
            d.store.main.dropInboxLog()
        }
        let a = try await unlock(host: mac, guest: phone)
        check(await settled(a), "relay: the Mac and the phone unlock")
        a.guest.lock()
        try phone.reload()
        try await Task.sleep(nanoseconds: 1_100_000_000) // a change in the second they last saved counts as seen
        try await a.host.save(EntryList.new(site: "relayed.example", username: "z", password: "r3layed"))
        let phoneKey = try phone.key.publicKey(), androidKey = try android.key.publicKey()

        // ---- the phone and the Android, both locked, meet: each learns what the other last saw ----
        let (ph, pAt) = try await LockedInboxTest.lockedHost(phone)
        let (ag, _) = LockedInboxTest.lockedGuest(android)
        await ag.connect(pAt)
        check(await eventually {
            phone.store.main.relayAsks(own: phoneKey).map(\.key) == [androidKey]
                && android.store.main.relayAsks(own: androidKey).map(\.key) == [phoneKey]
        }, "relay: two locked devices tell each other what they last saw")
        check(android.store.main.news == 0 && android.store.main.newsNotes().isEmpty && !android.store.main.newsCounted,
              "relay: the Android knows of no change yet, and no unlocked device has said")
        ag.closeAll()
        ph.stop()
        try await Task.sleep(nanoseconds: 300_000_000)

        // ---- the phone meets the unlocked Mac, without the Android: the Mac makes a list for it too ----
        let (h, hAt) = try await AutoSyncTest.host(a.host, mac)
        let (pg, _) = LockedInboxTest.lockedGuest(phone)
        await pg.connect(hAt)
        check(await eventually { phone.store.main.news == 1 }, "relay: the phone is told of the login added on the Mac (\(phone.store.main.news))")
        check(await eventually { phone.store.main.relayLists(own: phoneKey).count == 1 }, "relay: and carries the Mac's list for the Android")
        guard let carried = phone.store.main.relayLists(own: phoneKey).first else { return }
        check(carried.to == SharedContainer.keyId(androidKey) && carried.news == 1 && carried.changes.count == 1,
              "relay: the list is for the Android's key: one change (\(carried.news), \(carried.changes.count) notes)")
        pg.closeAll()
        h.stop()
        try await Task.sleep(nanoseconds: 300_000_000)

        // ---- the phone meets the Android again, the Mac away: its locked home lists the change ----
        let (ph2, pAt2) = try await LockedInboxTest.lockedHost(phone)
        let (ag2, _) = LockedInboxTest.lockedGuest(android)
        await ag2.connect(pAt2)
        check(await eventually { android.store.main.news == 1 && android.store.main.newsNotes().count == 1 },
              "relay: the Android, which never met the Mac, has the count and the note (\(android.store.main.news), \(android.store.main.newsNotes().count))")
        let list = try await android.quick.news(main: android.store.main)
        check(list.changes.count == 1 && list.changes[0].username == "z" && list.changes[0].what == "Added",
              "relay: and lists the login added on the Mac (\(list.changes.map { "\($0.username) \($0.what)" }))")
        ag2.closeAll()
        ph2.stop()

        // ---- an older list never replaces a newer one; one for another `seen` is not taken ----
        var older = carried
        older.at -= 5
        older.news = 7
        var other = carried
        other.at += 5
        other.seen -= 1
        other.news = 7
        other.ats = []
        other.n = 0
        var ahead = carried
        ahead.at = VaultOps.now() + 7200
        ahead.news = 7
        let took = [older, other, ahead].map { android.store.main.takeLists([$0], own: androidKey) }
        check(took == [false, false, false] && android.store.main.news == 1,
              "relay: an older list, one for another time it saved its vault that does not say when each change was, and one dated hours ahead are not taken (\(took))")

        // ---- a list made for an earlier time it saved its vault: taken, less what it has seen since ----
        check(carried.ats.count == 1 && carried.n == 1, "relay: the list says when each change was (\(carried.ats.count), \(carried.n))")
        var earlier = carried
        earlier.at += 1
        earlier.seen -= 1
        earlier.news = 7
        check(android.store.main.takeLists([earlier], own: androidKey) && android.store.main.news == 1 && android.store.main.newsNotes().count == 1,
              "relay: one made for an earlier time is counted by what it has not seen (\(android.store.main.news))")
        if let when = carried.ats.first {
            let none = carried.counted(for: when)
            check(none?.news == 0 && none?.notes.isEmpty == true, "relay: and what it has seen since is left out")
        }
        check(carried.counted(for: carried.seen - 1) == nil, "relay: a list made for a later time than it has is not for it")
        var nothing = RelayList(to: carried.to, seen: carried.seen - 60, at: carried.at, news: 0, changes: [])
        let quiet = nothing.counted(for: carried.seen)
        check(quiet?.news == 0 && quiet?.notes.isEmpty == true,
              "relay: a list that says nothing changed since an earlier time says so for now too")
        nothing.news = 3
        check(nothing.counted(for: carried.seen) == nil, "relay: a count with no notes, for an earlier time, is not usable")
        check(android.store.main.newsCounted, "relay: an unlocked device has said what changed: records alone show no line now")

        // ---- the Android says it has seen more: the phone keeps the list, the Android leaves out what it has seen ----
        guard let ask = android.store.main.seenAndMine().flatMap({ RelayAsk(key: androidKey, seen: $0.seen + 10, mine: $0.mine) }) else { return }
        phone.store.main.rememberAsks([ask], direct: true, own: phoneKey)
        check(phone.store.main.relayLists(own: phoneKey).count == 1, "relay: a list for an earlier time the Android saved its vault stays")
        for d in [phone, android] { try? FileManager.default.removeItem(at: d.store.main.relayURL) }
        try await Task.sleep(nanoseconds: 2_100_000_000) // the Mac's list is made after the ones above

        // ---- every device locked: the Mac made its list before it locked, and hands it over locked ----
        try await a.host.save(EntryList.new(site: "standing.example", username: "s", password: "st4nding"))
        // ---- a change made before a device last saved its vault, which it never had, is news by what it says it has ----
        let cNow = await a.host.session.contents
        if let st = cNow.entries.first(where: { $0.host == "standing.example" && !$0.deleted }) {
            var without = cNow
            without.entries.removeAll { $0.id == st.id }
            let had = NewsTag.have(without, now: VaultOps.now())
            let later = st.updatedAt + 100
            if let byTime = RelayAsk(key: androidKey, seen: later, mine: []),
               let byHave = RelayAsk(key: androidKey, seen: later, mine: [], have: had.tags, from: had.from) {
                check(newsFor(cNow, byTime) == 0 && NewsNotes.of(cNow, byTime).filter { $0.kind != "used" }.isEmpty,
                      "late: by when it was made, the change is not news to a device that saved its vault after")
                check(newsFor(cNow, byHave) == 1 && NewsNotes.of(cNow, byHave).filter { $0.kind != "used" }.map(\.username) == ["s"],
                      "late: by what the device says it has, it is: one change, listed (\(newsFor(cNow, byHave)))")
                check(newsFor(cNow, byHave, mine: [st.id]) == 0, "late: unless it is the device's own")
                check(RelayAsk.parse([byHave.json]).first == byHave && byHave.from > 0 && !byHave.have.isEmpty,
                      "late: an ask says what the device has, and reads back the same")
            } else { check(false, "late: the asks are made") }
            // ---- a used login says which device used it last ----
            var usedOn = cNow
            usedOn.lastUsed = [RecentUse(id: st.id, usedAt: later)]
            usedOn.usage = [UsageRecord(device: 1, notes: "{\"v\":1,\"since\":1,\"u\":{\"\(st.id)\":[\(later - 50),1,1]}}"),
                            UsageRecord(device: 2, notes: "{\"v\":1,\"since\":1,\"u\":{\"\(st.id)\":[\(later),1,1]}}")]
            usedOn.devices = [DeviceSeen(id: 1, name: "One", syncedAt: 0), DeviceSeen(id: 2, name: "Two", syncedAt: 0)]
            let usedRows = NewsNotes.used(usedOn, since: 0, skip: [])
            check(usedRows.map(\.by) == ["Two"] && usedRows.first?.kind == "used",
                  "activity: a used login names the device that used it last (\(usedRows.map(\.by)))")
            check(NewsNotes.used(usedOn, since: 0, skip: [], notBy: 2).isEmpty && NewsNotes.used(usedOn, since: 0, skip: [], notBy: 1).count == 1
                  && NewsNotes.used(usedOn, since: 0, skip: [st.id]).isEmpty,
                  "activity: without a device's own uses, and without what is skipped")
            usedOn.usage = []
            check(NewsNotes.used(usedOn, since: 0, skip: [], notBy: 1).map(\.by) == [""],
                  "activity: with no history of it, the use is listed and names no device")
            check(RelayAsk(key: androidKey, seen: 10, mine: [], have: ["0011aabb"], from: 11)?.from == 0 && !NewsTag.isTag("xyz"),
                  "late: what a device had never reaches past when it last saved, and a tag is eight hex characters")
        } else { check(false, "late: the Mac has the login it just saved") }
        a.host.lock()
        a.server.stop()
        try mac.reload()
        let macKey = try mac.key.publicKey()
        check((mac.store.main.ownAsk(key: macKey)?.from ?? 0) > 0 && mac.store.main.ownAsk(key: macKey)?.have.isEmpty == false,
              "late: the Mac, locked, says what it had when its vault was last open (\(mac.store.main.ownAsk(key: macKey)?.have.count ?? -1))")
        check(mac.store.main.relayLists(own: macKey).contains { $0.to == SharedContainer.keyId(androidKey) },
              "relay: the Mac, locked, holds a list for the Android (\(mac.store.main.relayLists(own: macKey).count))")
        let (mh, mAt) = try await LockedInboxTest.lockedHost(mac)
        let (ag5, _) = LockedInboxTest.lockedGuest(android)
        await ag5.connect(mAt)
        check(await eventually { android.store.main.news == 2 && android.store.main.newsNotes().count == 2 },
              "relay: with every device locked, the Android has the count and the notes (\(android.store.main.news), \(android.store.main.newsNotes().count))")
        let all = try await android.quick.news(main: android.store.main)
        check(Set(all.changes.map(\.username)) == ["z", "s"], "relay: and one check on the Android lists both (\(all.changes.map(\.username)))")
        ag5.closeAll()
        mh.stop()
        try await Task.sleep(nanoseconds: 300_000_000)

        // ---- a login used on the locked phone: the locked Android lists it, with nothing unlocked ----
        let pQuick = QuickTier(url: phone.store.quickURL, sharedURL: phone.store.member.quickURL, key: phone.key,
                               auth: phone.auth, activity: phone.store.main)
        phone.store.main.noteOwnName("Test phone")
        await pQuick.used(site: "used.example", username: "u")
        await pQuick.used(site: "relayed.example", username: "z")
        let toAndroid = phone.store.main.relayUses().filter { $0.to == SharedContainer.keyId(androidKey) }
        check(toAndroid.count == 2 && phone.store.main.newsUses().isEmpty,
              "relay: the phone, locked, seals each use to the Android's key (\(toAndroid.count))")
        let (ph6, pAt6) = try await LockedInboxTest.lockedHost(phone)
        let (ag6, _) = LockedInboxTest.lockedGuest(android)
        await ag6.connect(pAt6)
        check(await eventually { android.store.main.newsUses().count == 2 },
              "relay: the locked Android is told of them (\(android.store.main.newsUses().count))")
        let withUses = try await android.quick.news(main: android.store.main)
        check(withUses.used.map(\.username) == ["u"] && withUses.used.first?.what == "Used on Test phone" && withUses.changes.count == 2,
              "relay: and lists the one that is no change under Used, with the device (\(withUses.used.map(\.what)))")
        check(android.store.main.relayUses().allSatisfy { $0.to != SharedContainer.keyId(androidKey) },
              "relay: it carries none that are for itself")
        // A use dated before the Android last had its vault, or hours ahead, is not taken.
        if let seen = android.store.main.seenAndMine()?.seen, let one = toAndroid.first {
            let stale = [RelayUse(to: one.to, at: seen, note: one.note + "A"), RelayUse(to: one.to, at: VaultOps.now() + 7200, note: one.note + "B")]
            check(!android.store.main.takeUses(stale, own: androidKey) && android.store.main.newsUses().count == 2,
                  "relay: a use from before it last had the vault, or dated hours ahead, is not taken")
        }
        ag6.closeAll()
        ph6.stop()
        try await Task.sleep(nanoseconds: 300_000_000)

        // ---- a copy that could not be written is offered again at the next session ----
        try await phone.quick.lockedAdd(EntryList.new(site: "retry.example", username: "r", password: "retry-pw"), main: phone.store.main)
        let fm = FileManager.default
        let inbox = android.store.main.inboxURL
        let aside = inbox.deletingLastPathComponent().appendingPathComponent("inbox.aside")
        let hadInbox = fm.fileExists(atPath: inbox.path)
        if hadInbox { try fm.moveItem(at: inbox, to: aside) }
        try Data([1]).write(to: inbox) // a file where the folder goes: nothing can be written into it
        let (ph3, pAt3) = try await LockedInboxTest.lockedHost(phone)
        let (ag3, _) = LockedInboxTest.lockedGuest(android)
        await ag3.connect(pAt3)
        check(await eventually { ph3.servedCount == 1 && !ph3.hasSession(with: 3) },
              "relay: the Android's storage refuses the copy of the phone's locked save, and the session ends")
        ag3.closeAll()
        try fm.removeItem(at: inbox)
        if hadInbox { try fm.moveItem(at: aside, to: inbox) }
        check(LockedInboxTest.carried(android).isEmpty, "relay: it holds no copy")
        let (ag4, _) = LockedInboxTest.lockedGuest(android)
        await ag4.connect(pAt3)
        check(await eventually { LockedInboxTest.carried(android).count == 1 }, "relay: the next session offers the copy again")
        // Held here it shows as unsynced: it is among the Android's own, so no device counts it for the Android again.
        let heldIds = android.store.main.inboxEntries(limit: Int.max).filter(\.meta.carried).map { acceptedEntryId(sealed: Data($0.item.dropFirst(8))) }
        let saysOwn = Set(android.store.main.seenAndMine()?.mine ?? [])
        check(heldIds.count == 1 && heldIds.allSatisfy(saysOwn.contains),
              "relay: the copy it holds is among the saves it says are its own (\(saysOwn.count))")
        ag4.closeAll()
        ph3.stop()

        // ---- the inbox log at an unlock: kept unless it joined the vault ----
        try android.reload()
        let logURL = android.store.main.inboxLogURL
        try Data([1, 2, 3]).write(to: logURL)
        check(android.store.main.mergeInboxLog(into: android.stored.log, vault: android.stored.vault) == nil && !AutoSyncTest.exists(logURL),
              "relay: an inbox log that cannot be read is not merged, and goes")
        let empty = try VaultLog().toBytes()
        try empty.write(to: logURL)
        let merged = android.store.main.mergeInboxLog(into: android.stored.log, vault: android.stored.vault)
        check(merged == empty && AutoSyncTest.exists(logURL), "relay: one that is merged stays until the vault is saved")
        try Data([9]).write(to: logURL)
        android.store.main.dropInboxLog(merged: merged)
        check(AutoSyncTest.exists(logURL), "relay: records that came after the merge are not dropped with it")
        try empty.write(to: logURL)
        android.store.main.dropInboxLog(merged: merged)
        check(!AutoSyncTest.exists(logURL), "relay: the log as it was merged goes")
        android.store.main.removeItems(android.store.main.inboxEntries(limit: Int.max).map(\.url))
        phone.store.main.removeItems(phone.store.main.inboxEntries(limit: Int.max).map(\.url))
        for d in [mac, phone, android] { try? FileManager.default.removeItem(at: d.store.main.relayURL) }
    }
}
