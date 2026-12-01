// Unsynced changes (docs/APP-UI.md "Locked home", docs/SPEC.md 6.7): the
// count of locked saves that have not joined the vault, the sealed note
// beside each one, the list they open to, and their removal with the items.
import Foundation

enum UnsyncedTest {
    static func files(_ c: SharedContainer, _ ext: String) -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: c.inboxURL, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == ext }
    }

    static func run() async throws {
        print("-- unsynced changes")
        try mac.reload(); try phone.reload()
        let main = phone.store.main
        check(phone.store.unsyncedCount() == 0 && files(main, "note").isEmpty, "nothing unsynced to begin with")

        try await phone.quick.lockedAdd(EntryList.new(site: "https://www.Unsynced-Bank.example/login", username: "ula",
                                                      password: "unsynced-pw-1"), main: main)
        check(phone.store.unsyncedCount() == 1, "a locked save raises the count: \(UnsyncedChange.label(1))")
        var edit = EntryList.new(site: "unsynced-shop.example", username: "ula-new", password: "unsynced-pw-2")
        edit.editOf = "ula-old"
        try await phone.quick.lockedAdd(edit, main: main)
        _ = try await phone.quick.createPasskey(rpId: "unsynced-key.example", userName: "ula-key", userHandle: Data("u".utf8),
                                                excluded: [], main: main)
        check(phone.store.unsyncedCount() == 3 && UnsyncedChange.label(3) == "3 unsynced changes",
              "an edit and a passkey count too: \(UnsyncedChange.label(3))")

        let items = files(main, "bin"), notes = files(main, "note")
        check(items.count == 3 && Set(notes.map { $0.deletingPathExtension().lastPathComponent })
                == Set(items.map { $0.deletingPathExtension().lastPathComponent }),
              "each inbox item has a note of the same name")
        let noteData = try notes.map { try Data(contentsOf: $0) }
        for plain in ["unsynced-bank", "unsynced-shop", "unsynced-key", "ula", "unsynced-pw", "edit", "passkey"] {
            check(!noteData.contains { $0.range(of: Data(plain.utf8)) != nil }, "no note shows \"\(plain)\"")
        }
        check(Set(noteData.map(\.count)).count == 1, "every note is the same length (\(noteData[0].count) bytes)")

        // The tap: one user check, one key operation per note.
        let asked = phone.auth.count, uses = phone.key.uses
        let list = try await phone.quick.unsynced(main: main)
        check(phone.auth.count == asked + 1 && phone.key.uses == uses + 3, "the list asks once and opens each note")
        let rows = list.changes.map { "\($0.site ?? "-") \($0.username) \($0.what)" }
        check(rows == ["unsynced-key.example ula-key Passkey added", "unsynced-shop.example ula-new Edited",
                       "unsynced-bank.example ula Added"] && list.more == 0 && !list.changes.contains(where: \.shared),
              "newest first, each with its site, username and what it was: \(rows)")
        check(list.changes.allSatisfy { abs($0.at.timeIntervalSinceNow) < 60 }, "and when it was saved")
        phone.auth.refuse = true
        do {
            _ = try await phone.quick.unsynced(main: main)
            check(false, "a cancelled user check must not list")
        } catch {
            check(error is AuthCancelled, "a cancelled user check shows nothing")
        }
        phone.auth.refuse = false

        // A save from a version without notes, a note without its item, and another vault's item.
        try main.addProposal(EntryList.new(site: "unsynced-old.example", username: "old", password: "pw"))
        let orphan = main.inboxURL.appendingPathComponent("\(UUID().uuidString).note")
        try noteData[0].write(to: orphan)
        try (Data(repeating: 7, count: 8) + Data(repeating: 1, count: 80))
            .write(to: main.inboxURL.appendingPathComponent("\(UUID().uuidString).bin"))
        check(phone.store.unsyncedCount() == 4, "an item without a note counts; a lone note and another vault's item do not")
        let provider = phone.key.provider(AuthGrant(context: nil)), own = try phone.key.publicKey()
        let withOld = main.unsynced(key: provider, ownKey: own)
        check(withOld.changes.count == 4 && withOld.changes[0].site == nil && withOld.changes[0].what == "Saved change",
              "the item without a note is listed without a site")
        let capped = main.unsynced(key: provider, ownKey: own, limit: 3)
        check(capped.changes.count == 3 && capped.more == 1, "past the cap the rest are only counted")
        let other = SoftwareQuickKey()
        let foreign = main.unsynced(key: other.provider(AuthGrant(context: nil)), ownKey: try other.publicKey())
        check(foreign.changes.count == 4 && foreign.changes.allSatisfy { $0.site == nil }, "another key opens no note")

        // Unlock takes the saves in; their notes go with them.
        let u = try await unlock(host: mac, guest: phone)
        check(await settled(u), "Mac and phone unlock")
        check(phone.store.unsyncedCount() == 0 && files(main, "note").isEmpty && files(main, "bin").count == 1,
              "unlock imports the saves and removes their notes and the lone one: the count is zero")
        let hosts = await u.host.session.contents.entries.map(\.host)
        check(hosts.contains { $0.hasSuffix("unsynced-bank.example") } && hosts.contains("unsynced-old.example"),
              "and the saves are in the vault (\(hosts.filter { $0.contains("unsynced") }))")
        // Leave nothing waiting for the tests after this one.
        for p in await u.guest.session.contents.pending { try await u.guest.resolve(p, .reject) }
        check(await settled(u), "both settle")
        u.lock()
        try mac.reload(); try phone.reload()

        // The main vault changes: the notes of the one before go.
        let moved = Device("Unsynced Moved")
        try moved.store.main.publish(mac.stored.vault)
        try await moved.quick.lockedAdd(EntryList.new(site: "unsynced-moved.example", username: "m", password: "pw"),
                                        main: moved.store.main)
        check(moved.store.unsyncedCount() == 1 && files(moved.store.main, "note").count == 1, "a save for the first vault")
        if let decoy = try phone.find("another-name").vault {
            try moved.store.setMain(decoy.vault)
            check(moved.store.unsyncedCount() == 0 && files(moved.store.main, "note").isEmpty,
                  "another main vault: nothing of the first counts, and its notes are gone")
        } else {
            check(false, "the phone has a decoy vault to stand in for another vault")
        }
        moved.store.main.wipe()
        check(!FileManager.default.fileExists(atPath: moved.store.main.inboxURL.path), "a wipe takes the inbox, notes and all")
    }

    /// Files from another app while locked (docs/APP-UI.md "Files from other
    /// apps"): one user check, each file a locked save with its blob here,
    /// counted and listed as an unsynced change, then a file entry with
    /// that blob after the next unlock.
    static func lockedFiles() async throws {
        print("-- files saved while locked")
        try mac.reload(); try phone.reload()
        let main = phone.store.main, blobs = phone.store.blobs
        let count = phone.store.unsyncedCount(), held = Set(blobs.all)
        let scan = Data("%PDF-1.7 locked-scan-contents".utf8)

        phone.auth.refuse = true
        do {
            try await phone.quick.lockedAddFiles([("locked-scan.pdf", "application/pdf", scan)], main: main, blobs: blobs)
            check(false, "a cancelled user check must not save")
        } catch {
            check(error is AuthCancelled && phone.store.unsyncedCount() == count && Set(blobs.all) == held,
                  "cancelled: nothing is saved, no blob is written")
        }
        phone.auth.refuse = false

        var asked = phone.auth.count
        let one = try await phone.quick.lockedAddFiles([("locked-scan.pdf", "application/pdf", scan)], main: main, blobs: blobs)
        check(one == 1 && phone.auth.count == asked + 1, "one file, one user check")
        check(phone.store.unsyncedCount() == count + 1, "it is an unsynced change: \(UnsyncedChange.label(1))")
        let newBlobs = Set(blobs.all).subtracting(held)
        check(newBlobs.count == 1 && blobs.read(newBlobs.first!)!.range(of: Data("locked-scan".utf8)) == nil,
              "its blob is stored here, encrypted")
        let blobId = newBlobs.first!

        asked = phone.auth.count
        let two = try await phone.quick.lockedAddFiles([("a.txt", "text/plain", Data("locked-a".utf8)),
                                                        ("b.txt", "text/plain", Data("locked-b".utf8))],
                                                       main: main, blobs: blobs)
        check(two == 2 && phone.auth.count == asked + 1 && phone.store.unsyncedCount() == count + 3,
              "several files: one user check for all, each its own change")
        let notes = try files(main, "note").map { try Data(contentsOf: $0) }
        check(!notes.contains { $0.range(of: Data("locked-".utf8)) != nil }, "no note shows a file's name or contents")

        let list = try await phone.quick.unsynced(main: main)
        let rows = list.changes.prefix(3).map { "\($0.site ?? "-")|\($0.username)|\($0.what)" }
        check(Set(rows) == ["locked-scan.pdf||File added", "a.txt||File added", "b.txt||File added"],
              "listed by file name as \"File added\": \(rows)")

        // The next unlock takes them in; the file opens from the blob kept here.
        let u = try await unlock(host: mac, guest: phone)
        check(await settled(u), "Mac and phone unlock")
        check(phone.store.unsyncedCount() == 0, "the saves have joined the vault: nothing is unsynced")
        let entry = await u.guest.session.contents.entries.first { $0.file?.name == "locked-scan.pdf" }
        check(entry?.file?.blob == blobId && entry?.file?.label == "locked-scan" && entry?.file?.mime == "application/pdf"
              && entry?.file?.folder == "" && entry?.host == "" && entry?.quick == false,
              "the phone has the file entry, its label the name without extension, naming the blob it kept")
        check(blobs.has(blobId), "the blob was not removed on the way")
        if let entry { check(try await u.guest.fileData(entry) == scan, "and it opens to the same bytes") }
        check(await eventually { mac.store.blobs.has(blobId) && u.hostState.value?.missingBlobs.isEmpty == true },
              "the Mac asks for the blob over the link and gets it")
        let onMac = await u.host.session.contents.entries.filter { $0.file?.name.hasSuffix(".txt") == true }.count
        check(onMac >= 2, "the other two are in the vault too")
        u.lock()
        try mac.reload(); try phone.reload()
    }
}
