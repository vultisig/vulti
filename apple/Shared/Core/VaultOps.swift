// Entry operations on top of the core's sync API. Everything that touches
// `UnlockedVault.sealEntry`, `reconcile` and `resolve` lives here.
import Foundation

enum VaultOps {
    static func now() -> UInt64 { UInt64(Date().timeIntervalSince1970) }

    static func newId() -> String { Wire.hex(Wire.random(16)) }

    /// Reads the vault, tidies the log and saves it.
    static func reconcile(_ unlocked: UnlockedVault, _ stored: StoredVault, store: VaultStore?) throws -> VaultContents {
        let contents = try unlocked.reconcile(vault: stored.vault, log: stored.log, now: now())
        try store?.saveLog(stored.log)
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

    static func delete(_ entry: Entry, _ unlocked: UnlockedVault, _ stored: StoredVault,
                       store: VaultStore?) throws -> VaultContents {
        try save(deletionMarker(entry), unlocked, stored, store: store)
    }

    /// A delete marker keeps the id (and dates); nothing readable stays.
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

    /// A locked device proposes a login (becomes an entry or a pending save
    /// at the next full unlock).
    static func lockedSave(_ entry: Entry, _ stored: StoredVault, store: VaultStore?) throws {
        stored.log.add(sealed: try stored.vault.sealEntry(entry: entry))
        try store?.saveLog(stored.log)
    }
}
