// Everything an unlocked device runs, without UI: the vault session, the
// link to the device it unlocked with (if any), and quick-store rebuilds
// after every change. The apps mirror `State` into their views; the
// harness drives the same object.
import Foundation

final class UnlockedDevice: @unchecked Sendable {
    struct Fetching: Equatable, Sendable {
        var have: Int
        var total: Int
        var from: String
    }

    struct State: Sendable {
        var contents: VaultContents
        /// Blob ids of files that are not on this device yet.
        var missingBlobs: Set<String> = []
        /// Name of the linked device, nil when not linked.
        var linkedTo: String?
        /// `linkedTo` with how each link goes, for the status line:
        /// "Pixel (relay)", "Pixel, iPhone (local)", "Pixel (direct),
        /// iPhone by Wi-Fi". Nil when not linked.
        var linkedLine: String?
        var lastSync: Date?
        var linkEnd: Link.End?
        /// Completed quick-store rebuilds (tests).
        var rebuilds = 0
        /// A quick-store rebuild is running (the first one after an import
        /// asks the key for every new site, which takes a while).
        var quickBuilding = false
        /// Unlocked with a link, and the first sync has not come yet: the
        /// list is empty until it does.
        var loading = false
        /// Getting many records from a linked device (a new device's first
        /// sync): how many have come of how many, and from whom. Nil when
        /// caught up.
        var fetching: Fetching?
        /// Times logins copied from a locked Get went into Recent (the apps then read it again).
        var usesTaken = 0
    }

    let session: VaultSession
    /// The quick tier, while this vault is the device's main vault.
    var quick: QuickTier? { lock.withLock { _quick } }
    private var _quick: QuickTier?
    let grant: SessionGrant
    private let lock = NSLock()
    private var _state: State
    /// Open links by the other device's id: the unlock's, and automatic
    /// links with the vault's other unlocked devices.
    private var links: [UInt8: Link] = [:]
    private var routeWatch = false
    /// Called after every change of contents (automatic sync sessions send
    /// new packages from here).
    private var watchers: [UUID: @Sendable (VaultContents) -> Void] = [:]
    private var onState: (@Sendable (State) -> Void)?
    private var rebuilding = false
    private var rebuildRun: Task<Void, Never>?
    private var rebuildAgain = false
    private var quickDeclined = false
    /// The quick key's answers: the last session's (sealed to the vault,
    /// QuickTier.loadMemo) and this one's, so a rebuild asks the key only
    /// for new sites. Cleared at lock.
    private var quickMemo = QuickKeyMemo()
    private var stale = false
    /// A device of this vault said its quick key (`device_hello`): kept with
    /// the others, so the packages this device makes for members carry it
    /// (`SharePackage.noteKeys`) and its own locked saves are sealed to it.
    func rememberPeerKey(_ key: Data) {
        defer { listsQueue.async { [weak self] in self?.keepLists() } }
        store?.main.rememberPeerKeys([key], own: ShareOps.ownNoteKey)
    }

    /// The order the store was last written in (`QuickTier.order`); nil: not yet this unlock.
    private var builtOrder: [String]?
    private var locked = false
    /// Contents have been reported at least once (the first reconcile).
    private var firstContents = false
    /// For `VaultStore.level` after a quick-store rebuild.
    private var store: VaultStore?
    /// The mark of the vault of the home this device was unlocked in (the
    /// same while its decoy is the one open); nil without a store.
    var homeMark: String? { store?.main.mainMark }

    private init(session: VaultSession, contents: VaultContents, missing: Set<String>, quick: QuickTier?,
                 grant: SessionGrant) {
        self.session = session
        _quick = quick
        self.grant = grant
        _state = State(contents: contents, missingBlobs: missing)
    }

    var state: State { lock.withLock { _state } }

