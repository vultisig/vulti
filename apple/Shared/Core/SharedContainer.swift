// The main vault's files: the one vault Get, Add, Fill and Save use while
// locked (docs/APP-PROTOCOL.md "Vaults on a device"). On the iPhone they
// are in the App Group container, shared with the AutoFill extension. All
// of it is either opaque ciphertext (the quick store, sealed proposals) or
// public (the vault's public material); the key share never leaves the
// vault's slot. Nothing here says what the vault is called or whether the
// device holds others.
import CryptoKit
import Foundation

/// What the iPhone app shares with its extensions, and its own keychain
/// service. Its own names, not those of the app it replaces
/// (org.vulti.phone: `group.org.vulti.shared`): with those, a new app
/// beside the old one would delete the old one's shared identity and write
/// over its roster. The Mac keeps the earlier names (MacShared.swift).
/// The entitlements and Info.plists name the same groups.
enum PhoneShared {
    static let appGroup = "group.org.vulti.app.shared"
    /// In the keychain group `<team>.org.vulti.app.shared`.
    static let keychainService = "org.vulti.app.shared"
    /// The app's own items: the identity, never the extensions'.
    static let appService = "org.vulti.app"
}

struct SharedContainer: Sendable {
    /// Where the files are. Of a home that was removed since (`HomeGate`):
    /// nowhere, so nothing is read and nothing can be written.
    var dir: URL { gate?.gone == true ? HomeGate.nowhere : base }
    private let base: URL
    /// The root above the device's homes (the App Group container), where
    /// what the device keeps once is: its name, the reminder's switch. Nil:
    /// not in a home, and those are in `dir`.
    var root: URL? = nil
    /// The home's gate; nil: not in a home.
    let gate: HomeGate?
    var deviceDir: URL { root ?? base }

    init(dir: URL, root: URL? = nil, gate: HomeGate? = nil) {
        base = dir
        self.root = root
        self.gate = gate
    }

    var quickURL: URL { dir.appendingPathComponent("quick.bin") }
    /// The number of the home these files are of (`homes/<n>`); 0 for a
    /// container that is not in a home.
    var homeNumber: Int { root == nil ? 0 : Int(base.lastPathComponent) ?? 0 }
    /// The decoy's quick store: only what the decoy vault shows, for a
    /// Get held (`QuickTier.findDecoy`). Written at real unlocks.
    var decoyQuickURL: URL { dir.appendingPathComponent("quick-decoy.bin") }
    /// `Vault.toBytes()`: public, lets the extension seal a locked save.
    var vaultURL: URL { dir.appendingPathComponent("vault.bin") }
    /// Locked saves made in the extension, waiting for the app to add them
    /// to its vault log.
    var inboxURL: URL { dir.appendingPathComponent("inbox", isDirectory: true) }
    /// This device's locked events (`ActivityBox`, docs/SPEC.md 6.19): one
    /// file of a fixed size, sealed to the main vault's public key, so
    /// recording needs no key and only an unlocked vault reads it. The
    /// AutoFill extension writes it too.
    var activityURL: URL { dir.appendingPathComponent("activity.bin") }
    /// Logins copied from a locked Get (docs/APP-UI.md "Locked home"):
    /// notes sealed to the quick key, read into Recent and emptied at the
    /// main vault's next unlock (`QuickTier.takeUses`).
    var usesURL: URL { dir.appendingPathComponent("uses.bin") }
    /// The newest uses kept; reading each is one key operation.
    static let usesKept = 20

    /// The sealed uses, oldest first: each a 4-byte big-endian length and its bytes.
    func useNotes() -> [Data] {
        guard let d = try? Data(contentsOf: usesURL) else { return [] }
        let b = [UInt8](d)
        var out: [Data] = []
        var i = 0
        while i + 4 <= b.count {
            let n = Int(b[i]) << 24 | Int(b[i + 1]) << 16 | Int(b[i + 2]) << 8 | Int(b[i + 3])
            guard i + 4 + n <= b.count else { break }
            out.append(Data(b[(i + 4)..<(i + 4 + n)]))
            i += 4 + n
        }
        return out
    }

    /// One more use, the newest `usesKept` kept.
    func addUse(_ sealed: Data) throws {
        try writeUses(Array((useNotes() + [sealed]).suffix(Self.usesKept)))
    }

