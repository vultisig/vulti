// An unlocked device's vault. Every log operation (local edits, a peer's
// delta, the summaries and deltas the link sends) goes through this actor,
// so they never interleave and "did my log change?" is well defined.
import Foundation

actor VaultSession {
    nonisolated let stored: StoredVault
    nonisolated let unlocked: UnlockedVault
    private let store: VaultStore?
    private(set) var contents: VaultContents
    /// Blob ids of live files whose blob is not on this device.
    private(set) var missing: Set<String> = []
    /// New contents, or a blob arrived (UI refresh, quick-store rebuild).
    private var onContents: (@Sendable (VaultContents, Set<String>) -> Void)?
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
        self.missing = Self.missing(contents, store)
    }

    private static func missing(_ c: VaultContents, _ store: VaultStore?) -> Set<String> {
        guard let blobs = store?.blobs else { return [] }
        return Set(blobs.missing(c.blobs))
    }

    /// New contents: work out what is missing, then tell the device.
    private func publish() {
        missing = Self.missing(contents, store)
        onContents?(contents, missing)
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
        publish()
    }

    func setOnContents(_ f: (@Sendable (VaultContents, Set<String>) -> Void)?) { onContents = f }
    func setOnLogChanged(_ f: (@Sendable () -> Void)?) { onLogChanged = f }

    // MARK: local operations

    /// Completed `keepDecoy` runs (tests).
    private(set) var decoyRuns = 0

    /// Brings the decoy vault up to date with what was just reconciled. A
    /// vault without a decoy gets one (one more save, which comes back here).
    func keepDecoy() {
        defer { decoyRuns += 1 }
        guard reconciled, let store else { return }
        do {
            if let record = try DecoyOps.keep(contents, unlocked, stored, store: store) { try save(record) }
        } catch {
            Log.net("decoy: \(error)")
        }
    }

    /// "Show in decoy" for one entry.
    func setDecoy(_ id: String, _ on: Bool) throws {
        if let record = try DecoyOps.toggled(contents, id: id, on: on) { try save(record) }
    }

    @discardableResult func save(_ entry: Entry) throws -> VaultContents {
        try mutate { try VaultOps.save(entry, $0, $1, store: $2) }
    }

    @discardableResult func saveAll(_ entries: [Entry]) throws -> VaultContents {
        try mutate { try VaultOps.saveAll(entries, $0, $1, store: $2) }
    }

    @discardableResult func delete(_ entry: Entry) throws -> VaultContents {
        try mutate { try VaultOps.delete(entry, $0, $1, store: $2) }
    }

    @discardableResult func resolve(_ p: PendingSave, _ r: SaveResolution) throws -> VaultContents {
        try mutate { try VaultOps.resolve(p, r, $0, $1, store: $2) }
    }

    // MARK: files

    /// Adds a file: the blob goes into the blob store, then its entry into
    /// the log. Returns the new entry.
    @discardableResult func addFile(_ data: Data, name: String, mime: String, label: String, notes: String) throws -> Entry {
        guard let blobs = store?.blobs else { throw StorageError(message: "No blob store") }
        let entry = try VaultFiles.seal(data, name: name, mime: mime, label: label, notes: notes, into: blobs)
        try save(entry)
        return entry
    }

    /// The decrypted file of `entry`.
    func fileData(_ entry: Entry) throws -> Data {
        guard let blobs = store?.blobs else { throw FileError.notHere }
        return try VaultFiles.open(entry, from: blobs)
    }

    /// A blob for the link to send, if this device holds it.
    nonisolated func blob(_ id: String) -> Data? { store?.blobs.read(id) }

    /// A blob the link received and checked against its id. Kept only if
    /// a live file still uses it.
    func store(blob: Data, id: String) throws {
        guard let blobs = store?.blobs, missing.contains(id) else { return }
        try blobs.write(id, blob)
        publish()
    }

    private func mutate(_ op: (UnlockedVault, StoredVault, VaultStore?) throws -> VaultContents) throws -> VaultContents {
        let before = try stored.log.summary()
        contents = try op(unlocked, stored, store)
        reconciled = true
        let changed = try stored.log.summary() != before
        publish()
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
        publish()
        if changed { onLogChanged?() }
        return result
    }
}
