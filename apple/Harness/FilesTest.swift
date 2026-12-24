// Files (docs/APP-PROTOCOL.md "Files"): blobs sealed, synced in pieces over
// the link, edited, deleted, missing; then a hand-played link that sends
// blobs the guest must drop, and Delete vault taking the vault's blobs.
import Foundation

enum FilesTest {
    static func randomBytes(_ n: Int) -> Data {
        var g = SystemRandomNumberGenerator()
        return Data((0..<n).map { _ in UInt8.random(in: 0...255, using: &g) })
    }
    static func fileEntry(_ dev: UnlockedDevice, _ label: String) async -> Entry? {
        await dev.session.contents.entries.first { $0.file?.label == label }
    }

    static func run() async throws {
        print("-- files")
        let f = try await unlock(host: mac, guest: phone, hostTiming: Link.Timing(pieceGap: 1.2))
        check(await settled(f), "Mac and phone link")
        check(mac.store.blobs.all.isEmpty && phone.store.blobs.all.isEmpty, "no blobs before the first file")

        // A file added on the Mac arrives on the phone.
        let passport = Data("%PDF-1.7 passport scan".utf8)
        let added = try await f.host.addFile(passport, name: "passport.pdf", mime: "application/pdf", label: "", notes: "renew 2031")
        let ref = added.file!
        check(added.host.isEmpty && added.username.isEmpty && added.password.isEmpty && !added.quick && ref.label == "passport"
              && ref.name == "passport.pdf" && ref.size == UInt64(passport.count),
              "a file entry has no site, is not quick, and its label starts as the file name without extension")
        check(mac.store.blobs.all == [ref.blob] && mac.store.blobs.read(ref.blob)!.range(of: Data("passport".utf8)) == nil,
              "the Mac stores it as one encrypted blob named by its id")
        check(await settled(f), "the file's entry syncs like a login")
        check(await eventually { phone.store.blobs.has(ref.blob) && f.guestState.value?.missingBlobs.isEmpty == true },
              "the phone asks for the blob and stores it")
        let onPhone = await fileEntry(f.guest, "passport")
        check(onPhone?.file == ref && onPhone?.notes == "renew 2031", "the phone has the same file entry")
        check(try await f.guest.fileData(onPhone!) == passport, "the phone opens it to the same bytes")
        check(phone.store.blobs.read(ref.blob) == mac.store.blobs.read(ref.blob), "both hold the same blob")
        check(f.hostState.value?.linkedTo != nil && f.guestState.value?.linkedTo != nil, "the link is still up")

        // A blob of several pieces, with logins edited and added while it is
        // on its way (the Mac pauses between pieces so the transfer lasts).
        let big = randomBytes(700_000)
        let bigAdded = try await f.host.addFile(big, name: "scan.tiff", mime: "image/tiff", label: "Big scan", notes: "")
        check(await eventually { f.guest.currentLink?.receivingBlob == bigAdded.file!.blob },
              "the phone starts receiving a 700 kB blob (3 pieces)")
        let toEdit = await f.host.session.contents.entries.first { $0.file == nil && !$0.host.isEmpty }!
        try await f.host.save(EntryList.edited(toEdit, site: toEdit.host, username: toEdit.username, password: "edited-mid-transfer",
                                               notes: toEdit.notes, quick: toEdit.quick))
        try await f.host.save(EntryList.new(site: "during.example", username: "d", password: "during-pw"))
        try await f.guest.save(EntryList.new(site: "meanwhile.example", username: "m", password: "meanwhile-pw"))
        check(await settled(f), "logins edited and saved on both sides during the transfer sync")
        check(f.guest.currentLink?.receivingBlob == bigAdded.file!.blob, "while the blob is still on its way")
        let hostHasMeanwhile = await f.host.session.contents.entries.contains { $0.host == "meanwhile.example" }
        let guestHasDuring = await f.guest.session.contents.entries.contains { $0.host == "during.example" }
        let guestEdited = await f.guest.session.contents.entries.first { $0.id == toEdit.id }?.password == "edited-mid-transfer"
        check(hostHasMeanwhile && guestHasDuring && guestEdited, "each side has the other's changes")
        check(await eventually { phone.store.blobs.has(bigAdded.file!.blob) && f.guestState.value?.missingBlobs.isEmpty == true },
              "the 700 kB blob arrives and the phone's state no longer lists it as missing")
        check(try await f.guest.fileData(bigAdded) == big, "and opens intact on the phone")

        // Edit: label and notes only; the blob stays.
        let renamed = VaultFiles.edited(onPhone!, label: " Passport 2031 ", notes: "new note")
        try await f.guest.save(renamed)
        check(await settled(f), "a renamed file syncs")
        let macRenamed = await fileEntry(f.host, "Passport 2031")
        check(macRenamed?.id == added.id && macRenamed?.notes == "new note" && macRenamed?.file?.blob == ref.blob
              && macRenamed?.file?.name == "passport.pdf" && mac.store.blobs.has(ref.blob),
              "an edit changes label and notes and keeps the blob")

        // Delete on the phone: the blob leaves both devices.
        try await f.guest.delete(macRenamed!)
        check(await settled(f), "a deleted file syncs")
        check(await eventually { !mac.store.blobs.has(ref.blob) && !phone.store.blobs.has(ref.blob) },
              "delete removes the blob on both devices")
        check(mac.store.blobs.all == [bigAdded.file!.blob], "the other file's blob stays")
        check(VaultOps.deletionMarker(added).file == ref, "a file's delete marker keeps the file reference")

        // The link drops; the Mac, still unlocked, adds a file on its own.
        f.guest.currentLink?.channel.conn.close()
        check(await eventually { f.hostState.value?.linkedTo == nil }, "the link drops")
        let tax = Data("tax return 2026".utf8)
        let taxAdded = try await f.host.addFile(tax, name: "tax", mime: "", label: "Tax", notes: "")
        check(taxAdded.file?.name == "tax" && EntryList.fileSummary(taxAdded.file!) == "FILE · \(EntryList.fileSize(UInt64(tax.count)))",
              "a file with no extension is of kind FILE")
        f.lock()
        check(mac.store.blobs.has(taxAdded.file!.blob) && !phone.store.blobs.has(taxAdded.file!.blob),
              "a file added while not linked is not on the phone")

        // The phone learns of it at the next link, and gets the blob.
        let g = try await unlock(host: mac, guest: phone)
        check(await settled(g), "Mac and phone link again")
        check(await eventually { phone.store.blobs.has(taxAdded.file!.blob) }, "a file added while not linked arrives at the next link")
        g.lock()

        // A device whose peer does not hold the blob shows it as missing.
        phone.store.blobs.delete(taxAdded.file!.blob) // as if it had never reached the phone
        let h = try await unlock(host: phone, guest: android)
        check(await settled(h), "the two phones link")
        let androidTax = await fileEntry(h.guest, "Tax")
        check(androidTax != nil, "the second phone has the file's entry")
        check(await eventually { android.store.blobs.has(bigAdded.file!.blob) }, "it gets the blob the first phone holds")
        try await Task.sleep(nanoseconds: 500_000_000)
        check(h.guestState.value?.missingBlobs == [taxAdded.file!.blob] && h.hostState.value?.missingBlobs == [taxAdded.file!.blob],
              "the blob neither phone holds is missing on both (\"Not on this device yet\")")
        let missing = await thrown { _ = try await h.guest.fileData(androidTax!) }
        check(missing as? FileError == .notHere && missing.map(FailureText.describe) == "Not on this device yet",
              "a missing file does not open")
        check(h.hostState.value?.linkedTo != nil && h.guestState.value?.linkedTo != nil, "blob_none leaves the link up")
        h.lock()
        let i = try await unlock(host: mac, guest: android)
        check(await settled(i), "the second phone links with the Mac")
        check(await eventually { android.store.blobs.has(taxAdded.file!.blob) && i.guestState.value?.missingBlobs.isEmpty == true },
              "linked to a device that has it, the missing blob arrives and the state says so")
        check(try await i.guest.fileData(androidTax!) == tax, "and opens")
        i.lock()

        check((try? VaultFiles.seal(Data(count: Int(maxFileSize()) + 1), name: "x", mime: "", label: "", notes: "", into: mac.store.blobs)) == nil
              && FailureText.describe(FileError.tooLarge) == "Too large. 16 MB at most" && mac.store.blobs.all.count == 2,
              "a file over 16 MB is refused and nothing is stored")
        check(!mac.store.blobs.has("../slots") && (try? mac.store.blobs.write("../x", Data([1]))) == nil,
              "the blob store refuses anything that is not a blob id")
    }

