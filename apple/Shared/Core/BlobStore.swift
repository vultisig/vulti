// The blob store (docs/APP-PROTOCOL.md "Files"): one `blobs` directory per
// device, in the app's own container, each blob a file named by its blob
// id. A blob is a file of the vault encrypted under its own key; the key is
// in the file's vault entry. The directory is shared by every vault on the
// device and a blob does not say which vault it belongs to.
import Foundation

final class BlobStore: @unchecked Sendable {
    private let base: URL
    /// The gate of the home these blobs are of (`HomeGate`); nil: not in a
    /// home. Once the home is removed nothing is read here and nothing is
    /// written: a late write would make the home's folder again.
    let gate: HomeGate?
    var dir: URL { gate?.gone == true ? HomeGate.nowhere : base }

    init(dir: URL, gate: HomeGate? = nil) {
        base = dir
        self.gate = gate
    }

    /// nil for anything that is not a blob id (ids also come from other
    /// devices, and are used as file names).
    private func url(_ id: String) -> URL? {
        isFileBlobId(id: id) ? dir.appendingPathComponent(id) : nil
    }

    func has(_ id: String) -> Bool {
        url(id).map { FileManager.default.fileExists(atPath: $0.path) } ?? false
    }

    func read(_ id: String) -> Data? {
        url(id).flatMap { try? Data(contentsOf: $0) }
    }

    func write(_ id: String, _ blob: Data) throws {
        guard let url = url(id) else { throw StorageError(message: "Not a blob id") }
        guard gate?.gone != true else { throw StorageError(message: shown("This vault is no longer on this device")) }
        // (In a home, only `blobs` and `member/blobs` are made: never the home's own folder.)
        if gate != nil, !FileManager.default.fileExists(atPath: dir.path) {
            let above = dir.deletingLastPathComponent()
            if above.lastPathComponent == "member", !FileManager.default.fileExists(atPath: above.path) {
                try FileManager.default.createDirectory(at: above, withIntermediateDirectories: false)
            }
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: false)
        } else {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        try blob.write(to: url, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    func delete(_ id: String) {
        if let url = url(id) { try? FileManager.default.removeItem(at: url) }
    }

    /// The ids of `ids` that are not here.
    func missing(_ ids: [String]) -> [String] { ids.filter { !has($0) } }

    /// Every blob id held.
    var all: [String] {
        ((try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []).filter { isFileBlobId(id: $0) }.sorted()
    }

    /// The blobs of the files someone shared with this device
    /// (docs/APP-PROTOCOL.md "Files for a member"): `member/blobs/` beside
    /// this store, never in it. The device's own vault never reads or
    /// deletes there.
    var member: BlobStore {
        BlobStore(dir: base.deletingLastPathComponent().appendingPathComponent("member/blobs", isDirectory: true), gate: gate)
    }

    /// Deletes every file here whose name is not in `ids`.
    func keepOnly(_ ids: Set<String>) {
        for name in (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? [] where !ids.contains(name) {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(name))
        }
    }
}

/// Entry operations for files (docs/APP-PROTOCOL.md "Files").
enum VaultFiles {
    /// Pieces of a blob on the link are at most this long.
    static let pieceSize = 262_144
    /// At most this many ids in one `blob_want`.
    static let wantLimit = 64

    /// "passport.pdf" -> "passport": what the Label field starts with.
    static func defaultLabel(_ fileName: String) -> String {
        let base = (fileName as NSString).deletingPathExtension
        return base.isEmpty ? fileName : base
    }

    /// A file name that is safe to create inside a directory of ours. The
    /// name in an entry may have been written by another device.
    static func safeName(_ name: String) -> String {
        let last = name.split(whereSeparator: { $0 == "/" || $0 == "\\" || $0 == ":" }).last.map(String.init) ?? ""
        let clean = last.trimmingCharacters(in: .whitespacesAndNewlines)
        return clean.isEmpty || clean == "." || clean == ".." ? "file" : clean
    }

    /// Encrypts `data` into the blob store and returns the entry to save.
    /// The blob is written first, so a linked device that asks for it as
    /// soon as it sees the entry can have it.
    static func seal(_ data: Data, name: String, mime: String, label: String, notes: String, folder: String = "",
                     into blobs: BlobStore, now: UInt64 = VaultOps.now()) throws -> Entry {
        guard UInt64(data.count) <= maxFileSize() else { throw FileError.tooLarge }
        let sealed = try sealFile(plaintext: data)
        try blobs.write(sealed.blobId, sealed.blob)
        let trimmed = label.trimmingCharacters(in: .whitespaces)
        let file = FileRef(label: trimmed.isEmpty ? defaultLabel(name) : trimmed, name: name, mime: mime,
                           size: UInt64(data.count), blob: sealed.blobId, key: sealed.key,
                           folder: folderPath(folder: folder))
        return Entry(id: VaultOps.newId(), host: "", username: "", password: "", notes: notes, quick: false,
                     createdAt: now, updatedAt: now, deleted: false, file: file)
    }

    /// An edit changes the label and the notes, nothing else.
    static func edited(_ e: Entry, label: String, notes: String) -> Entry {
        guard var file = e.file else { return e }
        let trimmed = label.trimmingCharacters(in: .whitespaces)
        if !trimmed.isEmpty { file.label = trimmed }
        var x = e
        x.file = file
        x.notes = notes
        return x
    }

    /// The file an entry points at, decrypted. Throws `FileError.notHere`
    /// while its blob has not reached this device.
    static func open(_ entry: Entry, from blobs: BlobStore) throws -> Data {
        guard let file = entry.file, let blob = blobs.read(file.blob) else { throw FileError.notHere }
        return try openFile(file: file, blob: blob)
    }
}

enum FileError: Error, LocalizedError, Equatable {
    case tooLarge
    case notHere

    var errorDescription: String? {
        switch self {
        case .tooLarge: return tr("Too large. 16 MB at most")
        case .notHere: return tr("Not on this device yet")
        }
    }
}
