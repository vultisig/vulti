// The inbox of locked saves across the two implementations
// (scripts/interop-inbox.sh): this harness (the Swift apps' code) and the
// Kotlin engine (android/engine-test, `interop <dir>`), each in its own
// process, over real TCP on 127.0.0.1. They take turns through files in a
// shared folder: one writes `<step>`, the other waits for it.
//
// 1. Setup: the Swift Mac hosts, the Swift phone scans, the Kotlin device
//    scans third (setup.port, setup.qr -> setup.done).
// 2. Kotlin locked, Swift unlocked: the Kotlin device saves while locked,
//    then automatic sync hands its inbox to the Swift Mac's host
//    (a.host -> a.done).
// 3. Swift locked, Kotlin unlocked: the Kotlin device unlocks with the Swift
//    phone and hosts automatic sync; the locked Swift Mac's save goes to it
//    (b.ready, b.qr/b.port, b.auto -> b.swift -> b.done).
// 4. Both locked: the Swift Mac hosts while locked; the Kotlin device, also
//    locked, connects and each keeps a copy of the other's saves, the Kotlin
//    file's blob included (c.blob, c.host -> c.done -> c.swift).
import CryptoKit
import Foundation
import Network

enum InteropTest {
    static var dir: URL!

    /// Writes a step's file whole (the other side polls for it).
    static func put(_ name: String, _ text: String) throws {
        let tmpFile = dir.appendingPathComponent(".\(name).tmp")
        try text.write(to: tmpFile, atomically: true, encoding: .utf8)
        try FileManager.default.moveItem(at: tmpFile, to: dir.appendingPathComponent(name))
    }

    /// Waits for the other side's step; fails the run if it never comes.
    static func take(_ name: String, timeout: Double = 90) async throws -> String {
        let u = dir.appendingPathComponent(name)
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if let s = try? String(contentsOf: u, encoding: .utf8) { return s.trimmingCharacters(in: .whitespacesAndNewlines) }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        throw ProtocolError.unexpected("timed out waiting for \(name) from the Kotlin side")
    }

    static func run(_ at: URL) async throws {
        dir = at
        let site = "interop-kotlin.example", swiftSite = "interop-swift.example"

        print("-- interop: setup (Swift Mac hosts, Swift phone and the Kotlin device scan)")
        let qrs = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
        var hooks = SetupHostHooks()
        hooks.showQR = { slot, q in qrs[slot]!.resolve(q) }
        let found = try mac.find("main")
        let h = Task { try await SetupHost.run(server: loop, identity: mac.identity, store: mac.store, name: "main",
                                               slot: found.slot, decoySlot: found.decoySlot,
                                               deviceName: mac.name, devices: 3, hooks: hooks) }
        let ph = Task {
            let scanned = try splitQr(text: try await qrs[2]!.wait())
            let f = try phone.find(scanned.vaultName)
            return try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: f.slot,
                                            decoySlot: f.decoySlot, deviceName: phone.name,
                                            identity: phone.identity, locator: locator, hooks: SetupGuestHooks())
        }
        try put("setup.port", "\(port)")
        try put("setup.qr", try await qrs[3]!.wait())
        let r = try await withTimeout(90) { try await h.value }
        let pr = try await withTimeout(30) { try await ph.value }
        try phone.store.saveSetup(pr.stored, decoy: pr.decoy)
        for (d, v) in [(mac, r.stored), (phone, pr.stored)] where !d.store.hasMain { try d.store.setMain(v.vault) }
        let kotlinSetup = try await take("setup.done")
        try mac.reload(); try phone.reload()
        check(kotlinSetup == "3" && mac.stored.roster.count == 3,
              "interop: the Kotlin device joined the Swift Mac's setup as device 3 (\(kotlinSetup))")
        // As the apps do: the main vault's roster beside it, for automatic sync.
        try mac.store.setMain(mac.stored); try phone.store.setMain(phone.stored)

        print("-- interop: Kotlin locked -> Swift unlocked")
        let a = try await unlock(host: mac, guest: phone)
        check(await settled(a), "interop: the Swift Mac and phone are unlocked and linked")
        let host = try AutoSyncHost(device: a.host, identity: mac.identity, from: mac.name, advertise: false,
                                    loopbackOnly: true)
        let hostPort = try await host.start()
        try put("a.host", "\(hostPort)")
        let kotlinA = try await take("a.done")
        check(kotlinA == "ok", "interop: on the Kotlin device the save was unsynced, then handed over with its note (\(kotlinA))")
        check(await eventually(20) { await a.host.session.contents.entries.contains { $0.host == site && $0.password == "k-pw" } },
              "interop: the Kotlin device's locked save is in the Swift vault")
        check(await eventually { await a.guest.session.contents.entries.contains { $0.host == site } },
              "interop: and on the Swift phone linked to it")
        host.stop()
        a.lock()
        try mac.reload(); try phone.reload()

