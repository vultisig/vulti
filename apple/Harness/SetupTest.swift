// Setup of the run's vault "main" (the Mac hosts, both phones scan), the
// Mac's first saves straight after it, locked Get and Add, and a setup that
// fails part way.
import Foundation

enum SetupTest {
    static func run() async throws {
        print("-- setup (Mac hosts)")
        check(mac.slotFiles.isEmpty && !mac.store.hasVault, "a new device has no slots and no main vault")
        check(try mac.find("main").vault == nil, "a device with no vault opens nothing, whatever the name")
        let (macSetup, guestSetups) = try await setUp(" Main ")
        // Three devices: the host's partial in `done` opens the vault on each guest too.
        check(try guestSetups.allSatisfy { g in
            guard let hp = g.hostPartial, g.emergency == nil else { return false }
            let c = try g.stored.vault.unlockChallenge()
            _ = try g.stored.vault.unlock(publicShares: try g.stored.share.publicShares(),
                                          partials: [try g.stored.share.partialUnlock(challenge: c), hp])
            return true
        }, "both phones get the Mac's partial with done, and it opens the vault there")
        try mac.reload(); try phone.reload(); try android.reload()
        check(phone.stored.deviceId == 2 && android.stored.deviceId == 3, "phones got ids 2 and 3 in scan order")
        do {
            let all: [UInt8: String] = [1: mac.name, 2: phone.name, 3: android.name]
            let j = joins.value!
            check([mac.name, phone.name, android.name].allSatisfy { j[$0]!.last == JoinProgress(joined: all, complete: true) },
                  "the join picture ends with all three names on every device")
            check(j[mac.name]!.seen.first == JoinProgress(joined: [1: mac.name])
                  && j[mac.name]!.seen.map(\.joined.count) == [1, 2, 3, 3],
                  "on the Mac the dots fill one by one, the Mac's first")
            check(j[phone.name]!.seen.first?.joined == [1: mac.name, 2: phone.name],
                  "the first phone sees the Mac and itself, then the second phone")
            check(JoinProgress(joined: [1: "a", 2: "b"]).edge(1, 2) && !JoinProgress(joined: [1: "a", 2: "b"]).edge(1, 3)
                  && !JoinProgress(joined: all, newcomer: 3).edge(1, 3) && JoinProgress(joined: all, newcomer: 3).edge(1, 2)
                  && JoinProgress(joined: all, newcomer: 3, complete: true).edge(2, 3),
                  "a line fills when both ends joined, the new device's only when complete")
            check(JoinProgress.parse(["1": " Mac ", "4": "x", "2": "", "3": 5]) == [1: "Mac"],
                  "received names: ids 1 to 3, trimmed, empty dropped")
            check(mac.stored.names[2] == phone.name && phone.stored.names[3] == android.name,
                  "setup keeps the names the devices sent")
        }
        check(mac.stored.roster == phone.stored.roster && mac.stored.roster == android.stored.roster, "all three store the same roster")
        check(mac.stored.vaultPublicKey == phone.stored.vaultPublicKey && mac.stored.vaultPublicKey == android.stored.vaultPublicKey,
              "all three derived the same vault key")
        check(try mac.stored.vault.toBytes() == phone.stored.vault.toBytes(), "all three store the same vault")
        check(mac.stored.name == "main" && phone.stored.name == "main", "the phones took the vault's name from the QR")
        check(mac.store.isVault(mac.stored.vault) && phone.store.hasVault && android.store.hasVault, "the first vault is each device's main vault")
        let decoysAtStart = mac.slotFiles.count - 2
        check((5...11).contains(decoysAtStart) && mac.slotFiles.allSatisfy { $0.count == 64 },
              "the Mac's slots: the vault and its decoy vault among \(decoysAtStart) fillers, all named alike")

        // The Mac lands unlocked: open its session straight from setup.
        let macStates = Box<UnlockedDevice.State>()
        let macAfterSetup = try await UnlockedDevice.start(stored: macSetup.stored, unlocked: macSetup.unlocked, store: mac.store,
                                                           outcome: nil, quick: mac.quick, grant: nil,
                                                           onState: { macStates.value = $0 })
        check(await macAfterSetup.session.contents.entries.isEmpty && macStates.value?.linkedTo == nil,
              "Mac lands unlocked on an empty vault, not linked")
        check(await eventually { macStates.value?.rebuilds == 1 } && mac.auth.count == 0,
              "empty quick-store rebuild needs no user check")
        try await macAfterSetup.save(EntryList.new(site: "first.example", username: "u", password: "p1", notes: "n"))
        check(await macAfterSetup.session.contents.entries.map(\.host) == ["first.example"], "Mac saves an entry straight after setup")
        check(await eventually { macStates.value?.rebuilds == 2 } && mac.auth.count == 1,
              "Mac's first rebuild with a site asks once (\(mac.auth.count))")
        let firstGet = try await mac.quick.get(site: "https://first.example/login")
        check(firstGet == [Credential(username: "u", password: "p1", notes: "n", recent: true)]
              && mac.auth.count == 2, "Get on the Mac finds it, with a fresh user check (\(mac.auth.count) checks, \(firstGet?.count ?? -1) found, recent \(firstGet?.first?.recent == true))")
        macAfterSetup.lock()
        try mac.reload()

        print("-- locked Get / Add")
        let phoneGetsBefore = phone.auth.count
        try await phone.quick.lockedAdd(EntryList.new(site: "login.bank.com", username: "alice", password: "hunter2"),
                                        main: phone.store.main)
        check(phone.auth.count == phoneGetsBefore + 1, "locked Add asks once")
        check(try phone.load("main")!.log.toBytes() == phone.stored.log.toBytes(), "a locked save waits in the inbox, not in the slot")
        check(try await phone.quick.get(site: "www.bank.com") == [Credential(username: "alice", password: "hunter2")],
              "Get finds the locked save at once on the same device")
        check(try await phone.quick.get(site: "other.org") == [], "Get for an unknown site returns none")
        check(try await phone.quick.get(site: "  ") == nil, "Get for something that is not a site returns nil")
        check(phone.auth.count == phoneGetsBefore + 3, "each Get asks once (\(phone.auth.count - phoneGetsBefore) checks)")
        try await android.quick.lockedAdd(EntryList.new(site: "mail.example", username: "alice", password: "mail-pw"),
                                          main: android.store.main)
        android.auth.refuse = true
        check(await thrown { _ = try await android.quick.get(site: "mail.example") } is AuthCancelled,
              "a cancelled user check fails the Get")
        android.auth.refuse = false
        try phone.reload(); try android.reload()
    }

