// Locked devices carry each other's saves (docs/APP-PROTOCOL.md "Two
// locked devices"): an owner device that is locked hosts automatic sync
// too, and two locked devices of one vault swap their inboxes, so a save
// reaches the vault at whichever device next unlocks or next meets an
// unlocked one. Each keeps a copy, marked as carried in the clear beside the
// item (with its blob id), and the done list beside the main vault says
// which saves are known to be in the vault, so every copy goes in the end.
//
// Wire (inner messages of an automatic session):
//   device_hello  {"t":"device_hello","key":..,"seq":..,"saves":[b64 item],"blobs":[id or ""],"notes":[{key id: b64 note}],"done":[hash],"keys":[b64 key],"name":"<own name>"}
//   inbox         {"t":"inbox","saves":[b64 item],"blobs":[id or ""],"notes":[{key id: b64 note}],"members":[member id or ""],"ids":[id or ""],"done":[hash],"keys":[b64 key],"name":"<own name>"}
//   (device_hello carries "members" beside "saves" too: a member's save, carried for it.)
//   ("ids" beside "saves", in both: a login save's id in the vault, `acceptedSaveId`, as the device
//   that made it said; a device carrying a copy cannot open it to work it out.)
//   blob_want / blob / blob_none as on a link ("Blobs over the link").
import CryptoKit
import Foundation
import Network

// MARK: - storage beside the inbox

/// What the sidecar of an inbox item says, in the clear: the blob of a
/// file save, and whether the item is a copy of another device's save.
/// `<uuid>.meta`: {"blob":"<blob id>","carried":true,"member":"<member id>"} (fields left out when empty / false).
/// `member`: a member's save a locked device of the vault keeps for it
/// (docs/APP-PROTOCOL.md "A member, while locked"); it joins the vault only
/// through an unlocked device's member checks.
/// What a locked device of the vault last saw, as it or a device that met
/// it tells an unlocked one: its quick key, when it last saved the main
/// vault, and the ids of its own locked saves since (SPEC.md 6.26).
struct RelayAsk: Equatable, Sendable {
    /// The most ids an ask carries of the saves the device holds: the newest.
    static let mineKept = SharedContainer.mineKept
    static let limit = 8

    var key: Data
    var seen: UInt64
    var mine: [String]
    /// What it had when it last saved the vault (`NewsTag`): a tag for each
    /// entry and pending save changed after `from`. A change after `from`
    /// with no tag here is new to it, whenever it was made. `from` 0: not
    /// said, and what is new is what changed after `seen`.
    var have: [String] = []
    var from: UInt64 = 0

    init?(key: Data, seen: UInt64, mine: [String], have: [String] = [], from: UInt64 = 0) {
        guard ShareOps.isDeviceKey(key), seen > 0 else { return nil }
        self.key = key
        self.seen = seen
        self.mine = Array(mine.filter { !$0.isEmpty && $0.count <= 128 }.suffix(Self.mineKept))
        if from > 0, from <= seen {
            self.from = from
            self.have = Array(have.filter(NewsTag.isTag).prefix(NewsTag.kept))
        }
    }

    /// `seen`, `mine` and, when said, `have` and `from`: beside a key in an ask, or in a hello.
    var said: JSON {
        var j: JSON = ["seen": Int(seen), "mine": mine]
        if from > 0 { j["have"] = have; j["from"] = Int(from) }
        return j
    }

    var json: JSON { said.merging(["key": Wire.b64(key)]) { a, _ in a } }

    /// `said`, read back with the key it came with.
    static func said(_ j: JSON, key: Data) -> RelayAsk? {
        guard let seen = (j["seen"] as? NSNumber)?.uint64Value else { return nil }
        return RelayAsk(key: key, seen: seen, mine: ((j["mine"] as? [Any]) ?? []).compactMap { $0 as? String },
                        have: ((j["have"] as? [Any]) ?? []).compactMap { $0 as? String },
                        from: (j["from"] as? NSNumber)?.uint64Value ?? 0)
    }

    static func parse(_ any: Any?) -> [RelayAsk] {
        ((any as? [Any]) ?? []).prefix(limit).compactMap { a -> RelayAsk? in
            guard let j = a as? JSON, let k = (j["key"] as? String).flatMap({ Data(base64Encoded: $0) }) else { return nil }
            return said(j, key: k)
        }
    }

    /// Is this entry new to the device: changed after what it said it had, and not its own.
    func isNew(_ e: Entry, mine: Set<String>) -> Bool {
        guard e.isLive, !mine.contains(e.id) else { return false }
        return from > 0 ? e.updatedAt > from && !have.contains(NewsTag.of(e)) : e.updatedAt > seen
    }

    /// The same for a save waiting for review.
    func isNew(_ p: PendingSave, mine: Set<String>) -> Bool {
        guard !mine.contains(p.record) else { return false }
        return from > 0 ? p.savedAt > from && !have.contains(NewsTag.of(p)) : p.savedAt > seen
    }
}

/// What a device has, said without saying what it is (SPEC.md 6.26): eight
/// hex characters for each entry as it stands (its id and when it last
/// changed) and each save waiting for review. A device says the tags of
/// what it had when it last saved its vault; a change with no tag there is
/// new to it, even one made before then that reached the vault later.
enum NewsTag {
    /// The most tags said: the newest changes.
    static let kept = 512
    /// How far back they go when there are fewer.
    static let reach: UInt64 = 30 * 86_400

    static func isTag(_ s: String) -> Bool { s.utf8.count == 8 && s.utf8.allSatisfy { ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) } }

    private static func tag(_ s: String) -> String { String(Wire.hex(Data(SHA256.hash(data: Data(s.utf8)))).prefix(8)) }
    static func of(_ e: Entry) -> String { tag("\(e.id):\(e.updatedAt)") }
    static func of(_ p: PendingSave) -> String { tag("p:\(p.record)") }

    /// The tags of what `c` holds that changed in the last `reach`, at most
    /// `kept` (the newest), and the time they go back to: everything `c`
    /// holds that changed after it has a tag.
    static func have(_ c: VaultContents, now: UInt64) -> (tags: [String], from: UInt64) {
        let since = max(1, now > reach ? now - reach : 1)
        var all = c.entries.filter { $0.isLive && $0.updatedAt > since }.map { (at: $0.updatedAt, tag: of($0)) }
        all += c.pending.filter { $0.savedAt > since }.map { (at: $0.savedAt, tag: of($0)) }
        all.sort { $0.at > $1.at }
        guard all.count > kept else { return (all.map(\.tag), since) }
        // Too many: back to the oldest kept, and nothing at that very second is claimed.
        let from = all[kept - 1].at
        return (all.filter { $0.at > from }.map(\.tag), from)
    }
}

/// A login used on a locked device, told to one of the vault's other
/// devices ("Uses told by a locked device"): the note sealed to that
/// device's quick key, and when. Passed between locked devices until it
/// reaches the one it is for, which lists it under "Used".
struct RelayUse: Equatable, Sendable {
    /// The key id of the device it is for.
    var to: String
    var at: UInt64
    /// `sealUnsyncedNote(its key, note)`, base64.
    var note: String

    /// The most held, the newest; and the most one device lists.
    static let kept = 64
    static let listed = 20

    var json: JSON { ["to": to, "at": Int(at), "note": note] }

    static func parse(_ any: Any?) -> [RelayUse] {
        ((any as? [Any]) ?? []).prefix(kept).compactMap { a -> RelayUse? in
            guard let j = a as? JSON, let to = (j["to"] as? String)?.lowercased(), to.count == 16,
                  to.allSatisfy({ $0.isHexDigit }),
                  let at = (j["at"] as? NSNumber)?.uint64Value, at > 0,
                  let note = j["note"] as? String, note.count <= 4096, Data(base64Encoded: note) != nil else { return nil }
            return RelayUse(to: to, at: at, note: note)
        }
    }
}

/// What an unlocked device answers an ask with, carried to the device that
/// asked: its count and its list (as `news` and `changes` of a device
/// package), for the `seen` asked, made at `at` by the unlocked device's clock.
struct RelayList: Equatable, Sendable {
    /// The key id of the device it is for.
    var to: String
    var seen: UInt64
    var at: UInt64
    var news: Int
    /// Each `sealUnsyncedNote(its key, note)`, base64.
    var changes: [String]
    /// When each note's change or use happened, beside `changes`, and how
    /// many of them (the first `n`) are changes: so the device it is for
    /// can drop, with no key, what it has seen since `seen`. Empty from a
    /// device from before this.
    var ats: [UInt64] = []
    var n: Int = 0

