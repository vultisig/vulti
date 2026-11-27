// iPhone: the files the app shares with its AutoFill extension through the
// App Group container. All of it is either opaque ciphertext (the quick
// store, sealed proposals) or public (the vault's public material); the
// key share never leaves the app's own keychain group.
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

    func vault() -> Vault? {
        (try? Data(contentsOf: vaultURL)).flatMap { try? Vault.fromBytes(bytes: $0) }
    }

    /// Extension: queue a sealed proposal (`Vault.sealEntry`).
    func addProposal(_ sealed: Data) throws {
        try FileManager.default.createDirectory(at: inboxURL, withIntermediateDirectories: true)
        try sealed.write(to: inboxURL.appendingPathComponent("\(UUID().uuidString).bin"),
                         options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// App: moves queued proposals into `log` (and saves it). Returns how many.
    @discardableResult func importProposals(into stored: StoredVault, store: VaultStore) throws -> Int {
        let files = (try? FileManager.default.contentsOfDirectory(at: inboxURL, includingPropertiesForKeys: nil)) ?? []
        let mine = files.filter { $0.pathExtension == "bin" }
        guard !mine.isEmpty else { return 0 }
        for f in mine {
            if let d = try? Data(contentsOf: f) { stored.log.add(sealed: d) }
        }
        try store.saveLog(stored.log)
        mine.forEach { try? FileManager.default.removeItem(at: $0) }
        return mine.count
    }

    func wipe() {
        for u in [quickURL, vaultURL, inboxURL] { try? FileManager.default.removeItem(at: u) }
    }
}
