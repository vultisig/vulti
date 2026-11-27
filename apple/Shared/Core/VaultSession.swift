// An unlocked device's vault. Every log operation (local edits, a peer's
// delta, the summaries and deltas the link sends) goes through this actor,
// so they never interleave and "did my log change?" is well defined.
import Foundation

actor VaultSession {
    nonisolated let stored: StoredVault
    nonisolated let unlocked: UnlockedVault
    private let store: VaultStore?
    private(set) var contents: VaultContents
    /// New contents after any change (UI refresh, quick-store rebuild).
    private var onContents: (@Sendable (VaultContents) -> Void)?
    /// The log's summary changed because of a local operation or a
    /// reconcile (the link sends `changed`).
    private var onLogChanged: (@Sendable () -> Void)?

    private init(stored: StoredVault, unlocked: UnlockedVault, store: VaultStore?, contents: VaultContents,
                 reconciled: Bool) {
        self.reconciled = reconciled
        self.stored = stored
        self.unlocked = unlocked
        self.store = store
        self.contents = contents
    }

    /// False until the first reconcile. With a link, that is after the
    /// peer's first delta: reconciling earlier would accept a locked save
    /// as a new entry because the entry it changes has not arrived yet.
    private(set) var reconciled = false

    /// `reconcileNow`: no link (setup), reconcile at once. With a link,
    /// pass false; `receive(delta:)` or `reconcileIfNeeded()` does it.
    static func open(stored: StoredVault, unlocked: UnlockedVault, store: VaultStore?,
                     reconcileNow: Bool = true) throws -> VaultSession {
        let empty = VaultContents(entries: [], pending: [], accepted: 0, dropped: 0)
        let c = reconcileNow ? try VaultOps.reconcile(unlocked, stored, store: store) : empty
        return VaultSession(stored: stored, unlocked: unlocked, store: store, contents: c, reconciled: reconcileNow)
    }

    /// The link ended before any delta arrived: show what this device has.
    func reconcileIfNeeded() throws {
        guard !reconciled else { return }
        contents = try VaultOps.reconcile(unlocked, stored, store: store)
        reconciled = true
        onContents?(contents)
    }

    func setOnContents(_ f: (@Sendable (VaultContents) -> Void)?) { onContents = f }
    func setOnLogChanged(_ f: (@Sendable () -> Void)?) { onLogChanged = f }

    // MARK: local operations

    @discardableResult func save(_ entry: Entry) throws -> VaultContents {
        try mutate { try VaultOps.save(entry, $0, $1, store: $2) }
    }

    @discardableResult func delete(_ entry: Entry) throws -> VaultContents {
        try mutate { try VaultOps.delete(entry, $0, $1, store: $2) }
    }

    @discardableResult func resolve(_ p: PendingSave, _ r: SaveResolution) throws -> VaultContents {
        try mutate { try VaultOps.resolve(p, r, $0, $1, store: $2) }
    }

    private func mutate(_ op: (UnlockedVault, StoredVault, VaultStore?) throws -> VaultContents) throws -> VaultContents {
        let before = try stored.log.summary()
        contents = try op(unlocked, stored, store)
        reconciled = true
        let changed = try stored.log.summary() != before
        onContents?(contents)
        if changed { onLogChanged?() }
        return contents
    }

    // MARK: sync

    func summary() throws -> Data { try stored.log.summary() }

    func delta(for theirSummary: Data) throws -> Data { try stored.log.deltaFor(theirSummary: theirSummary) }

    /// A peer's delta: apply, reconcile, save, refresh. Reports a log change
    /// only when the reconcile itself changed the log (the applied records
    /// came from the peer, who already has them).
    @discardableResult func receive(delta: Data) throws -> SyncResult {
        let result = try stored.log.apply(vault: stored.vault, delta: delta)
        let before = try stored.log.summary()
        contents = try VaultOps.reconcile(unlocked, stored, store: store)
        reconciled = true
        let changed = try stored.log.summary() != before
        onContents?(contents)
        if changed { onLogChanged?() }
        return result
    }
}
