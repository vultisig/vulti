// An unlocked device's vault. Every log operation (local edits, a peer's
// delta, the summaries and deltas the link sends) goes through this actor,
// so they never interleave and "did my log change?" is well defined.
import CryptoKit
import Foundation

/// Mac: where an unlocked vault's packages for other accounts go.
struct ShareContext: Sendable {
    let folder: SharedFolder
    /// "Shared by": this account's name.
    let from: String
    /// A digest as this version of Vulti makes it; the harness stands in for another version's.
    var digested: @Sendable (String) -> String = { $0 }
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
    /// reconcile (each open link sends `changed`). By link.
    private var onLogChanged: [UUID: @Sendable () -> Void] = [:]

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
        // With a link the list still shows at once: what this device
        // holds, read from a copy of the log, so nothing is accepted or
        // saved before the peer's first delta (see `reconciled`).
        let c = reconcileNow
            ? try VaultOps.reconcile(unlocked, stored, store: store)
            : try unlocked.reconcile(vault: stored.vault, log: try VaultLog.fromBytes(bytes: try stored.log.toBytes()),
                                     now: VaultOps.now())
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
    /// A link's `changed` hook; nil removes it. Several links may be open
    /// at once (an unlock, and automatic links with the vault's other
    /// devices).
    func setOnLogChanged(_ id: UUID, _ f: (@Sendable () -> Void)?) {
        onLogChanged[id] = f
        if f == nil { pushed[id] = nil }
    }

