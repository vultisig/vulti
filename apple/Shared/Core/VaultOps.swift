// Entry operations on top of the core's sync API. Everything that touches
// `UnlockedVault.sealEntry`, `reconcile` and `resolve` lives here.
import Foundation

enum VaultOps {
    static func now() -> UInt64 { UInt64(Date().timeIntervalSince1970) }

    static func newId() -> String { Wire.hex(Wire.random(16)) }

    /// Reads the vault, tidies the log and saves it. The blobs of deleted
    /// files leave this device.
    static func reconcile(_ unlocked: UnlockedVault, _ stored: StoredVault, store: VaultStore?) throws -> VaultContents {
        let contents = try unlocked.reconcile(vault: stored.vault, log: stored.log, now: now())
        try store?.saveLog(stored)
        if let blobs = store?.blobs { contents.goneBlobs.forEach { blobs.delete($0) } }
        return contents
    }

    /// Save (add or edit) while unlocked.
    static func save(_ entry: Entry, _ unlocked: UnlockedVault, _ stored: StoredVault,
                     store: VaultStore?) throws -> VaultContents {
        var e = entry
        e.updatedAt = max(now(), entry.updatedAt + 1)
        stored.log.add(sealed: try unlocked.sealEntry(vault: stored.vault, entry: e))
        return try reconcile(unlocked, stored, store: store)
    }

    /// Add many new entries (an import): sealed one by one, reconciled and
    /// saved once.
    static func saveAll(_ entries: [Entry], _ unlocked: UnlockedVault, _ stored: StoredVault,
                        store: VaultStore?) throws -> VaultContents {
        for entry in entries {
            var e = entry
            e.updatedAt = max(now(), entry.updatedAt + 1)
            stored.log.add(sealed: try unlocked.sealEntry(vault: stored.vault, entry: e))
        }
        return try reconcile(unlocked, stored, store: store)
    }

    static func delete(_ entry: Entry, _ unlocked: UnlockedVault, _ stored: StoredVault,
                       store: VaultStore?) throws -> VaultContents {
        try save(deletionMarker(entry), unlocked, stored, store: store)
    }

    /// A delete marker keeps the id (and dates); nothing readable stays.
    /// A file's marker keeps `file`, so every device learns which blob to
    /// drop.
    static func deletionMarker(_ entry: Entry) -> Entry {
        var e = entry
        e.deleted = true
        e.host = ""
        e.username = ""
        e.password = ""
        e.notes = ""
        e.quick = false
        return e
    }

    static func resolve(_ pending: PendingSave, _ resolution: SaveResolution, _ unlocked: UnlockedVault,
                        _ stored: StoredVault, store: VaultStore?) throws -> VaultContents {
        try unlocked.resolve(vault: stored.vault, log: stored.log, record: pending.record,
                             resolution: resolution, now: now())
        return try reconcile(unlocked, stored, store: store)
    }
}