    /// Opens the session and, with `outcome`, the link. Rebuilds the quick
    /// store once now and after every change. `grant` is the user check of
    /// the unlock approval, if this device asked for one.
    static func start(stored: StoredVault, unlocked: UnlockedVault, store: VaultStore?,
                      outcome: UnlockOutcome?, quick: QuickTier?, grant: AuthGrant?,
                      ownName: String? = nil,
                      linkTiming: Link.Timing = Link.Timing(), sharing: ShareContext? = nil,
                      onState: @escaping @Sendable (State) -> Void) async throws -> UnlockedDevice {
        // Tailcat addresses learned while locked join the slot first.
        let clock = Log.Clock("unlock start")
        store?.takeLockedTailcats(stored)
        // Opened here: "Remove this vault" is no longer offered (`homes/<n>/unopened`). By its decoy
        // too: a button that outlived an unlock would say that what was opened was the decoy.
        store?.clearUnopened()
        let session = try VaultSession.open(stored: stored, unlocked: unlocked, store: store,
                                            reconcileNow: outcome == nil)
        clock.lap("vault opened")
        let device = UnlockedDevice(session: session, contents: await session.contents,
                                    missing: await session.missing, quick: quick, grant: SessionGrant(grant))
        device.onState = onState
        device.store = store
        device.own = ownName.map { (stored.deviceId, $0) }
        // Mac: packages for other accounts follow every change.
        await session.setSharing(sharing)
        device.firstContents = outcome == nil
        device.lock.withLock { device._state.loading = outcome != nil }
        // The last session's key answers: this unlock's rebuild asks the key only for new sites.
        if let quick {
            let memo = await quick.loadMemo(unlocked)
            device.lock.withLock { device.quickMemo = memo }
            clock.lap("quick memo loaded")
        }
        await session.setOnContents { [weak device] c, missing in device?.contentsChanged(c, missing) }
        // Logins used while locked, read from an activity box (this device's or another's): into Recent.
        await session.setOnUsed { [weak device] used in device?.takeUsed(used) }
        if let outcome {
            store?.remember(name: outcome.peerName, addrs: outcome.peerAddrs, tc: outcome.peerTailcat,
                            for: outcome.peerId, in: stored)
            // Unlocked at this device's own key change: the peer holds it too.
            if !outcome.peerBehind {
                store?.confirmed([outcome.peerId], epoch: stored.share.epoch(), in: stored)
            }
            device.attachLink(channel: outcome.channel, peerId: outcome.peerId, peerName: outcome.peerName,
                              timing: linkTiming, emit: false)
            clock.lap("link attached")
        }
        // The activity list: who this unlock was with. Written at the first
        // reconcile, with what the box holds.
        if let outcome {
            await session.note(activityEvent(kind: "unlock", site: "", name: outcome.peerName, count: 0, at: VaultOps.now()))
        } else {
            await session.keepActivity()
        }
        device.emit()
        // Records that come in the locked role from now on (a session still open) join this vault at once.
        if let store, !stored.isDecoy, store.isVault(stored.vault) {
            OpenVault.set(store.main.dir, owner: device) { [weak device] in await device?.drainInboxLog() }
            Task.detached { [weak device] in await device?.drainInboxLog() }
        }
        // With a link, the first rebuild follows the first reconcile.
        if outcome == nil {
            device.scheduleRebuild()
            device.keepDecoy()
        }
        return device
    }

    /// The entries to rebuild from if the quick store is stale, else nil.
    func staleEntries() -> [Entry]? { lock.withLock { stale ? _state.contents.entries : nil }.map(quickEntries) }

    /// What the quick store gets of `entries`: this device's piece of each
    /// one-time code, never the whole code (SPEC.md 6.23); a code kept on
    /// one device stays whole.
    func quickEntries(_ entries: [Entry]) -> [Entry] {
        (try? session.unlocked.codePieces(entries: entries, me: session.stored.deviceId))
            ?? entries.map { e in var e = e; if e.totp?.alone != true { e.totp = nil }; return e }
    }

    /// The entry ids in Recent (here or on another device of the vault):
    /// marked in the quick store, so a locked Get lists them first.
    func recentIds() -> [String] { Array(recent().keys) }

    /// Recent, entry id to when it was last opened (any device): what a
    /// device package marks and orders by.
    func recentUses() -> [String: UInt64] { recent() }

    /// A Get rebuilt the store under its own check.
    func markFresh() { lock.withLock { stale = false } }

    /// The open link (tests): the first by device id.
    var currentLink: Link? { lock.withLock { links.sorted { $0.key < $1.key }.first?.value } }

    /// Every open link.
    var openLinks: [Link] { lock.withLock { links.sorted { $0.key < $1.key }.map(\.value) }.filter(\.isOpen) }

    /// Records or files are going over a link, either way (`Link.isMoving`):
    /// the phone keeps its screen on and auto-lock waits.
    var syncing: Bool { lock.withLock { Array(links.values) }.contains { $0.isMoving } }

    /// A link with device `id` is open.
    func isLinked(to id: UInt8) -> Bool { lock.withLock { links[id]?.isOpen == true } }