    static func dropped() async throws {
        print("-- blobs that must be dropped")
        // The Mac gets three more files while only the phone is linked; then
        // the test plays the Mac's side of a link to the second phone by hand.
        let pre = try await unlock(host: mac, guest: phone)
        _ = await settled(pre)
        var refs: [FileRef] = []
        var plain: [Data] = []
        for n in 0..<3 {
            let d = randomBytes(600_000 + n)
            plain.append(d)
            refs.append(try await pre.host.addFile(d, name: "f\(n).bin", mime: "", label: "drop \(n)", notes: "").file!)
        }
        _ = await settled(pre)
        pre.lock()

        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        let shown = OneShot<String>()
        let hostStored = try mac.load("main")!
        let hostTask = Task { try await UnlockHost.run(server: server, identity: mac.identity, stored: hostStored, name: mac.name,
                                                       showQR: { shown.resolve($0) }) }
        let scanned = try splitQr(text: try await shown.wait())
        let guestStored = try android.load("main")!
        let guestTask = Task { try await UnlockGuest.run(qr: scanned.qr, identity: android.identity, stored: guestStored,
                                                         name: android.name, locator: FixedHosts(hosts: [(mac.name, ep(p))]),
                                                         approve: { _ in true }) }
        let (ho, go) = try await withTimeout(30) { try await (hostTask.value, guestTask.value) }
        let gs = Box<UnlockedDevice.State>()
        let guest = try await UnlockedDevice.start(stored: guestStored, unlocked: go.unlocked, store: android.store, outcome: go,
                                                   quick: nil, grant: nil, onState: { gs.value = $0 })
        // By hand: answer the guest's summary, and collect what it asks for.
        let ch = ho.channel
        var wanted: [String] = []
        while wanted.count < 3 {
            let m = try await withTimeout(10) { try await ch.next { _ in true } }
            switch m.t {
            case "summary": try ch.send(["t": "delta", "delta": Wire.b64(try hostStored.log.deltaFor(theirSummary: try m.bytes("summary")))])
            // Sync opens with a sketch (docs/APP-PROTOCOL.md "Sketches"): answered in parts, as a link does.
            case "sketch":
                for d in try hostStored.log.deltaPartsForSketch(sketch: try m.bytes("sketch"), maxBytes: UInt64(Wire.deltaPart)) {
                    try ch.send(["t": "delta", "delta": Wire.b64(d)])
                }
            case "blob_want": wanted += (m["ids"] as? [String]) ?? []
            default: break
            }
        }
        check(Set(wanted) == Set(refs.map(\.blob)), "the guest asks for exactly the three blobs it is missing")
        func pieces(_ blob: Data) -> [Data] {
            stride(from: 0, to: blob.count, by: VaultFiles.pieceSize).map { blob.subdata(in: $0..<min($0 + VaultFiles.pieceSize, blob.count)) }
        }
        func send(_ id: String, _ parts: [Data], seqs: [Int]? = nil) throws {
            for (k, part) in parts.enumerated() {
                try ch.send(["t": "blob", "id": id, "seq": seqs?[k] ?? k, "last": k == parts.count - 1, "data": Wire.b64(part)])
            }
        }
        let blobs = refs.map { mac.store.blobs.read($0.blob)! }
        check(pieces(blobs[0]).count == 3, "each test blob is three pieces")
        // 1. A blob nobody asked for (well formed, and its id is its hash).
        let stray = try sealFile(plaintext: Data("stray".utf8))
        try send(stray.blobId, [stray.blob])
        // 2. The right id with the wrong bytes.
        var wrong = blobs[0]
        wrong[wrong.count / 2] ^= 1
        try send(refs[0].blob, pieces(wrong))
        // ... and the real bytes afterwards: too late, that id was answered.
        try send(refs[0].blob, pieces(blobs[0]))
        // 3. A gap in seq, then the pieces that would have completed it.
        let p1 = pieces(blobs[1])
        try send(refs[1].blob, [p1[0], p1[2]], seqs: [0, 2])
        try send(refs[1].blob, [p1[1], p1[2]], seqs: [1, 2])
        // 4. A good blob, with other messages between its pieces.
        let p2 = pieces(blobs[2])
        try ch.send(["t": "blob", "id": refs[2].blob, "seq": 0, "last": false, "data": Wire.b64(p2[0])])
        try ch.send(["t": "ping"])
        try ch.send(["t": "blob", "id": refs[2].blob, "seq": 1, "last": false, "data": Wire.b64(p2[1])])
        try ch.send(["t": "some_future_message", "x": 1])
        try ch.send(["t": "blob", "id": refs[2].blob, "seq": 2, "last": true, "data": Wire.b64(p2[2])])
        // 5. Nonsense.
        try ch.send(["t": "blob", "id": 7, "seq": "x"])
        try ch.send(["t": "blob_none", "id": "../../x"])
        try ch.send(["t": "blob_want", "ids": ["../../etc/passwd", String(repeating: "0", count: 64)]])
        check(await eventually { android.store.blobs.has(refs[2].blob) }, "a good blob is kept, with other messages between its pieces")
        var none = 0
        while none < 2 {
            let m = try await withTimeout(10) { try await ch.next { $0.t == "blob_none" } }
            if m.t == "blob_none" { none += 1 }
        }
        check(none == 2, "a bad id and an unknown id are both answered with blob_none")
        check(!android.store.blobs.has(stray.blobId), "a blob that was not asked for is dropped")
        check(!android.store.blobs.has(refs[0].blob), "a blob that does not match its id is dropped, and so is a late retry")
        check(!android.store.blobs.has(refs[1].blob), "a blob with a gap in seq is dropped, with the rest of its pieces")
        check(gs.value?.missingBlobs == [refs[0].blob, refs[1].blob] && gs.value?.linkedTo != nil && guest.currentLink?.isOpen == true,
              "the link stays up through all of it, and the two dropped blobs are still missing")
        let gf = await fileEntry(guest, "drop 2")
        check(try await guest.fileData(gf!) == plain[2], "the kept blob opens to the file")

        // The other way: the guest sends a blob of many pieces and goes on
        // answering meanwhile.
        let large = randomBytes(6_000_000)
        let largeRef = try await guest.addFile(large, name: "large.bin", mime: "", label: "Large", notes: "").file!
        let largeBlob = android.store.blobs.read(largeRef.blob)!
        // The save's follow-up work (the vault's records, slow to seal) done
        // first: the check is about the transfer.
        try await Task.sleep(nanoseconds: 2_000_000_000)
        try ch.send(["t": "blob_want", "ids": [largeRef.blob]])
        try ch.send(["t": "changed"])
        var got = Data(), seqs: [Int] = [], summaryAt: Int?, pieceCount = 0, lastSeen = false, onlyThat = true, small = true
        while !lastSeen {
            // (What it holds, said again: a sketch, or a summary to a device from before.)
            let m = try await withTimeout(30) { try await ch.next { $0.t == "blob" || $0.t == "summary" || $0.t == "sketch" } }
            if m.t != "blob" { summaryAt = summaryAt ?? pieceCount; continue }
            if m["id"] as? String != largeRef.blob { onlyThat = false }
            seqs.append(try m.int("seq"))
            let part = try m.bytes("data")
            if part.count > VaultFiles.pieceSize { small = false }
            got.append(part)
            pieceCount += 1
            lastSeen = m["last"] as? Bool == true
        }
        let expectedPieces = (largeBlob.count + VaultFiles.pieceSize - 1) / VaultFiles.pieceSize
        check(onlyThat && small && seqs == Array(0..<expectedPieces) && got == largeBlob && fileBlobId(blob: got) == largeRef.blob,
              "a \(expectedPieces)-piece blob goes out in seq order, in pieces of at most 262144 bytes, last on the last")
        if summaryAt == nil { summaryAt = (try? await withTimeout(5) { try await ch.next { $0.t == "summary" || $0.t == "sketch" } }).map { _ in pieceCount } }
        check((summaryAt ?? pieceCount) < pieceCount, "the sender answers `changed` between pieces (at piece \(summaryAt ?? -1) of \(pieceCount))")
        guest.lock()
        ch.close()
        server.stop()

        // The dropped blobs are asked for again on the next link.
        let again = try await unlock(host: mac, guest: android)
        check(await eventually { again.guestState.value?.missingBlobs.isEmpty == true && android.store.blobs.has(refs[0].blob)
                                 && android.store.blobs.has(refs[1].blob) },
              "on the next link the dropped blobs are asked for again and arrive")
        let againContents = await again.guest.session.contents
        again.lock()

        // Delete vault: its files go with it; another vault's blob stays.
        let foreign = try sealFile(plaintext: Data("another vault's file".utf8))
        try android.store.blobs.write(foreign.blobId, foreign.blob)
        check(againContents.blobs.count == 6 && android.store.blobs.all.count == 7, "the second phone holds six files of this vault")
        // Later parts (LockedInboxTest, AutoSyncTest) still use this phone's vault: put it back after.
        let fm = FileManager.default
        let kept = fm.temporaryDirectory.appendingPathComponent("vulti-harness-kept-\(UUID().uuidString)")
        try fm.copyItem(at: android.dir, to: kept)
        android.store.delete(try android.load("main")!, blobs: againContents.blobs)
        check(try android.store.blobs.all == [foreign.blobId] && android.load("main") == nil,
              "Delete vault removes the vault's blobs and no others")
        try fm.removeItem(at: android.dir)
        try fm.moveItem(at: kept, to: android.dir)
        check(try android.load("main") != nil, "(the harness puts the phone's vault back for the parts after)")
    }
}
