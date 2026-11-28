// An unlocked device's vault. Every log operation (local edits, a peer's
// delta, the summaries and deltas the link sends) goes through this actor,
// so they never interleave and "did my log change?" is well defined.
import Foundation

/// Mac: where an unlocked vault's packages for other accounts go.
struct ShareContext: Sendable {
    let folder: SharedFolder
    /// "Shared by": this account's name.
    let from: String
}

/// Set once, from any thread: the vault was locked.
final class ClosedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var closed = false
    var isSet: Bool { lock.withLock { closed } }
    func set() { lock.withLock { closed = true } }
}

actor VaultSession {
    /// Set at lock: the follow-up work still queued (activity, decoy,
    /// shares) must not write the slot any more, or it could put back what
    /// a later Add device or rename wrote.
    nonisolated let closed = ClosedFlag()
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
    /// What the decoy's activity was last kept for (`DecoyOps.keep`).
    private var decoyActivityDone: String?

    /// Brings the decoy vault up to date with what was just reconciled. A
    /// vault without a decoy gets one (one more save, which comes back here).
    func keepDecoy() {
        defer { decoyRuns += 1 }
        guard reconciled, !closed.isSet, let store else { return }
        do {
            let before = try stored.log.summary()
            var realChanged = false
            if let record = try DecoyOps.keep(contents, unlocked, stored, store: store, realChanged: &realChanged,
                                              activityDone: &decoyActivityDone) {
                try save(record)
            } else if realChanged {
                // What happened in the decoy vault came into this one.
                try mutate(since: before) { try VaultOps.reconcile($0, $1, store: $2) }
            }
        } catch {
            Log.net("decoy: \(error)")
        }
    }

    /// "Show in decoy" for one entry.
    func setDecoy(_ id: String, _ on: Bool) throws {
        if let record = try DecoyOps.toggled(contents, id: id, on: on) {
            try save(record)
            let shown = contents.decoy?.ids.count ?? 0
            note(activityEvent(kind: "decoy", site: "", name: "", count: UInt32(shown), at: VaultOps.now()))
        }
    }

    // MARK: activity (docs/SPEC.md 6.13)

    /// Events of this unlock waiting for the first reconcile.
    private var pendingActivity: [ActivityEvent] = []
    /// When the activity box last changed, as last read.
    private var boxRead: Date?
    /// Completed `keepActivity` runs that wrote something (tests).
    private(set) var activityWrites = 0

    /// Something that happened while unlocked: into this device's activity
    /// record, as soon as the vault is reconciled.
    func note(_ event: ActivityEvent) {
        pendingActivity.append(event)
        keepActivity()
    }

    /// Writes what is waiting and whatever the box holds that this vault
    /// can read (at unlock, and again whenever the box changed meanwhile,
    /// as a Mac's browser fill does). The box itself is never changed here,
    /// so a real and a decoy unlock leave it the same.
    func keepActivity() {
        guard reconciled, !closed.isSet else { return }
        var events = pendingActivity
        if let main = store?.main, let changed = main.activityChanged(), changed != boxRead {
            boxRead = changed
            if let box = main.activityBox() { events += unlocked.openActivityBox(activityBox: box, device: stored.deviceId) }
        }
        pendingActivity = []
        guard !events.isEmpty else { return }
        do {
            let before = try stored.log.summary()
            guard try unlocked.addActivity(vault: stored.vault, log: stored.log, device: stored.deviceId,
                                           events: events, now: VaultOps.now()) else { return }
            activityWrites += 1
            try mutate(since: before) { try VaultOps.reconcile($0, $1, store: $2) }
        } catch {
            Log.net("activity: \(error)")
        }
    }

    // MARK: sharing (docs/APP-PROTOCOL.md "Sharing")

    /// Mac: the shared folder for "mac" members, and the account name the
    /// packages there show. nil elsewhere.
    private var sharing: ShareContext?
    /// What was last written for each Mac member this session (so each is
    /// written once per unlock, then only when it changed).
    private var macWritten: [String: [String]] = [:]
    private var folderTakenIn = false
    /// The last package `seq`: every package is newer than the one before.
    private var lastSeq: UInt64 = 0

    func setSharing(_ c: ShareContext?) { sharing = c }

    /// Saves the state after `change`; a vault that never shared gets one.
    private func changeShared(_ change: (inout SharedState) -> Void) throws {
        var s = ShareOps.state(contents)
        change(&s)
        try save(ShareOps.record(s))
    }

    /// Share / Stop sharing for one entry.
    func setShared(_ id: String, _ on: Bool) throws {
        try changeShared { $0 = ShareOps.marked($0, id: id, on: on) }
    }

    /// Share all logins.
    func setShareAll(_ on: Bool) throws {
        guard ShareOps.state(contents).all != on else { return }
        try changeShared { $0.all = on }
    }

    /// Adds a member (a phone with the same identity, or the same Mac
    /// account, is replaced) and returns it as saved.
    @discardableResult func addMember(_ m: SharedMember) throws -> SharedMember {
        try changeShared { $0 = ShareOps.adding($0, m) }
        note(activityEvent(kind: "shared", site: "", name: m.name, count: 0, at: VaultOps.now()))
        keepShares()
        return m
    }

    /// Remove: a Mac account's package goes and its `.removed` file says so.
    func removeMember(_ id: String) throws {
        guard let m = ShareOps.state(contents).members.first(where: { $0.id == id }) else { return }
        try changeShared { $0.members.removeAll { $0.id == id } }
        note(activityEvent(kind: "unshared", site: "", name: m.name, count: 0, at: VaultOps.now()))
        macWritten[id] = nil
        if m.kind == "mac", let folder = sharing?.folder {
            folder.removeMember(m.uid, mark: ShareOps.mark(try stored.vault.toBytes()))
        }
    }

    /// A member's saves (docs/APP-PROTOCOL.md "The owner taking in a
    /// member's saves"): each joins the log and, unless everything is
    /// shared, its accepted id is marked as shared; then one reconcile.
    func takeIn(_ saves: [Data], from member: String = "") throws {
        let saves = saves.filter { !$0.isEmpty && $0.count <= ShareOps.maxSave }
        guard !saves.isEmpty else { return }
        var state = ShareOps.state(contents)
        try mutate { unlocked, stored, store in
            saves.forEach { stored.log.add(sealed: $0) }
            guard !state.all else { return try VaultOps.reconcile(unlocked, stored, store: store) }
            for save in saves {
                let id = acceptedEntryId(sealed: save)
                if !state.ids.contains(id) { state.ids.append(id) }
            }
            return try VaultOps.save(try ShareOps.record(state), unlocked, stored, store: store)
        }
        note(activityEvent(kind: "saves_taken", site: "", name: member, count: UInt32(saves.count), at: VaultOps.now()))
    }

    /// The sealed package for `member` from what this vault holds now.
    /// `after`: the `seq` the member says it holds; the package is newer
    /// than that too, so an unlock within the same second still counts.
    func sharePackage(for member: SharedMember, from: String, after: UInt64 = 0) throws -> Data {
        let seq = max(VaultOps.now(), lastSeq + 1, after + 1)
        lastSeq = seq
        return try ShareOps.package(contents, vault: stored.vault, roster: stored.roster, member: member,
                                    from: from, seq: seq)
    }

    /// Mac: after every change, and once at unlock, each Mac member's
    /// package is written if its logins or the member list changed (always
    /// once per unlock), and any `.removed` for it goes; an account that
    /// is no longer a member (removed on another device too) gets its
    /// `.removed`. The first run also takes in the shared inbox.
    func keepShares() {
        guard reconciled, !closed.isSet, let ctx = sharing else { return }
        do {
            if !folderTakenIn {
                folderTakenIn = true
                try takeInFolder()
            }
            let mark = ShareOps.mark(try stored.vault.toBytes())
            let state = ShareOps.state(contents)
            let macs = state.members.filter { $0.kind == "mac" }
            let logins = ShareOps.logins(contents)
            let what = logins.map { "\($0.id) \($0.host) \($0.username) \($0.password) \(String(describing: $0.totp))" }
                + state.members.map { "member \($0.id)" }
            for m in macs {
                if macWritten[m.id] != what + [Wire.b64(m.key)] {
                    try ctx.folder.writePackage(try sharePackage(for: m, from: ctx.from), member: m.uid, mark: mark)
                    macWritten[m.id] = what + [Wire.b64(m.key)]
                } else {
                    ctx.folder.clearRemoved(member: m.uid, mark: mark)
                }
            }
            for uid in ctx.folder.packaged(mark: mark) where !macs.contains(where: { $0.uid == uid }) {
                ctx.folder.removeMember(uid, mark: mark)
            }
        } catch {
            Log.net("share: \(error)")
        }
    }

    /// Mac, at unlock and when the app comes to the front: every save in
    /// `inbox/<mark>/` owned by a current Mac member is taken in, then
    /// deleted. Returns how many.
    @discardableResult func takeInFolder() throws -> Int {
        guard reconciled, let ctx = sharing else { return 0 }
        let uids = Set(ShareOps.state(contents).members.filter { $0.kind == "mac" }.map(\.uid))
        guard !uids.isEmpty else { return 0 }
        let files = ctx.folder.inbox(mark: ShareOps.mark(try stored.vault.toBytes()), from: uids)
        guard !files.isEmpty else { return 0 }
        try takeIn(files.map(\.save))
        files.forEach { ctx.folder.remove($0.url) }
        return files.count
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

    private func mutate(since: Data? = nil,
                        _ op: (UnlockedVault, StoredVault, VaultStore?) throws -> VaultContents) throws -> VaultContents {
        let before = try since ?? stored.log.summary()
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