    /// Opens a link on `channel` (an unlock, or an automatic sync with an
    /// unlocked device of the same vault): summary, delta, `changed`,
    /// blobs, pings, `bye`.
    /// `first`: fields added to this side's first message (its `summary`),
    /// such as an automatic-sync host's `tc`.
    func attachLink(channel: SecureChannel, peerId: UInt8, peerName: String, timing: Link.Timing = Link.Timing(),
                    emit doEmit: Bool = true, first: JSON = [:]) {
        let link = Link(channel: channel, session: session, peerId: peerId, peerName: peerName, timing: timing)
        link.firstExtra = first
        link.relayMark = store?.main.mainMark
        if let store, !session.stored.isDecoy, store.isVault(session.stored.vault) {
            link.cosignHelp = CosignLinkHelp(stored: session.stored, unlocked: session.unlocked, host: peerId) { [weak self, weak link] e in
                store.main.keepCosigners(CosignerBook.adding(e, to: store.main.keptCosigners()))
                self?.cosignersChanged(from: link)
            }
            link.cosignNews = CosignNews(main: store.main, unlocked: session.unlocked)
            link.onCosigners = { [weak self, weak link] in self?.cosignersChanged(from: link) }
        }
        let old: Link? = lock.withLock {
            if locked { return nil }
            let old = links[peerId]
            links[peerId] = link
            _state.linkedTo = Self.linkNames(links)
            _state.linkedLine = Self.linkLine(links)
            return old
        }
        guard !lock.withLock({ locked }) else { channel.close(); return }
        old?.close()
        let session = self.session
        let peer = peerName
        link.start(synced: { [weak self] at in
            self?.update { $0.lastSync = at }
            self?.noteSynced(at)
        }, fetch: { [weak self] f in
            self?.update { $0.fetching = f.map { Fetching(have: $0.have, total: $0.total, from: peer) } }
        }, end: { [weak self, weak link] why in
            guard let self else { return }
            self.lock.withLock {
                // Cut off part way: what came stays; the rest comes at the next link.
                if self._state.fetching?.from == peer { self._state.fetching = nil }
                if let link, self.links[peerId] === link { self.links[peerId] = nil }
                self._state.linkedTo = Self.linkNames(self.links)
                self._state.linkedLine = Self.linkLine(self.links)
                self._state.linkEnd = why
            }
            self.emit()
            Task.detached { try? await session.reconcileIfNeeded() }
        })
        if doEmit { emit() }
        watchRoutes()
    }

    /// A co-signer was added or removed: the linked devices hear of it, but
    /// for the one it came from.
    func cosignersChanged(from: Link? = nil) {
        openLinks.filter { $0 !== from }.forEach { $0.tellCosigners() }
        emit()
    }

    /// The names with how each link goes: "(local)" on the local network,
    /// "(direct)" device to device over tailcat or iroh, "(relay)" through
    /// a relay. Said once when all go the same way.
    private static func linkLine(_ links: [UInt8: Link]) -> String? {
        let all = links.sorted { $0.key < $1.key }
            .map { (name: $0.value.peerName, way: $0.value.channel.conn.stream.routeName) }
        guard let first = all.first else { return nil }
        if all.allSatisfy({ $0.way == first.way }) {
            return all.map(\.name).joined(separator: ", ") + " (" + say(first.way) + ")"
        }
        return all.map { "\($0.name) (\(say($0.way)))" }.joined(separator: ", ")
    }

    /// A link over tailcat or iroh starts through a relay and may go direct
    /// (or back) at any time: the line is read again every few seconds
    /// while there is a link.
    private func watchRoutes() {
        let start = lock.withLock { () -> Bool in
            if routeWatch { return false }
            routeWatch = true
            return true
        }
        guard start else { return }
        Task.detached { [weak self] in
            while true {
                try? await Task.sleep(nanoseconds: UInt64(Self.routeTick * 1_000_000_000))
                guard let self else { return }
                let changed: Bool? = self.lock.withLock {
                    if self.links.isEmpty { self.routeWatch = false; return nil }
                    let line = Self.linkLine(self.links)
                    if line == self._state.linkedLine { return false }
                    self._state.linkedLine = line
                    return true
                }
                guard let changed else { return }
                if changed { self.emit() }
            }
        }
    }
    static let routeTick: Double = 2

    private static func linkNames(_ links: [UInt8: Link]) -> String? {
        let names = links.sorted { $0.key < $1.key }.map(\.value.peerName)
        return names.isEmpty ? nil : names.joined(separator: ", ")
    }

    /// Calls `f` after every change of contents until `unwatch`.
    func watch(_ f: @escaping @Sendable (VaultContents) -> Void) -> UUID {
        let id = UUID()
        lock.withLock { watchers[id] = f }
        return id
    }

    func unwatch(_ id: UUID) { _ = lock.withLock { watchers.removeValue(forKey: id) } }

    var isLocked: Bool { lock.withLock { locked } }

    // MARK: edits

    func save(_ e: Entry) async throws { try await session.save(e) }
    /// A login filled on a site it is not saved for: that site joins its
    /// alternate sites (SPEC.md 6.32). Returns how many logins changed.
    @discardableResult func addAltSite(site: String, username: String, alt: String) async -> Int {
        await session.addAltSite(site: site, username: username, alt: alt)
    }
    func saveAll(_ entries: [Entry]) async throws { try await session.saveAll(entries) }
    func delete(_ e: Entry) async throws { try await session.delete(e) }
    func resolve(_ p: PendingSave, _ r: SaveResolution) async throws { try await session.resolve(p, r) }

    // MARK: files

    @discardableResult
    func addFile(_ data: Data, name: String, mime: String, label: String, notes: String,
                 folder: String = "") async throws -> Entry {
        try await session.addFile(data, name: name, mime: mime, label: label, notes: notes, folder: folder)
    }

    /// The decrypted file; throws `FileError.notHere` while its blob is missing.
    func fileData(_ e: Entry) async throws -> Data { try await session.fileData(e) }

