// Files dropped on the locked app (docs/APP-UI.md "Files from other apps"):
// one user check, then each is a locked save in the inbox with its note,
// and it joins the vault, file and all, at the next unlock.
import Foundation

enum LockedDropTest {
    static func run() async throws {
        print("-- files dropped on the locked app")
        try mac.reload(); try phone.reload()
        try phone.store.setMain(phone.stored)
        let main = phone.store.main
        let before = phone.store.unsyncedCount()
        let pdf = Data((0..<5_000).map { UInt8($0 % 251) })
        let text = Data("dropped while locked".utf8)

        phone.auth.refuse = true
        do {
            _ = try await phone.quick.lockedAddFiles([(pdf, "Tax return.pdf", "application/pdf")], main: main, blobs: phone.store.blobs)
            check(false, "a cancelled user check must not save")
        } catch {
            check(error is AuthCancelled && phone.store.unsyncedCount() == before, "a cancelled user check saves nothing")
        }
        phone.auth.refuse = false

        let asked = phone.auth.count, blobsBefore = Set(phone.store.blobs.all)
        let n = try await phone.quick.lockedAddFiles([(pdf, "Tax return.pdf", "application/pdf"), (text, "note.txt", "text/plain")],
                                                     main: main, blobs: phone.store.blobs)
        check(n == 2 && phone.auth.count == asked + 1, "two files dropped: one user check for both")
        check(phone.store.unsyncedCount() == before + 2, "each is an unsynced change")
        let newBlobs = Set(phone.store.blobs.all).subtracting(blobsBefore)
        check(newBlobs.count == 2, "each file is encrypted into the blob store at once")
        for b in newBlobs {
            let blob = phone.store.blobs.read(b) ?? Data()
            check(blob.range(of: text) == nil && blob.range(of: pdf.prefix(64)) == nil, "a stored blob is encrypted")
        }
        let list = try await phone.quick.unsynced(main: main)
        let rows = list.changes.prefix(2).map { "\($0.site ?? "-")|\($0.username)|\($0.what)" }
        check(rows == ["note|note.txt|File added", "Tax return|Tax return.pdf|File added"],
              "listed as File added, with the label and the file name: \(rows)")

        // A dropped folder: its files, each under the folder's name and subfolders.
        let root = tmp.appendingPathComponent("Drop Taxes")
        let fm = FileManager.default
        try fm.createDirectory(at: root.appendingPathComponent("2025/Receipts"), withIntermediateDirectories: true)
        try fm.createDirectory(at: root.appendingPathComponent("Tool.app/Contents"), withIntermediateDirectories: true)
        try Data("a".utf8).write(to: root.appendingPathComponent("summary.txt"))
        try Data("b".utf8).write(to: root.appendingPathComponent("2025/return.pdf"))
        try Data("c".utf8).write(to: root.appendingPathComponent("2025/Receipts/r1.jpg"))
        try Data("hidden".utf8).write(to: root.appendingPathComponent(".DS_Store"))
        try Data("inside".utf8).write(to: root.appendingPathComponent("Tool.app/Contents/x"))
        let loose = tmp.appendingPathComponent("loose.txt")
        try Data("d".utf8).write(to: loose)
        let (found, skipped) = DroppedFiles.expand([root, loose])
        let where_ = found.map { "\($0.folder)|\($0.url.lastPathComponent)" }
        check(where_ == ["Drop Taxes/2025/Receipts|r1.jpg", "Drop Taxes/2025|return.pdf", "Drop Taxes|summary.txt",
                         "|loose.txt"] && skipped == 0,
              "a folder brings its files under its name and subfolders; hidden files and packages (.app) stay out: \(where_)")
        check(DroppedFiles.expand([root], limit: 2).skipped == 1, "past the limit the rest are left out and counted")
        check(DroppedFiles.join("Work", "Drop Taxes/2025") == "Work/Drop Taxes/2025" && DroppedFiles.join("", "A") == "A",
              "an unlocked drop goes under the folder the explorer shows")
        let receipt = found.first { $0.url.lastPathComponent == "r1.jpg" }!
        try await phone.quick.fileDropCheck(count: 1, first: "r1.jpg")
        try await phone.quick.lockedAddFile(Data("c".utf8), name: "r1.jpg", mime: "image/jpeg", folder: receipt.folder,
                                            main: main, blobs: phone.store.blobs)
        check(phone.store.unsyncedCount() == before + 3, "a file from a dropped folder is a locked save too")
        // One file on its own: the form's Label and Notes go with it.
        try await phone.quick.fileDropCheck(count: 1, first: "scan.png")
        try await phone.quick.lockedAddFile(Data("e".utf8), name: "scan.png", mime: "image/png", label: "Passport scan",
                                            notes: "for the visa", main: main, blobs: phone.store.blobs)
        let formRow = try await phone.quick.unsynced(main: main).changes.first
        check(formRow?.site == "Passport scan" && formRow?.username == "scan.png" && formRow?.what == "File added",
              "the locked file form's label is what the list shows")

        // The next unlock takes them in; the file opens there and reaches the Mac.
        let u = try await unlock(host: mac, guest: phone)
        check(await settled(u), "Mac and phone unlock")
        check(phone.store.unsyncedCount() == 0, "the unlock took the dropped files in: nothing unsynced")
        let files = await u.guest.session.contents.entries.filter { !$0.deleted && $0.file != nil }
        let tax = files.first { $0.file?.label == "Tax return" }
        check(tax?.file?.name == "Tax return.pdf" && tax?.file?.mime == "application/pdf" && tax?.file?.size == UInt64(pdf.count),
              "the file entry is in the vault with its label, name, type and size")
        check(tax.flatMap { try? VaultFiles.open($0, from: phone.store.blobs) } == pdf, "and it opens to the same bytes")
        let passport = files.first { $0.file?.name == "scan.png" }
        check(passport?.file?.label == "Passport scan" && passport?.notes == "for the visa",
              "the label and notes typed in the locked form are in the vault")
        check(files.first { $0.file?.name == "r1.jpg" }?.file?.folder == "Drop Taxes/2025/Receipts",
              "the folder's file sits in the vault folder of the same path")
        let blob = tax?.file?.blob ?? ""
        check(await eventually { mac.store.blobs.has(blob) }, "the Mac gets the file over the link")
        u.lock()
        try mac.reload(); try phone.reload()
    }
}
