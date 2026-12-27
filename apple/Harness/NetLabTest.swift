// The network lab (NetLab.swift): the Mac's and the phone's real engines
// over the networks people are actually on, offline and repeatable. Each
// part is a bug that shipped because the harness only ever used a perfect
// loopback (flows/bugs-found.md, layer multi-device-network):
//
//   - a phone on mobile data, nothing local: setup, unlock and sync still
//     go through, in time (b3-26, b6-13, b6-16);
//   - Wi-Fi that keeps devices apart: a local host that takes the hello
//     and never answers must not hold up the internet way (b5-33, b6-14);
//   - a big vault (1,500 logins) over a mobile link reaches the phone, and
//     a later edit sends the change, not the vault (b3-06, b5-22, b7-10);
//   - 30 changes on a good link arrive in seconds, not minutes (b8-02);
//   - a connection cut part way through the big sync: the next one finishes
//     it, and both devices end the same (b3-13, b7-20, b7-22);
//   - a device that goes quiet (asleep, out of signal): the other side sees
//     the link lost, and when it is back both sides' changes meet, once each;
//   - a device with no network does not hold up the others (b6-14).
//
// Run alone with `VultiHarness --net-lab`. Times are printed; the limits
// are generous on purpose, a few times what a good build takes.
import Foundation
import Network

enum NetLabTest {
    static let vault = "lab vault"
    /// Short link timers, so a lost link shows within seconds.
    static let quick = Link.Timing(ping: 1, lost: 4, tick: 0.25)

    /// Every part runs even after one fails, so one run shows each network bug; the run fails at the end.
    nonisolated(unsafe) static var failed: [String] = []
    static func check(_ ok: Bool, _ what: String) {
        print(ok ? "ok   " : "FAIL ", what)
        if !ok { failed.append(what) }
    }

    /// Known gaps: measured and printed every run, not failed, until fixed (then a check again).
    nonisolated(unsafe) static var gaps: [String] = []
    static func gap(_ ok: Bool, _ what: String) {
        print(ok ? "ok   " : "GAP  ", what)
        if !ok { gaps.append(what) }
    }

    static func run() async throws {
        try await parts()
        if !gaps.isEmpty { print("net lab: \(gaps.count) known gap(s): " + gaps.joined(separator: "; ")) }
        if !failed.isEmpty {
            print("net lab: \(failed.count) failed")
            exit(1)
        }
    }