    /// Lock: `bye` to the linked device, forget the session's user check.
    func lock(sendBye: Bool = true) {
        // What the other devices have not seen, as it is at this moment: handed over while locked.
        keepListsNow()
        if let store { OpenVault.clear(store.main.dir, owner: self) }
        session.closed.set()
        let all: [Link] = lock.withLock {
            locked = true
            onState = nil
            watchers = [:]
            return Array(links.values)
        }
        if sendBye { all.forEach { $0.close() } }
        grant.invalidate()
        lock.withLock { quickMemo }.clear()
        keptBotsLock.withLock { keptBots.value = nil }
    }

    // MARK: lists kept for the other devices

    /// This device's quick key, public half.
    private var ownKey: Data? { quick?.ownPublicKey ?? ShareOps.ownNoteKey }

    private let listsQueue = DispatchQueue(label: "vulti.lists")
    /// What the lists last kept were made from (`NewsNotes.standing`). Only on `listsQueue`.
    private var listsSig = ""

    /// What a locked device of the vault last saw, as a session told it:
    /// kept beside the main vault, and its list made now.
    func rememberAsks(_ asks: [RelayAsk], direct: Bool) {
        guard !asks.isEmpty, let store, !session.stored.isDecoy, store.isVault(session.stored.vault) else { return }
        store.main.rememberAsks(asks, direct: direct, own: ownKey)
        listsQueue.async { [weak self] in self?.keepLists() }
    }

    /// While the main vault is unlocked (docs/APP-PROTOCOL.md "Lists kept
    /// for the other devices"): what each of the vault's other devices has
    /// not seen, as a list sealed to that device, kept beside the main
    /// vault. This device hands them over after it locks too, so a locked
    /// device hears what changed with no device unlocked. Made again only
    /// when one would say something else. On `listsQueue`.
    private func keepLists() {
        guard let store, !session.stored.isDecoy, store.isVault(session.stored.vault), let own = ownKey else { return }
        let (c, ready): (VaultContents, Bool) = lock.withLock { (_state.contents, firstContents && !locked) }
        guard ready else { return }
        let standing = NewsNotes.standing(c, main: store.main, own: own)
        guard standing.sig != listsSig else { return }
        store.main.takeLists(standing.make(VaultOps.now()), own: own)
        listsSig = standing.sig
    }

    /// The lists as they are now, before anything else runs (tests, and the lock).
    func keepListsNow() { listsQueue.sync { keepLists() } }

    // MARK: internals

    private func contentsChanged(_ c: VaultContents, _ missing: Set<String>) {
        let entriesChanged = lock.withLock { () -> Bool in
            // What the decoy shows changed: its store (Get held) is rebuilt too.
            let changed = _state.contents.entries != c.entries || _state.contents.decoy?.shown != c.decoy?.shown || !firstContents
            firstContents = true
            _state.loading = false
            _state.contents = c
            _state.missingBlobs = missing
            return changed
        }
        emit()
        if entriesChanged || orderStale() { scheduleRebuild() }
        keepDecoy()
        keepUp(c)
        listsQueue.async { [weak self] in self?.keepLists() }
        lock.withLock { Array(watchers.values) }.forEach { $0(c) }
    }

    /// A `keepUp` is running.
    private var keepingUp = false

    /// While the main vault is unlocked (docs/APP-PROTOCOL.md "A member,
    /// while locked"): its phone members are kept beside its roster, so a
    /// locked device of the vault lets them in; and the member saves a
    /// locked device carried here join the vault through the member checks,
    /// then are settled (done list). After every change, so after the first
    /// reconcile too.
    private func keepUp(_ c: VaultContents) {
        guard let store, !session.stored.isDecoy, store.isVault(session.stored.vault) else { return }
        // Newer changes while a link is open: this device's record says so (its watermark).
        if lock.withLock({ links.values.contains { $0.isOpen } }) { noteSynced(Date()) }
        keepBots(c, in: store)
        let start: Bool = lock.withLock {
            if keepingUp || locked { return false }
            keepingUp = true
            return true
        }
        guard start else { return }
        store.main.keepMembers(KeptMember.of(c))
        store.main.keepCodeLogins(CodeAsks.codeLogins(c))
        // What this device has now: said when it is locked, so what it lacks is counted for it (SPEC.md 6.26).
        let had = NewsTag.have(c, now: VaultOps.now())
        store.main.noteHave(had.tags, from: had.from)
        // Records that came in the locked role around the unlock: into the open vault.
        if store.main.inboxLogExists { Task.detached { [weak self] in await self?.drainInboxLog() } }
        let boxes = store.main.peerBoxes()
        let carried = store.main.memberSaves()
        guard !carried.isEmpty || !boxes.isEmpty else { lock.withLock { keepingUp = false }; return }
        let session = self.session
        Task.detached { [weak self] in
            defer { self?.lock.withLock { self?.keepingUp = false } }
            // The others' activity boxes, passed here while locked (docs/APP-PROTOCOL.md
            // "Activity while locked"): into the vault, each read once while it is the same.
            for (id, b) in boxes.sorted(by: { $0.key < $1.key }) { await session.takeActivityBox(b.box, device: id) }
            guard !carried.isEmpty else { return }
            do { try await session.takeInCarried(carried.map { ($0.member, $0.save) }) } catch {
                Log.net("auto: member saves: \(error)")
                return
            }
            store.main.settle(carried.map(\.entry))
        }
    }

