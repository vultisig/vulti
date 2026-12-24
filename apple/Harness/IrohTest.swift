// iroh, on trial beside tailcat (apple/Shared/Core/Iroh.swift), with the
// real libraries and nothing local. First iroh alone: two devices of its
// own that reach each other ONLY over iroh (setup with the address in the
// QR, unlock with the address kept from setup). Then both together: one
// address for the two, what an app without iroh makes of it, and a dial
// that gets through when either of the two is down. Needs the internet
// (the relays); run alone with `VultiHarness --iroh`.
import Foundation
import Network

enum IrohTest {
    static let vault = "iroh vault"

    static func run() async throws {
        guard Iroh.isLinked else {
            print("-- iroh: not linked into this build; skipped")
            return
        }
        print("-- iroh: addresses")
        check(Tailcat.address("vn" + String(repeating: "a", count: 100)) != nil && Tailcat.address("vx1") == nil,
              "an address starting \"vn\" is kept like one starting \"tc\"; another prefix is not")
        check(Tailcat.addresses(["1": "vnone", "2": "tctwo", "3": "nope"]) == [1: "vnone", 2: "tctwo"],
              "tcs keeps addresses of both kinds")
        check(Iroh.join(tailcat: nil, iroh: "vnx") == "vnx" && Iroh.join(tailcat: "tcx", iroh: nil) == "tcx"
              && Iroh.join(tailcat: nil, iroh: nil) == nil && Iroh.join(tailcat: "tc!!", iroh: "vnx") == "tc!!",
              "with one address that one is given out; a tailcat address that cannot be read is left as it is")
        let alone = Iroh.split("vnabc"), plain = Iroh.split("tcAAAA")
        check(alone.tailcat == nil && alone.iroh == "vnabc" && plain.tailcat == "tcAAAA" && plain.iroh == nil,
              "a bare address of either kind splits into itself")

        print("-- iroh alone: two nodes (needs the internet)")
        let secretsA = MemorySecrets(), secretsB = MemorySecrets()
        let nodeA = TailcatNode(secrets: secretsA, iroh: true, tailcat: false)
        let nodeB = TailcatNode(secrets: secretsB, iroh: true, tailcat: false)
        let t0 = Date()
        async let sa = nodeA.start()
        async let sb = nodeB.start()
        let (addrA, addrB) = await (sa, sb)
        guard let addrA, let addrB else {
            check(false, "both iroh endpoints start (is this Mac online?)")
            return
        }
        print("     started in \(String(format: "%.1f", Date().timeIntervalSince(t0))) s")
        check(addrA.hasPrefix("vn") && addrB.hasPrefix("vn") && addrA != addrB && addrA.count <= 600,
              "each device has its own address (\(addrA.count) and \(addrB.count) characters)")
        check(nodeA.address == addrA && nodeA.addressAt > 0, "the node gives the same address when asked again, with its stamp")
        // The same identity, started again: the same key in the address.
        // (One of its own: two endpoints with one identity at once would
        // take each other's place at the relay.)
        let secretsC = MemorySecrets()
        let first = TailcatNode(secrets: secretsC, iroh: true, tailcat: false)
        let addrC = await first.start()
        first.stop()
        let again = TailcatNode(secrets: secretsC, iroh: true, tailcat: false)
        let addrC2 = await again.start()
        again.stop()
        check(addrC != nil && addrC2?.split(separator: ",").first == addrC?.split(separator: ",").first,
              "the key part of the address is the same every run (identity kept)")

        let m = Device("Iroh Mac"), p = Device("Iroh Phone")

        print("-- iroh alone: setup, with the address in the QR and nothing local")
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
        check(scanned.tailcat == addrA, "the setup QR carries the host's iroh address")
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

        print("-- iroh alone: unlock with the kept address, nothing local")
        let t2 = Date()
        let pair = try await TailcatTest.unlockOverTailcat(host: m, hostNode: nodeA, guest: p, guestNode: nodeB, vault: vault)
        check(await settled(pair.pair), "both unlocked and linked over iroh alone")
        print("     unlock and first sync took \(String(format: "%.1f", Date().timeIntervalSince(t2))) s")
        func remote(_ line: String?, _ name: String) -> Bool { line == "\(name) (direct)" || line == "\(name) (relay)" }
        check(remote(pair.pair.host.state.linkedLine, p.name) && remote(pair.pair.guest.state.linkedLine, m.name),
              "the status line says how, never which of the two carries it: \"Linked to \(pair.pair.host.state.linkedLine ?? "-")\"")
        let wentDirect = await eventually(12) {
            pair.pair.host.state.linkedLine == "\(p.name) (direct)" && pair.pair.guest.state.linkedLine == "\(m.name) (direct)"
        }
        check(wentDirect, "on one network the iroh link goes direct, and both lines follow: \"Linked to \(pair.pair.guest.state.linkedLine ?? "-")\"")
        try await pair.pair.host.save(EntryList.new(site: "iroh-unlock.example", username: "una", password: "pw-u"))
        let reached = await settled(pair.pair)
        let guestHosts = await AutoSyncTest.hosts(pair.pair.guest)
        check(reached && guestHosts.contains("iroh-unlock.example"), "a save on the host reaches the guest over the link")
        pair.pair.guest.currentLink?.close()
        pair.server.stop()
        nodeB.stop()

        guard Tailcat.isLinked else {
            nodeA.stop()
            print("-- both: tailcat is not linked into this build; skipped")
            return
        }
        try await both(irohOnly: nodeA, irohAddress: addrA, host: m)
        nodeA.stop()
    }