    static func parts() async throws {
        let lab = NetLab()
        let m = Device("Lab Mac"), p = Device("Lab Phone"), a = Device("Lab Android")
        let nm = lab.node(m.name), np = lab.node(p.name), na = lab.node(a.name)
        for n in [nm, np, na] { _ = await n.start() }

        print("-- net lab: setup of three devices, the Android on mobile data with nothing local")
        lab.set(m.name, a.name, .mobile)
        lab.set(p.name, a.name, .mobile)
        var t = Date()
        try await setUp(lab: lab, host: (m, nm), guests: [(p, np, true), (a, na, false)])
        let setupTime = Date().timeIntervalSince(t)
        print("     took \(secs(setupTime))")
        check(setupTime < 20, "three devices set up with one only reachable over the internet, in \(secs(setupTime)) (limit 20 s)")
        check(try m.load(vault)!.tcs.all.count == 2 && a.store.main.mainRoster()?.tcs.count == 2,
              "every device keeps the others' internet addresses")

        print("-- net lab: unlock on mobile data, nothing local")
        t = Date()
        let mobile = try await unlock(lab: lab, host: (m, nm), guest: (a, na))
        check(await settled(mobile), "the Android unlocks with the Mac over the internet alone")
        print("     took \(secs(Date().timeIntervalSince(t)))")
        check(Date().timeIntervalSince(t) < 10, "in \(secs(Date().timeIntervalSince(t))) (limit 10 s)")
        mobile.lock()

        print("-- net lab: Wi-Fi that keeps devices apart (a local host that never answers)")
        let hole = try BlackHole()
        let holePort = try await hole.start()
        t = Date()
        let isolated = try await unlock(lab: lab, host: (m, nm), guest: (p, np), local: [(m.name, ep(holePort))])
        let isolatedTime = Date().timeIntervalSince(t)
        check(await settled(isolated), "the phone still unlocks, over the internet")
        check(isolatedTime < 8, "without waiting out the silent local host: \(secs(isolatedTime)) (limit 8 s)")
        isolated.lock()
        hole.stop()

        print("-- net lab: a big vault over mobile data")
        lab.set(m.name, p.name, .mobile)
        var big = try await unlock(lab: lab, host: (m, nm), guest: (p, np))
        check(await settled(big), "(Mac and phone unlocked)")
        big.guest.currentLink?.close()
        _ = await eventually { !big.host.isLinked(to: 2) }
        let logins = (0..<1500).map { i in
            EntryList.new(site: "site\(i).example", username: "user\(i)@example.com", password: "pw-\(i)-\(UUID().uuidString.prefix(8))",
                          notes: i % 3 == 0 ? "note \(i)" : "")
        }
        try await big.host.saveAll(logins)
        lab.resetCounts()
        t = Date()
        var auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest))
        let arrived = await eventually(90) { await AutoSyncTest.hosts(big.guest).count >= 1500 }
        let bigTime = Date().timeIntervalSince(t)
        let bigBytes = lab.bytes(m.name, p.name)
        print("     1,500 logins in \(secs(bigTime)), \(bigBytes / 1024) KB Mac to phone")
        check(arrived, "an import of 1,500 logins on the Mac reaches the phone over mobile data")
        check(bigTime < 45, "in \(secs(bigTime)) (limit 45 s at 1 MB/s)")
        check(await settled(big), "both end with the same vault")

        lab.resetCounts()
        var one = logins[7]
        one.password = "changed-once"
        one.updatedAt = VaultOps.now()
        try await big.host.save(one)
        check(await eventually(15) { await big.guest.session.contents.entries.contains { $0.id == one.id && $0.password == "changed-once" } },
              "one edit reaches the phone")
        let editBytes = lab.bytes(m.name, p.name)
        print("     one edit sent \(editBytes) bytes")
        check(editBytes < max(64 * 1024, bigBytes / 20), "an edit sends the change, not the vault: \(editBytes / 1024) KB of \(bigBytes / 1024) KB")

        print("-- net lab: 30 changes on a good link")
        lab.set(m.name, p.name, .wifi)
        auto.stop()
        _ = await eventually { !big.host.isLinked(to: 2) }
        // A save alone, nothing linked: what the phone's own saving costs in a vault this size.
        var ts = Date()
        for i in 0..<5 { try await big.guest.save(EntryList.new(site: "alone\(i).example", username: "s\(i)", password: "pw\(i)")) }
        let alone = Date().timeIntervalSince(ts) / 5
        print("     one save, nothing linked: \(Int(alone * 1000)) ms")
        gap(alone < 0.15, "a save in a vault of 1,500 logins takes \(Int(alone * 1000)) ms with nothing linked (limit 150 ms)")
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest))
        t = Date()
        let thirty = (0..<30).map { i in EntryList.new(site: "thirty\(i).example", username: "t\(i)", password: "pw\(i)") }
        for e in thirty { try await big.guest.save(e) }
        let savedIn = Date().timeIntervalSince(t)
        let thirtyIn = await eventually(30) { Set(await AutoSyncTest.hosts(big.host)).isSuperset(of: thirty.map(\.host)) }
        let thirtyTime = Date().timeIntervalSince(t)
        print("     took \(secs(thirtyTime)): \(secs(savedIn)) saving on the phone, then \(secs(thirtyTime - savedIn)) more to arrive; \(lab.bytes(p.name, m.name) / 1024) KB sent")
        check(thirtyIn && thirtyTime - savedIn < 3, "30 changes saved one by one on the phone are on the Mac \(secs(thirtyTime - savedIn)) after the last save (limit 3 s)")
        gap(savedIn / 30 < 0.15, "and each save, linked, takes \(Int(savedIn / 30 * 1000)) ms (limit 150 ms)")
        ts = Date()
        auto.stop()
        _ = await eventually { !big.host.isLinked(to: 2) }

        print("-- net lab: the connection cut part way through a big sync")
        let more = (0..<1500).map { i in EntryList.new(site: "more\(i).example", username: "m\(i)", password: "pw-m-\(i)") }
        try await big.host.saveAll(more)
        var cutting = NetLab.Path.mobile
        cutting.cutAfter = 150_000
        lab.set(m.name, p.name, cutting)
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest), interval: 2)
        _ = await eventually(10) { lab.dials.contains { $0.from == p.name && $0.ok } }
        try await Task.sleep(nanoseconds: 3_000_000_000)
        lab.set(m.name, p.name, .mobile)
        let healed = await eventually(90) { await AutoSyncTest.hosts(big.guest).count >= 3030 }
        check(healed, "after the cut, the next connection brings the rest (\(await AutoSyncTest.hosts(big.guest).count) of 3,030)")
        check(await settled(big), "both end with the same vault, nothing pending")
        let ids = await big.guest.session.contents.entries.map(\.id)
        check(Set(ids).count == ids.count, "no login twice")

        print("-- net lab: repeated cuts still make progress")
        auto.stop()
        // The open link closes: every connection from here on is cut.
        big.guest.currentLink?.close()
        check(await eventually(15) { !big.host.isLinked(to: 2) }, "(the last link closed)")
        let third = (0..<1500).map { i in EntryList.new(site: "third\(i).example", username: "c\(i)", password: "pw-c-\(i)") }
        try await big.host.saveAll(third)
        lab.set(m.name, p.name, cutting)
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest), interval: 2)
        // Every connection opens with what each side holds: a sketch (about 14 bits a record),
        // or to a device from before, a summary (32 bytes a record). Then each lands what
        // parts it can before the cut, and the next goes on from there.
        let cutsFrom = Date()
        lab.resetCounts()
        let thirdHosts = Set(third.map(\.host))
        // About 66 logins land a connection, and the lab's guest dials again about every 4 s.
        // Polled once a second: copying the guest's 6,000 logins every 50 ms
        // in a debug build holds up the very session that is syncing.
        var through = false
        for _ in 0..<150 where !through {
            through = thirdHosts.isSubset(of: Set(await AutoSyncTest.hosts(big.guest)))
            if !through { try await Task.sleep(nanoseconds: 1_000_000_000) }
        }
        let got = Set(await AutoSyncTest.hosts(big.guest)).intersection(thirdHosts).count
        print("     \(got) of 1,500 arrived in \(secs(Date().timeIntervalSince(cutsFrom))) with every connection cut at 150 KB (\(lab.dials.filter(\.ok).count) connections)")
        check(through, "a link that drops every 150 KB still gets a big change across in the end (\(got) of 1,500)")
        check(await settled(big), "and both end the same")
        auto.stop()
        lab.set(m.name, p.name, .mobile)

        print("-- net lab: a connection with nothing to sync costs little")
        big.guest.currentLink?.close()
        check(await eventually(15) { !big.host.isLinked(to: 2) }, "(the last link closed)")
        let summaries = (packSummary(summary: try await big.host.session.summary()).count
            + packSummary(summary: try await big.guest.session.summary()).count)
        lab.resetCounts()
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest), interval: 2)
        check(await eventually(20) { big.host.isLinked(to: 2) && big.guest.isLinked(to: 1) }, "(linked)")
        try await Task.sleep(nanoseconds: 3_000_000_000)
        let quiet = lab.bytes(m.name, p.name) + lab.bytes(p.name, m.name)
        let count = await big.host.session.contents.entries.count
        print("     \(quiet / 1024) KB both ways for \(count) logins (the summaries alone: \(summaries / 1024) KB)")
        check(quiet < 64 * 1024, "a connection between two devices with the same \(count) logins sends \(quiet / 1024) KB (limit 64 KB)")
        check(await settled(big), "and they stay the same")
        auto.stop()

        print("-- net lab: devices from before sketches still sync")
        big.guest.currentLink?.close()
        check(await eventually(15) { !big.host.isLinked(to: 2) }, "(the last link closed)")
        Wire.sketches = false
        let old = EntryList.new(site: "before-sketches.example", username: "old", password: "pw")
        try await big.host.save(old)
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest), interval: 2)
        check(await eventually(30) { await AutoSyncTest.hosts(big.guest).contains(old.host) }, "a change reaches the phone with summaries, as before")
        check(await settled(big), "and both end the same")
        auto.stop()
        Wire.sketches = true

        print("-- net lab: a device goes quiet, and comes back")
        _ = await eventually { !big.host.isLinked(to: 2) }
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest), interval: 2)
        check(await eventually(20) { big.host.isLinked(to: 2) && big.guest.isLinked(to: 1) }, "(linked)")
        lab.goOffline(p.name)
        t = Date()
        let noticed = await eventually(15) { !big.host.isLinked(to: 2) }
        check(noticed, "the Mac sees the phone's link lost after it went quiet, in \(secs(Date().timeIntervalSince(t))) (limit 15 s)")
        let onMac = EntryList.new(site: "while-away-mac.example", username: "a", password: "1")
        let onPhone = EntryList.new(site: "while-away-phone.example", username: "b", password: "2")
        try await big.host.save(onMac)
        try await big.guest.save(onPhone)
        lab.goOnline(p.name)
        let met = await eventually(30) {
            let mh = await AutoSyncTest.hosts(big.host), ph = await AutoSyncTest.hosts(big.guest)
            return mh.contains(onPhone.host) && ph.contains(onMac.host)
        }
        check(met, "back online, each side gets the other's change")
        check(await settled(big), "and they end the same")
        let macIds = await big.host.session.contents.entries.map(\.id)
        check(Set(macIds).count == macIds.count, "no login twice")
        auto.stop()

        print("-- net lab: a device with no network does not hold up the others")
        big.lock()
        lab.goOffline(a.name)
        big = try await unlock(lab: lab, host: (m, nm), guest: (p, np))
        big.guest.currentLink?.close()
        _ = await eventually { !big.host.isLinked(to: 2) }
        t = Date()
        auto = try await autoLink(lab: lab, host: (m, nm, big.host), guest: (p, np, big.guest), interval: 30)
        let linked = await eventually(15) { big.guest.isLinked(to: 1) }
        check(linked && Date().timeIntervalSince(t) < 6,
              "the phone links to the Mac in \(secs(Date().timeIntervalSince(t))) while its dial to the away Android waits (limit 6 s)")
        check(await eventually(30) { Connections.shared.waiting.first { $0.key == 3 }?.attempt == .noAnswer },
              "and the Inbox says the Android does not answer")
        auto.stop()
        try await reopened(lab: lab, owner: (m, nm, big.host))
        big.lock()
        lab.goOnline(a.name)
        for n in [nm, np, na] { n.stop() }
    }

    /// The owner's app is closed without a word and opened again: the
    /// member's session with it looks open, with nothing behind it.
    static func reopened(lab: NetLab, owner: (Device, TailcatNode, UnlockedDevice)) async throws {
        print("-- net lab: a member asks for a code just after the owner closed and reopened Vulti")
        let (m, nm, hd) = owner
        let f = Device("Lab Friend"), nf = lab.node(f.name)
        _ = await nf.start()
        let join = try await ShareTest.scan(hd, identity: m.identity, f)
        guard case .success(.shared) = join.guest else { check(false, "(a member joins: \(join.guest))"); return }
        var login = EntryList.new(site: "lab-code.example", username: "finn", password: "otp-pw")
        login.totp = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Lab", account: "finn")
        try await hd.save(login)
        try await hd.setShared(login.id, true)
        f.store.member.rememberMemberTc(nm.address, identity: m.pin)
        // The owner's own end is over 12 s after it vanished (its pings are off, so only answers keep a session);
        // the member's timers are the app's.
        let host = try AutoSyncHost(device: hd, identity: m.identity, from: m.name, advertise: false, loopbackOnly: true,
                                    timing: Link.Timing(ping: 600, lost: 12, tick: 0.25), tailcat: nm)
        _ = try await host.start()
        let key = try f.key.publicKey()
        let guest = AutoSyncGuest(context: {
            AutoSyncContext(identity: f.identity, name: f.name, main: f.store.main, ownKey: key, unlocked: nil, tailcat: nf.address)
        }, events: { _ in })
        // As in the app: a round of dials a minute, and at once for an ask or while one waits.
        let dialer = AutoSyncDialer(node: nf, guest: guest, main: f.store.main, after: 0)
        CodeAsks.shared.onAsk { dialer.round() }
        CodeAsks.shared.onWait { dialer.round() }
        defer {
            CodeAsks.shared.onAsk(nil)
            CodeAsks.shared.onWait(nil)
            dialer.stop(); guest.closeAll(); host.stop(); nf.stop()
        }
        dialer.start()
        check(await eventually(15) { guest.openSessions == 1 }, "(the member has a session with the owner's Mac)")
        let first = CodeAsks.shared.ask(host: "lab-code.example", username: "finn")
        check(await eventually(10) { CodeAsks.shared.asks().contains { $0.id == first } }, "an ask shows on the owner's Mac")
        CodeAsks.shared.decline(first)
        check(await eventually { CodeAsks.shared.status(first)?.state == .declined }, "(answered)")
        // A session that answers stays, and its device is not dialed again (the owner's others, with no session, are).
        lab.resetCounts()
        let kept = CodeAsks.shared.ask(host: "lab-code.example", username: "finn")
        try await Task.sleep(nanoseconds: 8_000_000_000)
        check(guest.openSessions == 1 && !lab.dials.contains { $0.from == f.name && $0.to == m.name },
              "a session that answers is kept while an ask waits")
        CodeAsks.shared.decline(kept)
        check(await eventually { CodeAsks.shared.status(kept)?.state == .declined }, "(answered)")
        lab.vanish(m.name)
        try await Task.sleep(nanoseconds: 14_000_000_000)
        check(guest.openSessions == 1, "(the member's session still looks open)")
        let t = Date()
        let second = CodeAsks.shared.ask(host: "lab-code.example", username: "finn")
        let seen = await eventually(40) { CodeAsks.shared.asks().contains { $0.id == second } }
        check(seen && Date().timeIntervalSince(t) < 15,
              "the next ask shows in \(secs(Date().timeIntervalSince(t))) (limit 15 s; the lost session would be noticed after 50 s)")
        CodeAsks.shared.decline(second)
        check(await eventually { CodeAsks.shared.status(second)?.state == .declined }, "and its answer comes back")
    }

    static func secs(_ t: Double) -> String { String(format: "%.1f s", t) }

    /// Setup of `vault` with the host's QR carrying its lab address. Each
    /// guest dials it over the lab, and also finds the host's loopback port
    /// when `local` (same Wi-Fi).
    static func setUp(lab: NetLab, host: (Device, TailcatNode), guests: [(Device, TailcatNode, Bool)]) async throws {
        let (h, hn) = host
        let server = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: hn)
        let port = try await server.start()
        defer { server.stop() }
        let qrs = (2...UInt8(guests.count + 1)).reduce(into: [UInt8: OneShot<String>]()) { $0[$1] = OneShot() }
        var hooks = SetupHostHooks()
        hooks.showQR = { slot, q in qrs[slot]?.resolve(q) }
        let found = try h.find(vault)
        let ht = Task {
            try await SetupHost.run(server: server, identity: h.identity, store: h.store, name: vault, slot: found.slot,
                                    decoySlot: found.decoySlot, deviceName: h.name, devices: guests.count + 1, hooks: hooks)
        }
        let gts = guests.enumerated().map { i, g in
            Task {
                let (d, n, local) = g
                let scanned = try splitQr(text: try await qrs[UInt8(i + 2)]!.wait())
                let f = try d.find(scanned.vaultName)
                let loc = FixedHosts(hosts: local ? [(h.name, ep(port))] : [], tailcat: TailcatTarget(node: n, address: scanned.tailcat))
                return try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: f.slot, decoySlot: f.decoySlot,
                                                deviceName: d.name, identity: d.identity, locator: loc, hooks: SetupGuestHooks())
            }
        }
        let hr = try await withTimeout(90) { try await ht.value }
        try h.store.setVault(hr.stored)
        hr.link?.end()
        for (g, task) in zip(guests, gts) {
            let r = try await withTimeout(30) { try await task.value }
            try g.0.store.saveSetup(r.stored, decoy: r.decoy)
            try g.0.store.setVault(r.stored)
            r.link?.end()
        }
    }

    /// `host` shows the unlock QR, `guest` scans it and reaches the host at
    /// the address in it, over the lab; `local` hosts are offered too.
    static func unlock(lab: NetLab, host: (Device, TailcatNode), guest: (Device, TailcatNode),
                       local: [(name: String, endpoint: NWEndpoint)] = []) async throws -> Pair {
        let (h, hn) = host, (g, gn) = guest
        let server = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: hn)
        let port = try await server.start()
        let shown = OneShot<String>()
        let hostStored = try h.load(vault)!
        let ht = Task {
            try await UnlockHost.run(server: server, identity: h.identity, stored: hostStored, name: h.name,
                                     showQR: { shown.resolve($0) })
        }
        let scanned = try splitQr(text: try await withTimeout(10) { try await shown.wait() })
        let guestStored = try g.load(scanned.vaultName)!
        let loc = FixedHosts(hosts: local, tailcat: TailcatTarget(node: gn, address: scanned.tailcat))
        let gt = Task {
            try await UnlockGuest.run(qr: scanned.qr, identity: g.identity, stored: guestStored, name: g.name,
                                      locator: loc, approve: { _ in true })
        }
        let (ho, go): (UnlockOutcome, UnlockOutcome)
        do { (ho, go) = try await withTimeout(40) { try await (ht.value, gt.value) } } catch { server.stop(); throw error }
        let hs = Box<UnlockedDevice.State>(), gs = Box<UnlockedDevice.State>()
        let hd = try await UnlockedDevice.start(stored: hostStored, unlocked: ho.unlocked, store: h.store, outcome: ho,
                                                quick: nil, grant: nil, linkTiming: quick, onState: { hs.value = $0 })
        let gd = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: g.store, outcome: go,
                                                quick: nil, grant: nil, linkTiming: quick, onState: { gs.value = $0 })
        return Pair(host: hd, guest: gd, hostState: hs, guestState: gs, askedName: "", server: server, port: port)
    }

    /// An automatic-sync host on the Mac's node and the phone's dialer, as
    /// the apps run them, dialing every `interval` seconds.
    final class Auto: @unchecked Sendable {
        let host: AutoSyncHost, guest: AutoSyncGuest, dialer: AutoSyncDialer
        init(host: AutoSyncHost, guest: AutoSyncGuest, dialer: AutoSyncDialer) { self.host = host; self.guest = guest; self.dialer = dialer }
        func stop() { dialer.stop(); guest.closeAll(); host.stop() }
    }

    static func autoLink(lab: NetLab, host: (Device, TailcatNode, UnlockedDevice), guest: (Device, TailcatNode, UnlockedDevice),
                         interval: TimeInterval = 5) async throws -> Auto {
        let (h, hn, hd) = host, (g, gn, gd) = guest
        let ah = try AutoSyncHost(device: hd, identity: h.identity, from: h.name, advertise: false, loopbackOnly: true,
                                  timing: quick, tailcat: hn)
        _ = try await ah.start()
        let key = try g.key.publicKey()
        let ag = AutoSyncGuest(timing: quick, yield: 0.2, context: {
            AutoSyncContext(identity: g.identity, name: g.name, main: g.store.main, ownKey: key, unlocked: gd, tailcat: gn.address)
        }, events: { _ in })
        let dialer = AutoSyncDialer(node: gn, guest: ag, main: g.store.main, interval: interval, after: 0,
                                    connected: { id in gd.isLinked(to: id) })
        dialer.start()
        return Auto(host: ah, guest: ag, dialer: dialer)
    }
}
