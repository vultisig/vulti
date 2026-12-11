// Drops (docs/APP-PROTOCOL.md "Drops"): a file dropped on the Mac is taken
// on the phone, last chunk first, and then deleted on the Mac; nothing of
// it is in the vault; a drop another device took goes from a device that
// was only waiting for it.
import Foundation

enum DropsTest {
    static func blobFile(_ d: Device, _ id: String, _ ext: String = "") -> URL {
        d.store.blobs.dir.appendingPathComponent(ext.isEmpty ? id : id + "." + ext)
    }

    static func exists(_ url: URL) -> Bool { FileManager.default.fileExists(atPath: url.path) }

    /// Links `a` and `b` until each knows the other's quick key.
    static func meet(_ a: Device, _ b: Device) async throws -> Pair {
        let p = try await unlock(host: a, guest: b)
        check(await settled(p), "\(a.name) and \(b.name) link")
        let ak = try a.key.publicKey(), bk = try b.key.publicKey()
        check(await eventually { a.store.main.peerKeys().contains(bk) && b.store.main.peerKeys().contains(ak) },
              "each learns the other's quick key from its `drops`")
        return p
    }

    /// How fast a drop moves over a link (loopback): printed, not checked.
    static func bench() async throws {
        let f = try await meet(mac, phone)
        guard let macHub = f.host.dropHub, let phoneHub = f.guest.dropHub else { return }
        let mb = 64
        let big = FilesTest.randomBytes(mb * 1024 * 1024)
        for way in ["mac to phone", "phone to mac"] {
            let (from, to) = way == "mac to phone" ? (macHub, phoneHub) : (phoneHub, macHub)
            let own = try (way == "mac to phone" ? mac : phone).key.publicKey()
            let t0 = Date()
            let d = try from.drop(data: big, name: "big.bin", mime: "", from: "bench", ownKey: own)
            let t1 = Date()
            _ = await eventually(30) { to.store.get(d.id) != nil }
            let t2 = Date()
            to.take(d.id)
            let ok = await eventually(300) { to.store.get(d.id)?.have == true }
            let t3 = Date()
            print(String(format: "bench %@: seal %.0f MB/s, told after %.0f ms, transfer %.1f MB/s (%@)", way,
                         Double(mb) / t1.timeIntervalSince(t0), t2.timeIntervalSince(t1) * 1000,
                         Double(mb) / t3.timeIntervalSince(t2), ok ? "ok" : "FAILED"))
            to.store.remove(d.id)
        }
        f.lock()
    }