    /// Both at once. `irohOnly` is a started device with iroh alone, at
    /// `irohAddress`; `host` lends its identity to the code being hosted.
    static func both(irohOnly: TailcatNode, irohAddress: String, host: Device) async throws {
        print("-- both: one address for the two (needs the internet)")
        let nodeH = TailcatNode(secrets: MemorySecrets(), iroh: true, tailcat: true)
        guard let addrH = await nodeH.start() else {
            check(false, "a device with both starts")
            return
        }
        // iroh may come up a moment after tailcat: the address then gains it.
        let joined = await eventually(15) { Iroh.split(nodeH.address ?? "").iroh != nil }
        let address = nodeH.address ?? addrH
        let parts = Iroh.split(address)
        check(joined && address.hasPrefix("tc") && parts.tailcat?.hasPrefix("tc") == true && parts.iroh?.hasPrefix("vn") == true
              && address.count <= 600 && Tailcat.address(address) != nil,
              "its address is a tailcat address with the iroh one inside (\(address.count) characters)")
        check(Iroh.join(tailcat: parts.tailcat, iroh: parts.iroh) == address && Iroh.split(parts.tailcat ?? "").iroh == nil,
              "taken apart and joined again it is the same; the tailcat part alone has nothing inside")
        let other = "vnother,https://relay.example./"
        check(Iroh.join(tailcat: address, iroh: other).map { Iroh.split($0).iroh } == other,
              "joining again replaces the iroh address inside")

        // Every QR host below is nodeH's: a dial that connects is answered.
        let server = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: nodeH)
        _ = try await server.start()
        let offer = try server.offer(.share, identity: host.identity, allowedPeers: nil)
        defer { server.withdraw(offer); server.stop(); nodeH.stop() }

        print("-- both: an app without iroh, and one with iroh alone")
        let old = TailcatNode(secrets: MemorySecrets(), iroh: false, tailcat: true)
        // As an app from before iroh dials: the whole address, to tailcat.
        let viaOld = try? await old.dialTailcat(address, port: Tailcat.qrPort, timeout: Tailcat.qrDialTimeout)
        check(viaOld != nil && viaOld?.stream.viaIroh == false, "tailcat itself dials the joined address (it passes over what it does not know)")
        viaOld?.close()
        let viaIroh = try? await irohOnly.dial(address, port: Tailcat.qrPort, timeout: Tailcat.qrDialTimeout)
        check(viaIroh?.stream.viaIroh == true, "a device with iroh alone reaches it over iroh")
        viaIroh?.close()
        let toIrohOnly = try? await old.dial(irohAddress, port: Tailcat.qrPort, timeout: 3)
        check(toIrohOnly == nil, "a device without iroh cannot dial a bare iroh address (and fails at once)")
        old.stop()

