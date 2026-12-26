// Export (docs/APP-UI.md "Settings", docs/SPEC.md 6.17), with the real
// engines: an encrypted backup of the open vault, restoring it after
// changes and after a blob was lost, refusals (another vault, a changed or
// foreign file), the decoy vault, and the CSV read back by the importer.
import Foundation

enum BackupTest {
    /// `second`: another vault on the same devices (`VaultsTest.second`).
    static func run(_ second: SetupHost.Result) async throws {
        print("-- backup and export")
        try mac.reload(); try phone.reload()
        let dir = tmp.appendingPathComponent("backups")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let b = try await unlock(host: mac, guest: phone)
        check(await settled(b), "Mac and phone unlock")
        let keep = EntryList.new(site: "keep.example", username: "k", password: "keep-old-secret")
        let gone = EntryList.new(site: "gone.example", username: "g", password: "gone-secret")
        try await b.host.save(keep)
        try await b.host.save(gone)
        let doc = Data("backup me: contract text".utf8)
        let file = try await b.host.addFile(doc, name: "contract.txt", mime: "text/plain", label: "Contract", notes: "")
        check(await settled(b), "a login to edit, one to delete and a file sync")
        check(await eventually { phone.store.blobs.has(file.file!.blob) }, "the file reaches the phone")

        let made = try await b.host.session.backup(withFiles: true, now: 1_800_000_000)
        let full = dir.appendingPathComponent(VaultBackup.fileName())
        try made.data.write(to: full)
        let wanted = await b.host.session.contents.blobs.count
        check(made.data.prefix(8) == Data("VULTIBAK".utf8) && made.files >= 1 && made.files + made.missing == wanted,
              "the backup starts with its magic and holds the files on this device (\(made.data.count) bytes, "
                + "\(made.files) files, \(made.missing) not on this device)")
        let filesRow = await b.host.session.backupFiles()
        check(filesRow.count == made.files && filesRow.bytes >= UInt64(doc.count), "Include files counts what it would hold")
        for plain in ["keep.example", "keep-old-secret", "gone-secret", "contract", "Contract"] {
            check(made.data.range(of: Data(plain.utf8)) == nil, "the backup does not show \"\(plain)\"")
        }

        // After the backup: one login edited, one deleted, one added.
        let kept = await b.host.session.contents.entries.first { $0.id == keep.id }!
        try await b.host.save(EntryList.edited(kept, site: kept.host, username: kept.username, password: "keep-new",
                                               notes: kept.notes, quick: kept.quick))
        let goneNow = await b.host.session.contents.entries.first { $0.id == gone.id }!
        try await b.host.delete(goneNow)
        try await b.host.save(EntryList.new(site: "after.example", username: "a", password: "after-pw"))
        check(await settled(b), "the changes sync")
        let before = view(await b.guest.session.contents)

        // Restore on the phone: nothing newer is overwritten, the delete stands.
        let r = try await VaultBackup.restore(from: full, into: b.guest.session)
        check(r.added == 0 && r.createdAt == 1_800_000_000 && r.withFiles, "restoring after the changes adds nothing")
        check(view(await b.guest.session.contents) == before, "the edit, the delete and the new login all stand")
        let phoneKeep = await b.guest.session.contents.entries.first { $0.id == keep.id }?.password
        let phoneGone = await b.guest.session.contents.entries.contains { $0.id == gone.id }
        check(phoneKeep == "keep-new" && !phoneGone, "the edited login keeps its new password; the deleted one stays gone")
        check(await settled(b), "the link is still in step")
        b.lock()

        // A device that lost its log and the blob gets both back.
        try phone.reload()
        var fresh = try phone.load("main")!
        fresh.log = VaultLog()
        phone.store.blobs.delete(file.file!.blob)
        let alone = try VaultSession.open(stored: fresh, unlocked: try unlockedAlone(phone), store: nil)
        check(await alone.contents.entries.isEmpty, "a vault with an empty log shows nothing")
        let back = try await VaultBackup.restore(from: full, into: alone)
        let hosts = Set(await alone.contents.entries.map(\.host))
        check(back.added >= 3 && hosts.isSuperset(of: ["keep.example", "gone.example"]),
              "restored into an empty log, the backup's entries come back (\(back.added))")
        let withBlob = try VaultSession.open(stored: try phone.load("main")!, unlocked: try unlockedAlone(phone), store: phone.store)
        let blobBack = try await VaultBackup.restore(from: full, into: withBlob)
        check(blobBack.files == 1 && phone.store.blobs.has(file.file!.blob), "a file whose blob was lost comes back from the backup")
        let restoredFile = await withBlob.contents.entries.first { $0.id == file.id }!
        check(try await withBlob.fileData(restoredFile) == doc, "and opens to the same bytes")

        // Files can be left out.
        let lean = try await withBlob.backup(withFiles: false)
        let leanURL = dir.appendingPathComponent("lean.vultibackup")
        try lean.data.write(to: leanURL)
        // Against one with files made now: the log grows between backups.
        // Earlier sections leave their files in the vault, so at least this one.
        let withFiles = try await withBlob.backup(withFiles: true)
        check(lean.files == 0 && withFiles.files >= 1 && lean.data.count < withFiles.data.count,
              "a backup without files is smaller and holds no blobs (\(lean.files) files, \(lean.data.count) bytes; "
                + "with files \(withFiles.files) files, \(withFiles.missing) missing, \(withFiles.data.count) bytes)")
        let leanBack = try await VaultBackup.restore(from: leanURL, into: withBlob)
        check(!leanBack.withFiles && leanBack.files == 0 && leanBack.blobs.isEmpty, "and says so when restored")

        // Refused: another vault, a changed byte, a file cut short, a CSV.
        let other = try VaultSession.open(stored: second.stored, unlocked: second.unlocked, store: nil)
        let otherBefore = try await other.summary()
        let changedText = "This backup is from another vault, or it was changed."
        let fromOther = await thrown { _ = try await VaultBackup.restore(from: full, into: other) }
        check(fromOther.map(BackupError.describe) == changedText, "another vault's backup is refused")
        check(try await other.summary() == otherBefore, "and nothing in that vault changed")
        var changed = made.data
        changed[40] ^= 1
        let changedURL = dir.appendingPathComponent("changed.vultibackup")
        try changed.write(to: changedURL)
        let changedError = await thrown { _ = try await VaultBackup.restore(from: changedURL, into: withBlob) }
        check(changedError.map(BackupError.describe) == changedText, "a changed byte in the header is refused")
        let cut = dir.appendingPathComponent("cut.vultibackup")
        try made.data.prefix(made.data.count - 3).write(to: cut)
        let cutError = await thrown { _ = try await VaultBackup.restore(from: cut, into: withBlob) }
        check(cutError as? BackupError == .cutShort, "a backup cut short says its files are damaged")
        let csvURL = dir.appendingPathComponent("not.vultibackup")
        try Data("Title,URL,Username,Password\r\nx,https://x.com,u,p\r\n".utf8).write(to: csvURL)
        let csvError = await thrown { _ = try await VaultBackup.restore(from: csvURL, into: withBlob) }
        check(csvError.map(BackupError.describe) == "This file is not a Vulti backup.", "a file that is not a backup is refused")

        // The decoy vault: the same format, and only its own backups open in it.
        let d = try await unlock(host: mac, guest: phone, vault: "not the name")
        check(await settled(d), "the decoy vault unlocks")
        let decoyMade = try await d.host.session.backup(withFiles: true)
        check(decoyMade.data.prefix(12) == made.data.prefix(12) && decoyMade.files == 0,
              "a decoy backup has the same preamble as a real one")
        let decoyURL = dir.appendingPathComponent("decoy.vultibackup")
        try decoyMade.data.write(to: decoyURL)
        let decoyBack = try await VaultBackup.restore(from: decoyURL, into: d.guest.session)
        check(decoyBack.added == 0, "the decoy restores its own backup")
        let realInDecoy = await thrown { _ = try await VaultBackup.restore(from: full, into: d.guest.session) }
        check(realInDecoy.map(BackupError.describe) == changedText, "the real vault's backup does not open in the decoy")
        d.lock()

        // CSV: awkward fields come back through the importer unchanged.
        let csvSession = try VaultSession.open(stored: second.stored, unlocked: second.unlocked, store: nil)
        let code = try parseOtpauth(uri: "otpauth://totp/Acme%20%26%20Co:me%40x.com?secret=GEZDGNBVGY3TQOJQ&issuer=Acme%20%26%20Co")
        let awkward = [
            EntryList.new(site: "comma.example", username: "a,b", password: "p\"w,\"x\" y", notes: "line 1\nline 2, \"quoted\"", totp: code),
            EntryList.new(site: "spaces.example", username: "s", password: "  spaced  ", notes: ""),
            EntryList.new(site: "crlf.example", username: "c", password: "multi\nline", notes: "a\r\nb"),
        ]
        try await csvSession.saveAll(awkward)
        try await csvSession.save(EntryList.new(site: "", username: "", password: "", notes: "a note alone"))
        try await csvSession.save(EntryList.new(site: "", username: "a username alone", password: "", notes: ""))
        let csv = await csvSession.loginsCSV()
        check(String(decoding: csv, as: UTF8.self).hasPrefix("Title,URL,Username,Password,Notes,OTPAuth\r\n"), "the CSV has Safari's columns")
        let plan = try PasswordImport.plan(csv, existing: [])
        func row(_ e: Entry) -> String { "\(e.host)|\(e.username)|\(e.password)|\(e.notes)|\(e.totp?.secret ?? "")|\(e.totp?.issuer ?? "")" }
        let all = await csvSession.contents.entries.filter { !$0.deleted && $0.file == nil && $0.item == nil }
        check(Set(plan.entries.map(row)) == Set(all.map(row)) && plan.entries.count == all.count,
              "every login, commas, quotes and line breaks included, reads back the same through Import (\(plan.entries.count))")
        check(plan.entries.contains { $0.notes == "a note alone" } && plan.entries.contains { $0.username == "a username alone" },
              "a note alone and a username alone are exported")
        check(PasswordImport.notIn(all, plan.entries).isEmpty, "importing the CSV into the same vault adds nothing")
    }

    /// The vault on `d`, unlocked with the Mac's partial (as after an
    /// unlock), without a link.
    static func unlockedAlone(_ d: Device) throws -> UnlockedVault {
        let s = try d.load("main")!, m = try mac.load("main")!
        let challenge = try s.vault.unlockChallenge()
        return try s.vault.unlock(publicShares: try s.share.publicShares(),
                                  partials: [try s.share.partialUnlock(challenge: challenge),
                                             try m.share.partialUnlock(challenge: challenge)])
    }
}