    var json: JSON {
        var j: JSON = ["to": to, "seen": Int(seen), "at": Int(at), "news": news, "changes": changes]
        if !ats.isEmpty { j["ats"] = ats.map { Int($0) }; j["n"] = n }
        return j
    }

    /// The count and the notes for a device whose `seen` is now `s`: as
    /// they are when the list was made for it; with `ats`, one made for an
    /// earlier `seen` less what that device has seen since. Nil: not usable.
    func counted(for s: UInt64) -> (news: Int, notes: [String])? {
        if seen == s { return (news, changes) }
        guard seen < s else { return nil }
        // Nothing changed or was used since an earlier `seen`: nothing since `s` either.
        if news == 0, changes.isEmpty { return (0, []) }
        guard !ats.isEmpty, ats.count == changes.count else { return nil }
        let keep = ats.indices.filter { ats[$0] > s }
        return (keep.filter { $0 < n }.count, keep.map { changes[$0] })
    }

    static func parse(_ any: Any?) -> [RelayList] {
        ((any as? [Any]) ?? []).prefix(RelayAsk.limit).compactMap { a -> RelayList? in
            guard let j = a as? JSON, let to = (j["to"] as? String)?.lowercased(), to.count == 16,
                  to.allSatisfy({ $0.isHexDigit }),
                  let seen = (j["seen"] as? NSNumber)?.uint64Value, seen > 0,
                  let at = (j["at"] as? NSNumber)?.uint64Value,
                  let news = (j["news"] as? NSNumber)?.intValue else { return nil }
            let raw = ((j["changes"] as? [Any]) ?? []).prefix(SharedContainer.newsNotesKept)
            let changes = raw.compactMap { ($0 as? String).flatMap { $0.count <= 4096 ? $0 : nil } }
            var list = RelayList(to: to, seen: seen, at: at, news: min(max(news, 0), 1_000_000), changes: changes)
            // `ats` runs beside `changes`: only when every note was kept.
            let ats = ((j["ats"] as? [Any]) ?? []).compactMap { ($0 as? NSNumber)?.uint64Value }
            if !ats.isEmpty, ats.count == raw.count, changes.count == raw.count {
                list.ats = ats
                list.n = min(max((j["n"] as? NSNumber)?.intValue ?? 0, 0), changes.count)
            }
            return list
        }
    }
}

struct InboxMeta: Equatable, Sendable {
    var blob: String = ""
    var carried: Bool = false
    var member: String = ""
    /// A login save's id in the vault (`acceptedSaveId`), as the device that made it said; "" when not said.
    var id: String = ""

    /// 32 lowercase hex characters, as an entry id is.
    static func isAcceptedId(_ s: String) -> Bool {
        s.count == 32 && s.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
    }
}

/// One inbox item with what is kept beside it.
struct InboxEntry: Sendable {
    let url: URL
    /// As stored: the 8-byte vault mark, then the sealed entry.
    let item: Data
    let meta: InboxMeta
    let hash: String
}

extension SharedContainer {
    static let metaExtension = "meta"
    static let peerNotesExtension = "notes"
    /// At most this many peer keys are remembered, the oldest dropped.
    static let peerLimit = 8
    /// A save's peer notes: at most this many, each at most this long (b64).
    static let peerNotesLimit = 16
    static let peerNoteMax = 4096
    private static let peersLock = NSLock()
    /// One lock for each home's inbox, by its folder: "is this copy here
    /// already" and the write that follows are one step, whichever session
    /// brings the copy (`keepingCopies`). In this process only: the app
    /// alone keeps copies (the extensions add this device's own saves,
    /// each a new item, and never a copy of another device's).
    private static let copyLocksLock = NSLock()
    nonisolated(unsafe) private static var copyLocks: [String: NSRecursiveLock] = [:]

    /// Runs `body` with this home's inbox held against every other keeper
    /// of copies: read what is held and keep what is not inside one call.
    func keepingCopies<T>(_ body: () throws -> T) rethrows -> T {
        let key = inboxURL.standardizedFileURL.path
        let l: NSRecursiveLock = Self.copyLocksLock.withLock {
            if let l = Self.copyLocks[key] { return l }
            let l = NSRecursiveLock()
            Self.copyLocks[key] = l
            return l
        }
        l.lock()
        defer { l.unlock() }
        return try body()
    }
    /// The done list keeps at most this many hashes, the oldest dropped.
    static let doneLimit = 4096
    private static let doneLock = NSLock()

    /// The sidecar of an inbox item: the same name, another extension.
    static func metaURL(_ item: URL) -> URL { item.deletingPathExtension().appendingPathExtension(metaExtension) }

    /// The done list: hashes of saves known to be in the vault (never synced into it).
    ///   done.json   {"v":1,"done":["<hash>",...]}   oldest first
    var doneURL: URL { dir.appendingPathComponent("done.json") }

    /// An inbox item's name on every device: hex of the first 16 bytes of
    /// the SHA-256 of the item as stored (mark and sealed entry).
    static func itemHash(_ item: Data) -> String { Wire.hex(Data(SHA256.hash(data: item).prefix(16))) }

    static func isItemHash(_ s: String) -> Bool {
        s.count == 32 && s.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
    }

    /// The quick keys of the vault's other devices, learned from locked
    /// sessions, so a save's note can be sealed to them too.
    ///   peers.json  {"v":1,"keys":["<b64 X9.63>",...]}   oldest first
    var peersURL: URL { dir.appendingPathComponent("peers.json") }

    /// A quick key's name in `notes`: hex of the first 8 bytes of its SHA-256.
    static func keyId(_ key: Data) -> String { Wire.hex(Data(SHA256.hash(data: key).prefix(8))) }

    func peerKeys() -> [Data] {
        guard let d = try? Data(contentsOf: peersURL), let j = try? Wire.parse(d) else { return [] }
        return ((j["keys"] as? [Any]) ?? []).compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
            .filter(ShareOps.isDeviceKey)
    }