    /// What `keepBots` last kept, to write only a change; emptied by the lock (passwords are in it).
    private let keptBots = Box<[LockedBot]>()
    private let keptBotsLock = NSLock()

    /// The vault's bots with the quick access logins each may ask for,
    /// sealed to this device, so it can answer while locked (SPEC.md 6.33).
    private func keepBots(_ c: VaultContents, in store: VaultStore) {
        guard let own = ownKey else { return }
        keptBotsLock.withLock {
            // Locking empties what the vault shows: that is not "no bots".
            guard !isLocked else { return }
            let bots = lockedBots(state: ShareOps.state(c), entries: c.entries)
            guard keptBots.value != bots else { return }
            do {
                let mark = ShareOps.mark(try session.stored.vault.toBytes())
                store.main.keepLockedBots(bots.isEmpty ? nil : try sealLockedBots(deviceKey: own, mark: mark, bots: bots))
                keptBots.value = bots
            } catch { Log.net("auto: bots not kept: \(error)") }
        }
    }

    /// A `drainInboxLog` is running.
    private var draining = false

    /// The main vault is open here and its inbox log holds records (they
    /// came in the locked role, on a session still open during the unlock
    /// or just after it): into the open vault now, and the inbox log goes.
    /// Without this they would wait for the next unlock, and the vault
    /// would show what the other devices already settled.
    func drainInboxLog() async {
        guard let store, !session.stored.isDecoy, store.isVault(session.stored.vault) else { return }
        let start: Bool = lock.withLock {
            if draining || locked { return false }
            draining = true
            return true
        }
        guard start else { return }
        defer { lock.withLock { draining = false } }
        // Again when more came while these were applied.
        for _ in 0..<3 {
            guard await session.reconciled, let summary = try? await session.summary(),
                  let found = store.main.inboxLogDelta(lacking: summary) else { return }
            if !RecordsExchange.isEmpty(found.delta) {
                do { try await session.receive(delta: found.delta) } catch {
                    Log.net("auto: inbox log not merged, kept: \(error)")
                    return
                }
            }
            store.main.dropInboxLog(merged: found.merged)
            if !store.main.inboxLogExists { return }
        }
    }

    /// After every change: the decoy vault follows. The session runs these
    /// one at a time.
    private func keepDecoy() {
        let session = self.session
        Task.detached {
            await session.keepActivity()
            await session.keepDecoy()
            await session.keepShares()
        }
    }

    func setDecoy(_ id: String, _ on: Bool) async throws { try await session.setDecoy(id, on) }
    func setDecoyRetired(_ on: Bool) async throws { try await session.setDecoyRetired(on) }

    /// This device's id and name, for its record of when it last synced.
    private var own: (UInt8, String)?

    /// Writes this device's record (name, last sync, watermark) into the
    /// vault, so the other devices see it. At most every 5 minutes (the
    /// write is itself a change the link syncs, and must not keep it busy),
    /// or a minute after the last when the vault has newer changes.
    private func noteSynced(_ at: Date) {
        guard let own else { return }
        noteSynced(device: own.0, name: own.1, at: at)
    }

    /// The record of when device `me` last synced (`noteSynced`): this
    /// device after a delta, or a locked device that took a device package.
    /// Its watermark: what this device holds now (a locked device that took
    /// a device package holds the same).
    func noteSynced(device me: UInt8, name: String, at: Date) {
        let now = UInt64(at.timeIntervalSince1970)
        let (old, watermark) = lock.withLock { (_state.contents.devices.first { $0.id == me }, _state.contents.watermark) }
        guard Self.writesSeen(old, name: name, watermark: watermark, now: now) else { return }
        // One write a minute per record, while the last is still on its way into the contents.
        let go: Bool = lock.withLock {
            if let w = seenWritten[me], now < w + 60 { return false }
            seenWritten[me] = now
            return true
        }
        guard go else { return }
        let seen = DeviceSeen(id: me, name: name, syncedAt: max(now, (old?.syncedAt ?? 0) + 1),
                              watermark: max(watermark, old?.watermark ?? 0))
        Task { try? await session.save(deviceEntry(seen: seen)) }
    }

    /// When each device's record was last written from here (`noteSynced`).
    private var seenWritten: [UInt8: UInt64] = [:]

    /// Whether a device's sync record is written again (`noteSynced`): none
    /// yet, a new name, 5 minutes since the last, or the vault has changes
    /// newer than its watermark and a minute has passed.
    static func writesSeen(_ old: DeviceSeen?, name: String, watermark: UInt64, now: UInt64) -> Bool {
        guard let old, old.name == name else { return true }
        if now >= old.syncedAt + 300 { return true }
        return watermark > old.watermark && now >= old.syncedAt + 60
    }

    // MARK: activity while locked (docs/APP-PROTOCOL.md "Activity while locked")

    /// The main vault's container while this is the main vault (never the decoy).
    private func mainContainer() -> SharedContainer? {
        guard let store, !session.stored.isDecoy, store.isVault(session.stored.vault) else { return nil }
        return store.main
    }

