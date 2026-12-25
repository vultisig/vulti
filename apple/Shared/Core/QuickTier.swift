// The quick tier on one device (docs/SPEC.md 6.7): Get one site, locked
// Add, and rebuild after an unlock. The store file is opaque ciphertext.
import Foundation

actor QuickTier {
    let url: URL
    /// The store of logins someone shared with this device (the `member`
    /// folder), searched with this device's own. nil: none (tests).
    let sharedURL: URL?
    let key: QuickKey
    let auth: Authenticator
    /// The rate limit on lookups (GetThrottle.swift); nil in tests.
    let throttle: GetThrottle?
    /// Where Get, Fill and locked Add are recorded (the main vault's
    /// activity box, docs/SPEC.md 6.19); nil records nothing.
    let activity: SharedContainer?

    /// Packages automatic sync left beside the main vault: the next lookup
    /// opens them under its own check (docs/APP-PROTOCOL.md "A locked
    /// device of the vault", "A member"), from `packages`, else from the
    /// `activity` container. nil: none (tests). `memberBlobs`: the app's
    /// `member/blobs/`, which accepting a share package prunes.
    let pending: PendingPackages?

    init(url: URL, sharedURL: URL? = nil, key: QuickKey, auth: Authenticator, throttle: GetThrottle? = nil,
         activity: SharedContainer? = nil, packages: SharedContainer? = nil, memberBlobs: BlobStore? = nil) {
        self.url = url
        self.sharedURL = sharedURL
        self.key = key
        self.auth = auth
        self.throttle = throttle
        self.activity = activity
        pending = (packages ?? activity).map { c in
            PendingPackages(main: c, ownKey: { [key] in try key.publicKey() }, memberBlobs: memberBlobs)
        }
    }

    /// Before a lookup, under its check: what arrived replaces the store
    /// it is for. A failure leaves the store as it was; the lookup runs.
    /// Waits first for a rebuild a home Get left running.
    private func applyPending(_ grant: AuthGrant, extra: [QuickRefresh] = []) async {
        await settled()
        let waiting = pending.map { $0.isWaiting ? $0.refresh(key: key.provider(grant)) : [] } ?? []
        for r in waiting + extra {
            do {
                try rebuild(r.entries, grant, to: target(r), recent: r.recent)
                try r.commit()
            } catch {
                Log.net("quick refresh: \(error)")
            }
        }
    }

    private func target(_ r: QuickRefresh) -> URL { r.shared ? (sharedURL ?? url) : url }

    // MARK: Answer first, rebuild after

    /// What a home Get opened and is still writing into the stores, oldest
    /// first. A rebuild costs about two key operations per site (thousands
    /// in a big vault), so the Get answers from these entries and the
    /// stores are written afterwards, off this actor.
    private var inFlight: [QuickRefresh] = []
    private var rebuilding: Task<Void, Never>?
    private var rebuildRun = 0

    /// Returns once no rebuild is running: anything that reads with a key
    /// other than the home Get's, or writes a store, waits for it.
    func settled() async {
        while let t = rebuilding { await t.value }
    }

    /// The home Get's lookup. Opens what arrived (and `extra`) under
    /// `grant`; a store something replaces answers from the new entries
    /// (`QuickStore`'s own matching, no key operation), the others from
    /// their files. Returns whether `grant` went to the rebuild, which
    /// then lets it go.
    private func lookupFirst(_ grant: AuthGrant, extra: [QuickRefresh], query: String,
                             _ find: (QuickStore) throws -> [FoundLogin]) throws -> (found: [FoundLogin], keptGrant: Bool) {
        let opened = (inFlight.isEmpty ? pending.map { $0.isWaiting ? $0.refresh(key: key.provider(grant)) : [] } ?? [] : []) + extra
        // The newest entries for each store.
        var newest: [URL: QuickRefresh] = [:]
        for r in inFlight + opened { newest[target(r)] = r }
        var found: [FoundLogin] = []
        for (store, shared) in loadTagged() where newest[shared ? (sharedURL ?? url) : url] == nil {
            found += try find(store).map { var f = $0; f.shared = shared; return f }
        }
        for (at, r) in newest.sorted(by: { ($0.key == url ? 0 : 1) < ($1.key == url ? 0 : 1) }) {
            let shared = sharedURL != nil && at == sharedURL
            found += try quickFindInEntriesRanked(entries: r.entries, recent: r.recent, query: query)
                .map { var f = $0; f.shared = shared; return f }
        }
        guard !opened.isEmpty else { return (found, false) }
        startRebuild(opened, grant)
        return (found, true)
    }

    /// Writes `opened` into their stores off this actor, after any rebuild
    /// already running, then lets `grant` go.
    private func startRebuild(_ opened: [QuickRefresh], _ grant: AuthGrant) {
        inFlight += opened
        rebuildRun += 1
        let run = rebuildRun
        let jobs = opened.map { ($0, target($0)) }
        let before = rebuilding
        let key = self.key
        rebuilding = Task.detached(priority: .utility) {
            await before?.value
            let start = Date()
            for (r, at) in jobs {
                do {
                    try Self.write(r.entries, key.provider(grant), recent: r.recent, to: at)
                    try r.commit()
                } catch {
                    Log.net("quick refresh: \(error)")
                }
            }
            grant.invalidate()
            Log.net("quick refresh after get: \(Int(Date().timeIntervalSince(start) * 1000)) ms")
            await self.rebuilt(jobs.count, run: run)
        }
    }

    private func rebuilt(_ count: Int, run: Int) {
        inFlight.removeFirst(min(count, inFlight.count))
        if run == rebuildRun { rebuilding = nil }
    }

    /// The rate limit, before the user check. A refusal is recorded too.
    private func allowed() throws {
        do { try throttle?.check() } catch {
            if throttle?.shouldLogRefusal() == true { activity?.recordActivity("get_refused") }
            throw error
        }
    }

    /// A lookup that ran: "get" (or "fill") with what it found, or a Get
    /// that found nothing, whose site is not kept.
    private func note(_ kind: String, _ site: String, _ found: [FoundLogin]) {
        guard let activity else { return }
        if found.isEmpty { activity.recordActivity("get_none") } else { activity.recordActivity(kind, site: site, found: found) }
    }

    nonisolated var storage: KeyStorage { key.storage }

    private func load(_ at: URL? = nil) -> QuickStore {
        guard let d = try? Data(contentsOf: at ?? url), let s = try? QuickStore.fromBytes(bytes: d) else { return QuickStore() }
        return s
    }

    /// Every store a lookup searches: this device's own, then the shared one.
    private func loadAll() -> [QuickStore] { loadTagged().map(\.store) }

    /// The same, each with whether it is the shared one.
    private func loadTagged() -> [(store: QuickStore, shared: Bool)] {
        [(load(), false)] + (sharedURL.flatMap { FileManager.default.fileExists(atPath: $0.path) ? [(load($0), true)] : nil } ?? [])
    }

    /// Results from the shared store say so: a locked Edit of one goes to the owner.
    private func tagged(_ find: (QuickStore) throws -> [FoundLogin]) rethrows -> [FoundLogin] {
        try loadTagged().flatMap { s in try find(s.store).map { var f = $0; f.shared = s.shared; return f } }
    }

    private func save(_ s: QuickStore, to at: URL? = nil) throws { try Self.save(s, to: at ?? url) }

    private static func save(_ s: QuickStore, to: URL) throws {
        try FileManager.default.createDirectory(at: to.deletingLastPathComponent(), withIntermediateDirectories: true)
        try s.toBytes().write(to: to, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// Removes the store (this device's main vault changed or went).
    func erase() {
        try? FileManager.default.removeItem(at: url)
        try? FileManager.default.removeItem(at: memoURL)
        try? FileManager.default.removeItem(at: decoyURL)
        try? FileManager.default.removeItem(at: sshRootURL)
    }

    // MARK: the signing root (docs/SPEC.md 6.31)

    /// This device's share of the main vault's signing root, alone, sealed
    /// to the quick key (`KeyShare.sshSealedShare`): what a locked device
    /// signs with. No share of the vault key is in it.
    private var sshRootURL: URL { url.deletingLastPathComponent().appendingPathComponent("ssh-root.bin") }

    /// After an unlock of the main vault: its share of the signing root is
    /// kept, as the share is now (a key change makes a new one). A vault
    /// with no root keeps nothing. Sealing needs no key operation.
    func keepSshShare(_ share: KeyShare) {
        guard share.hasSigningRoot(), let own = try? key.publicKey(),
              let sealed = try? share.sshSealedShare(deviceKey: own) else {
            try? FileManager.default.removeItem(at: sshRootURL)
            return
        }
        do {
            try FileManager.default.createDirectory(at: sshRootURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            try sealed.write(to: sshRootURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch { Log.net("ssh share: \(error)") }
    }

    /// Whether this device can take part in a signature of two devices.
    var hasSshShare: Bool { FileManager.default.fileExists(atPath: sshRootURL.path) }

    /// The kept share, opened under a fresh user check that shows `reason`:
    /// one key operation. Throws `AuthCancelled` if the user says no.
    func sshShare(reason: String) async throws -> SshShare {
        guard let sealed = try? Data(contentsOf: sshRootURL) else {
            throw VultiError.DeviceKey(reason: "no signing share on this device")
        }
        let grant = try await auth.authenticate(reason: reason)
        defer { grant.invalidate() }
        return try sshOpenShare(key: key.provider(grant), ownKey: try key.publicKey(), sealed: sealed)
    }

    /// The decoy's store (`SharedContainer.decoyQuickURL`): what the decoy
    /// vault shows, for Get held.
    private var decoyURL: URL { url.deletingLastPathComponent().appendingPathComponent("quick-decoy.bin") }

    /// The key's answers of the last unlocked session, sealed to the vault
    /// (`QuickKeyMemo.seal`): a rebuild then asks the key only for new sites.
    private var memoURL: URL { url.deletingLastPathComponent().appendingPathComponent("quick-memo.bin") }

    /// The memo for a session of `unlocked`'s vault: what the last session
    /// sealed, or empty (another vault, a new key, no file).
    func loadMemo(_ unlocked: UnlockedVault) -> QuickKeyMemo {
        guard let sealed = try? Data(contentsOf: memoURL), let own = try? key.publicKey() else { return QuickKeyMemo() }
        return QuickKeyMemo.open(unlocked: unlocked, devicePublic: own, sealed: sealed)
    }

    private func saveMemo(_ memo: QuickKeyMemo, _ unlocked: UnlockedVault) {
        // Empty: nothing to keep, or the session locked meanwhile (which
        // clears it); either way the sealed one on disk stays.
        guard memo.count() > 0 else { return }
        do {
            try memo.seal(unlocked: unlocked, devicePublic: try key.publicKey())
                .write(to: memoURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch { Log.net("quick memo: \(error)") }
    }

    /// Removes the shared store (the device left, or was removed).
    func eraseShared() { if let sharedURL { try? FileManager.default.removeItem(at: sharedURL) } }

    /// The Get flow: a fresh user check every time, then one lookup.
    /// Returns nil for something that is not a site.
    /// `rebuildFirst`: entries of an unlocked session whose store is
    /// stale; rebuilt under the same check before the lookup.
    /// Exact site only: browsers and AutoFill use this, so a page only
    /// ever gets the logins of its own site.
    /// `recent`: the entry ids in Recent, marked in a `rebuildFirst` store.
    /// The logins in Recent come first (a stable order otherwise).
    func get(site: String, rebuildFirst: [Entry]? = nil, recent: [String] = []) async throws -> [Credential]? {
        guard let host = Sites.lookupHost(site) else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Get {0}", host))
        defer { grant.invalidate() }
        if let entries = rebuildFirst { await settled(); try rebuild(entries, grant, recent: recent) } else { await applyPending(grant) }
        let k = key.provider(grant)
        let found = try lockedFirst(Self.recentFirst(loadAll().flatMap { try $0.get(key: k, host: host) }, \.recent),
                                    site: { _ in host }, user: { $0.username }, mark: { $0.recent = true })
        throttle?.record(found: !found.isEmpty)
        note("fill", host, found.map { FoundLogin(site: host, username: $0.username, password: $0.password) })
        return found
    }

    /// "Show code" (SPEC.md 6.23): a fresh user check, then this device's
    /// own piece of the login's code joined with the piece another device
    /// sent after its Get. nil: no piece here for that login, or the same
    /// piece twice.
    func codeWith(site: String, username: String, theirs: Totp) async throws -> Totp? {
        // A card's CVV (SPEC.md 6.24): `site` is the card's title, `username` its holder.
        let host = theirs.fixed ? nil : Sites.lookupHost(site)
        guard theirs.isPiece, theirs.fixed || host != nil else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: theirs.fixed ? tr("Show the CVV for {0}", site) : tr("Show the code for {0}", host ?? site))
        defer { grant.invalidate() }
        await applyPending(grant)
        let k = key.provider(grant)
        let mine: Totp?
        if let host {
            mine = try load().get(key: k, host: host).first { $0.username == username && $0.totp?.isPiece == true }?.totp
        } else {
            mine = try load().findWithFiles(key: k, query: site).first {
                $0.card != nil && $0.site == site && $0.username == username && $0.totp?.fixed == true && $0.totp?.isPiece == true
            }?.totp
        }
        throttle?.record(found: mine != nil)
        guard let mine, mine.piece != theirs.piece, let whole = try? totpJoin(mine: mine, theirs: theirs) else { return nil }
        activity?.recordActivity(theirs.fixed ? "cvv_shown" : "code_shown", site: host ?? site)
        return whole
    }

    /// Send code for a member's ask (SPEC.md 6.30), locked: a fresh user
    /// check, then this device's code for the login: its piece (which goes
    /// to another device of the vault) or, kept on one device, the whole
    /// code. With `theirs` (another device's piece for the ask), the two
    /// joined. nil: no code here for that login.
    func codeForAsk(site: String, username: String, member: String, theirs: Totp?) async throws -> Totp? {
        guard let host = Sites.lookupHost(site) else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Send {0} the code for {1}", member, host))
        defer { grant.invalidate() }
        await applyPending(grant)
        let k = key.provider(grant)
        let mine = try load().get(key: k, host: host).first {
            $0.username == username && $0.totp.map { !$0.secret.isEmpty && !$0.fixed } == true
        }?.totp
        throttle?.record(found: mine != nil)
        guard let mine else { return nil }
        if let theirs {
            guard mine.isPiece, theirs.isPiece, mine.piece != theirs.piece else { return mine.isPiece ? nil : mine }
            return try? totpJoin(mine: mine, theirs: theirs)
        }
        return mine
    }

    /// Get for what a person types on the home screen: "github" finds every
    /// login whose site is named github, each with its site; "github.com"
    /// is that site only. A fresh user check, then one lookup.
    func find(site: String) async throws -> [FoundLogin]? {
        guard let host = Sites.lookupHost(site) else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Get {0}", host))
        var kept = false
        defer { if !kept { grant.invalidate() } }
        let k = key.provider(grant)
        let r = try lookupFirst(grant, extra: [], query: host) { try $0.find(key: k, query: host) }
        kept = r.keptGrant
        // `find` leaves files out; the in-memory answer is `findWithFiles`'.
        let found = lockedFirst(Self.recentFirst(r.found.filter { $0.file == nil }, \.recent))
        throttle?.record(found: !found.isEmpty)
        note("get", host, found)
        return found
    }

    /// The locked home screen's Get: `find`, plus files whose label is the
    /// typed name (`Tax return`), as names only. Not for AutoFill.
    /// `refresh` runs first under the Get's own check (a Mac member account
    /// opening a changed share package); what it returns replaces the
    /// store before the lookup.
    func findWithFiles(site: String,
                       refresh: (@Sendable (DeviceKeyProvider) throws -> QuickRefresh?)? = nil) async throws -> [FoundLogin]? {
        let query = Sites.isBareName(site)
            ? Sites.clean(site)
            : Sites.lookupHost(site)
        guard let query, !query.isEmpty else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Get {0}", query))
        var kept = false
        defer { if !kept { grant.invalidate() } }
        var extra: [QuickRefresh] = []
        if let refresh {
            do {
                if let r = try refresh(key.provider(grant)) { extra.append(r) }
            } catch {
                // What the store holds still answers the Get.
                Log.net("quick refresh: \(error)")
            }
        }
        let k = key.provider(grant)
        let r = try lookupFirst(grant, extra: extra, query: query) { try $0.findWithFiles(key: k, query: query) }
        kept = r.keptGrant
        let found = lockedFirst(Self.recentFirst(r.found, \.recent))
        throttle?.record(found: !found.isEmpty)
        note("get", query, found)
        return found
    }

    /// Get held: `findWithFiles`, but in what the decoy vault
    /// shows (and the logins shared with this device, the same in either
    /// vault), so a Get someone watches answers as the decoy will once it
    /// is unlocked. No Recent marks and no order from locked uses: those
    /// follow the real vault. Recorded as a Get.
    func findDecoy(site: String) async throws -> [FoundLogin]? {
        let query = Sites.isBareName(site) ? Sites.clean(site) : Sites.lookupHost(site)
        guard let query, !query.isEmpty else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Get {0}", query))
        defer { grant.invalidate() }
        await settled()
        let k = key.provider(grant)
        var stores: [(store: QuickStore, shared: Bool)] = [(load(decoyURL), false)]
        stores += loadTagged().filter(\.shared)
        let found = try stores.flatMap { s in
            try s.store.findWithFiles(key: k, query: query).map { var f = $0; f.shared = s.shared; f.recent = false; return f }
        }
        throttle?.record(found: !found.isEmpty)
        note("get", query, found)
        return found
    }

    /// Replaces the shared store with `entries` under a check the caller
    /// already holds (a member accepting a share package).
    func rebuildShared(entries: [Entry], grant: AuthGrant) async throws {
        await settled()
        try rebuild(entries, grant, to: sharedURL ?? url)
    }

    /// AutoFill's lookup for the site the system names, under one user
    /// check. `exact`: logins saved for this site (any host with the same
    /// registrable domain). Only when there are none, `similar`: logins for
    /// other sites with the same name, so banking.northbank.com.au still
    /// shows one saved under northbank.com or plain "northbank". A similar login
    /// is for another site: it is shown with that site and filled only when
    /// the person picks it, never at once.
    func fill(site: String) async throws -> FillMatches? {
        guard let host = Sites.lookupHost(site) else { return nil }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Get {0}", host))
        defer { grant.invalidate() }
        await applyPending(grant)
        let stores = loadAll()
        let k = key.provider(grant)
        // A bare host ("intranet") is already a name lookup: nothing is exact.
        let exact = Sites.has(host, ".") || Sites.has(host, ":") ? try lockedFirst(Self.recentFirst(stores.flatMap { try $0.find(key: k, query: host) }, \.recent)) : []
        guard exact.isEmpty, let name = Sites.siteName(host) else {
            throttle?.record(found: !exact.isEmpty)
            note("fill", host, exact)
            return FillMatches(exact: exact, similar: [])
        }
        let similar = try lockedFirst(Self.recentFirst(stores.flatMap { try $0.find(key: k, query: name) }.filter { $0.site != host }, \.recent))
        throttle?.record(found: !similar.isEmpty)
        note("fill", host, similar)
        return FillMatches(exact: [], similar: similar)
    }

    /// What a queued save's note is sealed to (`SharedContainer.addProposal`):
    /// this device's key, public half. No user check.
    private var noteKey: Data? { try? key.publicKey() }

    /// This device's quick key, public half: what the other devices seal its lists and notes to.
    nonisolated var ownPublicKey: Data? { try? key.publicKey() }

    /// The locked home's list of unsynced changes: one user check, then
    /// each note is opened with the device key. This device's own saves,
    /// then the ones for the owner of the shared logins.
    func unsynced(main: SharedContainer) async throws -> UnsyncedList {
        let grant = try await auth.authenticate(reason: tr("Show unsynced changes"))
        defer { grant.invalidate() }
        return unsynced(main: main, key: key.provider(grant), own: try key.publicKey())
    }

    /// The Inbox (docs/APP-UI.md "Inbox"): one user check for both lists,
    /// what arrived from the other devices and what waits for the vault.
    func inbox(main: SharedContainer) async throws -> InboxList {
        let grant = try await auth.authenticate(reason: tr("Open your Inbox"))
        defer { grant.invalidate() }
        let k = key.provider(grant)
        let own = try key.publicKey()
        return InboxList(arrived: news(main: main, key: k, own: own), waiting: unsynced(main: main, key: k, own: own))
    }

    private func unsynced(main: SharedContainer, key k: DeviceKeyProvider, own: Data) -> UnsyncedList {
        let mine = main.unsynced(key: k, ownKey: own)
        let theirs = main.member.unsynced(key: k, ownKey: own, shared: true, limit: UnsyncedChange.maxListed - mine.changes.count)
        return UnsyncedList(changes: mine.changes + theirs.changes, more: mine.more + theirs.more)
    }

    /// The locked home's "changes from your other devices" (SPEC.md 6.26):
    /// one user check, then the notes an unlocked device sealed to this
    /// one are opened. What was used there leaves out the logins this
    /// device used itself while locked (its own uses reach the vault's
    /// Recent through its activity box, so they come back with the rest).
    func news(main: SharedContainer) async throws -> NewsList {
        let grant = try await auth.authenticate(reason: tr("Show changes from your other devices"))
        defer { grant.invalidate() }
        return news(main: main, key: key.provider(grant), own: try key.publicKey())
    }

    private func news(main: SharedContainer, key k: DeviceKeyProvider, own: Data) -> NewsList {
        let listed = main.newsNotes().compactMap { try? openUnsyncedNote(key: k, ownKey: own, sealed: $0) }
        // With what the other devices used while locked, told by them: each login once, at its newest use.
        var told: [Data: UnsyncedNote] = [:]
        // A change is listed once, as the change.
        let changed = Set(listed.filter { $0.kind != "used" }.map { NewsList.login($0.site, $0.username) })
        for sealed in main.newsUses() {
            guard let n = try? openUnsyncedNote(key: k, ownKey: own, sealed: sealed), n.kind == "used" else { continue }
            let id = NewsList.login(n.site, n.username)
            if !changed.contains(id), (told[id]?.at ?? 0) < n.at { told[id] = n }
        }
        var notes = listed.filter { n in n.kind != "used" || (told[NewsList.login(n.site, n.username)]?.at ?? 0) <= n.at }
        let kept = Set(notes.filter { $0.kind == "used" }.map { NewsList.login($0.site, $0.username) })
        notes += told.filter { !kept.contains($0.key) }.values
        notes = notes.filter { $0.kind != "used" } + notes.filter { $0.kind == "used" }.sorted { $0.at > $1.at }.prefix(NewsNotes.maxUsed)
        var usedHere = Set<Data>()
        if notes.contains(where: { $0.kind == "used" }) {
            for sealed in main.useNotes() {
                guard let n = try? openUnsyncedNote(key: k, ownKey: own, sealed: sealed) else { continue }
                usedHere.insert(NewsList.login(n.site, n.username))
            }
        }
        let rows = notes.map {
            UnsyncedChange(site: $0.site, username: $0.username, kind: $0.kind,
                           at: Date(timeIntervalSince1970: TimeInterval($0.at)), shared: false, by: $0.by)
        }
        let changes = rows.filter { $0.kind != "used" }
        return NewsList(changes: changes,
                        used: rows.filter { $0.kind == "used" && !usedHere.contains(NewsList.login($0.site ?? "", $0.username)) },
                        more: max(0, main.news - changes.count))
    }

    /// The locked Add flow: one user check, then the login goes into this
    /// device's quick store (so Get finds it here at once) and into the main
    /// vault's inbox as a proposal. The same in the app and in the AutoFill
    /// extension. `toShared`: into the logins someone shared with this
    /// device (the owner gets it) instead of its own vault; nil: its own
    /// vault when it has one, otherwise the shared logins. Add's "Save to"
    /// sets it, and a locked Edit of a shared login passes true.
    func lockedAdd(_ entry: Entry, main: SharedContainer, toShared: Bool? = nil) async throws {
        let noteKey = self.noteKey
        if toShared ?? (main.vault() == nil), main.member.vault() != nil {
            let member = main.member
            try await lockedAdd(entry, shared: true) { try member.addProposal($0, noteKey: noteKey) }
        } else {
            try await lockedAdd(entry) { try main.addProposal($0, noteKey: noteKey) }
            // The daily reminder follows the inbox (app and extensions alike).
            UnsyncedReminder.saved(main)
        }
    }

    /// An Edit from the browser extension while locked: one user check
    /// ("Save host"), then the login saved as `before` on that site becomes
    /// `username` and `password`, its notes and code kept: a locked Edit,
    /// approved at the next unlock. False: no such login here.
    func browserEdit(site: String, before: String, username: String, password: String,
                     main: SharedContainer) async throws -> Bool {
        guard let host = Sites.lookupHost(site), !password.isEmpty else { throw SiteError() }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Save {0}", host))
        defer { grant.invalidate() }
        await applyPending(grant)
        let k = key.provider(grant)
        let s = load(url)
        guard let was = try s.get(key: k, host: host).first(where: { $0.passkey == nil && $0.username == before }) else { return false }
        var entry = EntryList.new(site: host, username: username, password: password, notes: was.notes, quick: true,
                                  totp: was.totp, loginPage: "")
        entry.editOf = before
        // The password as this device had it: approving keeps the login's own, which may be newer.
        entry.keepsPassword = password == was.password
        // Only what it changes (SPEC.md 6.20): approving it keeps the rest of the login.
        entry.changes = [password != was.password ? "password" : nil, username != before ? "username" : nil].compactMap { $0 }
        if entry.changes.isEmpty { entry.changes = ["password"] }
        try main.addProposal(entry, noteKey: noteKey)
        UnsyncedReminder.saved(main)
        let credential = Credential(username: username, password: password, totp: was.totp, notes: was.notes)
        try s.upsertEdit(key: k, host: host, wasUsername: before, credential: credential)
        try save(s, to: url)
        activity?.recordActivity("edit", site: host)
        return true
    }

    /// Save 2FA code from the browser extension while locked: one user
    /// check ("Save host"), then `code` goes on the site's login named
    /// `username` (or its only login) as a locked Edit, approved at the next
    /// unlock. The quick store keeps no code for it meanwhile: a whole code
    /// is never kept here, and its piece needs the unlocked vault (SPEC.md
    /// 6.23). `.pick`: several logins and no username; nil: none.
    func browserAddCode(site: String, username: String, code: Totp, main: SharedContainer) async throws -> AddedCode? {
        guard let host = Sites.lookupHost(site) else { throw SiteError() }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Save {0}", host))
        defer { grant.invalidate() }
        await applyPending(grant)
        let k = key.provider(grant)
        let s = load(url)
        // A code goes on a password login, never a passkey (it has the same username on many sites).
        let logins = try s.get(key: k, host: host).filter { $0.passkey == nil }
        let matching = username.isEmpty ? logins : logins.filter { $0.username == username }
        guard let was = matching.first else { return nil }
        // Asked only when the usernames differ: two logins with one username would be asked again and again.
        let names = matching.map(\.username).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        if names.count > 1 { return .pick(names) }
        var t = code
        t.alone = was.totp?.alone == true
        var entry = EntryList.new(site: host, username: was.username, password: was.password, notes: was.notes, quick: true,
                                  totp: t, loginPage: "")
        entry.editOf = was.username
        // Only the code changes: approving sets it and keeps the rest of the login, which may be newer (SPEC.md 6.20).
        entry.keepsPassword = true
        entry.changes = ["totp"]
        try main.addProposal(entry, noteKey: noteKey)
        UnsyncedReminder.saved(main)
        let credential = Credential(username: was.username, password: was.password, totp: t.alone ? t : nil, notes: was.notes)
        try s.upsertEdit(key: k, host: host, wasUsername: was.username, credential: credential)
        try save(s, to: url)
        activity?.recordActivity("edit", site: host)
        return .saved(username: was.username, locked: true)
    }

    /// Files that reach the locked app (a drop, Open With): the one user
    /// check for the whole drop, before any is saved ([lockedAddFile]).
    func fileDropCheck(count: Int, first: String) async throws {
        let reason = count == 1 ? tr("Add {0}", first) : trn(count, "Add {0} files")
        let grant = try await auth.authenticate(reason: reason)
        grant.invalidate() // no key operation: the check is the user's yes
    }

    /// One dropped file, after [fileDropCheck]: encrypted into the blob
    /// store and its entry queued in the main vault's inbox with a note,
    /// like a locked Add. A file is not in the quick store: it joins the
    /// vault at the next unlock or automatic sync.
    func lockedAddFile(_ data: Data, name: String, mime: String, label: String = "", notes: String = "", folder: String = "",
                       main: SharedContainer, blobs: BlobStore) throws {
        guard main.vault() != nil else { throw StorageError(message: "No vault") }
        let entry = try VaultFiles.seal(data, name: name, mime: mime, label: label, notes: notes, folder: folder, into: blobs)
        try main.addProposal(entry, noteKey: noteKey)
        UnsyncedReminder.saved(main)
    }

    /// [fileDropCheck], then [lockedAddFile] for each. Returns how many were saved.
    func lockedAddFiles(_ files: [(data: Data, name: String, mime: String)], main: SharedContainer,
                        blobs: BlobStore) async throws -> Int {
        guard main.vault() != nil, !files.isEmpty else { throw StorageError(message: "No vault") }
        try await fileDropCheck(count: files.count, first: files[0].name)
        for f in files { try lockedAddFile(f.data, name: f.name, mime: f.mime, main: main, blobs: blobs) }
        return files.count
    }

    /// A new card, ID, Wi-Fi network, secure note or SSH key from the
    /// locked home's +: one user check ("Add <title>", as for a login),
    /// then it goes into the main vault's inbox with its note, like a
    /// locked login Add, and an "add" in the activity log. Nothing goes into the quick store: the item
    /// joins the vault (and, after that unlock's rebuild, a locked Get)
    /// at the next unlock or automatic sync. Only a new item: no site,
    /// username, password, passkey or file, not an edit or a delete.
    /// `photos` (a card's or an ID's, already cleaned by `Photos.clean`):
    /// under the same check, each is sealed into the blob store and queued
    /// first as a photo file entry in "Scans", like a dropped file, and the
    /// item lists them by the ids they will have in the vault
    /// (`addProposal`), so the card and its photos join together.
    func lockedAddItem(_ entry: Entry, photos: [Data] = [], main: SharedContainer, blobs: BlobStore? = nil) async throws {
        guard var item = entry.item, entry.host.isEmpty, entry.username.isEmpty, entry.password.isEmpty,
              entry.passkey == nil, entry.file == nil, entry.editOf == nil, !entry.deleted else { throw SiteError() }
        guard photos.isEmpty || (ScanPhotos.kept(item.kind) && blobs != nil) else { throw SiteError() }
        guard main.vault() != nil else { throw StorageError(message: "No vault") }
        let title = Items.title(item)
        let grant = try await auth.authenticate(reason: tr("Add {0}", title))
        grant.invalidate() // no key operation: the check is the user's yes
        var entry = entry
        if let blobs, !photos.isEmpty {
            // Sealed first, so a photo too large or not stored queues nothing.
            let label = ScanPhotos.label(item)
            let when = Date()
            var files: [Entry] = []
            do {
                for (i, data) in photos.prefix(ScanPhotos.limit).enumerated() {
                    files.append(try VaultFiles.seal(data, name: Photos.name(at: when, index: i), mime: Photos.mime, label: label,
                                                     notes: "", folder: ScanPhotos.folder, into: blobs))
                }
            } catch {
                // No entry names them: nothing would ever remove them.
                files.compactMap { $0.file?.blob }.forEach { blobs.delete($0) }
                throw error
            }
            let ids = try files.map { try main.addProposal($0, noteKey: noteKey) }
            item = itemWithPhotos(item: item, ids: ids)
            entry.item = item
        }
        try main.addProposal(entry, noteKey: noteKey)
        UnsyncedReminder.saved(main)
        // In the activity log as a locked login Add is, by its title.
        activity?.recordActivity("add", site: title)
    }

    /// A member's Edit of a secure note someone shared with this device
    /// (SPEC.md 6.11): one user check, then sealed with the shared vault
    /// into its inbox, naming the note by its id (`editOf`). The owner
    /// reviews it; the shared quick store keeps the note as it was until
    /// the owner's next package.
    func lockedNoteEdit(_ entry: Entry, main: SharedContainer) async throws {
        guard let item = entry.item, item.kind == "note", let id = entry.editOf, !id.isEmpty,
              entry.host.isEmpty, entry.username.isEmpty, entry.password.isEmpty,
              entry.passkey == nil, entry.file == nil, !entry.deleted else { throw SiteError() }
        let member = main.member
        guard member.vault() != nil else { throw StorageError(message: "No shared vault") }
        let grant = try await auth.authenticate(reason: tr("Save {0}", Items.title(item)))
        grant.invalidate() // no key operation: the check is the user's yes
        try member.addProposal(entry, noteKey: noteKey)
    }

    func lockedAdd(_ entry: Entry, shared: Bool = false, propose: @Sendable (Entry) throws -> Void) async throws {
        guard let host = Sites.lookupHost(entry.host) else { throw SiteError() }
        guard !entry.password.isEmpty else { throw SiteError() }
        let grant = try await auth.authenticate(reason: tr("Add {0}", host))
        defer { grant.invalidate() }
        // A package waiting would otherwise replace the store without this save.
        await applyPending(grant)
        try propose(entry)
        let at = shared ? sharedURL ?? url : url
        let s = load(at)
        let credential = Credential(username: entry.username, password: entry.password, totp: entry.totp, notes: entry.notes)
        if let was = entry.editOf {
            // A locked Edit: the login saved as `was` becomes this one here.
            try s.upsertEdit(key: key.provider(grant), host: host, wasUsername: was, credential: credential)
        } else {
            try s.upsert(key: key.provider(grant), host: host, credential: credential)
        }
        try save(s, to: at)
        if !shared { activity?.recordActivity(entry.editOf == nil ? "add" : "edit", site: host) }
    }

    // MARK: Passkeys (SPEC 6.13)

    /// A passkey sign-in: one user check, then the passkeys for exactly
    /// `rpId` (and only the ids in `allow`, if the site sent any).
    func passkeys(rpId: String, allow: [Data]) async throws -> [Passkey] {
        guard Sites.lookupHost(rpId) != nil else { throw SiteError() }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Sign in to {0}", rpId))
        defer { grant.invalidate() }
        await applyPending(grant)
        let found = try load().passkeys(key: key.provider(grant), rpId: rpId, allow: allow)
        throttle?.record(found: !found.isEmpty)
        if found.isEmpty { activity?.recordActivity("get_none") } else { activity?.recordActivity("passkey", site: rpId) }
        return found
    }

    /// "Vulti…" on a sign-in that takes a passkey or a password: one user
    /// check, then the passkeys for exactly `rpId` (`passkeys`) and the
    /// logins saved for `site`, the page's own (`fill`'s `exact`; never a
    /// similar site's), so the person picks which to sign in with.
    func signIn(rpId: String, allow: [Data], site: String) async throws -> SignInChoices {
        guard Sites.lookupHost(rpId) != nil else { throw SiteError() }
        try allowed()
        let grant = try await auth.authenticate(reason: tr("Sign in to {0}", rpId))
        defer { grant.invalidate() }
        await applyPending(grant)
        let k = key.provider(grant)
        let keys = try load().passkeys(key: k, rpId: rpId, allow: allow)
        var logins: [FoundLogin] = []
        // The page's site, and the site the passkey is for when it differs
        // (login.microsoftonline.com signs in to login.microsoft.com): the
        // browser has checked that the page may use that site's passkeys.
        var hosts: [String] = []
        for h in [Sites.lookupHost(site), Sites.lookupHost(rpId)].compactMap({ $0 })
        where (Sites.has(h, ".") || Sites.has(h, ":")) && !hosts.contains(h) { hosts.append(h) }
        if !hosts.isEmpty {
            let stores = loadAll()
            var seen = Set<Data>()
            let all = try hosts.flatMap { h in try stores.flatMap { try $0.find(key: k, query: h) } }
                .filter { $0.file == nil && seen.insert(Sites.loginKey($0.site, $0.username)).inserted }
            logins = try lockedFirst(Self.recentFirst(all, \.recent))
            if !logins.isEmpty { note("fill", hosts[0], logins) }
        }
        throttle?.record(found: !keys.isEmpty || !logins.isEmpty)
        if keys.isEmpty && logins.isEmpty { activity?.recordActivity("get_none") }
        else if !keys.isEmpty { activity?.recordActivity("passkey", site: rpId) }
        return SignInChoices(passkeys: keys, logins: logins)
    }

    /// A site asks to save a passkey: the locked Add flow. One user check;
    /// the new passkey goes into this device's quick store (usable at once)
    /// and into the main vault's inbox as a proposal, which the next unlock
    /// always adds as a new entry. Refused if this device already holds one
    /// of `excluded` for the site (the site says the account has it).
    func createPasskey(rpId: String, userName: String, userHandle: Data, excluded: [Data],
                       propose: @Sendable (Entry) throws -> Void) async throws -> Passkey {
        let pk = try passkeyCreate(rpId: rpId, userHandle: userHandle, userName: userName,
                                   userDisplayName: "", now: VaultOps.now())
        guard let host = Sites.lookupHost(pk.rpId) else { throw SiteError() }
        let grant = try await auth.authenticate(reason: tr("Save a passkey for {0}", pk.rpId))
        defer { grant.invalidate() }
        await applyPending(grant)
        let s = load()
        let k = key.provider(grant)
        if !excluded.isEmpty, !(try s.passkeys(key: k, rpId: pk.rpId, allow: excluded)).isEmpty {
            throw PasskeyExists()
        }
        try propose(EntryList.passkey(pk))
        try s.upsert(key: k, host: host, credential: Credential(username: pk.userName, password: "", passkey: pk))
        try save(s)
        return pk
    }

    func createPasskey(rpId: String, userName: String, userHandle: Data, excluded: [Data],
                       main: SharedContainer) async throws -> Passkey {
        let noteKey = self.noteKey
        let pk = try await createPasskey(rpId: rpId, userName: userName, userHandle: userHandle, excluded: excluded) {
            try main.addProposal($0, noteKey: noteKey)
        }
        UnsyncedReminder.saved(main)
        return pk
    }

    // MARK: Locked uses (docs/APP-UI.md "Locked home")

    /// A login copied from a locked Get of this device's own vault (`site`
    /// and `username` as Get showed them): noted for Recent, sealed to the
    /// quick key's public half (no key operation, no approval). The next
    /// unlock of the main vault reads it; until then Get keeps its order.
    func used(site: String, username: String) {
        guard let activity, activity.vault() != nil, let host = Sites.lookupHost(site) else { return }
        // The next Get, still locked, lists it first and marks it (this process only: nothing on disk names it).
        lockedUses[Sites.loginKey(EntryList.rootKey(host), username)] = VaultOps.now()
        // Into the box too, sealed to the vault (the AutoFill extensions' too):
        // any device's next unlock, or one this device meets while locked, puts
        // it in Recent (docs/APP-PROTOCOL.md "Activity while locked").
        activity.recordActivity(EntryList.usedEvent, site: host, name: username)
        guard let own = try? key.publicKey() else { return }
        let note = UnsyncedNote(site: host, username: username, kind: "used", at: VaultOps.now())
        do { try activity.addUse(try sealUnsyncedNote(deviceKey: own, note: note)) } catch { Log.net("locked use: \(error)") }
        // And told to the vault's other devices, sealed to each one's quick
        // key, so their locked home lists it with no device unlocked
        // (docs/APP-PROTOCOL.md "Uses told by a locked device").
        // With this device's name, so their list says who used it.
        var told = note
        told.by = activity.ownName()
        activity.takeUses(activity.peerKeys().filter { $0 != own }.compactMap { k in
            (try? sealUnsyncedNote(deviceKey: k, note: told)).map { RelayUse(to: SharedContainer.keyId(k), at: note.at, note: Wire.b64($0)) }
        }, own: own)
    }

    /// A login filled on a site it is not saved for (`site`, `username`:
    /// the login as Get showed it; `page`: where it was filled): that
    /// site becomes one of its alternate sites (SPEC.md 6.32). Noted in
    /// the activity box, sealed to the vault (no key operation, no
    /// approval); the next unlock, here or on a device this one meets,
    /// adds it, and the quick stores built after find the login there.
    /// Returns whether it was noted.
    @discardableResult func usedOn(site: String, username: String, page: String) -> Bool {
        guard let activity, activity.vault() != nil,
              let home = Sites.ofLogin(Sites.lookupHost(site) ?? site),
              let alt = try? normalizeHost(host: Sites.lookupHost(page) ?? page), home != alt else { return false }
        activity.recordActivity(EntryList.altSiteEvent, site: home + " " + alt, name: username)
        return true
    }

    /// Unlocked, under the rebuild's approval: the uses noted while locked,
    /// as entry id to when (the latest of each), for the main vault's
    /// `entries` (live, same site and username). One key operation each;
    /// they are emptied after, all but any noted meanwhile. Nothing to
    /// write needs no approval, so then they wait for one.
    func takeUses(entries: [Entry], session: SessionGrant) async -> [String: UInt64] {
        guard let activity else { return [:] }
        let notes = activity.useNotes()
        guard !notes.isEmpty, Self.quickSites(entries) > 0, let own = try? key.publicKey(),
              let grant = try? await session.grant(auth, reason: tr("Update quick access")) else { return [:] }
        let k = key.provider(grant)
        var bySite: [String: [Entry]] = [:]
        for e in entries where !e.deleted {
            if let h = Sites.ofLogin(e.host) { bySite[h, default: []].append(e) }
        }
        var used: [String: UInt64] = [:]
        for sealed in notes {
            let n: UnsyncedNote
            do { n = try openUnsyncedNote(key: k, ownKey: own, sealed: sealed) } catch VultiError.DeviceKey {
                return [:] // no approval: kept for the next unlock
            } catch {
                continue // not readable (another key): dropped
            }
            guard n.kind == "used", let h = Sites.ofLogin(n.site) else { continue }
            for e in bySite[h] ?? [] where e.username == n.username && (used[e.id] ?? 0) < n.at { used[e.id] = n.at }
        }
        // Any noted while these were read stay for next time.
        activity.keepUses(Array(activity.useNotes().dropFirst(notes.count)))
        return used
    }

    /// The order a rebuild writes each site's logins in: per site, its
    /// quick logins' usernames as `entries` has them, each marked when it
    /// is in `recent` (entry ids). A Recent change that moves a site's
    /// logins, or puts a login in or out of Recent, is a new store; one
    /// that only moves sites is not.
    static func order(_ entries: [Entry], recent: Set<String> = []) -> [String] {
        entries.filter { $0.quick && $0.isLive }
            .compactMap { (e: Entry) -> (String, String)? in
                guard let host = Sites.of(e) else { return nil }
                let mark = recent.contains(e.id) ? "\u{0}recent" : ""
                // Its alternate sites are slots of their own: a change there is a new store.
                let alt = e.altHosts.isEmpty ? "" : "\u{0}alt:" + e.altHosts.joined(separator: ",")
                return (host, e.username + mark + alt)
            }
            .enumerated().sorted { $0.element.0 != $1.element.0 ? $0.element.0 < $1.element.0 : $0.offset < $1.offset }
            .map { $0.element.0 + "\u{0}" + $0.element.1 }
            // Cards (SPEC.md 6.24): one opened is marked, so opening one is a new store too.
            + entries.filter { isQuickItem($0) }
                .map { "item\u{0}" + ($0.item?.title ?? "") + (recent.contains($0.id) ? "\u{0}recent" : "") }
    }

    /// A card the core's rebuild writes: live, of kind "card", with a number.
    static func isQuickCard(_ e: Entry) -> Bool {
        e.isLive && e.item?.kind == "card"
            && !(e.item?.fields["number"]?.trimmingCharacters(in: .whitespaces).isEmpty ?? true)
    }

    /// Any item the core's rebuild writes: a card, an ID, a Wi-Fi network, a
    /// secure note or an SSH key (SPEC.md 6.25).
    static func isQuickItem(_ e: Entry) -> Bool {
        isQuickCard(e) || (e.isLive && ["identity", "wifi", "note", "ssh"].contains(e.item?.kind ?? ""))
    }

    /// The word each kind is also found by.
    static let kindWords = ["card": "card", "identity": "id", "wifi": "wifi", "note": "note", "ssh": "ssh"]

    /// `found` with the logins in Recent first; a stable order otherwise
    /// (each store's own order after that).
    static func recentFirst<T>(_ found: [T], _ recent: KeyPath<T, Bool>) -> [T] {
        found.filter { $0[keyPath: recent] } + found.filter { !$0[keyPath: recent] }
    }

    /// Logins used from a locked Get since this process started (site key
    /// and username to when): in memory only.
    private var lockedUses: [Data: UInt64] = [:]

    /// `found` (already Recent first) with those used from a locked Get
    /// since on top, newest first, and marked.
    private func lockedFirst<T>(_ found: [T], site: (T) -> String, user: (T) -> String, mark: (inout T) -> Void) -> [T] {
        guard !lockedUses.isEmpty else { return found }
        let at = found.map { lockedUses[Sites.loginKey(EntryList.rootKey(site($0)), user($0))] }
        return found.indices.sorted { (at[$0] ?? 0, -$0) > (at[$1] ?? 0, -$1) }.map { i in
            var x = found[i]
            if at[i] != nil { mark(&x) }
            return x
        }
    }
    private func lockedFirst(_ found: [FoundLogin]) -> [FoundLogin] {
        lockedFirst(found, site: { $0.site }, user: { $0.username }, mark: { $0.recent = true })
    }

    /// Rebuilds the store from an unlocked vault's entries. Needs one key
    /// operation per site; all of them run under the session's one grant,
    /// which is asked for only if there is at least one site to write and
    /// no grant yet.
    /// `recent`: the entry ids in this device's Recent, marked in the store
    /// so a locked Get lists them first with the Recent icon.
    /// `decoyIds`: the entries the decoy vault shows; the decoy's store
    /// (for Get held) is written from them. Their sites are the
    /// vault's own, so with `memo` it costs no key operation.
    func rebuild(entries: [Entry], session: SessionGrant, memo: QuickKeyMemo? = nil,
                 unlocked: UnlockedVault? = nil, recent: [String] = [], decoyIds: Set<String>? = nil) async throws {
        let grant: AuthGrant
        if Self.quickSites(entries) == 0 {
            grant = AuthGrant(context: nil) // no key operation will run
        } else {
            grant = try await session.grant(auth, reason: tr("Update quick access"))
        }
        await settled()
        try rebuild(entries, grant, memo: memo, recent: recent)
        if let decoyIds {
            // Retired logins the decoy shows ("Use retired logins as decoy") are in use there.
            let decoy = entries.filter { decoyIds.contains($0.id) }.map { e in var c = e; c.retiredAt = 0; return c }
            do { try Self.write(decoy, key.provider(grant), memo: memo, to: decoyURL) } catch {
                Log.net("decoy quick store: \(error)")
            }
        }
        if let memo, let unlocked { saveMemo(memo, unlocked) }
    }

    /// `memo`: the session's remembered key answers, so only new sites
    /// cost a key operation (with a big vault a full rebuild is thousands).
    private func rebuild(_ entries: [Entry], _ grant: AuthGrant, to at: URL? = nil, memo: QuickKeyMemo? = nil,
                         recent: [String] = []) throws {
        try Self.write(entries, key.provider(grant), memo: memo, recent: recent, to: at ?? url)
    }

    private static func write(_ entries: [Entry], _ k: DeviceKeyProvider, memo: QuickKeyMemo? = nil,
                              recent: [String] = [], to at: URL) throws {
        let decoys = UInt32(16 - quickSites(entries) % 16)
        let s = recent.isEmpty
            ? try memo.map { try QuickStore.rebuildWith(key: k, memo: $0, entries: entries, decoys: decoys) }
                ?? QuickStore.rebuild(key: k, entries: entries, decoys: decoys)
            : try QuickStore.rebuildRanked(key: k, memo: memo ?? QuickKeyMemo(), entries: entries, recent: recent, decoys: decoys)
        try save(s, to: at)
    }

    /// Distinct registrable domains with a quick, live login or one-time
    /// code, plus distinct live file labels (Get finds a file by its label).
    /// Must match what the core's rebuild writes (a site with only a code
    /// still takes a slot and a key operation).
    static func quickSites(_ entries: [Entry]) -> Int {
        let sites = Set(entries.filter { $0.quick && $0.isLive && (!$0.password.isEmpty || $0.totp != nil || $0.passkey != nil) }
            .compactMap(Sites.of))
        let files = Set(entries.filter { $0.isLive }.compactMap { $0.file?.label }
            .map { $0.lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ") }
            .filter { !$0.isEmpty && !$0.contains(".") })
        // Items: a name slot per title, one per kind's word, and an ID's kind of document
        // (titles that are also a site's name share its slot).
        func name(_ t: String) -> String { t.lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ") }
        let items = entries.filter { isQuickItem($0) }
        var itemNames = Set<String>()
        for e in items {
            guard let it = e.item else { continue }
            itemNames.insert(name(itemTitle(item: it)))
            itemNames.insert(kindWords[it.kind] ?? "card")
            if let doc = it.fields["document"] { itemNames.insert(name(doc)) }
        }
        itemNames = itemNames.filter { !$0.isEmpty && !$0.contains(".") }
        itemNames.subtract(files)
        return sites.count + files.count + itemNames.count
    }
}

/// The user check that covers quick-store rebuilds for one unlocked
/// session: the one from the unlock approval if there was one, otherwise
/// asked for on the first rebuild that needs it. Invalidated on lock.
final class SessionGrant: @unchecked Sendable {
    private let lock = NSLock()
    private var current: AuthGrant?
    private var pending: Task<AuthGrant, Error>?

    init(_ grant: AuthGrant? = nil) { current = grant }

    func grant(_ auth: Authenticator, reason: String) async throws -> AuthGrant {
        let (have, task): (AuthGrant?, Task<AuthGrant, Error>?) = lock.withLock {
            if let current { return (current, nil) }
            if let pending { return (nil, pending) }
            let t = Task { try await auth.authenticate(reason: reason) }
            pending = t
            return (nil, t)
        }
        if let have { return have }
        do {
            let g = try await task!.value
            lock.withLock { current = g; pending = nil }
            return g
        } catch {
            lock.withLock { pending = nil }
            throw error
        }
    }

    func invalidate() {
        let g: AuthGrant? = lock.withLock {
            let g = current
            current = nil
            pending?.cancel()
            pending = nil
            return g
        }
        g?.invalidate()
    }
}

/// What the locked home's "unsynced changes" shows.
struct UnsyncedList: Identifiable, Equatable, Sendable {
    let id = UUID()
    let changes: [UnsyncedChange]
    /// Further changes, not listed.
    let more: Int
}

/// The Inbox: what arrived from the other devices, and what waits here for the vault.
struct InboxList: Identifiable, Equatable, Sendable {
    let id = UUID()
    let arrived: NewsList
    let waiting: UnsyncedList

    static let empty = InboxList(arrived: NewsList(changes: [], used: [], more: 0), waiting: UnsyncedList(changes: [], more: 0))
}

/// What the locked home's "changes from your other devices" shows.
struct NewsList: Identifiable, Equatable, Sendable {
    let id = UUID()
    /// Added, edited or waiting for review there, newest first.
    let changes: [UnsyncedChange]
    /// Used there and not changed, newest first.
    let used: [UnsyncedChange]
    /// Further changes, counted and not listed.
    let more: Int

    /// One login, for telling this device's own uses from the others'.
    static func login(_ site: String, _ username: String) -> Data {
        Sites.loginKey((try? normalizeHost(host: site)) ?? site.lowercased(), username)
    }
}

/// New contents for the quick store, found under a Get's check: written
/// first, then `commit` records that they were taken.
struct QuickRefresh: @unchecked Sendable, Redacted {
    let entries: [Entry]
    let commit: () throws -> Void
    /// Those of `entries` in Recent, by id (a device package's `recent`).
    var recent: [String] = []
    /// For the shared store (a member's package); false: this device's own
    /// store (a device package of the main vault).
    var shared = true
}

struct PasskeyExists: Error, LocalizedError {
    var errorDescription: String? { tr("Vulti already has a passkey for this account") }
}

struct SiteError: Error, LocalizedError {
    var errorDescription: String? { tr("Not a site") }
}

/// What AutoFill found; see `QuickTier.fill`.
struct FillMatches: Sendable {
    var exact: [FoundLogin]
    var similar: [FoundLogin]

    /// Only the logins that carry a one-time code, for a code field. A
    /// piece of a code is offered too: it fills nothing, but picking it
    /// sends the piece so the code shows on another device (SPEC.md 6.23).
    var withCodes: FillMatches {
        FillMatches(exact: exact.filter(FillMatches.hasCode), similar: similar.filter(FillMatches.hasCode))
    }

    /// A code or this device's piece of one; not a member's "the owner keeps a code".
    static func hasCode(_ c: FoundLogin) -> Bool { c.totp.map { !$0.isOwnerMarker } ?? false }
}

/// What "Vulti…" offers on a sign-in that takes a passkey or a password.
struct SignInChoices: Sendable, Redacted {
    var passkeys: [Passkey]
    var logins: [FoundLogin]
    /// The one saved login where there is no passkey: filled at once, as
    /// AutoFill does. A passkey is never used at once here: the person
    /// passed over the one the system listed.
    var onlyLogin: FoundLogin? { passkeys.isEmpty && logins.count == 1 ? logins[0] : nil }
    var isEmpty: Bool { passkeys.isEmpty && logins.isEmpty }
}

/// How AutoFill names a found login in its list.
enum FillLabel {
    /// The username; for a code field, a code without a username shows the
    /// account or issuer from its QR instead.
    static func title(_ c: FoundLogin, codes: Bool) -> String {
        if !c.username.isEmpty { return c.username }
        if codes, let t = c.totp {
            if !t.account.isEmpty { return t.account }
            if !t.issuer.isEmpty { return t.issuer }
            return tr("One-time code")
        }
        return "—"
    }
}

enum OneTimeCode {
    /// The code to fill right now, or nil if the login has none. Computed
    /// at fill time, never earlier, so it is as fresh as it can be.
    static func now(_ totp: Totp?, at date: Date = Date()) -> String? {
        guard let totp else { return nil }
        return try? totpCode(totp: totp, unixSeconds: UInt64(max(0, date.timeIntervalSince1970))).code
    }
}

enum Sites {
    /// The name part of a lookup host, as the core's name slots use it:
    /// "northbank.com.au" -> "northbank", "northbank" -> "northbank". nil for an IP
    /// address.
    static func siteName(_ host: String) -> String? {
        isAddress(host) ? nil : firstPart(host)
    }

    // A site is read by code point, never by visible character, in which a
    // dot and a mark after it are one: Kotlin (`withoutWww`, `rootName` in
    // engine/ListModel.kt) and the core read it so.

    /// Whether `c` is in `host`.
    static func has(_ host: String, _ c: Unicode.Scalar) -> Bool { host.unicodeScalars.contains(c) }

    /// An IP address: a colon, or nothing but digits and dots.
    static func isAddress(_ host: String) -> Bool {
        has(host, ":") || host.unicodeScalars.allSatisfy { $0 == "." || ($0.value <= 0xFFFF && $0.properties.generalCategory == .decimalNumber) }
    }

    /// What stands before the first dot, dots at the start aside.
    static func firstPart(_ host: String) -> String? {
        host.unicodeScalars.split(separator: ".").first.map(String.init)
    }

    /// "https://www.Bank.com:443/login" -> "www.bank.com". Keeps the
    /// hostname only; the quick tier reduces it to the registrable domain.
    static func clean(_ input: String) -> String {
        RustCore.sites ? siteClean(address: input) : SitesBefore.clean(input)
    }

    /// `s` as the list compares, groups and searches text: in lower case, a
    /// Greek final sigma as any other.
    static func fold(_ s: String) -> String {
        let l = s.lowercased()
        return l.utf8.contains(0xCF) ? l.replacingOccurrences(of: "ς", with: "σ") : l
    }

    // What an import reads and compares text by. White space, lower case and
    // equality are spelled out here, not left to the language, so that Swift
    // and Kotlin (`Sites` in engine/PasswordImport.kt) answer the same for
    // every text.

    /// Unicode's spaces and line ends, the ASCII separators, and the
    /// invisible U+200B and U+FEFF that spreadsheets and web pages leave
    /// behind.
    static func isSpace(_ c: Unicode.Scalar) -> Bool {
        switch c.value {
        case 0x09...0x0D, 0x1C...0x20, 0x85, 0xA0, 0x1680, 0x2000...0x200B, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF: return true
        default: return false
        }
    }

    static func string<S: Sequence>(_ scalars: S) -> String where S.Element == Unicode.Scalar {
        var v = String.UnicodeScalarView()
        v.append(contentsOf: scalars)
        return String(v)
    }

    /// `s` without the white space at its ends.
    static func trim(_ s: String) -> String {
        let u = s.unicodeScalars
        guard let a = u.firstIndex(where: { !isSpace($0) }), let b = u.lastIndex(where: { !isSpace($0) }) else { return "" }
        return String(u[a...b])
    }

    /// `s` in lower case, letter by letter: Latin, Greek, Cyrillic and
    /// Armenian, whose letters no longer change between Unicode versions. A
    /// Greek capital sigma is always σ, as in a site's address.
    static func lower(_ s: String) -> String {
        if s.utf8.allSatisfy({ $0 < 0x80 }) { return s.lowercased() }
        var v = String.UnicodeScalarView()
        for c in s.unicodeScalars {
            switch c.value {
            case 0..<0x590, 0x1E00...0x1FFF, 0xFF21...0xFF3A: v.append(contentsOf: c.properties.lowercaseMapping.unicodeScalars)
            default: v.append(c)
            }
        }
        return String(v)
    }

    /// One login, by site and username, for a Set or a Dictionary: as bytes,
    /// since two Swift strings are equal when they only look the same, and a
    /// site takes a composed é and an e with an accent as two usernames.
    static func loginKey(_ site: String, _ username: String) -> Data { Data((site + "\u{0}" + username).utf8) }

    /// What a login's site is stored as: `clean`, without a leading
    /// "www." ("https://www.bank.com/login" -> "bank.com").
    static func site(_ input: String) -> String {
        RustCore.sites ? siteToStore(address: input) : withoutWww(clean(input))
    }

    /// A site without a leading "www." (what a new login is stored as, and
    /// what an import tells duplicates by). "www.com" and "www.gov.uk", which
    /// are other sites without it, stay as they are.
    static func withoutWww(_ host: String) -> String {
        RustCore.sites ? siteWithoutWww(host: host) : SitesBefore.withoutWww(host)
    }

    private static let known = LabelCache()

    /// What the core shows, finds and groups a login's site by, asked once per site.
    private static func labels(_ host: String) -> SiteLabels {
        if let l = known.get(host) { return l }
        let l = siteLabels(host: host)
        known.set(host, l)
        return l
    }

    /// A stored site as the list names, sorts and groups it: its
    /// registrable domain (the core's `normalizeHost`, by the public suffix
    /// list), so "beta.foreflight.com" is "foreflight.com", under F, with
    /// the site's other logins. Anything that is not a domain (an address,
    /// "localhost") is shown without a leading "www.".
    static func shown(_ host: String) -> String {
        RustCore.sites ? labels(host).shown : SitesBefore.shown(host)
    }

    /// What search matches a login's site by: its root name, the
    /// registrable domain without its public suffix ("beta.foreflight.com"
    /// -> "foreflight", "login.bbc.co.uk" -> "bbc"), so neither a subdomain
    /// nor ".com" finds it. An address or "localhost" is matched whole.
    static func rootName(_ host: String) -> String {
        RustCore.sites ? labels(host).name : SitesBefore.rootName(host)
    }

    /// The key site rows group logins by, and an import tells duplicates by:
    /// one registrable domain.
    static func rootKey(_ host: String) -> String {
        RustCore.sites ? labels(host).key : lower(shown(host))
    }

    /// True for a bare site name ("github"), false for a host or address.
    static func isBareName(_ asked: String) -> Bool {
        let c = clean(asked)
        return !c.isEmpty && !has(c, ".") && !has(c, ":")
    }

    /// What Add is prefilled with after "None found": a bare name gets
    /// ".com", to be corrected in the form.
    static func fullSite(_ asked: String) -> String {
        isBareName(asked) ? clean(asked) + ".com" : asked
    }

    /// The quick-tier lookup key, or nil if `input` is not a site.
    static func lookupHost(_ input: String) -> String? {
        RustCore.sites ? siteLookup(address: input) : SitesBefore.lookupHost(input)
    }

    /// The site of a login in the vault, by its host as stored. Not for a
    /// page's host: one an earlier version stored as "bank.com.." is
    /// bank.com's login, but a page there is not bank.com's.
    static func ofLogin(_ host: String) -> String? {
        RustCore.sites ? siteOfLogin(host: host) : try? normalizeHost(host: host)
    }

    /// The site a login or a passkey is found by.
    static func of(_ e: Entry) -> String? {
        if let p = e.passkey { return try? normalizeHost(host: p.rpId) }
        return ofLogin(e.host)
    }
}

/// Which code runs: the core's (`sites.rs`, `password_import.rs`,
/// `list_model.rs` and the smaller ones named below), or the one that was written here, kept until the core's
/// has shipped. Chosen at build time: `VULTI_RUST` (Rust.xcconfig).
enum RustCore {
    #if VULTI_RUST
    static let sites = true
    static let list = true
    #else
    static let sites = false
    static let list = false
    #endif
    /// The importer, and how a new login is made (PasswordImport.swift).
    static let imports = sites
    /// What items are called and saved as (Items.swift).
    static let items = sites
    /// The limit on locked lookups (GetThrottle.swift).
    static let limits = sites
    /// The joining screens' steps, and the names in them (JoinProgress.swift).
    static let joins = sites
    /// When a device's pin may change (Refresh.swift).
    static let roster = sites
    /// Scan card (CardScan.swift).
    static let cards = sites
    /// Placing imported one-time codes (PasswordImport.swift).
    static let codes = sites
}

/// The site rule as it was written here: what `Sites` answers with
/// `RustCore.sites` off, and what the core's is compared with (SitesTest.swift).
enum SitesBefore {
    /// "https://www.Bank.com:443/login" -> "www.bank.com". Keeps the
    /// hostname only; the quick tier reduces it to the registrable domain.
    static func clean(_ input: String) -> String {
        // By scalar, not by character: a mark after a "/" or an "@" does not hide it.
        var s = Array(Sites.lower(Sites.trim(input)).unicodeScalars)[...]
        if let i = s.indices.first(where: { s[$0...].starts(with: "://".unicodeScalars) }) { s = s[(i + 3)...] }
        if let i = s.firstIndex(where: { $0 == "/" || $0 == "?" || $0 == "#" }) { s = s[..<i] }
        if let at = s.lastIndex(of: "@") { s = s[(at + 1)...] }
        func digits(_ p: ArraySlice<Unicode.Scalar>) -> Bool { p.allSatisfy { ("0"..."9").contains($0) } }
        if s.first == "[" {
            // An IPv6 address with a port: the brackets hold the address.
            if let end = s.firstIndex(of: "]"), s[(end + 1)...].first == ":", digits(s[(end + 2)...]) { s = s[...end] }
        } else if s.filter({ $0 == ":" }).count > 1,
                  s.allSatisfy({ ("0"..."9").contains($0) || ("a"..."f").contains($0) || $0 == ":" || $0 == "." }) {
            // A bare IPv6 address: its last part is no port.
        } else if let colon = s.lastIndex(of: ":"), digits(s[(colon + 1)...]) {
            s = s[..<colon]
        }
        return Sites.string(s)
    }

    /// A site without a leading "www." (what a new login is stored as, and
    /// what an import tells duplicates by). "www.com" stays as it is.
    static func withoutWww(_ host: String) -> String {
        let u = host.unicodeScalars, rest = u.dropFirst(4)
        guard u.count > 4, u.prefix(3).allSatisfy({ $0 == "w" || $0 == "W" }), u.dropFirst(3).first == ".", rest.contains(".") else { return host }
        return String(rest)
    }

    private static let roots = RootCache()

    /// A stored site as the list names, sorts and groups it: its
    /// registrable domain (the core's `normalizeHost`, by the public suffix
    /// list), so "beta.foreflight.com" is "foreflight.com", under F, with
    /// the site's other logins. Anything that is not a domain (an address,
    /// "localhost") is shown without a leading "www.".
    static func shown(_ host: String) -> String {
        if host.isEmpty { return host }
        if let r = roots.get(host) { return r }
        let root = (try? normalizeHost(host: host)) ?? withoutWww(host)
        roots.set(host, root)
        return root
    }

    /// What search matches a login's site by: its root name, the
    /// registrable domain without its public suffix ("beta.foreflight.com"
    /// -> "foreflight", "login.bbc.co.uk" -> "bbc"), so neither a subdomain
    /// nor ".com" finds it. An address or "localhost" is matched whole.
    static func rootName(_ host: String) -> String {
        let r = Sites.fold(shown(host))
        return Sites.isAddress(r) ? r : Sites.firstPart(r) ?? r
    }

    /// The quick-tier lookup key, or nil if `input` is not a site.
    static func lookupHost(_ input: String) -> String? {
        let c = clean(input)
        guard !c.isEmpty else { return nil }
        return try? normalizeHost(host: c)
    }
}

/// `SitesBefore.shown` answers, so sorting a long list asks the core once per site.
/// By bytes: two Swift strings are equal when they only look the same, and
/// one site would get the other's answer.
private final class RootCache: @unchecked Sendable {
    private let lock = NSLock()
    private var map: [Data: String] = [:]
    func get(_ k: String) -> String? { let k = Data(k.utf8); return lock.withLock { map[k] } }
    func set(_ k: String, _ v: String) {
        let k = Data(k.utf8)
        lock.withLock {
            if map.count > 50_000 { map.removeAll() }
            map[k] = v
        }
    }
}

/// The core's answers, so sorting and searching a long list asks it once per
/// site. By bytes, as `RootCache`.
private final class LabelCache: @unchecked Sendable {
    private let lock = NSLock()
    private var map: [Data: SiteLabels] = [:]
    func get(_ k: String) -> SiteLabels? { let k = Data(k.utf8); return lock.withLock { map[k] } }
    func set(_ k: String, _ v: SiteLabels) {
        let k = Data(k.utf8)
        lock.withLock {
            if map.count > 50_000 { map.removeAll() }
            map[k] = v
        }
    }
}

/// Save 2FA code's outcome: saved on that login, or the site has several
/// and the extension asks which.
enum AddedCode: Equatable, Sendable {
    case saved(username: String, locked: Bool)
    case pick([String])
}

extension Entry {
    /// Not deleted and not retired (SPEC.md 6.28): what quick access, Get,
    /// AutoFill and health see.
    var isLive: Bool { !deleted && retiredAt == 0 }
}
