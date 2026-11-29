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
    func addProposal(_ entry: Entry) throws {
        guard let bytes = vaultBytes() else { throw StorageError(message: "No vault") }
        let sealed = try Vault.fromBytes(bytes: bytes).sealEntry(entry: entry)
        try FileManager.default.createDirectory(at: inboxURL, withIntermediateDirectories: true)
        try (Self.inboxMark(bytes) + sealed).write(to: inboxURL.appendingPathComponent("\(UUID().uuidString).bin"),
                                              options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// At unlock: moves the proposals queued for this vault into its log
    /// (and saves it). Returns how many.
    @discardableResult func importProposals(into stored: StoredVault, store: VaultStore) throws -> Int {
        let mark = Self.inboxMark(try stored.vault.toBytes())
        let files = (try? FileManager.default.contentsOfDirectory(at: inboxURL, includingPropertiesForKeys: nil)) ?? []
        var mine: [URL] = []
        for f in files where f.pathExtension == "bin" {
            guard let d = try? Data(contentsOf: f), d.count > mark.count, d.prefix(mark.count) == mark else { continue }
            stored.log.add(sealed: Data(d.dropFirst(mark.count)))
            mine.append(f)
        }
        guard !mine.isEmpty else { return 0 }
        try store.saveLog(stored)
        mine.forEach { try? FileManager.default.removeItem(at: $0) }
        return mine.count
    }

    func wipe() {
        for u in [quickURL, vaultURL, inboxURL, activityURL] { try? FileManager.default.removeItem(at: u) }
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