    /// What an unlocked host of automatic sync holds: the boxes kept here,
    /// and its own at the largest seq, so it is never sent its own.
    func heldBoxes() -> [UInt8: HeldBox] {
        var out = mainContainer()?.peerBoxes() ?? [:]
        out[session.stored.deviceId] = HeldBox(seq: .max, box: Data())
        return out
    }

    /// Another device's box that came on an automatic session: kept, to
    /// read again at the next unlock, and read into the vault now.
    func takeActivityBox(device: UInt8, seq: Int64, box: Data) async {
        let me = session.stored.deviceId
        guard device != me, let main = mainContainer() else { return }
        main.keepPeerBox(device: device, seq: seq, box: box, myId: me)
        await session.takeActivityBox(box, device: device)
    }

    /// Logins used while locked (entry id to when), read from a box: into Recent.
    private func takeUsed(_ used: [String: UInt64]) {
        guard let store, !used.isEmpty else { return }
        shareRecent(store.noteUsedAt(used, in: session.stored))
        update { $0.usesTaken += 1 }
        recentChanged()
    }

    // MARK: recent

    /// Recent: opened here (`VaultStore.recent`) or on any other device of
    /// the vault (`contents.recent`), the newest open of each.
    private func recent() -> [String: UInt64] {
        var m = store?.recent(session.stored) ?? [:]
        for u in lock.withLock({ _state.contents.recent }) where (m[u.id] ?? 0) < u.usedAt { m[u.id] = u.usedAt }
        return m
    }

    /// Recent changed so that a site's logins would sit in another order
    /// in the quick store than they were written in.
    private func orderStale() -> Bool {
        guard quick != nil, let was = lock.withLock({ builtOrder }) else { return false }
        let entries = lock.withLock { _state.contents.entries }
        let used = recent()
        return QuickTier.order(EntryList.byRecent(entries, used: used), recent: Set(used.keys)) != was
    }

    /// After an open (`VaultStore.noteUsed`): the quick store follows
    /// Recent, so a locked Get lists each site's logins in its order.
    func recentChanged() {
        Task.detached { [weak self] in
            guard let self, self.orderStale() else { return }
            self.scheduleRebuild()
        }
    }

    /// This device's Recent as it last wrote its record, and that record's time.
    private var sharedUses: [RecentUse]?
    private var sharedAt: UInt64 = 0
    /// This device's use history record as it last wrote it (SPEC.md 6.28):
    /// newer than the contents' until that save comes back.
    private var sharedHistory: UsageRecord?

    /// After an open (`VaultStore.noteUsed`): this device's Recent (`mine`,
    /// entry id to when it was opened here) into the vault as its own record
    /// (`recentEntry`), so every device of the vault lists it. Only when the
    /// entry opened is not already at the top of the vault's Recent, so
    /// reopening the same one writes nothing.
    /// Also after the logins used while locked are taken in, and after each
    /// change of the contents (an unlock): only when this device has a use
    /// the vault's Recent lacks or orders otherwise, and not what it last
    /// wrote, so most calls write nothing.
    func shareRecent(_ mine: [String: UInt64]) {
        guard !mine.isEmpty else { return }
        let me = session.stored.deviceId
        let at: (UInt64, [RecentUse]?, Entry?)? = lock.withLock {
            let at = max(UInt64(Date().timeIntervalSince1970), sharedAt + 1)
            // Its use history (SPEC.md 6.28): its own uses, one an hour per entry; nil when none is new.
            var usage = _state.contents.usage.filter { $0.device != me }
            if let mineNow = sharedHistory ?? _state.contents.usage.first(where: { $0.device == me }) { usage.append(mineNow) }
            let history = usesEntry(device: me, usage: usage,
                                    own: mine.map { RecentUse(id: $0.key, usedAt: $0.value) }, at: at)
            if let history { sharedHistory = UsageRecord(device: me, notes: history.notes) }
            // Its own uses with every use the vault knows of, so the record
            // keeps each entry's last use (`lastUsed`).
            let known = Dictionary(_state.contents.lastUsed.map { ($0.id, $0.usedAt) }, uniquingKeysWith: max)
            let all = known.merging(mine, uniquingKeysWith: max)
            let uses = Array(all.sorted { $0.value != $1.value ? $0.value > $1.value : $0.key < $1.key }
                .prefix(EntryList.usesKept).map { RecentUse(id: $0.key, usedAt: $0.value) })
            // Uses the vault has only older (or none) of; a reopen of its top
            // login within the hour changes nothing shown.
            let newer = mine.filter { (known[$0.key] ?? 0) < $0.value }
            let top = _state.contents.recent.first
            var recentToo = uses != sharedUses && !newer.isEmpty
            if recentToo, let top, newer.count == 1, let t = newer[top.id], t < top.usedAt + EntryList.reuseWriteAfter { recentToo = false }
            guard recentToo || history != nil else { return nil }
            if recentToo { sharedUses = uses }
            sharedAt = at
            return (at, recentToo ? uses : nil, history)
        }
        guard let (at, uses, history) = at else { return }
        Task {
            if let uses { try? await session.save(try recentEntry(device: me, uses: uses, at: at)) }
            if let history { try? await session.save(history) }
        }
    }