    static func run() async throws {
        print("-- drops")
        let chunk = Int(fileChunkSize())
        let phoneKey = try phone.key.publicKey(), androidKey = try android.key.publicKey()
        let f = try await meet(mac, phone)
        guard let macHub = f.host.dropHub, let phoneHub = f.guest.dropHub else {
            check(false, "the main vault's devices have a drop hub")
            return
        }
        check(macHub.store.all().isEmpty && phoneHub.store.all().isEmpty, "no drops before the first")
        let entriesBefore = await f.host.session.contents.entries.count
        let summaryBefore = try await f.host.session.summary()

        // A file of three chunks, dropped on the Mac.
        let film = FilesTest.randomBytes(2 * chunk + 70_000)
        let url = tmp.appendingPathComponent("film.mov")
        try film.write(to: url)
        let d = try f.host.drop(file: url, name: "film.mov", mime: "video/quicktime")
        check(d.mine && d.have && d.size == UInt64(film.count) && Array(d.tickets.keys) == [SharedContainer.keyId(phoneKey)],
              "the Mac keeps the drop whole, with a ticket for the phone alone")
        let sealed = try Data(contentsOf: blobFile(mac, d.id))
        let listed = try Data(contentsOf: blobFile(mac, d.id, "list"))
        check(sealed.count == film.count + 3 * 16 && sealed.range(of: film.prefix(32)) == nil && listed.count == 3 * 32,
              "its chunks are sealed one after another, the chunk list beside them")
        check(await eventually { phoneHub.store.get(d.id) != nil }, "the phone hears of the drop")
        let waiting = phoneHub.store.get(d.id)
        check(waiting?.have == false && waiting?.mine == false && waiting?.tickets.count == 1 && waiting?.size == d.size,
              "and keeps its ticket and the size, nothing else")
        try? await Task.sleep(nanoseconds: 500_000_000)
        check(!exists(blobFile(phone, d.id)) && !exists(blobFile(phone, d.id, "part")) && !exists(blobFile(phone, d.id, "list")),
              "no chunk comes before the drop is taken")
        check(macHub.store.get(d.id) != nil, "and the Mac still holds it")

        // Taking: one key operation opens the ticket; the last chunk is read first (a seek).
        let before = phone.key.uses
        let ticket = try phoneHub.store.ticket(d.id, key: phone.key.provider(AuthGrant(context: nil)), ownKey: phoneKey)
        check(phone.key.uses == before + 1, "opening the ticket is one key operation")
        check(ticket.file.name == "film.mov" && ticket.file.mime == "video/quicktime" && ticket.file.size == d.size
              && ticket.file.blob == d.id && !ticket.from.isEmpty, "the ticket names the file and the device it came from")
        check(await thrown { _ = try phoneHub.store.ticket(d.id, key: mac.key.provider(AuthGrant(context: nil)),
                                                            ownKey: try mac.key.publicKey()) } != nil,
              "the Mac itself has no ticket: it cannot read what it dropped")
        let last = try await phoneHub.read(ticket, index: 2)
        check(last == film.suffix(70_000), "the last chunk is read first, before the others are here")
        check(await eventually { phoneHub.store.get(d.id)?.have == true }, "the other chunks follow")
        var all = Data()
        for i in 0..<3 { all.append(try await phoneHub.read(ticket, index: UInt64(i))) }
        check(all == film, "the phone reads the whole file")
        check(try Data(contentsOf: blobFile(phone, d.id)) == sealed && !exists(blobFile(phone, d.id, "part"))
              && !exists(blobFile(phone, d.id, "held")), "and holds the same sealed chunks as one blob")

        // Done: the Mac deletes it; the phone alone keeps it.
        check(await eventually { macHub.store.get(d.id) == nil && !exists(blobFile(mac, d.id)) && !exists(blobFile(mac, d.id, "list")) },
              "the Mac deletes the drop once the phone has all of it")
        check(macHub.store.gone().contains(d.id) && phoneHub.store.gone().contains(d.id), "both list it as gone")
        check(phoneHub.store.get(d.id)?.have == true, "the phone keeps the file it took")
        let entriesAfter = await f.host.session.contents.entries.count
        check(entriesAfter == entriesBefore, "nothing of the drop is an entry of the vault")
        let summaryAfter = try await f.host.session.summary()
        check(summaryAfter == summaryBefore, "nor a record of its log")

        // A vault file still syncs on the same link, and a blob's `blob_none` is still the link's.
        let added = try await f.host.addFile(Data("after a drop".utf8), name: "after.txt", mime: "text/plain", label: "", notes: "")
        check(await eventually { phone.store.blobs.has(added.file!.blob) }, "a vault file still syncs on the same link")
        f.lock()

        // A second drop, for two devices: the one that only waited loses it when the other takes it.
        try await meet(mac, android).lock()
        let h = try await meet(mac, phone)
        let note = Data("https://example.com/a-link".utf8)
        let d2 = try h.host.dropHub!.drop(data: note, name: "link.url", mime: "text/uri-list", from: "mac", ownKey: try mac.key.publicKey())
        check(Set(d2.tickets.keys) == [SharedContainer.keyId(phoneKey), SharedContainer.keyId(androidKey)],
              "a drop has a ticket for every device whose key the Mac knows")
        check(await eventually { phoneHub.store.get(d2.id) != nil }, "the phone hears of the second drop and leaves it waiting")
        h.lock()

        let k = try await meet(mac, android)
        let androidHub = k.guest.dropHub!
        check(await eventually { androidHub.store.get(d2.id) != nil }, "the second phone hears of it later")
        check(androidHub.store.get(d.id) == nil, "and never of the first, which is gone")
        let t2 = try androidHub.store.ticket(d2.id, key: android.key.provider(AuthGrant(context: nil)), ownKey: androidKey)
        check(try await androidHub.read(t2, index: 0) == note && t2.file.mime == "text/uri-list", "it takes the link, one chunk")
        check(await eventually { macHub.store.get(d2.id) == nil && macHub.store.gone().contains(d2.id) }, "and the Mac deletes it")
        k.lock()

        let m = try await meet(mac, phone)
        check(await eventually { phoneHub.store.get(d2.id) == nil && phoneHub.store.gone().contains(d2.id) },
              "the phone, which only waited, drops its ticket when it hears the drop is gone")
        check(phoneHub.store.get(d.id)?.have == true, "and still keeps the one it took")

        // A drop nobody takes goes after seven days.
        let d3 = try macHub.drop(data: Data("old".utf8), name: "old.txt", mime: "text/plain", from: "mac", ownKey: try mac.key.publicKey())
        check(!macHub.store.expire(now: d3.at + DropStore.untakenKept - 1) && macHub.store.get(d3.id) != nil, "a drop waits seven days")
        check(macHub.store.expire(now: d3.at + DropStore.untakenKept) && macHub.store.get(d3.id) == nil
              && !exists(blobFile(mac, d3.id)) && macHub.store.gone().contains(d3.id), "then its device deletes it")
        m.lock()
    }

