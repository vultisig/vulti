// The decoy vault: what any wrong name opens, slot files that give nothing
// away, what the real vault chooses to show in it, and a vault from before
// the decoy existed.
import Foundation

enum DecoyTest {
    static func run() async throws {
        print("-- the decoy vault")
        try mac.reload(); try phone.reload(); try android.reload()
        do {
            let wrong = try mac.find("not the name")
            check(try wrong.vault?.isDecoy == true && wrong.vault?.vault.toBytes() != mac.stored.vault.toBytes()
                  && mac.find(" MAIN ").vault?.isDecoy == false, "the right name opens the vault, any other name the decoy vault")
            check(try phone.find("x").vault?.isDecoy == true && android.find("y").vault?.isDecoy == true,
                  "both phones have held the decoy vault since setup")
            check(!mac.store.isMain(wrong.vault!.vault), "the decoy vault is never the main vault")
        }
        do {
            // Fillers are written once, a vault's slot often: times and file ids
            // must not single out the live slots (VaultStore.level).
            let fm = FileManager.default
            let slots = mac.dir.appendingPathComponent("slots")
            func look() throws -> (times: Set<[Date?]>, ids: Set<Int>) {
                let attrs = try fm.contentsOfDirectory(at: slots, includingPropertiesForKeys: nil)
                    .map { try fm.attributesOfItem(atPath: $0.path) }
                return (Set(attrs.map { [$0[.modificationDate] as? Date, $0[.creationDate] as? Date] }),
                        Set(attrs.compactMap { ($0[.systemFileNumber] as? NSNumber)?.intValue }))
            }
            let before = try look()
            try await Task.sleep(nanoseconds: 1_100_000_000)
            try mac.store.save(mac.stored)
            let saved = try look()
            check(saved.times.count == 1 && saved.ids.count == mac.slotFiles.count && saved.ids.isDisjoint(with: before.ids),
                  "after a save every slot file is new and has the same creation and modification time")
            let quickWas = try? Data(contentsOf: mac.store.quickURL)
            try (quickWas ?? Data([1])).write(to: mac.store.quickURL)
            try await Task.sleep(nanoseconds: 1_100_000_000)
            mac.store.level()
            let q = try fm.attributesOfItem(atPath: mac.store.quickURL.path)
            check(try look().times == [[q[.modificationDate] as? Date, q[.creationDate] as? Date]],
                  "an unlock gives the quick store the slots' times")
            if quickWas == nil { try fm.removeItem(at: mac.store.quickURL) }
        }
        // A wrong name on the host: the QR carries it, so the guest opens its decoy too.
        let dq = try await unlock(host: mac, guest: phone, vault: "wrong name")
        check(await settled(dq), "a wrong name unlocks like any name")
        let dqEntries = await dq.host.session.contents.entries
        check(dqEntries.isEmpty && dq.host.session.stored.isDecoy && dq.guest.session.stored.isDecoy,
              "both are in the decoy vault, which starts empty")
        let dqLooksReal = await eventually {
            let h = await dq.host.session.contents.decoy, g = await dq.guest.session.contents.decoy
            return h?.ids == [] && g?.ids == []
        }
        let dqSlots = mac.slotFiles
        check(dqLooksReal && dq.hostState.value?.rebuilds == 0 && dqSlots == mac.slotFiles,
              "like any vault it has a decoy state, with nothing in it; it makes no vault of its own and leaves the quick store alone")
        dq.lock()

        // The real vault chooses what the decoy shows.
        let r1 = try await unlock(host: mac, guest: phone)
        _ = await settled(r1)
        let harmless = await r1.host.session.contents.entries.first { $0.host == "login.bank.com" }!
        let r1Count = await r1.host.session.contents.entries.count
        let r1Ids = await r1.host.session.contents.decoy?.ids
        check(r1Ids == [], "the real vault has a decoy with nothing in it yet")
        try await r1.host.setDecoy(harmless.id, true)
        check(await settled(r1), "choosing an item syncs")
        let r1Guest = await r1.guest.session.contents
        check(r1Guest.decoy?.ids == [harmless.id] && r1Guest.entries.count == r1Count,
              "the linked phone sees the item marked for the decoy; the list itself is unchanged")
        _ = await decoyKept(r1.host); _ = await decoyKept(r1.guest)
        r1.lock()
        // The Mac and the third device open the decoy: the Mac has the copy, the
        // third device gets it over the link.
        let d2 = try await unlock(host: mac, guest: android, vault: "anything else")
        check(await settled(d2), "the decoy vault syncs like any vault")
        let d2Entries = await d2.guest.session.contents.entries
        check(d2Entries.map(\.id) == [harmless.id] && d2Entries[0].host == "login.bank.com"
              && d2Entries[0].password == harmless.password && !d2Entries[0].quick,
              "the decoy holds the chosen login and nothing else: \(d2Entries.map(\.host))")
        d2.lock()
        // Changing the login in the real vault changes its decoy copy; taking it out removes it.
        let r2 = try await unlock(host: phone, guest: mac)
        _ = await settled(r2)
        try await r2.host.save(EntryList.edited(harmless, site: harmless.host, username: harmless.username, password: "changed-pw",
                                                notes: harmless.notes, quick: harmless.quick))
        check(await settled(r2), "an edit in the real vault syncs")
        _ = await decoyKept(r2.host); _ = await decoyKept(r2.guest)
        r2.lock()
        let d3 = try await unlock(host: phone, guest: mac, vault: "nope")
        _ = await settled(d3)
        let d3Password = await d3.host.session.contents.entries.first?.password
        check(d3Password == "changed-pw", "the decoy copy follows an edit made in the real vault")
        let d3History = await d3.host.session.contents.entries.first?.passwordHistory
        check(d3History?.isEmpty == true, "and has no password history: the real vault's earlier password stays out of the decoy")
        // The decoy's own "Show in decoy" works on its screen, and changes nothing real.
        let d3Entry = await d3.host.session.contents.entries[0]
        try await d3.host.setDecoy(d3Entry.id, true)
        _ = await settled(d3)
        let d3Marked = await d3.guest.session.contents.decoy?.ids
        check(d3Marked == [d3Entry.id], "inside the decoy vault, marking an item for the decoy behaves as in a real vault")
        // An edit made inside the decoy is undone by the next real unlock.
        try await d3.host.save(EntryList.new(site: "made-in-decoy.example", username: "x", password: "y"))
        _ = await settled(d3)
        d3.lock()
        let r3 = try await unlock(host: mac, guest: phone)
        _ = await settled(r3)
        _ = await decoyKept(r3.host); _ = await decoyKept(r3.guest)
        try await r3.guest.setDecoy(harmless.id, false)
        check(await settled(r3), "taking the item out syncs")
        _ = await decoyKept(r3.host); _ = await decoyKept(r3.guest)
        let r3Entries = await r3.host.session.contents.entries
        check(r3Entries.contains { $0.id == harmless.id && $0.password == "changed-pw" }
              && !r3Entries.contains { $0.host == "made-in-decoy.example" },
              "the real vault keeps the login and never sees what was typed into the decoy")
        check(r3Entries.first { $0.id == harmless.id }?.passwordHistory.first?.password == harmless.password,
              "the real vault keeps the replaced password in the login's history")
        r3.lock()
        let d4 = try await unlock(host: mac, guest: phone, vault: "x")
        _ = await settled(d4)
        let d4Entries = await d4.host.session.contents.entries
        check(d4Entries.isEmpty, "the decoy is empty again: \(d4Entries.map(\.host))")
        d4.lock()
        do {
            // A vault from before the decoy existed gets one at its first unlock.
            let pre = Device("Pre")
            // A vault of its own: a sharing made here, whose device 1 holds k (only it creates the vault).
            let ctx = Wire.random(16)
            let sessions = try [UInt8(1), 2, 3].map { try SetupSession(deviceId: $0, context: ctx) }
            let dealings = try sessions.map { try $0.dealing() }
            let share = try sessions[0].finalize(dealings: dealings, sharesForMe: Dictionary(uniqueKeysWithValues:
                try zip([UInt8(1), 2, 3], sessions).map { ($0.0, try $0.1.shareFor(recipient: 1)) }))
            let nv = try createVaultUnlocked(share: share)
            let found = try pre.find("before")
            let stored = StoredVault(name: "before", slot: found.slot, deviceId: 1, roster: mac.stored.roster, vault: nv.vault,
                                     share: share, log: VaultLog(), decoySlot: found.decoySlot)
            try pre.store.save(stored)
            check(try pre.find("other").vault == nil, "before its first unlock such a device has no decoy vault")
            let u = try await UnlockedDevice.start(stored: stored, unlocked: nv.unlocked, store: pre.store, outcome: nil,
                                                   quick: nil, grant: nil, onState: { _ in })
            let made = await eventually { (try? pre.find("other").vault?.isDecoy) == true }
            let preState = await u.session.contents
            check(made && preState.decoy?.ids == [] && preState.entries.isEmpty, "its first unlock creates the decoy vault")
            u.lock()
            // Delete vault pressed inside the decoy: everything goes.
            try pre.store.setMain(nv.vault)
            check(try pre.find("whatever").vault?.isDecoy == true && pre.store.hasMain, "the decoy opens; the device has a main vault")
            pre.store.deleteEverything()
            check(try pre.find("before").vault == nil && pre.find("whatever").vault == nil && !pre.store.hasMain
                  && (5...11).contains(pre.slotFiles.count),
                  "Delete vault in the decoy leaves no vault under any name, only new fillers")
        }
    }