    /// The Inbox's "Recent Activity" while unlocked: the logins used on the
    /// vault's other devices in the last 30 days, newest first, each with
    /// the device. Read from the open vault, so it needs no check.
    func usedElsewhere() -> [UnsyncedChange] {
        let c = state.contents
        let now = VaultOps.now()
        return NewsNotes.used(c, since: now > NewsNotes.reach ? now - NewsNotes.reach : 0, skip: [], notBy: session.stored.deviceId)
            .prefix(NewsNotes.maxUsed).map {
                UnsyncedChange(site: $0.site, username: $0.username, kind: $0.kind,
                               at: Date(timeIntervalSince1970: TimeInterval($0.at)), shared: false, by: $0.by)
            }
    }

    /// What entry `id`'s detail says about its uses (SPEC.md 6.28), and its line.
    func usage(_ id: String) -> (EntryUsage, String?) {
        let (records, devices) = lock.withLock { (_state.contents.usage, _state.contents.devices) }
        let u = entryUsage(usage: records, id: id, now: UInt64(Date().timeIntervalSince1970))
        return (u, usageLine(usage: u, devices: devices))
    }

    /// When entry `id` was last used (detail opened, login copied or
    /// filled), here or on any device of the vault (`contents.lastUsed`);
    /// nil if never, or not among any device's last 500 uses.
    func lastUsed(_ id: String) -> UInt64? {
        let here = store?.recent(session.stored)[id]
        let there = lock.withLock { _state.contents.lastUsed.first { $0.id == id }?.usedAt }
        return [here, there].compactMap { $0 }.max()
    }

    // MARK: sharing

    func setShared(_ id: String, _ on: Bool, member: String? = nil) async throws { try await session.setShared(id, on, member: member) }
    func setShareKind(_ kind: String, _ on: Bool, member: String? = nil) async throws {
        try await session.setShareKind(kind, on, member: member)
    }
    func setShareEverything(_ on: Bool, member: String? = nil) async throws { try await session.setShareEverything(on, member: member) }
    func setOwnChoice(_ member: String, _ on: Bool) async throws { try await session.setOwnChoice(member, on) }
    func setAskFirst(_ member: String, _ on: Bool) async throws { try await session.setAskFirst(member, on) }
    func setAlwaysAvailable(_ member: String, id: String, _ on: Bool) async throws {
        try await session.setAlwaysAvailable(member, id: id, on)
    }
    func saveGrant(_ member: String, _ g: LoginAsks.Grant) async throws { try await session.saveGrant(member, g) }
    func endGrant(_ id: String) async throws { try await session.endGrant(id) }
    /// A blob for a member, who is given only the shared files' blobs
    /// (`sharedBlobs` of the state and entries now), and only while this
    /// vault is unlocked ("Files for a member"). nil: `blob_none`.
    func sharedBlob(_ id: String, member: String? = nil) -> Data? {
        guard !isLocked, ShareOps.blobs(state.contents, member: member).contains(id) else { return nil }
        return session.blob(id)
    }
    @discardableResult func addMember(_ m: SharedMember) async throws -> SharedMember { try await session.addMember(m) }
    func removeMember(_ id: String) async throws { try await session.removeMember(id) }
    @discardableResult func updateMemberKey(_ id: String, _ key: Data) async throws -> SharedMember? {
        try await session.updateMemberKey(id, key)
    }
    func takeIn(_ saves: [Data], from member: String = "", memberId: String = "") async throws {
        try await session.takeIn(saves, from: member, memberId: memberId)
    }
    /// Members' saves a locked device kept for them (automatic sync).
    func takeInCarried(_ saves: [(member: String, save: Data)]) async throws { try await session.takeInCarried(saves) }
    /// A locked device's inbox (automatic sync).
    @discardableResult func takeInInbox(_ items: [Data]) async throws -> Int { try await session.takeInInbox(items) }
    /// Device `id` sent its own tailcat address (automatic sync; `at`: its `tc_at`).
    func rememberTailcat(_ tc: String?, at: Int64 = 0, for id: UInt8) {
        store?.remember(tc: tc, at: at, for: id, in: session.stored)
    }

    /// A peer's `tcs` and `tcs_at`: the other devices' addresses as it knows them, newer ones kept.
    func hearTailcats(_ m: JSON) {
        let heard = Tailcat.addresses(m["tcs"])
        guard let store, !heard.isEmpty else { return }
        store.hear(tcs: heard, at: Tailcat.stamps(m["tcs_at"]), in: session.stored)
    }

    /// What this device gossips on an automatic session's first message:
    /// its own `tc`/`tc_at` and the other devices' addresses it knows, not
    /// the receiver's (`to`).
    func tailcatFields(own tc: String?, at: Int64, to: UInt8?) -> JSON {
        let v = session.stored
        var j: JSON = [:]
        if let tc { j["tc"] = tc; if at > 0 { j["tc_at"] = Int(at) } }
        for (k, x) in v.tcs.fields({ $0 != to && $0 != v.deviceId && v.roster[$0] != nil }) { j[k] = x }
        return j
    }