    static func failure() async throws {
        print("-- setup failure")
        let q = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
        var h = SetupHostHooks()
        h.showQR = { slot, x in q[slot]!.resolve(x) }
        let failStore = VaultStore(dir: tmp.appendingPathComponent("fail"), secrets: MemorySecrets())
        let failKey = SoftwareQuickKey().provider(AuthGrant(context: nil))
        let failSlot = try failStore.slot(name: "fail", key: failKey)
        let host = Task { try await SetupHost.run(server: loop, identity: SoftwareIdentity(), store: failStore,
                                                  name: "fail", slot: failSlot, hooks: h) }
        let first = Task {
            let scanned = try splitQr(text: try await q[2]!.wait())
            return try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: try phone.slot("fail"),
                                            identity: SoftwareIdentity(), locator: locator, hooks: SetupGuestHooks())
        }
        // The second phone connects and then drops before `confirmed`.
        let second = Task {
            let qr = try splitQr(text: try await q[3]!.wait()).qr
            let r = try SessionResponder(qr: qr, identity: SoftwareIdentity(), allowedPeers: nil)
            let ch = try await HostConnector.connect(locator: locator, sid: try readOffer(qr: qr).sessionId,
                                                     response: r.response(), complete: { try r.complete(finishMessage: $0) })
            ch.close()
        }
        _ = try? await second.value
        let hostFailed = await thrown { _ = try await withTimeout(20) { try await host.value } } != nil
        let otherFailed = await thrown { _ = try await withTimeout(20) { try await first.value } } != nil
        check(hostFailed && otherFailed, "a phone dropping mid-setup fails setup on the Mac and the other phone")
        check((try failStore.load(failSlot, name: "fail")) == nil && !failStore.hasVault, "failed setup leaves nothing stored")
    }
}
