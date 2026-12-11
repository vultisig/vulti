// Drops (docs/APP-PROTOCOL.md "Drops"): a file handed from one device of
// the vault to its others, outside the vault. This is what a device keeps
// for them: the sealed chunks in the blob directory (one file named by the
// blob id, the chunk list beside it), a small file per drop with its
// tickets, and the gone list. Nothing here needs a vault key: dropping
// seals to the other devices' quick keys, and taking opens a ticket with
// this device's own (one approval).
//
//   blobs/<id>          every sealed chunk, one after another (a whole drop)
//   blobs/<id>.list     its chunk list
//   blobs/<id>.part     a drop being taken: chunks at their places
//   blobs/<id>.held     which chunks of the part are here (a byte each)
//   drops/<id>.json     {"v":1,"size","at","mine","tickets":{key id: b64},"have"}
//   drops/gone.json     {"v":1,"gone":[{"id","at"},...]}   oldest first
import Foundation

struct DropFile: Sendable, Equatable {
    let id: String
    var size: UInt64
    /// Unix seconds when it was dropped, by the dropping device's clock.
    var at: UInt64
    /// This device dropped it.
    var mine: Bool
    /// Key id to the base64 ticket sealed to that key. The dropping device
    /// keeps them all; a taker only its own.
    var tickets: [String: String]
    /// Every chunk is here.
    var have: Bool
    /// Whom it is between: "" this vault's own devices; on an owner device,
    /// a member's id for a drop to or from that member.
    var with: String = ""
}

final class DropStore: @unchecked Sendable {
    /// At most this many drops are told in one `drops` message.
    static let toldLimit = 32
    static let ticketLimit = 16
    static let ticketMax = 2048
    static let goneLimit = 1024
    static let goneKept: UInt64 = 30 * 86400
    /// A drop nobody took is deleted by its device after this long.
    static let untakenKept: UInt64 = 7 * 86400
    /// At most this many chunks in one `chunk_want`.
    static let wantCount = 16
    private static let lock = NSLock()

    enum Stored: Equatable { case refused, kept, complete }

    let dir: URL
    let blobs: URL

    init(dir: URL, blobs: URL) {
        self.dir = dir
        self.blobs = blobs
    }

    convenience init(_ store: VaultStore) {
        self.init(dir: store.main.dir.appendingPathComponent("drops", isDirectory: true), blobs: store.blobs.dir)
    }

    private func meta(_ id: String) -> URL { dir.appendingPathComponent(id + ".json") }
    private func blob(_ id: String, _ ext: String = "") -> URL {
        blobs.appendingPathComponent(ext.isEmpty ? id : id + "." + ext)
    }
    private var goneURL: URL { dir.appendingPathComponent("gone.json") }