    /// With no vault unlocked: the phone drops while locked and the Android
    /// device takes it while locked; then the unlocked Mac takes one from
    /// the locked phone.
    static func locked() async throws {
        print("-- drops while locked")
        let phoneKey = try phone.key.publicKey(), androidKey = try android.key.publicKey(), macKey = try mac.key.publicKey()
        let phoneHub = DropHub.of(phone.store), androidHub = DropHub.of(android.store), macHub = DropHub.of(mac.store)

        // Two locked devices that have never met: their first session tells each the other's key.
        let (ah, aAt) = try await LockedInboxTest.lockedHost(android)
        let (pg, _) = LockedInboxTest.lockedGuest(phone)
        await pg.connect(aAt)
        check(await eventually { phone.store.main.peerKeys().contains(androidKey) && android.store.main.peerKeys().contains(phoneKey) },
              "two locked devices learn each other's quick key")
        let uses = (phone.key.uses, android.key.uses)
        let clip = FilesTest.randomBytes(Int(fileChunkSize()) + 9_000)
        let d = try phoneHub.drop(data: clip, name: "clip.mp4", mime: "video/mp4", from: phone.name, ownKey: phoneKey)
        check(phone.key.uses == uses.0 && Set(d.tickets.keys) == [SharedContainer.keyId(androidKey), SharedContainer.keyId(macKey)],
              "a locked device drops with no key operation, a ticket for each other device")
        check(await eventually { androidHub.store.get(d.id)?.have == false }, "the other locked device hears of the drop")
        let ticket = try androidHub.store.ticket(d.id, key: android.key.provider(AuthGrant(context: nil)), ownKey: androidKey)
        check(android.key.uses == uses.1 + 1 && ticket.file.name == "clip.mp4" && ticket.from == phone.name,
              "it opens its ticket with one key operation, locked")
        var all = Data()
        for i in 0..<2 { all.append(try await androidHub.read(ticket, index: UInt64(i))) }
        check(all == clip, "and reads the file from the locked phone")
        check(await eventually { phoneHub.store.get(d.id) == nil && !exists(blobFile(phone, d.id)) && phoneHub.store.gone().contains(d.id) },
              "the phone deletes the drop once the other has it")
        check(androidHub.store.get(d.id)?.have == true, "which keeps it")
        pg.closeAll(); ah.stop()

        // The Mac unlocked, hosting; the locked phone drops to it.
        let f = try await unlock(host: mac, guest: android)
        _ = await settled(f)
        let (h, hAt) = try await AutoSyncTest.host(f.host, mac)
        let (pg2, _) = LockedInboxTest.lockedGuest(phone)
        await pg2.connect(hAt)
        let d2 = try phoneHub.drop(data: Data("to the Mac".utf8), name: "note.txt", mime: "text/plain", from: phone.name, ownKey: phoneKey)
        check(await eventually { macHub.store.get(d2.id) != nil }, "an unlocked host hears of a locked device's drop")
        check(macHub.store.gone().contains(d.id) && macHub.store.get(d.id) == nil, "and that the first one is gone")
        let t2 = try macHub.store.ticket(d2.id, key: mac.key.provider(AuthGrant(context: nil)), ownKey: macKey)
        check(try await macHub.read(t2, index: 0) == Data("to the Mac".utf8), "the Mac takes it from the locked phone")
        check(await eventually { phoneHub.store.get(d2.id) == nil && phoneHub.store.gone().contains(d2.id) }, "and the phone deletes it")
        check(await eventually { androidHub.store.gone().contains(d2.id) && androidHub.store.get(d2.id) == nil },
              "the linked device hears it is gone and keeps no ticket for it")
        pg2.closeAll(); h.stop(); f.lock()
    }
}