    /// A device's name as this vault knows it.
    func name(of id: UInt8) -> String {
        lock.withLock { _state.contents.devices.first { $0.id == id }?.name }
            ?? session.stored.names[id] ?? DeviceNames.fallback
    }
    /// Mac, the app came to the front: the inbox, and each Mac member's `.seen`.
    func cameToFront() async throws { try await session.cameToFront() }
    /// A member's `lastSeen` / `synced` / `sent` / `sentSeq`; saved only when they change.
    @discardableResult func trackMember(_ id: String, _ change: @Sendable (inout SharedMember) -> Void) async throws -> Bool {
        try await session.trackMember(id, change)
    }

    private func update(_ f: (inout State) -> Void) {
        lock.withLock { f(&_state) }
        emit()
    }

    private func emit() {
        let (s, cb) = lock.withLock { (_state, onState) }
        cb?(s)
    }

    /// One rebuild at a time; changes during a rebuild cause one more.
    private func scheduleRebuild() {
        guard let quick else { return }
        let start: Bool = lock.withLock {
            if locked || quickDeclined { return false }
            if rebuilding { rebuildAgain = true; return false }
            rebuilding = true
            return true
        }
        guard start else { return }
        let run = Task.detached { [weak self] in
            while let self {
                let (all, memo, decoyIds) = self.lock.withLock {
                    (self._state.contents.entries, self.quickMemo, Set(self._state.contents.decoy?.shown ?? []))
                }
                self.update { $0.quickBuilding = true }
                defer { self.update { $0.quickBuilding = false } }
                // Logins copied from a locked Get go into Recent first, under
                // the same approval (docs/APP-UI.md "Locked home").
                let used = await quick.takeUses(entries: all, session: self.grant)
                if !used.isEmpty, let store = self.store {
                    self.shareRecent(store.noteUsedAt(used, in: self.session.stored))
                    self.update { $0.usesTaken += 1 }
                }
                // Each site's logins most recently used first, so a locked Get lists them that way.
                let recent = self.recent()
                let entries = EntryList.byRecent(all, used: recent)
                do {
                    // This device's piece of each one-time code, never the whole
                    // code (SPEC.md 6.23); a code kept on one device stays whole.
                    let written = self.quickEntries(entries)
                    try await quick.rebuild(entries: written, session: self.grant, memo: memo,
                                            unlocked: self.session.unlocked, recent: Array(recent.keys), decoyIds: decoyIds)
                    self.lock.withLock { self.builtOrder = QuickTier.order(entries, recent: Set(recent.keys)) }
                    // No longer the main vault: what was just written goes.
                    // Otherwise the system lists this vault's passkeys.
                    if self.store?.main.gate?.gone == true {
                        // The home was removed while this ran (Delete vault): nothing more is written for it.
                    } else if self.quick == nil {
                        await quick.erase()
                        if let m = self.store?.main { PasskeyList.clear(mark: m.mainMark, active: m.isFront) }
                        if let s = self.store { SshKeyList.clear(home: s.main.homeNumber, dir: s.deviceDir) }
                    } else {
                        if let m = self.store?.main { PasskeyList.replace(with: entries, main: m) }
                        // The SSH agent's list: public keys only (SPEC.md 6.31);
                        // and this device's share of the signing root, to sign while locked.
                        await quick.keepSshShare(self.session.stored.share)
                        if let s = self.store {
                            // The list is the device's: this home's keys change, the other home's stay.
                            SshKeyList.save(SshKeyList.keys(in: entries, me: self.session.stored.deviceId),
                                            home: s.main.homeNumber, mark: s.main.mainMark, dir: s.deviceDir)
                        }
                    }
                    // The store was just written: its times go back in
                    // line with the slots' (VaultStore.level).
                    self.store?.level()
                    self.update { $0.rebuilds += 1 }
                } catch {
                    // Never ask again on our own (no prompts twice in a row):
                    // the store is stale until the next authenticated Get /
                    // Fill rebuilds it under that one check.
                    Log.net("quick rebuild failed: \(error)")
                    self.grant.invalidate()
                    self.lock.withLock { self.quickDeclined = true; self.stale = true }
                }
                let again: Bool = self.lock.withLock {
                    if self.rebuildAgain && !self.locked && !self.quickDeclined { self.rebuildAgain = false; return true }
                    self.rebuilding = false
                    self.rebuildAgain = false
                    return false
                }
                if !again { return }
            }
        }
        lock.withLock { rebuildRun = run }
    }

    /// The rebuild running now, if any, has ended: nothing more is written
    /// for this device's home (Delete vault waits for it before the home's
    /// folder goes). A locked device starts no other.
    func rebuildSettled() async {
        while let run = lock.withLock({ rebuildRun }) {
            await run.value
            if lock.withLock({ !rebuilding }) { break }
        }
    }
}