        print("-- both: a dial tries the two and gets through when one is down")
        NetTrial.reset()
        let guest = TailcatNode(secrets: MemorySecrets(), iroh: true, tailcat: true)
        defer { guest.stop() }
        let t0 = Date()
        let raced = try? await guest.dial(address, port: Tailcat.qrPort, timeout: Tailcat.qrDialTimeout)
        check(raced != nil, "with both up it connects, over \(raced?.stream.wayName ?? "-") in \(String(format: "%.2f", Date().timeIntervalSince(t0))) s")
        raced?.close()
        let counted = await eventually(Iroh.raceGrace + 2) {
            NetTrial.Way.allCases.reduce(0) { n, w in NetTrial.Outcome.allCases.reduce(n) { $0 + NetTrial.counted(w, $1) } } == 2
        }
        check(counted && NetTrial.counted(.iroh, .first) + NetTrial.counted(.tailcat, .first) == 1,
              "the count has one first and what became of the other (\(NetTrial.line(.iroh)); \(NetTrial.line(.tailcat)))")

        // A tailcat address nobody listens at (a device that has stopped), with the live iroh one inside.
        let gone = TailcatNode(secrets: MemorySecrets(), iroh: true, tailcat: true)
        _ = await gone.start()
        _ = await eventually(15) { Iroh.split(gone.address ?? "").iroh != nil }
        let goneParts = Iroh.split(gone.address ?? "")
        gone.stop()
        guard let deadTC = goneParts.tailcat, let deadVN = goneParts.iroh, let liveTC = parts.tailcat, let liveVN = parts.iroh else {
            check(false, "(a second device with both started, for its addresses)")
            return
        }
        let t1 = Date()
        let irohWins = try? await guest.dial(Iroh.join(tailcat: deadTC, iroh: liveVN)!, port: Tailcat.qrPort, timeout: Tailcat.qrDialTimeout)
        check(irohWins?.stream.viaIroh == true,
              "tailcat down: the dial gets through over iroh (\(String(format: "%.2f", Date().timeIntervalSince(t1))) s)")
        irohWins?.close()
        // The loser is counted when it fails or when the grace ends, whichever is first.
        func lost(_ w: NetTrial.Way) -> Int { NetTrial.counted(w, .failed) + NetTrial.counted(w, .late) }
        let lostTC = await eventually(Iroh.raceGrace + 2) { lost(.tailcat) == 1 }
        check(lostTC && lost(.iroh) == 0, "and tailcat is counted as failed or too slow (\(NetTrial.line(.tailcat)))")
        let t2 = Date()
        let tailcatWins = try? await guest.dial(Iroh.join(tailcat: liveTC, iroh: deadVN)!, port: Tailcat.qrPort, timeout: Tailcat.qrDialTimeout)
        check(tailcatWins != nil && tailcatWins?.stream.viaIroh == false,
              "iroh down: the dial gets through over tailcat (\(String(format: "%.2f", Date().timeIntervalSince(t2))) s)")
        tailcatWins?.close()
        let lostVN = await eventually(Iroh.raceGrace + 2) { lost(.iroh) == 1 }
        check(lostVN, "and iroh is counted as failed or too slow (\(NetTrial.line(.iroh)))")
        let before = NetTrial.line(.iroh) + NetTrial.line(.tailcat)
        let neither = try? await guest.dial(Iroh.join(tailcat: deadTC, iroh: deadVN)!, port: Tailcat.qrPort, timeout: 6)
        check(neither == nil, "both down: the dial fails")
        try? await Task.sleep(nanoseconds: 500_000_000)
        check(NetTrial.line(.iroh) + NetTrial.line(.tailcat) == before, "and nothing is counted: the device is away")
    }

    // MARK: tailcat, iroh and both side by side

    enum Mode: String, CaseIterable { case tailcat, iroh, both }

    /// One round with nothing local: two new devices start, set a vault
    /// up, then unlock and sync. Seconds for each step.
    static func round(_ mode: Mode, _ i: Int) async throws -> (start: Double, setup: Double, unlock: Double) {
        let tag = "\(mode.rawValue.prefix(1))\(i)", vault = "bench \(mode.rawValue) \(i)"
        func node() -> TailcatNode { TailcatNode(secrets: MemorySecrets(), iroh: mode != .tailcat, tailcat: mode != .iroh) }
        let nodeA = node(), nodeB = node()
        defer { nodeA.stop(); nodeB.stop() }
        var t = Date()
        async let sa = nodeA.start()
        async let sb = nodeB.start()
        guard await sa != nil, await sb != nil else { throw ProtocolError.noHub }
        let start = Date().timeIntervalSince(t)

        let m = Device("Mac \(tag)"), p = Device("Phone \(tag)")
        let server = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: nodeA)
        defer { server.stop() }
        _ = try await server.start()
        let shown = OneShot<String>()
        let fm = try m.find(vault)
        var hooks = SetupHostHooks()
        hooks.showQR = { _, q in shown.resolve(q) }
        let h = Task {
            try await SetupHost.run(server: server, identity: m.identity, store: m.store, name: vault, slot: fm.slot,
                                    decoySlot: fm.decoySlot, deviceName: m.name, devices: 2, hooks: hooks)
        }
        let scanned = try splitQr(text: try await withTimeout(10) { try await shown.wait() })
        let fp = try p.find(scanned.vaultName)
        t = Date()
        let g = Task {
            try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: fp.slot, decoySlot: fp.decoySlot,
                                     deviceName: p.name, identity: p.identity,
                                     locator: FixedHosts(hosts: [], tailcat: TailcatTarget(node: nodeB, address: scanned.tailcat)),
                                     hooks: SetupGuestHooks())
        }
        let hr = try await withTimeout(60) { try await h.value }
        let gr = try await withTimeout(10) { try await g.value }
        let setup = Date().timeIntervalSince(t)
        try p.store.saveSetup(gr.stored, decoy: gr.decoy)
        try m.store.setVault(hr.stored)
        try p.store.setVault(gr.stored)
        server.stop()

        t = Date()
        let pair = try await TailcatTest.unlockOverTailcat(host: m, hostNode: nodeA, guest: p, guestNode: nodeB, vault: vault)
        defer { pair.pair.guest.currentLink?.close(); pair.server.stop() }
        guard await settled(pair.pair) else { throw ProtocolError.noHub }
        return (start, setup, Date().timeIntervalSince(t))
    }

    /// `VultiHarness --net-bench [rounds]`: the same rounds over tailcat,
    /// over iroh and over both, turn about, with each step's times, the
    /// failures, and which of the two connected first when both were tried.
    static func bench(rounds: Int) async {
        var times: [Mode: [(start: Double, setup: Double, unlock: Double)]] = [:]
        let modes = Mode.allCases.filter { ($0 == .tailcat || Iroh.isLinked) && ($0 == .iroh || Tailcat.isLinked) }
        NetTrial.reset()
        for i in 1...rounds {
            for mode in modes {
                let name = mode.rawValue.padding(toLength: 7, withPad: " ", startingAt: 0)
                do {
                    let r = try await round(mode, i)
                    times[mode, default: []].append(r)
                    print(String(format: "%2d  %@  start %.2f  setup %.2f  unlock %.2f", i, name, r.start, r.setup, r.unlock))
                } catch {
                    print(String(format: "%2d  %@  FAILED: \(error)", i, name))
                }
            }
        }
        func line(_ v: [Double]) -> String {
            guard !v.isEmpty else { return "-" }
            let s = v.sorted()
            return String(format: "median %.2f, worst %.2f", s[s.count / 2], s.last!)
        }
        for mode in modes {
            let t = times[mode] ?? []
            print("\(mode.rawValue): \(t.count) of \(rounds) rounds worked")
            print("   start:  " + line(t.map(\.start)))
            print("   setup:  " + line(t.map(\.setup)))
            print("   unlock: " + line(t.map(\.unlock)))
        }
        try? await Task.sleep(nanoseconds: UInt64((Iroh.raceGrace + 1) * 1_000_000_000))
        print("when both were tried:")
        print("   " + NetTrial.line(.iroh))
        print("   " + NetTrial.line(.tailcat))
    }
}
