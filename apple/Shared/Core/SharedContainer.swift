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

    func publish(_ vault: Vault) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try vault.toBytes().write(to: vaultURL, options: .atomic)
    }

    func vaultBytes() -> Data? { try? Data(contentsOf: vaultURL) }

    func vault() -> Vault? { vaultBytes().flatMap { try? Vault.fromBytes(bytes: $0) } }

    /// Marks an inbox item with the vault it was sealed for, so a later
    /// main vault never takes another vault's saves.
    private static func mark(_ vaultBytes: Data) -> Data { Data(SHA256.hash(data: vaultBytes).prefix(8)) }

    /// A locked save: queues a sealed proposal (`Vault.sealEntry`) for the
    /// main vault. It joins the vault's log at that vault's next unlock.
    func addProposal(_ entry: Entry) throws {
        guard let bytes = vaultBytes() else { throw StorageError(message: "No vault") }
        let sealed = try Vault.fromBytes(bytes: bytes).sealEntry(entry: entry)
        try FileManager.default.createDirectory(at: inboxURL, withIntermediateDirectories: true)
        try (Self.mark(bytes) + sealed).write(to: inboxURL.appendingPathComponent("\(UUID().uuidString).bin"),
                                              options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// At unlock: moves the proposals queued for this vault into its log
    /// (and saves it). Returns how many.
    @discardableResult func importProposals(into stored: StoredVault, store: VaultStore) throws -> Int {
        let mark = Self.mark(try stored.vault.toBytes())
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
        for u in [quickURL, vaultURL, inboxURL] { try? FileManager.default.removeItem(at: u) }
    }
}