    /// Remembers other devices' quick keys (not `own`), newest last, at most
    /// `peerLimit`. Nothing without a main vault: they go with it.
    func rememberPeerKeys(_ keys: [Data], own: Data?) {
        let new = keys.filter { ShareOps.isDeviceKey($0) && $0 != own }
        guard !new.isEmpty, vaultBytes() != nil else { return }
        Self.peersLock.withLock {
            let had = peerKeys()
            var all = had.filter { !new.contains($0) }
            for k in new where !all.contains(k) { all.append(k) }
            if all.count > Self.peerLimit { all.removeFirst(all.count - Self.peerLimit) }
            guard all != had else { return }
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try Wire.json(["v": 1, "keys": all.map(Wire.b64)]).write(to: peersURL, options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch { Log.net("peer keys: \(error)") }
        }
    }

    /// Replaces the remembered keys: a member's are its owner's devices
    /// (`SharePackage.noteKeys`); none removes them.
    func setPeerKeys(_ keys: [Data]) {
        let keep = Array(keys.filter(ShareOps.isDeviceKey).prefix(Self.peerLimit))
        Self.peersLock.withLock {
            guard keep != peerKeys() else { return }
            if keep.isEmpty { try? FileManager.default.removeItem(at: peersURL); return }
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try Wire.json(["v": 1, "keys": keep.map(Wire.b64)]).write(to: peersURL, options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch { Log.net("peer keys: \(error)") }
        }
    }

    /// `keys` as `device_hello` and `inbox` send them: this device's, then the peers'.
    func knownKeys(own: Data?) -> [String] { ((own.map { [$0] } ?? []) + peerKeys().filter { $0 != own }).map(Wire.b64) }

    // MARK: what a locked device passes on for the others ("Changes by way of a locked device")

    /// Beside the main vault, going with it: what the vault's other locked
    /// devices last saw (their asks), and the lists an unlocked device
    /// sealed for them, carried until they meet.
    ///   relay.json  {"v":1,"asks":[{"key","seen","mine"}],"lists":[{"to","seen","at","news","changes"}]}
    var relayURL: URL { dir.appendingPathComponent("relay.json") }

    private func relayJSON() -> JSON {
        guard let d = try? Data(contentsOf: relayURL), let j = try? Wire.parse(d), (j["v"] as? NSNumber)?.intValue == 1 else { return [:] }
        return j
    }

    /// `uses` nil: as they are.
    private func writeRelay(asks: [RelayAsk], lists: [RelayList], uses: [RelayUse]? = nil) {
        let uses = uses ?? relayUses()
        if asks.isEmpty, lists.isEmpty, uses.isEmpty { try? FileManager.default.removeItem(at: relayURL); return }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            var j: JSON = ["v": 1, "asks": asks.map(\.json), "lists": lists.map(\.json)]
            if !uses.isEmpty { j["uses"] = uses.map(\.json) }
            let data = try Wire.json(j)
            if (try? Data(contentsOf: relayURL)) == data { return }
            try data.write(to: relayURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch { Log.net("relay: \(error)") }
    }

    /// The other locked devices' asks held, oldest first; never `own`'s.
    func relayAsks(own: Data?) -> [RelayAsk] { RelayAsk.parse(relayJSON()["asks"]).filter { $0.key != own } }

    /// The lists carried for other devices; never one for `own`.
    func relayLists(own: Data?) -> [RelayList] {
        let me = own.map(Self.keyId)
        return RelayList.parse(relayJSON()["lists"]).filter { $0.to != me }
    }

    /// Remembers other devices' asks. `direct`: said by the device itself,
    /// so it replaces what was held; else only a later `seen`, or the same
    /// with more of its own saves, does. A list for another `seen` of that
    /// device goes. Nothing without a main vault.
    func rememberAsks(_ new: [RelayAsk], direct: Bool, own: Data?) {
        let new = new.filter { $0.key != own }
        guard !new.isEmpty, vaultBytes() != nil else { return }
        Self.peersLock.withLock {
            var asks = relayAsks(own: own)
            for a in new {
                if let i = asks.firstIndex(where: { $0.key == a.key }) {
                    let had = asks[i]
                    // The same `seen` and more ids, or what it had where the one kept does not say.
                    guard direct || a.seen > had.seen
                        || (a.seen == had.seen && (a.mine.count > had.mine.count || (a.from > 0 && had.from == 0))) else { continue }
                    asks.remove(at: i)
                }
                asks.append(a)
            }
            if asks.count > Self.peerLimit { asks.removeFirst(asks.count - Self.peerLimit) }
            let seen = Dictionary(asks.map { (Self.keyId($0.key), $0.seen) }, uniquingKeysWith: { _, b in b })
            writeRelay(asks: asks, lists: relayLists(own: own).filter { l in seen[l.to].map { l.seen <= $0 } ?? true })
        }
    }

    /// Takes the lists a session brought. One for this device becomes its
    /// own (true is returned) when it is for its `seen` and newer than what
    /// it has; the others are carried, the newest of each device, when no
    /// ask held says another `seen`.
    @discardableResult func takeLists(_ new: [RelayList], own: Data?) -> Bool {
        guard !new.isEmpty, vaultBytes() != nil else { return false }
        let me = own.map(Self.keyId)
        var took = false
        let limit = VaultOps.now() + 3600
        Self.peersLock.withLock {
            let asks = relayAsks(own: own)
            let seen = Dictionary(asks.map { (Self.keyId($0.key), $0.seen) }, uniquingKeysWith: { _, b in b })
            var lists = relayLists(own: own)
            for l in new where l.at <= limit {
                if l.to == me {
                    guard let s = seenAndMine()?.seen, let c = l.counted(for: s) else { continue }
                    if takeNews(count: c.news, notes: c.notes.compactMap { Data(base64Encoded: $0) }, seen: s, at: l.at, direct: false) { took = true }
                    continue
                }
                // One made for a later `seen` than that device says it has: not for it.
                if let s = seen[l.to], l.seen > s { continue }
                if let i = lists.firstIndex(where: { $0.to == l.to }) {
                    guard l.at >= lists[i].at else { continue }
                    lists.remove(at: i)
                }
                lists.append(l)
            }
            if lists.count > Self.peerLimit { lists.removeFirst(lists.count - Self.peerLimit) }
            writeRelay(asks: asks, lists: lists)
        }
        return took
    }

    /// `asks`, `relay` and `uses` as `device_hello`, `device_more` and
    /// `inbox` send them, with what tells one sending from the next.
    func relayFields(own: Data?) -> (fields: JSON, sig: String) {
        let asks = relayAsks(own: own), lists = relayLists(own: own), uses = relayUses()
        var f: JSON = [:]
        if !asks.isEmpty { f["asks"] = asks.map(\.json) }
        if !lists.isEmpty { f["relay"] = lists.map(\.json) }
        if !uses.isEmpty { f["uses"] = uses.map(\.json) }
        let sig = asks.map { "\(Self.keyId($0.key)):\($0.seen):\($0.mine.count)" }.joined(separator: ",") + "|"
            + lists.map { "\($0.to):\($0.seen):\($0.at)" }.joined(separator: ",") + "|"
            + "\(uses.count):\(uses.last?.at ?? 0):\(uses.last?.note.suffix(8) ?? "")"
        return (f, sig)
    }

    // MARK: uses told by a locked device

    /// The uses held for the vault's other devices (made here while
    /// locked, or carried), oldest first.
    func relayUses() -> [RelayUse] { RelayUse.parse(relayJSON()["uses"]) }

    /// The uses the other devices told this one, sealed to its quick key:
    ///   news-uses.json  {"v":1,"uses":[{"at","note"}]}
    var newsUsesURL: URL { dir.appendingPathComponent("news-uses.json") }

    private func ownUses() -> [(at: UInt64, note: String)] {
        guard let d = try? Data(contentsOf: newsUsesURL), let j = try? Wire.parse(d), (j["v"] as? NSNumber)?.intValue == 1 else { return [] }
        return ((j["uses"] as? [Any]) ?? []).prefix(RelayUse.listed).compactMap { a in
            guard let u = a as? JSON, let at = (u["at"] as? NSNumber)?.uint64Value, let n = u["note"] as? String else { return nil }
            return (at, n)
        }
    }

    /// Logins used on the vault's other devices while they were locked,
    /// since this device last had the vault: notes sealed to its quick
    /// key, newest first. Needs no key to count.
    func newsUses() -> [Data] {
        guard let seen = seenAndMine()?.seen else { return [] }
        return ownUses().filter { $0.at > seen }.sorted { $0.at > $1.at }.compactMap { Data(base64Encoded: $0.note) }
    }

    /// Takes uses made here or brought by a session. One for this device
    /// (true is returned) is kept for its locked home when it is after its
    /// `seen`; the others are held for the device they are for. None dated
    /// more than an hour ahead, or older than the lists reach.
    @discardableResult func takeUses(_ new: [RelayUse], own: Data?) -> Bool {
        guard !new.isEmpty, vaultBytes() != nil else { return false }
        let me = own.map(Self.keyId)
        let now = VaultOps.now()
        let fresh = new.filter { $0.at <= now + 3600 && $0.at + NewsNotes.reach > now }
        var took = false
        Self.peersLock.withLock {
            let seen = seenAndMine()?.seen
            var mine = ownUses().filter { u in seen.map { u.at > $0 } ?? false }
            var held = relayUses().filter { $0.at + NewsNotes.reach > now && $0.to != me }
            let hadMine = mine.count, hadHeld = held
            for u in fresh {
                if u.to == me {
                    guard let seen, u.at > seen, !mine.contains(where: { $0.note == u.note }) else { continue }
                    mine.append((u.at, u.note))
                    took = true
                } else if !held.contains(u) {
                    held.append(u)
                }
            }
            if took || mine.count != hadMine {
                mine = Array(mine.sorted { $0.at < $1.at }.suffix(RelayUse.listed))
                do {
                    try Wire.json(["v": 1, "uses": mine.map { ["at": Int($0.at), "note": $0.note] as JSON }])
                        .write(to: newsUsesURL, options: [.atomic, .completeFileProtectionUnlessOpen])
                } catch { Log.net("uses: \(error)") }
            }
            held = Array(held.sorted { $0.at < $1.at }.suffix(RelayUse.kept))
            if held != hadHeld { writeRelay(asks: relayAsks(own: own), lists: relayLists(own: own), uses: held) }
        }
        return took
    }

    /// The notes of a save sealed to other devices' quick keys, by key id:
    /// the same name as the item, another extension.
    static func peerNotesURL(_ item: URL) -> URL { item.deletingPathExtension().appendingPathExtension(peerNotesExtension) }

    func peerNotes(of item: URL) -> [String: String] {
        guard let d = try? Data(contentsOf: Self.peerNotesURL(item)), let j = try? Wire.parse(d) else { return [:] }
        return Self.cleanPeerNotes(j)
    }

    /// Only key ids with a note of sane size, at most `peerNotesLimit`.
    static func cleanPeerNotes(_ any: Any?) -> [String: String] {
        guard let o = any as? [String: Any] else { return [:] }
        var out: [String: String] = [:]
        for (k, v) in o.sorted(by: { $0.key < $1.key }) {
            guard out.count < peerNotesLimit, k.count == 16, k.allSatisfy({ ("0"..."9").contains($0) || ("a"..."f").contains($0) }),
                  let s = v as? String, s.count <= peerNoteMax, Data(base64Encoded: s) != nil else { continue }
            out[k] = s
        }
        return out
    }

    func writePeerNotes(_ notes: [String: String], for item: URL) {
        guard !notes.isEmpty else { return }
        do {
            try Wire.json(notes).write(to: Self.peerNotesURL(item), options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch { Log.net("peer notes: \(error)") }
    }

    /// A locked save's note sealed to each remembered peer key.
    func sealForPeers(_ note: UnsyncedNote) -> [String: String] {
        var out: [String: String] = [:]
        for k in peerKeys() {
            guard let s = try? sealUnsyncedNote(deviceKey: k, note: note) else { continue }
            out[Self.keyId(k)] = Wire.b64(s)
        }
        return out
    }

    func meta(of item: URL) -> InboxMeta {
        guard let d = try? Data(contentsOf: Self.metaURL(item)), let j = try? Wire.parse(d) else { return InboxMeta() }
        let blob = j["blob"] as? String ?? ""
        let member = j["member"] as? String ?? ""
        let id = j["id"] as? String ?? ""
        return InboxMeta(blob: isFileBlobId(id: blob) ? blob : "", carried: j["carried"] as? Bool == true,
                         member: KeptMember.isMemberId(member) ? member : "", id: InboxMeta.isAcceptedId(id) ? id : "")
    }

    func writeMeta(_ m: InboxMeta, for item: URL) {
        var j: JSON = [:]
        if !m.blob.isEmpty { j["blob"] = m.blob }
        if m.carried { j["carried"] = true }
        if !m.member.isEmpty { j["member"] = m.member }
        if !m.id.isEmpty { j["id"] = m.id }
        guard !j.isEmpty else { return }
        do {
            try Wire.json(j).write(to: Self.metaURL(item), options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch { Log.net("inbox meta: \(error)") }
    }

    func doneList() -> [String] {
        guard let d = try? Data(contentsOf: doneURL), let j = try? Wire.parse(d) else { return [] }
        return ((j["done"] as? [Any]) ?? []).compactMap { $0 as? String }.filter(Self.isItemHash)
    }

    /// Adds hashes to the done list (at most `doneLimit`, the oldest
    /// dropped). Nothing without a main vault: the list goes with it.
    func addDone(_ hashes: [String]) {
        let new = hashes.map { $0.lowercased() }.filter(Self.isItemHash)
        guard !new.isEmpty, vaultBytes() != nil else { return }
        Self.doneLock.withLock {
            var all = doneList()
            var have = Set(all)
            for h in new where have.insert(h).inserted { all.append(h) }
            if all.count > Self.doneLimit { all.removeFirst(all.count - Self.doneLimit) }
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try Wire.json(["v": 1, "done": all]).write(to: doneURL, options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch { Log.net("done list: \(error)") }
        }
    }

    /// The inbox items for the main vault, oldest first, with their
    /// sidecars and hashes (at most `limit`).
    func inboxEntries(limit: Int = ShareOps.maxSaves) -> [InboxEntry] {
        inboxItems(limit: limit).map { InboxEntry(url: $0.url, item: $0.item, meta: meta(of: $0.url), hash: Self.itemHash($0.item)) }
    }

    /// Deletes the inbox items whose hash is on the done list. Returns how many.
    @discardableResult func dropDone() -> Int {
        let done = Set(doneList())
        guard !done.isEmpty else { return 0 }
        let gone = inboxEntries(limit: Int.max).filter { done.contains($0.hash) }.map(\.url)
        removeItems(gone)
        return gone.count
    }

    /// Keeps a copy of another locked device's save, unless it is not for
    /// the main vault, is already here (by hash) or on the done list. With
    /// it: its blob id and "carried" in the clear, and its note: the one the
    /// saving device sealed to this device's quick key when `notes` has it,
    /// else `UnsyncedNote(site: <from>, kind: "carried")` sealed to it here.
    /// `notes` is kept beside it too, for the next device. `member`: the
    /// member whose save it is ("" for the vault's own devices). True: kept.
    @discardableResult
    func keepCopy(_ item: Data, blob: String, from name: String, noteKey: Data?, notes: [String: String] = [:],
                  held: Set<String>, member: String = "", id: String = "") -> Bool {
        tryKeepCopy(item, blob: blob, from: name, noteKey: noteKey, notes: notes, held: held, member: member, id: id) == .kept
    }

    /// What became of a copy offered here: kept, not wanted (held, done, or
    /// not for this vault), or wanted and not written (the storage refused).
    enum CopyKept { case kept, skipped, failed }

    /// `id`: a login save's id in the vault, as the device that made it said (`acceptedSaveId`).
    func tryKeepCopy(_ item: Data, blob: String, from name: String, noteKey: Data?, notes: [String: String] = [:],
                     held: Set<String>, member: String = "", id: String = "") -> CopyKept {
        guard let bytes = vaultBytes() else { return .skipped }
        let prefix = Self.inboxMark(bytes)
        guard item.count > prefix.count, item.prefix(prefix.count) == prefix,
              item.count - prefix.count <= ShareOps.maxSave else { return .skipped }
        let hash = Self.itemHash(item)
        guard !held.contains(hash), !doneList().contains(hash) else { return .skipped }
        return keepingCopies { writeCopy(item, prefix: prefix, blob: blob, from: name, noteKey: noteKey, notes: notes, member: member, id: id) }
    }

    /// The write of `tryKeepCopy`, under the inbox's lock.
    private func writeCopy(_ item: Data, prefix: Data, blob: String, from name: String, noteKey: Data?, notes: [String: String],
                           member: String, id: String) -> CopyKept {
        do {
            try FileManager.default.createDirectory(at: inboxURL, withIntermediateDirectories: true)
            let url = inboxURL.appendingPathComponent("\(UUID().uuidString).bin")
            try item.write(to: url, options: [.atomic, .completeFileProtectionUnlessOpen])
            let member = KeptMember.isMemberId(member) ? member : ""
            // A member's save has no file of its own here.
            let blob = member.isEmpty && isFileBlobId(id: blob) ? blob : ""
            let id = InboxMeta.isAcceptedId(id) ? id : ""
            writeMeta(InboxMeta(blob: blob, carried: true, member: member, id: id), for: url)
            writePeerNotes(notes, for: url)
            // Held here, it shows as unsynced: never also among the changes from the
            // other devices once one of them has taken it in (SPEC.md 6.26).
            let save = Data(item.dropFirst(prefix.count))
            noteMine([acceptedEntryId(sealed: save), Self.recordId(save)] + (id.isEmpty ? [] : [id]))
            if let noteKey, let mine = notes[Self.keyId(noteKey)].flatMap({ Data(base64Encoded: $0) }) {
                do {
                    try mine.write(to: Self.noteURL(url), options: [.atomic, .completeFileProtectionUnlessOpen])
                } catch { Log.net("carried note: \(error)") }
            } else if let noteKey {
                let note = UnsyncedNote(site: name.isEmpty ? UnsyncedChange.otherDevice : name, username: "", kind: "carried",
                                        at: UInt64(max(0, Date().timeIntervalSince1970)))
                do {
                    try sealUnsyncedNote(deviceKey: noteKey, note: note)
                        .write(to: Self.noteURL(url), options: [.atomic, .completeFileProtectionUnlessOpen])
                } catch { Log.net("carried note: \(error)") }
            }
            return .kept
        } catch {
            Log.net("carried copy: \(error)")
            return .failed
        }
    }

    /// `saves`, `blobs`, `notes`, `members`, `done` and `keys` as `device_hello` and `inbox` send them.
    func inboxFields(_ entries: [InboxEntry], done: [String], ownKey: Data?) -> JSON {
        ["saves": entries.map { Wire.b64($0.item) }, "blobs": entries.map(\.meta.blob),
         "notes": entries.map { peerNotes(of: $0.url) }, "members": entries.map(\.meta.member), "ids": entries.map(\.meta.id),
         "done": done, "keys": knownKeys(own: ownKey)]
    }

    /// A member's saves that a locked device of the vault took
    /// (docs/APP-PROTOCOL.md "A member, while locked"): each kept as a
    /// carried copy marked with the member, unless it is here already or
    /// done. Its note: the one the member sealed to this device's key
    /// (`notes`, parallel to `saves`, as `share_hello` sends them), else
    /// "Saved on <name>"; the others go on with the copy to the vault's
    /// other devices. They join the vault only through an unlocked device's
    /// member checks. Returns how many were kept.
    @discardableResult
    func keepMemberSaves(_ saves: [Data], notes: [Any] = [], member: String, name: String, noteKey: Data?) -> Int {
        guard let bytes = vaultBytes(), KeptMember.isMemberId(member) else { return 0 }
        let mark = Self.inboxMark(bytes)
        // What is held is read, and what is not is written, in one step: another session may bring the same saves.
        return keepingCopies {
            var held = Set(inboxEntries(limit: Int.max).map(\.hash))
            var kept = 0
            for (i, save) in saves.prefix(ShareOps.maxSaves).enumerated() where !save.isEmpty && save.count <= ShareOps.maxSave {
                let item = mark + save
                let n = Self.cleanPeerNotes(i < notes.count ? notes[i] : nil)
                if keepCopy(item, blob: "", from: name, noteKey: noteKey, notes: n, held: held, member: member) {
                    held.insert(Self.itemHash(item))
                    kept += 1
                }
            }
            return kept
        }
    }

    /// The main vault's carried member saves: the item, the save without
    /// its mark, the member's id.
    func memberSaves() -> [(entry: InboxEntry, save: Data, member: String)] {
        inboxEntries(limit: Int.max).compactMap { e in
            e.meta.member.isEmpty ? nil : (e, Data(e.item.dropFirst(8)), e.meta.member)
        }
    }

    /// Saves known to be in the vault now: gone here, and on the done list
    /// so the devices that carry copies let theirs go.
    func settle(_ entries: [InboxEntry]) {
        removeItems(entries.map(\.url))
        addDone(entries.map(\.hash))
    }
}

// MARK: - blob pieces

/// `blob_want` / `blob` / `blob_none` (docs/APP-PROTOCOL.md "Blobs over the
/// link") for a session that is not a link: asks for each id at most once
/// per session, answers each id asked in order with pieces of at most
/// `VaultFiles.pieceSize` (one at a time, from a task of its own, so the
/// reader never waits) or `blob_none`, and keeps a blob only if it was asked
/// for, arrived without a gap, is at most `maxBlobSize()` and matches its id.
final class BlobPieces: @unchecked Sendable {
    private let channel: SecureChannel
    private let read: @Sendable (String) -> Data?
    private let store: @Sendable (Data, String) async -> Void
    private let pieceGap: TimeInterval
    private let lock = NSLock()
    private var asked: Set<String> = []
    private var awaited: Set<String> = []
    private var incoming: (id: String, next: Int, data: Data)?
    private var toSend: [String] = []
    private var sending = false
    private var stopped = false
    private var sender: Task<Void, Never>?
    /// A piece or a `blob_none` went out (`answered`: that id is done).
    private let sent: (@Sendable (_ answered: Bool) -> Void)?

    init(channel: SecureChannel, pieceGap: TimeInterval = 0, read: @escaping @Sendable (String) -> Data?,
         store: @escaping @Sendable (Data, String) async -> Void,
         sent: (@Sendable (_ answered: Bool) -> Void)? = nil) {
        self.channel = channel
        self.pieceGap = pieceGap
        self.read = read
        self.store = store
        self.sent = sent
    }

    /// Never answers with a blob: every id asked gets `blob_none` (a
    /// session that gives no blobs), and nothing received is kept.
    static func none(channel: SecureChannel) -> BlobPieces {
        BlobPieces(channel: channel, read: { _ in nil }, store: { _, _ in })
    }

    /// Asks for `ids` not yet asked for in this session (64 per message).
    func want(_ ids: [String]) {
        let new: [String] = lock.withLock {
            guard !stopped else { return [] }
            let n = Array(Set(ids.filter { isFileBlobId(id: $0) }).subtracting(asked)).sorted()
            asked.formUnion(n)
            awaited.formUnion(n)
            return n
        }
        var rest = new[...]
        while !rest.isEmpty {
            let batch = Array(rest.prefix(VaultFiles.wantLimit))
            rest = rest.dropFirst(batch.count)
            do { try channel.send(["t": "blob_want", "ids": batch]) } catch { return }
        }
    }

    /// Asked for and not yet answered in full (tests).
    var waiting: Int { lock.withLock { awaited.count } }

    /// `blob_want`, `blob` or `blob_none`: handled here (true), else false.
    func handle(_ m: JSON) async -> Bool {
        switch m.t {
        case "blob_want": wanted(m)
        case "blob": await received(m)
        case "blob_none":
            if let id = m["id"] as? String {
                lock.withLock {
                    awaited.remove(id)
                    if incoming?.id == id { incoming = nil }
                }
            }
        default: return false
        }
        return true
    }

    /// The session ended: partly received blobs are thrown away.
    func stop() {
        let t: Task<Void, Never>? = lock.withLock {
            stopped = true
            incoming = nil
            awaited = []
            toSend = []
            return sender
        }
        t?.cancel()
    }

    private func wanted(_ m: JSON) {
        guard let ids = m["ids"] as? [Any] else { return }
        let start: Bool = lock.withLock {
            toSend.append(contentsOf: ids.prefix(4096).map { $0 as? String ?? "" })
            if sending || stopped { return false }
            sending = true
            return true
        }
        guard start else { return }
        let t = Task.detached { [weak self] in guard let self else { return }; await self.sendLoop() }
        lock.withLock { sender = t }
    }

    private func sendLoop() async {
        while true {
            let next: String? = lock.withLock {
                if stopped || toSend.isEmpty { sending = false; return nil }
                return toSend.removeFirst()
            }
            guard let id = next else { return }
            do {
                guard isFileBlobId(id: id), let blob = read(id), !blob.isEmpty else {
                    try channel.send(["t": "blob_none", "id": id])
                    sent?(true)
                    continue
                }
                var offset = 0, seq = 0
                while offset < blob.count {
                    guard !Task.isCancelled, !lock.withLock({ stopped }) else { return }
                    let end = min(offset + VaultFiles.pieceSize, blob.count)
                    try await channel.sendFlushed(["t": "blob", "id": id, "seq": seq, "last": end == blob.count,
                                                   "data": blob.subdata(in: offset..<end)])
                    offset = end
                    seq += 1
                    sent?(offset == blob.count)
                    if pieceGap > 0 { try await Task.sleep(nanoseconds: UInt64(pieceGap * 1_000_000_000)) }
                }
            } catch {
                lock.withLock { sending = false }
                return
            }
        }
    }

    private func received(_ m: JSON) async {
        guard let id = m["id"] as? String else { return }
        let done: Data? = lock.withLock {
            guard awaited.contains(id) else { return nil }
            if let cur = incoming, cur.id != id {
                incoming = nil
                awaited.remove(cur.id)
            }
            guard let seq = try? m.int("seq"), let last = m["last"] as? Bool, let piece = try? m.bytes("data") else {
                incoming = nil
                awaited.remove(id)
                return nil
            }
            var cur = incoming ?? (id, 0, Data())
            guard cur.next == seq, UInt64(cur.data.count) + UInt64(piece.count) <= maxBlobSize() else {
                incoming = nil
                awaited.remove(id)
                return nil
            }
            incoming = nil
            cur.data.append(piece)
            cur.next += 1
            if !last { incoming = cur; return nil }
            awaited.remove(id)
            return cur.data
        }
        guard let blob = done else { return }
        guard fileBlobId(blob: blob) == id else {
            Log.net("auto: blob \(id.prefix(8)) does not match its id")
            return
        }
        await store(blob, id)
    }
}

// MARK: - one locked session's inboxes

/// The inbox exchange of a session between two locked devices of one
/// vault, the same on both sides (docs/APP-PROTOCOL.md "Two locked
/// devices"), and the blobs a locked guest serves an unlocked host.
final class LockedInboxSync: @unchecked Sendable {
    let session: KeptSession
    let main: SharedContainer
    let blobs: BlobStore?
    /// This device's quick key, public half: what a copy's note is sealed to.
    let noteKey: Data?
    /// This device's name, sent in `inbox`.
    let name: String
    let pieces: BlobPieces
    /// The inbox changed here (copies kept or deleted): the UI follows.
    private let changed: @Sendable () -> Void
    private let lock = NSLock()
    /// Item hashes the other side holds or has been sent.
    private var known: Set<String> = []
    /// Done hashes the other side has or has been sent.
    private var knownDone: Set<String> = []
    /// A copy the other side sent could not be written here. It counts
    /// that copy as sent for as long as this session lasts, so the session
    /// ends and the next one is offered it again.
    private var copyFailed = false
    var failedCopy: Bool { lock.withLock { copyFailed } }
    /// The asks and lists last sent (`relayFields`), and this device's own ask.
    private var sentRelay = "|"
    private var sentOwn = ""
    private var poller: Task<Void, Never>?

    init(session: KeptSession, main: SharedContainer, blobs: BlobStore?, noteKey: Data?, name: String,
         timing: Link.Timing, changed: @escaping @Sendable () -> Void) {
        self.session = session
        self.main = main
        self.blobs = blobs
        self.noteKey = noteKey
        self.name = name
        self.changed = changed
        pieces = BlobPieces(channel: session.channel, pieceGap: timing.pieceGap, read: { id in blobs?.read(id) },
                            store: { blob, id in
            // Kept only if asked for (BlobPieces) and its hash is its id.
            do { try blobs?.write(id, blob) } catch { Log.net("auto: blob: \(error)") }
        })
    }

    /// What this side sent first (`device_hello`): the other side has it.
    func sent(_ entries: [InboxEntry], done: [String]) {
        lock.withLock {
            known.formUnion(entries.map(\.hash))
            knownDone.formUnion(done)
        }
    }

    /// The other locked devices' asks and the lists carried for them, for
    /// this side's `device_hello`; they count as sent.
    func helloRelay() -> JSON {
        let r = main.relayFields(own: noteKey)
        lock.withLock { sentRelay = r.sig }
        return r.fields
    }

    /// This device's own ask as `inbox` says it (`seen`, `mine`; its key is the first of `keys`).
    private func ownAsk() -> (fields: JSON, sig: String) {
        guard let key = noteKey, let a = main.ownAsk(key: key) else { return ([:], "") }
        return (a.said, "\(a.seen):\(a.mine.count):\(a.from):\(a.have.count):\(a.have.first ?? "")")
    }

    /// One message's worth of `entries`, oldest first: at most
    /// `ShareOps.maxSaves`, and no more than fit a third of a frame with
    /// their notes (as `inboxItems`). What the other side has is left out
    /// before this, so the ones after them get their turn at the next message.
    static func oneMessage(_ entries: [InboxEntry]) -> [InboxEntry] {
        var room = Wire.maxFrame / 3
        var out: [InboxEntry] = []
        for e in entries.prefix(ShareOps.maxSaves) {
            let cost = e.item.count + 2048
            if cost > room, !out.isEmpty { break }
            room -= min(room, cost)
            out.append(e)
        }
        return out
    }

    /// The inbox message: what is not known to the other side yet, one
    /// message's worth (the rest at the next one).
    /// Nil when there is nothing new and `always` is false.
    func next(always: Bool = false) -> JSON? {
        let entries = main.inboxEntries(limit: Int.max)
        let done = main.doneList()
        let relay = main.relayFields(own: noteKey)
        let own = ownAsk()
        return lock.withLock {
            let new = Self.oneMessage(entries.filter { !known.contains($0.hash) })
            let newDone = done.filter { !knownDone.contains($0) }
            let newRelay = relay.sig != sentRelay, newOwn = own.sig != sentOwn
            guard always || !new.isEmpty || !newDone.isEmpty || newRelay || newOwn else { return nil }
            known.formUnion(new.map(\.hash))
            knownDone.formUnion(newDone)
            var m = main.inboxFields(new, done: newDone, ownKey: noteKey)
            // What this device last saw, the other locked devices' asks, and the lists carried for them.
            if newOwn { m.merge(own.fields) { a, _ in a }; sentOwn = own.sig }
            if newRelay { m.merge(relay.fields) { a, _ in a }; sentRelay = relay.sig }
            m["t"] = "inbox"
            m["name"] = name
            return m
        }
    }

    /// Saves made since `device_hello` and not sent on this session, for an
    /// unlocked host (`device_more`, the inbox fields with no done list),
    /// with the entries sent; nil when none are new.
    func more() -> (entries: [InboxEntry], message: JSON)? {
        let entries = main.inboxEntries(limit: Int.max)
        let relay = main.relayFields(own: noteKey)
        return lock.withLock {
            let new = Self.oneMessage(entries.filter { !known.contains($0.hash) })
            // An ask that came since (another locked device met this one) goes too, with no saves.
            let asks = String(relay.sig.prefix(while: { $0 != "|" }))
            let newAsks = asks != String(sentRelay.prefix(while: { $0 != "|" }))
            guard !new.isEmpty || newAsks else { return nil }
            known.formUnion(new.map(\.hash))
            var m = main.inboxFields(new, done: [], ownKey: noteKey)
            if newAsks, let a = relay.fields["asks"] { m["asks"] = a }
            sentRelay = asks + String(sentRelay.drop(while: { $0 != "|" }))
            m["t"] = "device_more"
            m["name"] = name
            return (new, m)
        }
    }

    /// The other side's `device_hello` or `inbox`: delete what it lists as
    /// done (and add it to the done list), keep a copy of each save not
    /// held and not done. Returns the blob ids of the copies kept that are
    /// not in the blob store, to ask for (`pieces.want`) once this side's
    /// own `inbox` has gone.
    @discardableResult func take(_ m: JSON) -> [String] {
        let saves = ((m["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves).map { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
        let ids = (m["blobs"] as? [Any]) ?? []
        let notes = (m["notes"] as? [Any]) ?? []
        // A member's save, carried for it ("A member, while locked").
        let members = (m["members"] as? [Any]) ?? []
        // A login save's id in the vault, as the device that made it said.
        let accepted = (m["ids"] as? [Any]) ?? []
        // Its keys first: this device's own saves are sealed to them from now on.
        main.rememberPeerKeys(((m["keys"] as? [Any]) ?? []).prefix(SharedContainer.peerLimit + 1)
            .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }, own: noteKey)
        let done = ((m["done"] as? [Any]) ?? []).prefix(SharedContainer.doneLimit).compactMap { ($0 as? String)?.lowercased() }
            .filter(SharedContainer.isItemHash)
        let from = DeviceNames.clean(m["name"] as? String) ?? ""
        session.shown(as: from)
        // What the other side last saw (its hello's `key`, or the first of
        // an inbox's `keys`), the asks it carries, and the lists: one for
        // this device shows on its locked home.
        let theirs = ((m["key"] as? String) ?? (m["keys"] as? [Any])?.first as? String).flatMap { Data(base64Encoded: $0) }
        if let k = theirs, let ask = RelayAsk.said(m, key: k) {
            main.rememberAsks([ask], direct: true, own: noteKey)
        }
        main.rememberAsks(RelayAsk.parse(m["asks"]).filter { $0.key != theirs }, direct: false, own: noteKey)
        let listsCame = main.takeLists(RelayList.parse(m["relay"]), own: noteKey)
        // Logins used on other locked devices: one for this device shows on its locked home too.
        let usesCame = main.takeUses(RelayUse.parse(m["uses"]), own: noteKey)
        let newsCame = listsCame || usesCame
        lock.withLock {
            knownDone.formUnion(done)
            known.formUnion(saves.compactMap { $0.map(SharedContainer.itemHash) })
        }
        main.addDone(done)
        var touched = main.dropDone() > 0
        var want: [String] = []
        // What is held is read, and what is not is written, in one step for this home's inbox: another
        // session (another device of the vault, or a second one with this device) may bring the same
        // saves at the same moment, and each is kept once.
        main.keepingCopies {
            var held = Set(main.inboxEntries(limit: Int.max).map(\.hash))
            for (i, s) in saves.enumerated() {
                guard let item = s else { continue }
                let blob = i < ids.count ? (ids[i] as? String ?? "") : ""
                let n = SharedContainer.cleanPeerNotes(i < notes.count ? notes[i] : nil)
                let member = i < members.count ? (members[i] as? String ?? "") : ""
                let id = i < accepted.count ? (accepted[i] as? String ?? "") : ""
                let kept = main.tryKeepCopy(item, blob: blob, from: from, noteKey: noteKey, notes: n, held: held, member: member, id: id)
                if kept == .failed { lock.withLock { copyFailed = true } }
                if kept == .kept {
                    held.insert(SharedContainer.itemHash(item))
                    touched = true
                    if member.isEmpty, isFileBlobId(id: blob) { want.append(blob) }
                } else if held.contains(SharedContainer.itemHash(item)), isFileBlobId(id: blob) {
                    want.append(blob) // held already, its blob perhaps not yet
                }
            }
        }
        if touched || newsCame { changed() }
        return blobs?.missing(want) ?? []
    }

    /// Sends what is new every `interval` seconds while the session is open.
    func poll(every interval: TimeInterval) {
        let t = Task.detached { [weak self] in
            while let self, self.session.isOpen, !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(interval * 1_000_000_000))
                guard self.session.isOpen else { return }
                // A peer's done list may have reached us by another session meanwhile.
                if self.main.dropDone() > 0 { self.changed() }
                if let m = self.next() { self.session.send(m) }
            }
        }
        lock.withLock { poller = t }
    }

    /// `inbox` and the blob messages; false for anything else.
    func handle(_ m: JSON) async -> Bool {
        if m.t == "inbox" {
            pieces.want(take(m))
            if failedCopy { endForRetry() }
            return true
        }
        return await pieces.handle(m)
    }

    /// A copy was not kept (`failedCopy`): the session ends, and the one
    /// that follows starts from what each side really holds.
    func endForRetry() {
        Log.net("auto: a carried copy was not kept: ending the session so it is offered again")
        session.close()
    }

    func stop() {
        pieces.stop()
        lock.withLock { poller?.cancel(); poller = nil }
    }
}

// MARK: - locked host

/// Where tailcat sends a connection on the sync port: the unlocked host or
/// the locked one.
protocol SyncHosting: AnyObject, Sendable {
    func accept(_ conn: FramedConnection)
}

/// An owner device that is locked, in the foreground, with a main vault and
/// the roster kept beside it hosts automatic sync too (docs/APP-PROTOCOL.md
/// "Who advertises, who connects"): it pins the kept roster minus itself and
/// the members kept beside it, answers anything but a locked owner device of
/// its main vault or a kept member with `sync_none`, swaps inboxes and
/// records with an owner device ("Two locked devices", "Records while
/// locked"), and keeps a member's saves for it ("A member, while locked").
final class LockedSyncHost: SyncHosting, SyncRoom, @unchecked Sendable {
    let identity: IdentityKeyProvider
    let main: SharedContainer
    let blobs: BlobStore?
    /// This device's quick key, public half (a copy's note is sealed to it).
    let noteKey: Data?
    let name: String
    let timing: Link.Timing
    /// How often an open session checks for something new to send.
    let pollInterval: TimeInterval
    let tailcat: TailcatNode?
    /// Nil: a room behind the device's door (`SyncDoor`), which listens for it.
    private let listener: NWListener?
    private let queue = DispatchQueue(label: "vulti.lockedhost")
    private let changed: @Sendable () -> Void
    private let lock = NSLock()
    private var stopped = false
    private var sessions: [UInt8: KeptSession] = [:]
    private var _paused = false
    private(set) var served = 0

    /// A QR session is on screen: automatic connections are refused meanwhile.
    var paused: Bool {
        get { lock.withLock { _paused } }
        set { lock.withLock { _paused = newValue } }
    }

    init(identity: IdentityKeyProvider, main: SharedContainer, blobs: BlobStore?, noteKey: Data?, name: String,
         advertise: Bool = true, loopbackOnly: Bool = false, timing: Link.Timing = Link.Timing(), pollInterval: TimeInterval = 5,
         tailcat: TailcatNode? = TailcatNode.shared, room: Bool = false,
         changed: @escaping @Sendable () -> Void = {}) throws {
        self.identity = identity
        self.main = main
        self.blobs = blobs
        self.noteKey = noteKey
        self.name = name
        self.timing = timing
        self.pollInterval = pollInterval
        self.tailcat = tailcat
        self.changed = changed
        listener = room ? nil : try AutoSync.listener(advertise: advertise, loopbackOnly: loopbackOnly)
    }

    /// This device can host while locked: a main vault and its kept roster.
    static func canHost(_ main: SharedContainer) -> Bool { main.vault() != nil && main.mainRoster() != nil }

    /// The listener failed: it will not come back by itself, so whoever
    /// started this host starts another. Set before `start`.
    var onFailed: (@Sendable () -> Void)?

    func start() async throws -> UInt16 {
        guard let listener else { return 0 }
        let ready = OneShot<UInt16>()
        listener.stateUpdateHandler = { [listener, weak self] state in
            switch state {
            case .ready: ready.resolve(listener.port?.rawValue ?? 0)
            case .failed(let e): Log.net("auto: locked listener failed: \(e)"); ready.fail(e); self?.onFailed?()
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] c in self?.accept(FramedConnection(c)) }
        listener.start(queue: queue)
        tailcat?.host(sync: self)
        return try await withTimeout(10) { try await ready.wait() }
    }

    func stop() {
        if listener != nil { tailcat?.stopHosting(sync: self) }
        listener?.cancel()
        let all: [KeptSession] = lock.withLock {
            stopped = true
            defer { sessions = [:] }
            return Array(sessions.values)
        }
        all.forEach { $0.close() }
    }

    private var isStopped: Bool { lock.withLock { stopped } }

    /// A session with device `id` is open here (the tailcat dial loop and a
    /// guest's wait skip it: one session per pair).
    func hasSession(with id: UInt8) -> Bool { lock.withLock { sessions[id]?.isOpen == true } }

    var servedCount: Int { lock.withLock { served } }

    func accept(_ conn: FramedConnection) {
        Task.detached { [weak self] in
            do {
                try await conn.start()
                guard let self, !self.isStopped, !self.paused, let r = self.main.mainRoster(),
                      let peers = self.roomPeers() else { conn.close(); return }
                guard let ch = try await AutoSync.handshake(conn, identity: self.identity, allowedPeers: peers) else { return }
                let hello = try await withTimeout(15) {
                    try await ch.next { $0.t == "sync_hello" || CodePieces.scanOnlyTypes.contains($0.t) }
                }
                await self.serve(ch, r, hello: hello)
            } catch {
                Log.net("auto: locked: connection dropped: \(error)")
                conn.close()
            }
        }
    }

    // MARK: a room behind the device's one door (`SyncDoor`)

    var roomMark: String? { main.mainMark }

    /// The kept roster minus this device, and the members kept beside it.
    func roomPeers() -> [Data]? {
        guard !isStopped, let r = main.mainRoster() else { return nil }
        let me = r.roster[r.device]
        return r.roster.sorted { $0.key < $1.key }.map(\.value).filter { !Pin.same($0, me) } + main.keptMembers().map(\.identity)
    }

    func roomKnows(_ peer: Data) -> Bool { roomPeers()?.contains { Pin.same($0, peer) } == true }
    func roomHasDevice(_ peer: Data) -> Bool { !isStopped && main.mainRoster()?.roster.id(of: peer) != nil }

    /// A connection whose first message was read at the door.
    func serve(_ ch: SecureChannel, hello: JSON) async {
        guard !isStopped, !paused, let r = main.mainRoster() else { ch.close(); return }
        await serve(ch, r, hello: hello)
    }

    private func serve(_ ch: SecureChannel, _ r: (device: UInt8, roster: [UInt8: Data], tcs: [UInt8: String], tcsAt: [UInt8: Int64]),
                       hello: JSON) async {
        do {
            let peer = ch.session.peerIdentity()
            // A scan-only connection: from one of the vault's own devices, taken; then closed.
            if hello.t != "sync_hello" {
                if let id = r.roster.id(of: peer), id != r.device {
                    CodePieces.shared.takeScanOnly(hello, mark: main.mainMark, peer: peer)
                    // An AutoFill sheet waiting for the code: it goes back over this connection.
                    if CodePieces.wantsBack(hello) { await CodePieces.shared.keepForBack(ch, piece: hello); return }
                }
                ch.close()
                return
            }
            if r.roster.id(of: peer) == nil, let member = main.keptMembers().first(where: { Pin.same($0.identity, peer) }) {
                guard let mark = main.mainMark, hello["mark"] as? String == mark, hello["member"] as? String == member.id else {
                    try? ch.send(["t": "sync_none"])
                    ch.closeSoon()
                    return
                }
                try await serveMember(ch, member)
                return
            }
            // 4. Only a locked owner device of this main vault.
            guard let mark = main.mainMark, hello["mark"] as? String == mark, hello["unlocked"] as? Bool == false,
                  let id = r.roster.id(of: peer), id != r.device, (try? hello.int("device")) == Int(id) else {
                try? ch.send(["t": "sync_none"])
                ch.closeSoon()
                return
            }
            main.rememberTailcat(hello["tc"] as? String, at: Tailcat.stamp(hello), for: id)
            main.hearTailcats(hello)
            let dh = try await withTimeout(15) { try await ch.next("device_hello") }
            let session = KeptSession(channel: ch, timing: timing)
            let ok: Bool = lock.withLock {
                if stopped { return false }
                sessions[id] = session
                return true
            }
            guard ok else { ch.close(); return }
            let changed = self.changed
            let sync = LockedInboxSync(session: session, main: main, blobs: blobs, noteKey: noteKey, name: name,
                                       timing: timing, changed: changed)
            // Each sends the other the records it lacks ("Records while locked").
            let records = RecordsExchange.locked(main, send: { session.send($0) })
            // And the activity boxes each holds ("Activity while locked").
            let boxes = BoxesExchange.locked(main, send: { session.send($0) }, myId: { r.device })
            // 2. What G holds and has done, then ours (with `tc`, our first message).
            let wanted = sync.take(dh)
            var first = sync.next(always: true) ?? [:]
            for (k, v) in main.tailcatFields(own: tailcat?.address, at: tailcat?.addressAt ?? 0, to: id) { first[k] = v }
            let codes = CodePieces.shared.register(session, mark: mark)
            session.start(handle: { m in
                if CodePieces.shared.handle(m, mark: mark, peer: peer, reply: { session.send($0) }) { return true }
                if await records.handle(m) { return true }
                if await boxes.handle(m) { return true }
                return await sync.handle(m)
            }, end: { [weak self] in
                CodePieces.shared.unregister(codes)
                sync.stop()
                records.stop()
                boxes.stop()
                self?.lock.withLock { if self?.sessions[id] === session { self?.sessions[id] = nil } }
            })
            // What a person waits on first: before the inbox.
            CodePieces.shared.opened(codes)
            session.send(first)
            // A copy from its hello was not kept: it is offered again at the next session.
            if sync.failedCopy { sync.endForRetry(); return }
            // 4. Then the blobs of the copies kept.
            sync.pieces.want(wanted)
            lock.withLock { served += 1 }
            sync.poll(every: pollInterval)
            await records.announce()
            records.poll(every: pollInterval) { session.isOpen }
            boxes.announce()
            boxes.poll(every: pollInterval) { session.isOpen }
        } catch {
            Log.net("auto: locked: \(error)")
            ch.close()
        }
    }

    /// A member the unlocked vault listed: its saves are kept as carried
    /// copies marked as the member's, passed to the vault's other devices
    /// like this device's own; an unlocked one takes them in through the
    /// member checks. The member keeps its own until then (`share_held`).
    /// Never a package.
    private func serveMember(_ ch: SecureChannel, _ member: KeptMember) async throws {
        let sh = try await withTimeout(15) { try await ch.next("share_hello") }
        guard sh["member"] as? String == member.id, (try? sh.bytes("key")) == member.key else {
            try? ch.send(["t": "sync_none"])
            ch.closeSoon()
            return
        }
        let name = DeviceNames.clean(sh["name"] as? String) ?? "a member"
        // Each save with its notes, kept in step (a save that does not decode drops its notes too).
        let raw = Array(((sh["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves))
        let rawNotes = (sh["notes"] as? [Any]) ?? []
        var saves: [Data] = [], notes: [Any] = []
        for (i, v) in raw.enumerated() {
            guard let save = (v as? String).flatMap({ Data(base64Encoded: $0) }) else { continue }
            saves.append(save)
            notes.append(i < rawNotes.count ? rawNotes[i] : [String: String]())
        }
        if main.keepMemberSaves(saves, notes: notes, member: member.id, name: name, noteKey: noteKey) > 0 { changed() }
        // Our tailcat address: the member dials it from any network.
        var held: JSON = ["t": "share_held"]
        // Ours and the vault's other devices' addresses, as this one keeps them: the member reaches each from any network.
        for (k, v) in main.tailcatFields(own: tailcat?.address, at: tailcat?.addressAt ?? 0, to: nil) { held[k] = v }
        lock.withLock { served += 1 }
        // Its asks for a code, for a login the unlocked vault listed as
        // shared with one ("codeLogins"): the session stays open until each
        // is answered here or on another device, or 2 minutes pass.
        let session = KeptSession(channel: ch, timing: timing)
        session.shown(as: name)
        let asks = CodeAsks.shared
        let asking = asks.registerOwner(member: member.id, mark: main.mainMark, send: { session.send($0) }, isOpen: { session.isOpen })
        // A bot's grants ended on a device of the vault, still within their
        // time: it drops them. Then its open ask for logins, when this device
        // has what it takes to answer it (SPEC.md 6.33).
        let logins = LoginAsks.shared
        let loginSession = logins.registerOwner(member: member.id, mark: main.mainMark, send: { session.send($0) }, isOpen: { session.isOpen })
        let kept = self.main
        let takeLogins: @Sendable (Any?) -> Void = { logins.takeLocked($0, member: member, session: loginSession, ready: kept.hasLockedBots) }
        takeLogins(sh["login_asks"])
        let codes = main.codeLogins()
        let allowed: (String, String) -> Bool = { h, u in CodeAsks.isKnown(codes, host: h, username: u) }
        let ids = asks.take(sh["asks"], member: member.id, name: name, session: asking, allowed: allowed)
        // It holds only an ask for logins: `share_held` waits for the answer, as the member closes the
        // session on it. Nothing tells the member that the ask is held here.
        let quiet = ids.isEmpty
        guard !ids.isEmpty || logins.holdsLocked(loginSession) else {
            asks.unregisterOwner(asking)
            logins.unregisterOwner(loginSession)
            try? ch.send(held)
            ch.closeSoon()
            return
        }
        if !quiet { held["asks"] = ids }
        let answer = held
        // A locked device never gives a member a blob: each id asked gets `blob_none`.
        let noBlobs = BlobPieces.none(channel: ch)
        session.start(handle: { m in
            if m.t == "blob_want" { return await noBlobs.handle(m) }
            if m.t == "login_ask" { takeLogins([m]); return true }
            if logins.ownerReceived(m, session: loginSession, memberId: member.id, member: { nil }) { return true }
            asks.ownerReceived(m, session: asking, member: member.id, name: name, allowed: allowed)
            return true
        }, end: { asks.unregisterOwner(asking); logins.unregisterOwner(loginSession); noBlobs.stop() })
        if !quiet { session.send(answer) }
        let started = Date()
        Task.detached {
            while session.isOpen, logins.holdsLocked(loginSession)
                    || (asks.holds(asking) && Date().timeIntervalSince(started) < CodeAsks.lifetime) {
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
            if quiet { session.send(answer) }
            // A last answer goes out before the close.
            try? await Task.sleep(nanoseconds: 300_000_000)
            session.close()
        }
    }
}
