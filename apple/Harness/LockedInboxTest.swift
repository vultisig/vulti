// Two locked devices carry each other's saves (docs/APP-PROTOCOL.md "Two
// locked devices"): the phone and the Android device, both locked, swap a
// login save and a file save (blob and all) over a loopback session; the
// done list then deletes what another device already took into the vault,
// and an unlocked host asks a locked guest for the blob of a file save.
import Foundation
import Network

enum LockedInboxTest {
    static let poll: TimeInterval = 0.3

    static func lockedHost(_ d: Device) async throws -> (LockedSyncHost, NWEndpoint) {
        let h = try LockedSyncHost(identity: d.identity, main: d.store.main, blobs: d.store.blobs, noteKey: try d.key.publicKey(),
                                   name: d.name, advertise: false, loopbackOnly: true, pollInterval: poll, tailcat: nil)
        return (h, ep(try await h.start()))
    }

    static func lockedGuest(_ d: Device) -> (AutoSyncGuest, AutoSyncTest.Events) {
        let events = AutoSyncTest.Events()
        let key = try! d.key.publicKey()
        let g = AutoSyncGuest(context: {
            AutoSyncContext(identity: d.identity, name: d.name, main: d.store.main, ownKey: key, unlocked: nil,
                            blobs: d.store.blobs, lockedSession: { _ in false }, pollInterval: poll)
        }, events: { events.add($0) })
        return (g, events)
    }

    static func hashes(_ d: Device) -> Set<String> { Set(d.store.main.inboxEntries().map(\.hash)) }
    static func carried(_ d: Device) -> [InboxEntry] { d.store.main.inboxEntries().filter(\.meta.carried) }
    static func own(_ d: Device) -> [InboxEntry] { d.store.main.inboxEntries().filter { !$0.meta.carried } }

    static func addFile(_ d: Device, _ bytes: Data, _ name: String) async throws -> String {
        let before = Set(d.store.blobs.all)
        try await d.quick.fileDropCheck(count: 1, first: name)
        try await d.quick.lockedAddFile(bytes, name: name, mime: "application/octet-stream", main: d.store.main, blobs: d.store.blobs)
        return Set(d.store.blobs.all).subtracting(before).first ?? ""
    }

