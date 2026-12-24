// Unlock and the open link (docs/APP-PROTOCOL.md "Unlock", "The link"):
// either side hosts, edits both ways, bye, a dropped link, pings, pending
// saves, the extensions' locked saves, refusals, and Tailscale addresses.
import Foundation
import Network

enum UnlockTest {
    static func run() async throws {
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
        // As saved: Recent's mark aside (the edit was a use).
        check(await eventually { (try? await mac.quick.get(site: "bank.com"))?.map { Credential(username: $0.username, password: $0.password, notes: $0.notes) }
                == [Credential(username: "alice", password: "hunter3", notes: "edited")] },
              "the Mac's quick store follows the synced edit")
        check(await eventually { (try? await phone.quick.get(site: "first.example")) == [] }, "the phone's quick store drops the deleted site")
        check(mac.auth.count > macAuthBeforeGet, "every Get asks again (\(mac.auth.count - macAuthBeforeGet) checks)")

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
        let guestPend = await d.guest.session.contents.pending
        check(pend.count == 1 && pend[0].username == "alice" && pend[0].password == "new-pw" && pend == guestPend,
              "a locked change to an existing login is a pending save on both: \(EntryList.pendingTitle(pend.count))")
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
        let denied = await thrown { _ = try await unlock(host: mac, guest: phone, approve: false) }
        check(denied.map(FailureText.describe) == "Denied", "phone denies: the unlock fails with \"Denied\"")
        let strangerQR = try SessionInitiator(purpose: .unlock, identity: SoftwareIdentity()).qr()
        let strangerQRError = await thrown {
            _ = try await UnlockGuest.run(qr: strangerQR, identity: phone.identity, stored: phone.stored, name: "x",
                                          locator: locator, approve: { _ in true })
        }
        check(strangerQRError.map(FailureText.describe) == "Not one of your devices",
              "guest refuses an unlock QR from an unknown device")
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
            let refused = await thrown {
                _ = try await HostConnector.connect(locator: FixedHosts(hosts: [("m", ep(p))]), sid: info.sessionId,
                                                    response: responder.response(),
                                                    complete: { try responder.complete(finishMessage: $0) }, timeout: 3)
            }
            check(refused as? ProtocolError == .remote("unknown device"), "the stranger gets error \"unknown device\"")
            let hostError = await thrown { _ = try await host.value }
            check(hostError.map(FailureText.describe) == "Not one of your devices", "host refuses an unknown device")
            server.stop()
        }
    }

    /// Answers on `port`, once there: the session the first `hello` names.
    final class LateHost: @unchecked Sendable {
        let hello = OneShot<String>()
        private let listener: NWListener
        init(port: UInt16) throws {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            listener = try NWListener(using: params, on: NWEndpoint.Port(rawValue: port)!)
            listener.newConnectionHandler = { [hello] nw in
                let c = FramedConnection(nw)
                Task.detached {
                    guard (try? await c.start()) != nil, let m = try? await c.receive(), let sid = m["sid"] as? String else { return c.close() }
                    hello.resolve(sid)
                    c.close()
                }
            }
            listener.start(queue: .global())
        }
        func stop() { listener.cancel() }
    }

    /// Nobody listens on `port`.
    private static func refused(_ port: UInt16) async -> Bool {
        let c = FramedConnection(endpoint: ep(port))
        defer { c.close() }
        return (try? await c.start(timeout: 2)) == nil
    }

    /// The sockets this process has open.
    private static func sockets() -> Int {
        (0..<4096).filter { fd in var s = stat(); return fstat(Int32(fd), &s) == 0 && s.st_mode & S_IFMT == S_IFSOCK }.count
    }

    /// What once left an unlock waiting for ever, each made to happen on purpose.
    static func hangs() async throws {
        print("-- An unlock that meets trouble on the way")
        do {
            // The first tries find nobody there; then the host answers on that port.
            let first = try HostServer(bonjourName: nil, loopbackOnly: true)
            let p = try await first.start()
            first.stop()
            _ = await eventually { await Self.refused(p) }
            let offer = try SessionInitiator(purpose: .unlock, identity: mac.identity)
            let info = try readOffer(qr: offer.qr())
            let responder = try SessionResponder(qr: offer.qr(), identity: phone.identity, allowedPeers: nil)
            let guest = Task {
                try await HostConnector.connect(locator: FixedHosts(hosts: [("m", ep(p))]), sid: info.sessionId,
                                                response: responder.response(),
                                                complete: { try responder.complete(finishMessage: $0) }, timeout: 8)
            }
            try await Task.sleep(nanoseconds: 1_000_000_000)
            let late = try LateHost(port: p)
            let heard = try? await withTimeout(10) { try await late.hello.wait() }
            check(heard == Wire.hex(info.sessionId), "a host that could not be reached at first is tried again")
            guest.cancel(); late.stop()
        }
        do {
            // Every `hello` for a session this host does not have gets an error, and its socket goes.
            let host = try HostServer(bonjourName: nil, loopbackOnly: true)
            let p = try await host.start()
            let before = Self.sockets()
            for _ in 0..<40 {
                let c = FramedConnection(endpoint: ep(p))
                try await c.start()
                try c.send(["t": "hello", "sid": Wire.hex(Wire.random(16)), "response": Wire.b64(Data([1]))])
                _ = try? await c.receive()
                c.close()
            }
            let gone = await eventually { Self.sockets() < before + 10 }
            check(gone, "a refused hello leaves no socket open (\(before) before 40 of them, \(Self.sockets()) after)")
            host.stop()
        }
        do {
            // Codes sent to the other devices while links open and close. On
            // threads of their own: a deadlock must not take this task along.
            let pairs = 60
            let stop = Box<Bool>(), sent = OneShot<Void>()
            Thread.detachNewThread {
                while stop.value != true { CodePieces.shared.broadcast(["t": "test"]); usleep(20) }
                sent.resolve(())
            }
            let ran = Task.detached {
                for _ in 0..<pairs {
                    let t = try await unlock(host: mac, guest: phone)
                    t.lock()
                }
            }
            let done = OneShot<Void>()
            Task.detached { do { try await ran.value; done.resolve(()) } catch { done.fail(error) } }
            let trouble = await thrown { try await withTimeout(60) { try await done.wait() } }
            stop.value = true
            let free = (try? await withTimeout(10) { try await sent.wait() }) != nil
            check(trouble == nil && free, "codes sent while \(pairs) links open and close block nothing (\(trouble.map { "\($0)" } ?? "done"), \(free ? "free" : "stuck"))")
        }
    }

    static func tailnet() async throws {
        print("-- Tailscale: addresses learned during an unlock")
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
}
