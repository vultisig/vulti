// The main vault's files: the one vault Get, Add, Fill and Save use while
// locked (docs/APP-PROTOCOL.md "Vaults on a device"). On the iPhone they
// are in the App Group container, shared with the AutoFill extension. All
// of it is either opaque ciphertext (the quick store, sealed proposals) or
// public (the vault's public material); the key share never leaves the
// vault's slot. Nothing here says what the vault is called or whether the
// device holds others.
import CryptoKit
import Foundation

struct SharedContainer: Sendable {
    let dir: URL

    var quickURL: URL { dir.appendingPathComponent("quick.bin") }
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

    func vaultBytes() -> Data? { try? Data(contentsOf: vaultURL) }

    func vault() -> Vault? { vaultBytes().flatMap { try? Vault.fromBytes(bytes: $0) } }

    /// The 8-byte prefix that marks an inbox item with the vault it was
    /// sealed for, so a later main vault never takes another vault's saves.
    static func inboxMark(_ vaultBytes: Data) -> Data { Data(SHA256.hash(data: vaultBytes).prefix(8)) }

    /// A locked save: queues a sealed proposal (`Vault.sealEntry`) for the
    /// main vault. It joins the vault's log at that vault's next unlock.
    /// `noteKey`: this device's quick key (public half); with it a note
    /// saying what was saved is kept beside the item, for the locked home's
    /// list of unsynced changes.
    func addProposal(_ entry: Entry, noteKey: Data? = nil) throws {
        guard let bytes = vaultBytes() else { throw StorageError(message: "No vault") }
        let sealed = try Vault.fromBytes(bytes: bytes).sealEntry(entry: entry)
        try FileManager.default.createDirectory(at: inboxURL, withIntermediateDirectories: true)
        let item = inboxURL.appendingPathComponent("\(UUID().uuidString).bin")
        try (Self.inboxMark(bytes) + sealed).write(to: item, options: [.atomic, .completeFileProtectionUnlessOpen])
        // Its future entry id and its record id, so it does not count as a change from the other devices (SPEC.md 6.26).
        noteMine([acceptedEntryId(sealed: sealed), Self.recordId(sealed)])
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
        if let blob = entry.file?.blob { writeMeta(InboxMeta(blob: blob, carried: false), for: item) }
    }

    /// At unlock: moves the proposals queued for this vault into its log
    /// (and saves it). Returns how many. First the records the other devices
    /// sent while it was locked (its inbox log, docs/APP-PROTOCOL.md
    /// "Records while locked"), which then goes. A member's saves wait for
    /// the unlocked session's member checks (`UnlockedDevice`).
    @discardableResult func importProposals(into stored: StoredVault, store: VaultStore) throws -> Int {
        let vaultBytes = try stored.vault.toBytes()
        let mark = Self.inboxMark(vaultBytes)
        let merged = !stored.isDecoy && self.vaultBytes() == vaultBytes && mergeInboxLog(into: stored.log, vault: stored.vault)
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
            if merged { try store.saveLog(stored); dropInboxLog() }
            return 0
        }
        try store.saveLog(stored)
        if merged { dropInboxLog() }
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
                                      at: Date(timeIntervalSince1970: TimeInterval(n.at)), shared: shared)
            }
            // A copy without its note: still "Saved on" another device.
            return UnsyncedChange(site: carried ? UnsyncedChange.otherDevice : nil, username: "", kind: carried ? "carried" : "",
                                  at: Self.modified(item), shared: shared)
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
        for u in [quickURL, vaultURL, inboxURL, activityURL, usesURL] { try? FileManager.default.removeItem(at: u) }
        clearSyncFiles()
    }

    /// The logins someone shared with this device (docs/APP-PROTOCOL.md
    /// "Sharing"): the same files as a main vault's, for the owner's vault,
    /// in their own folder, so they sit beside a vault of this device's own.
    var member: SharedContainer { SharedContainer(dir: dir.appendingPathComponent("member", isDirectory: true)) }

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

/// One save made while locked that has not joined its vault yet, as the
/// locked home lists it. Never holds a password.
struct UnsyncedChange: Identifiable, Equatable, Sendable {
    /// The most notes one look opens.
    static let maxListed = 50

    let id = UUID()
    /// nil: saved without a note.
    let site: String?
    let username: String
    /// "add", "edit", "passkey", "file", or "carried" (a copy of another
    /// device's save, `site` its name).
    let kind: String
    let at: Date
    /// Saved to the logins someone shared with this device: their owner gets it.
    let shared: Bool

    var what: String {
        switch kind {
        case "add": "Added"
        case "edit": "Edited"
        case "passkey": "Passkey added"
        case "file": "File added"
        case "carried": "Not in the vault yet"
        default: "Saved change"
        }
    }

    /// A copy whose device is not known by name.
    static let otherDevice = "another device"

    /// The row's first line: the site, or for a copy "Saved on <name>",
    /// without a site (docs/APP-PROTOCOL.md "Two locked devices").
    var title: String {
        if kind == "carried" { return "Saved on \(site ?? Self.otherDevice)" }
        return site ?? "Saved change"
    }

    /// "1 unsynced change", "3 unsynced changes".
    static func label(_ count: Int) -> String { count == 1 ? "1 unsynced change" : "\(count) unsynced changes" }
}
