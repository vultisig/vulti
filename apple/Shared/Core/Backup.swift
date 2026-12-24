// Export (docs/APP-UI.md "Settings", docs/SPEC.md 6.17): the encrypted
// backup of the open vault, restoring one into it, and the plain CSV of its
// logins. The backup is the core's format: a sealed header holding the
// vault log, then the file blobs as they are stored. Nothing decrypted is
// written anywhere by this file.
import Foundation

/// What a restore did.
struct BackupRestore: Sendable {
    /// When the backup was made (Unix seconds).
    let createdAt: UInt64
    /// False when files were left out of it.
    let withFiles: Bool
    /// The blobs that follow its header, in order.
    let blobs: [BackupBlob]
    /// Entries the vault did not have before.
    var added: Int
    /// Files whose blob came from the backup.
    var files = 0
}

/// A backup made in memory, ready for the save dialog.
struct BackupMade: Sendable {
    let data: Data
    /// Files in it.
    let files: Int
    /// Files of the vault that are not on this device, so not in it.
    let missing: Int
}

enum BackupError: Error, LocalizedError {
    case notBackup
    case cutShort

    var errorDescription: String? {
        switch self {
        case .notBackup: return tr("This file is not a Vulti backup.")
        case .cutShort: return tr("The backup's files are damaged or cut short. Its logins were restored.")
        }
    }

    /// One line for a failed backup or restore: the core's reasons ("this
    /// backup is from another vault, or it was changed") as a sentence.
    static func describe(_ error: Error) -> String {
        if case VultiError.Other(let reason) = error, !reason.isEmpty {
            return Words.sentence(say(reason))
        }
        if case VultiError.Malformed = error { return BackupError.notBackup.errorDescription! }
        return FailureText.describe(error)
    }
}

extension VaultSession {
    /// The files a backup would hold: count and bytes (the Include files row).
    func backupFiles() -> (count: Int, bytes: UInt64) {
        let ids = Set(contents.blobs)
        let files = contents.entries.compactMap(\.file).filter { ids.contains($0.blob) && blob($0.blob) != nil }
        let unique = Dictionary(files.map { ($0.blob, $0.size) }, uniquingKeysWith: { a, _ in a })
        return (unique.count, unique.values.reduce(0, +))
    }

    /// The whole backup file of this vault. `withFiles` false leaves every
    /// blob out; the entries of the files stay (shown as not on the device
    /// after a restore, until a linked device sends them).
    func backup(withFiles: Bool, now: UInt64 = VaultOps.now()) throws -> BackupMade {
        var blobs: [(BackupBlob, Data)] = []
        var missing = 0
        if withFiles {
            for id in contents.blobs {
                if let b = blob(id) { blobs.append((BackupBlob(id: id, size: UInt64(b.count)), b)) } else { missing += 1 }
            }
        }
        var data = try unlocked.backupHeader(vault: stored.vault, share: stored.share, log: stored.log, blobs: blobs.map(\.0),
                                             withFiles: withFiles, now: now)
        for (_, b) in blobs { data.append(b) }
        return BackupMade(data: data, files: blobs.count, missing: missing)
    }

    /// The vault's logins as CSV (plain text).
    func loginsCSV() -> Data { Data(loginsCsv(entries: contents.entries).utf8) }
}

enum VaultBackup {
    /// "Vulti backup 2026-11-28.vultibackup"
    static func fileName(_ date: Date = Date()) -> String { "Vulti backup \(day(date)).vultibackup" }

    /// The one file automatic backup keeps writing: "Vulti backup 3fa9c1.vultibackup".
    /// A random name, made when it is turned on; never the vault's.
    static func autoFileName() -> String {
        "Vulti backup " + (0..<3).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined() + ".vultibackup"
    }

    /// The folder the user chose, to find again after a restart.
    static func bookmark(of folder: URL) throws -> Data {
        let scoped = folder.startAccessingSecurityScopedResource()
        defer { if scoped { folder.stopAccessingSecurityScopedResource() } }
        return try folder.bookmarkData()
    }

    static func folder(of bookmark: Data) throws -> URL {
        var stale = false
        return try URL(resolvingBookmarkData: bookmark, bookmarkDataIsStale: &stale)
    }

    /// Writes `data` as the automatic backup, over the last one. The old
    /// file stays whole until the new one is complete.
    static func writeAuto(_ data: Data, to auto: BackupMark.Auto) throws {
        let dir = try folder(of: auto.folder)
        let scoped = dir.startAccessingSecurityScopedResource()
        defer { if scoped { dir.stopAccessingSecurityScopedResource() } }
        let url = dir.appendingPathComponent(auto.file)
        var coordinating: NSError?
        var writing: Error?
        NSFileCoordinator().coordinate(writingItemAt: url, options: .forReplacing, error: &coordinating) { u in
            do { try data.write(to: u, options: .atomic) } catch { writing = error }
        }
        if let e = coordinating ?? writing { throw e }
    }

    /// "Vulti passwords 2026-11-28.csv"
    static func csvName(_ date: Date = Date()) -> String { "Vulti passwords \(day(date)).csv" }

    private static func day(_ date: Date) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        return f.string(from: date)
    }

    /// Restores the backup at `url` into `session`: the header first (a
    /// backup of another vault stops here, with nothing changed), then each
    /// blob, read one at a time and kept only if it is the blob its id
    /// names and the vault still wants it.
    static func restore(from url: URL, into session: VaultSession) async throws -> BackupRestore {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let h = try FileHandle(forReadingFrom: url)
        defer { try? h.close() }
        let preamble = try read(h, Int(backupPreambleLength())) ?? Data()
        let length = try backupHeaderLength(preamble: preamble)
        guard let header = try read(h, Int(length)) else { throw BackupError.notBackup }
        var result = try await session.restore(head: preamble + header)
        let missing = await session.missing
        for b in result.blobs {
            guard let blob = try read(h, Int(b.size)), fileBlobId(blob: blob) == b.id else { throw BackupError.cutShort }
            if missing.contains(b.id) {
                try await session.store(blob: blob, id: b.id)
                result.files += 1
            }
        }
        return result
    }

    /// The start of the backup at `url`: its preamble and head, as
    /// `openBackup` and `restoreUnlock` take them.
    static func head(of url: URL) throws -> Data {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let h = try FileHandle(forReadingFrom: url)
        defer { try? h.close() }
        let preamble = try read(h, Int(backupPreambleLength())) ?? Data()
        let length = try backupHeaderLength(preamble: preamble)
        guard let header = try read(h, Int(length)) else { throw BackupError.notBackup }
        return preamble + header
    }

    /// Exactly `n` bytes, or nil if the file ends first.
    private static func read(_ h: FileHandle, _ n: Int) throws -> Data? {
        guard n > 0 else { return Data() }
        guard let d = try h.read(upToCount: n), d.count == n else { return nil }
        return d
    }

    /// Removes copies the system's save dialog may have left in this app's
    /// temporary directory (iOS writes the document there before handing
    /// it over). Run when the dialog closes.
    static func sweep(named name: String) {
        let tmp = FileManager.default.temporaryDirectory
        guard let walk = FileManager.default.enumerator(at: tmp, includingPropertiesForKeys: nil) else { return }
        for case let url as URL in walk where url.lastPathComponent == name {
            try? FileManager.default.removeItem(at: url)
        }
    }
}