    static func run() async throws {
        print("-- two locked devices carry each other's saves")
        try mac.reload(); try phone.reload(); try android.reload()
        for d in [mac, phone, android] { try d.store.setVault(d.stored) }
        // Start from empty inboxes and done lists.
        for d in [phone, android] {
            d.store.main.removeItems(d.store.main.inboxEntries(limit: Int.max).map(\.url))
            try? FileManager.default.removeItem(at: d.store.main.doneURL)
            try? FileManager.default.removeItem(at: d.store.main.peersURL)
        }

        // 1. A login saved on the phone, a file saved on the Android device.
        try await phone.quick.lockedAdd(EntryList.new(site: "carry-one.example", username: "cara", password: "carry-pw"),
                                        main: phone.store.main)
        let f1 = Data((0..<300_000).map { UInt8($0 % 241) }) // two pieces
        let b1 = try await addFile(android, f1, "carried.bin")
        let l1 = own(phone).first!, file1 = own(android).first!
        check(file1.meta.blob == b1 && !file1.meta.carried && l1.meta.blob.isEmpty,
              "a file saved while locked keeps its blob id beside the item, a login none")
        check(l1.hash.count == 32 && l1.hash == SharedContainer.itemHash(l1.item), "an item's hash is 32 lowercase hex")

        // 2. The Android device hosts while locked; the phone connects.
        let (ah, aAt) = try await lockedHost(android)
        let (pg, pe) = lockedGuest(phone)
        await pg.connect(aAt)
        check(await eventually { hashes(android).contains(l1.hash) }, "the locked host keeps a copy of the phone's save")
        check(await eventually { hashes(phone).contains(file1.hash) }, "and the phone keeps a copy of the host's file save")
        check(carried(android).map(\.hash) == [l1.hash] && carried(phone).map(\.hash) == [file1.hash]
              && carried(phone).first?.meta.blob == b1, "each copy is marked carried, the file's with its blob id")
        check(await eventually { phone.store.blobs.has(b1) }, "the phone asks for the file's blob and keeps it")
        check(phone.store.blobs.read(b1) == android.store.blobs.read(b1), "the same blob, every piece")
        check(own(phone).map(\.hash) == [l1.hash] && own(android).map(\.hash) == [file1.hash],
              "neither side's own save is deleted by the session")
        check(ah.servedCount == 1 && ah.hasSession(with: 2), "one session, recorded by the host")
        check(pe.count(.synced) == 0 && pe.count(.inbox) >= 1,
              "two locked devices swapping copies show no \"Synced\": nothing reached a vault (\(pe.count(.synced)) synced, \(pe.count(.inbox)) inbox)")
        let list = try await android.quick.unsynced(main: android.store.main)
        let rows = list.changes.map { "\($0.title)|\($0.what)" }
        check(rows.contains("Saved on Test Phone|Not in the vault yet"),
              "the copy is listed as \"Saved on <the phone's name>\": \(rows)")
        check(android.store.unsyncedCount() == 2 && UnsyncedReminder.plan(android.store.main, now: Date().addingTimeInterval(86400))?.count == 1,
              "the locked home counts the copy, the daily reminder only the device's own save")

        // 3. While open, a new save goes across by itself.
        try await android.quick.lockedAdd(EntryList.new(site: "carry-two.example", username: "tom", password: "two-pw"),
                                          main: android.store.main)
        let l2 = own(android).first { $0.hash != file1.hash }!
        check(await eventually { hashes(phone).contains(l2.hash) }, "a save made during the session reaches the other side")
        check(phone.store.main.inboxEntries().count == 3, "with no copy twice")
        // The two met: each knows the other's quick key, so the new save's
        // note was sealed to the phone too, and shows there as it does here.
        check(try android.store.main.peerKeys() == [phone.quick.key.publicKey()]
              && phone.store.main.peerKeys() == [try android.quick.key.publicKey()], "each side remembers the other's quick key")
        // The copy is written, then its note: wait for the note.
        var phoneRows: [String] = []
        for _ in 0..<50 {
            phoneRows = try await phone.quick.unsynced(main: phone.store.main).changes.map { "\($0.title)|\($0.what)" }
            if phoneRows.contains("carry-two.example|Added") { break }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        check(phoneRows.contains("carry-two.example|Added"),
              "a copy saved after the two met is listed as on the device that saved it: \(phoneRows)")
        check(phone.store.main.peerNotes(of: phone.store.main.inboxEntries().first { $0.hash == l2.hash }!.url).isEmpty == false,
              "and keeps the saving device's notes, to pass on")
        pg.closeAll()
        check(await eventually { !ah.hasSession(with: 2) }, "the session ends with bye")

        // 4. The phone unlocks with the Mac: its own save and both copies join
        // the vault, and their hashes go on its done list.
        let u = try await unlock(host: mac, guest: phone)
        check(await settled(u), "the Mac and the phone unlock")
        check(phone.store.main.inboxEntries().isEmpty
              && Set(phone.store.main.doneList()).isSuperset(of: [l1.hash, file1.hash, l2.hash]),
              "at the unlock the inbox is taken in, and its hashes are done")
        let hosts1 = await AutoSyncTest.hosts(u.guest)
        check(hosts1.contains("carry-one.example") && hosts1.contains("carry-two.example"), "both logins are in the vault")
        let fileEntry = await u.guest.session.contents.entries.first { $0.file?.blob == b1 }
        check(fileEntry.flatMap { try? VaultFiles.open($0, from: phone.store.blobs) } == f1,
              "the carried file opens on the phone, from the blob it carried")
        u.lock()
        try mac.reload(); try phone.reload()

        // 5. Locked again: the done list deletes the Android device's own
        // saves that are in the vault already; a new one is still carried.
        let b3 = try await addFile(android, Data("third file".utf8), "third.txt")
        let file3 = android.store.main.inboxEntries().first { $0.meta.blob == b3 }!
        let (pg2, _) = lockedGuest(phone)
        await pg2.connect(aAt)
        check(await eventually { hashes(android) == [file3.hash] }, "the host deletes the saves the phone lists as done")
        check(Set(android.store.main.doneList()).isSuperset(of: [l1.hash, file1.hash, l2.hash]), "and adds them to its own done list")
        check(await eventually { hashes(phone) == [file3.hash] && phone.store.blobs.has(b3) },
              "the phone keeps only the new save's copy (and its blob), none of the done ones")
        pg2.closeAll()
        _ = await eventually { !ah.hasSession(with: 2) }

        // 6. An unlocked host takes a locked guest's saves and asks it for a
        // blob only the guest holds.
        let f4 = Data((0..<70_000).map { UInt8(($0 * 7) % 253) })
        let b4 = try await addFile(phone, f4, "fourth.bin")
        check(!mac.store.blobs.has(b4) && !android.store.blobs.has(b4), "the fourth file's blob is only on the phone")
        let v = try await unlock(host: mac, guest: android)
        check(await settled(v), "the Mac and the Android device unlock (the Android device takes in the third file)")
        let (h, hAt) = try await AutoSyncTest.host(v.host, mac)
        let (pg3, pe3) = lockedGuest(phone)
        await pg3.connect(hAt)
        check(await eventually { pe3.count(.synced) >= 1 && phone.store.main.inboxEntries().isEmpty },
              "the unlocked host takes the phone's inbox, the copy already in the vault skipped without failing the rest")
        check(await eventually { mac.store.blobs.has(b4) }, "and asks the phone for the blob the reconcile left missing")
        let f4Entry = await v.host.session.contents.entries.first { $0.file?.blob == b4 }
        check(f4Entry.flatMap { try? VaultFiles.open($0, from: mac.store.blobs) } == f4, "the file opens on the Mac")
        check(Set(phone.store.main.doneList()).isSuperset(of: [file3.hash]), "the phone's taken saves go on its done list")

        // An unlocked device reaching a locked host gets sync_none: nothing shown, no link.
        let (ph, pAt) = try await lockedHost(phone)
        let (mg, me) = AutoSyncTest.guest(mac, unlocked: v.host)
        await mg.connect(pAt)
        check(await eventually { me.count(.synced) == 1 } && me.count(.linked) == 0 && ph.servedCount == 0 && !v.host.isLinked(to: 2),
              "a locked host answers an unlocked device with sync_none, which is no error")

        pg3.closeAll(); mg.closeAll()
        h.stop(); ah.stop(); ph.stop()
        v.lock()
        try mac.reload(); try phone.reload(); try android.reload()
        try await review()
        try await once()
    }

    /// One copy of a save, and one session: a guest that was closed keeps no
    /// session from a connect that was still under way; the same save brought
    /// by several sessions at one moment is kept once; and a save an older
    /// build left twice in an inbox joins the vault once.
    static func once() async throws {
        print("-- one session, one copy")
        for d in [mac, phone, android] {
            d.store.main.removeItems(d.store.main.inboxEntries(limit: Int.max).map(\.url))
        }
        // The Android device (id 3) waits its turn before a locked host with a lower id; closed meanwhile.
        let (mh, mAt) = try await lockedHost(mac)
        let key = try android.key.publicKey()
        let g = AutoSyncGuest(yield: 1.5, context: {
            AutoSyncContext(identity: android.identity, name: android.name, main: android.store.main, ownKey: key, unlocked: nil,
                            blobs: android.store.blobs, lockedSession: { _ in false }, pollInterval: poll)
        }, events: { _ in })
        let dialing = Task { await g.connect(mAt) }
        try await Task.sleep(nanoseconds: 500_000_000)
        g.closeAll()
        _ = await dialing.value
        check(g.openSessions == 0 && !mh.hasSession(with: 3),
              "a guest closed while its connect was under way keeps no session when the connect gets there (\(g.openSessions) open)")
        // Closed is not ended: it connects again in its new role.
        let again = Task { await g.connect(mAt) }
        check(await eventually { g.openSessions == 1 && mh.hasSession(with: 3) }, "the same guest connects again afterwards")
        _ = await again.value
        // Ended (the app replaced it): for good.
        g.closeAll()
        check(await eventually { !mh.hasSession(with: 3) }, "closed, its session ends at the host")
        let late = Task { await g.connect(mAt) }
        try await Task.sleep(nanoseconds: 500_000_000)
        g.end()
        _ = await late.value
        let open = g.openSessions
        let never = await g.connect(mAt)
        check(open == 0 && g.openSessions == 0 && never == nil && !mh.hasSession(with: 3),
              "a guest that was ended keeps no session, from a connect under way (\(open) open) or a later one, which is not tried")
        _ = await eventually { !mh.hasSession(with: 3) }
        mh.stop()

        // The same save from several sessions at one moment: read-then-write is one step for a home's inbox.
        let main = phone.store.main
        guard let bytes = main.vaultBytes() else { check(false, "the phone holds its vault"); return }
        var most = 0, keptSum = 0
        let rounds = 60
        for r in 0..<rounds {
            let save = Data((0..<96).map { UInt8(($0 &* 7 &+ r) % 251) }) + withUnsafeBytes(of: UInt64(r)) { Data($0) }
            let kept = Gathered<Int>()
            DispatchQueue.concurrentPerform(iterations: 8) { _ in
                kept.add(main.keepMemberSaves([save], member: "member-one", name: "Member", noteKey: nil))
            }
            let hash = SharedContainer.itemHash(SharedContainer.inboxMark(bytes) + save)
            most = max(most, main.inboxEntries(limit: Int.max).filter { $0.hash == hash }.count)
            keptSum += kept.all.reduce(0, +)
        }
        check(most == 1 && keptSum == rounds,
              "a save that eight sessions bring at the same moment is kept once (most copies of one save: \(most); kept \(keptSum) of \(rounds))")
        main.removeItems(main.inboxEntries(limit: Int.max).map(\.url))

        // Twice in an inbox (as a build before this could leave it): once in the vault.
        try await android.quick.lockedAdd(EntryList.new(site: "twice.example", username: "tess", password: "twice-pw"),
                                          main: android.store.main)
        guard let item = own(android).first else { check(false, "the Android device's locked save"); return }
        for d in [mac, phone] {
            for _ in 0..<2 { _ = d.store.main.tryKeepCopy(item.item, blob: "", from: android.name, noteKey: try d.key.publicKey(), held: []) }
        }
        check(carried(mac).filter { $0.hash == item.hash }.count == 2 && carried(phone).filter { $0.hash == item.hash }.count == 2,
              "the same save is twice in the phone's inbox and twice in the Mac's")
        let phoneRows = (try await phone.quick.unsynced(main: phone.store.main)).changes.count
        let u = try await unlock(host: phone, guest: android)
        check(await settled(u), "the phones unlock together")
        func twice(_ d: UnlockedDevice) async -> (Int, Int) {
            let c = await d.session.contents
            return (c.entries.filter { $0.isLive && $0.host == "twice.example" }.count, c.pending.count)
        }
        let onPhone = await twice(u.host), onAndroid = await twice(u.guest)
        check(onPhone.0 == 1 && onAndroid.0 == 1 && onPhone.1 == 0 && onAndroid.1 == 0 && carried(phone).isEmpty,
              "a save held twice in the inbox joins the vault once on unlock: one login, nothing to review (phone \(onPhone), Android \(onAndroid); the locked phone listed \(phoneRows) unsynced)")
        // And handed over by a locked device that holds it twice.
        let (h, hAt) = try await AutoSyncTest.host(u.host, phone)
        let (mg, me) = lockedGuest(mac)
        await mg.connect(hAt)
        check(await eventually { me.count(.synced) >= 1 && mac.store.main.inboxEntries().isEmpty }, "the locked Mac hands its two copies to the unlocked phone")
        _ = await settled(u)
        let after = await twice(u.host), afterG = await twice(u.guest)
        check(after == (1, 0) && afterG == (1, 0), "and there is still one login, nothing to review (phone \(after), Android \(afterG))")
        mg.closeAll(); h.stop()
        u.lock()
        try mac.reload(); try phone.reload(); try android.reload()
    }

    /// A locked save that needs review, carried by both phones: resolved on
    /// one unlocked phone, it is resolved on the other too, and the locked
    /// Mac that made it lets it go.
    static func review() async throws {
        print("-- a reviewed save is done everywhere")
        for d in [mac, phone, android] {
            d.store.main.removeItems(d.store.main.inboxEntries(limit: Int.max).map(\.url))
        }
        // The Mac, locked, saves a new password for a login the vault has: a review.
        try await mac.quick.lockedAdd(EntryList.new(site: "carry-one.example", username: "cara", password: "reviewed-pw"),
                                      main: mac.store.main)
        let save = own(mac).first!
        let (mh, mAt) = try await lockedHost(mac)
        for d in [phone, android] {
            let (g, _) = lockedGuest(d)
            await g.connect(mAt)
            check(await eventually { hashes(d).contains(save.hash) }, "\(d.name) carries the Mac's save")
            g.closeAll()
            _ = await eventually { !mh.hasSession(with: d === phone ? 2 : 3) }
        }
        mh.stop()

        let u = try await unlock(host: phone, guest: android)
        check(await settled(u), "the phones unlock together")
        let p = await u.host.session.contents.pending
        let q = await u.guest.session.contents.pending
        check(p.count == 1 && q.count == 1, "both list the save for review: \(p.count), \(q.count)")
        guard let one = p.first, let match = one.matches.first else { return }
        try await u.host.resolve(one, .update(entryId: match))
        check(await eventually { await u.guest.session.contents.pending.isEmpty },
              "resolved on one phone, the other's review goes too")
        check(await eventually { await u.guest.session.contents.entries.contains { $0.host == "carry-one.example" && $0.password == "reviewed-pw" } },
              "and it has the new password")

        // The Mac, still locked, meets an unlocked phone: its save is done.
        let (h, hAt) = try await AutoSyncTest.host(u.host, phone)
        let (mg, me) = lockedGuest(mac)
        await mg.connect(hAt)
        check(await eventually { me.count(.synced) >= 1 && mac.store.unsyncedCount() == 0 },
              "the locked Mac's unsynced change goes when it meets an unlocked phone")
        mg.closeAll(); h.stop()
        u.lock()
        try mac.reload(); try phone.reload(); try android.reload()
    }
}
