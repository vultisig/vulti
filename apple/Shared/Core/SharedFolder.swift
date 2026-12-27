// Other accounts on the owner's Mac (docs/APP-PROTOCOL.md "Mac accounts:
// the shared folder"): everything goes through /Users/Shared/Vulti, which
// any account can write. So who owns a file is the only thing trusted
// about it: a file is used only if it is a regular file (not a link), at
// most 1 MiB, and owned by the account it must come from. Only a shared
// file's blob may be larger: at most `maxBlobSize()`.
//
//   people/<uid>.json             card, owned by <uid>
//   shares/<uid>/<mark>.bin       package for account <uid>, owned by the owner
//   shares/<uid>/<mark>.removed   empty: <uid> was removed, owned by the owner
//   shares/<uid>/<mark>.seen      {"v":1,"seq","at"}: what <uid> took, owned by <uid>
//   shares/<uid>/<mark>.blobs/<blob id>   a shared file's blob, owned by the owner
//   inbox/<mark>/<random>.bin     one save, owned by a member account
import CryptoKit
import Darwin
import Foundation

/// Who owns a file. The system's answer (`lstat`/`fstat`) in the apps; a
/// test stands in other accounts, since everything it writes is its own.
protocol FileOwners: Sendable {
    /// The owner of `url`, given what the system reports for it.
    func owner(of url: URL, reported: UInt32) -> UInt32
    /// This account (`uid`) just created or replaced `url`.
    func created(_ url: URL, by uid: UInt32)
}

struct SystemOwners: FileOwners {
    func owner(of url: URL, reported: UInt32) -> UInt32 { reported }
    func created(_ url: URL, by uid: UInt32) {}
}

struct SharedFolder: Sendable {
    static let maxFile = 1 << 20
    static let defaultRoot = URL(fileURLWithPath: "/Users/Shared/Vulti", isDirectory: true)

    let root: URL
    /// This account's user id.
    let uid: UInt32
    let owners: FileOwners
    /// An account's full name, from the system (never from a file).
    let accountName: @Sendable (UInt32) -> String?

    init(root: URL = SharedFolder.defaultRoot, uid: UInt32 = getuid(), owners: FileOwners = SystemOwners(),
         accountName: @escaping @Sendable (UInt32) -> String? = { SharedFolder.systemName($0) }) {
        self.root = root
        self.uid = uid
        self.owners = owners
        self.accountName = accountName
    }

    /// The account's full name, or its short name.
    static func systemName(_ uid: UInt32) -> String? {
        guard let pw = getpwuid(uid) else { return nil }
        if let g = pw.pointee.pw_gecos, let full = String(validatingUTF8: g)?.split(separator: ",").first,
           !full.trimmingCharacters(in: .whitespaces).isEmpty {
            return String(full)
        }
        return pw.pointee.pw_name.flatMap { String(validatingUTF8: $0) }
    }

    var people: URL { root.appendingPathComponent("people", isDirectory: true) }
    func shares(_ uid: UInt32) -> URL { root.appendingPathComponent("shares/\(uid)", isDirectory: true) }
    func inbox(_ mark: String) -> URL { root.appendingPathComponent("inbox/\(mark)", isDirectory: true) }
    func card(_ uid: UInt32) -> URL { people.appendingPathComponent("\(uid).json") }
    func package(_ uid: UInt32, _ mark: String) -> URL { shares(uid).appendingPathComponent("\(mark).bin") }
    func removedFile(_ uid: UInt32, _ mark: String) -> URL { shares(uid).appendingPathComponent("\(mark).removed") }
    func seenFile(_ uid: UInt32, _ mark: String) -> URL { shares(uid).appendingPathComponent("\(mark).seen") }
    func blobsDir(_ uid: UInt32, _ mark: String) -> URL { shares(uid).appendingPathComponent("\(mark).blobs", isDirectory: true) }

    static func isMark(_ s: String) -> Bool { s.count == 16 && s.allSatisfy { "0123456789abcdef".contains($0) } }

    // MARK: reading

    /// A file's owner and bytes, if it is a regular file (not a link) of at
    /// most `max` bytes (1 MiB for everything but a blob). The checks are
    /// made on the opened file, so it cannot be swapped in between.
    func readAny(_ url: URL, max: Int = SharedFolder.maxFile) -> (owner: UInt32, data: Data)? {
        let fd = open(url.path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC)
        guard fd >= 0 else { return nil }
        defer { close(fd) }
        var st = stat()
        guard fstat(fd, &st) == 0, (st.st_mode & S_IFMT) == S_IFREG,
              st.st_size >= 0, st.st_size <= max else { return nil }
        var data = Data()
        var buf = [UInt8](repeating: 0, count: 65536)
        while true {
            let n = Darwin.read(fd, &buf, buf.count)
            if n < 0 { return nil }
            if n == 0 { break }
            data.append(buf, count: n)
            if data.count > max { return nil }
        }
        return (owners.owner(of: url, reported: st.st_uid), data)
    }

