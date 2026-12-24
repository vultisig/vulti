// Several vaults on a device: rename, a second vault found only by its name,
// another vault as the main vault, Delete vault, and the move of a vault
// stored by the earlier single-vault version into a slot.
import Foundation

enum VaultsTest {
    /// What `d` does after scanning a rename QR; returns the new name.
    static func scanRename(_ d: Device, _ qr: String, _ loc: HostLocator) async throws -> (String, OpenedView?) {
        let scanned = try splitQr(text: qr)
        guard let stored = try d.find(scanned.vaultName).vault else { throw VaultNameError.missing }
        let rename = UnlockGuest.Rename(store: d.store, slot: { try d.slot($0) }, renaming: { _ in })
        let answer = try await UnlockGuest.answer(qr: scanned.qr, identity: d.identity, stored: stored, name: d.name,
                                                  locator: loc, approve: { _ in true }, rename: rename)
        guard case .renamed(let new, let opened) = answer else { throw ProtocolError.unexpected("unlocked") }
        return (new, openedView(opened))
    }

    /// The Mac renames the vault it opened as `typed` to `new`; `phones` scan in order.
    static func rename(typed: String, to new: String, phones: [Device]) async throws {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [("mac", ep(p))])
        let stored = try mac.find(typed).vault!
        let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
        let newSlot = try mac.slot(new)
        let host = Task { try await RenameHost.run(server: server, identity: mac.identity, stored: stored, store: mac.store,
                                                   newName: new, newSlot: newSlot, name: mac.name,
                                                   showQR: { n, q in qrs[n]!.resolve(q) }) }
        var guests: [Task<(String, OpenedView?), Error>] = []
        for (i, d) in phones.enumerated() {
            let qr = try await withTimeout(10) { try await qrs[UInt8(i + 1)]!.wait() }
            guests.append(Task { try await scanRename(d, qr, loc) })
            // The next QR only appears once this phone is ready.
            if i + 1 < phones.count { _ = try await withTimeout(10) { try await qrs[UInt8(i + 2)]!.wait() } }
        }
        if phones.count < 2 {
            // The second phone never scans: the user cancels on the Mac.
            try await Task.sleep(nanoseconds: 300_000_000)
            host.cancel(); server.stop()
            _ = try? await host.value
            for g in guests { _ = try? await withTimeout(10) { try await g.value } }
            throw ProtocolError.cancelled
        }
        let opened = try await withTimeout(20) { try await host.value }
        var all = [openedView(opened)]
        for g in guests {
            let (name, o) = try await withTimeout(10) { try await g.value }
            check(name == (try normalizeVaultName(name: new)), "a phone reports the new name")
            all.append(o)
        }
        lastOpened.value = all
    }

    static func renames() async throws {
        print("-- rename: the Mac hosts, both phones scan")
        try mac.reload(); try phone.reload(); try android.reload()
        let logBefore = try mac.stored.log.toBytes()
        let counts = [mac, phone, android].map(\.slotFiles.count)
        // Cancelled after one phone: nothing changes anywhere.
        let cancelled = await thrown { try await rename(typed: "main", to: "half", phones: [phone]) } != nil
        check(try cancelled && mac.load("main") != nil && phone.load("main") != nil && mac.load("half") == nil
              && phone.load("half") == nil && [mac, phone, android].map(\.slotFiles.count) == counts,
              "a rename cancelled before the second phone changes nothing")
        // The same phone twice is refused.
        let twice = await thrown { try await rename(typed: "main", to: "twice", phones: [phone, phone]) } != nil
        check(try twice && phone.load("main") != nil && phone.load("twice") == nil, "the second scan must be the other phone")
        try await rename(typed: "main", to: " New Name ", phones: [phone, android])
        let opened = lastOpened.value ?? []
        // Each with the records it holds (a device that never synced holds fewer).
        check(opened.count == 3 && opened.allSatisfy { $0?.name == "new name" && $0?.isDecoy == false }
              && opened[0]?.entries.isEmpty == false && opened[1]?.entries == opened[0]?.entries,
              "every device ends with the vault open under its new name, with its records (\(opened))")
        let moved = try [mac, phone, android].map { try $0.load("new name") }
        check(try moved.allSatisfy { $0 != nil } && moved[0]!.log.toBytes() == logBefore
              && moved.map { $0!.deviceId } == [1, 2, 3], "all three devices hold the vault under the new name, unchanged")
        check(try [mac, phone, android].allSatisfy { try $0.find("main").vault?.isDecoy == true },
              "the old name now opens the decoy vault on all three")
        check([mac, phone, android].map(\.slotFiles.count) == counts, "the number of slots is unchanged on each")
        check(mac.store.isVault(moved[0]!.vault) && mac.store.hasVault, "it is still the main vault for Get and Add")
        let rn = try await unlock(host: mac, guest: phone, vault: "new name")
        check(await settled(rn) && !rn.host.session.stored.isDecoy, "it unlocks under the new name")
        rn.lock()
        // Rename pressed in the decoy vault: the same steps, and nothing moves.
        try await rename(typed: "some wrong name", to: "other", phones: [android, phone])
        let decoyOpened = lastOpened.value ?? []
        check(decoyOpened.count == 3 && decoyOpened.allSatisfy { $0?.name == "other" && $0?.isDecoy == true },
              "from the decoy vault every device ends with the decoy open under the new name, as with the real one (\(decoyOpened))")
        check(try mac.load("other") == nil && phone.load("other") == nil && mac.load("new name") != nil
              && phone.load("new name") != nil && [mac, phone, android].map(\.slotFiles.count) == counts,
              "a rename from the decoy vault runs the same and changes nothing")
        // Back, so the rest of this run keeps its name.
        try await rename(typed: "new name", to: "main", phones: [android, phone])
        check(try mac.load("main") != nil && android.load("main") != nil && mac.load("new name") == nil, "and it can be renamed back")
    }

    static func second() async throws -> SetupHost.Result {
        print("-- a second vault, blind")
        try mac.reload(); try phone.reload(); try android.reload()
        let slotsBefore = (mac.slotFiles, phone.slotFiles)
        let quickBefore = (try Data(contentsOf: mac.store.quickURL), try Data(contentsOf: phone.store.quickURL))
        let second = try await setUp("Second", decoy: false).host
        check(second.stored.name == "second" && mac.slotFiles.count == slotsBefore.0.count + 1
              && phone.slotFiles.count == slotsBefore.1.count + 1, "the second vault is one more slot on each device")
        check(try second.stored.vault.toBytes() != mac.stored.vault.toBytes() && !mac.store.isVault(second.stored.vault)
              && mac.store.isVault(mac.stored.vault), "it is a different vault, and the first one stays the main vault")
        check(try mac.load("secund") == nil && mac.load("main second") == nil, "a wrong name finds nothing")
        check(try mac.load("  SECOND ")?.deviceId == 1, "the name is found however it is typed")
        do {
            // Nothing on disk says "main" or "second", and no file names a vault.
            var all = Data()
            for d in [mac, phone] {
                let e = FileManager.default.enumerator(at: d.dir, includingPropertiesForKeys: nil)!
                for case let f as URL in e.allObjects { all.append(Data(f.lastPathComponent.utf8)); all.append((try? Data(contentsOf: f)) ?? Data()) }
            }
            check(all.range(of: Data("second".utf8)) == nil && all.range(of: Data("Second".utf8)) == nil,
                  "no file name or file content holds the vault's name")
        }
        let secondUnlocked = try await UnlockedDevice.start(stored: second.stored, unlocked: second.unlocked, store: mac.store,
                                                            outcome: nil, quick: nil, grant: nil, onState: { _ in })
        try await secondUnlocked.save(EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw"))
        secondUnlocked.lock()
        let z = try await unlock(host: mac, guest: phone, vault: " second")
        check(await settled(z), "Mac and phone unlock the second vault by name")
        let zHosts = await z.guest.session.contents.entries.map(\.host)
        check(zHosts == ["hidden.example"], "it holds only its own logins: \(zHosts)")
        try await z.guest.save(EntryList.new(site: "also-hidden.example", username: "h2", password: "pw2"))
        check(await settled(z), "an edit in the second vault syncs")
        try await Task.sleep(nanoseconds: 500_000_000)
        check(z.hostState.value?.rebuilds == 0 && z.guestState.value?.rebuilds == 0, "a vault that is not the main vault never rebuilds the quick store")
        z.lock()
        check(try Data(contentsOf: mac.store.quickURL) == quickBefore.0 && Data(contentsOf: phone.store.quickURL) == quickBefore.1,
              "the quick store is untouched by the second vault")
        check(try await mac.quick.get(site: "hidden.example") == [], "Get does not see the second vault's logins")
        check(try phone.load("second")!.log.toBytes() == mac.load("second")!.log.toBytes(), "the second vault's log is saved in its own slot")
        check(await thrown { _ = try await unlock(host: mac, guest: android, vault: "nope") } != nil,
              "no vault under a name: nothing to unlock")
        // The main vault is unchanged by all this.
        let w = try await unlock(host: mac, guest: phone)
        check(await settled(w), "the main vault still unlocks")
        let wHasHidden = await w.host.session.contents.entries.contains { $0.host.contains("hidden") }
        check(!wHasHidden, "and has none of the second vault's logins")
        w.lock()
        return second
    }

    static func switchMain() async throws {
        // No main vault any more (docs/APP-PROTOCOL.md "Homes"): the vault
        // a store's files are of is the one saved in it first, and neither
        // saving nor unlocking another changes that. (A device's second
        // vault lives in its second home: HomesTest.)
        print("-- a store's vault stays its vault; delete a vault")
        let s2 = try mac.load("second")!, m1 = try mac.load("main")!
        check(mac.store.isVault(m1.vault) && !mac.store.isVault(s2.vault) && mac.store.hasVault
              && FileManager.default.fileExists(atPath: mac.store.quickURL.path),
              "another vault saved and unlocked beside it took nothing: the first is still the store's vault, its quick store kept")
        try await mac.quick.lockedAdd(EntryList.new(site: "late.example", username: "l", password: "late-pw"), main: mac.store.main)
        check(try mac.store.main.importProposals(into: s2, store: mac.store) == 0, "a locked save is not taken by a vault it was not made for")
        mac.store.main.removeNotes()
        let count = mac.slotFiles.count
        mac.store.delete(s2)
        check(try mac.load("second") == nil && mac.slotFiles.count == count && mac.store.hasVault && mac.store.isVault(m1.vault),
              "Delete of the other vault removes its slot only (a decoy keeps the slot count); the store's vault stays")
        // The parts that follow start from a store with no vault's files, as before.
        mac.store.clearVault()
        check(try !mac.store.hasVault && mac.load("main") != nil, "the other vault is still there")
    }
}
