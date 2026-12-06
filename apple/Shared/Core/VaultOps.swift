// Entry operations on top of the core's sync API. Everything that touches
// `UnlockedVault.sealEntry`, `reconcile` and `resolve` lives here.
import Foundation

/// Keeps a real vault's decoy vault in step with it (docs/APP-PROTOCOL.md
/// "The decoy vault").
enum DecoyOps {
    /// Run when a real vault is unlocked and after every change to its
    /// contents. Returns the record to save into the real vault when it has
    /// no decoy yet (or its record needs repair); otherwise makes this device's decoy vault hold exactly
    /// the chosen entries and returns nil. In the decoy vault it only makes
    /// sure the vault has a (hollow) decoy state, so both look the same.
    /// `realChanged`: the decoy's activity brought events into this vault's
    /// log (reconcile and save it then). `activityDone`: what the activity
    /// step last ran on in this session; it runs again only when that
    /// changes (it reads both vaults, and must not hold up the link).
    static func keep(_ contents: VaultContents, _ unlocked: UnlockedVault, _ stored: StoredVault,
                     store: VaultStore, realChanged: inout Bool, activityDone: inout String?) throws -> Entry? {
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
        // One-shot repair (remove once it has run): the version 3 migration
        // sealed the decoy record again as it was, so it still names the
        // version 1 decoy vault. Record the decoy slot's vault if this vault
        // opens it, else a new decoy vault (its entries are made again from
        // the chosen ones), keeping the chosen entries and settings.
        if (try? unlocked.openDecoy(decoy: Vault.fromBytes(bytes: state.vault))) == nil {
            let held = stored.decoySlot.flatMap { try? store.load($0, name: stored.name) }?.vault
            let usable = held.flatMap { (try? unlocked.openDecoy(decoy: $0)) != nil ? $0 : nil }
            var fixed = state
            fixed.vault = try (usable ?? unlocked.createDecoy(share: stored.share)).toBytes()
            fixed.updatedAt = max(now, state.updatedAt + 1)
            return try decoyEntry(state: fixed)
        }
        let vault = try Vault.fromBytes(bytes: state.vault)
        let existing = try? store.loadDecoy(of: stored, vault: state.vault)
        guard let decoy = existing ?? store.newDecoy(of: stored, vault: vault) else { return nil }
        // The chosen entries and, with "Use retired logins as decoy", every retired login.
        let shown = shows(contents.entries, state)
        let changed = try unlocked.openDecoy(decoy: vault)
            .mirror(vault: vault, log: decoy.log,
                    // The same devices and sync times as here: the decoy looks like any vault.
                    wanted: shown + contents.devices.map { deviceEntry(seen: $0) },
                    now: now)
        // Its activity: as many records as here, of the same size, with what
        // it may show; and what happened in it comes here.
        let what = ([Wire.hex(state.vault)] + contents.activity.map(\.id)
                    + shown.map { "\($0.id) \($0.host) \($0.username) \($0.password)" }).joined(separator: "\n")
        var decoyChanged = false
        if what != activityDone || existing == nil {
            let activity = try unlocked.keepDecoyActivity(vault: stored.vault, log: stored.log, decoy: vault, decoyLog: decoy.log,
                                                          device: stored.deviceId, wanted: shown, now: now)
            realChanged = activity.realChanged
            decoyChanged = activity.decoyChanged
            // The box learns the decoy's key and logins, so the decoy sees the
            // locked Gets it may see (main vault only; written only on change).
            if store.isMain(stored.vault) {
                let box = store.main.activityBox() ?? ActivityBox()
                if try unlocked.setActivityDecoy(activityBox: box, decoy: vault, wanted: shown) { try store.main.saveActivity(box) }
            }
            activityDone = what
        }
        if changed || decoyChanged || existing == nil { try store.save(decoy) }
        return nil
    }

    /// The record that puts entry `id` into the decoy or takes it out.
    static func toggled(_ contents: VaultContents, id: String, on: Bool) throws -> Entry? {
        guard var state = contents.decoy else { return nil }
        state.ids.removeAll { $0 == id }
        if on { state.ids.append(id) }
        return try decoyEntry(state: state)
    }

    /// Settings, "Use retired logins as decoy": the decoy record with it set,
    /// or nil if it already is. Saved like the marks, so it syncs.
    static func retiredSet(_ contents: VaultContents, on: Bool) throws -> Entry? {
        guard var state = contents.decoy, state.retired != on else { return nil }
        state.retired = on
        state.updatedAt = max(VaultOps.now(), state.updatedAt + 1)
        return try decoyEntry(state: state)
    }

    /// What the decoy vault shows (docs/SPEC.md 6.12): the entries chosen for
    /// it and, with `state.retired`, every retired login; never a file. Each
    /// as a copy that is not retired: in the decoy it is a login in use.
    static func shows(_ entries: [Entry], _ state: DecoyState) -> [Entry] {
        let ids = Set(state.ids)
        return entries.filter { !$0.deleted && $0.file == nil && (ids.contains($0.id) || (state.retired && $0.retiredAt != 0)) }
            .map { e in var c = e; c.retiredAt = 0; return c }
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