    /// After they were read into Recent: only `kept` (any added meanwhile) stay.
    func keepUses(_ kept: [Data]) {
        if kept.isEmpty { try? FileManager.default.removeItem(at: usesURL) } else { try? writeUses(kept) }
    }

    private func writeUses(_ notes: [Data]) throws {
        var out = Data()
        for n in notes {
            let c = UInt32(n.count)
            out.append(contentsOf: [UInt8(c >> 24 & 0xff), UInt8(c >> 16 & 0xff), UInt8(c >> 8 & 0xff), UInt8(c & 0xff)])
            out.append(n)
        }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try out.write(to: usesURL, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    func publish(_ vault: Vault) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try vault.toBytes().write(to: vaultURL, options: .atomic)
        // There from the start, so its being there says nothing.
        if activityBox() == nil { try? saveActivity(ActivityBox()) }
    }

    func activityBox() -> ActivityBox? {
        guard let d = try? Data(contentsOf: activityURL) else { return nil }
        return try? ActivityBox.fromBytes(bytes: d)
    }

    func saveActivity(_ box: ActivityBox) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try box.toBytes().write(to: activityURL, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// Records a locked event for the main vault (Get, a refused Get,
    /// locked Add, AutoFill). `found`: what the lookup returned, which
    /// decides whether the decoy vault may see it. Does nothing without a
    /// main vault, and never fails the action it records.
    func recordActivity(_ kind: String, site: String = "", name: String = "", found: [FoundLogin] = []) {
        guard let vault = vault() else { return }
        let box = activityBox() ?? ActivityBox()
        do {
            try box.record(vault: vault, kind: kind, site: site, name: name, found: found,
                           now: UInt64(max(0, Date().timeIntervalSince1970)))
            try saveActivity(box)
        } catch {
            Log.net("activity: \(error)")
        }
    }

    /// When the box last changed (nil: there is none).
    func activityChanged() -> Date? {
        (try? FileManager.default.attributesOfItem(atPath: activityURL.path))?[.modificationDate] as? Date
    }

    /// (An empty file is none: what a removal leaves of one it could not delete, `Homes.emptyFiles`.)
    func vaultBytes() -> Data? {
        return (try? Data(contentsOf: vaultURL)).flatMap { $0.isEmpty ? nil : $0 }
    }

    func vault() -> Vault? { vaultBytes().flatMap { try? Vault.fromBytes(bytes: $0) } }

    /// The 8-byte prefix that marks an inbox item with the vault it was
    /// sealed for, so a later main vault never takes another vault's saves.
    static func inboxMark(_ vaultBytes: Data) -> Data { Data(SHA256.hash(data: vaultBytes).prefix(8)) }

    /// A locked save: queues a sealed proposal (`Vault.sealEntry`) for the
    /// main vault. It joins the vault's log at that vault's next unlock.
    /// `noteKey`: this device's quick key (public half); with it a note
    /// saying what was saved is kept beside the item, for the locked home's
    /// list of unsynced changes. Returns the id its entry will have in the
    /// vault (`acceptedEntryId`): a locked card lists its photos by these.
    @discardableResult func addProposal(_ entry: Entry, noteKey: Data? = nil) throws -> String {
        guard let bytes = vaultBytes() else { throw StorageError(message: "No vault") }
        let sealed = try Vault.fromBytes(bytes: bytes).sealEntry(entry: entry)
        try FileManager.default.createDirectory(at: inboxURL, withIntermediateDirectories: true)
        let item = inboxURL.appendingPathComponent("\(UUID().uuidString).bin")
        try (Self.inboxMark(bytes) + sealed).write(to: item, options: [.atomic, .completeFileProtectionUnlessOpen])
        // Its future entry id and its record id, so it does not count as a change from the other devices (SPEC.md 6.26).
        // A login's comes from its site and username, anything else's from the save.
        let accepted = acceptedSaveId(entry: entry, sealed: sealed)
        let own = acceptedEntryId(sealed: sealed)
        noteMine([accepted, own, Self.recordId(sealed)].reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } })
        // The save stands without its note.
        if let noteKey {
            let note = Self.note(entry)
            do {
                try sealUnsyncedNote(deviceKey: noteKey, note: note)
                    .write(to: Self.noteURL(item), options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch { Log.net("unsynced note: \(error)") }
            // The same note for the vault's other devices, so a copy shows
            // the same there (docs/APP-PROTOCOL.md "Two locked devices").
            writePeerNotes(sealForPeers(note), for: item)
        }
        // A file save: its blob id beside it, for another device to ask for
        // (docs/APP-PROTOCOL.md "Two locked devices").
        // A login's id beside it too, sent with its copies: a device carrying one cannot open it.
        let blob = entry.file?.blob ?? ""
        let id = accepted == own ? "" : accepted
        if !blob.isEmpty || !id.isEmpty { writeMeta(InboxMeta(blob: blob, carried: false, id: id), for: item) }
        return accepted
    }

    /// At unlock: moves the proposals queued for this vault into its log
    /// (and saves it). Returns how many. First the records the other devices
    /// sent while it was locked (its inbox log, docs/APP-PROTOCOL.md
    /// "Records while locked"), which then goes. A member's saves wait for
    /// the unlocked session's member checks (`UnlockedDevice`).
    @discardableResult func importProposals(into stored: StoredVault, store: VaultStore) throws -> Int {
        let vaultBytes = try stored.vault.toBytes()
        let mark = Self.inboxMark(vaultBytes)
        let merged = !stored.isDecoy && self.vaultBytes() == vaultBytes ? mergeInboxLog(into: stored.log, vault: stored.vault) : nil
        let files = (try? FileManager.default.contentsOfDirectory(at: inboxURL, includingPropertiesForKeys: nil)) ?? []
        var mine: [URL] = []
        var hashes: [String] = []
        for f in files where f.pathExtension == "bin" {
            guard let d = try? Data(contentsOf: f), d.count > mark.count, d.prefix(mark.count) == mark,
                  meta(of: f).member.isEmpty else { continue }
            stored.log.add(sealed: Data(d.dropFirst(mark.count)))
            mine.append(f)
            hashes.append(Self.itemHash(d))
        }
        // Notes and sidecars whose item has gone (taken in between its writes).
        for f in files where [Self.noteExtension, Self.metaExtension, Self.peerNotesExtension].contains(f.pathExtension)
            && !FileManager.default.fileExists(atPath: f.deletingPathExtension().appendingPathExtension("bin").path) {
            try? FileManager.default.removeItem(at: f)
        }
        guard !mine.isEmpty else {
            // In the slot before the inbox log goes; kept for the next unlock if the save fails.
            if let merged { try store.saveLog(stored); dropInboxLog(merged: merged) }
            return 0
        }
        try store.saveLog(stored)
        if let merged { dropInboxLog(merged: merged) }
        removeItems(mine)
        // In the vault now: a locked device of the vault that still carries
        // a copy deletes it when it hears this.
        addDone(hashes)
        return mine.count
    }

    /// Inbox items go with their notes and sidecars.
    func removeItems(_ urls: [URL]) {
        for u in urls {
            try? FileManager.default.removeItem(at: u)
            try? FileManager.default.removeItem(at: Self.noteURL(u))
            try? FileManager.default.removeItem(at: Self.metaURL(u))
            try? FileManager.default.removeItem(at: Self.peerNotesURL(u))
        }
    }

    // MARK: unsynced changes (docs/SPEC.md 6.7)

    private static let noteExtension = "note"

    /// The note of an inbox item: the same name, another extension.
    static func noteURL(_ item: URL) -> URL { item.deletingPathExtension().appendingPathExtension(noteExtension) }

    /// What the note says about a save: never its password.
    static func note(_ entry: Entry) -> UnsyncedNote {
        // A file: its label where a login has its site, its file name as the second line.
        if let f = entry.file {
            return UnsyncedNote(site: f.label, username: f.name, kind: "file", at: UInt64(max(0, Date().timeIntervalSince1970)))
        }
        // An item (card, Wi-Fi, ...): its title where a login has its site, no second line.
        if let item = entry.item {
            return UnsyncedNote(site: Items.title(item), username: "", kind: entry.editOf != nil ? "edit" : "add",
                                at: UInt64(max(0, Date().timeIntervalSince1970)))
        }
        let site = entry.passkey?.rpId ?? entry.host
        return UnsyncedNote(site: Sites.lookupHost(site) ?? site, username: entry.passkey?.userName ?? entry.username,
                            kind: entry.passkey != nil ? "passkey" : entry.editOf != nil ? "edit" : "add",
                            at: UInt64(max(0, Date().timeIntervalSince1970)))
    }

    /// The inbox items marked for the published vault, oldest first. Needs
    /// no key: an item says which vault it is for, nothing else.
    func unsyncedItems() -> [URL] {
        guard let bytes = vaultBytes() else { return [] }
        let mark = Self.inboxMark(bytes)
        return ((try? FileManager.default.contentsOfDirectory(
            at: inboxURL, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [])
            .filter { f in
                guard f.pathExtension == "bin", let h = try? FileHandle(forReadingFrom: f) else { return false }
                defer { try? h.close() }
                return (try? h.read(upToCount: mark.count)) == mark
            }
            .map { ($0, Self.modified($0)) }
            .sorted { $0.1 < $1.1 }
            .map(\.0)
    }

    private static func modified(_ url: URL) -> Date {
        (try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
    }

    /// How many saves made while locked have not joined the vault yet
    /// (this device's own, and the copies it carries for another).
    func unsyncedCount() -> Int { unsyncedItems().count }

    /// The waiting saves by name, with no key: what an open Inbox checks its rows against.
    func unsyncedRefs() -> [String] { unsyncedItems().map(Self.ref) }
    static func ref(_ item: URL) -> String { item.deletingPathExtension().lastPathComponent }

    /// This device's own saves only, without the copies it carries for
    /// another device (the daily reminder).
    func ownUnsyncedItems() -> [URL] { unsyncedItems().filter { !meta(of: $0).carried } }

    /// The unsynced changes, newest first: each item's note, opened with
    /// the device key (one key operation each, under the caller's one user
    /// check). An item without a note (an earlier version's, or one that
    /// does not open) is listed without a site. At most `limit` notes are
    /// opened; `more` counts the rest.
    func unsynced(key: DeviceKeyProvider, ownKey: Data, shared: Bool = false,
                  limit: Int = UnsyncedChange.maxListed) -> (changes: [UnsyncedChange], more: Int) {
        let items = unsyncedItems().reversed()
        let changes = items.prefix(max(0, limit)).map { item -> UnsyncedChange in
            let carried = meta(of: item).carried
            if let sealed = try? Data(contentsOf: Self.noteURL(item)),
               let n = try? openUnsyncedNote(key: key, ownKey: ownKey, sealed: sealed) {
                // A copy with the saving device's own note shows as it does there.
                return UnsyncedChange(site: n.site, username: n.username, kind: n.kind,
                                      at: Date(timeIntervalSince1970: TimeInterval(n.at)), shared: shared, carried: carried,
                                      ref: Self.ref(item))
            }
            // A copy without its note: still "Saved on" another device.
            return UnsyncedChange(site: carried ? UnsyncedChange.otherDevice : nil, username: "", kind: carried ? "carried" : "",
                                  at: Self.modified(item), shared: shared, carried: carried, ref: Self.ref(item))
        }
        return (changes, items.count - changes.count)
    }

    /// The main vault changed: the notes of the vault before go.
    func removeNotes() {
        for f in (try? FileManager.default.contentsOfDirectory(at: inboxURL, includingPropertiesForKeys: nil)) ?? []
        where f.pathExtension == Self.noteExtension || f.pathExtension == Self.peerNotesExtension {
            try? FileManager.default.removeItem(at: f)
        }
    }

    func wipe() {
        for u in [quickURL, decoyQuickURL, vaultURL, inboxURL, activityURL, usesURL] { try? FileManager.default.removeItem(at: u) }
        clearSyncFiles()
    }

    /// The logins someone shared with this device (docs/APP-PROTOCOL.md
    /// "Sharing"): the same files as a main vault's, for the owner's vault,
    /// in their own folder, so they sit beside a vault of this device's own.
    var member: SharedContainer { SharedContainer(dir: base.appendingPathComponent("member", isDirectory: true), gate: gate) }

    /// An earlier version kept a member's files in place of the main
    /// vault's (a member had no vault of its own). They move to `member`.
    func moveMembershipAside() {
        let fm = FileManager.default
        let old = dir.appendingPathComponent("membership.json")
        guard fm.fileExists(atPath: old.path) else { return }
        let to = member
        try? fm.createDirectory(at: to.dir, withIntermediateDirectories: true)
        for (a, b) in [(quickURL, to.quickURL), (vaultURL, to.vaultURL), (inboxURL, to.inboxURL), (old, to.membershipURL)]
        where fm.fileExists(atPath: a.path) {
            try? fm.removeItem(at: b)
            do { try fm.moveItem(at: a, to: b) } catch { Log.net("share: move aside: \(error)") }
        }
    }
}

// MARK: - code pieces from the AutoFill extension (SPEC.md 6.23)

/// A piece of a login's code left by a fill in the AutoFill extension, for
/// the app to send to the vault's other devices (`CodePieces.send(_:)`).
struct CodeOut: Sendable, Equatable {
    let id: String
    let host: String
    let username: String
    let totp: Totp
    let at: Date
    /// The extension's code field waits for the code (`code_piece`'s `back`).
    var back = false
}

/// A code that came back for a piece the extension left with `back`
/// (`code_piece_code`): the app leaves it here, the extension's waiting
/// sheet takes it and fills it. Never a secret; spent within a minute.
///
///   codes-in.json  {"v":1,"codes":[{"id","code","next"?,"until":<Unix seconds>}]}
struct CodeIn: Sendable, Equatable {
    let id: String
    let code: String
    let next: String?
    let until: Date
    /// Deny on the other device: there is no code.
    var declined = false

    /// The code to fill at `now`: the current one while it has `margin`
    /// seconds left, then the next; nil once both are spent.
    func usable(now: Date = Date(), margin: TimeInterval = 3, period: TimeInterval = 30) -> String? {
        if declined { return nil }
        if until.timeIntervalSince(now) > margin { return code }
        if let next, until.addingTimeInterval(period).timeIntervalSince(now) > margin { return next }
        return nil
    }
}

extension SharedContainer {
    var codesInURL: URL { dir.appendingPathComponent("codes-in.json") }

    /// App: a code came back for piece `c.id`. The newest ten, none spent.
    func addCodeIn(_ c: CodeIn, now: Date = Date()) {
        withCodesLock {
            let kept = readCodesIn(now: now).filter { $0.id != c.id }
            let j: JSON = ["v": 1, "codes": (kept + [c]).suffix(10).map { c -> JSON in
                var o: JSON = ["id": c.id, "code": c.code, "until": c.until.timeIntervalSince1970]
                if let n = c.next { o["next"] = n }
                if c.declined { o["declined"] = true }
                return o
            }]
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try Wire.json(j).write(to: codesInURL, options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch {
                Log.net("codes in: \(error)")
            }
        }
    }

    /// Extension: the code that came back for its piece `id`, if any yet.
    func codeIn(id: String, now: Date = Date()) -> CodeIn? {
        guard FileManager.default.fileExists(atPath: codesInURL.path) else { return nil }
        return withCodesLock { readCodesIn(now: now).first { $0.id == id } }
    }

    private func readCodesIn(now: Date) -> [CodeIn] {
        guard let d = try? Data(contentsOf: codesInURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1, let list = j["codes"] as? [Any] else { return [] }
        return list.compactMap { v -> CodeIn? in
            guard let o = v as? JSON, let id = o["id"] as? String, (1...64).contains(id.count),
                  let code = o["code"] as? String,
                  let until = (o["until"] as? NSNumber)?.doubleValue else { return nil }
            let declined = (o["declined"] as? NSNumber)?.boolValue == true
            guard declined || (6...8).contains(code.count) else { return nil }
            let c = CodeIn(id: id, code: code, next: o["next"] as? String, until: Date(timeIntervalSince1970: until),
                           declined: declined)
            // Spent two periods after its current code ends.
            return now.timeIntervalSince(c.until) < 60 ? c : nil
        }
    }
}

/// The AutoFill extension runs in its own process, with no session to
/// another device: after a fill of a login whose code needs two devices
/// it leaves this device's piece in the container, and posts a Darwin
/// notification so a running app sends it at once. The app also takes
/// them at launch and whenever it becomes active.
///
///   codes-out.json  {"v":1,"codes":[{"id","host","username","totp":{code_piece's totp},"at":<Unix seconds>}]}
extension SharedContainer {
    var codesOutURL: URL { dir.appendingPathComponent("codes-out.json") }
    private var codesOutLockURL: URL { dir.appendingPathComponent("codes-out.lock") }
    /// Pieces kept at most, the newest.
    static let maxCodesOut = 10

    /// The Darwin notification the extension posts. A sandboxed Mac app
    /// may only use names that start with its app group.
    static var codesOutNotification: String? {
        #if os(macOS)
        MacShared.appGroup.map { $0 + ".codes-out" }
        #else
        PhoneShared.appGroup + ".codes-out"
        #endif
    }

    /// Extension, after a fill of `found` (what was filled): the pieces of
    /// its codes (at most `CodePieces.maxPerGet`; a shared login's code and
    /// a whole code never) are left for the app, and the app is told.
    /// Returns how many were left.
    @discardableResult func addCodesOut(_ found: [FoundLogin], now: Date = Date(),
                                        notify: String? = SharedContainer.codesOutNotification) -> Int {
        addedCodesOut(found, now: now, notify: notify).count
    }

    /// `addCodesOut`, returning the pieces left (their ids are the ones
    /// the app sends them with, so a device that got one already drops it).
    /// `back`: the extension's code field waits for the code (`CodeIn`).
    @discardableResult func addedCodesOut(_ found: [FoundLogin], back: Bool = false, now: Date = Date(),
                                          notify: String? = SharedContainer.codesOutNotification) -> [CodeOut] {
        let new: [CodeOut] = found.filter { !$0.shared && $0.totp?.isPiece == true }.prefix(CodePieces.maxPerGet).compactMap { f in
            guard let t = f.totp else { return nil }
            let host = t.fixed ? f.site : (Sites.lookupHost(f.site) ?? f.site)
            return CodeOut(id: UUID().uuidString, host: host, username: f.username, totp: t, at: now, back: back && !t.fixed)
        }
        guard !new.isEmpty else { return [] }
        withCodesOutLock {
            let kept = readCodesOut(now: now)
            writeCodesOut(Array((kept + new).suffix(Self.maxCodesOut)))
        }
        if let name = notify {
            CFNotificationCenterPostNotification(CFNotificationCenterGetDarwinNotifyCenter(),
                                                 CFNotificationName(name as CFString), nil, nil, true)
        }
        return new
    }

    /// App: calls `f` (on the main queue) whenever the extension posts
    /// `name`, for as long as the returned object is kept.
    static func watchCodesOut(_ name: String? = SharedContainer.codesOutNotification,
                              _ f: @escaping @Sendable () -> Void) -> AnyObject? {
        guard let name else { return nil }
        return CodesOutWatch(name: name, f)
    }

    /// App: the pieces left by the extension within `CodePieces.keepFor`,
    /// oldest first; the file is deleted.
    func takeCodesOut(now: Date = Date()) -> [CodeOut] {
        guard FileManager.default.fileExists(atPath: codesOutURL.path) else { return [] }
        return withCodesOutLock {
            let out = readCodesOut(now: now)
            try? FileManager.default.removeItem(at: codesOutURL)
            return out
        }
    }

    private func readCodesOut(now: Date) -> [CodeOut] {
        guard let d = try? Data(contentsOf: codesOutURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1, let list = j["codes"] as? [Any] else { return [] }
        return list.compactMap { v -> CodeOut? in
            guard let o = v as? JSON, let id = o["id"] as? String, (1...64).contains(id.count),
                  let host = o["host"] as? String, (1...256).contains(host.count),
                  let username = o["username"] as? String, username.count <= 512,
                  let t = CodePieces.totp(o["totp"]), let at = (o["at"] as? NSNumber)?.doubleValue else { return nil }
            let when = Date(timeIntervalSince1970: at)
            let age = now.timeIntervalSince(when)
            guard age < CodePieces.keepFor, age > -60 else { return nil }
            return CodeOut(id: id, host: host, username: username, totp: t, at: when,
                           back: (o["back"] as? NSNumber)?.boolValue == true)
        }.suffix(Self.maxCodesOut)
    }

    private func writeCodesOut(_ list: [CodeOut]) {
        let j: JSON = ["v": 1, "codes": list.map { c -> JSON in
            var o: JSON = ["id": c.id, "host": c.host, "username": c.username, "totp": CodePieces.json(c.totp),
                           "at": c.at.timeIntervalSince1970]
            if c.back { o["back"] = true }
            return o
        }]
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try Wire.json(j).write(to: codesOutURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch {
            Log.net("codes out: \(error)")
        }
    }

    /// One reader or writer at a time, across the app and the extension.
    func withCodesLock<T>(_ f: () -> T) -> T { withCodesOutLock(f) }

    private func withCodesOutLock<T>(_ f: () -> T) -> T {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let fd = open(codesOutLockURL.path, O_CREAT | O_RDWR, 0o600)
        guard fd >= 0 else { return f() }
        defer { close(fd) }
        flock(fd, LOCK_EX)
        defer { flock(fd, LOCK_UN) }
        return f()
    }
}

/// One save made while locked that has not joined its vault yet, as the
/// locked home lists it. Never holds a password.
struct UnsyncedChange: Identifiable, Equatable, Sendable {
    /// The most notes one look opens.
    static let maxListed = 50

    let id = UUID()
    /// nil: saved without a note.
    let site: String?
    let username: String
    /// "add", "edit", "retire" (a member agent's), "passkey", "file", or "carried" (a copy of another
    /// device's save, `site` its name).
    let kind: String
    let at: Date
    /// Saved to the logins someone shared with this device: their owner gets it.
    let shared: Bool
    /// A copy this device holds for another device or a member, not its own save.
    var carried = false
    /// The waiting save it is the note of (`unsyncedRefs`): an open list drops the row when the save
    /// has gone to the vault. Empty for a row that is not a waiting save.
    var ref = ""
    /// The device it happened on, by name; empty when not known.
    var by = ""

    var what: String {
        switch kind {
        case "add": tr("Added")
        case "edit": tr("Edited")
        case "retire": tr("Retire asked")
        case "passkey": tr("Passkey added")
        case "file": tr("File added")
        case "carried": tr("Not in the vault yet")
        // On another device, told by an unlocked one (SPEC.md 6.26).
        case "review": tr("Waiting for review")
        case "used": by.isEmpty ? tr("Used") : tr("Used on {0}", by)
        default: tr("Saved change")
        }
    }

    /// A copy whose device is not known by name.
    static let otherDevice = shown("another device")

    /// The row's first line: the site, or for a copy "Saved on <name>",
    /// without a site (docs/APP-PROTOCOL.md "Two locked devices").
    var title: String {
        if kind == "carried" { return tr("Saved on {0}", site == nil || site == Self.otherDevice ? tr("another device") : site!) }
        return site ?? tr("Saved change")
    }

    /// "1 unsynced change", "3 unsynced changes".
    static func label(_ count: Int) -> String { trn(count, "{0} unsynced changes") }
}

/// A Darwin notification observer, removed when released.
final class CodesOutWatch: @unchecked Sendable {
    private let name: String
    private let f: @Sendable () -> Void

    init(name: String, _ f: @escaping @Sendable () -> Void) {
        self.name = name
        self.f = f
        CFNotificationCenterAddObserver(CFNotificationCenterGetDarwinNotifyCenter(), Unmanaged.passUnretained(self).toOpaque(),
                                        { _, observer, _, _, _ in
                                            guard let observer else { return }
                                            let w = Unmanaged<CodesOutWatch>.fromOpaque(observer).takeUnretainedValue()
                                            DispatchQueue.main.async { w.f() }
                                        }, name as CFString, nil, .deliverImmediately)
    }

    deinit {
        CFNotificationCenterRemoveObserver(CFNotificationCenterGetDarwinNotifyCenter(), Unmanaged.passUnretained(self).toOpaque(),
                                           CFNotificationName(name as CFString), nil)
    }
}

extension SharedContainer {
    private var ownNameURL: URL { deviceDir.appendingPathComponent("device-name") }

    /// This device's name as the app last said it (`noteOwnName`), for what
    /// runs without the app (the AutoFill extensions); empty before that.
    func ownName() -> String {
        DeviceNames.clean(try? String(contentsOf: ownNameURL, encoding: .utf8)) ?? ""
    }

    /// Kept so a login used while locked can say which device used it. Not a secret: the device says it in every session.
    func noteOwnName(_ name: String) {
        guard let n = DeviceNames.clean(name), n != ownName() else { return }
        try? Data(n.utf8).write(to: ownNameURL, options: .atomic)
    }
}