    /// The bytes of `url` if it may be used as coming from account `from`.
    func read(_ url: URL, from: UInt32, max: Int = SharedFolder.maxFile) -> Data? {
        guard let r = readAny(url, max: max), r.owner == from else { return nil }
        return r.data
    }

    /// `url` is a regular file (not a link) of at most `max` bytes that
    /// `from` owns, by what `lstat` says: nothing is read.
    private func isFile(_ url: URL, from: UInt32, max: Int) -> Bool {
        var st = stat()
        return lstat(url.path, &st) == 0 && (st.st_mode & S_IFMT) == S_IFREG && st.st_size >= 0 && st.st_size <= max
            && owners.owner(of: url, reported: st.st_uid) == from
    }

    /// `dir` and every folder on the way to it from the root are real
    /// folders, none a link: only then is a folder's whole content ours to
    /// list and delete.
    private func isRealDir(_ dir: URL) -> Bool {
        let rel = dir.standardizedFileURL.path.dropFirst(root.standardizedFileURL.path.count)
        var at = root
        for p in [nil] + rel.split(separator: "/").map(Optional.some) {
            if let p { at = at.appendingPathComponent(String(p), isDirectory: true) }
            var st = stat()
            guard lstat(at.path, &st) == 0, (st.st_mode & S_IFMT) == S_IFDIR else { return false }
        }
        return true
    }

    /// A blob file may be this long.
    static var maxBlob: Int { Int(maxBlobSize()) }