    /// Settings, "Use retired logins as decoy" (docs/SPEC.md 6.12): the decoy
    /// vault, the linked device and Get held follow it. Alone: `--decoy-retired`.
    static func retired() async throws {
        print("-- use retired logins as decoy")
        // What the decoy shows, and its store, without devices.
        do {
            let picked = EntryList.new(site: "picked.com", username: "p", password: "p1")
            var old = EntryList.new(site: "old-shop.com", username: "o", password: "o1")
            old.retiredAt = 100
            let off = DecoyState(vault: Data(), ids: [picked.id], createdAt: 1, updatedAt: 1)
            var on = off; on.retired = true
            check(DecoyOps.shows([picked, old], off).map(\.id) == [picked.id]
                  && DecoyOps.shows([picked, old], on).map(\.id) == [picked.id, old.id]
                  && DecoyOps.shows([picked, old], on).allSatisfy { $0.retiredAt == 0 },
                  "off: the chosen login; on: the retired one too, in use in the decoy")
            let both: Set<String> = [picked.id, old.id]
            check(Set(EntryList.visible([picked, old], query: "", sort: .name, only: both).map(\.id)) == both
                  && Set(EntryList.visible([picked, old], query: "", sort: .name, filter: .passwords, only: both).map(\.id)) == both
                  && EntryList.visible([picked, old], query: "shop", sort: .name, only: both).map(\.id) == [old.id]
                  && EntryList.visible([picked, old], query: "", sort: .name).map(\.id) == [picked.id],
                  "the list's decoy tab shows the retired login (by kind and search too); the vault's list still does not")
            let dir = tmp.appendingPathComponent("decoy-retired", isDirectory: true)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let tier = QuickTier(url: dir.appendingPathComponent("quick.bin"), key: SoftwareQuickKey(), auth: CountingAuth())
            try await tier.rebuild(entries: [picked, old], session: SessionGrant(AuthGrant(context: nil)), memo: QuickKeyMemo(),
                                   decoyIds: [picked.id, old.id])
            let held = try await tier.findDecoy(site: "old-shop.com")?.map(\.password)
            let get = try await tier.findWithFiles(site: "old-shop.com")
            check(held == ["o1"] && get?.isEmpty == true, "Get held finds the retired login; Get does not")
            await tier.erase()
        }
        // On the devices: the setting syncs and the decoy vault shows it.
        let r1 = try await unlock(host: mac, guest: phone)
        _ = await settled(r1)
        let login = EntryList.new(site: "retired-shop.example", username: "r", password: "r3tired")
        try await r1.host.save(login)
        _ = await settled(r1)
        var gone = await r1.host.session.contents.entries.first { $0.id == login.id }!
        gone.retiredAt = VaultOps.now()
        gone.updatedAt = max(VaultOps.now(), gone.updatedAt + 1)
        try await r1.host.save(gone)
        _ = await settled(r1)
        let offIds = await r1.host.session.contents.decoy?.shown ?? []
        check(!offIds.contains(login.id), "off: a retired login is not in the decoy")
        try await r1.host.setDecoyRetired(true)
        check(await settled(r1), "turning it on syncs")
        let hostDecoy = await r1.host.session.contents.decoy
        let guestDecoy = await r1.guest.session.contents.decoy
        check(hostDecoy?.retired == true && guestDecoy?.retired == true && hostDecoy?.shown.contains(login.id) == true
              && guestDecoy?.shown.contains(login.id) == true && hostDecoy?.ids.contains(login.id) == false,
              "on, on both: the decoy shows the retired login; the marks stay as chosen")
        _ = await decoyKept(r1.host); _ = await decoyKept(r1.guest)
        r1.lock()
        let d1 = try await unlock(host: mac, guest: phone, vault: "some other name")
        _ = await settled(d1)
        let inDecoy = await d1.host.session.contents.entries.first { $0.id == login.id }
        check(inDecoy?.password == "r3tired" && inDecoy?.retiredAt == 0, "the decoy vault lists it as a login in use")
        d1.lock()
        let r2 = try await unlock(host: phone, guest: mac)
        _ = await settled(r2)
        try await r2.host.setDecoyRetired(false)
        check(await settled(r2), "turning it off syncs")
        _ = await decoyKept(r2.host); _ = await decoyKept(r2.guest)
        let offAgain = await r2.guest.session.contents.decoy
        check(offAgain?.retired == false && offAgain?.shown.contains(login.id) == false, "off again: it leaves the decoy")
        r2.lock()
        let d2 = try await unlock(host: mac, guest: phone, vault: "yet another")
        _ = await settled(d2)
        let afterOff = await d2.host.session.contents.entries.contains { $0.id == login.id }
        check(!afterOff, "and the decoy vault no longer has it")
        d2.lock()

        // A decoy record that names a decoy vault this vault cannot open (as
        // the version 3 migration left it) is recorded again from the slot.
        let r3 = try await unlock(host: mac, guest: phone)
        _ = await settled(r3)
        let good = await r3.host.session.contents.decoy!
        var stale = good
        stale.vault = Data(#"{"entry":"04ab","wrapped_m":"00"}"#.utf8)
        stale.updatedAt = max(VaultOps.now(), good.updatedAt + 1)
        try await r3.host.save(try decoyEntry(state: stale))
        let slot = r3.host.session.stored.decoySlot!
        let held = try mac.store.load(slot, name: r3.host.session.stored.name)!.vault.toBytes()
        let repaired = await eventually { await r3.host.session.contents.decoy?.vault == held }
        let synced = await settled(r3)
        check(repaired && synced,
              "a stale decoy record is recorded again with the decoy slot's vault")
        let fixed = await r3.guest.session.contents.decoy
        check(fixed?.vault == held && fixed?.ids == good.ids && fixed?.retired == good.retired,
              "the repair syncs, with the chosen entries and setting kept")

        // The same with no usable decoy vault in the slots either: a new one.
        let name = r3.host.session.stored.name
        for d in [mac, phone] {
            let file = d.store.dir.appendingPathComponent("slots", isDirectory: true).appendingPathComponent(slot.tag())
            try Data((0..<600).map { _ in UInt8.random(in: 0...255) }).write(to: file)
        }
        stale.updatedAt = max(VaultOps.now(), (await r3.host.session.contents.decoy?.updatedAt ?? 0) + 1)
        try await r3.host.save(try decoyEntry(state: stale))
        let remade = await eventually {
            guard let v = await r3.host.session.contents.decoy?.vault, v != stale.vault, v != held else { return false }
            return (try? mac.store.load(slot, name: name)?.vault.toBytes()) == v
        }
        let synced2 = await settled(r3)
        let hostNow = await r3.host.session.contents.decoy
        let guestNow = await r3.guest.session.contents.decoy
        check(remade && synced2 && guestNow?.vault == hostNow?.vault && guestNow?.ids == good.ids
              && guestNow?.retired == good.retired,
              "with no usable decoy slot, a new decoy vault is recorded and saved, the choices kept")
        r3.lock()
        let d3 = try await unlock(host: mac, guest: phone, vault: "a third name")
        check(await settled(d3), "the new decoy vault opens")
        d3.lock()
    }
}