    private func write(_ data: Data, to url: URL) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try data.write(to: url, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    // MARK: the drops kept

    func get(_ id: String) -> DropFile? {
        guard isFileBlobId(id: id), let d = try? Data(contentsOf: meta(id)), let j = try? Wire.parse(d),
              let size = (j["size"] as? NSNumber)?.uint64Value else { return nil }
        var tickets: [String: String] = [:]
        for (k, v) in (j["tickets"] as? JSON) ?? [:] { if let s = v as? String { tickets[k] = s } }
        return DropFile(id: id, size: size, at: (j["at"] as? NSNumber)?.uint64Value ?? 0, mine: j["mine"] as? Bool ?? false,
                        tickets: tickets, have: j["have"] as? Bool ?? false, with: j["with"] as? String ?? "")
    }

    /// Every drop kept, oldest first.
    func all() -> [DropFile] {
        ((try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? [])
            .filter { $0.hasSuffix(".json") }.map { String($0.dropLast(5)) }
            .compactMap(get).sorted { ($0.at, $0.id) < ($1.at, $1.id) }
    }

    private func put(_ d: DropFile) throws {
        var j: JSON = ["v": 1, "size": d.size, "at": d.at, "mine": d.mine, "tickets": d.tickets, "have": d.have]
        if !d.with.isEmpty { j["with"] = d.with }
        try write(Wire.json(j), to: meta(d.id))
    }

    /// Deletes everything of a drop.
    func remove(_ id: String) {
        guard isFileBlobId(id: id) else { return }
        for url in [meta(id), blob(id), blob(id, "list"), blob(id, "part"), blob(id, "held")] {
            try? FileManager.default.removeItem(at: url)
        }
    }

    // MARK: the gone list

    private func goneEntries() -> [(id: String, at: UInt64, with: String)] {
        guard let d = try? Data(contentsOf: goneURL), let j = try? Wire.parse(d) else { return [] }
        return ((j["gone"] as? [Any]) ?? []).compactMap { e in
            guard let e = e as? JSON, let id = e["id"] as? String, isFileBlobId(id: id) else { return nil }
            return (id, (e["at"] as? NSNumber)?.uint64Value ?? 0, e["with"] as? String ?? "")
        }
    }

    /// The ids gone, of every drop (nil) or of those between this device and `with`.
    func gone(with: String? = nil) -> [String] { goneEntries().filter { with == nil || $0.with == with }.map(\.id) }

    /// A drop is finished: it goes on the gone list, and everything of it is
    /// deleted unless this device is the one that took it. True when
    /// anything changed.
    /// `with`: who says so. Then only a drop between this device and them
    /// goes; nil is this device's own user.
    @discardableResult func finished(_ ids: [String], with: String? = nil,
                                     now: UInt64 = UInt64(Date().timeIntervalSince1970)) -> Bool {
        Self.lock.withLock {
            var list = goneEntries().filter { $0.at + Self.goneKept > now }
            var changed = false
            for id in ids where isFileBlobId(id: id) {
                let d = get(id)
                if let with, let d, d.with != with { continue }
                if !list.contains(where: { $0.id == id }) {
                    list.append((id, now, d?.with ?? with ?? ""))
                    changed = true
                }
                if let d, d.mine || !d.have {
                    remove(id)
                    changed = true
                }
            }
            guard changed else { return false }
            if list.count > Self.goneLimit { list.removeFirst(list.count - Self.goneLimit) }
            try? write(Wire.json(["v": 1, "gone": list.map { e -> JSON in
                e.with.isEmpty ? ["id": e.id, "at": e.at] : ["id": e.id, "at": e.at, "with": e.with]
            }]), to: goneURL)
            return true
        }
    }

    /// Deletes this device's own drops that nobody took in time. True when any went.
    @discardableResult func expire(now: UInt64 = UInt64(Date().timeIntervalSince1970)) -> Bool {
        let old = all().filter { $0.mine && $0.at + Self.untakenKept <= now }.map(\.id)
        return old.isEmpty ? false : finished(old, now: now)
    }

    // MARK: dropping

    /// Seals what `read` gives (up to `fileChunkSize()` bytes a call, empty
    /// at the end) into a drop with a ticket for each of `peers`. The file
    /// is never whole in memory, and its key is not kept.
    func drop(name: String, mime: String, from: String, peers: [Data], with: String = "",
              now: UInt64 = UInt64(Date().timeIntervalSince1970),
              read: () throws -> Data) throws -> DropFile {
        guard !peers.isEmpty else { throw FileError.noOtherDevice }
        try FileManager.default.createDirectory(at: blobs, withIntermediateDirectories: true)
        let tmp = blobs.appendingPathComponent("drop-" + UUID().uuidString + ".tmp")
        guard FileManager.default.createFile(atPath: tmp.path, contents: nil,
                                             attributes: [.protectionKey: FileProtectionType.completeUnlessOpen]) else {
            throw StorageError(message: "Could not write the file")
        }
        defer { try? FileManager.default.removeItem(at: tmp) }
        let out = try FileHandle(forWritingTo: tmp)
        defer { try? out.close() }
        let sealer = ChunkSealer()
        var chunk = try read()
        while true {
            // The chunk after this one says whether this one is the last.
            let next = chunk.count == Int(fileChunkSize()) ? try read() : Data()
            try out.write(contentsOf: sealer.seal(plain: chunk, last: next.isEmpty))
            if next.isEmpty { break }
            chunk = next
        }
        try out.close()
        let done = try sealer.finish()
        let file = FileRef(label: "", name: name, mime: mime, size: done.size, blob: done.blobId, key: done.key,
                           folder: "", chunk: fileChunkSize())
        var tickets: [String: String] = [:]
        for k in peers.prefix(Self.ticketLimit) {
            tickets[SharedContainer.keyId(k)] = Wire.b64(try sealDropTicket(deviceKey: k, ticket: DropTicket(file: file, from: from, at: now)))
        }
        let d = DropFile(id: done.blobId, size: done.size, at: now, mine: true, tickets: tickets, have: true, with: with)
        try Self.lock.withLock {
            try write(done.list, to: blob(d.id, "list"))
            try? FileManager.default.removeItem(at: blob(d.id))
            try FileManager.default.moveItem(at: tmp, to: blob(d.id))
            try put(d)
        }
        return d
    }

    /// Drops a file on disk.
    func drop(file url: URL, name: String, mime: String, from: String, peers: [Data], with: String = "") throws -> DropFile {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        return try drop(name: name, mime: mime, from: from, peers: peers, with: with) {
            try handle.read(upToCount: Int(fileChunkSize())) ?? Data()
        }
    }

    /// Drops bytes in memory (text, a link, the clipboard).
    func drop(data: Data, name: String, mime: String, from: String, peers: [Data], with: String = "") throws -> DropFile {
        var rest = data[...]
        return try drop(name: name, mime: mime, from: from, peers: peers, with: with) {
            let piece = Data(rest.prefix(Int(fileChunkSize())))
            rest = rest.dropFirst(piece.count)
            return piece
        }
    }

    // MARK: serving

    func list(_ id: String) -> Data? {
        isFileBlobId(id: id) ? try? Data(contentsOf: blob(id, "list")) : nil
    }

    /// Which chunks of a drop being taken are here.
    func held(_ id: String, size: UInt64) -> [Bool] {
        let n = Int(fileChunkCount(size: size))
        if get(id)?.have == true { return Array(repeating: true, count: n) }
        let bytes = [UInt8]((try? Data(contentsOf: blob(id, "held"))) ?? Data())
        return (0..<n).map { $0 < bytes.count && bytes[$0] == 1 }
    }

    /// Sealed chunk `index`, from the whole drop or from what was taken so far.
    func sealedChunk(_ id: String, index: UInt64) -> Data? {
        guard let d = get(id) else { return nil }
        let len = Int(sealedChunkSize(size: d.size, index: index))
        guard len > 0 else { return nil }
        let url: URL
        if d.have {
            url = blob(id)
        } else {
            guard held(id, size: d.size)[Int(index)] else { return nil }
            url = blob(id, "part")
        }
        guard let h = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? h.close() }
        guard (try? h.seek(toOffset: sealedChunkOffset(index: index))) != nil,
              let data = try? h.read(upToCount: len), data.count == len else { return nil }
        return data
    }

    // MARK: taking

    /// Keeps the chunk list another device sent, if it is this drop's.
    func keep(list: Data, of id: String) -> Bool {
        guard let d = get(id), checkChunkList(id: id, size: d.size, list: list) else { return false }
        return (try? write(list, to: blob(id, "list"))) != nil
    }

    /// Keeps a chunk another device sent, if it is that chunk of this drop.
    /// With the last one the drop is whole.
    func keep(chunk: Data, index: UInt64, of id: String) -> Stored {
        Self.lock.withLock {
            guard var d = get(id), !d.have, let list = list(id),
                  checkFileChunk(list: list, size: d.size, index: index, sealed: chunk) else { return .refused }
            let part = blob(id, "part")
            if !FileManager.default.fileExists(atPath: part.path) {
                try? FileManager.default.createDirectory(at: blobs, withIntermediateDirectories: true)
                FileManager.default.createFile(atPath: part.path, contents: nil,
                                               attributes: [.protectionKey: FileProtectionType.completeUnlessOpen])
            }
            guard let h = try? FileHandle(forWritingTo: part) else { return .refused }
            do {
                try h.seek(toOffset: sealedChunkOffset(index: index))
                try h.write(contentsOf: chunk)
                try h.close()
            } catch {
                try? h.close()
                return .refused
            }
            var bytes = [UInt8]((try? Data(contentsOf: blob(id, "held"))) ?? Data())
            let n = Int(fileChunkCount(size: d.size))
            if bytes.count < n { bytes += Array(repeating: 0, count: n - bytes.count) }
            bytes[Int(index)] = 1
            guard !bytes.contains(0) else {
                return (try? write(Data(bytes), to: blob(id, "held"))) != nil ? .kept : .refused
            }
            do {
                try? FileManager.default.removeItem(at: blob(id))
                try FileManager.default.moveItem(at: part, to: blob(id))
                try? FileManager.default.removeItem(at: blob(id, "held"))
                d.have = true
                try put(d)
                return .complete
            } catch {
                return .refused
            }
        }
    }

    /// The chunks of a drop being taken that are not here yet, from `from` on, then the ones before it.
    func lacking(_ id: String, from: UInt64 = 0) -> [UInt64] {
        guard let d = get(id), !d.have else { return [] }
        let have = held(id, size: d.size)
        let all = (0..<UInt64(have.count)).filter { !have[Int($0)] }
        return all.filter { $0 >= from } + all.filter { $0 < from }
    }

    /// The ticket of a drop, opened with this device's quick key: one
    /// key operation, so under a user check.
    func ticket(_ id: String, key: DeviceKeyProvider, ownKey: Data) throws -> DropTicket {
        guard let d = get(id), let sealed = d.tickets[SharedContainer.keyId(ownKey)].flatMap({ Data(base64Encoded: $0) }) else {
            throw FileError.notHere
        }
        return try openDropTicket(key: key, ownKey: ownKey, blobId: id, sealed: sealed)
    }

    /// Chunk `index` of the file, decrypted. nil when that chunk is not here yet.
    func plain(_ ticket: DropTicket, index: UInt64) throws -> Data? {
        guard let sealed = sealedChunk(ticket.file.blob, index: index) else { return nil }
        return try openFileChunk(file: ticket.file, index: index, sealed: sealed)
    }

    // MARK: what the devices tell each other

    /// The `drops` message: the whole drops here, and the gone list.
    func told(ownKey: Data, with: String = "") -> JSON {
        let have = all().filter { $0.have && $0.with == with }.suffix(Self.toldLimit).map { d -> JSON in
            ["id": d.id, "size": d.size, "at": d.at, "tickets": d.tickets]
        }
        return ["t": "drops", "key": Wire.b64(ownKey), "have": Array(have), "gone": gone(with: with)]
    }

    /// Takes in another device's `drops`: its gone ids, and the drops it
    /// has that carry a ticket for this device. Returns the ids it has
    /// that this device keeps (its own included), and whether anything
    /// changed here.
    func take(_ m: JSON, ownKey: Data, with: String = "") -> (theirs: Set<String>, changed: Bool) {
        var changed = finished(((m["gone"] as? [Any]) ?? []).compactMap { $0 as? String }, with: with)
        let mine = SharedContainer.keyId(ownKey)
        let goneNow = Set(gone())
        var theirs: Set<String> = []
        for e in ((m["have"] as? [Any]) ?? []).prefix(Self.toldLimit) {
            guard let e = e as? JSON, let id = e["id"] as? String, isFileBlobId(id: id), !goneNow.contains(id),
                  let size = (e["size"] as? NSNumber)?.uint64Value, size <= maxChunkedFileSize() else { continue }
            if let d = get(id) {
                // One between this device and someone else is not theirs to give.
                if d.with == with { theirs.insert(id) }
                continue
            }
            guard let ticket = (e["tickets"] as? JSON)?[mine] as? String, ticket.count <= Self.ticketMax,
                  Data(base64Encoded: ticket) != nil else { continue }
            let d = DropFile(id: id, size: size, at: (e["at"] as? NSNumber)?.uint64Value ?? 0, mine: false,
                             tickets: [mine: ticket], have: false, with: with)
            guard (try? Self.lock.withLock({ try put(d) })) != nil else { continue }
            theirs.insert(id)
            changed = true
        }
        return (theirs, changed)
    }
}