    private func logChanged() { onLogChanged.values.forEach { $0() } }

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
            noteDecoyShows()
        }
    }

    /// Settings, "Use retired logins as decoy".
    func setDecoyRetired(_ on: Bool) throws {
        if let record = try DecoyOps.retiredSet(contents, on: on) {
            try save(record)
            noteDecoyShows()
        }
    }

    /// Activity: "Decoy now shows N logins".
    private func noteDecoyShows() {
        let shown = contents.decoy.map { DecoyOps.shows(contents.entries, $0).count } ?? 0
        note(activityEvent(kind: "decoy", site: "", name: "", count: UInt32(shown), at: VaultOps.now()))
    }

    // MARK: activity (docs/SPEC.md 6.19)

    /// Events of this unlock waiting for the first reconcile.
    private var pendingActivity: [ActivityEvent] = []
    /// When the activity box last changed, as last read.
    private var boxRead: Date?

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
            if let box = main.activityBox() {
                events += takeUsed(unlocked.openActivityBox(activityBox: box, device: stored.deviceId))
            }
        }
        pendingActivity = []
        guard !events.isEmpty else { return }
        do {
            let before = try stored.log.summary()
            guard try unlocked.addActivity(vault: stored.vault, log: stored.log, device: stored.deviceId,
                                           events: events, now: VaultOps.now()) else { return }
            try mutate(since: before) { try VaultOps.reconcile($0, $1, store: $2) }
        } catch {
            Log.net("activity: \(error)")
        }
    }

    /// Logins used while locked, here or on another device (`used` events),
    /// by entry id to when: into Recent (`UnlockedDevice`).
    private var onUsed: (@Sendable ([String: UInt64]) -> Void)?

    func setOnUsed(_ f: (@Sendable ([String: UInt64]) -> Void)?) { onUsed = f }

    /// A login filled while locked on a site it is not saved for
    /// (`EntryList.altSiteEvent`): that site joins its alternate sites.
    /// Returns how many logins changed.
    @discardableResult func addAltSite(site: String, username: String, alt: String) -> Int {
        guard reconciled, !closed.isSet else { return 0 }
        let changed = EntryList.logins(contents.entries, site: site, username: username)
            .compactMap { EntryList.addingAltSite($0, alt) }
        guard !changed.isEmpty else { return 0 }
        do { try saveAll(changed) } catch { Log.net("alternate site: \(error)"); return 0 }
        return changed.count
    }

    /// What a box held: logins used while locked (`EntryList.usedEvent`:
    /// site and username) go into Recent, never into the activity log;
    /// returns the rest. A use matches every live login of its site (by
    /// `normalizeHost`) with that username and a password.
    private func takeUsed(_ all: [ActivityEvent]) -> [ActivityEvent] {
        // Alternate sites first (SPEC.md 6.32): never shown as activity either.
        for a in all where a.kind == EntryList.altSiteEvent {
            let parts = a.site.split(separator: " ").map(String.init)
            if parts.count == 2 { addAltSite(site: parts[0], username: a.name, alt: parts[1]) }
        }
        let events = all.filter { $0.kind != EntryList.altSiteEvent }
        let uses = events.filter { $0.kind == EntryList.usedEvent }
        guard !uses.isEmpty else { return events }
        var at: [String: UInt64] = [:]
        for u in uses {
            guard let key = try? normalizeHost(host: u.site) else { continue }
            for e in contents.entries where !e.deleted && e.retiredAt == 0 && e.username == u.name && !e.password.isEmpty
                && (try? normalizeHost(host: e.host)) == key && (at[e.id] ?? 0) < u.at {
                at[e.id] = u.at
            }
        }
        if !at.isEmpty { onUsed?(at) }
        return events.filter { $0.kind != EntryList.usedEvent }
    }

    /// Other devices' boxes as last read (a hash), by device id: each is
    /// opened again only when it changed.
    private var peerBoxRead: [UInt8: Data] = [:]

    /// Another device's activity box, as a session passed it while that
    /// device was locked (docs/APP-PROTOCOL.md "Activity while locked"):
    /// what it holds goes into this vault now, as if that device had
    /// unlocked, and shows only once when it does (events are kept once by
    /// id). Nothing before the first reconcile: the next upkeep reads it.
    func takeActivityBox(_ bytes: Data, device: UInt8) {
        guard reconciled, !closed.isSet, !stored.isDecoy, device >= 1, device != stored.deviceId else { return }
        let h = Data(SHA256.hash(data: bytes))
        if peerBoxRead[device] == h { return }
        peerBoxRead[device] = h
        guard let box = try? ActivityBox.fromBytes(bytes: bytes) else { return }
        let rest = takeUsed(unlocked.openActivityBox(activityBox: box, device: device))
        guard !rest.isEmpty else { return }
        pendingActivity += rest
        keepActivity()
    }

    // MARK: sharing (docs/APP-PROTOCOL.md "Sharing")

    /// Mac: the shared folder for "mac" members, and the account name the
    /// packages there show. nil elsewhere.
    private var sharing: ShareContext?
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

    /// What `member` gets changed by `change` (nil: the default). A member
    /// without its own choice is given one (`setMemberShare`).
    private func changeShare(member: String?, _ change: (SharedState) -> SharedState) throws {
        guard let member else { return try changeShared { $0 = change($0) } }
        let mine = ShareOps.state(contents, member: member)
        let next = change(mine)
        guard next != mine else { return }
        try changeShared { $0 = setMemberShare(state: $0, memberId: member, share: next) }
    }

    /// Share / Stop sharing for one entry, in the default or for `member`.
    func setShared(_ id: String, _ on: Bool, member: String? = nil) throws {
        try changeShare(member: member) { ShareOps.marked($0, id: id, on: on) }
    }

    /// A whole kind's switch (`shareKinds()`; "login" is every login).
    func setShareKind(_ kind: String, _ on: Bool, member: String? = nil) throws {
        guard ShareOps.isOn(ShareOps.state(contents, member: member), kind: kind) != on else { return }
        try changeShare(member: member) { ShareOps.switched($0, kind: kind, on: on) }
    }

    /// Everything: every kind's switch at once.
    func setShareEverything(_ on: Bool, member: String? = nil) throws {
        let s = ShareOps.state(contents, member: member)
        guard ShareOps.everything(s, on: on) != s else { return }
        try changeShare(member: member) { ShareOps.everything($0, on: on) }
    }

    /// A member gets its own choice (starting as the default), or the default again.
    func setOwnChoice(_ member: String, _ on: Bool) throws {
        let s = ShareOps.state(contents)
        let next = shareOwnChoice(state: s, memberId: member, on: on)
        guard next != s else { return }
        try changeShared { $0 = shareOwnChoice(state: $0, memberId: member, on: on) }
    }

    /// A bot's Logins: Ask first (`on`) or Always available (SPEC.md 6.33).
    func setAskFirst(_ member: String, _ on: Bool) throws {
        let s = ShareOps.state(contents)
        guard ShareOps.askFirst(s, member: member, on) != s else { return }
        try changeShared { $0 = ShareOps.askFirst($0, member: member, on) }
    }

    /// Under Ask first, login `id` stays Always available for the bot, or not.
    func setAlwaysAvailable(_ member: String, id: String, _ on: Bool) throws {
        let s = ShareOps.state(contents)
        guard ShareOps.alwaysAvailable(s, member: member, id: id, on) != s else { return }
        try changeShared { $0 = ShareOps.alwaysAvailable($0, member: member, id: id, on) }
    }

    /// What the owner allowed a bot, kept in the sharing record: every device
    /// of the owner knows it, after a restart too.
    func saveGrant(_ member: String, _ g: LoginAsks.Grant) throws {
        guard ShareOps.state(contents).members.contains(where: { m in
            m.id == member && m.agent && !m.grants.contains { $0.id == g.id }
        }) else { return }
        let kept = MemberGrant(id: g.id, ids: g.ids, keys: UInt32(g.keys), purpose: g.purpose,
                               at: UInt64(max(0, g.at.timeIntervalSince1970)), until: UInt64(g.until.timeIntervalSince1970))
        try changeShared { s in
            guard let i = s.members.firstIndex(where: { $0.id == member }) else { return }
            s.members[i].grants.append(kept)
        }
    }

    /// End access: grant `id` is over, for every device of the owner.
    func endGrant(_ id: String) throws {
        guard ShareOps.state(contents).members.contains(where: { $0.grants.contains { $0.id == id && !$0.ended } }) else { return }
        try changeShared { s in
            for i in s.members.indices {
                for j in s.members[i].grants.indices where s.members[i].grants[j].id == id { s.members[i].grants[j].ended = true }
            }
        }
    }

    /// Adds a member (a phone with the same identity, or the same Mac
    /// account, is replaced) and returns it as saved.
    @discardableResult func addMember(_ m: SharedMember) throws -> SharedMember {
        try changeShared { $0 = ShareOps.adding($0, m) }
        note(activityEvent(kind: "shared", site: "", name: m.name, count: 0, at: VaultOps.now()))
        keepShares()
        return m
    }

    /// A member's device made a new quick key (the same device identity):
    /// only its key changes. Returns the member as it is now.
    @discardableResult func updateMemberKey(_ id: String, _ key: Data) throws -> SharedMember? {
        var out: SharedMember?
        try changeShared { s in
            guard let i = s.members.firstIndex(where: { $0.id == id }) else { return }
            s.members[i].key = key
            out = s.members[i]
        }
        keepShares()
        return out
    }

    /// Remove: a Mac account's package goes and its `.removed` file says so.
    func removeMember(_ id: String) throws {
        guard let m = ShareOps.state(contents).members.first(where: { $0.id == id }) else { return }
        try changeShared { $0.members.removeAll { $0.id == id } }
        note(activityEvent(kind: "unshared", site: "", name: m.name, count: 0, at: VaultOps.now()))
        if m.kind == "mac", let folder = sharing?.folder {
            folder.removeMember(m.uid, mark: ShareOps.mark(try stored.vault.toBytes()))
        }
    }

    /// A member's saves (docs/APP-PROTOCOL.md "The owner taking in a
    /// member's saves"): each joins the log and its accepted id is marked as
    /// shared with that member (`shareMemberSaves`: its own choice if it has
    /// one, else the default, unless that shares every login); then one
    /// reconcile. `memberId` empty: not known, the default.
    func takeIn(_ saves: [Data], from member: String = "", memberId: String = "") throws {
        let saves = saves.filter { !$0.isEmpty && $0.count <= ShareOps.maxSave }
        guard !saves.isEmpty else { return }
        let state = ShareOps.state(contents)
        let theirs = ShareOps.state(contents, member: memberId.isEmpty ? nil : memberId)
        let entries = contents.entries
        try mutate { unlocked, stored, store in
            // A save that would change a login that is not shared with it is dropped.
            let saves = saves.filter { unlocked.memberSaveAllowed(sealed: $0, entries: entries, shared: theirs) }
            guard !saves.isEmpty else { return try VaultOps.reconcile(unlocked, stored, store: store) }
            saves.forEach { stored.log.add(sealed: $0) }
            let next = shareMemberSaves(state: state, memberId: memberId, accepted: saves.map { unlocked.acceptedIdOf(sealed: $0) })
            guard next != state else { return try VaultOps.reconcile(unlocked, stored, store: store) }
            return try VaultOps.save(try ShareOps.record(next), unlocked, stored, store: store)
        }
        note(activityEvent(kind: "saves_taken", site: "", name: member, count: UInt32(saves.count), at: VaultOps.now()))
    }

    /// A locked device's inbox, delivered by automatic sync
    /// (docs/APP-PROTOCOL.md "A locked device of the vault"): items marked
    /// with this vault join the log, then one reconcile, as when the inbox
    /// is merged at an unlock. Others are ignored. Returns how many.
    @discardableResult func takeInInbox(_ items: [Data]) throws -> Int {
        let prefix = SharedContainer.inboxMark(try stored.vault.toBytes())
        let saves = items.filter { $0.count > prefix.count && $0.prefix(prefix.count) == prefix }
            .map { Data($0.dropFirst(prefix.count)) }
            .filter { $0.count <= ShareOps.maxSave }
        guard !saves.isEmpty else { return 0 }
        try mutate { unlocked, stored, store in
            saves.forEach { stored.log.add(sealed: $0) }
            return try VaultOps.reconcile(unlocked, stored, store: store)
        }
        return saves.count
    }

    /// A sealed package with its `seq` and the `sharedDigest` it was built
    /// from (a member's `synced`, a Mac member's `sent`).
    struct SealedShare: Sendable {
        let bytes: Data
        let seq: UInt64
        let digest: String
        /// The vault log's version it was made from.
        var version: UInt64 = 0
        /// `sharedBlobs` of the same state and entries (`share_package`'s `blobs`).
        var blobs: [String] = []
    }

    /// The sealed package for `member` from what this vault holds now, and
    /// what the owner records about it: both from the same state and
    /// entries. `after`: the `seq` the member says it holds; the package is
    /// newer than that too, so an unlock within the same second still counts.
    func sealShare(for member: SharedMember, from: String, after: UInt64 = 0) throws -> SealedShare {
        let seq = max(VaultOps.now(), lastSeq + 1, after + 1)
        lastSeq = seq
        let version = stored.log.version()
        let bytes = try ShareOps.package(contents, vault: stored.vault, roster: stored.roster, member: member,
                                         from: from, seq: seq, version: version, noteKeys: ShareOps.noteKeys(main: store?.main))
        return SealedShare(bytes: bytes, seq: seq, digest: ShareOps.digest(contents, member: member.id), version: version,
                           blobs: ShareOps.blobs(contents, member: member.id))
    }

    /// A member's tracking (`lastSeen`, `synced`, `syncedVersion`, `sent`,
    /// `sentSeq`), as `change` makes it from what every device recorded.
    /// Written to this device's own status record (`shareStatusEntry`),
    /// never the sharing record, so it cannot undo a change to what is
    /// shared made on another device that has not reached this one yet.
    /// Saved only when one of them really changes (a save after every
    /// reconcile would never stop); a member that is gone meanwhile is left
    /// alone. True if it saved. `sent` and `sentSeq` are what this device
    /// wrote itself: unless `change` sets them, its record keeps its own.
    @discardableResult func trackMember(_ id: String, _ change: (inout SharedMember) -> Void) throws -> Bool {
        let state = ShareOps.state(contents)
        guard let old = state.members.first(where: { $0.id == id }) else { return false }
        var new = old
        change(&new)
        guard new.lastSeen != old.lastSeen || new.synced != old.synced || new.sent != old.sent
                || new.sentSeq != old.sentSeq || new.syncedVersion != old.syncedVersion else { return false }
        let me = stored.deviceId
        let mine = contents.shareStatus.first { $0.device == me }
        let own = ownStatus(id)
        let wrote = new.sent != old.sent || new.sentSeq != old.sentSeq
        var members = (mine?.members ?? []).filter { $0.member != id }
        members.append(MemberStatus(member: id, lastSeen: new.lastSeen, synced: new.synced,
                                    sent: wrote ? new.sent : own?.sent ?? "",
                                    sentSeq: wrote ? new.sentSeq : own?.sentSeq ?? 0, syncedVersion: new.syncedVersion))
        members.sort { $0.member < $1.member }
        let now = VaultOps.now()
        // `save` makes updatedAt newer than this.
        try save(try shareStatusEntry(status: ShareStatus(device: me, members: members, createdAt: mine?.createdAt ?? now,
                                                          updatedAt: mine?.updatedAt ?? 0)))
        return true
    }

    /// What this device itself recorded about a member. A Mac member's
    /// package is a file on this computer, so whether it is current, and
    /// taken, is judged by this device's own `sent` and `sentSeq`:
    /// `SharedMember.sent` is the last any of the owner's devices wrote,
    /// maybe into another computer's folder.
    private func ownStatus(_ id: String) -> MemberStatus? {
        contents.shareStatus.first { $0.device == stored.deviceId }?.members.first { $0.member == id }
    }

    /// Mac: after every change, and once at unlock, each Mac member's
    /// package is written when it is missing or what is shared changed
    /// since this device wrote it (its own `sent`), recording `sent` and `sentSeq`; otherwise any
    /// `.removed` for it goes. Its `.seen` says what it holds. An account
    /// that is no longer a member (removed on another device too) gets its
    /// `.removed`. Before the package, the member's `.blobs` folder is
    /// brought in line with the shared files this device holds. The first
    /// run also takes in the shared inbox.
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
            for m in macs {
                // Each member's own: what it gets may differ from the default (`memberShare`).
                let digest = ctx.digested(ShareOps.digest(contents, member: m.id))
                ctx.folder.keepBlobs(ShareOps.blobs(contents, member: m.id), member: m.uid, mark: mark) { [store] in store?.blobs.read($0) }
                if !ctx.folder.hasPackage(member: m.uid, mark: mark) || ownStatus(m.id)?.sent != digest {
                    let sealed = try sealShare(for: m, from: ctx.from, after: m.sentSeq)
                    try ctx.folder.writePackage(sealed.bytes, member: m.uid, mark: mark)
                    try trackMember(m.id) { $0.sent = ctx.digested(sealed.digest); $0.sentSeq = sealed.seq }
                } else {
                    ctx.folder.clearRemoved(member: m.uid, mark: mark)
                }
                try readSeen(m.id, mark: mark)
            }
            for uid in ctx.folder.packaged(mark: mark) where !macs.contains(where: { $0.uid == uid }) {
                ctx.folder.removeMember(uid, mark: mark)
            }
        } catch {
            Log.net("share: \(error)")
        }
    }

    /// A Mac member's `.seen`: `synced = sent` when it took the last
    /// package this device wrote (noted once: another device may have noted
    /// its own since, and the two must not take turns); `lastSeen` its time if later, never later than now.
    private func readSeen(_ id: String, mark: String) throws {
        guard let ctx = sharing, let m = ShareOps.state(contents).members.first(where: { $0.id == id }),
              let seen = ctx.folder.seen(member: m.uid, mark: mark) else { return }
        let at = min(seen.at, VaultOps.now()), own = ownStatus(id)
        try trackMember(id) { cur in
            if let own, !own.sent.isEmpty, seen.seq == own.sentSeq, own.synced != own.sent || at > cur.lastSeen { cur.synced = own.sent }
            cur.lastSeen = max(cur.lastSeen, at)
        }
    }

    /// Mac, when the app comes to the front while unlocked: the shared
    /// inbox, and what each Mac member says it holds.
    func cameToFront() throws {
        guard reconciled, sharing != nil else { return }
        try takeInFolder()
        let mark = ShareOps.mark(try stored.vault.toBytes())
        for m in ShareOps.state(contents).members where m.kind == "mac" { try readSeen(m.id, mark: mark) }
    }

    /// Mac, at unlock and when the app comes to the front: every save in
    /// `inbox/<mark>/` owned by a current Mac member is taken in, then
    /// deleted. Returns how many.
    @discardableResult func takeInFolder() throws -> Int {
        guard reconciled, let ctx = sharing else { return 0 }
        let macs = ShareOps.state(contents).members.filter { $0.kind == "mac" }
        let uids = Set(macs.map(\.uid))
        guard !uids.isEmpty else { return 0 }
        let files = ctx.folder.inbox(mark: ShareOps.mark(try stored.vault.toBytes()), from: uids)
        guard !files.isEmpty else { return 0 }
        // Each account's saves as its own: shared with it (`shareMemberSaves`).
        for m in macs {
            let mine = files.filter { $0.owner == m.uid }.map(\.save)
            if !mine.isEmpty { try takeIn(mine, from: m.name, memberId: m.id) }
        }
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

    /// A proposal, sealed as a locked device seals one (`Vault.sealEntry`),
    /// though this device is unlocked: for a login that already exists it
    /// becomes a pending save, kept in the log and synced, until it is
    /// resolved here or on another device. The agent's password rotation
    /// (AgentRotation.swift) holds each new password this way until the site
    /// has taken it.
    @discardableResult func propose(_ entry: Entry) throws -> VaultContents {
        try mutate { unlocked, stored, store in
            stored.log.add(sealed: try stored.vault.sealEntry(entry: entry))
            return try VaultOps.reconcile(unlocked, stored, store: store)
        }
    }

    // MARK: files

    /// Adds a file: the blob goes into the blob store, then its entry into
    /// the log. Returns the new entry.
    @discardableResult func addFile(_ data: Data, name: String, mime: String, label: String, notes: String,
                                    folder: String = "") throws -> Entry {
        guard let blobs = store?.blobs else { throw StorageError(message: "No blob store") }
        let entry = try VaultFiles.seal(data, name: name, mime: mime, label: label, notes: notes, folder: folder, into: blobs)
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

    // MARK: backup (Backup.swift)

    /// Restore (docs/SPEC.md 6.17): the backup's log is merged like a
    /// peer's delta and reconciled, so nothing newer is overwritten. Throws,
    /// changing nothing, for a backup of another vault. The blobs that
    /// follow the header are the caller's (`store(blob:id:)`).
    func restore(head: Data) throws -> BackupRestore {
        let opened = try unlocked.openBackup(vault: stored.vault, head: head)
        let had = Set(contents.entries.map(\.id))
        let result = try mutate { unlocked, stored, store in
            let delta = try opened.log.deltaFor(theirSummary: try stored.log.summary())
            _ = try stored.log.apply(vault: stored.vault, delta: delta)
            return try VaultOps.reconcile(unlocked, stored, store: store)
        }
        return BackupRestore(createdAt: opened.createdAt, withFiles: opened.withFiles, blobs: opened.blobs,
                             added: result.entries.filter { !had.contains($0.id) }.count)
    }

    @discardableResult
    private func mutate(since: Data? = nil,
                        _ op: (UnlockedVault, StoredVault, VaultStore?) throws -> VaultContents) throws -> VaultContents {
        let before = try since ?? stored.log.summary()
        contents = try op(unlocked, stored, store)
        reconciled = true
        let changed = try stored.log.summary() != before
        publish()
        if changed { logChanged() }
        return contents
    }

    // MARK: sync

    func summary() throws -> Data { try stored.log.summary() }

    /// What this log holds, small, under a new salt (docs/APP-PROTOCOL.md "Sketches").
    func sketch() -> Data { stored.log.sketch() }

    /// The whole log in 32 bytes: the same on two devices that hold the same.
    func fingerprint() -> Data { stored.log.fingerprint() }

    /// The other side's sketch: the delta parts that answer it. From here
    /// on `push(to:)` knows what `link`'s other end has, as after `answer(summary:)`.
    func answer(sketch theirs: Data, link: UUID) throws -> [Data] {
        let parts = try stored.log.deltaPartsForSketch(sketch: theirs, maxBytes: UInt64(Wire.deltaPart))
        pushed[link] = try stored.log.summary()
        return parts
    }

    /// The record ids a `summary` lists (its `records`).
    static func recordIds(_ summary: Data) -> Set<String> {
        Set(((try? Wire.parse(summary))?["records"] as? [Any] ?? []).compactMap { $0 as? String })
    }

    /// How many of `ids` this log neither holds nor knows retired: what is
    /// still to come from the device whose summary listed them.
    func lacking(_ ids: Set<String>) throws -> Int {
        let mine = try Wire.parse(try stored.log.summary())
        var have = Set<String>()
        for key in ["records", "retired"] { have.formUnion((mine[key] as? [Any] ?? []).compactMap { $0 as? String }) }
        return ids.subtracting(have).count
    }

    /// By link: a summary of what the device at its other end has of this
    /// log, as far as this device knows (what it said it had, what it was
    /// sent, what it sent). With it a change here goes out as a delta at
    /// once, with no summary asked for or sent again.
    private var pushed: [UUID: Data] = [:]

    /// The other side's `summary`: the delta parts that answer it. From
    /// here on `push(to:)` knows what `link`'s other end has.
    func answer(summary theirs: Data, link: UUID) throws -> [Data] {
        let parts = try deltaParts(for: theirs)
        pushed[link] = try stored.log.summary()
        return parts
    }

    /// This log changed: what `link`'s other end lacks, as delta parts to
    /// send as they are (none when it lacks nothing). Nil when it is not
    /// known yet what the other end has: send `changed` and it will say.
    func push(to link: UUID) throws -> [Data]? {
        guard let sent = pushed[link] else { return nil }
        let now = try stored.log.summary()
        if now == sent { return [] }
        let parts = try deltaParts(for: sent)
        pushed[link] = now
        return parts
    }

    /// `base` and every id that is in `new` and not in `old` (three
    /// summaries: `{"records":[...],"retired":[...]}`).
    static func summary(_ base: Data, adding new: Data, since old: Data) throws -> Data {
        let b = try Wire.parse(base), n = try Wire.parse(new), o = try Wire.parse(old)
        var out: JSON = [:]
        for key in ["records", "retired"] {
            var ids = Set((b[key] as? [Any] ?? []).compactMap { $0 as? String })
            let was = Set((o[key] as? [Any] ?? []).compactMap { $0 as? String })
            for id in (n[key] as? [Any] ?? []).compactMap({ $0 as? String }) where !was.contains(id) { ids.insert(id) }
            out[key] = ids.sorted()
        }
        return try Wire.json(out)
    }

    func delta(for theirSummary: Data) throws -> Data { try stored.log.deltaFor(theirSummary: theirSummary) }
    /// The same, cut to fit link frames (base64 adds a third).
    func deltaParts(for theirSummary: Data) throws -> [Data] {
        try stored.log.deltaPartsFor(theirSummary: theirSummary, maxBytes: UInt64(Wire.deltaPart))
    }

    /// A peer's delta: apply, reconcile, save, refresh. The link it came
    /// on (`from`) hears of a log change only when the reconcile itself
    /// changed the log (the applied records came from that peer, which
    /// already has them); any other open link hears of every change, so a
    /// device linked with both others passes records on.
    @discardableResult func receive(delta: Data, from: UUID? = nil) throws -> SyncResult {
        let result = try take(delta: delta, from: from)
        try settle(from: from)
        return result
    }

    /// The log as it was before the deltas taken and not yet settled.
    private var takenFrom: Data?

    /// A peer's delta into the log, and no more: `settle(from:)` reconciles
    /// and saves. A link takes each part of a big sync as it lands, so a
    /// connection cut part way keeps what came (the next one leaves it out),
    /// and settles once the parts stop coming, not after each.
    @discardableResult func take(delta: Data, from: UUID? = nil) throws -> SyncResult {
        let start = try stored.log.summary()
        if takenFrom == nil { takenFrom = start }
        let result = try stored.log.apply(vault: stored.vault, delta: delta)
        let after = try stored.log.summary()
        // What that device just sent, it has: never pushed back to it.
        if let from, let sent = pushed[from], after != start {
            pushed[from] = try Self.summary(sent, adding: after, since: start)
        }
        return result
    }

    /// Reconcile, save, refresh after `take(delta:from:)`. The link the
    /// deltas came on (`from`) hears of a log change only when the reconcile
    /// itself changed the log; any other open link hears of every change.
    func settle(from: UUID? = nil) throws {
        let start = try takenFrom ?? stored.log.summary()
        takenFrom = nil
        let before = try stored.log.summary()
        contents = try VaultOps.reconcile(unlocked, stored, store: store)
        reconciled = true
        let after = try stored.log.summary()
        publish()
        if after != before {
            logChanged()
        } else if after != start {
            onLogChanged.filter { $0.key != from }.values.forEach { $0() }
        }
    }
}
