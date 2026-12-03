// Automatic sync (docs/APP-PROTOCOL.md "Automatic sync (no QR)"), with the
// real engines: hosts listen on loopback and guests connect to them
// directly. Bonjour advertising and browsing is tried once on its own
// (whether it works inside one process depends on the machine).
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
            AutoSyncContext(identity: d.identity, name: d.name, main: d.store.main, ownKey: key, unlocked: unlocked)
        }, events: { events.add($0) })
        return (g, events)
    }

    static func exists(_ u: URL) -> Bool { FileManager.default.fileExists(atPath: u.path) }

    static func hosts(_ d: UnlockedDevice) async -> [String] { await d.session.contents.entries.filter { !$0.deleted }.map(\.host) }

    static func run() async throws {
        print("-- automatic sync: Bonjour")
        // As the apps do at an unlock: a device's real vault is its main
        // vault, with its roster beside it.
        for d in [mac, phone, android] { try d.store.setMain(d.stored) }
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
        check(android.store.main.seenAndMine()?.mine.count == 2,
              "news: it keeps the id its save will have, and its record id")
        let unsyncedNow = android.store.unsyncedCount()
        check(unsyncedNow >= 1 && UnsyncedTest.files(android.store.main, "note").count >= 1
              && UnsyncedReminder.plan(android.store.main)?.count == unsyncedNow,
              "it is an unsynced change with its note, and the reminder counts the same (\(unsyncedNow))")
        try await Task.sleep(nanoseconds: 1_100_000_000) // a change in the second it last saved its vault counts as seen
        try await owner.save(EntryList.new(site: "auto-new.example", username: "nat", password: "new-pw"))
        check(try await ShareTest.found(android, "auto-new.example").isEmpty, "before it syncs, the locked device has nothing new")
        let authBefore = android.auth.count
        let (ag, ae) = guest(android)
        await ag.connect(hostAt)
        check(await eventually { ae.count(.synced) == 1 && exists(android.store.main.devicePackageURL) },
              "the locked device gets a device package, with no question asked")
        check(android.auth.count == authBefore, "no approval during the session")
        let newsAfter = android.store.main.news
        check(newsAfter >= 1, "news: the package says how many changes the other devices made (\(newsAfter)), its own save not among them")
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
        let livePackage = try Data(contentsOf: android.store.main.devicePackageURL)
        check(try await ShareTest.found(android, "auto-live.example").count == 1, "and the next Get finds it")

        // Recent opened on the unlocked device reaches the locked one's Get.
        let ra = EntryList.new(site: "auto-recent.example", username: "ann", password: "r-a")
        let rb = EntryList.new(site: "auto-recent.example", username: "bob", password: "r-b")
        try await owner.save(ra)
        try await owner.save(rb)
        // Both, however the two saves fall into packages: a package that
        // arrives while a Get uses the one before must not be lost.
        check(await eventually { (try? await ShareTest.found(android, "auto-recent.example"))?.count == 2 },
              "recent: the new logins send a package")
        owner.shareRecent([rb.id: VaultOps.now()])
        check(await eventually { exists(android.store.main.devicePackageURL) }, "recent: a Recent change alone sends a new package")
        let byRecent = try await ShareTest.found(android, "auto-recent.example")
        check(byRecent.map(\.username) == ["bob", "ann"] && byRecent.map(\.recent) == [true, false],
              "recent: the locked device's Get lists the one opened elsewhere first, marked (\(byRecent.map { ($0.username, $0.recent) }))")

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
        let arrived = Box<[CodePieces.Piece]>()
        arrived.value = []
        CodePieces.shared.onArrived { p in arrived.value = (arrived.value ?? []) + [p] }
        let sentPiece = CodePieces.shared.send(gotCode)
        let gotPiece = await eventually {
            (arrived.value ?? []).contains { $0.host == "auto-code.example" && $0.username == "otto" && $0.totp == mine }
        }
        check(sentPiece && gotPiece, "codes: after its Get the locked device sends its piece over the open session (code_piece)")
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
        // Removed while connected.
        try await owner.removeMember(memberId)
        check(await eventually { me.count(.removed) == 1 && m.store.member.membership() == nil },
              "a removed member gets share_removed and leaves (\"No longer shared\")")
        check(!exists(m.store.member.quickURL), "its shared logins are gone")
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
        let decoyHosts = await hosts(dq.host)
        check(!decoyHosts.contains("android-save.example") && !decoyHosts.contains("rm-save.example"),
              "the decoy took nothing in")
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
        // Codes need two devices (SPEC.md 6.23): a piece goes over a link between unlocked devices too.
        let linkArrived = Box<[CodePieces.Piece]>()
        linkArrived.value = []
        CodePieces.shared.onArrived { p in linkArrived.value = (linkArrived.value ?? []) + [p] }
        var linkPiece = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Gh", account: "u")
        linkPiece.piece = 1
        let linkSent = CodePieces.shared.send([Credential(username: "u", password: "p", totp: linkPiece)], host: "link-code.example")
        let linkGot = await eventually { (linkArrived.value ?? []).contains { $0.host == "link-code.example" && $0.totp == linkPiece } }
        check(linkSent && linkGot, "codes: a piece sent after a browser Get goes over the link between two unlocked devices")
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
            g.closeAll()
        } else {
            print("note Bonjour browsing found nothing here (found=\(found)); the rest connects directly")
        }
        h.stop()
        s.lock()
        try mac.reload(); try phone.reload()
    }
}