    private func names(_ dir: URL) -> [String] {
        (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
    }

    // MARK: writing

    /// Creates the folders down to `dir` (each 0777, set after creating it).
    /// Refuses anything on the way that is not a real folder, a link to one
    /// included.
    private func makeDirs(_ dir: URL) throws {
        let rel = dir.standardizedFileURL.path.dropFirst(root.standardizedFileURL.path.count)
        var paths = [root]
        var at = root
        for part in rel.split(separator: "/") {
            at = at.appendingPathComponent(String(part), isDirectory: true)
            paths.append(at)
        }
        let parent = root.deletingLastPathComponent()
        if !FileManager.default.fileExists(atPath: parent.path) {
            try FileManager.default.createDirectory(at: parent, withIntermediateDirectories: true)
        }
        for p in paths {
            var st = stat()
            if lstat(p.path, &st) == 0 {
                guard (st.st_mode & S_IFMT) == S_IFDIR else { throw StorageError(message: "Not a folder: \(p.path)") }
                continue
            }
            let made = mkdir(p.path, 0o777) == 0
            if !made && errno != EEXIST { throw StorageError(message: "Cannot create \(p.path)") }
            if lstat(p.path, &st) != 0 || (st.st_mode & S_IFMT) != S_IFDIR { throw StorageError(message: "Not a folder: \(p.path)") }
            // Ours if our mkdir made it (the umask took bits off); one another
            // account made in the meantime is left as it is.
            if made { chmod(p.path, 0o777); owners.created(p, by: uid) }
        }
    }

    /// Writes `data` as `url` (mode 0644, no data protection): a new file
    /// next to it, then renamed over it.
    func write(_ data: Data, to url: URL) throws {
        let dir = url.deletingLastPathComponent()
        try makeDirs(dir)
        let tmp = dir.appendingPathComponent(".\(url.lastPathComponent).\(Wire.hex(Wire.random(8))).tmp")
        let fd = open(tmp.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o644)
        guard fd >= 0 else { throw StorageError(message: "Cannot write \(url.lastPathComponent)") }
        let ok = data.withUnsafeBytes { raw -> Bool in
            var off = 0
            while off < raw.count {
                let n = Darwin.write(fd, raw.baseAddress! + off, raw.count - off)
                if n <= 0 { return false }
                off += n
            }
            return true
        }
        fchmod(fd, 0o644)
        close(fd)
        guard ok, rename(tmp.path, url.path) == 0 else {
            unlink(tmp.path)
            throw StorageError(message: "Cannot write \(url.lastPathComponent)")
        }
        owners.created(url, by: uid)
    }

    /// Removes a file; a save's notes go with it.
    func remove(_ url: URL) {
        unlink(url.path)
        if url.pathExtension == "bin" { unlink(url.deletingPathExtension().appendingPathExtension("notes").path) }
    }

    // MARK: cards

    struct Card: Equatable, Sendable, Identifiable {
        let uid: UInt32
        let name: String
        /// The account's device key, public half (X9.63).
        let key: Data
        var id: UInt32 { uid }
    }

    /// This account's card, written at launch while it has no vault of its
    /// own (rewritten only when it changed).
    func writeCard(name: String, key: Data) throws {
        let j: JSON = ["v": 1, "uid": uid, "name": name, "key": Wire.b64(key)]
        if let have = read(card(uid), from: uid), let old = try? Wire.parse(have),
           old["name"] as? String == name, old["key"] as? String == Wire.b64(key),
           (old["uid"] as? NSNumber)?.uint32Value == uid { return }
        try write(try Wire.json(j), to: card(uid))
    }

    /// Every other account's valid card, under the name the system has for
    /// the account: the one written in the card is that account's own word.
    /// An account the system doesn't know (a deleted one) is left out.
    func cards() -> [Card] {
        names(people).compactMap { file -> Card? in
            guard file.hasSuffix(".json"), let id = UInt32(file.dropLast(5)), String(id) + ".json" == file,
                  id != uid, let d = read(card(id), from: id), let j = try? Wire.parse(d),
                  (j["v"] as? NSNumber)?.intValue == 1, (j["uid"] as? NSNumber)?.uint32Value == id,
                  let name = accountName(id).flatMap(DeviceNames.clean),
                  let key = try? j.bytes("key"), ShareOps.isDeviceKey(key) else { return nil }
            return Card(uid: id, name: name, key: key)
        }
        .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    // MARK: owner

    /// The package for account `member`; any `.removed` there goes.
    func writePackage(_ sealed: Data, member: UInt32, mark: String) throws {
        try write(sealed, to: package(member, mark))
        clearRemoved(member: member, mark: mark)
    }

    func clearRemoved(member: UInt32, mark: String) {
        let r = removedFile(member, mark)
        if read(r, from: uid) != nil { remove(r) }
    }

    /// Brings `shares/<member>/<mark>.blobs/` in line with `ids` (the
    /// vault's `sharedBlobs`), before the package is written: each of them
    /// this device holds (`blob`) and that is not there yet is written, and
    /// every other file there goes. One this device does not hold yet is
    /// written at a later call.
    func keepBlobs(_ ids: [String], member: UInt32, mark: String, blob: (String) -> Data?) {
        let dir = blobsDir(member, mark)
        let want = Set(ids.filter { isFileBlobId(id: $0) })
        if isRealDir(dir) {
            for name in names(dir) where !want.contains(name) { unlink(dir.appendingPathComponent(name).path) }
            if want.isEmpty { rmdir(dir.path) }
        }
        for id in want.sorted() {
            let url = dir.appendingPathComponent(id)
            // A file of this account's under that name is the blob: it is named by its hash.
            if isFile(url, from: uid, max: Self.maxBlob) { continue }
            guard let data = blob(id), !data.isEmpty, data.count <= Self.maxBlob else { continue }
            do { try write(data, to: url) } catch { Log.net("share: blob: \(error)") }
        }
    }

    /// The whole `<mark>.blobs/` of `member` goes.
    private func removeBlobs(_ member: UInt32, mark: String) {
        let dir = blobsDir(member, mark)
        guard isRealDir(dir) else { return }
        for name in names(dir) { unlink(dir.appendingPathComponent(name).path) }
        rmdir(dir.path)
    }

    /// `member` was removed: its package and its blobs go and the
    /// `.removed` file says so.
    func removeMember(_ member: UInt32, mark: String) {
        let p = package(member, mark)
        if read(p, from: uid) != nil { remove(p) }
        removeBlobs(member, mark: mark)
        do { try write(Data(), to: removedFile(member, mark)) } catch { Log.net("share: \(error)") }
    }

    /// This account wrote a package of `mark` for `member`.
    func hasPackage(member: UInt32, mark: String) -> Bool { read(package(member, mark), from: uid) != nil }

    /// What `member` says it took: its `.seen` (`seq`, `at`), if the file is its own.
    func seen(member: UInt32, mark: String) -> (seq: UInt64, at: UInt64)? {
        guard let d = read(seenFile(member, mark), from: member), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1,
              let seq = j["seq"] as? NSNumber, let at = j["at"] as? NSNumber,
              seq.int64Value >= 0, at.int64Value >= 0 else { return nil }
        return (seq.uint64Value, at.uint64Value)
    }

    /// Accounts this account has a package of `mark` for.
    func packaged(mark: String) -> [UInt32] {
        names(root.appendingPathComponent("shares", isDirectory: true)).compactMap { name -> UInt32? in
            guard let id = UInt32(name), String(id) == name, read(package(id, mark), from: uid) != nil else { return nil }
            return id
        }
    }

    /// The saves in `inbox/<mark>/` owned by one of `members`.
    func inbox(mark: String, from members: Set<UInt32>) -> [(url: URL, save: Data, owner: UInt32)] {
        let dir = inbox(mark)
        return names(dir).filter { $0.hasSuffix(".bin") && !$0.hasPrefix(".") }.sorted().compactMap { name in
            let url = dir.appendingPathComponent(name)
            guard let r = readAny(url), members.contains(r.owner), !r.data.isEmpty,
                  r.data.count <= ShareOps.maxSave else { return nil }
            return (url, r.data, r.owner)
        }
    }

    // MARK: member account

    /// A package in `shares/<own uid>/` from another account.
    struct Offer: Equatable, Sendable, Identifiable {
        /// The account that owns the file.
        let owner: UInt32
        /// That account's name, from the system.
        let ownerName: String
        let mark: String
        var id: String { "\(owner)/\(mark)" }
    }

    func offers() -> [Offer] {
        names(shares(uid)).compactMap { name -> Offer? in
            guard name.hasSuffix(".bin") else { return nil }
            let mark = String(name.dropLast(4))
            guard Self.isMark(mark), let r = readAny(package(uid, mark)), r.owner != uid, !r.data.isEmpty
            else { return nil }
            return Offer(owner: r.owner, ownerName: accountName(r.owner) ?? "Another account", mark: mark)
        }
    }

    /// The package from `owner`, if there is one that counts.
    func package(mark: String, owner: UInt32) -> Data? { read(package(uid, mark), from: owner) }

    /// A shared file's blob, read in place: it counts only if it is a
    /// regular file (not a link) owned by `owner`, at most `maxBlobSize()`
    /// long, and its hash is its name. (That the package names it is the
    /// caller's: `id` comes from a file in the package last accepted.)
    func blob(_ id: String, mark: String, owner: UInt32) -> Data? {
        guard isFileBlobId(id: id), Self.isMark(mark),
              let data = read(blobsDir(uid, mark).appendingPathComponent(id), from: owner, max: Self.maxBlob),
              fileBlobId(blob: data) == id else { return nil }
        return data
    }

    /// There is a file that may be that blob (nothing is read or hashed).
    func hasBlob(_ id: String, mark: String, owner: UInt32) -> Bool {
        isFileBlobId(id: id) && Self.isMark(mark)
            && isFile(blobsDir(uid, mark).appendingPathComponent(id), from: owner, max: Self.maxBlob)
    }

    /// The owner removed this account.
    func isRemoved(mark: String, owner: UInt32) -> Bool { read(removedFile(uid, mark), from: owner) != nil }

    /// Every time this account accepts a package: which one, and when.
    func writeSeen(mark: String, seq: UInt64, at: UInt64 = VaultOps.now()) throws {
        guard Self.isMark(mark) else { throw StorageError(message: "Bad vault mark") }
        try write(try Wire.json(["v": 1, "seq": seq, "at": at]), to: seenFile(uid, mark))
    }

    /// One save for the owner, in `inbox/<mark>/`, with the notes sealed
    /// to the owner's devices beside it (`<same name>.notes`, written first:
    /// `{"<key id>":"<b64 note>"}`), when it has any.
    func deliver(_ save: Data, mark: String, notes: [String: String] = [:]) throws {
        guard Self.isMark(mark) else { throw StorageError(message: "Bad vault mark") }
        let name = Wire.hex(Wire.random(16))
        if !notes.isEmpty { try write(try Wire.json(notes), to: inbox(mark).appendingPathComponent("\(name).notes")) }
        try write(save, to: inbox(mark).appendingPathComponent("\(name).bin"))
    }
}

/// A Mac account that is a member (or may become one): the folder side of
/// docs/APP-PROTOCOL.md "Member account (Mac)".
final class MacMember: @unchecked Sendable {
    let folder: SharedFolder
    /// This account's main vault's files; what it is given is in `member`.
    let main: SharedContainer
    var member: SharedContainer { main.member }
    private let lock = NSLock()
    /// SHA-256 of the package last opened, so the next Get opens it again
    /// only when it changed.
    private var seen: Data?

    /// This device's `member/blobs/`. An account the owner shares with
    /// through the folder reads the blobs in place and keeps none there;
    /// what a phone-kind membership left there still goes when it leaves.
    let blobs: BlobStore?

    init(folder: SharedFolder, main: SharedContainer, blobs: BlobStore? = nil) {
        self.folder = folder
        self.main = main
        self.blobs = blobs
    }

    /// At launch and when the app comes to the front: the card, so the
    /// Mac's other accounts can share with this one.
    func publishCard(name: String, key: Data) {
        do { try folder.writeCard(name: name, key: key) } catch { Log.net("share: card: \(error)") }
    }

    /// What may be offered: only while not a member, and never this
    /// account's own vault.
    func offers() -> [SharedFolder.Offer] {
        guard member.membership() == nil else { return [] }
        // Nor the vault of this device's other home.
        let own = main.heldMarks
        return folder.offers().filter { !own.contains($0.mark) }
    }

    /// Use: under one approval, open the package and accept it, pinning the
    /// file's owner.
    func use(_ offer: SharedFolder.Offer, key: DeviceKeyProvider, ownKey: Data, quick: QuickTier,
             grant: AuthGrant) async throws -> Membership {
        guard member.membership() == nil else { throw ShareError.removed }
        guard let sealed = folder.package(mark: offer.mark, owner: offer.owner) else { throw ShareError.removed }
        let p = try openSharePackage(key: key, ownKey: ownKey, sealed: sealed)
        guard ShareOps.mark(p.vault) == offer.mark,
              let a = try MemberOps.check(p, sealed: sealed, current: nil, ownKey: ownKey, owner: offer.owner) else {
            throw ProtocolError.mismatch("share package")
        }
        if main.heldHere(p.vault) { throw ShareError.ownVault }
        try await MemberOps.accept(a, member: member, quick: quick, grant: grant, blobs: blobs)
        lock.withLock { seen = Data(SHA256.hash(data: sealed)) }
        noteSeen(a.membership)
        return a.membership
    }

    /// A `.removed` file from the owner: the account leaves. True if it did.
    func leaveIfRemoved() -> Bool {
        guard let m = member.membership(), let owner = m.owner, folder.isRemoved(mark: m.mark, owner: owner) else { return false }
        leave()
        return true
    }

    func leave() {
        member.leave(blobs: blobs)
        lock.withLock { seen = nil }
    }

    /// For a Get: the owner's package, if it changed since it was last
    /// opened, is opened under the Get's check (`key`) and replaces the
    /// quick store before the lookup. A missing package changes nothing.
    func refresh(key: DeviceKeyProvider) throws -> QuickRefresh? {
        guard let m = member.membership(), let owner = m.owner,
              let sealed = folder.package(mark: m.mark, owner: owner) else { return nil }
        let hash = Data(SHA256.hash(data: sealed))
        if lock.withLock({ seen == hash }) { return nil }
        let p = try openSharePackage(key: key, ownKey: m.key, sealed: sealed)
        guard ShareOps.mark(p.vault) == m.mark, let a = try MemberOps.check(p, sealed: sealed, current: m, ownKey: m.key, owner: owner) else {
            lock.withLock { seen = hash }
            return nil
        }
        let member = self.member, blobs = self.blobs
        return QuickRefresh(entries: a.entries) { [weak self] in
            try MemberOps.commit(a, member: member, blobs: blobs)
            self?.lock.withLock { self?.seen = hash }
            self?.noteSeen(a.membership)
        }
    }

    /// The `.seen` file the owner reads to say this account is up to date.
    private func noteSeen(_ m: Membership) {
        do { try folder.writeSeen(mark: m.mark, seq: m.seq) } catch { Log.net("share: seen: \(error)") }
    }

    /// Every Add also goes to `inbox/<mark>/`; once there it has been
    /// delivered and leaves this account's own inbox. Returns how many.
    @discardableResult func deliver() -> Int {
        guard let m = member.membership(), m.owner != nil else { return 0 }
        var sent: [URL] = []
        for item in member.queuedSaves(limit: Int.max) {
            do {
                try folder.deliver(item.save, mark: m.mark, notes: member.peerNotes(of: item.url))
                sent.append(item.url)
            } catch {
                Log.net("share: deliver: \(error)")
                break
            }
        }
        member.removeItems(sent)
        return sent.count
    }
}
