// Entry operations on top of the core's sync API. Everything that touches
// `UnlockedVault.sealEntry`, `reconcile` and `resolve` lives here.
import Foundation

/// Keeps a real vault's decoy vault in step with it (docs/APP-PROTOCOL.md
/// "The decoy vault").
enum DecoyOps {
    /// Run when a real vault is unlocked and after every change to its
    /// contents. Returns the record to save into the real vault when it has
    /// no decoy yet; otherwise makes this device's decoy vault hold exactly
    /// the chosen entries and returns nil. In the decoy vault it only makes
    /// sure the vault has a (hollow) decoy state, so both look the same.
    static func keep(_ contents: VaultContents, _ unlocked: UnlockedVault, _ stored: StoredVault,
                     store: VaultStore) throws -> Entry? {
        let now = VaultOps.now()
        if stored.isDecoy {
            // The decoy vault looks like any vault: it has a decoy state of
            // its own, with nothing behind it.
            guard contents.decoy == nil else { return nil }
            return try decoyEntry(state: DecoyState(vault: Data(), ids: [], createdAt: now, updatedAt: now))
        }
        guard stored.decoySlot != nil else { return nil }
        guard let state = contents.decoy else {
            // A decoy vault already here from setup is this vault's: record
            // that one, so devices do not each make their own.
            if let slot = stored.decoySlot, let held = try? store.load(slot, name: stored.name),
               (try? unlocked.openDecoy(decoy: held.vault)) != nil {
                return try decoyEntry(state: DecoyState(vault: try held.vault.toBytes(), ids: [], createdAt: now, updatedAt: now))
            }
            let vault = try unlocked.createDecoy(share: stored.share)
            return try decoyEntry(state: DecoyState(vault: try vault.toBytes(), ids: [], createdAt: now, updatedAt: now))
        }
        let vault = try Vault.fromBytes(bytes: state.vault)
        let existing = try? store.loadDecoy(of: stored, vault: state.vault)
        guard let decoy = existing ?? store.newDecoy(of: stored, vault: vault) else { return nil }
        let ids = Set(state.ids)
        let changed = try unlocked.openDecoy(decoy: vault)
            .mirror(vault: vault, log: decoy.log,
                    // The same devices and sync times as here: the decoy looks like any vault.
                    wanted: contents.entries.filter { ids.contains($0.id) } + contents.devices.map { deviceEntry(seen: $0) },
                    now: now)
        if changed || existing == nil { try store.save(decoy) }
        return nil
    }

    /// The record that puts entry `id` into the decoy or takes it out.
    static func toggled(_ contents: VaultContents, id: String, on: Bool) throws -> Entry? {
        guard var state = contents.decoy else { return nil }
        state.ids.removeAll { $0 == id }
        if on { state.ids.append(id) }
        return try decoyEntry(state: state)
    }
}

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
    /// drop. An item's fields go.
    static func deletionMarker(_ entry: Entry) -> Entry {
        var e = entry
        e.deleted = true
        e.item = nil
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