        print("-- interop: Swift locked -> Kotlin unlocked")
        try await mac.quick.lockedAdd(EntryList.new(site: swiftSite, username: "sam", password: "s-pw"), main: mac.store.main)
        check(mac.store.unsyncedCount() == 1 && UnsyncedTest.files(mac.store.main, "note").count == 1,
              "interop: the locked Swift Mac holds one unsynced change, with its note (\(mac.store.unsyncedCount()) / \(UnsyncedTest.files(mac.store.main, "note").count) notes / \(mac.store.main.inboxEntries().count) items)")
        try put("b.ready", "1")
        // The Kotlin device shows its unlock QR; the Swift phone scans it.
        let kPort = UInt16(try await take("b.port"))!
        let scanned = try splitQr(text: try await take("b.qr"))
        guard let phoneStored = try phone.find(scanned.vaultName).vault else { throw VaultNameError.missing }
        let go = try await withTimeout(30) {
            try await UnlockGuest.run(qr: scanned.qr, identity: phone.identity, stored: phoneStored, name: phone.name,
                                      locator: FixedHosts(hosts: [("kotlin", ep(kPort))]), approve: { _ in true })
        }
        let phoneUnlocked = try await UnlockedDevice.start(stored: phoneStored, unlocked: go.unlocked, store: phone.store,
                                                           outcome: go, quick: nil, grant: AuthGrant(context: nil),
                                                           onState: { _ in })
        let autoPort = UInt16(try await take("b.auto"))!
        let events = AutoSyncTest.Events()
        let key = try mac.key.publicKey()
        let g = AutoSyncGuest(context: {
            AutoSyncContext(identity: mac.identity, name: mac.name, main: mac.store.main, ownKey: key, unlocked: nil)
        }, events: { events.add($0) })
        await g.connect(ep(autoPort))
        let synced = await eventually(20) { events.count(.synced) >= 1 && mac.store.main.inboxItems().isEmpty }
        check(synced, "interop: the locked Swift Mac synced with the Kotlin host and its inbox items were taken")
        let clear = mac.store.unsyncedCount() == 0 && UnsyncedTest.files(mac.store.main, "note").isEmpty
        check(clear, "interop: their notes went with them: nothing unsynced on the Mac")
        try put("b.swift", synced && clear ? "ok" : "inbox \(mac.store.unsyncedCount())")
        let kotlinB = try await take("b.done")
        check(kotlinB == "ok", "interop: the Swift Mac's locked save is in the Kotlin vault (\(kotlinB))")
        check(await eventually { await phoneUnlocked.session.contents.entries.contains { $0.host == swiftSite } },
              "interop: and on the Swift phone linked to it")
        g.closeAll()
        phoneUnlocked.lock()

