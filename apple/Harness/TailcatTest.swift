// tailcat (docs/APP-PROTOCOL.md "Over tailcat (second choice)"), with the
// real library: two devices of its own, each with a tailcat node, that
// reach each other ONLY over tailcat (no local host is given to any guest,
// nothing is advertised). Setup with the address in the QR, unlock with the
// address kept from setup, an automatic-sync link, a locked device's
// session, one session per pair, and the fallback when tailcat fails.
// Needs the internet (the relay); run alone with `VultiHarness --tailcat`.
import Foundation
import Network

enum TailcatTest {
    static let vault = "tailcat vault"

    static func run() async throws {
        print("-- tailcat: addresses and the QR")
        check(Tailcat.address("tc" + String(repeating: "a", count: 300)) != nil && Tailcat.address("tc") != nil,
              "a tc of up to 600 characters starting \"tc\" is an address")
        check(Tailcat.address("") == nil && Tailcat.address("xx123") == nil && Tailcat.address(5) == nil
              && Tailcat.address("tc" + String(repeating: "a", count: 599)) == nil,
              "anything else is ignored (empty, another prefix, not a string, over 600)")
        check(Tailcat.addresses(["1": "tcone", "2": "nope", "4": "tcfour", "x": "tcx", "3": 7]) == [1: "tcone"],
              "tcs keeps ids 1 to 3 with valid addresses only")
        let book = TailcatBook()
        check(book.set("tcA", for: 2) && !book.set("tcA", for: 2) && !book.set(nil, for: 2) && !book.set("bad", for: 2)
              && book[2] == "tcA" && book.set("tcB", for: 2) && book[2] == "tcB",
              "kept: a newer address replaces the old one, none (or an invalid one) keeps it")
        let offer = try SessionInitiator(purpose: .pair, identity: SoftwareIdentity())
        let fake = "tc" + String(repeating: "q", count: 240)
        let withTC = try splitQr(text: try qrWithTailcat(qr: offer.qr(), vaultName: vault, tailcat: fake))
        let plain = try splitQr(text: try qrWithVault(qr: offer.qr(), vaultName: vault))
        check(withTC.qr == offer.qr() && withTC.vaultName == vault && withTC.tailcat == fake,
              "qrWithTailcat round-trips through splitQr (offer, name, address)")
        check(plain.qr == offer.qr() && plain.vaultName == vault && plain.tailcat.isEmpty,
              "a QR without one gives an empty tailcat")

        print("-- tailcat: two nodes (needs the internet)")
        let secretsA = MemorySecrets(), secretsB = MemorySecrets()
        let nodeA = TailcatNode(secrets: secretsA), nodeB = TailcatNode(secrets: secretsB)
        let t0 = Date()
        async let sa = nodeA.start()
        async let sb = nodeB.start()
        let (addrA, addrB) = await (sa, sb)
        guard let addrA, let addrB else {
            check(false, "both tailcat servers start (is this Mac online?)")
            return
        }
        print("     started in \(String(format: "%.1f", Date().timeIntervalSince(t0))) s")
        check(addrA.hasPrefix("tc") && addrB.hasPrefix("tc") && addrA != addrB && addrA.count <= 600,
              "each device has its own address (\(addrA.count) and \(addrB.count) characters)")
        // The same identity, started again: the same address.
        let again = TailcatNode(secrets: secretsA)
        let addrA2 = await again.start()
        again.stop()
        check(addrA2 == addrA, "the address is the same every run (identity and region kept)")

        let m = Device("TC Mac"), p = Device("TC Phone")

        print("-- tailcat: setup, with the address in the QR and nothing local")
        let serverA = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: nodeA)
        _ = try await serverA.start()
        let shown = OneShot<String>()
        let fm = try m.find(vault)
        var hooks = SetupHostHooks()
        hooks.showQR = { _, q in shown.resolve(q) }
        let h = Task {
            try await SetupHost.run(server: serverA, identity: m.identity, store: m.store, name: vault, slot: fm.slot,
                                    decoySlot: fm.decoySlot, deviceName: m.name, devices: 2, hooks: hooks)
        }
        let scanned = try splitQr(text: try await withTimeout(10) { try await shown.wait() })
        check(scanned.tailcat == addrA, "the setup QR carries the host's tailcat address")
        // A share code: the address too, under a fixed name, never the vault's.
        let shareOffer = try serverA.offer(.share, identity: m.identity, allowedPeers: nil)
        let shareParts = try splitQr(text: serverA.shareQRText(shareOffer))
        let sharePurpose = try readOffer(qr: shareParts.qr).purpose
        check(shareParts.tailcat == addrA && shareParts.vaultName == Tailcat.shareName && shareParts.qr == shareOffer.qr &&
              sharePurpose == .share,
              "a share code carries the host's tailcat address, under a fixed name")
        serverA.withdraw(shareOffer)
        let bare = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: nil)
        let bareOffer = try bare.offer(.share, identity: m.identity, allowedPeers: nil)
        check(bare.shareQRText(bareOffer) == bareOffer.qr, "without an address a share code is the bare offer, as before")
        bare.withdraw(bareOffer)
        let fp = try p.find(scanned.vaultName)
        let t1 = Date()
        let g = Task {
            try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: fp.slot, decoySlot: fp.decoySlot,
                                     deviceName: p.name, identity: p.identity,
                                     locator: FixedHosts(hosts: [], tailcat: TailcatTarget(node: nodeB, address: scanned.tailcat)),
                                     hooks: SetupGuestHooks())
        }
        let hr = try await withTimeout(60) { try await h.value }
        let gr = try await withTimeout(10) { try await g.value }
        print("     setup took \(String(format: "%.1f", Date().timeIntervalSince(t1))) s")
        try p.store.saveSetup(gr.stored, decoy: gr.decoy)
        try m.store.setVault(hr.stored)
        try p.store.setVault(gr.stored)
        serverA.stop()
        let ms = try m.load(vault)!, ps = try p.load(vault)!
        check(ms.tcs.all == [2: addrB], "the host keeps the guest's address from `confirmed`")
        check(ps.tcs.all == [1: addrA], "the guest keeps the host's address from `assigned` / `roster`")
        let pDecoy = try p.store.load(fp.decoySlot, name: vault)
        check(pDecoy?.tcs.all == [1: addrA], "the decoy vault's slot keeps the same ones")
        check(m.store.main.mainRoster()?.tcs == [2: addrB] && p.store.main.mainRoster()?.tcs == [1: addrA],
              "and a copy beside the roster kept for automatic sync")

        print("-- tailcat: unlock with the kept address, nothing local")
        // The host forgets the phone's address: the unlock brings it back.
        var forgot = ms
        forgot.tcs = TailcatBook()
        try m.store.save(forgot)
        check(try m.load(vault)!.tcs.all.isEmpty, "(the Mac's slot has no address for the phone)")
        let pair = try await unlockOverTailcat(host: m, hostNode: nodeA, guest: p, guestNode: nodeB)
        check(pair.qrTailcat == addrA, "an unlock QR carries the host's address too")
        check(await settled(pair.pair), "both unlocked and linked over tailcat alone")
        // Off the local network: direct or through a relay, never local. The guest dialed, so it knows first.
        func remote(_ line: String?, _ name: String) -> Bool { line == "\(name) (direct)" || line == "\(name) (relay)" }
        check(remote(pair.pair.host.state.linkedLine, p.name) && remote(pair.pair.guest.state.linkedLine, m.name),
              "the status line says how: \"Linked to \(pair.pair.host.state.linkedLine ?? "-")\", \"Linked to \(pair.pair.guest.state.linkedLine ?? "-")\"")
        let wentDirect = await eventually(TailcatStream.routeChecks.reduce(0, +) + 8) { pair.pair.guest.state.linkedLine == "\(m.name) (direct)" }
        check(wentDirect, "on one network the tailcat link goes direct, and the line follows: \"Linked to \(pair.pair.guest.state.linkedLine ?? "-")\"")
        let hostTold = await eventually(8) { pair.pair.host.state.linkedLine == "\(p.name) (direct)" }
        check(hostTold, "the host, which tailcat does not tell, has it from the guest's ping: \"Linked to \(pair.pair.host.state.linkedLine ?? "-")\"")
        check(try m.load(vault)!.tcs.all == [2: addrB], "the host learned the guest's address from its `partial`")
        try await pair.pair.host.save(EntryList.new(site: "tc-unlock.example", username: "una", password: "pw-u"))
        let reached = await settled(pair.pair)
        let guestHosts = await AutoSyncTest.hosts(pair.pair.guest)
        check(reached && guestHosts.contains("tc-unlock.example"),
              "a save on the host reaches the guest over the link")

        print("-- tailcat: an automatic-sync link, nothing local")
        let hostDevice = pair.pair.host, guestDevice = pair.pair.guest
        guestDevice.currentLink?.close()
        check(await eventually { !hostDevice.isLinked(to: 2) && !guestDevice.isLinked(to: 1) },
              "(the unlock's link is closed; both stay unlocked)")
        let autoHost = try AutoSyncHost(device: hostDevice, identity: m.identity, from: m.name, advertise: false,
                                        loopbackOnly: true, tailcat: nodeA)
        let localPort = try await autoHost.start()
        check(nodeA.hostsSync, "the node routes the sync port to the automatic-sync host")
        let events = AutoSyncTest.Events()
        let pKey = try p.key.publicKey()
        let guest = AutoSyncGuest(yield: 0.2, context: {
            AutoSyncContext(identity: p.identity, name: p.name, main: p.store.main, ownKey: pKey,
                            unlocked: guestDevice, tailcat: nodeB.address)
        }, events: { events.add($0) })
        let dialer = AutoSyncDialer(node: nodeB, guest: guest, main: p.store.main,
                                    connected: { id in guestDevice.isLinked(to: id) })
        let t2 = Date()
        dialer.round()
        check(await eventually(30) { guestDevice.isLinked(to: 1) && hostDevice.isLinked(to: 2) },
              "the phone dials the Mac's sync port at its kept address and they link")
        print("     linked in \(String(format: "%.1f", Date().timeIntervalSince(t2))) s")
        check(events.count(.linked) == 1, "the guest reports the link")
        try await hostDevice.save(EntryList.new(site: "tc-auto.example", username: "al", password: "pw-a"))
        check(await eventually(20) { await AutoSyncTest.hosts(guestDevice).contains("tc-auto.example") },
              "a save on the Mac reaches the phone over the automatic link")
        // One link per pair: neither another dial nor the local way adds one.
        dialer.round()
        await guest.connect(ep(localPort))
        try await Task.sleep(nanoseconds: 1_500_000_000)
        check(events.count(.linked) == 1 && guestDevice.isLinked(to: 1), "a device already linked opens no second link")

        print("-- tailcat: a locked device's session, nothing local")
        guestDevice.lock()
        guest.closeAll()
        check(await eventually { !hostDevice.isLinked(to: 2) }, "(the phone locked: bye)")
        // Learned while locked: kept beside the roster, and taken into the slot at the next unlock.
        let other = "tc" + String(repeating: "z", count: 100)
        p.store.main.rememberTailcat(other, for: 1)
        check(p.store.main.mainRoster()?.tcs[1] == other, "a locked device keeps a newer address beside the roster")
        p.store.main.rememberTailcat(addrA, for: 1)
        check(p.store.main.mainRoster()?.tcs[1] == addrA, "(and back)")
        let lockedEvents = AutoSyncTest.Events()
        let lockedGuest = AutoSyncGuest(context: {
            AutoSyncContext(identity: p.identity, name: p.name, main: p.store.main, ownKey: pKey, unlocked: nil,
                            tailcat: nodeB.address)
        }, events: { lockedEvents.add($0) })
        let lockedDialer = AutoSyncDialer(node: nodeB, guest: lockedGuest, main: p.store.main)
        // The Inbox says why a device is not connected: an address nobody answers at first.
        p.store.main.rememberTailcat(other, for: 1)
        lockedDialer.round()
        check(await eventually(20) { Connections.shared.waiting.first { $0.key == 1 }?.attempt == .noAnswer },
              "a dial nobody answers is told for the Inbox: \(Connections.shared.waiting.map { "\($0.key) \($0.attempt.rawValue)" })")
        p.store.main.rememberTailcat(addrA, for: 1)
        lockedDialer.round()
        check(await eventually(30) { lockedEvents.count(.synced) >= 1 && lockedGuest.openSessions == 1 },
              "the locked phone dials the Mac and gets its device package (or device_same)")
        check(await eventually { !Connections.shared.waiting.contains { $0.key == 1 } },
              "connected: nothing more is said of tries (\(Connections.shared.waiting.map { "\($0.key) \($0.attempt.rawValue)" }))")
        check(lockedEvents.count(.route("relay")) + lockedEvents.count(.route("direct")) >= 1 && lockedEvents.count(.route("local")) == 0,
              "and how it went is told for the locked screen's \"Synced\" line: direct or relay, never local")
        check(await eventually { autoHost.hasSession(with: 2) }, "the host has the device session")
        lockedDialer.round()
        await lockedGuest.connect(ep(localPort))
        try await Task.sleep(nanoseconds: 1_500_000_000)
        check(lockedGuest.openSessions == 1, "one session per pair: neither a second dial nor the local way opens another")
        // An ask to scan, over tailcat alone: the locked phone dials the Mac's kept address, with a session open.
        let scanSeen = AutoSyncTest.ScanAsksSeen()
        CodePieces.shared.onScanAsk({ scanSeen.ask($0) }, end: { scanSeen.end($0) })
        let relay = ScanRelay(targets: { ScanRelay.targets(main: p.store.main, unlocked: nil) }, dial: { msg, address in
            guard let conn = try? await nodeB.dial(address, port: Tailcat.syncPort) else { return false }
            return await ScanDial.send(msg, over: conn, identity: p.identity, pinned: ScanDial.peers(p.store.main, identity: p.identity))
        })
        let relayed = CodePieces()
        relayed.useScanRelay(relay)
        let scanId = relayed.askScan(for: "export", by: p.name)
        check(await eventually(30) { scanSeen.asked.contains { $0.id == scanId } && relay.taken(scanId) == [1] },
              "a scan ask reaches the Mac over tailcat, by its kept address, nothing local")
        relayed.endScanAsk(scanId)
        check(await eventually(30) { scanSeen.ended.contains(scanId) }, "and its end the same way")
        CodePieces.shared.onScanAsk({ _ in }, end: { _ in })
        lockedGuest.closeAll()
        autoHost.stop()
        check(!nodeA.hostsSync, "a stopped host is no longer routed to")
        pair.pair.host.lock()
        pair.server.stop()
        check(!nodeA.hostsQR, "nor a stopped QR host")

        print("-- tailcat: the next unlock takes what was learned while locked")
        p.store.main.rememberTailcat(other, for: 1)
        let pStored = try p.load(vault)!
        check(pStored.tcs[1] == addrA, "(the slot still has the old one)")
        p.store.takeLockedTailcats(pStored)
        check(try p.load(vault)!.tcs[1] == other, "an unlock of the main vault takes the newer address into the slot")
        p.store.main.rememberTailcat(addrA, for: 1)
        p.store.takeLockedTailcats(try p.load(vault)!)

        print("-- tailcat: without it, as before")
        let dead = TailcatNode(secrets: MemorySecrets())
        dead.disabled = true
        check(await dead.start() == nil && dead.address == nil, "a node that fails has no address")
        let t3 = Date()
        let fallback = try await unlockOverTailcat(host: m, hostNode: nil, guest: p, guestNode: dead, local: true,
                                                   address: addrA)
        check(await settled(fallback.pair), "a failed dial falls back to the local network at once")
        check(Date().timeIntervalSince(t3) < 8, "without the 3 s wait (\(String(format: "%.1f", Date().timeIntervalSince(t3))) s)")
        fallback.pair.lock()

        print("-- tailcat: both ways open, the first finish wins")
        let both = try await unlockOverTailcat(host: m, hostNode: nodeA, guest: p, guestNode: nodeB, local: true)
        check(await settled(both.pair), "with tailcat and the local network both there, one session opens and works")
        print("     won by: \(both.pair.guest.currentLink?.channel.peerName == "tailcat" ? "tailcat" : "the local network")")
        both.pair.lock()

        nodeA.stop()
        nodeB.stop()
    }

    struct Unlocked {
        let pair: Pair
        let server: HostServer
        let qrTailcat: String
    }

    /// `host` shows the unlock QR, `guest` scans it and dials the host's
    /// address kept from setup; with `local` the host's loopback port is
    /// given too (else nothing local at all).
    static func unlockOverTailcat(host: Device, hostNode: TailcatNode?, guest: Device, guestNode: TailcatNode,
                                  local: Bool = false, address: String? = nil, vault: String = TailcatTest.vault) async throws -> Unlocked {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: hostNode)
        let port = try await server.start()
        let shown = OneShot<String>()
        let hostStored = try host.load(vault)!
        let h = Task {
            try await UnlockHost.run(server: server, identity: host.identity, stored: hostStored, name: host.name,
                                     showQR: { shown.resolve($0) })
        }
        let scanned = try splitQr(text: try await withTimeout(10) { try await shown.wait() })
        let guestStored = try guest.load(scanned.vaultName)!
        let hostId = try UnlockGuest.host(of: scanned.qr, stored: guestStored)
        // As the app does: the address in the code, else the one kept for the host.
        let target = TailcatTarget(node: guestNode, address: address ?? (scanned.tailcat.isEmpty ? guestStored.tcs[hostId] ?? "" : scanned.tailcat))
        let loc = FixedHosts(hosts: local ? [(host.name, ep(port))] : [], tailcat: target)
        let g = Task {
            try await UnlockGuest.run(qr: scanned.qr, identity: guest.identity, stored: guestStored, name: guest.name,
                                      locator: loc, approve: { _ in true })
        }
        let (ho, go): (UnlockOutcome, UnlockOutcome)
        do { (ho, go) = try await withTimeout(40) { try await (h.value, g.value) } } catch { server.stop(); throw error }
        let hs = Box<UnlockedDevice.State>(), gs = Box<UnlockedDevice.State>()
        let hd = try await UnlockedDevice.start(stored: hostStored, unlocked: ho.unlocked, store: host.store, outcome: ho,
                                                quick: nil, grant: nil, onState: { hs.value = $0 })
        let gd = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: guest.store, outcome: go,
                                                quick: nil, grant: nil, onState: { gs.value = $0 })
        return Unlocked(pair: Pair(host: hd, guest: gd, hostState: hs, guestState: gs, askedName: "", server: server, port: port),
                        server: server, qrTailcat: scanned.tailcat)
    }
}