        print("-- interop: both locked, each carries the other's saves")
        try await mac.quick.lockedAdd(EntryList.new(site: "carry-swift.example", username: "sam", password: "sc-pw"), main: mac.store.main)
        let lockedHost = try LockedSyncHost(identity: mac.identity, main: mac.store.main, blobs: mac.store.blobs,
                                            noteKey: try mac.key.publicKey(), name: mac.name, advertise: false,
                                            loopbackOnly: true, pollInterval: LockedInboxTest.poll, tailcat: nil)
        try put("c.host", "\(try await lockedHost.start())")
        let blob = try await take("c.blob")
        let kotlinC = try await take("c.done")
        check(kotlinC == "ok", "interop: the Kotlin device carries the locked Swift Mac's save (\(kotlinC))")
        let got = await eventually(30) {
            LockedInboxTest.carried(mac).count == 2 && LockedInboxTest.own(mac).count == 1 && mac.store.blobs.has(blob)
        }
        check(got, "interop: the locked Swift Mac carries the Kotlin device's login and file, blob included " +
              "(\(LockedInboxTest.carried(mac).count) carried)")
        // Drops ("Drops"): one each way between the two implementations, both locked.
        let macKey = try mac.key.publicKey()
        let dropHub = DropHub.of(mac.store)
        let knows = await eventually(20) { mac.store.main.peerKeys().count >= 2 }
        check(knows, "interop: the Swift Mac learned the Kotlin device's quick key from its `drops`")
        let swiftBytes = FilesTest.randomBytes(Int(fileChunkSize()) * 2 + 777)
        let sd = try dropHub.drop(data: swiftBytes, name: "swift.bin", mime: "application/octet-stream", from: mac.name, ownKey: macKey)
        try put("c.drop", "\(sd.id) \(Wire.b64(Data(SHA256.hash(data: swiftBytes))))")
        let kd = try await take("c.kdrop")
        let heard = await eventually(30) { dropHub.store.get(kd) != nil }
        check(heard, "interop: the Swift Mac hears of the Kotlin device's drop")
        var kotlinDrop = Data()
        if heard {
            let t = try dropHub.store.ticket(kd, key: mac.key.provider(AuthGrant(context: nil)), ownKey: macKey)
            for i in 0..<fileChunkCount(size: t.file.size) { kotlinDrop.append(try await dropHub.read(t, index: i)) }
            check(t.file.name == "kotlin.bin" && t.from == "Kotlin Android", "interop: its ticket opens here (\(t.file.name), \(t.from))")
        }
        check(kotlinDrop.count == 600_000 && kotlinDrop.enumerated().allSatisfy { $0.element == UInt8($0.offset % 197) },
              "interop: the Swift Mac reads the Kotlin device's drop (\(kotlinDrop.count) bytes)")
        let taken = await eventually(30) { dropHub.store.get(sd.id) == nil && dropHub.store.gone().contains(sd.id) }
        check(taken, "interop: the Swift Mac deletes its drop once the Kotlin device has it")
        // A large drop each way, timed: both devices still locked.
        let bigMb = 48
        let sb = try dropHub.drop(data: FilesTest.randomBytes(bigMb * 1024 * 1024), name: "sbig.bin", mime: "application/octet-stream", from: mac.name, ownKey: macKey)
        try put("c.bigdrop", sb.id)
        let kbig = try await take("c.kbig")
        let heardBig = await eventually(30) { dropHub.store.get(kbig) != nil }
        check(heardBig, "interop: the Swift Mac hears of the Kotlin device's large drop")
        let bigAt = Date()
        dropHub.take(kbig)
        let tookBig = await eventually(180) { dropHub.store.get(kbig)?.have == true }
        check(tookBig, "interop: and takes it whole")
        print(String(format: "interop bench: Kotlin to Swift %.1f MB/s", Double(bigMb) / Date().timeIntervalSince(bigAt)))
        let bigGone = await eventually(180) { dropHub.store.get(sb.id) == nil }
        check(bigGone, "interop: the Swift Mac deletes its large drop once the Kotlin device has it")
        // "Changes by way of a locked device": each side's ask reaches the other, and a list
        // carried here reaches the device it is for.
        let asked = await eventually(20) { !mac.store.main.relayAsks(own: macKey).isEmpty }
        check(asked, "interop: the locked Kotlin device told the Swift Mac what it last saw")
        if let ask = mac.store.main.relayAsks(own: macKey).first {
            let note = try sealUnsyncedNote(deviceKey: ask.key, note: UnsyncedNote(site: "relay-swift.example", username: "sam",
                                                                                   kind: "add", at: VaultOps.now()))
            mac.store.main.takeLists([RelayList(to: SharedContainer.keyId(ask.key), seen: ask.seen, at: VaultOps.now(), news: 3,
                                                changes: [Wire.b64(note)])], own: macKey)
            // "Uses told by a locked device": a login used here, told to the Kotlin device.
            let use = try sealUnsyncedNote(deviceKey: ask.key, note: UnsyncedNote(site: "use-swift.example", username: "uma",
                                                                                  kind: "used", at: VaultOps.now()))
            mac.store.main.takeUses([RelayUse(to: SharedContainer.keyId(ask.key), at: VaultOps.now(), note: Wire.b64(use))], own: macKey)
        }
        let listed = await eventually(30) { mac.store.main.news == 4 && mac.store.main.newsNotes().count == 1 }
        check(listed, "interop: a list the Kotlin device carried for the Swift Mac reached it (\(mac.store.main.news))")
        let named = ((try? await mac.quick.news(main: mac.store.main))?.changes ?? []).map(\.username)
        check(named == ["kim"], "interop: and its note opens here (\(named))")
        let told = await eventually(30) { mac.store.main.newsUses().count == 1 }
        check(told, "interop: a login used on the locked Kotlin device was told to the Swift Mac")
        let used = ((try? await mac.quick.news(main: mac.store.main))?.used ?? []).map(\.username)
        check(used == ["kit"], "interop: and it is listed here as used (\(used))")
        try put("c.swift", got && asked && listed && told ? "ok" : "no")
        lockedHost.stop()
    }
}
