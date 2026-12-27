// Automatic sync on the local network, with no QR (docs/APP-PROTOCOL.md
// "Automatic sync (no QR)").
//
// Host: a device whose vault is unlocked listens on a port of its own and
// advertises `_vulti._tcp` with TXT `auto=1` under a random 16-hex name.
// For every connection it speaks first (`offer` with a new
// `SessionInitiator(.sync)`), pins the vault's other devices and every
// phone member, and then, by what the guest says in `sync_hello`: answers
// `sync_none` (another vault, or this is the decoy), links with an unlocked
// device of the vault, keeps a locked device's quick store up to date with
// device packages, or keeps a phone member's shared logins up to date with
// share packages.
//
// Guest: every device in the foreground with a main vault or a membership
// browses for `auto=1` and connects to each host once per appearance. A
// locked device and a member store what they are sent; the next Get opens
// it under its own approval (`PendingPackages`, used by `QuickTier`).
import CryptoKit
import Foundation
import Network

enum AutoSync {
    /// The TXT record every automatic-sync host advertises, and nothing else.
    static let txtKey = "auto"
    /// 16 random lowercase hex characters, new each time a host starts.
    static func instanceName() -> String { Wire.hex(Wire.random(8)) }

    /// A host's own port. `advertise`: `_vulti._tcp` with TXT `auto=1`
    /// under a new random name; `loopbackOnly`: the harness.
    static func listener(advertise: Bool, loopbackOnly: Bool) throws -> NWListener {
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        let listener: NWListener
        if loopbackOnly {
            params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
            listener = try NWListener(using: params)
        } else {
            listener = try NWListener(using: params, on: .any)
        }
        if advertise {
            listener.service = NWListener.Service(name: instanceName(), type: Wire.serviceType, domain: nil,
                                                  txtRecord: NWTXTRecord([txtKey: "1"]))
        }
        return listener
    }

    /// Steps 1 and 2 of "Opening an automatic session", host side: `offer`
    /// with a new initiator, then `hello` pinned to `allowedPeers`. Nil:
    /// refused (closed, nothing shown).
    static func handshake(_ conn: FramedConnection, identity: IdentityKeyProvider,
                          allowedPeers: [Data]) async throws -> SecureChannel? {
        let initiator = try SessionInitiator(purpose: .sync, identity: identity)
        let qr = initiator.qr()
        let sid = Wire.hex(try readOffer(qr: qr).sessionId)
        var offer: JSON = ["t": "offer", "qr": qr]
        // A code's piece or an ask to scan waits here for this guest: it does not hold back for the other side to connect first.
        if CodePieces.shared.hasWaiting { offer[Wire.nowKey] = 1 }
        try conn.send(offer)
        let hello = try await withTimeout(15) { try await conn.receive() }
        guard hello.t == "hello", (try hello.string("sid")).lowercased() == sid else {
            conn.sendAndClose(["t": "error", "reason": "unknown session"])
            return nil
        }
        let done: InitiatorResult
        do {
            done = try initiator.finish(response: try hello.bytes("response"), allowedPeers: allowedPeers)
        } catch {
            conn.sendAndClose(["t": "error", "reason": "handshake failed"])
            return nil
        }
        let ch = SecureChannel(conn: conn, session: done.session, peerName: "auto", raw: Wire.readsRaw(hello), packs: Wire.readsPacked(hello), sketches: Wire.readsSketches(hello))
        try conn.send(["t": "finish", "finish": Wire.b64(done.finishMessage), Wire.rawKey: 1, Wire.packKey: 1, Wire.sketchKey: Wire.sketchFlag])
        return ch
    }
}

// MARK: - files beside the main vault

/// What automatic sync keeps beside the main vault (iPhone and Mac: in the
/// App Group container, so the AutoFill extensions' Get applies it too):
///
///   roster.json   {"v":1,"device":N,"roster":{"1":"<b64>",...},"tcs":{"1":"<tailcat address>",...}}
///                 public keys, and the other devices' tailcat addresses
///                 also "members":[{"id","identity","key","at"}] (the vault's phone members, public keys only)
///                 and "membersGone":{"<id>":<when>} (the removed ones)
///                 and "codeLogins":["<hex SHA-256 of host \0 username>",...] (shared logins with a code)
///   main.log      VaultLog.toBytes() of the main vault's log, written at every save of it
///   inbox.log     records of the main vault that came while locked, merged at the next unlock
///   device.bin    the last device package, still sealed
///   device.json   {"v":1,"mark":"<main mark when device.bin came>","used":<seq>,"usedMark":"<mark>"}
///   member/pending.bin   the newest share package, still sealed, after "VWS1", its version and seq
///   member/updated.json  {"v":1,"at":<Unix seconds of the last automatic sync>}
extension SharedContainer {
    var rosterURL: URL { dir.appendingPathComponent("roster.json") }
    var devicePackageURL: URL { dir.appendingPathComponent("device.bin") }
    var deviceSyncURL: URL { dir.appendingPathComponent("device.json") }
    /// Member folder: a share package that came by automatic sync.
    var pendingURL: URL { dir.appendingPathComponent("pending.bin") }
    /// Member folder: when the shared logins were last brought up to date.
    var updatedURL: URL { dir.appendingPathComponent("updated.json") }

    /// `seen`: the main vault was just saved, so this device has seen it all
    /// (SPEC.md 6.26): the time moves on, and its own saves and the count
    /// from another device are done with. Otherwise those stay as they were.
    func saveRoster(device: UInt8, roster: [UInt8: Data], tcs: [UInt8: String] = [:], tcsAt: [UInt8: Int64] = [:], seen: Bool = false) throws {
        // Addresses learned while locked (`rememberTailcat`) stay, while the
        // device keeps its key, unless the vault's are newer.
        let book = TailcatBook()
        if let old = mainRoster(), old.device == device {
            book.hear(old.tcs, at: old.tcsAt) { Pin.same(old.roster[$0], roster[$0]) }
        }
        book.hear(tcs, at: tcsAt) { $0 != device && roster[$0] != nil }
        var j: JSON = ["v": 1, "device": Int(device), "roster": Wire.idMap(roster)]
        for (k, v) in Tailcat.fields(book.all, at: book.stamps) { j[k] = v }
        let old = rosterJSON()
        if seen {
            j["seen"] = Int(VaultOps.now())
            // What the other devices changed is in the vault now: its list goes with the count.
            try? FileManager.default.removeItem(at: newsNotesURL)
        } else if let old {
            for k in ["seen", "mine", "news", "newsAt"] { if let v = old[k] { j[k] = v } }
        }
        // What it had stays until said again (`noteHave`, at each change): it still has all of it.
        if let old { for k in ["have", "from"] { if let v = old[k] { j[k] = v } } }
        // The vault's phone members stay until the unlocked vault lists them again ("A member, while locked").
        for k in ["members", "membersGone"] { if let m = old?[k] { j[k] = m } }
        // And the shared logins with a code, for a member's ask ("A member asking for a code").
        if let c = old?["codeLogins"] { j["codeLogins"] = c }
        // And the co-signers, with what waits for them (docs/APP-PROTOCOL.md "Co-signers").
        for k in ["cosigners", "cosign_parts", "cosign_codes", "cosign_used"] { if let v = old?[k] { j[k] = v } }
        let data = try Wire.json(j)
        if (try? Data(contentsOf: rosterURL)) == data { return }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try data.write(to: rosterURL, options: .atomic)
    }

    private func rosterJSON() -> JSON? {
        guard let d = try? Data(contentsOf: rosterURL), let j = try? Wire.parse(d), (j["v"] as? NSNumber)?.intValue == 1 else { return nil }
        return j
    }

    private func writeRosterJSON(_ j: JSON) {
        do { try Wire.json(j).write(to: rosterURL, options: .atomic) } catch { Log.net("auto: roster: \(error)") }
    }

    /// One field of the roster kept beside the main vault.
    func rosterValue(_ key: String) -> Any? { rosterJSON()?[key] }

    /// Sets (nil: removes) one field of it; nothing without a kept roster.
    func setRosterValue(_ key: String, _ value: Any?) {
        guard var j = rosterJSON() else { return }
        j[key] = value
        writeRosterJSON(j)
    }

    /// How many ids of its own locked saves a device keeps (`mine`): two per save.
    static let mineKept = 512

    /// A locked save for the main vault: the id its entry will have and its
    /// record id, so an unlocked device does not count it, as an entry or as
    /// a pending save, among the changes from the other devices (SPEC.md
    /// 6.26). At most `mineKept`, newest last.
    func noteMine(_ ids: [String]) {
        guard var j = rosterJSON(), j["seen"] != nil, !ids.isEmpty else { return }
        var mine = ((j["mine"] as? [Any]) ?? []).compactMap { $0 as? String }.filter { !ids.contains($0) }
        mine.append(contentsOf: ids)
        j["mine"] = Array(mine.suffix(Self.mineKept))
        writeRosterJSON(j)
    }

    /// The record id `VaultLog.add` gives a sealed entry: a pending save's `record`.
    static func recordId(_ sealed: Data) -> String { Wire.hex(Data(SHA256.hash(data: sealed))) }

    /// For `device_hello` (SPEC.md 6.26): when this device last saved the
    /// main vault, and the ids of its locked saves since. Nil: not known.
    func seenAndMine() -> (seen: UInt64, mine: [String])? {
        guard let j = rosterJSON(), let seen = (j["seen"] as? NSNumber)?.uint64Value, seen > 0 else { return nil }
        return (seen, ((j["mine"] as? [Any]) ?? []).compactMap { $0 as? String })
    }

    /// What the open main vault holds now, as tags (`NewsTag.have`): said
    /// with `seen`, so a change this device lacks is counted for it even
    /// when it was made before `seen` and joined the vault after.
    func noteHave(_ tags: [String], from: UInt64) {
        guard var j = rosterJSON(), j["seen"] != nil, from > 0 else { return }
        if (j["have"] as? [String]) == tags, (j["from"] as? NSNumber)?.uint64Value == from { return }
        j["have"] = tags
        j["from"] = Int(from)
        writeRosterJSON(j)
    }

    /// This device's ask: `seenAndMine` and what it had. Nil: not known.
    func ownAsk(key: Data) -> RelayAsk? {
        guard let j = rosterJSON() else { return nil }
        return RelayAsk.said(j, key: key)
    }

    /// An unlocked device's count of changes since `seenAndMine`, for the locked home.
    func saveNews(_ count: Int) {
        guard var j = rosterJSON(), (j["news"] as? NSNumber)?.intValue != count else { return }
        j["news"] = count
        writeRosterJSON(j)
    }

    /// A count and its list, made at `at` by an unlocked device's clock for
    /// this device's `seen`. `direct`: that device said it itself, and is
    /// taken at its word; one passed on by a locked device is taken only
    /// when newer than what is kept. False: not for this `seen`, or older.
    @discardableResult func takeNews(count: Int, notes: [Data]?, seen: UInt64, at: UInt64, direct: Bool) -> Bool {
        guard var j = rosterJSON(), (j["seen"] as? NSNumber)?.uint64Value == seen else { return false }
        let had = (j["newsAt"] as? NSNumber)?.uint64Value ?? 0
        guard direct || at > had else { return false }
        let count = min(max(count, 0), 1_000_000)
        if (j["news"] as? NSNumber)?.intValue != count || max(at, had) != had {
            j["news"] = count
            j["newsAt"] = Int(max(at, had))
            writeRosterJSON(j)
        }
        if let notes { saveNewsNotes(notes, seen: seen) }
        return true
    }

    /// "2 changes from your other devices"; 0: none or not known.
    var news: Int { max(0, (rosterJSON()?["news"] as? NSNumber)?.intValue ?? 0) }

    /// An unlocked device has said what changed since this one last had
    /// the vault (a list taken, even one that says nothing did). Its word
    /// stands: records that are no change and no use show no line.
    var newsCounted: Bool { ((rosterJSON()?["newsAt"] as? NSNumber)?.uint64Value ?? 0) > 0 }

    /// "1 change from your other devices", "2 changes from your other devices" (SPEC.md 6.26).
    static func newsLabel(_ count: Int) -> String {
        trn(count, "{0} changes from your other devices")
    }

    /// With nothing changed, only logins used there: the same line, for the same list.
    static var usedLabel: String { tr("Used on your other devices") }


    /// What those changes are, and what was used on the other devices
    /// (SPEC.md 6.26): the notes an unlocked device sealed to this one's
    /// key with its count, changes first, each part newest first. Beside
    /// the roster; gone when the main vault is saved (`saveRoster(seen:)`)
    /// and with its other files.
    var newsNotesURL: URL { dir.appendingPathComponent("news.json") }

    /// The most notes one message carries and one look opens.
    static let newsNotesKept = 50

    /// Replaces the notes kept. They are for the `seen` this device said
    /// in its hello: kept only while that is still its `seen`.
    func saveNewsNotes(_ notes: [Data], seen: UInt64) {
        guard seenAndMine()?.seen == seen else { return }
        if notes.isEmpty { try? FileManager.default.removeItem(at: newsNotesURL); return }
        let j: JSON = ["v": 1, "seen": Int(seen), "notes": notes.prefix(Self.newsNotesKept).map { Wire.b64($0) }]
        guard let data = try? Wire.json(j), (try? Data(contentsOf: newsNotesURL)) != data else { return }
        do { try data.write(to: newsNotesURL, options: [.atomic, .completeFileProtectionUnlessOpen]) } catch {
            Log.net("auto: news notes: \(error)")
        }
    }

    /// The notes kept, for this device's `seen` as it is now; else none.
    func newsNotes() -> [Data] {
        guard let d = try? Data(contentsOf: newsNotesURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1,
              let seen = (j["seen"] as? NSNumber)?.uint64Value, seenAndMine()?.seen == seen else { return [] }
        return ((j["notes"] as? [Any]) ?? []).prefix(Self.newsNotesKept)
            .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
    }

    /// The main vault's device id, roster and the other devices' tailcat
    /// addresses, as last saved.
    func mainRoster() -> (device: UInt8, roster: [UInt8: Data], tcs: [UInt8: String], tcsAt: [UInt8: Int64])? {
        guard let d = try? Data(contentsOf: rosterURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1, let device = try? j.deviceId("device"),
              let roster = try? Wire.parseIdMap(j["roster"], field: "roster"), roster[device] != nil else { return nil }
        let tcs = Tailcat.addresses(j["tcs"]).filter { $0.key != device && roster[$0.key] != nil }
        return (device, roster, tcs, Tailcat.stamps(j["tcs_at"]).filter { tcs[$0.key] != nil })
    }

    /// A locked device learned device `id`'s own tailcat address (automatic
    /// sync; `at`: its `tc_at`): kept beside the roster, for the next dial
    /// and the next unlock.
    func rememberTailcat(_ tc: String?, at: Int64 = 0, for id: UInt8) {
        guard let r = mainRoster(), id != r.device, r.roster[id] != nil else { return }
        let book = TailcatBook(r.tcs, at: r.tcsAt)
        guard book.set(tc, for: id, at: at) else { return }
        do { try saveRoster(device: r.device, roster: r.roster, tcs: book.all, tcsAt: book.stamps) } catch { Log.net("auto: tcs: \(error)") }
    }

    /// The other devices' addresses as a peer knows them, while locked
    /// (its `tcs` and `tcs_at`): each replaces the kept one only when newer.
    func hearTailcats(_ m: JSON) {
        let heard = Tailcat.addresses(m["tcs"])
        guard !heard.isEmpty, let r = mainRoster() else { return }
        let book = TailcatBook(r.tcs, at: r.tcsAt)
        guard book.hear(heard, at: Tailcat.stamps(m["tcs_at"]), keep: { $0 != r.device && r.roster[$0] != nil }) else { return }
        do { try saveRoster(device: r.device, roster: r.roster, tcs: book.all, tcsAt: book.stamps) } catch { Log.net("auto: tcs: \(error)") }
    }

    /// What a locked device gossips on an automatic session's first
    /// message: its own `tc`/`tc_at` and the other devices' addresses it
    /// keeps, not the receiver's (`to`).
    func tailcatFields(own tc: String?, at: Int64, to: UInt8?) -> JSON {
        var j: JSON = [:]
        if let tc { j["tc"] = tc; if at > 0 { j["tc_at"] = Int(at) } }
        if let r = mainRoster() { for (k, v) in Tailcat.fields(r.tcs.filter { $0.key != to }, at: r.tcsAt) { j[k] = v } }
        return j
    }

    /// The main vault's mark, or nil without a main vault.
    var mainMark: String? { vaultBytes().map(ShareOps.mark) }

    /// What the log summary is cached under (`HeldLog`): the vault's mark, then the folder.
    fileprivate var logKey: String { (mainMark ?? "") + "\u{0}" + dir.path }

    private func deviceSync() -> JSON {
        (try? Data(contentsOf: deviceSyncURL)).flatMap { try? Wire.parse($0) } ?? ["v": 1]
    }

    private func writeDeviceSync(_ j: JSON) {
        try? Wire.json(j).write(to: deviceSyncURL, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// Between storing a device package and deleting the one used: a check
    /// then delete with no store in between.
    private static let packageLock = NSLock()

    /// The `seq` of the last device package used for the main vault (0 if none).
    var usedDeviceSeq: UInt64 {
        let j = deviceSync()
        guard let mark = mainMark, j["usedMark"] as? String == mark else { return 0 }
        return (j["used"] as? NSNumber)?.uint64Value ?? 0
    }

    /// A device package arrived: replaces the one waiting.
    func storeDevicePackage(_ sealed: Data) throws {
        guard let mark = mainMark else { throw StorageError(message: "No vault") }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try Self.packageLock.withLock {
            try sealed.write(to: devicePackageURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        }
        var j = deviceSync()
        j["mark"] = mark
        writeDeviceSync(j)
    }

    /// A package was used (or dropped) for `seq`. `sealed`: the package
    /// that was read; one that arrived since (a host's next change, during
    /// the Get that used this one) is newer and stays.
    func usedDevicePackage(seq: UInt64?, sealed: Data? = nil) {
        Self.packageLock.withLock {
            if sealed == nil || (try? Data(contentsOf: devicePackageURL)) == sealed {
                try? FileManager.default.removeItem(at: devicePackageURL)
            }
        }
        guard let seq, let mark = mainMark else { return }
        var j = deviceSync()
        j["used"] = seq
        j["usedMark"] = mark
        writeDeviceSync(j)
    }

    /// The main vault was unlocked: what its own log gives is newer than
    /// any package waiting, which goes.
    func dropDevicePackage() { try? FileManager.default.removeItem(at: devicePackageURL) }

    func clearSyncFiles() {
        HeldLog.lock.withLock {
            for u in [rosterURL, devicePackageURL, deviceSyncURL, peersURL, relayURL, mainLogURL, inboxLogURL, newsNotesURL, lockedBotsURL, lockedGrantsURL] {
                try? FileManager.default.removeItem(at: u)
            }
            HeldLog.forget(logKey)
        }
        PeerBoxes.lock.withLock { try? FileManager.default.removeItem(at: peerActivityURL) }
    }

    // MARK: records while locked (docs/APP-PROTOCOL.md "Records while locked")

    /// The main vault's log as a plain copy (ciphertext, hashes and
    /// signatures only), so a locked device sends the other devices what
    /// they lack of it. The decoy vault never has one.
    var mainLogURL: URL { dir.appendingPathComponent("main.log") }
    /// Records of the main vault that came from the other devices while
    /// this one was locked: merged into the vault at the next unlock, then
    /// deleted.
    var inboxLogURL: URL { dir.appendingPathComponent("inbox.log") }

    /// At every save of the main vault's slot: the copy beside it, if its log changed.
    func keepLogCopy(_ log: Data) {
        HeldLog.lock.withLock {
            if (try? Data(contentsOf: mainLogURL)) == log { return }
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try log.write(to: mainLogURL, options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch { Log.net("auto: log copy: \(error)") }
            HeldLog.forget(logKey)
        }
    }

    /// A vault just set up holds nothing yet: its copy says so, and the
    /// other devices send it what it lacks. Nothing when there is one.
    func keepEmptyLogCopy() {
        guard !FileManager.default.fileExists(atPath: mainLogURL.path), let empty = try? VaultLog().toBytes() else { return }
        keepLogCopy(empty)
    }

    /// What this device holds of the main vault while locked: the copy of
    /// its log with the inbox log merged in. Under `HeldLog.lock`.
    private func heldLogLocked() -> (vault: Vault, log: VaultLog)? {
        guard let vault = vault() else { return nil }
        let log = (try? Data(contentsOf: mainLogURL)).flatMap { try? VaultLog.fromBytes(bytes: $0) } ?? VaultLog()
        if let inbox = (try? Data(contentsOf: inboxLogURL)).flatMap({ try? VaultLog.fromBytes(bytes: $0) }),
           let delta = try? inbox.deltaFor(theirSummary: try log.summary()) {
            _ = try? log.apply(vault: vault, delta: delta)
        }
        return (vault, log)
    }

    /// The summary of what this device holds (`log_summary`). Nil before the
    /// first save that writes the copy (an older install): otherwise the
    /// other devices would send it the whole vault.
    func heldSummary() -> Data? {
        HeldLog.lock.withLock {
            guard FileManager.default.fileExists(atPath: mainLogURL.path) else { return nil }
            if let s = HeldLog.cached(logKey) { return s }
            guard let s = try? heldLogLocked()?.log.summary() else { return nil }
            HeldLog.remember(logKey, s)
            return s
        }
    }

    /// What the device with `theirs` lacks of what this one holds, as delta
    /// parts that each fit a frame (`records`).
    func heldParts(_ theirs: Data) -> [Data] {
        HeldLog.lock.withLock {
            guard let held = heldLogLocked() else { return [] }
            return (try? held.log.deltaPartsFor(theirSummary: theirs, maxBytes: UInt64(Wire.maxFrame / 2))) ?? []
        }
    }

    /// A delta of the main vault from another device, while locked: what is
    /// new here goes into the inbox log, for the next unlock (a retirement
    /// only with a valid signature, as on a link). Returns how many records
    /// were new.
    @discardableResult func takeRecords(_ delta: Data) -> Int {
        HeldLog.lock.withLock {
            guard let held = heldLogLocked() else { return 0 }
            let came = VaultLog()
            guard (try? came.apply(vault: held.vault, delta: delta)) != nil,
                  let fresh = try? came.deltaFor(theirSummary: try held.log.summary()) else { return 0 }
            let inbox = (try? Data(contentsOf: inboxLogURL)).flatMap { try? VaultLog.fromBytes(bytes: $0) } ?? VaultLog()
            let before = inbox.version()
            guard let added = try? inbox.apply(vault: held.vault, delta: fresh), inbox.version() != before,
                  let bytes = try? inbox.toBytes() else { return 0 }
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try bytes.write(to: inboxLogURL, options: [.atomic, .completeFileProtectionUnlessOpen])
            } catch {
                Log.net("auto: inbox log: \(error)")
                return 0
            }
            HeldLog.forget(logKey)
            return Int(added.recordsAdded)
        }
    }

    /// At an unlock of the main vault, before its first reconcile: the
    /// inbox log's records join `log` (the caller saves the vault, then
    /// `dropInboxLog(merged:)`).
    ///
    /// Returns the inbox log as it was merged, for `dropInboxLog(merged:)`
    /// once the vault is saved; nil when there is none or its records did
    /// not join the log (it stays for the next unlock, and the devices that
    /// sent them send them again meanwhile). One that cannot be read at
    /// all holds nothing to keep: it goes here.
    func mergeInboxLog(into log: VaultLog, vault: Vault) -> Data? {
        HeldLog.lock.withLock {
            guard let bytes = try? Data(contentsOf: inboxLogURL) else { return nil }
            guard let inbox = try? VaultLog.fromBytes(bytes: bytes) else {
                Log.net("auto: inbox log unreadable, dropped")
                try? FileManager.default.removeItem(at: inboxLogURL)
                HeldLog.forget(logKey)
                return nil
            }
            do {
                _ = try log.apply(vault: vault, delta: try inbox.deltaFor(theirSummary: try log.summary()))
                return bytes
            } catch {
                Log.net("auto: inbox log not merged, kept: \(error)")
                return nil
            }
        }
    }

    /// The inbox log is in the vault now. `merged`: what `mergeInboxLog`
    /// merged; a log that changed since (records came from a session still
    /// open during the unlock) stays for the next unlock, which merges it
    /// again: what is in the vault already is skipped there.
    func dropInboxLog(merged: Data? = nil) {
        HeldLog.lock.withLock {
            if let merged, (try? Data(contentsOf: inboxLogURL)) != merged { return }
            try? FileManager.default.removeItem(at: inboxLogURL)
            HeldLog.forget(logKey)
        }
    }

    /// While the main vault is unlocked here (records came in the locked
    /// role meanwhile, from a session still open during the unlock): what
    /// the inbox log holds that `summary`, the open vault's, lacks, and the
    /// inbox log as read, for `dropInboxLog(merged:)` once the vault has it.
    func inboxLogDelta(lacking summary: Data) -> (delta: Data, merged: Data)? {
        HeldLog.lock.withLock {
            guard let bytes = try? Data(contentsOf: inboxLogURL) else { return nil }
            guard let inbox = try? VaultLog.fromBytes(bytes: bytes) else {
                Log.net("auto: inbox log unreadable, dropped")
                try? FileManager.default.removeItem(at: inboxLogURL)
                HeldLog.forget(logKey)
                return nil
            }
            guard let delta = try? inbox.deltaFor(theirSummary: summary) else { return nil }
            return (delta, bytes)
        }
    }

    /// An inbox log is there (no key needed).
    var inboxLogExists: Bool { FileManager.default.fileExists(atPath: inboxLogURL.path) }

    /// How many records the inbox log holds (tests).
    var inboxLogCount: Int {
        (try? Data(contentsOf: inboxLogURL)).flatMap { try? VaultLog.fromBytes(bytes: $0) }.map { Int($0.count()) } ?? 0
    }

    // MARK: activity while locked (docs/APP-PROTOCOL.md "Activity while locked")

    /// The activity boxes of the main vault's other devices that a session
    /// passed here, by device id, the newest of each, and this device's own
    /// sequence number with the hash of its box when it was given:
    /// `{"v":1,"boxes":{"<id>":{"seq":N,"box":"<b64>"}},"own":{"seq":N,"hash":"<hex>"}}`.
    /// Sealed to the vault like this device's own box.
    var peerActivityURL: URL { dir.appendingPathComponent("activity-peers.json") }

    private func readPeerFile() -> (boxes: [UInt8: HeldBox], own: (seq: Int64, hash: String)?) {
        guard let d = try? Data(contentsOf: peerActivityURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1 else { return ([:], nil) }
        let size = Int(activityBoxSize())
        var boxes: [UInt8: HeldBox] = [:]
        for (k, v) in (j["boxes"] as? [String: Any]) ?? [:] {
            guard let id = UInt8(k), id >= 1, let e = v as? [String: Any],
                  let seq = (e["seq"] as? NSNumber)?.int64Value,
                  let box = (e["box"] as? String).flatMap({ Data(base64Encoded: $0) }), box.count == size else { continue }
            boxes[id] = HeldBox(seq: seq, box: box)
        }
        var own: (Int64, String)?
        if let o = j["own"] as? [String: Any], let seq = (o["seq"] as? NSNumber)?.int64Value, let hash = o["hash"] as? String {
            own = (seq, hash)
        }
        return (boxes, own)
    }

    private func writePeerFile(_ boxes: [UInt8: HeldBox], own: (seq: Int64, hash: String)?) {
        var j: JSON = ["v": 1, "boxes": Dictionary(uniqueKeysWithValues: boxes.map {
            (String($0.key), ["seq": NSNumber(value: $0.value.seq), "box": Wire.b64($0.value.box)] as JSON)
        })]
        if let own { j["own"] = ["seq": NSNumber(value: own.seq), "hash": own.hash] as JSON }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try Wire.json(j).write(to: peerActivityURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch { Log.net("auto: activity boxes: \(error)") }
    }

    /// The other devices' boxes kept here, by device id; none without a main vault.
    func peerBoxes() -> [UInt8: HeldBox] {
        PeerBoxes.lock.withLock { vaultBytes() == nil ? [:] : readPeerFile().boxes }
    }

    /// Every box this device can pass on while locked, by device id: the
    /// others' it keeps, and its own (`myId`) with a sequence number that
    /// goes up each time its box changed.
    func heldBoxes(myId: UInt8) -> [UInt8: HeldBox] {
        PeerBoxes.lock.withLock {
            guard vaultBytes() != nil else { return [:] }
            let (boxes, mark) = readPeerFile()
            var out = boxes.filter { $0.key != myId }
            guard let mine = try? Data(contentsOf: activityURL), mine.count == Int(activityBoxSize()) else { return out }
            let hash = Wire.hex(Data(SHA256.hash(data: mine)))
            let seq: Int64
            if let mark, mark.hash == hash {
                seq = mark.seq
            } else {
                seq = max(Int64(VaultOps.now()), (mark?.seq ?? 0) + 1)
                writePeerFile(boxes, own: (seq, hash))
            }
            out[myId] = HeldBox(seq: seq, box: mine)
            return out
        }
    }

    /// Another device's box (`device` in the main vault's roster, not
    /// `myId`), as a session passed it: kept when newer than the one held
    /// for it. True if kept.
    @discardableResult func keepPeerBox(device: UInt8, seq: Int64, box: Data, myId: UInt8) -> Bool {
        PeerBoxes.lock.withLock {
            guard device != myId, box.count == Int(activityBoxSize()), vaultBytes() != nil,
                  let r = mainRoster(), r.roster[device] != nil else { return false }
            let (boxes, own) = readPeerFile()
            if let held = boxes[device], held.seq >= seq { return false }
            var all = boxes
            all[device] = HeldBox(seq: seq, box: box)
            writePeerFile(all, own: own)
            return true
        }
    }

    // MARK: a bot's ask for logins while locked (SPEC.md 6.33)

    /// What this device needs to answer one: `sealLockedBots`, sealed to its quick key.
    var lockedBotsURL: URL { dir.appendingPathComponent("locked-bots.bin") }
    /// The grants allowed here while locked that the vault's sharing record
    /// does not have yet: ids and times, no passwords.
    var lockedGrantsURL: URL { dir.appendingPathComponent("locked-grants.json") }

    /// As the unlocked main vault, or an unlocked device of it, last gave it; nil: no bot has any.
    func keepLockedBots(_ sealed: Data?) {
        guard let sealed, vaultBytes() != nil else { try? FileManager.default.removeItem(at: lockedBotsURL); return }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try sealed.write(to: lockedBotsURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        } catch {
            // Older ones may hold a changed password, or a login no longer shared: none is better.
            try? FileManager.default.removeItem(at: lockedBotsURL)
            Log.net("auto: locked bots: \(error)")
        }
    }

    func lockedBots() -> Data? { vaultBytes() == nil ? nil : try? Data(contentsOf: lockedBotsURL) }
    var hasLockedBots: Bool { FileManager.default.fileExists(atPath: lockedBotsURL.path) }

    private static let lockedGrantsLock = NSLock()

    /// Under `lockedGrantsLock`.
    private func readLockedGrants() -> [JSON] {
        guard let d = try? Data(contentsOf: lockedGrantsURL), let j = try? Wire.parse(d) else { return [] }
        return ((j["grants"] as? [Any]) ?? []).compactMap { $0 as? JSON }
    }

    private func writeLockedGrants(_ l: [JSON]) {
        guard !l.isEmpty else { try? FileManager.default.removeItem(at: lockedGrantsURL); return }
        do { try Wire.json(["v": 1, "grants": l]).write(to: lockedGrantsURL, options: [.atomic, .completeFileProtectionUnlessOpen]) } catch {
            Log.net("auto: locked grants: \(error)")
        }
    }

    /// The grants allowed here while locked and not in the vault yet.
    func lockedGrants() -> [LoginAsks.Grant] {
        Self.lockedGrantsLock.withLock { readLockedGrants() }.compactMap { o in
            guard let id = o["id"] as? String, let member = o["member"] as? String else { return nil }
            func time(_ k: String) -> Date { Date(timeIntervalSince1970: max(0, (o[k] as? NSNumber)?.doubleValue ?? 0)) }
            return LoginAsks.Grant(id: id, memberId: member, purpose: o["purpose"] as? String == "change" ? "change" : "use",
                                   ids: ((o["ids"] as? [Any]) ?? []).compactMap { $0 as? String }, until: time("until"),
                                   mark: mainMark, at: time("at"))
        }
    }

    func keepLockedGrant(_ g: LoginAsks.Grant) {
        Self.lockedGrantsLock.withLock {
            writeLockedGrants(readLockedGrants().filter { $0["id"] as? String != g.id } + [
                ["id": g.id, "member": g.memberId, "purpose": g.purpose, "ids": g.ids,
                 "at": Int(g.at.timeIntervalSince1970), "until": Int(g.until.timeIntervalSince1970)]])
        }
    }

    /// Grant `id` is in the vault now, or over.
    func dropLockedGrant(_ id: String) {
        Self.lockedGrantsLock.withLock { writeLockedGrants(readLockedGrants().filter { $0["id"] as? String != id }) }
    }

    // MARK: members while locked (docs/APP-PROTOCOL.md "A member, while locked")

    /// How many members a locked device keeps beside its main vault's roster.
    static let maxKeptMembers = 64

    /// The vault's phone members as the unlocked vault last listed them.
    func keptMembers() -> [KeptMember] {
        ((rosterJSON()?["members"] as? [Any]) ?? []).prefix(Self.maxKeptMembers).compactMap(KeptMember.parse)
    }

    /// The unlocked main vault's phone members, and the removed ones with
    /// when, kept beside its roster so the locked device lets them in. Only
    /// when they changed.
    func keepMembers(_ list: MemberList) {
        guard var j = rosterJSON() else { return }
        let members = Array(list.members.map(KeptMember.init).prefix(Self.maxKeptMembers))
        let gone = list.dated ? KeptMember.goneJSON(list.gone) : nil
        if keptMembers() == members, j["membersGone"].map(KeptMember.gone) == gone.map(KeptMember.gone) { return }
        j["members"] = members.isEmpty ? nil : members.map(\.json)
        j["membersGone"] = gone
        writeRosterJSON(j)
    }

    /// The same from an unlocked host's `device_package` / `device_same`
    /// (`members`, `membersGone`). That device may not know yet of a member
    /// added or removed on another, so the later of its list and the kept
    /// one counts, member by member (`join_member_lists`).
    func hearMembers(from m: JSON) {
        guard let l = m["members"] as? [Any], let j = rosterJSON() else { return }
        let heard = KeptMember.list(l.prefix(Self.maxKeptMembers).compactMap(KeptMember.parse), gone: m["membersGone"])
        keepMembers(joinMemberLists(kept: KeptMember.list(keptMembers(), gone: j["membersGone"]), heard: heard))
    }

    /// How many shared logins with a code a locked device keeps beside its roster.
    static let maxCodeLogins = 4096

    /// The shared logins with a code, as the unlocked main vault last listed
    /// them (`CodeAsks.loginHash` of each): a locked device takes a member's
    /// ask only for one of these ("A member asking for a code").
    func codeLogins() -> Set<String> {
        Set(((rosterJSON()?["codeLogins"] as? [Any]) ?? []).prefix(Self.maxCodeLogins).compactMap { v in
            (v as? String).flatMap { $0.count == 64 && $0.allSatisfy(\.isHexDigit) ? $0.lowercased() : nil }
        })
    }

    /// The same from a `device_package` / `device_same` (`codeLogins`).
    func keepCodeLogins(from any: Any?) {
        guard let l = any as? [Any] else { return }
        keepCodeLogins(l.prefix(Self.maxCodeLogins).compactMap { v in
            (v as? String).flatMap { $0.count == 64 && $0.allSatisfy(\.isHexDigit) ? $0.lowercased() : nil }
        })
    }

    /// Written next to `members` while the main vault is unlocked; only when they changed.
    func keepCodeLogins(_ hashes: [String]) {
        let list = Array(Set(hashes)).sorted().prefix(Self.maxCodeLogins)
        guard var j = rosterJSON(), codeLogins() != Set(list) else { return }
        if list.isEmpty { j["codeLogins"] = nil } else { j["codeLogins"] = Array(list) }
        writeRosterJSON(j)
    }

    /// Inbox items for the published vault, oldest first, with their
    /// 8-byte vault prefix (what `device_hello` sends).
    func inboxItems(limit: Int = ShareOps.maxSaves) -> [(url: URL, item: Data)] {
        guard let bytes = vaultBytes() else { return [] }
        let prefix = Self.inboxMark(bytes)
        let files = ((try? FileManager.default.contentsOfDirectory(
            at: inboxURL, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [])
            .filter { $0.pathExtension == "bin" }
            .map { ($0, (try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast) }
            .sorted { $0.1 < $1.1 }
        var out: [(url: URL, item: Data)] = []
        // One message's worth (every item, when all are asked for): a frame
        // holds `Wire.maxFrame` bytes, the items go as base64 with their
        // notes beside them, and a hello too big to send would fail at
        // every session. The rest follow in `device_more`.
        var room = limit == Int.max ? Int.max : Wire.maxFrame / 3
        for (f, _) in files {
            guard out.count < limit, let d = try? Data(contentsOf: f), d.count > prefix.count,
                  d.prefix(prefix.count) == prefix, d.count - prefix.count <= ShareOps.maxSave else { continue }
            let cost = d.count + 2048
            if cost > room, !out.isEmpty { break }
            room -= min(room, cost)
            out.append((f, d))
        }
        return out
    }

    /// Member: when its shared logins were last brought up to date.
    func lastUpdated() -> Date? {
        guard let d = try? Data(contentsOf: updatedURL), let j = try? Wire.parse(d),
              let at = (j["at"] as? NSNumber)?.doubleValue else { return nil }
        return Date(timeIntervalSince1970: at)
    }

    /// Member: a share package from automatic sync, kept sealed for the
    /// next Get with the `version` and `seq` its host sent beside it, as
    /// "VWS1", version and seq (8 bytes each, big-endian), then the package.
    /// Two owner devices may both send one: it replaces what waits, and
    /// counts at all, only if it is newer than both what waits and the
    /// membership's, so a device that has not yet synced a change cannot
    /// undo another's. The Get checks the package's own version and seq
    /// again. False: kept what it has.
    @discardableResult
    func storePending(_ sealed: Data, version: UInt64, seq: UInt64) throws -> Bool {
        guard let m = membership() else { return false }
        func newer(_ v: UInt64, _ s: UInt64) -> Bool { version > v || (version == v && seq > s) }
        if let held = pending(), !newer(held.version, held.seq) { return false }
        guard m.isOlder(than: version, seq) else { return false }
        var out = Data(Self.pendingMagic)
        withUnsafeBytes(of: version.bigEndian) { out.append(contentsOf: $0) }
        withUnsafeBytes(of: seq.bigEndian) { out.append(contentsOf: $0) }
        out.append(sealed)
        try out.write(to: pendingURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        return true
    }

    private static let pendingMagic = Data("VWS1".utf8)

    /// The waiting share package; an earlier app's bare package reads as version 0, seq 0.
    func pending() -> (sealed: Data, version: UInt64, seq: UInt64)? {
        guard let d = try? Data(contentsOf: pendingURL) else { return nil }
        let m = Self.pendingMagic
        guard d.count >= m.count + 16, d.prefix(m.count) == m else { return (d, 0, 0) }
        func u64(_ at: Int) -> UInt64 {
            d.subdata(in: d.startIndex + at ..< d.startIndex + at + 8).reduce(0) { $0 << 8 | UInt64($1) }
        }
        return (d.subdata(in: d.startIndex + m.count + 16 ..< d.endIndex), u64(m.count), u64(m.count + 8))
    }

    func noteUpdated(_ at: Date = Date()) {
        guard FileManager.default.fileExists(atPath: membershipURL.path) else { return }
        try? Wire.json(["v": 1, "at": UInt64(at.timeIntervalSince1970)]).write(to: updatedURL, options: .atomic)
    }
}

/// The copy of the main vault's log and the inbox log are written and read
/// under one lock; their joint summary (`log_summary`) is cached per vault
/// (`SharedContainer.logKey`: its mark, then its folder), dropped whenever
/// either is written and when the vault is deleted: a folder that comes to
/// hold another vault never answers with the summary of the one before.
enum HeldLog {
    static let lock = NSLock()
    private final class Cache: @unchecked Sendable { var summaries: [String: Data] = [:] }
    private static let cache = Cache()
    /// Under `lock`.
    static func cached(_ key: String) -> Data? { cache.summaries[key] }
    static func remember(_ key: String, _ summary: Data) { cache.summaries[key] = summary }
    static func forget(_ key: String) { cache.summaries[key] = nil }
    /// The vault with `mark` left this device.
    static func forget(mark: String?) {
        guard let mark, !mark.isEmpty else { return }
        lock.withLock { cache.summaries = cache.summaries.filter { !$0.key.hasPrefix(mark + "\u{0}") } }
    }
}

/// A device's activity box as kept here: its bytes and its owner's
/// sequence number (newer: higher).
struct HeldBox: Equatable, Sendable {
    let seq: Int64
    let box: Data
}

/// `activity-peers.json` is read and written under one lock.
enum PeerBoxes {
    static let lock = NSLock()
}

/// A phone member of the main vault, public keys only: whom a locked device
/// of the vault lets in (docs/APP-PROTOCOL.md "A member, while locked").
/// `{"id":"<member id>","identity":"<b64>","key":"<b64>"}`, with
/// `"bot":true` for a bot; never a name.
struct KeptMember: Equatable, Sendable {
    let id: String
    let identity: Data
    let key: Data
    /// A bot: a locked device takes its asks for logins, and no one else's (SPEC.md 6.33).
    var bot = false
    /// When it was added, or its key last changed; 0: not said (26.9 and earlier).
    var at: UInt64 = 0

    var json: JSON {
        var j: JSON = ["id": id, "identity": Wire.b64(identity), "key": Wire.b64(key)]
        if bot { j["bot"] = true }
        if at > 0 { j["at"] = at }
        return j
    }

    static func parse(_ any: Any?) -> KeptMember? {
        guard let o = any as? [String: Any], let id = o["id"] as? String, isMemberId(id),
              let identity = (o["identity"] as? String).flatMap({ Data(base64Encoded: $0) }), Pin.valid(identity),
              let key = (o["key"] as? String).flatMap({ Data(base64Encoded: $0) }), key.count == 65 else { return nil }
        return KeptMember(id: id, identity: identity, key: key, bot: o["bot"] as? Bool == true, at: time(o["at"]) ?? 0)
    }

    private static func time(_ any: Any?) -> UInt64? {
        (any as? NSNumber).flatMap { $0.int64Value >= 0 ? UInt64($0.int64Value) : nil }
    }

    /// The unlocked vault's phone members as a locked device keeps them, and the removed ones with when.
    static func of(_ contents: VaultContents) -> MemberList {
        var l = memberList(state: ShareOps.state(contents))
        l.members = Array(l.members
            .filter { Pin.valid($0.identity) && $0.key.count == 65 && isMemberId($0.id) }
            .prefix(SharedContainer.maxKeptMembers))
        return l
    }

    /// How many removed members a list names: as many as the core keeps (`join_member_lists`).
    private static let maxGone = 256

    /// `"membersGone"`: `{"<member id>":<when>}`.
    static func gone(_ any: Any) -> [String: UInt64] {
        var out: [String: UInt64] = [:]
        for (id, at) in ((any as? [String: Any]) ?? [:]).prefix(maxGone) where (1...128).contains(id.count) {
            if let at = time(at) { out[id] = at }
        }
        return out
    }

    static func goneJSON(_ gone: [GoneMember]) -> JSON {
        JSON(gone.map { ($0.id, $0.at) }, uniquingKeysWith: { a, _ in a })
    }

    /// Kept or heard members, with their `membersGone` (nil: the list came without times), as the core joins them.
    static func list(_ members: [KeptMember], gone any: Any?) -> MemberList {
        MemberList(members: members.map { ListedMember(id: $0.id, identity: $0.identity, key: $0.key, bot: $0.bot, at: $0.at) },
                   gone: any.map { gone($0).map { GoneMember(id: $0.key, at: $0.value) } } ?? [], dated: any != nil)
    }

    /// A member id as it may be kept beside an inbox item: 1 to 128
    /// letters, digits, `-` or `_`, nothing that could make a path.
    static func isMemberId(_ s: String) -> Bool {
        (1...128).contains(s.count) && s.allSatisfy { ($0.isLetter || $0.isNumber) && $0.isASCII || $0 == "-" || $0 == "_" }
    }
}

extension KeptMember {
    init(_ m: ListedMember) {
        self.init(id: m.id, identity: m.identity, key: m.key, bot: m.bot, at: m.at)
    }
}

// MARK: - the next Get opens what arrived

/// A device package (owner device) or share package (member) waiting
/// beside the main vault is opened by the next Get or Fill, under that
/// Get's own approval, and rebuilds the quick store before the lookup.
struct PendingPackages: Sendable {
    let main: SharedContainer
    /// This device's quick key, public half.
    let ownKey: @Sendable () throws -> Data
    /// This device's `member/blobs/`: accepting a share package drops the
    /// blobs it no longer names. nil where it cannot be reached (the
    /// AutoFill extension): the app drops them (`MemberOps.prune`).
    var memberBlobs: BlobStore? = nil

    var isWaiting: Bool {
        FileManager.default.fileExists(atPath: main.devicePackageURL.path)
            || FileManager.default.fileExists(atPath: main.member.pendingURL.path)
    }

    /// What to write, found under a Get's check (`key`). Packages that do
    /// not count are deleted.
    func refresh(key: DeviceKeyProvider) -> [QuickRefresh] {
        var out: [QuickRefresh] = []
        if let r = device(key: key) { out.append(r) }
        if let r = member(key: key) { out.append(r) }
        return out
    }

    private func device(key: DeviceKeyProvider) -> QuickRefresh? {
        guard let sealed = try? Data(contentsOf: main.devicePackageURL) else { return nil }
        let main = self.main
        // Stored for another main vault than today's: deleted unopened.
        let storedFor = (try? Data(contentsOf: main.deviceSyncURL)).flatMap { try? Wire.parse($0) }?["mark"] as? String
        guard let mark = main.mainMark, storedFor == mark, let own = try? ownKey() else {
            main.usedDevicePackage(seq: nil, sealed: sealed)
            return nil
        }
        do {
            let p = try openDevicePackage(key: key, ownKey: own, sealed: sealed)
            guard p.mark == mark, p.seq > main.usedDeviceSeq else {
                main.usedDevicePackage(seq: nil, sealed: sealed)
                return nil
            }
            return QuickRefresh(entries: p.entries, commit: {
                main.usedDevicePackage(seq: p.seq, sealed: sealed)
                PasskeyList.replace(with: p.entries, main: main)
            }, recent: p.recent, shared: false)
        } catch VultiError.DeviceKey(let why) {
            // The approval did not cover it: try again at the next Get.
            Log.net("device package: \(why)")
            return nil
        } catch {
            Log.net("device package: \(error)")
            main.usedDevicePackage(seq: nil, sealed: sealed)
            return nil
        }
    }

    private func member(key: DeviceKeyProvider) -> QuickRefresh? {
        let member = main.member, blobs = memberBlobs
        guard let sealed = member.pending()?.sealed else { return nil }
        let drop = { try? FileManager.default.removeItem(at: member.pendingURL) }
        guard let m = member.membership() else { drop(); return nil }
        do {
            let p = try openSharePackage(key: key, ownKey: m.key, sealed: sealed)
            guard ShareOps.mark(p.vault) == m.mark, p.vault != main.vaultBytes(),
                  let a = try MemberOps.check(p, sealed: sealed, current: m, ownKey: m.key, owner: m.owner) else {
                drop()
                return nil
            }
            return QuickRefresh(entries: a.entries, commit: {
                try MemberOps.commit(a, member: member, blobs: blobs)
                drop()
            }, shared: true)
        } catch VultiError.DeviceKey(let why) {
            Log.net("share package: \(why)")
            return nil
        } catch {
            Log.net("share package: \(error)")
            drop()
            return nil
        }
    }
}

// MARK: - a session that stays open

/// One automatic-sync connection after the handshake that stays open:
/// pings after 20 s of silence, lost after 50 s without anything, `bye`
/// when either side stops. Used by both sides for device and member
/// sessions (a link uses `Link`).
final class KeptSession: @unchecked Sendable {
    let channel: SecureChannel
    private let timing: Link.Timing
    private let lock = NSLock()
    private var ended = false
    private var tasks: [Task<Void, Never>] = []
    private var onEnd: (@Sendable () -> Void)?

    init(channel: SecureChannel, timing: Link.Timing) {
        self.channel = channel
        self.timing = timing
    }

    var isOpen: Bool { lock.withLock { !ended } }

    private var shownName: String?
    private var toldDirect: Bool?

    /// Whom the session is with, once known: the Inbox's "Connection" lines show it while it is open.
    func shown(as name: String) {
        guard !name.isEmpty, isOpen else { return }
        lock.withLock { shownName = name }
        Connections.shared.learn(channel.session.peerIdentity(), name: name)
        Connections.shared.set(self, name: name, way: channel.conn.stream.routeName)
        if !isOpen { Connections.shared.remove(self) }
    }

    /// `handle` gets every message but `ping` and `bye`; false ends the
    /// session. `end` is called once.
    func start(handle: @escaping @Sendable (JSON) async -> Bool, end: @escaping @Sendable () -> Void) {
        lock.withLock { onEnd = end }
        let reader = Task.detached { [weak self] in
            guard let self else { return }
            while self.isOpen {
                guard let m = try? await self.channel.next({ _ in true }) else { self.finish(bye: false); return }
                switch m.t {
                case "ping": continue
                case "bye": self.finish(bye: false); return
                default:
                    if await !handle(m) { self.finish(bye: false); return }
                }
            }
        }
        let timers = Task.detached { [weak self] in
            while let self, self.isOpen {
                try? await Task.sleep(nanoseconds: UInt64(self.timing.tick * 1_000_000_000))
                guard self.isOpen else { return }
                let now = Date()
                if now.timeIntervalSince(self.channel.lastReceived) >= self.timing.lost { self.finish(bye: false); return }
                // How the session goes may have changed: the Inbox's row follows, and the side that knows says so.
                let stream = self.channel.conn.stream
                if let name = self.lock.withLock({ self.shownName }) {
                    Connections.shared.set(self, name: name, way: stream.routeName)
                    if !self.isOpen { Connections.shared.remove(self); return }
                }
                let turned: Bool = self.lock.withLock {
                    guard stream.tellsRoute, let d = stream.direct, d != self.toldDirect else { return false }
                    self.toldDirect = d
                    return true
                }
                if turned || now.timeIntervalSince(self.channel.lastSent) >= self.timing.ping { self.send(["t": "ping"]) }
            }
        }
        lock.withLock { tasks = [reader, timers] }
    }

    func send(_ m: JSON) {
        guard isOpen else { return }
        do { try channel.send(m) } catch { finish(bye: false) }
    }

    /// A blob id no file has (`check`).
    private static let noBlob = String(repeating: "0", count: 64)
    /// When the other side was last asked whether it is still there, unanswered so far; nil: it answered.
    private var checkedAt: Date?

    /// Is the owner device still there? Asks for a blob nobody has: every
    /// host answers `blob_none` at once, locked or not, and says nothing
    /// else by it. A check not answered yet keeps its time.
    func check() {
        let heard = channel.lastReceived
        lock.withLock { if checkedAt.map({ heard >= $0 }) ?? true { checkedAt = Date() } }
        send(["t": "blob_want", "ids": [Self.noBlob]])
    }

    /// An app closed without a word leaves its session open here until
    /// `Timing.lost`: too long for an ask that waits. So while `asking`, a
    /// quiet session is checked, and one that does not answer ends
    /// (`unanswered`, once it has).
    func check(while asking: @escaping @Sendable () -> Bool, unanswered: @escaping @Sendable () -> Void) {
        let t = Task.detached { [weak self] in
            while let self, self.isOpen {
                try? await Task.sleep(nanoseconds: UInt64(self.timing.tick * 1_000_000_000))
                guard self.isOpen else { return }
                guard asking() else { self.lock.withLock { self.checkedAt = nil }; continue }
                let now = Date(), heard = self.channel.lastReceived
                let since: Date? = self.lock.withLock {
                    if let c = self.checkedAt, heard >= c { self.checkedAt = nil }
                    return self.checkedAt
                }
                if let since {
                    guard now.timeIntervalSince(since) >= self.timing.askAnswer else { continue }
                    Log.net("auto: no answer from the owner's device")
                    self.finish(bye: false)
                    unanswered()
                    return
                } else if now.timeIntervalSince(heard) >= self.timing.askCheck {
                    self.check()
                }
            }
        }
        lock.withLock { if !ended { tasks.append(t) } }
    }

    /// This side stops (locks, goes to the background): `bye`, then close.
    func close() { finish(bye: true) }

    private func finish(bye: Bool) {
        let (cb, all): ((@Sendable () -> Void)?, [Task<Void, Never>]) = lock.withLock {
            if ended { return (nil, []) }
            ended = true
            let cb = onEnd
            onEnd = nil
            return (cb, tasks)
        }
        Connections.shared.remove(self)
        guard cb != nil || !all.isEmpty else { return }
        if bye { try? channel.send(["t": "bye"]) }
        channel.closeSoon(within: 1)
        all.forEach { $0.cancel() }
        cb?()
    }
}

/// Runs `body` once per trigger, never two at a time; triggers during a
/// run cause one more run.
private final class Coalescer: @unchecked Sendable {
    private let lock = NSLock()
    private var running = false
    private var again = false
    private let body: @Sendable () async -> Void
    init(_ body: @escaping @Sendable () async -> Void) { self.body = body }

    func trigger() {
        let start: Bool = lock.withLock {
            if running { again = true; return false }
            running = true
            return true
        }
        guard start else { return }
        Task.detached { [self] in
            while true {
                await body()
                let more: Bool = lock.withLock {
                    if again { again = false; return true }
                    running = false
                    return false
                }
                if !more { return }
            }
        }
    }
}

/// The main vault open on this device, by its container: records that come
/// in the locked role meanwhile (a session still open during the unlock)
/// go into it at once (`UnlockedDevice.drainInboxLog`).
enum OpenVault {
    private static let lock = NSLock()
    private static var open: [String: (owner: ObjectIdentifier, drain: @Sendable () async -> Void)] = [:]

    static func set(_ dir: URL, owner: AnyObject, drain: @escaping @Sendable () async -> Void) {
        lock.withLock { open[dir.standardizedFileURL.path] = (ObjectIdentifier(owner), drain) }
    }

    /// At lock; a later unlock's entry stays.
    static func clear(_ dir: URL, owner: AnyObject) {
        lock.withLock {
            let k = dir.standardizedFileURL.path
            if open[k]?.owner == ObjectIdentifier(owner) { open[k] = nil }
        }
    }

    static func drain(_ dir: URL) async {
        let drain = lock.withLock { open[dir.standardizedFileURL.path]?.drain }
        await drain?()
    }
}

/// "Records while locked" (docs/APP-PROTOCOL.md): on every session between
/// two devices of the vault that is not a link, each side says what it
/// holds of the main vault's log (`log_summary`) at the start and whenever
/// that changes, and the other answers with what it lacks (`records`, one
/// delta part each). `mine`: this side's summary (nil: nothing to say yet);
/// `partsFor`: what a summary lacks; `take`: a part that came.
final class RecordsExchange: @unchecked Sendable {
    private let send: @Sendable (JSON) -> Void
    private let mine: @Sendable () async -> Data?
    private let partsFor: @Sendable (Data) async -> [Data]
    private let take: @Sendable (Data) async -> Void
    private let lock = NSLock()
    private var announced: Data?
    /// The ids of `announced`, read once.
    private var announcedIds: Ids?
    /// The other side reads `log_more` (its `log_summary` said so).
    private var peerReadsMore = false
    /// What the other side holds, as it has said so far.
    private var theirs: Ids?
    private var poller: Task<Void, Never>?

    /// A summary as two sets of ids.
    struct Ids: Equatable {
        var records: Set<String>
        var retired: Set<String>

        init?(_ summary: Data) {
            guard let j = try? Wire.parse(summary) else { return nil }
            records = Set((j["records"] as? [Any] ?? []).compactMap { $0 as? String })
            retired = Set((j["retired"] as? [Any] ?? []).compactMap { $0 as? String })
        }

        init(records: Set<String>, retired: Set<String>) { self.records = records; self.retired = retired }

        var summary: Data? { try? Wire.json(["records": records.sorted(), "retired": retired.sorted()]) }
        var isEmpty: Bool { records.isEmpty && retired.isEmpty }

        /// What `self` lists that `old` does not; nil when `old` lists an id
        /// `self` has neither as a record nor as retired (another log).
        func added(to old: Ids) -> Ids? {
            let all = records.union(retired)
            guard old.records.isSubset(of: all), old.retired.isSubset(of: all) else { return nil }
            return Ids(records: records.subtracting(old.records), retired: retired.subtracting(old.retired))
        }

        mutating func add(_ more: Ids) {
            records.formUnion(more.records)
            retired.formUnion(more.retired)
        }
    }

    init(send: @escaping @Sendable (JSON) -> Void, mine: @escaping @Sendable () async -> Data?,
         partsFor: @escaping @Sendable (Data) async -> [Data], take: @escaping @Sendable (Data) async -> Void) {
        self.send = send
        self.mine = mine
        self.partsFor = partsFor
        self.take = take
    }

    /// A locked side: what it holds beside its main vault, and the inbox log
    /// for what comes (nothing on the locked home shows it: the next unlock
    /// merges it).
    static func locked(_ main: SharedContainer, send: @escaping @Sendable (JSON) -> Void) -> RecordsExchange {
        RecordsExchange(send: send, mine: { main.heldSummary() }, partsFor: { main.heldParts($0) },
                        take: {
                            // The vault was unlocked here meanwhile (this session began before):
                            // it has them now, not at the next unlock.
                            if main.takeRecords($0) > 0 { await OpenVault.drain(main.dir) }
                        })
    }

    /// `log_summary`, when this side's summary changed since it last said
    /// it; to a side that reads it, `log_more` with only the ids that are
    /// new since (a summary lists every id the log ever held, 230 KB for a
    /// vault of 1,300 records, and after an unlock it changes many times).
    func announce() async {
        guard let now = await mine() else { return }
        let message: JSON? = lock.withLock {
            if announced == now { return nil }
            let ids = Ids(now)
            defer { announced = now; announcedIds = ids }
            if peerReadsMore, let ids, let old = announcedIds, let added = ids.added(to: old) {
                guard !added.isEmpty, let summary = added.summary else { return nil }
                return ["t": "log_more", "summary": summary]
            }
            return ["t": "log_summary", "summary": now, Self.moreKey: 1]
        }
        if let message { send(message) }
    }

    /// In `log_summary`: this side reads `log_more`.
    static let moreKey = "more"

    /// `log_summary` or `records`: handled here (true), else false.
    func handle(_ m: JSON) async -> Bool {
        switch m.t {
        case "log_summary":
            if let summary = try? m.bytes("summary") {
                lock.withLock {
                    theirs = Ids(summary)
                    peerReadsMore = (m[Self.moreKey] as? NSNumber)?.intValue == 1
                }
                for part in await partsFor(summary) { send(["t": "records", "delta": part]) }
            }
        case "log_more":
            // Added to what it said before; with no summary from it yet there is nothing to add to.
            let all: Data? = lock.withLock {
                guard var known = theirs, let bytes = try? m.bytes("summary"), let more = Ids(bytes) else { return nil }
                known.add(more)
                theirs = known
                return known.summary
            }
            if let all {
                for part in await partsFor(all) where !Self.isEmpty(part) { send(["t": "records", "delta": part]) }
            }
        case "records":
            // An empty part (nothing lacking) changes nothing: not even a reconcile.
            if let delta = try? m.bytes("delta"), !Self.isEmpty(delta) { await take(delta) }
        default:
            return false
        }
        return true
    }

    /// `{"records":[],"retired":...}` with nothing in it.
    static func isEmpty(_ delta: Data) -> Bool {
        guard delta.count <= 256, let j = try? Wire.parse(delta) else { return false }
        func none(_ v: Any?) -> Bool { v == nil || (v as? [Any])?.isEmpty == true || (v as? [String: Any])?.isEmpty == true }
        return none(j["records"]) && none(j["retired"])
    }

    /// A locked side checks every `interval` seconds whether what it holds changed.
    func poll(every interval: TimeInterval, while isOpen: @escaping @Sendable () -> Bool) {
        let t = Task.detached { [weak self] in
            while isOpen(), !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(interval * 1_000_000_000))
                guard let self, isOpen() else { return }
                await self.announce()
            }
        }
        lock.withLock { poller?.cancel(); poller = t }
    }

    func stop() { lock.withLock { poller?.cancel(); poller = nil } }
}

/// "Activity while locked" (docs/APP-PROTOCOL.md): on the same sessions as
/// `RecordsExchange`, each side says which devices' activity boxes it holds
/// and how new (`activity_have`, by device id: the owner's sequence number),
/// at the start and whenever that changes; the other answers with each box
/// it holds that is newer (`activity`, one box each). A locked device keeps
/// the others' boxes and passes them on; an unlocked one reads them into the
/// vault, so a locked Get or use on one device shows on another before that
/// device unlocks. `held`: what this side can pass on; `take`: a box that came.
final class BoxesExchange: @unchecked Sendable {
    private let send: @Sendable (JSON) -> Void
    private let held: @Sendable () -> [UInt8: HeldBox]
    private let take: @Sendable (UInt8, Int64, Data) async -> Void
    private let lock = NSLock()
    private var announced: [UInt8: Int64]?
    /// What this session already sent, by device id: not sent twice.
    private var sent: [UInt8: Int64] = [:]
    private var poller: Task<Void, Never>?

    init(send: @escaping @Sendable (JSON) -> Void, held: @escaping @Sendable () -> [UInt8: HeldBox],
         take: @escaping @Sendable (UInt8, Int64, Data) async -> Void) {
        self.send = send
        self.held = held
        self.take = take
    }

    /// A locked side (`myId`: its id in the kept roster): it keeps what comes, to pass on.
    static func locked(_ main: SharedContainer, send: @escaping @Sendable (JSON) -> Void,
                       myId: @escaping @Sendable () -> UInt8?) -> BoxesExchange {
        BoxesExchange(send: send, held: { myId().map { main.heldBoxes(myId: $0) } ?? [:] }, take: { id, seq, box in
            guard let me = myId() else { return }
            main.keepPeerBox(device: id, seq: seq, box: box, myId: me)
        })
    }

    /// `activity_have`, when what this side holds changed since it last said it.
    func announce() {
        let now = held().mapValues(\.seq)
        let fresh: Bool = lock.withLock {
            if announced == now { return false }
            announced = now
            return true
        }
        guard fresh else { return }
        let boxes: JSON = Dictionary(uniqueKeysWithValues: now.map { (String($0.key), NSNumber(value: $0.value) as Any) })
        send(["t": "activity_have", "boxes": boxes])
    }

    /// `activity_have` or `activity`: handled here (true), else false.
    func handle(_ m: JSON) async -> Bool {
        switch m.t {
        case "activity_have":
            var theirs: [UInt8: Int64] = [:]
            for (k, v) in (m["boxes"] as? [String: Any]) ?? [:] {
                if let id = UInt8(k), let seq = (v as? NSNumber)?.int64Value { theirs[id] = seq }
            }
            for (id, b) in held().sorted(by: { $0.key < $1.key }) {
                let go: Bool = lock.withLock {
                    if b.box.isEmpty || b.seq <= (theirs[id] ?? .min) || b.seq <= (sent[id] ?? .min) { return false }
                    sent[id] = b.seq
                    return true
                }
                if go { send(["t": "activity", "device": Int(id), "seq": NSNumber(value: b.seq), "box": Wire.b64(b.box)]) }
            }
        case "activity":
            if let d = (m["device"] as? NSNumber)?.intValue, (1...255).contains(d),
               let seq = (m["seq"] as? NSNumber)?.int64Value,
               let box = try? m.bytes("box"), box.count == Int(activityBoxSize()) {
                await take(UInt8(d), seq, box)
            }
        default:
            return false
        }
        return true
    }

    /// A locked side checks every `interval` seconds whether what it holds changed.
    func poll(every interval: TimeInterval, while isOpen: @escaping @Sendable () -> Bool) {
        let t = Task.detached { [weak self] in
            while isOpen(), !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(interval * 1_000_000_000))
                guard let self, isOpen() else { return }
                self.announce()
            }
        }
        lock.withLock { poller?.cancel(); poller = t }
    }

    func stop() { lock.withLock { poller?.cancel(); poller = nil } }
}

/// "2 changes from your other devices" for a locked device that last saved
/// the vault at `seen` (SPEC.md 6.26): new and edited entries since, and the
/// pending saves made since (a member's edit, another locked device's
/// change), less `mine`, its own (entry ids and record ids).
func newsFor(_ c: VaultContents, seen: UInt64, mine: [String]) -> Int {
    let mineSet = Set(mine)
    return Int(changedSince(entries: c.entries, seen: seen, mine: mine))
        + c.pending.filter { $0.savedAt > seen && !mineSet.contains($0.record) }.count
}

/// The same for a device that said what it had (`RelayAsk.have`): what it
/// lacks, whenever it was made. `mine`: all of its own saves, when the ask
/// carries only the newest.
func newsFor(_ c: VaultContents, _ ask: RelayAsk, mine all: [String]? = nil) -> Int {
    guard ask.from > 0 else { return newsFor(c, seen: ask.seen, mine: all ?? ask.mine) }
    let mine = Set(all ?? ask.mine)
    return c.entries.filter { ask.isNew($0, mine: mine) }.count + c.pending.filter { ask.isNew($0, mine: mine) }.count
}

/// What `newsFor` counts, as notes for the locked device's home, and the
/// logins used on the other devices since `seen` (SPEC.md 6.26): site,
/// username, what happened and when; never a password. Changes first, each
/// part newest first. The device's own saves (`mine`) are in neither.
enum NewsNotes {
    static let maxChanges = 30
    static let maxUsed = 20

    static func of(_ c: VaultContents, seen: UInt64, mine: [String]) -> [UnsyncedNote] {
        let mineSet = Set(mine)
        return of(c, seen: seen, mine: mineSet, entry: { $0.isLive && $0.updatedAt > seen && !mineSet.contains($0.id) },
                  pending: { $0.savedAt > seen && !mineSet.contains($0.record) })
    }

    /// The same for a device that said what it had: what it lacks, whenever it was made.
    /// `mine`: all of the device's own saves, when the ask carries only the newest.
    static func of(_ c: VaultContents, _ ask: RelayAsk, mine all: [String]? = nil) -> [UnsyncedNote] {
        let mineSet = Set(all ?? ask.mine)
        return of(c, seen: ask.seen, mine: mineSet, entry: { ask.isNew($0, mine: mineSet) }, pending: { ask.isNew($0, mine: mineSet) })
    }

    private static func of(_ c: VaultContents, seen: UInt64, mine mineSet: Set<String>, entry: (Entry) -> Bool,
                           pending: (PendingSave) -> Bool) -> [UnsyncedNote] {
        let changed = c.entries.filter(entry)
        var changes = changed.map { e -> UnsyncedNote in
            var n = SharedContainer.note(e)
            // Made before `seen` and changed since: an edit, whatever it is.
            if e.createdAt <= seen { n.kind = "edit" }
            n.at = e.updatedAt
            return n
        }
        // A save waiting for review there: a member's edit, a locked device's change to a login.
        changes += c.pending.filter(pending).map {
            UnsyncedNote(site: Sites.lookupHost($0.host) ?? $0.host, username: $0.username, kind: "review", at: $0.savedAt)
        }
        changes.sort { $0.at > $1.at }
        // Used, not changed: a change is listed once, as the change.
        let skip = Set(changed.map(\.id)).union(mineSet)
        return Array(changes.prefix(maxChanges)) + Array(used(c, since: seen, skip: skip).prefix(maxUsed))
    }

    /// The live logins used since `since`, newest first, each with the
    /// device that used it last (`by`, its name; empty when no device's
    /// history has it). `skip`: entry ids left out. `notBy`: a device whose
    /// own uses are left out.
    static func used(_ c: VaultContents, since: UInt64, skip: Set<String>, notBy me: UInt8? = nil) -> [UnsyncedNote] {
        let live = Dictionary(c.entries.filter(\.isLive).map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        let who = lastUsers(c)
        let names = Dictionary(c.devices.map { ($0.id, $0.name) }, uniquingKeysWith: { a, _ in a })
        return c.lastUsed.filter { $0.usedAt > since && !skip.contains($0.id) }
            .sorted { $0.usedAt > $1.usedAt }
            .compactMap { u -> UnsyncedNote? in
                guard let e = live[u.id] else { return nil }
                let device = who[u.id]
                if let me, device == me { return nil }
                var n = SharedContainer.note(e)
                n.kind = "used"
                n.at = u.usedAt
                n.by = device.flatMap { names[$0] } ?? ""
                return n
            }
    }

    /// Which device used each entry last, from every device's use history
    /// (SPEC.md 6.28: `{"u":{"<entry id>":[<last use>,...]}}`). A device
    /// counts one use an hour per entry, so two devices using the same
    /// login within the hour can name the earlier one.
    static func lastUsers(_ c: VaultContents) -> [String: UInt8] {
        var last: [String: (device: UInt8, at: UInt64)] = [:]
        for r in c.usage {
            guard let j = try? JSONSerialization.jsonObject(with: Data(r.notes.utf8)) as? [String: Any],
                  let u = j["u"] as? [String: Any] else { continue }
            for (id, a) in u {
                guard let at = ((a as? [Any])?.first as? NSNumber)?.uint64Value, at > (last[id]?.at ?? 0) else { continue }
                last[id] = (r.device, at)
            }
        }
        return last.mapValues(\.device)
    }

    /// What tells one list from another, without sealing it.
    static func signature(_ notes: [UnsyncedNote]) -> String {
        notes.map { "\($0.kind)\u{0}\($0.site)\u{0}\($0.username)\u{0}\($0.at)\u{0}\($0.by)" }.joined(separator: "\u{1}")
    }

    /// Each sealed to the locked device's quick key; one that fails is left out.
    static func seal(_ notes: [UnsyncedNote], to key: Data) -> [String] {
        notes.compactMap { n in (try? sealUnsyncedNote(deviceKey: key, note: n)).map { Wire.b64($0) } }
    }

    /// How far back a list goes for a device that never said what it last saw.
    static let reach: UInt64 = 30 * 86_400

    /// The list for the device that asked (`RelayList`): its count, its
    /// notes sealed to its key, and when each happened, so it can leave
    /// out what it has seen since.
    static func list(for ask: RelayAsk, news: Int, notes: [UnsyncedNote], at: UInt64) -> RelayList {
        let sealed = notes.compactMap { n in (try? sealUnsyncedNote(deviceKey: ask.key, note: n)).map { (Wire.b64($0), n) } }
        return RelayList(to: SharedContainer.keyId(ask.key), seen: ask.seen, at: at, news: news, changes: sealed.map(\.0),
                         ats: sealed.map(\.1.at), n: sealed.filter { $0.1.kind != "used" }.count)
    }

    /// The lists an unlocked device keeps for the vault's other devices
    /// ("Lists kept for the other devices"): one for each ask held, and one
    /// for each key known with no ask, going back `reach`. With what tells
    /// one making from the next.
    static func standing(_ c: VaultContents, main: SharedContainer, own: Data) -> (make: (UInt64) -> [RelayList], sig: String) {
        let asks = main.relayAsks(own: own)
        let now = VaultOps.now()
        let since = max(1, (now > reach ? now - reach : 1) / 86_400 * 86_400)
        let others = main.peerKeys().filter { k in k != own && !asks.contains { $0.key == k } }
            .compactMap { RelayAsk(key: $0, seen: since, mine: []) }
        let made = (asks + others).suffix(RelayAsk.limit).map { a in
            (ask: a, news: newsFor(c, a), notes: of(c, a))
        }
        let sig = made.map { "\(SharedContainer.keyId($0.ask.key))\u{2}\($0.ask.seen)\u{2}\($0.news)\u{2}\(signature($0.notes))" }
            .joined(separator: "\u{3}")
        return ({ at in made.map { list(for: $0.ask, news: $0.news, notes: $0.notes, at: at) } }, sig)
    }
}

// MARK: - host

/// The automatic-sync host of one unlocked vault (docs/APP-PROTOCOL.md
/// "Who advertises, who connects"). Runs from unlock to lock.
final class AutoSyncHost: SyncHosting, SyncRoom, @unchecked Sendable {
    let device: UnlockedDevice
    let identity: IdentityKeyProvider
    /// "Shared by" on share packages.
    let from: String
    let timing: Link.Timing
    /// Nil: a room behind the device's door (`SyncDoor`), which listens for it.
    private let listener: NWListener?
    private let queue = DispatchQueue(label: "vulti.autohost")
    private let lock = NSLock()
    private var stopped = false
    private var sessions: [UUID: KeptSession] = [:]
    /// The latest device session by device id (`hasSession`).
    private var deviceSessions: [UInt8: KeptSession] = [:]
    /// This device's tailcat node: while hosting, connections on the
    /// tunnel's sync port come here too.
    let tailcat: TailcatNode?
    /// Per device id: the device package last sent and what it held, for
    /// `device_same`.
    private var lastSent: [UInt8: (seq: UInt64, contents: PackageContents)] = [:]
    /// What a device package holds: the logins, and those in Recent.
    struct PackageContents: Equatable {
        let entries: [Entry]
        let recent: [String]
    }
    private var lastSeq: UInt64 = 0
    private var _paused = false

    /// A QR session is on screen: automatic connections are refused meanwhile.
    var paused: Bool {
        get { lock.withLock { _paused } }
        set { lock.withLock { _paused = newValue } }
    }

    /// Completed device and member syncs (tests).
    private(set) var served = 0

    /// The name it advertises under (tests: other Vulti hosts on the network are skipped).
    var serviceName: String? { listener?.service?.name }

    /// `advertise` false: no Bonjour (the harness, on loopback).
    /// `room`: no listener of its own; the device's door hands it its connections.
    init(device: UnlockedDevice, identity: IdentityKeyProvider, from: String, advertise: Bool = true,
         loopbackOnly: Bool = false, timing: Link.Timing = Link.Timing(),
         tailcat: TailcatNode? = TailcatNode.shared, room: Bool = false) throws {
        self.device = device
        self.tailcat = tailcat
        self.identity = identity
        self.from = from
        self.timing = timing
        listener = room ? nil : try AutoSync.listener(advertise: advertise, loopbackOnly: loopbackOnly)
    }

    /// The listener failed (the network changed under it, the system's
    /// discovery restarted): it will not come back by itself, so whoever
    /// started this host starts another. Set before `start`.
    var onFailed: (@Sendable () -> Void)?

    /// Starts listening; returns the port.
    func start() async throws -> UInt16 {
        guard let listener else { return 0 }
        let ready = OneShot<UInt16>()
        listener.stateUpdateHandler = { [listener, weak self] state in
            switch state {
            case .ready: ready.resolve(listener.port?.rawValue ?? 0)
            case .failed(let e): Log.net("auto: listener failed: \(e)"); ready.fail(e); self?.onFailed?()
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] c in self?.accept(FramedConnection(c)) }
        listener.start(queue: queue)
        tailcat?.host(sync: self)
        return try await withTimeout(10) { try await ready.wait() }
    }

    /// Lock: stop advertising; every device and member session gets `bye`.
    /// (Links are the device's and close with it.)
    func stop() {
        if listener != nil { tailcat?.stopHosting(sync: self) }
        listener?.cancel()
        let all: [KeptSession] = lock.withLock {
            stopped = true
            defer { sessions = [:]; deviceSessions = [:] }
            return Array(sessions.values)
        }
        all.forEach { $0.close() }
    }

    private var isStopped: Bool { lock.withLock { stopped } }

    /// The pinned peers: the vault's other devices and every phone member.
    private func allowedPeers() -> [Data] {
        let stored = device.session.stored
        let members = ShareOps.state(device.state.contents).members
            .filter { $0.kind == "phone" && !$0.identity.isEmpty }.map(\.identity)
        return stored.peers(except: stored.deviceId) + members
    }

    /// A session with device `id` is open here (a link or a device session).
    func hasSession(with id: UInt8) -> Bool {
        device.isLinked(to: id) || lock.withLock { deviceSessions[id]?.isOpen == true }
    }

    /// One incoming connection, local or over tailcat.
    func accept(_ conn: FramedConnection) {
        Task.detached { [weak self] in
            do {
                try await conn.start()
                guard let self, !self.isStopped, !self.paused, !self.device.isLocked else { conn.close(); return }
                // 1. A new initiator for every connection; the host speaks
                // first. A failed handshake: closed, nothing shown.
                guard let ch = try await AutoSync.handshake(conn, identity: self.identity,
                                                            allowedPeers: self.allowedPeers()) else { return }
                await self.serve(ch)
            } catch {
                Log.net("auto: connection dropped: \(error)")
                conn.close()
            }
        }
    }

    private func serve(_ ch: SecureChannel) async {
        do {
            let hello = try await withTimeout(15) {
                try await ch.next { $0.t == "sync_hello" || CodePieces.scanOnlyTypes.contains($0.t) }
            }
            await serve(ch, hello: hello)
        } catch {
            Log.net("auto: \(error)")
            ch.close()
        }
    }

    // MARK: a room behind the device's one door (`SyncDoor`)

    var roomMark: String? { relayMark ?? (try? device.session.stored.vault.toBytes()).map(ShareOps.mark) }
    func roomPeers() -> [Data]? { isStopped || device.isLocked ? nil : allowedPeers() }
    func roomKnows(_ peer: Data) -> Bool { allowedPeers().contains { Pin.same($0, peer) } }
    /// The home's vault's mark, and the open vault's: with the home's decoy
    /// open, its members and its other devices say the decoy's.
    func roomAnswers(_ mark: String) -> Bool {
        return mark == relayMark || mark == (try? device.session.stored.vault.toBytes()).map(ShareOps.mark)
    }
    func roomHasDevice(_ peer: Data) -> Bool {
        let stored = device.session.stored
        return stored.peers(except: stored.deviceId).contains { Pin.same($0, peer) }
    }

    /// The mark of the home's vault (the same while its decoy is open): what
    /// the code relay scopes this host's sessions by, and what is said to
    /// the vault's own devices. Never to a member of the decoy: `SessionMark`.
    private var relayMark: String? { device.homeMark }

    /// A connection whose first message was read (here, or at the door).
    func serve(_ ch: SecureChannel, hello: JSON) async {
        do {
            guard !isStopped, !paused, !device.isLocked else { ch.close(); return }
            let stored = device.session.stored
            // A scan-only connection: from one of the vault's own devices, taken; then closed.
            if hello.t != "sync_hello" {
                if let id = stored.roster.id(of: ch.session.peerIdentity()), id != stored.deviceId {
                    CodePieces.shared.takeScanOnly(hello, mark: relayMark, peer: ch.session.peerIdentity())
                    // An AutoFill sheet waiting for the code: it goes back over this connection.
                    if CodePieces.wantsBack(hello) { await CodePieces.shared.keepForBack(ch, piece: hello); return }
                }
                ch.close()
                return
            }
            // 4. Another vault (or this one is the decoy): nothing more.
            guard hello["mark"] as? String == ShareOps.mark(try stored.vault.toBytes()) else {
                try? ch.send(["t": "sync_none"])
                ch.closeSoon()
                return
            }
            let peer = ch.session.peerIdentity()
            if let id = stored.roster.id(of: peer), id != stored.deviceId {
                guard (try? hello.int("device")) == Int(id) else { ch.close(); return }
                // Its tailcat address; ours goes in the first message we send after.
                device.rememberTailcat(hello["tc"] as? String, at: Tailcat.stamp(hello), for: id)
                // And the other devices' as it knows them, newer ones kept; ours go back the same way.
                device.hearTailcats(hello)
                let mine = device.tailcatFields(own: tailcat?.address, at: tailcat?.addressAt ?? 0, to: id)
                if hello["unlocked"] as? Bool == true {
                    // Already linked (an unlock, or the other side connected first).
                    guard !device.isLinked(to: id) else { ch.closeSoon(); return }
                    device.attachLink(channel: ch, peerId: id, peerName: device.name(of: id), timing: timing, first: mine)
                } else {
                    try await serveDevice(ch, id, first: mine)
                }
            } else if ShareOps.state(device.state.contents).members.contains(where: { $0.kind == "phone" && Pin.same($0.identity, peer) }) {
                // A member keeps our tailcat address too, to reach this device from any network,
                // and the other devices' as this one knows them.
                try await serveMember(ch, peer, said: hello["mark"] as? String, first: device.tailcatFields(own: tailcat?.address, at: tailcat?.addressAt ?? 0, to: nil))
            } else {
                ch.close()
            }
        } catch {
            Log.net("auto: \(error)")
            ch.close()
        }
    }

    private func keep(_ s: KeptSession) -> UUID? {
        let id = UUID()
        let ok: Bool = lock.withLock {
            if stopped { return false }
            sessions[id] = s
            return true
        }
        return ok ? id : nil
    }

    private func drop(_ id: UUID) { _ = lock.withLock { sessions.removeValue(forKey: id) } }

    private func nextSeq(after held: UInt64) -> UInt64 {
        lock.withLock {
            let s = max(VaultOps.now(), lastSeq + 1, held + 1)
            lastSeq = s
            return s
        }
    }

    /// Saves are taken in only after the vault's first reconcile: with a
    /// link that is after the peer's first delta, and a save judged
    /// before it would join as a new entry where it changes a login that
    /// has not arrived yet. Waits for it; throws when it does not come
    /// (the session ends unanswered and the guest keeps its saves).
    private func whenReconciled() async throws {
        for _ in 0..<100 {
            if await device.session.reconciled { return }
            try await Task.sleep(nanoseconds: 200_000_000)
        }
        throw ProtocolError.timeout
    }

    // MARK: a locked device of the vault

    private func serveDevice(_ ch: SecureChannel, _ id: UInt8, first extra: JSON = [:]) async throws {
        let dh = try await withTimeout(15) { try await ch.next("device_hello") }
        let key = try dh.bytes("key")
        guard ShareOps.isDeviceKey(key) else { throw ProtocolError.malformed("bad key in device_hello") }
        device.rememberPeerKey(key)
        let held = min((dh["seq"] as? NSNumber)?.uint64Value ?? 0, VaultOps.now() + 3600)
        // When it last saved the vault, and its own saves since: what is new to it is counted (SPEC.md 6.26).
        let seenAt = (dh["seen"] as? NSNumber)?.uint64Value
        let mine = Array(((dh["mine"] as? [Any]) ?? []).compactMap { $0 as? String }.prefix(SharedContainer.mineKept))
        /// What the other locked devices the guest met last saw: each gets a list of its own,
        /// which the guest carries to it ("Changes by way of a locked device").
        let asks = Box<[RelayAsk]>()
        asks.value = RelayAsk.parse(dh["asks"]).filter { $0.key != key }
        // Kept, so this device has a list ready for each of them after it locks too.
        // With what it said it had, a change it lacks counts whenever it was made.
        let guestAsk = RelayAsk.said(dh, key: key)
        if let guestAsk { device.rememberAsks([guestAsk], direct: true) }
        device.rememberAsks(asks.value ?? [], direct: false)
        // 2. Its locked saves join the log, as at an unlock.
        try await takeSaves(dh)
        /// The guest's batch last taken in (`batch` of its hello or `device_more`), said back as
        /// `took` with every answer: it lets go of a batch only once an answer names it.
        let took = Box<Int>()
        took.value = (dh["batch"] as? NSNumber)?.intValue ?? 0
        let session = KeptSession(channel: ch, timing: timing)
        session.shown(as: device.name(of: id))
        // Then the blobs the reconcile left missing, from the guest's blob
        // store, as on a link.
        let vault = device.session
        let pieces = BlobPieces(channel: ch, pieceGap: timing.pieceGap, read: { vault.blob($0) }, store: { blob, id in
            do { try await vault.store(blob: blob, id: id) } catch { Log.net("auto: blob: \(error)") }
        })
        // One session per pair is the guest's to keep (it refuses a second
        // by the other way); a host never refuses, so a guest that comes
        // back before its `bye` has arrived is not turned away.
        lock.withLock { deviceSessions[id] = session }
        guard let token = keep(session) else { ch.close(); return }
        let device = self.device
        let sent = Box<PackageContents?>()
        let extraFirst = Box<JSON>()
        extraFirst.value = extra
        /// The first message carries `extra` (this host's `tc`).
        let send: @Sendable (JSON) -> Void = { m in
            var m = m
            if let e = extraFirst.value { m.merge(e) { a, _ in a }; extraFirst.value = nil }
            session.send(m)
        }
        /// What went with the last package or `device_same` (`news`, `members`).
        let lastNews = Box<NSDictionary>()
        /// The bots last sent on this session (`device_bots`).
        let sentBots = Box<[LockedBot]>()
        /// 3. A package, or `device_same` when it would hold what the
        /// device has. `answer`: the guest waits on it (its `device_more`),
        /// so `device_same` goes even when nothing beside it changed.
        let push: @Sendable (_ first: Bool, _ answer: Bool) -> Void = { [weak self] first, answer in
            guard let self, session.isOpen else { return }
            // The logins in the vault's Recent order, those in Recent marked,
            // so the device's locked Get lists them as this one's does.
            let used = device.recentUses()
            let contents = device.state.contents
            // Locking empties what the device shows: a package made from that
            // would empty the other device's quick store.
            if device.isLocked { return }
            // What the device needs to answer a bot's ask while locked (SPEC.md 6.33), sealed to its
            // key: when it changed, and before a package. Not the first message: `extra` goes with that.
            let bots = lockedBots(state: ShareOps.state(contents), entries: contents.entries)
            if sentBots.value != bots {
                do {
                    let sealed = bots.isEmpty ? Data()
                        : try sealLockedBots(deviceKey: key, mark: ShareOps.mark(try device.session.stored.vault.toBytes()), bots: bots)
                    if sealed.count <= LoginAsks.maxLockedBots { session.send(["t": "device_bots", "bots": Wire.b64(sealed)]) }
                    sentBots.value = bots
                } catch { Log.net("auto: device bots: \(error)") }
            }
            let now = PackageContents(entries: EntryList.byRecent(contents.entries, used: used),
                                      recent: used.keys.sorted())
            let entries = now.entries
            // How many changes the guest has not seen (entries and pending
            // saves), beside the package, in the session only; and the
            // vault's phone members, so it lets them in while locked.
            let members = KeptMember.of(contents)
            var news: JSON = ["members": members.members.map { KeptMember($0).json },
                              "membersGone": KeptMember.goneJSON(members.gone),
                              // And the shared logins with a code, for a member's ask while locked.
                              "codeLogins": CodeAsks.codeLogins(contents).sorted()]
            // What those changes are, and what was used on the other devices:
            // sealed to its key as each message goes (a seal is never the
            // same twice, so what is compared is the list itself).
            var listed: [UnsyncedNote] = []
            if let t = took.value, t > 0 { news["took"] = t }
            if let seenAt {
                if let a = guestAsk, a.from > 0 {
                    news["news"] = newsFor(contents, a, mine: mine)
                    listed = NewsNotes.of(contents, a, mine: mine)
                } else {
                    news["news"] = newsFor(contents, seen: seenAt, mine: mine)
                    listed = NewsNotes.of(contents, seen: seenAt, mine: mine)
                }
                news["changesSig"] = NewsNotes.signature(listed)
            }
            let notes = listed
            // The same for each device the guest asked for, sealed to that device's key.
            let relayed = (asks.value ?? []).map { a in
                (ask: a, news: newsFor(contents, a), notes: NewsNotes.of(contents, a))
            }
            if !relayed.isEmpty {
                news["relaySig"] = relayed.map {
                    "\(SharedContainer.keyId($0.ask.key))\u{2}\($0.ask.seen)\u{2}\($0.news)\u{2}\(NewsNotes.signature($0.notes))"
                }.joined(separator: "\u{3}")
            }
            let compared = news
            /// `news` as it goes on the wire.
            let wire = { () -> JSON in
                var w = compared
                let at = Int(VaultOps.now())
                if w.removeValue(forKey: "changesSig") != nil {
                    w["changes"] = NewsNotes.seal(notes, to: key)
                    w["at"] = at
                }
                if w.removeValue(forKey: "relaySig") != nil {
                    w["relay"] = relayed.map { NewsNotes.list(for: $0.ask, news: $0.news, notes: $0.notes, at: UInt64(at)).json }
                }
                return w
            }
            if !first, sent.value == now {
                // Only the count changed (a pending save came), the list, or the members: `device_same` with them.
                if answer || lastNews.value != NSDictionary(dictionary: news) {
                    lastNews.value = NSDictionary(dictionary: news)
                    send(["t": "device_same"].merging(wire()) { a, _ in a })
                }
                return
            }
            let last = self.lock.withLock { self.lastSent[id] }
            if first, let last, last.seq == held, last.contents == now {
                sent.value = now
                lastNews.value = NSDictionary(dictionary: news)
                send(["t": "device_same"].merging(wire()) { a, _ in a })
                return
            }
            do {
                let seq = self.nextSeq(after: max(held, last?.seq ?? 0))
                // Its own piece of each code, never the whole code (SPEC.md 6.23).
                let sealed = try sealDevicePackage(deviceKey: key, package: DevicePackage(
                    mark: ShareOps.mark(try device.session.stored.vault.toBytes()), seq: seq,
                    entries: try device.session.unlocked.codePieces(entries: entries, me: id), recent: now.recent))
                sent.value = now
                self.lock.withLock { self.lastSent[id] = (seq, now) }
                lastNews.value = NSDictionary(dictionary: news)
                send(["t": "device_package", "package": sealed].merging(wire()) { a, _ in a })
            } catch {
                Log.net("auto: device package: \(error)")
                session.close()
            }
        }
        // "Records while locked": what this vault's log has and the device
        // lacks, and back. Records that come before the first reconcile (a
        // link's first delta) wait for it, as a link's would.
        let early = Box<[Data]>()
        early.value = []
        let records = RecordsExchange(send: send, mine: {
            if device.isLocked { return nil }
            return try? await vault.summary()
        }, partsFor: { (try? await vault.deltaParts(for: $0)) ?? [] }, take: { delta in
            if await vault.reconciled {
                do { try await vault.receive(delta: delta) } catch { Log.net("auto: records: \(error)") }
            } else if (early.value ?? []).count < Self.maxEarlyParts {
                early.value = (early.value ?? []) + [delta]
            }
        })
        /// The records that came before the vault was reconciled, once it is.
        let flush: @Sendable () async -> Void = {
            guard await vault.reconciled, let waiting = early.value, !waiting.isEmpty else { return }
            early.value = []
            for delta in waiting {
                do { try await vault.receive(delta: delta) } catch { Log.net("auto: records: \(error)") }
            }
        }
        // "Activity while locked": the others' boxes, kept and read into the
        // vault at once. Its own is never wanted: it says it has the newest.
        let boxes = BoxesExchange(send: send, held: { device.heldBoxes() }, take: { d, seq, box in
            await device.takeActivityBox(device: d, seq: seq, box: box)
        })
        let coalesce = Coalescer { push(false, false) }
        /// The first package or `device_same` went: a `device_more` is answered from then on.
        let answered = Box<Bool>()
        // Apart from the packages, so they never wait on the log.
        let announce = Coalescer {
            await flush()
            await records.announce()
            boxes.announce()
        }
        let watch = device.watch { _ in coalesce.trigger(); announce.trigger() }
        let relayMark = self.relayMark, relayPeer = ch.session.peerIdentity()
        Connections.shared.vault(of: session, mark: relayMark)
        let codes = CodePieces.shared.register(session, mark: relayMark)
        session.start(handle: { [weak self] m in
            if CodePieces.shared.handle(m, mark: relayMark, peer: relayPeer, reply: { session.send($0) }) { return true }
            if await records.handle(m) { return true }
            if await boxes.handle(m) { return true }
            if await pieces.handle(m) { return true }
            if m.t == "device_more" {
                // Saves the guest made after its hello: taken in, then
                // answered so it lets them go. Their files are asked for.
                guard answered.value == true, !device.isLocked else { return true }
                // Not taken in: no answer, so the guest keeps them (it deletes what an answer follows).
                do { try await self?.takeSaves(m) } catch {
                    Log.net("auto: more saves: \(error)")
                    session.close()
                    return false
                }
                took.value = (m["batch"] as? NSNumber)?.intValue ?? 0
                if m["asks"] != nil {
                    // The newest ask of each device stays; the others it told of before too.
                    let new = RelayAsk.parse(m["asks"]).filter { $0.key != key }
                    let kept = (asks.value ?? []).filter { a in !new.contains { $0.key == a.key } }
                    asks.value = Array((kept + new).suffix(RelayAsk.limit))
                    device.rememberAsks(new, direct: false)
                }
                let named = Set(((m["blobs"] as? [Any]) ?? []).compactMap { $0 as? String })
                pieces.want(Array(await vault.missing).filter { named.contains($0) })
                push(false, true)
                return true
            }
            if m.t == "device_done" {
                // 5. Settings shows it as the device's last sync.
                device.noteSynced(device: id, name: device.name(of: id), at: Date())
                self?.lock.withLock { self?.served += 1 }
            }
            return true
        }, end: { [weak self] in
            CodePieces.shared.unregister(codes)
            pieces.stop()
            device.unwatch(watch)
            self?.drop(token)
            self?.lock.withLock { if self?.deviceSessions[id] === session { self?.deviceSessions[id] = nil } }
        })
        // What a person waits on first: before the package, the summary and the boxes.
        CodePieces.shared.opened(codes)
        pieces.want(Array(await vault.missing))
        push(true, false)
        answered.value = true
        await records.announce()
        boxes.announce()
    }

    /// The guest's saves, from its `device_hello` or a later `device_more`:
    /// the vault's own join the log, as at an unlock; a member's it carries
    /// (`members` beside `saves`) join through the member checks, as the
    /// member's own would ("A member, while locked").
    private func takeSaves(_ m: JSON) async throws {
        try await whenReconciled()
        let raw = Array(((m["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves))
        let members = (m["members"] as? [Any]) ?? []
        let mark = SharedContainer.inboxMark(try device.session.stored.vault.toBytes())
        var items: [Data] = [], forMembers: [(member: String, save: Data)] = []
        for (i, v) in raw.enumerated() {
            guard let item = (v as? String).flatMap({ Data(base64Encoded: $0) }), !item.isEmpty else { continue }
            let member = i < members.count ? members[i] as? String ?? "" : ""
            if member.isEmpty {
                items.append(item)
            } else if item.count > mark.count, item.prefix(mark.count) == mark {
                forMembers.append((member, Data(item.dropFirst(mark.count))))
            }
        }
        // A save already in the vault, or retired there, changes nothing
        // (`VaultLog.add` never fails): the others still count.
        try await device.takeInInbox(items)
        if !forMembers.isEmpty {
            do { try await device.takeInCarried(forMembers) } catch { Log.net("auto: member saves: \(error)") }
        }
    }

    /// Delta parts a host keeps while its vault is not reconciled yet, at most.
    static let maxEarlyParts = 64

    // MARK: a phone member

    /// `first`: this host's tailcat address and the vault's other devices'
    /// as this one knows them (`tc`, `tcs`, with their stamps), on the first
    /// message, so a member on another network (vulti-agent on a server)
    /// reaches every owner device, not only the one it joined.
    private func serveMember(_ ch: SecureChannel, _ peer: Data, said: String?, first: JSON = [:]) async throws {
        let sh = try await withTimeout(15) { try await ch.next("share_hello") }
        let memberId = sh["member"] as? String ?? ""
        let key = (try? sh.bytes("key")) ?? Data()
        let state = ShareOps.state(device.state.contents)
        // No question here. Only a member the owner removed is told so, or
        // another device under a member's id. One not known here, or with
        // another key, was added or changed on a device this one has not
        // synced with yet: it keeps what it has and comes again.
        let known = memberId.isEmpty ? nil : state.members.first(where: { $0.id == memberId })
        guard let member = known, Pin.same(member.identity, peer), member.key == key else {
            let removed = known.map { !Pin.same($0.identity, peer) } ?? ShareOps.removed(device.state.contents, member: memberId)
            try? ch.send(["t": removed ? "share_removed" : "sync_none"])
            ch.closeSoon()
            return
        }
        let saves = ((sh["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves)
            .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
        try await whenReconciled()
        try await device.takeIn(saves, from: member.name, memberId: memberId)
        let held = min((sh["seq"] as? NSNumber)?.uint64Value ?? 0, VaultOps.now() + 3600)
        let session = KeptSession(channel: ch, timing: timing)
        guard let token = keep(session) else { ch.close(); return }
        session.shown(as: member.name)
        let device = self.device, from = self.from, tailcat = self.tailcat
        /// `first`'s addresses, on the first message.
        let tcFirst = Box<Bool>()
        tcFirst.value = true
        // To a member every mark is the one its `sync_hello` said: the decoy's, for a member of the decoy.
        let marks = SessionMark(home: relayMark, session: said)
        let send: @Sendable (JSON) -> Void = { m in
            var m = marks.out(m)
            if tcFirst.value == true {
                tcFirst.value = false
                for (k, v) in first { m[k] = v }
            }
            session.send(m)
        }
        /// Digests and versions of the packages sent and not yet answered, oldest first.
        let waiting = Box<[(digest: String, version: UInt64)]>()
        waiting.value = []
        let lastDigest = Box<String>()
        let push: @Sendable () async -> Void = {
            guard session.isOpen else { return }
            let contents = device.state.contents
            guard let m = ShareOps.state(contents).members.first(where: { $0.id == memberId }),
                  Pin.same(m.identity, peer), m.key == key else {
                // Removed while connected; or its key changed, which it is not told as a removal.
                send(["t": ShareOps.removed(contents, member: memberId) ? "share_removed" : "sync_none"])
                session.close()
                return
            }
            // A bot on Ask first: which logins are ask first, and their health lines, count too.
            let digest = ShareOps.digest(contents, member: m.id) + ShareOps.askDigest(contents, member: m)
            if lastDigest.value == digest { return }
            do {
                let sealed = try await device.session.sealShare(for: m, from: from, after: held)
                lastDigest.value = digest
                waiting.value = (waiting.value ?? []) + [(sealed.digest, sealed.version)]
                var pkg: JSON = ["t": "share_package", "package": Wire.b64(sealed.bytes),
                                 "version": sealed.version, "seq": sealed.seq, "blobs": sealed.blobs]
                // Later packages keep the member's addresses current, not only the session's first message.
                for (k, v) in device.tailcatFields(own: tailcat?.address, at: tailcat?.addressAt ?? 0, to: nil) { pkg[k] = v }
                send(pkg)
            } catch {
                Log.net("auto: share package: \(error)")
                session.close()
            }
        }
        // A bot's running grants, after the package: each again when the
        // vault's values differ from what this session sent, so a password
        // the owner changed reaches the bot.
        let lastGrants = Box<[String: LoginGrant]>()
        let grantMark = relayMark
        let pushGrants: @Sendable () -> Void = {
            guard session.isOpen, !device.isLocked else { return }
            let c = device.state.contents
            let state = ShareOps.state(c)
            guard let m = state.members.first(where: { $0.id == memberId }), m.agent, m.key == key else { return }
            let now = runningGrants(state: state, entries: c.entries, memberId: memberId, now: VaultOps.now())
            let had = lastGrants.value ?? [:]
            for g in now where had[g.id] != g {
                guard let sealed = try? sealLoginGrant(memberKey: m.key, grant: g) else { continue }
                // With the mark of the vault it is of, as the grant an Allow sends has (`LoginAsks.allow`).
                var msg: JSON = ["t": "login_grant", "id": g.id, "grant": Wire.b64(sealed)]
                if let grantMark { msg["mark"] = grantMark }
                send(msg)
            }
            lastGrants.value = Dictionary(now.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        }
        let coalesce = Coalescer { await push(); pushGrants() }
        let watch = device.watch { _ in coalesce.trigger() }
        // A member asking for a code: its asks wait here, for a login shared with a code.
        let asks = CodeAsks.shared
        let asking = asks.registerOwner(member: memberId, mark: relayMark, send: send, isOpen: { session.isOpen })
        let allowed: (String, String) -> Bool = { h, u in
            !device.isLocked && CodeAsks.sharedWithCode(device.state.contents, host: h, username: u, member: memberId)
        }
        asks.take(sh["asks"], member: memberId, name: member.name, session: asking, allowed: allowed)
        // A bot asking for logins (SPEC.md 6.33): only while unlocked, only a bot on Ask first.
        let logins = LoginAsks.shared
        let bot: @Sendable () -> LoginAsks.Member? = {
            device.isLocked ? nil : LoginAsks.member(device.state.contents, id: memberId)
        }
        let loginSession = logins.registerOwner(member: memberId, mark: relayMark, answers: { [weak self] in self?.roomAnswers($0) ?? false },
                                                send: send, isOpen: { session.isOpen })
        if sh["login_asks"] != nil || sh["login_used"] != nil, let b = bot() {
            logins.take(sh["login_asks"], member: b, session: loginSession)
            logins.used(sh["login_used"], member: b)
        }
        // The shared files' blobs it asks for ("Files for a member"): only
        // those shared now and only while unlocked; `blob_none` otherwise.
        let pieces = BlobPieces(channel: ch, pieceGap: timing.pieceGap, read: { device.sharedBlob($0, member: memberId) }, store: { _, _ in })
        session.start(handle: { [weak self] m in
            if asks.ownerReceived(m, session: asking, member: memberId, name: member.name, allowed: allowed) { return true }
            if logins.ownerReceived(m, session: loginSession, memberId: memberId, member: bot) { return true }
            if m.t == "blob_want" { return await pieces.handle(m) }
            guard m.t == "share_done" else { return true }
            var w = waiting.value ?? []
            guard !w.isEmpty else { return true }
            let (digest, version) = w.removeFirst()
            waiting.value = w
            let now = VaultOps.now()
            do { try await device.trackMember(memberId) { $0.lastSeen = now; $0.synced = digest; $0.syncedVersion = version } } catch {
                Log.net("auto: track: \(error)")
            }
            self?.lock.withLock { self?.served += 1 }
            return true
        }, end: { [weak self] in
            asks.unregisterOwner(asking)
            logins.unregisterOwner(loginSession)
            pieces.stop()
            device.unwatch(watch)
            self?.drop(token)
        })
        coalesce.trigger()
    }

    var servedCount: Int { lock.withLock { served } }
}

/// A value shared between closures.
final class Box<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var _value: T?
    var value: T? {
        get { lock.withLock { _value } }
        set { lock.withLock { _value = newValue } }
    }
}

// MARK: - guest

/// Everything a guest needs, read when it connects.
struct AutoSyncContext: @unchecked Sendable {
    let identity: IdentityKeyProvider
    /// This device's name, for `share_hello`.
    let name: String
    let main: SharedContainer
    /// The quick device key, public half.
    let ownKey: Data
    /// The main vault is unlocked here (not the decoy): its device, to link.
    let unlocked: UnlockedDevice?
    /// This device's tailcat address, sent in `sync_hello`.
    var tailcat: String? = nil
    /// When this device started using `tailcat` (its `tc_at`); 0: not known.
    var tailcatAt: Int64 = 0
    /// The device's blob store: a locked device answers `blob_want` from it
    /// and keeps the blobs of the copies it carries there.
    var blobs: BlobStore? = nil
    /// This device's `member/blobs/`: where a member keeps the blobs of the
    /// files shared with it, apart from its own.
    var memberBlobs: BlobStore? = nil
    /// This device hosts while locked: whether it has a session with device
    /// `id` that way (nil: it does not host).
    var lockedSession: (@Sendable (UInt8) -> Bool)? = nil
    /// How often a session with a locked host checks for something new to send.
    var pollInterval: TimeInterval = 5
}

/// The guest side: connects to automatic-sync hosts and keeps the sessions
/// that stay open, until `closeAll`.
final class AutoSyncGuest: @unchecked Sendable {
    enum Event: Sendable, Equatable {
        /// An owner device took a device package (or there was nothing new,
        /// or the host is another vault: the same on screen).
        case synced
        /// How the session that then reports `synced` went: "local", "direct"
        /// or "relay", for the locked screen's "Synced <time>" line.
        case route(String)
        /// A member's shared logins were brought up to date (the same
        /// whether or not anything changed).
        case updated
        /// The owner no longer shares with this device: it left.
        case removed
        /// Linked with an unlocked device of the vault.
        case linked
        /// Copies of another locked device's saves were kept here, or
        /// deleted as done: the unsynced list changed.
        case inbox
    }

    let timing: Link.Timing
    /// Two unlocked devices of one vault: how long the one with the higher
    /// id waits for the lower one to connect before it links itself.
    let yield: TimeInterval
    private let context: @Sendable () -> AutoSyncContext?
    private let events: @Sendable (Event) -> Void
    private let lock = NSLock()
    private var sessions: [UUID: KeptSession] = [:]
    /// The host identity of each open session: one per pair of devices.
    private var hostOf: [UUID: Data] = [:]
    /// `end` was called: this guest connects no more.
    private var closed = false
    /// Counts `closeAll`: a connect that began before the last one keeps no session.
    private var epoch = 0

    init(timing: Link.Timing = Link.Timing(), yield: TimeInterval = 3,
         context: @escaping @Sendable () -> AutoSyncContext?,
         events: @escaping @Sendable (Event) -> Void) {
        self.timing = timing
        self.yield = yield
        self.context = context
        self.events = events
    }

    /// Ends every session (`bye`): the app went to the background, or the
    /// device locked or unlocked (it connects again in its new role). A
    /// connect still under way (dialing, in its handshake, waiting its
    /// turn) ends too: when it gets there it closes its connection and
    /// keeps no session, so nothing outlives this call.
    func closeAll() {
        let all: [KeptSession] = lock.withLock {
            epoch += 1
            defer { sessions = [:]; hostOf = [:] }
            return Array(sessions.values)
        }
        all.forEach { $0.close() }
    }

    /// `closeAll`, for good: whoever held this guest replaces it (the app
    /// makes new guests at each start), so it never connects again and
    /// never holds a session nobody would close.
    func end() {
        lock.withLock { closed = true }
        closeAll()
    }

    /// A connect that began at `began` may still keep a session: no `closeAll` or `end` since.
    private func current(_ began: Int) -> Bool { lock.withLock { !closed && epoch == began } }
    private var isEnded: Bool { lock.withLock { closed } }

    var openSessions: Int { lock.withLock { sessions.count } }

    /// A session with the host whose identity key is `identity` is open.
    func isConnected(to identity: Data) -> Bool {
        lock.withLock { hostOf.contains { Pin.same($0.value, identity) && sessions[$0.key]?.isOpen == true } }
    }

    /// Seconds before a guest tries a host again (see `connect`).
    static let retryShort: UInt64 = 5
    static let retryRefused: UInt64 = 30
    /// One of this device's hosts: looked at again after this long while it
    /// stays visible. A session that ended (a network blip, a sleep, an
    /// error) leaves the host advertising under the same name, so nothing
    /// would find it again; with a session still open the new connection
    /// is closed at once (one per pair).
    static let recheck: UInt64 = 30

    /// One host seen: connect, open the session, and keep it if it stays
    /// open. Nothing is shown for a failure. Returns the seconds to wait
    /// before trying again, or nil for not again: 5 when this device shows a
    /// QR or the host closed before its offer (busy with a QR session of its
    /// own); 30 when the host refused the handshake (an owner device that has
    /// not yet learned of this membership, until a sync brings it).
    @discardableResult
    func connect(_ endpoint: NWEndpoint) async -> UInt64? {
        guard !isEnded else { return nil }
        guard context() != nil else { return Self.retryShort }
        return await run(FramedConnection(endpoint: endpoint))
    }

    /// The same over tailcat: dials the sync port at `address`
    /// (docs/APP-PROTOCOL.md "Over tailcat", "Automatic sync").
    /// `report`: what became of the try, for the Inbox (`Connections.Attempt`): nothing said means it
    /// failed part way.
    @discardableResult
    func connect(tailcat address: String, node: TailcatNode,
                 report: (@Sendable (Connections.Attempt) -> Void)? = nil) async -> UInt64? {
        guard !isEnded else { return nil }
        guard context() != nil else { return Self.retryShort }
        let began = lock.withLock { epoch }
        guard let conn = try? await node.dial(address, port: Tailcat.syncPort) else { report?(.noAnswer); return Self.retryShort }
        return await run(conn, report: report, began: began)
    }

    /// `began`: the `closeAll` count when the connect was asked for (nil: now).
    private func run(_ conn: FramedConnection, report: (@Sendable (Connections.Attempt) -> Void)? = nil,
                     began: Int? = nil) async -> UInt64? {
        let began = began ?? lock.withLock { epoch }
        guard let ctx = context() else { conn.close(); return Self.retryShort }
        do {
            try await conn.start()
            let offer: JSON
            do {
                offer = try await withTimeout(10) { try await conn.receive() }
            } catch {
                conn.close()
                return Self.retryShort
            }
            guard offer.t == "offer", let qr = offer["qr"] as? String,
                  let info = try? readOffer(qr: qr), info.purpose == .sync else {
                Log.net("auto: not an automatic-sync offer")
                report?(.refused)
                conn.close()
                return nil
            }
            let me = try ctx.identity.publicKey()
            let own = ctx.main.mainRoster()
            let membership = ctx.main.member.membership()
            let ownPeers: [Data] = own.map { $0.roster.sorted { $0.key < $1.key }.map(\.value).filter { !Pin.same($0, me) } } ?? []
            let memberPeers: [Data] = membership.map { $0.roster.sorted { $0.key < $1.key }.map(\.value) } ?? []
            // Always pinned: the main vault's other devices, the owner's devices.
            let pinned: [Data] = ownPeers + memberPeers.filter { p in !ownPeers.contains(where: { Pin.same($0, p) }) }
            guard !pinned.isEmpty, pinned.contains(where: { Pin.same($0, info.identity) }) else {
                Log.net("auto: not one of this device's hosts")
                report?(.refused)
                conn.close()
                return nil
            }
            let responder = try SessionResponder(qr: qr, identity: ctx.identity, allowedPeers: pinned)
            try conn.send(["t": "hello", "sid": Wire.hex(info.sessionId), "response": Wire.b64(responder.response()),
                           Wire.rawKey: 1, Wire.packKey: 1, Wire.sketchKey: Wire.sketchFlag])
            let reply = try await withTimeout(15) { try await conn.receive() }
            guard reply.t == "finish" else {
                Log.net("auto: host refused: \(reply["reason"] as? String ?? reply.t)")
                report?(.refused)
                conn.close()
                return Self.retryRefused
            }
            let ch = SecureChannel(conn: conn, session: try responder.complete(finishMessage: try reply.bytes("finish")),
                                   peerName: "auto", raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply), sketches: Wire.readsSketches(reply))
            let host = ch.session.peerIdentity()
            // The session is open: if it is gone when the dialer looks, it ended.
            report?(.ended)
            // A person waits on something this session carries, here or there: no holding back.
            let urgent = (offer[Wire.nowKey] as? NSNumber)?.intValue == 1 || CodePieces.shared.hasWaiting
            // Already in a session with that device by the other way: one per pair.
            if isConnected(to: host) { ch.close(); return Self.recheck }
            // Closed since this began (the app locked, unlocked, or started sync again): not this one's to keep.
            guard current(began) else { ch.close(); return isEnded ? nil : Self.retryShort }
            if let own, let hostId = own.roster.id(of: host), hostId != own.device {
                try await asOwner(ch, ctx, device: own.device, host: hostId, urgent: urgent, began: began)
            } else if let membership, memberPeers.contains(where: { Pin.same($0, host) }) {
                try await asMember(ch, ctx, membership, began: began)
            } else {
                ch.close()
            }
        } catch {
            // The connection or the handshake failed: again shortly.
            Log.net("auto: \(error)")
            conn.close()
            return Self.retryShort
        }
        return Self.recheck
    }

    /// Nil: a session with `host` is open already (the other way got there first).
    /// Nil too when this guest was closed since the connect began (`began`): the caller closes the connection.
    private func keep(_ s: KeptSession, host: Data, began: Int) -> UUID? {
        let id = UUID()
        return lock.withLock {
            if closed || epoch != began { return nil }
            if hostOf.contains(where: { Pin.same($0.value, host) && sessions[$0.key]?.isOpen == true }) { return nil }
            sessions[id] = s
            hostOf[id] = host
            return id
        }
    }

    private func drop(_ id: UUID) { lock.withLock { sessions[id] = nil; hostOf[id] = nil } }

    private func asOwner(_ ch: SecureChannel, _ ctx: AutoSyncContext, device me: UInt8, host: UInt8,
                         urgent: Bool = false, began: Int) async throws {
        guard let mark = ctx.main.mainMark else { ch.close(); return }
        if let unlocked = ctx.unlocked {
            // Two unlocked devices: the lower id connects at once, the higher
            // one after a wait and only if no link between them exists by then.
            guard !unlocked.isLinked(to: host) else { ch.close(); return }
            if me > host, !urgent {
                try? await Task.sleep(nanoseconds: UInt64(yield * 1_000_000_000))
                guard !unlocked.isLinked(to: host) else { ch.close(); return }
            }
            guard current(began) else { ch.close(); return }
            var hello: JSON = ["t": "sync_hello", "mark": mark, "device": Int(me), "unlocked": true, "member": ""]
            for (k, v) in unlocked.tailcatFields(own: ctx.tailcat, at: ctx.tailcatAt, to: host) { hello[k] = v }
            try ch.send(hello)
            let first = try await withTimeout(15) { try await ch.next { _ in true } }
            if first.t == "sync_none" { ch.closeSoon(); events(.route(ch.conn.stream.routeName)); events(.synced); return }
            unlocked.rememberTailcat(first["tc"] as? String, at: Tailcat.stamp(first), for: host)
            unlocked.hearTailcats(first)
            ch.mailbox.putBack(first)
            guard current(began) else { ch.close(); return }
            unlocked.attachLink(channel: ch, peerId: host, peerName: unlocked.name(of: host), timing: timing)
            events(.linked)
            return
        }
        let main = ctx.main
        // Two locked devices both host: the lower id connects at once, the
        // higher one after a wait and only if no session exists by then.
        if let hosted = ctx.lockedSession {
            if hosted(host) || isConnected(to: ch.session.peerIdentity()) { ch.close(); return }
            if me > host, !urgent {
                try? await Task.sleep(nanoseconds: UInt64(yield * 1_000_000_000))
                if hosted(host) || isConnected(to: ch.session.peerIdentity()) { ch.close(); return }
            }
        }
        main.dropDone()
        let items = main.inboxEntries()
        let done = main.doneList()
        let session = KeptSession(channel: ch, timing: timing)
        guard let token = keep(session, host: ch.session.peerIdentity(), began: began) else { ch.close(); return }
        let events = self.events
        let sync = LockedInboxSync(session: session, main: main, blobs: ctx.blobs, noteKey: ctx.ownKey, name: ctx.name,
                                   timing: timing, changed: { events(.inbox) })
        sync.sent(items, done: done)
        var hello: JSON = ["t": "sync_hello", "mark": mark, "device": Int(me), "unlocked": false, "member": ""]
        for (k, v) in main.tailcatFields(own: ctx.tailcat, at: ctx.tailcatAt, to: host) { hello[k] = v }
        var dh = main.inboxFields(items, done: done, ownKey: ctx.ownKey)
        dh["t"] = "device_hello"
        dh["key"] = Wire.b64(ctx.ownKey)
        dh["seq"] = main.usedDeviceSeq
        dh["name"] = ctx.name
        // Each batch of saves has a number; the host's answer names the last one it took.
        dh["batch"] = 1
        let seenNow = main.seenAndMine()
        if let s = seenNow { dh["seen"] = Int(s.seen); dh["mine"] = s.mine }
        // And what it had then, so a change that joined the vault late is counted for it.
        if let a = main.ownAsk(key: ctx.ownKey), a.from > 0 { dh["have"] = a.have; dh["from"] = Int(a.from) }
        // What the other locked devices last saw, for an unlocked host to answer; and the lists
        // carried for them, for a locked one ("Changes by way of a locked device").
        dh.merge(sync.helloRelay()) { a, _ in a }
        /// The `seen` this hello said: the host's list of changes is for it.
        let helloSeen = seenNow?.seen
        do {
            try ch.send(hello)
            try ch.send(dh)
        } catch {
            drop(token)
            throw error
        }
        /// The host answered (a package or `device_same`) at least once.
        let delivered = Box<Bool>()
        /// The saves sent and not yet answered: the hello's, then each
        /// `device_more`'s. Nil: none wait. Set and sent, or settled, under `moreLock`.
        let waiting = Box<[InboxEntry]>()
        waiting.value = items
        /// The number of the batch waiting (the hello's is 1).
        let waitingN = Box<Int>()
        waitingN.value = 1
        let moreLock = NSLock()
        let polling = Box<Bool>()
        /// The host said what its bots may ask for (`device_bots`).
        let botsCame = Box<Bool>()
        let poll = ctx.pollInterval
        // What this device holds of the log: the host sends what it lacks,
        // into the inbox log, and is sent what it lacks ("Records while locked").
        let records = RecordsExchange.locked(main, send: { session.send($0) })
        // And the activity boxes it holds: the host is sent what it lacks ("Activity while locked").
        let boxes = BoxesExchange.locked(main, send: { session.send($0) }, myId: { me })
        let relayMark = mark, relayPeer = ch.session.peerIdentity()
        Connections.shared.vault(of: session, mark: relayMark)
        let codes = CodePieces.shared.register(session, mark: relayMark)
        session.start(handle: { m in
            if await records.handle(m) { return true }
            if await boxes.handle(m) { return true }
            switch m.t {
            case "code_piece", "code_piece_ack", "code_piece_code", "code_ask_done", "code_ask_fwd", "scan_ask", "scan_ask_end",
                 "ssh_ask", "ssh_signed", "ssh_declined", "ssh_done", "login_ask_done", "login_end":
                CodePieces.shared.handle(m, mark: relayMark, peer: relayPeer) { session.send($0) }
                return true
            case "sync_none":
                events(.route(session.channel.conn.stream.routeName)); events(.synced)
                return false
            case "inbox":
                // A locked host: its tailcat address comes with its inbox.
                if polling.value != true {
                    polling.value = true
                    main.rememberTailcat(m["tc"] as? String, at: Tailcat.stamp(m), for: host)
                    main.hearTailcats(m)
                    sync.poll(every: poll)
                }
                _ = await sync.handle(m)
                // Two locked devices swapped copies: nothing reached a vault, so no "Synced"
                // line. The unsynced label follows what is held here now.
                events(.inbox)
                return true
            case "blob_want", "blob", "blob_none":
                return await sync.handle(m)
            case "device_bots":
                botsCame.value = true
                let sealed = try? m.bytes("bots")
                main.keepLockedBots(sealed.flatMap { (1...LoginAsks.maxLockedBots).contains($0.count) ? $0 : nil })
                return true
            case "device_package", "device_same":
                // The host's tailcat address comes with its first answer.
                main.rememberTailcat(m["tc"] as? String, at: Tailcat.stamp(m), for: host)
                main.hearTailcats(m)
                // H took the saves before it answered (its own and the
                // copies carried here): they are in the vault now.
                let batch: [InboxEntry]? = moreLock.withLock {
                    // An answer that names an earlier batch was on its way before this one
                    // reached the host (it sends a package at every change): this batch waits
                    // for its own. A host from before names none, and is taken at its word.
                    if let took = (m["took"] as? NSNumber)?.intValue, took < (waitingN.value ?? 1) { return nil }
                    defer { waiting.value = nil }
                    return waiting.value
                }
                delivered.value = true
                let first = batch != nil
                if let batch {
                    main.removeItems(batch.map(\.url))
                    main.addDone(batch.map(\.hash))
                }
                if m.t == "device_package" {
                    guard let sealed = try? m.bytes("package"),
                          (try? main.storeDevicePackage(sealed)) != nil else { return false }
                    // From a device that sends none, the passwords kept for the bots may be old: none is better.
                    if botsCame.value != true { main.keepLockedBots(nil) }
                }
                // The vault's phone members, let in while locked ("A member, while locked").
                main.hearMembers(from: m)
                // The shared logins with a code, for a member's ask ("A member asking for a code").
                main.keepCodeLogins(from: m["codeLogins"])
                // What the other devices changed that this one has not seen (SPEC.md 6.26).
                // And what they are, with what was used there: for the `seen` this hello said.
                if let n = (m["news"] as? NSNumber)?.intValue {
                    let notes = (m["changes"] as? [Any]).map { list in
                        list.prefix(SharedContainer.newsNotesKept).compactMap {
                            ($0 as? String).flatMap { $0.count <= 4096 ? Data(base64Encoded: $0) : nil }
                        }
                    }
                    let now = VaultOps.now()
                    let at = min((m["at"] as? NSNumber)?.uint64Value ?? now, now + 3600)
                    if let seen = helloSeen { main.takeNews(count: n, notes: notes, seen: seen, at: at, direct: true) }
                    else { main.saveNews(min(max(n, 0), 1_000_000)) }
                }
                // The lists it made for the other locked devices this one told it of: carried to them.
                main.takeLists(RelayList.parse(m["relay"]), own: ctx.ownKey)
                // A new count alone (a pending save came) is not answered again.
                if m.t == "device_same", !first, m["news"] != nil { events(.route(session.channel.conn.stream.routeName)); events(.synced); return true }
                session.send(["t": "device_done"])
                events(.route(session.channel.conn.stream.routeName)); events(.synced)
                return true
            default:
                return true
            }
        }, end: { [weak self] in
            CodePieces.shared.unregister(codes)
            sync.stop()
            records.stop()
            boxes.stop()
            self?.drop(token)
        })
        CodePieces.shared.opened(codes)
        // An unlocked host: saves made since the hello go as they are made
        // (`device_more`), once it answered the last ones. A locked host
        // swaps inboxes instead (`sync.poll`); an older host ignores it,
        // and they go at the next session.
        Task.detached {
            while session.isOpen {
                try? await Task.sleep(nanoseconds: UInt64(poll * 1_000_000_000))
                guard session.isOpen, polling.value != true, delivered.value == true else { continue }
                moreLock.withLock {
                    guard waiting.value == nil, let (batch, more) = sync.more() else { return }
                    waiting.value = batch
                    let n = (waitingN.value ?? 1) + 1
                    waitingN.value = n
                    var m = more
                    m["batch"] = n
                    session.send(m)
                }
            }
        }
        await records.announce()
        records.poll(every: poll) { session.isOpen }
        boxes.announce()
        boxes.poll(every: poll) { session.isOpen }
    }

    private func asMember(_ ch: SecureChannel, _ ctx: AutoSyncContext, _ m: Membership, began: Int) async throws {
        let member = ctx.main.member
        let queued = member.queuedSaves()
        try ch.send(["t": "sync_hello", "mark": m.mark, "device": 0, "unlocked": false, "member": m.member])
        var hello: JSON = ["t": "share_hello", "name": ctx.name, "key": Wire.b64(m.key), "member": m.member, "mark": m.mark,
                           "seq": m.seq, "saves": queued.map { Wire.b64($0.save) },
                           "notes": queued.map { member.peerNotes(of: $0.url) }]
        // Its open asks for a code ("A member asking for a code").
        let asks = CodeAsks.shared
        let open = asks.openAsks(mark: m.mark)
        if !open.isEmpty { hello["asks"] = open }
        try ch.send(hello)
        let session = KeptSession(channel: ch, timing: timing)
        guard let token = keep(session, host: ch.session.peerIdentity(), began: began) else { ch.close(); return }
        session.shown(as: m.from)
        let asking = asks.registerMember(mark: m.mark, send: { msg in
            session.send(msg)
            // The ask goes over a session that may have nothing behind it any more.
            if msg.t == "code_ask" { session.check() }
        }, isOpen: { session.isOpen })
        let delivered = Box<Bool>()
        let events = self.events
        let host = ch.session.peerIdentity()
        // The shared files' blobs, asked for on this session and kept in
        // `member/blobs/` ("Files for a member"). `owed`: the packages not
        // yet answered with `share_done`, which goes once every id asked
        // for has arrived, failed its check or been answered `blob_none`.
        let memberBlobs = ctx.memberBlobs
        let pieces = BlobPieces(channel: ch, pieceGap: timing.pieceGap, read: { _ in nil }, store: { blob, id in
            do { try memberBlobs?.write(id, blob) } catch { Log.net("auto: blob: \(error)") }
        })
        let owed = Box<Int>()
        let settle: @Sendable () -> Void = {
            guard pieces.waiting == 0, let n = owed.value, n > 0 else { return }
            owed.value = 0
            for _ in 0..<n { session.send(["t": "share_done"]) }
            member.noteUpdated()
            events(.updated)
        }
        session.start(handle: { msg in
            // The owner device's tailcat address comes on its first message:
            // dialed from any network from then on ("A member, while locked").
            if let tc = msg["tc"] as? String { member.rememberMemberTc(tc, at: Tailcat.stamp(msg), identity: host) }
            // And the other owner devices' addresses, as this one knows them.
            if let tcs = msg["tcs"] { member.learnMemberTcs(Tailcat.addresses(tcs), at: Tailcat.stamps(msg["tcs_at"])) }
            if asks.memberReceived(msg, from: asking) { return true }
            switch msg.t {
            case "sync_none":
                member.noteUpdated()
                events(.updated)
                return false
            case "share_held":
                // A locked owner device keeps a copy; this device keeps its
                // own until an unlocked one takes them (`share_package`).
                // It holds asks of ours: open until they are answered or end.
                let held = ((msg["asks"] as? [Any]) ?? []).compactMap { $0 as? String }
                guard asks.anyOpen(held) else { return false }
                // And any ask made on this session from now on: the owner device holds that one too.
                let since = Date()
                Task.detached {
                    while session.isOpen, asks.anyOpen(held) || asks.anyOpen(madeSince: since, mark: m.mark) {
                        try? await Task.sleep(nanoseconds: 500_000_000)
                    }
                    session.close()
                }
                return true
            case "share_package":
                if delivered.value != true {
                    delivered.value = true
                    member.removeItems(queued.map(\.url))
                }
                // Stored, not opened: the next Get opens it. Kept only if
                // newer than what waits and what is in use.
                guard let sealed = try? msg.bytes("package") else { return false }
                let version = (msg["version"] as? NSNumber)?.uint64Value ?? 0
                let seq = (msg["seq"] as? NSNumber)?.uint64Value ?? 0
                do { try member.storePending(sealed, version: version, seq: seq) } catch { return false }
                // Its blobs, whether or not the package was stored (it may be
                // one this device has, with a blob still missing). A host
                // from before this names none.
                if let memberBlobs, let ids = msg["blobs"] as? [Any] {
                    MemberOps.prune(member: member, blobs: memberBlobs)
                    // At most 4096 from one host: more than a package can name.
                    pieces.want(memberBlobs.missing(ids.prefix(4096).compactMap { $0 as? String }.filter { isFileBlobId(id: $0) }))
                }
                owed.value = (owed.value ?? 0) + 1
                settle()
                return true
            case "blob", "blob_none":
                _ = await pieces.handle(msg)
                settle()
                return true
            case "blob_want":
                // A member holds no blob of the owner's: `blob_none` for each.
                return await pieces.handle(msg)
            case "share_removed":
                // Removed and added again since this session began: that ends
                // the old membership, not the one it has now.
                guard member.membership()?.member == m.member else { return false }
                member.leave(blobs: memberBlobs)
                events(.removed)
                return false
            case "share_denied":
                return false
            default:
                return true
            }
        }, end: { [weak self] in
            asks.unregisterMember(asking)
            pieces.stop()
            self?.drop(token)
        })
        session.check(while: { asks.isAsking(mark: m.mark) }, unanswered: { asks.lookAgain() })
    }
}

/// Browses for automatic-sync hosts (`_vulti._tcp` with `auto=1`) and hands
/// each one to the guest once per appearance.
final class AutoSyncBrowser: @unchecked Sendable {
    private let browser = NWBrowser(for: .bonjourWithTXTRecord(type: Wire.serviceType, domain: nil), using: .tcp)
    private let lock = NSLock()
    private var seen: Set<String> = []
    private let found: @Sendable (NWEndpoint) -> Void

    init(found: @escaping @Sendable (NWEndpoint) -> Void) { self.found = found }

    /// Browsing failed: a failed browser finds nothing more, so whoever
    /// started it starts another. Set before `start`.
    var onFailed: (@Sendable () -> Void)?

    func start() {
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            var now: [String: NWEndpoint] = [:]
            for r in results {
                guard case .bonjour(let txt) = r.metadata, txt[AutoSync.txtKey] == "1" else { continue }
                now["\(r.endpoint)"] = r.endpoint
            }
            let new: [NWEndpoint] = self.lock.withLock {
                self.current = now
                // Gone from the list: the next appearance connects again.
                self.seen = self.seen.intersection(now.keys)
                let fresh = now.filter { !self.seen.contains($0.key) }
                self.seen.formUnion(fresh.keys)
                return Array(fresh.values)
            }
            new.forEach(self.found)
        }
        browser.stateUpdateHandler = { [weak self] s in
            Log.net("auto browser \(s)")
            if case .failed = s { self?.onFailed?() }
        }
        browser.start(queue: DispatchQueue(label: "vulti.autobrowse"))
    }

    func stop() { browser.cancel() }

    private var current: [String: NWEndpoint] = [:]

    /// Every host in the current results once more (a member asked for a
    /// code: it reaches each owner device at once).
    func again() {
        let all: [NWEndpoint] = lock.withLock { Array(current.values) }
        all.forEach(found)
    }

    /// Every host in the current results.
    var hosts: [NWEndpoint] { lock.withLock { Array(current.values) } }

    /// Whether [endpoint] is still in the current results (a retry stops once it is gone).
    func isVisible(_ endpoint: NWEndpoint) -> Bool { lock.withLock { seen.contains("\(endpoint)") } }
}

/// Automatic sync over tailcat (docs/APP-PROTOCOL.md "Over tailcat",
/// "Automatic sync"): besides browsing, a guest dials the sync port at each
/// tailcat address kept for its main vault's other devices: 3 s after it
/// is started (the app came to the foreground, the vault unlocked or
/// locked), so a device on the local network is linked there first, then
/// every 60 s for a device it has no link or session with. A device already
/// in a session by either way is left alone: one link per pair of devices.
/// A member dials its owner's devices the same way, at the addresses kept
/// in its membership ("A member, while locked"), one session per device.
final class AutoSyncDialer: @unchecked Sendable {
    let node: TailcatNode
    let guest: AutoSyncGuest
    let main: SharedContainer
    let interval: TimeInterval
    /// This device already has a link or session with device `id` (as a host, or linked).
    private let connected: @Sendable (_ id: UInt8) -> Bool
    private let lock = NSLock()
    private var loop: Task<Void, Never>?
    /// Device ids being dialed; a member's owner devices above `memberKeys`.
    private var dialing: Set<Int> = []
    private static let memberKeys = 1000
    /// The home this dialer is of: its keys are `(home, id)`, as
    /// `home * homeKeys + id` (docs/APP-PROTOCOL.md "Sessions and asks, by vault").
    let home: Int
    static let homeKeys = 10_000
    private var base: Int { home * Self.homeKeys }

    /// The local network's head start before the first round.
    let after: TimeInterval

    init(node: TailcatNode, guest: AutoSyncGuest, main: SharedContainer, interval: TimeInterval = Tailcat.syncInterval,
         after: TimeInterval = Tailcat.headStart, home: Int = 0,
         connected: @escaping @Sendable (_ id: UInt8) -> Bool = { _ in false }) {
        self.home = home
        self.node = node
        self.guest = guest
        self.main = main
        self.interval = interval
        self.after = after
        self.connected = connected
    }

    func start() {
        stop()
        let after = self.after
        let t = Task.detached { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(after * 1_000_000_000))
            while let self, !Task.isCancelled {
                self.round()
                try? await Task.sleep(nanoseconds: UInt64(self.interval * 1_000_000_000))
            }
        }
        lock.withLock { loop = t }
    }

    func stop() {
        lock.withLock { loop?.cancel(); loop = nil }
        // Nothing is tried any more: nothing to say of tries.
        Connections.shared.keepAttempts([], home: home)
    }

    /// One round: a dial for each device with an address and no session.
    /// What becomes of each is told to `Connections`, for the Inbox.
    func round() {
        guard !node.disabled else { return }
        var tried: Set<Int> = []
        if let r = main.mainRoster() {
            for (id, identity) in r.roster.sorted(by: { $0.key < $1.key }) where id != r.device {
                let key = base + Int(id)
                tried.insert(key)
                if connected(id) || guest.isConnected(to: identity) { Connections.shared.settled(key); continue }
                guard let tc = r.tcs[id] else { Connections.shared.attempt(key, identity: identity, .noAddress, mark: main.mainMark); continue }
                dial(key, tc, identity) { [connected] in connected(id) }
            }
        }
        if let m = main.member.membership() {
            for (id, tc) in m.tcs.sorted(by: { $0.key < $1.key }) {
                guard let identity = m.roster[id] else { continue }
                let key = base + Self.memberKeys + Int(id)
                tried.insert(key)
                if guest.isConnected(to: identity) { Connections.shared.settled(key); continue }
                dial(key, tc, identity) { false }
            }
        }
        Connections.shared.keepAttempts(tried, home: home)
    }

    private func dial(_ key: Int, _ tc: String, _ identity: Data, linked: @escaping @Sendable () -> Bool) {
        let claimed: Bool = lock.withLock { dialing.insert(key).inserted }
        guard claimed else { return }
        Connections.shared.attempt(key, identity: identity, .trying, mark: main.mainMark)
        Task.detached { [weak self] in
            guard let self else { return }
            let said = Said()
            await self.guest.connect(tailcat: tc, node: self.node) { said.set($0) }
            _ = self.lock.withLock { self.dialing.remove(key) }
            if linked() || self.guest.isConnected(to: identity) { Connections.shared.settled(key) }
            else { Connections.shared.attempt(key, identity: identity, said.value ?? .failed, mark: main.mainMark) }
        }
    }

    private final class Said: @unchecked Sendable {
        private let lock = NSLock()
        private var v: Connections.Attempt?
        var value: Connections.Attempt? { lock.withLock { v } }
        func set(_ a: Connections.Attempt) { lock.withLock { v = a } }
    }
}

// MARK: codes need two devices (SPEC.md 6.23)

extension Totp {
    /// This device's piece of a code (`piece` = its device id): alone it
    /// gives no code; "Show code" joins it with another device's.
    var isPiece: Bool { piece != 0 }
    /// A member's shared login: "the owner keeps a code" (no secret, no piece).
    var isOwnerMarker: Bool { secret.isEmpty && piece == 0 }
}

/// A scan-only connection (`scan_ask`, docs/APP-PROTOCOL.md): this device
/// connects to another device's automatic-sync host as a guest, takes the
/// host's `offer` and answers with `hello` pinned to its main vault's other
/// devices (steps 1 and 2 of "Opening an automatic session"), then sends
/// `scan_ask` or `scan_ask_end` as its first message, in place of
/// `sync_hello`, and closes soon after. Nothing else goes over it. A QR on
/// screen here, the lower-id wait and a session already open with that
/// device do not hold it back.
enum ScanDial {
    /// The main vault's other devices, from the roster kept beside it (locked or unlocked).
    static func peers(_ main: SharedContainer, identity: IdentityKeyProvider) -> [Data] {
        guard let r = main.mainRoster(), let me = try? identity.publicKey() else { return [] }
        return r.roster.sorted { $0.key < $1.key }.map(\.value).filter { !Pin.same($0, me) }
    }

    /// `m` to the host at the far end of `conn`. True: it went.
    @discardableResult
    static func send(_ m: JSON, over conn: FramedConnection, identity: IdentityKeyProvider, pinned: [Data]) async -> Bool {
        guard let ch = await open(m, over: conn, identity: identity, pinned: pinned) else { return false }
        ch.closeSoon()
        return true
    }

    /// `m` to the host at the far end of `conn`, and the channel it went over, still open.
    private static func open(_ m: JSON, over conn: FramedConnection, identity: IdentityKeyProvider, pinned: [Data]) async -> SecureChannel? {
        guard !pinned.isEmpty else { conn.close(); return nil }
        do {
            try await conn.start()
            let offer = try await withTimeout(10) { try await conn.receive() }
            guard offer.t == "offer", let qr = offer["qr"] as? String, let info = try? readOffer(qr: qr),
                  info.purpose == .sync, pinned.contains(where: { Pin.same($0, info.identity) }) else {
                conn.close()
                return nil
            }
            let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: pinned)
            try conn.send(["t": "hello", "sid": Wire.hex(info.sessionId), "response": Wire.b64(responder.response()),
                           Wire.rawKey: 1, Wire.packKey: 1, Wire.sketchKey: Wire.sketchFlag])
            let reply = try await withTimeout(15) { try await conn.receive() }
            guard reply.t == "finish" else { conn.close(); return nil }
            let ch = SecureChannel(conn: conn, session: try responder.complete(finishMessage: try reply.bytes("finish")),
                                   peerName: "scan", raw: Wire.readsRaw(reply), packs: Wire.readsPacked(reply), sketches: Wire.readsSketches(reply))
            try ch.send(m)
            return ch
        } catch {
            Log.net("scan dial: \(error)")
            conn.close()
            return nil
        }
    }

    /// A piece sent with `"back":true` from an AutoFill code sheet, whose
    /// app is asleep: the connection stays open, and the code made at the
    /// far end (Send code there) comes back over it (`code_piece_code`).
    /// `took`: the piece went. Nil: no answer within `wait`, or the
    /// connection ended.
    static func ask(_ m: JSON, over conn: FramedConnection, identity: IdentityKeyProvider, pinned: [Data],
                    wait: TimeInterval = CodePieces.backWait, took: @escaping @Sendable () -> Void = {}) async -> CodePieces.CodeBack? {
        guard let id = m["id"] as? String, let ch = await open(m, over: conn, identity: identity, pinned: pinned) else { return nil }
        took()
        defer { ch.close() }
        return await withTaskCancellationHandler {
            let reply = try? await withTimeout(wait) {
                try await ch.next { $0.t == "code_piece_code" && $0["id"] as? String == id }
            }
            return reply.flatMap(CodePieces.codeBack)
        } onCancel: { ch.close() }
    }
}

/// Asks to scan over tailcat (and iroh, on trial): besides the local
/// dials, each of the vault's own devices with a kept address is dialled at
/// its sync port and given the same scan-only exchange (`ScanDial`). Each
/// device that has not taken an ask is tried again every `retry` seconds
/// while it is open, one dial in flight per device, all in parallel; one
/// that took it is not dialled again. An ask's end: one dial to each, no
/// retries.
final class ScanRelay: @unchecked Sendable {
    struct Target: Sendable, Equatable {
        let id: UInt8
        let address: String
    }
    private let targets: @Sendable () -> [Target]
    private let dial: @Sendable (JSON, String) async -> Bool
    let retry: TimeInterval
    private let lock = NSLock()
    private struct Run {
        var taken: Set<UInt8> = []
        var flying: Set<UInt8> = []
        var loop: Task<Void, Never>?
    }
    private var runs: [String: Run] = [:]

    /// `targets`: the own devices' kept addresses; `dial`: the message to an
    /// address, true when it went.
    init(retry: TimeInterval = 10, targets: @escaping @Sendable () -> [Target],
         dial: @escaping @Sendable (JSON, String) async -> Bool) {
        self.retry = retry
        self.targets = targets
        self.dial = dial
    }

    /// The vault's own devices with a kept address: unlocked, the slot's
    /// (`unlocked`); locked, the copy kept beside the roster. Never this
    /// device, nor a member's owner devices.
    static func targets(main: SharedContainer, unlocked: UnlockedDevice?) -> [Target] {
        if let d = unlocked {
            let v = d.session.stored
            return v.tcs.all.filter { $0.key != v.deviceId && v.roster[$0.key] != nil }
                .sorted { $0.key < $1.key }.map { Target(id: $0.key, address: $0.value) }
        }
        guard let r = main.mainRoster() else { return [] }
        return r.tcs.filter { $0.key != r.device && r.roster[$0.key] != nil }
            .sorted { $0.key < $1.key }.map { Target(id: $0.key, address: $0.value) }
    }

    /// Ask `id` opened: dialled now and every `retry` seconds while
    /// `message` gives it (with the seconds it has left; nil once it is over).
    func start(_ id: String, message: @escaping @Sendable () -> JSON?) {
        let loop = Task.detached { [weak self] in
            while let self, !Task.isCancelled, let m = message() {
                self.round(id, m)
                try? await Task.sleep(nanoseconds: UInt64(self.retry * 1_000_000_000))
            }
            _ = self?.lock.withLock { self?.runs.removeValue(forKey: id) }
        }
        lock.withLock {
            runs[id]?.loop?.cancel()
            runs[id] = Run(loop: loop)
        }
    }

    private func round(_ id: String, _ m: JSON) {
        for t in targets() {
            let go: Bool = lock.withLock {
                guard var r = runs[id], !r.taken.contains(t.id), r.flying.insert(t.id).inserted else { return false }
                runs[id] = r
                return true
            }
            guard go else { continue }
            Task.detached { [weak self, dial] in
                let ok = await dial(m, t.address)
                self?.lock.withLock {
                    guard var r = self?.runs[id] else { return }
                    r.flying.remove(t.id)
                    if ok { r.taken.insert(t.id) }
                    self?.runs[id] = r
                }
            }
        }
    }

    /// Ask `id` is over: no more tries; `end` once to each address.
    func end(_ id: String, _ end: JSON) {
        let run = lock.withLock { runs.removeValue(forKey: id) }
        run?.loop?.cancel()
        for t in targets() {
            Task.detached { [dial] in _ = await dial(end, t.address) }
        }
    }

    /// The devices that took ask `id` so far (the harness).
    func taken(_ id: String) -> Set<UInt8> { lock.withLock { runs[id]?.taken ?? [] } }
}

/// After a Get or a fill on one device, its piece of each code goes to the
/// vault's other devices it has an automatic-sync session or a link with
/// (`code_piece`; docs/APP-PROTOCOL.md). The other device shows
/// "site · username · 2FA"; "Show code" there joins its own piece with this
/// one. The sender sends it again on each session that opens, until every
/// other device of the roster has shown it or set it aside
/// (`code_piece_ack` with its `device`), for at most `keepFor`. All in
/// memory only.
/// A mark names a home, not what is open in it (docs/APP-PROTOCOL.md
/// "Sessions and asks, by vault"): between a vault's own devices and to its
/// co-signers it is the home's real vault's, also while the decoy is open.
/// A member's session is the exception: every mark sent on it is the one
/// its `sync_hello` said (`session`: the decoy's, for a member of the
/// decoy) and no other, so a decoy's member never hears the real vault's.
struct SessionMark: Sendable {
    let home: String?
    let session: String?

    /// What goes to the member: the home's mark becomes the session's.
    func out(_ m: JSON) -> JSON {
        guard let home, let session, home != session, m["mark"] as? String == home else { return m }
        var m = m
        m["mark"] = session
        return m
    }
}

final class CodePieces: @unchecked Sendable {
    static let shared = CodePieces()
    /// How long a piece is sent again until acknowledged, and how long its
    /// id is remembered where it came (SPEC.md 6.23).
    static let keepFor: TimeInterval = 600
    /// Pieces sent per Get.
    static let maxPerGet = 3

    struct Piece: Sendable, Identifiable {
        let id = UUID()
        var host: String
        let username: String
        let totp: Totp
        let at: Date
        /// The piece's own id on the wire (`code_piece`'s `id`).
        var wireId: String? = nil
        /// The sender has a code field waiting (`"back":true`): Send code
        /// here returns the code to it (`code_piece_code`).
        var back = false
        /// The mark of the vault it is of (its home's colour is the sheet's); nil: not said.
        var mark: String? = nil
    }

    /// A code another device of the vault made for a piece this one sent
    /// with `"back":true` (`code_piece_code`): the current code, the end of
    /// its period, and the next period's code.
    struct CodeBack: Sendable, Equatable {
        let id: String
        let code: String
        let next: String?
        let until: Date
        /// Deny there: no code (`"declined":true`).
        var declined = false
    }
    /// Where a piece sent with `back` stands, for the one waiting on it.
    enum BackState: Equatable, Sendable {
        case asking
        /// The code to use now and its whole seconds left.
        case given(code: String, remaining: Int, next: String?)
        case declined
        /// No answer in `backWait`, or the code ran out.
        case ended
    }
    /// How long the asking side waits for Send code.
    static let backWait: TimeInterval = 120
    /// What came back, by piece id (`backFor` past its code's end).
    private var backIn: [String: CodeBack] = [:]

    /// The state of piece `id` sent from here with `back`; nil: not one.
    func backState(_ id: String, now: Date = Date()) -> BackState? {
        lock.withLock {
            dropOld(now)
            guard let at = backWanted[id] else { return nil }
            if let b = backIn[id] {
                if b.declined { return .declined }
                let left = b.until.timeIntervalSince(now)
                if left > 3 { return .given(code: b.code, remaining: Int(left), next: b.next) }
                if let n = b.next, left > -27 { return .given(code: n, remaining: Int(left + 30), next: nil) }
                return .ended
            }
            return now.timeIntervalSince(at) < Self.backWait ? .asking : .ended
        }
    }

    /// Deny: the device waiting for the code of piece `id` hears there is none.
    func denyBack(id: String, now: Date = Date()) {
        let m = stamped(["t": "code_piece_code", "id": id, "declined": true])
        lock.withLock { backOut[id] = (m, now) }
        broadcast(m)
        sendToKept(m, id: id)
        lock.withLock { postedHandler }?()
    }
    /// How long a code made here is sent again on sessions that open: it
    /// and its next are spent after two periods.
    static let backFor: TimeInterval = 60
    private var codeBackHandler: (@Sendable (CodeBack) -> Void)?
    /// Codes made here for another device's waiting code field, by piece id.
    private var backOut: [String: (m: JSON, at: Date)] = [:]
    /// Ids of pieces sent from here with `back`, and when: a code is taken
    /// for these only (kept apart from `pending`, which an acknowledgement
    /// ends, and the acknowledgement comes just before the code).
    private var backWanted: [String: Date] = [:]

    /// Called (on any thread) when a code comes back for a piece sent from
    /// here (the app leaves it for its AutoFill extension).
    func onCodeBack(_ f: @escaping @Sendable (CodeBack) -> Void) { lock.withLock { codeBackHandler = f } }

    /// Send code: the code made here from the two pieces (`t`, whole) goes
    /// back to the device that sent piece `id`, on every session open with
    /// the vault's own devices and again on each that opens within
    /// `backFor`. Never the secret. False: no code.
    @discardableResult func giveBack(id: String, totp t: Totp, now: Date = Date()) -> Bool {
        guard !t.fixed, var m = CodeAsks.answer(t, now: now) else { return false }
        m["t"] = "code_piece_code"
        m["id"] = id
        m = stamped(m)
        lock.withLock { backOut[id] = (m, now) }
        broadcast(m)
        sendToKept(m, id: id)
        lock.withLock { postedHandler }?()
        return true
    }

    // MARK: shown on both devices (SPEC.md 6.23)

    /// The longest CVV sent back.
    static let maxFixed = 16
    /// What Show code (or Show CVV) on another device sent for a Get here:
    /// the code, the next one and the end of its period; a CVV has no end.
    struct Shown: Sendable, Equatable {
        let code: String
        var next: String? = nil
        var until: Date? = nil
        var period: TimeInterval = 30

        /// The code good now and its whole seconds left (nil: a CVV); nil: run out.
        func current(_ now: Date = Date()) -> (code: String, left: Int?)? {
            guard let until else { return (code, nil) }
            let left = until.timeIntervalSince(now)
            if left > 0 { return (code, Int(left.rounded(.up))) }
            if let next, left + period > 0 { return (next, Int((left + period).rounded(.up))) }
            return nil
        }
    }
    /// Pieces a Get here sent with `"both":true`, and what came back. In memory only.
    private var bothWanted: [String: (totp: Totp, at: Date, value: Shown?)] = [:]
    /// Pieces that came here with `"both":true`: how to answer the device
    /// that sent each, and the answer once given (it gets its vault's mark as
    /// it goes: a piece first taken by guess may be put right in between).
    private var bothHere: [String: (totp: Totp, at: Date, reply: @Sendable (JSON) -> Void, answer: JSON?)] = [:]

    /// The code of `piece`, once it was shown on another device for the last
    /// Get of it here; nil: not yet. An earlier Get's does not count.
    func shownThere(_ piece: Totp) -> Shown? {
        lock.withLock {
            dropOld(Date())
            return bothWanted.values.filter { $0.totp == piece }.max { $0.at < $1.at }?.value
        }
    }

    /// Show code or Show CVV here: the code of `t` goes to the device that
    /// sent piece `theirs`, and to no other: over the session the piece last
    /// came by, and again if it comes once more. Never the secret. Call
    /// before `shown`, whose acknowledgement stops the piece. False: no
    /// piece of it asked.
    @discardableResult func showThere(_ t: Totp, theirs: Totp, now: Date = Date()) -> Bool {
        guard !t.isPiece else { return false }
        var m: JSON
        if t.fixed {
            guard let value = try? totpCode(totp: t, unixSeconds: 0).code,
                  (1...Self.maxFixed).contains(value.count) else { return false }
            m = ["code": value]
        } else {
            guard let a = CodeAsks.answer(t, now: now) else { return false }
            m = a
        }
        m["t"] = "code_piece_code"
        let body = m
        let go: [(JSON, @Sendable (JSON) -> Void)] = lock.withLock {
            dropOld(Date())
            return bothHere.filter { $0.value.totp == theirs }.map { id, h in
                var m = body
                m["id"] = id
                bothHere[id]?.answer = m
                return (m, h.reply)
            }
        }
        for (m, reply) in go { reply(stamped(m)) }
        return !go.isEmpty
    }

    /// A `code_piece_code` for a piece this device sent with `both` (the
    /// first stands; anything malformed is dropped). False: not one.
    private func shownBack(_ m: JSON) -> Bool {
        guard let id = m["id"] as? String else { return false }
        return lock.withLock {
            dropOld(Date())
            guard let w = bothWanted[id] else { return false }
            guard w.value == nil else { return true }
            if w.totp.fixed {
                guard let v = m["code"] as? String, (1...Self.maxFixed).contains(v.count),
                      v.unicodeScalars.allSatisfy({ !CharacterSet.controlCharacters.contains($0) }) else { return true }
                bothWanted[id]?.value = Shown(code: v)
            } else if let b = Self.codeBack(m), !b.declined {
                let period = min(max((m["period"] as? NSNumber)?.doubleValue ?? 30, 1), 3600)
                bothWanted[id]?.value = Shown(code: b.code, next: b.next, until: b.until, period: period)
            }
            return true
        }
    }

    /// Scan-only connections kept open for the code, by piece id: an
    /// AutoFill code sheet's (`ScanDial.ask`), whose app is asleep and
    /// has no session a code could go back over.
    private var keptForBack: [String: [UUID: @Sendable (JSON) -> Void]] = [:]

    private func sendToKept(_ m: JSON, id: String) {
        let kept = lock.withLock { keptForBack[id].map { Array($0.values) } ?? [] }
        for send in kept { send(m) }
    }

    /// Answers given here are forgotten (the harness: one is sent again, and
    /// counts as waiting to go, for `backFor`).
    func forgetBack(_ ids: [String]) { lock.withLock { for id in ids { backOut[id] = nil } } }

    /// A scan-only connection's first message asks for the code back.
    static func wantsBack(_ m: JSON) -> Bool {
        m.t == "code_piece" && (m["back"] as? NSNumber)?.boolValue == true && (m["id"] as? String).map { (1...64).contains($0.count) } == true
    }

    /// The scan-only connection `ch` brought a piece that asks for the code
    /// back (`wantsBack`): it stays open until the asker closes it or
    /// `backWait` passes, and Send code or Deny here answers over it. An
    /// answer already given (the piece came by another path first) goes at once.
    func keepForBack(_ ch: SecureChannel, piece m: JSON) async {
        guard Self.wantsBack(m), let id = m["id"] as? String else { ch.close(); return }
        let token = UUID()
        let had: JSON? = lock.withLock {
            keptForBack[id, default: [:]][token] = { [weak ch] m in try? ch?.send(m) }
            return backOut[id]?.m
        }
        if let had { try? ch.send(had) }
        // Nothing more is read from it: this ends when the asker closes, or in time.
        _ = try? await withTimeout(Self.backWait) { try await ch.next { _ in false } }
        lock.withLock {
            keptForBack[id]?[token] = nil
            if keptForBack[id]?.isEmpty == true { keptForBack[id] = nil }
        }
        ch.closeSoon()
    }

    /// A `code_piece_code` message read; nil: malformed.
    static func codeBack(_ m: JSON) -> CodeBack? {
        guard let id = m["id"] as? String, (1...64).contains(id.count) else { return nil }
        if (m["declined"] as? NSNumber)?.boolValue == true {
            return CodeBack(id: id, code: "", next: nil, until: Date(), declined: true)
        }
        guard let code = m["code"] as? String, (6...8).contains(code.count), code.allSatisfy(\.isNumber),
              let until = (m["until"] as? NSNumber)?.doubleValue else { return nil }
        let next = (m["next"] as? String).flatMap { (6...8).contains($0.count) && $0.allSatisfy(\.isNumber) ? $0 : nil }
        return CodeBack(id: id, code: code, next: next, until: Date(timeIntervalSince1970: until))
    }

    /// An incoming `code_piece_code`: only for a piece this device sent and
    /// still keeps; anything malformed is dropped.
    private func cameBack(_ m: JSON) {
        if shownBack(m) { return }
        guard let back = Self.codeBack(m) else { return }
        let id = back.id
        let (mine, f): (Bool, (@Sendable (CodeBack) -> Void)?) = lock.withLock {
            dropOld(Date())
            guard backWanted[id] != nil else { return (false, nil) }
            // The first answer stands: a code is not undone by a later Deny elsewhere.
            if let had = backIn[id], !had.declined { return (false, nil) }
            backIn[id] = back
            return (true, codeBackHandler)
        }
        guard mine else { return }
        f?(back)
    }

    /// A member's ask that came with a piece (`code_piece` with `"ask"`):
    /// "Send <member> the 2FA code?" ("A member asking for a code").
    struct AskRef: Sendable, Equatable {
        let id: String
        /// The member's name, as the sending device showed it.
        let member: String
        let agent: String?
    }

    private let lock = NSLock()
    private var askPieceHandler: (@Sendable (Piece, AskRef) -> Void)?
    private var askDoneHandler: (@Sendable (JSON) -> Void)?
    private var askFwdHandler: (@Sendable (JSON) -> Void)?
    private struct Peer {
        let send: @Sendable (JSON) -> Void
        let isOpen: @Sendable () -> Bool
        /// The mark of the vault the session is of (docs/APP-PROTOCOL.md
        /// "Sessions and asks, by vault"); nil: not said (one vault).
        var mark: String? = nil
        /// A message of the vault with `mark` goes over this session:
        /// always when either names no vault.
        func carries(_ m: String?) -> Bool { mark == nil || m == nil || mark == m }
    }
    private var sessions: [UUID: Peer] = [:]
    /// The vault each message id is of, as said when it came or went
    /// (`keepFor`): its answers carry the same mark, and go only over that
    /// vault's sessions.
    private var markOf: [String: (mark: String, at: Date)] = [:]

    /// Under `lock`. `assumed`: the mark is a guess (a first message that
    /// named no vault): it never replaces one that was said.
    private func noteMark(_ m: JSON, assumed: Bool = false) {
        guard let id = m["id"] as? String, let mark = m["mark"] as? String, !mark.isEmpty, mark.count <= 64 else { return }
        if assumed, markOf[id] != nil { return }
        markOf[id] = (mark, Date())
    }

    /// The ask or piece `id` is of the vault with `mark` (a member's ask
    /// taken on a session of that vault's home): what is sent about it
    /// later carries the mark and goes to that vault's devices only.
    func noteMark(id: String, mark: String?) {
        guard let mark, !mark.isEmpty else { return }
        lock.withLock { markOf[id] = (mark, Date()) }
    }

    /// `m` with the mark of the vault its id is of, when it has none and
    /// that is known.
    private func stamped(_ m: JSON) -> JSON {
        guard m["mark"] == nil, let id = m["id"] as? String, let mark = lock.withLock({ markOf[id]?.mark }) else { return m }
        var j = m
        j["mark"] = mark
        return j
    }

    /// The open sessions of the vault `m` is of. Under `lock`.
    private func openPeers(for m: JSON) -> [Peer] {
        let mark = m["mark"] as? String
        return sessions.values.filter { $0.carries(mark) && $0.isOpen() }
    }
    private var arrivedHandler: (@Sendable (Piece) -> Void)?
    /// This device's id in the main vault's roster, and every id of it.
    private var rosterProvider: (@Sendable (_ mark: String?) -> (me: UInt8, all: Set<UInt8>)?)?
    /// A piece sent: its message, when, and the devices still to show it
    /// (`anyAck`: the roster was not known, so any acknowledgement ends it).
    private struct Sent {
        let m: JSON
        let at: Date
        var waiting: Set<Int>
        let anyAck: Bool
    }
    /// Pieces sent that some device has not yet shown, by id: sent again on
    /// each session that opens within `keepFor` of the Get, so a device that
    /// was locked or closed gets the code when Vulti opens there.
    private var pending: [String: Sent] = [:]
    /// Ids of pieces that arrived here (`keepFor`), and whether shown or set
    /// aside here: one sent again shows no second ask; once shown, it is
    /// acknowledged again.
    /// `mark`: the vault it was taken for; `assumed`: that was a guess (it
    /// came first by a connection that named no vault), put right when the
    /// same piece comes again and says.
    private var seen: [String: (at: Date, shown: Bool, mark: String?, assumed: Bool)] = [:]
    /// Ids that arrived here and are not yet shown, by vault, site and username.
    private var here: [String: Set<String>] = [:]

    private var postedHandler: (@Sendable () -> Void)?

    /// Called (on any thread) when this device has a piece or an ask to scan
    /// to send: the app dials the vault's other devices at once, not at the
    /// next round.
    func onPosted(_ f: @escaping @Sendable () -> Void) { lock.withLock { postedHandler = f } }

    /// A piece not yet shown everywhere, or an ask to scan still open, waits
    /// to go out: a session that carries it is not held back.
    var hasWaiting: Bool { lock.withLock { dropOld(Date()); return !pending.isEmpty || !scanOut.isEmpty || !backOut.isEmpty } }

    /// Called when a piece arrives (on any thread).
    func onArrived(_ f: @escaping @Sendable (Piece) -> Void) { lock.withLock { arrivedHandler = f } }

    /// A piece sent for a member's ask, and `code_ask_done` from another
    /// device of the vault (`CodeAsks`).
    func onAsk(piece: @escaping @Sendable (Piece, AskRef) -> Void, done: @escaping @Sendable (JSON) -> Void,
               forwarded: @escaping @Sendable (JSON) -> Void = { _ in }) {
        lock.withLock { askPieceHandler = piece; askDoneHandler = done; askFwdHandler = forwarded }
    }

    /// Every message of this relay that came over a session or link between
    /// two of the owner's devices: `code_piece`, `code_piece_ack` and
    /// `code_ask_done`. False: not one of them. `reply` sends on the
    /// session it came over. `mark`: the vault that session is of, taken
    /// for a message that names none; `peer`: the sender's identity key.
    /// On a session the session's vault wins: a message that names another
    /// vault than its session's is dropped. `assumed`: `mark` is only the
    /// home a connection that named no vault was given to (`takeScanOnly`).
    @discardableResult func handle(_ m: JSON, mark: String? = nil, peer: Data? = nil, assumed: Bool = false,
                                   reply: @escaping @Sendable (JSON) -> Void) -> Bool {
        var m = m
        if let mark, !mark.isEmpty {
            if let own = m["mark"] as? String, !own.isEmpty, own != mark {
                // Of another vault than the session it came on: not taken, and not passed on.
                return Self.relayTypes.contains(m.t)
            }
            m["mark"] = mark
        }
        lock.withLock { noteMark(m, assumed: assumed) }
        switch m.t {
        case "code_piece": received(m, assumed: assumed, reply: reply)
        case "code_piece_ack": acked(m)
        case "code_piece_code": cameBack(m)
        case "code_ask_done": lock.withLock { askDoneHandler }?(m)
        case "code_ask_fwd": lock.withLock { askFwdHandler }?(m)
        // Another device of the owner's shows a code these devices scan.
        case "scan_ask": scanAsked(m, peer: peer)
        case "scan_ask_end": scanEnded(m)
        // A bot's ask for logins answered, or its access ended (SPEC.md 6.33).
        case "login_ask_done", "login_end": LoginAsks.shared.handleOwn(m)
        // An SSH key two devices sign with (SPEC.md 6.31): the same sessions.
        default: return SshAsks.shared.handle(m)
        }
        return true
    }

    /// Every message type `handle` takes.
    static let relayTypes: Set<String> = [
        "code_piece", "code_piece_ack", "code_piece_code", "code_ask_done", "code_ask_fwd", "scan_ask", "scan_ask_end",
        "login_ask_done", "login_end", "ssh_ask", "ssh_signed", "ssh_declined", "ssh_done",
    ]

    /// `m` on every session and link open with another of the owner's
    /// devices: those of the vault `m` is of when it says (or its id is
    /// known to be of one), every one otherwise. Returns whether any took it.
    @discardableResult func broadcast(_ m: JSON) -> Bool {
        let m = stamped(m)
        let open: [Peer] = lock.withLock { noteMark(m); return openPeers(for: m) }
        for s in open { s.send(m) }
        return !open.isEmpty
    }

    /// `code_ask_done` for a member's ask `id`: on every session open now,
    /// and again on each that opens while the ask could still be waiting
    /// somewhere (`CodeAsks.lifetime`), so a device that was in the
    /// background or away closes the ask when Vulti opens there.
    func broadcastDone(_ m: JSON, id: String) {
        let m = stamped(m)
        lock.withLock { askDone[id] = (m, Date()); askFwd[id] = nil }
        broadcast(m)
    }

    /// A member's ask this device took, passed on (`code_ask_fwd`): on
    /// every session open now, and again on each that opens until it is
    /// answered (`broadcastDone`) or runs out, so whichever device of the
    /// owner's is picked up next shows it. `left`: seconds it has left.
    func broadcastAsk(_ m: JSON, id: String) {
        let ok: Bool = lock.withLock {
            guard askDone[id] == nil else { return false }
            noteMark(m)
            askFwd[id] = (m, Date())
            return true
        }
        if ok { broadcast(Self.withLeft(m, at: Date())) }
    }

    /// Member asks passed on from here, by ask id (`broadcastAsk`).
    private var askFwd: [String: (m: JSON, at: Date)] = [:]

    /// `m` with the seconds its ask has left, counted from `at` (when this
    /// device passed it on, with the `left` it had then).
    private static func withLeft(_ m: JSON, at: Date) -> JSON {
        var j = m
        let left = ((m["left"] as? NSNumber)?.doubleValue ?? CodeAsks.lifetime) - Date().timeIntervalSince(at)
        j["left"] = max(0, Int(left))
        return j
    }

    /// `code_ask_done` messages sent from here, by ask id, sent again on
    /// each session that opens (`broadcastDone`).
    private var askDone: [String: (m: JSON, at: Date)] = [:]

    /// Where this device's roster id and the other devices' come from (the
    /// main vault's roster, kept beside it). Without it, a piece sent waits
    /// for any one acknowledgement, and an acknowledgement names no device.
    /// `mark`: the vault asked about; nil: the one in front.
    func useRosters(_ f: (@Sendable (_ mark: String?) -> (me: UInt8, all: Set<UInt8>)?)?) { lock.withLock { rosterProvider = f } }
    /// One vault's roster, whatever the mark (a device with one home; the harness).
    func useRoster(_ f: (@Sendable () -> (me: UInt8, all: Set<UInt8>)?)?) {
        lock.withLock { rosterProvider = f.map { f in { _ in f() } } }
    }

    private func roster(_ mark: String? = nil) -> (me: UInt8, all: Set<UInt8>)? { lock.withLock { rosterProvider }?(mark) }

    /// A session between two of the owner's devices: pieces go over it
    /// while it is open. Returns the token for `unregister`.
    /// `mark`: the vault the session is of.
    func register(_ s: KeptSession, mark: String? = nil) -> UUID {
        register(send: { [weak s] m in s?.send(m) }, isOpen: { [weak s] in s?.isOpen == true }, mark: mark)
    }

    /// The same for any channel between two of the owner's devices (a link
    /// between two unlocked ones).
    func register(send: @escaping @Sendable (JSON) -> Void, isOpen: @escaping @Sendable () -> Bool,
                  mark: String? = nil) -> UUID {
        let id = UUID()
        lock.withLock { sessions[id] = Peer(send: send, isOpen: isOpen, mark: mark) }
        return id
    }

    func unregister(_ id: UUID) { _ = lock.withLock { sessions.removeValue(forKey: id) } }

    /// The session `register` returned `id` for has started: the pieces not
    /// yet acknowledged by every other device go over it.
    func opened(_ id: UUID) {
        let (peer, waiting): (Peer?, [JSON]) = lock.withLock {
            dropOld(Date())
            let done = askDone.values.sorted { $0.at < $1.at }.map(\.m)
            let fwd = askFwd.values.sorted { $0.at < $1.at }.map { Self.withLeft($0.m, at: $0.at) }
            // And this device's own ask to scan its code, while it shows it.
            let scan = scanOut.values.sorted { $0.at < $1.at }.map { Self.withLeft($0.m, at: $0.at) }
            let back = backOut.values.sorted { $0.at < $1.at }.map(\.m)
            return (sessions[id], pending.values.sorted { $0.at < $1.at }.map(\.m) + back + done + fwd + scan)
        }
        guard let peer, peer.isOpen() else { return }
        // Only what is of this session's vault.
        for m in waiting where peer.carries(m["mark"] as? String) { peer.send(m) }
        // And the SSH asks still waiting for a device to answer.
        for m in SshAsks.shared.openAsks() where peer.carries(m["mark"] as? String) { peer.send(m) }
        // And bots' asks for logins answered here, and grants ended, within their time.
        for m in LoginAsks.shared.ownMessages() where peer.carries(m["mark"] as? String) { peer.send(m) }
    }

    /// Under `lock`.
    private func dropOld(_ now: Date) {
        pending = pending.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
        backOut = backOut.filter { now.timeIntervalSince($0.value.at) < Self.backFor }
        backWanted = backWanted.filter { now.timeIntervalSince($0.value) < Self.keepFor }
        backIn = backIn.filter { backWanted[$0.key] != nil }
        bothWanted = bothWanted.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
        bothHere = bothHere.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
        askDone = askDone.filter { now.timeIntervalSince($0.value.at) < CodeAsks.lifetime }
        askFwd = askFwd.filter { v in
            now.timeIntervalSince(v.value.at) < ((v.value.m["left"] as? NSNumber)?.doubleValue ?? CodeAsks.lifetime)
        }
        scanOut = scanOut.filter { now.timeIntervalSince($0.value.at) < Self.scanAskLife }
        scanSeen = scanSeen.filter { now.timeIntervalSince($0.value) < Self.scanAskLife }
        scanDialed = scanDialed.filter { now.timeIntervalSince($0.value.at) < Self.scanAskLife }
        markOf = markOf.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
    }

    // MARK: asks to scan (`scan_ask`, docs/APP-PROTOCOL.md)

    /// An ask from another device of the owner's to scan the code it shows
    /// (`scan_ask`): `what` is unlock, rename, add or export; `by` its name.
    struct ScanAsk: Sendable, Equatable {
        let id: String
        let what: String
        let by: String
        let left: Int
    }
    /// What a scan ask may be for.
    static let scanAskKinds: Set<String> = ["unlock", "rename", "add", "export"]
    /// How long an ask is sent again, and its id remembered where it came.
    static let scanAskLife: TimeInterval = 120
    private var scanAskHandler: (@Sendable (ScanAsk, _ mark: String?, _ peer: Data?) -> Void)?
    private var scanEndHandler: (@Sendable (String) -> Void)?
    /// This device's own asks, open while it shows its code, by id.
    private var scanOut: [String: (m: JSON, at: Date)] = [:]
    /// Ids of asks that came here, when.
    private var scanSeen: [String: Date] = [:]

    /// Called (on any thread) for each new ask to scan, once per id, and for
    /// each `scan_ask_end`.
    /// With the ask: the mark of the vault its code is of (nil: an older
    /// build named none) and the sender's identity key where known, so the
    /// app finds the home (`Homes.home(mark:peer:)`).
    func onScanAsk(_ ask: @escaping @Sendable (ScanAsk) -> Void, end: @escaping @Sendable (String) -> Void) {
        onScanAskOf({ a, _, _ in ask(a) }, end: end)
    }

    func onScanAskOf(_ ask: @escaping @Sendable (ScanAsk, _ mark: String?, _ peer: Data?) -> Void,
                     end: @escaping @Sendable (String) -> Void) {
        lock.withLock { scanAskHandler = ask; scanEndHandler = end }
    }

    /// This device starts showing a code another of the owner's devices
    /// scans: `scan_ask` on every session and link open now, and again, with
    /// the seconds it has left, on each that opens until `endScanAsk` or
    /// `scanAskLife`. Returns the ask's id.
    /// `mark`: the vault the code is of; the ask goes to its devices only.
    @discardableResult func askScan(for what: String, by name: String, mark: String? = nil) -> String {
        let id = UUID().uuidString
        var m: JSON = ["t": "scan_ask", "id": id, "for": what, "by": name, "left": Int(Self.scanAskLife)]
        if let mark { m["mark"] = mark }
        let relay: ScanRelay? = lock.withLock {
            scanOut[id] = (m, Date())
            let r = scanRelays?(mark)
            scanRelayOf[id] = r
            return r
        }
        broadcast(m)
        dialAll(m)
        relay?.start(id) { [weak self] in self?.openScanAsk(id) }
        return id
    }

    /// Ask `id` as it goes out now, with the seconds it has left; nil once
    /// it is ended or has a second or less left.
    private func openScanAsk(_ id: String) -> JSON? {
        lock.withLock {
            dropOld(Date())
            guard let o = scanOut[id] else { return nil }
            let m = Self.withLeft(o.m, at: o.at)
            return ((m["left"] as? NSNumber)?.intValue ?? 0) > 1 ? m : nil
        }
    }

    /// Asks over tailcat too (`ScanRelay`); nil: local only.
    func useScanRelay(_ r: ScanRelay?) { lock.withLock { scanRelays = r.map { r in { _ in r } } } }
    /// The same, by vault: the relay to the devices of the vault with `mark`.
    func useScanRelay(_ f: @escaping @Sendable (_ mark: String?) -> ScanRelay?) { lock.withLock { scanRelays = f } }
    private var scanRelays: (@Sendable (String?) -> ScanRelay?)?
    /// The relay each open ask of this device's goes by.
    private var scanRelayOf: [String: ScanRelay] = [:]

    /// The code is no longer shown (scanned, done, cancelled, failed or
    /// locked): `scan_ask_end` on every session open now; the ask is not
    /// sent again.
    func endScanAsk(_ id: String) {
        let (was, relay): ((m: JSON, at: Date)?, ScanRelay?) = lock.withLock {
            (scanOut.removeValue(forKey: id), scanRelayOf.removeValue(forKey: id))
        }
        guard let was else { return }
        var end: JSON = ["t": "scan_ask_end", "id": id]
        if let mark = was.m["mark"] as? String { end["mark"] = mark }
        broadcast(end)
        dialAll(end)
        relay?.end(id, end)
    }

    /// How a scan-only connection is made (`ScanDial`), and the hosts the
    /// browser sees now (`auto=1`). Without them, asks go only over open
    /// sessions and links.
    func useScanDial(_ dial: (@Sendable (JSON, NWEndpoint) -> Void)?, hosts: (@Sendable () -> [NWEndpoint])?) {
        lock.withLock { scanDial = dial; scanHosts = hosts }
    }
    private var scanDial: (@Sendable (JSON, NWEndpoint) -> Void)?
    private var scanHosts: (@Sendable () -> [NWEndpoint])?
    /// The hosts each message went to by a scan-only connection ("<t> <id>"):
    /// each at most once per message.
    private var scanDialed: [String: (at: Date, hosts: Set<String>)] = [:]

    /// `m` to every host the browser sees now that it has not gone to yet.
    private func dialAll(_ m: JSON) {
        let hosts = lock.withLock { scanHosts }?() ?? []
        for h in hosts { dial(m, h) }
    }

    private func dial(_ m: JSON, _ host: NWEndpoint) {
        guard let id = m["id"] as? String else { return }
        let key = "\(m.t) \(id)", name = "\(host)"
        let d: (@Sendable (JSON, NWEndpoint) -> Void)? = lock.withLock {
            guard let d = scanDial else { return nil }
            var e = scanDialed[key] ?? (at: Date(), hosts: [])
            guard e.hosts.insert(name).inserted else { return nil }
            scanDialed[key] = e
            return d
        }
        d?(m, host)
    }

    /// A host the browser found: each of this device's asks still open goes
    /// to it by a scan-only connection, with the seconds it has left.
    func scanHostAppeared(_ host: NWEndpoint) {
        let open: [JSON] = lock.withLock {
            dropOld(Date())
            return scanOut.values.sorted { $0.at < $1.at }.map { Self.withLeft($0.m, at: $0.at) }
        }
        for m in open where ((m["left"] as? NSNumber)?.intValue ?? 0) > 1 { dial(m, host) }
    }

    /// Message types a scan-only connection may carry, as its first message:
    /// asks to scan, and a piece from an AutoFill code sheet (`ExtensionPiece`).
    static let scanOnlyTypes: Set<String> = ["scan_ask", "scan_ask_end", "code_piece"]

    /// The first message of a scan-only connection, from one of the vault's
    /// own devices: taken as if it came over a session.
    /// `mark`: the vault of the home that took the connection, for a
    /// message that names none; `peer`: the sender's identity key.
    func takeScanOnly(_ m: JSON, mark: String? = nil, peer: Data? = nil) {
        guard Self.scanOnlyTypes.contains(m.t) else { return }
        // It named no vault (an older build): the home is the listener's guess.
        let assumed = (m["mark"] as? String ?? "").isEmpty
        handle(m, mark: mark, peer: peer, assumed: assumed) { _ in }
    }

    /// This device's asks still open (the harness).
    var scanAsksOpen: Int { lock.withLock { dropOld(Date()); return scanOut.count } }

    private func scanAsked(_ m: JSON, peer: Data? = nil) {
        guard let id = m["id"] as? String, !id.isEmpty, id.count <= 64,
              let what = m["for"] as? String, Self.scanAskKinds.contains(what),
              let left = (m["left"] as? NSNumber)?.intValue, left > 1 else { return }
        let by = String((m["by"] as? String ?? "").prefix(64))
        let handler: (@Sendable (ScanAsk, String?, Data?) -> Void)? = lock.withLock {
            dropOld(Date())
            guard scanSeen[id] == nil else { return nil }
            scanSeen[id] = Date()
            return scanAskHandler
        }
        handler?(ScanAsk(id: id, what: what, by: by, left: min(left, Int(Self.scanAskLife))), m["mark"] as? String, peer)
    }

    private func scanEnded(_ m: JSON) {
        guard let id = m["id"] as? String, !id.isEmpty, id.count <= 64 else { return }
        // Its ask may still be on its way by a slower path (a relay dial in
        // flight): once ended, it is not taken.
        let handler: (@Sendable (String) -> Void)? = lock.withLock { scanSeen[id] = Date(); return scanEndHandler }
        handler?(id)
    }

    /// How many sent pieces some device has not yet shown (the harness).
    var unacked: Int { lock.withLock { dropOld(Date()); return pending.count } }

    /// `{"t":"code_piece_ack","id":I,"device":D}`: device D showed piece I
    /// (or set it aside); once every other device has, it is not sent
    /// again. Without `device` (an older app): it is not sent again at all.
    func acked(_ m: JSON) {
        guard let id = m["id"] as? String else { return }
        let device = (m["device"] as? NSNumber)?.intValue
        lock.withLock {
            guard var s = pending[id] else { return }
            guard let device, !s.anyAck else { pending[id] = nil; return }
            s.waiting.remove(device)
            pending[id] = s.waiting.isEmpty ? nil : s
        }
    }

    private func ack(_ id: String) -> JSON {
        var j: JSON = ["t": "code_piece_ack", "id": id]
        let mark = lock.withLock { markOf[id]?.mark }
        if let mark { j["mark"] = mark }
        if let me = roster(mark)?.me { j["device"] = Int(me) }
        return j
    }

    /// After a fill from the browser: the same for what `QuickTier.get` found.
    @discardableResult func send(_ found: [Credential], host: String, mark: String? = nil) -> Bool {
        send(found.map { FoundLogin(site: host, username: $0.username, password: "", totp: $0.totp) }, mark: mark, both: false)
    }

    /// How long a browser Get's pieces wait for the login the user picks
    /// (the extension holds its list as long: background.js HELD_TTL_MS).
    static let holdFor: TimeInterval = 60
    private var held: (host: String, logins: [FoundLogin], at: Date, marks: [String?])?

    /// A browser Get: its pieces wait here, in memory, until the extension
    /// fills one of its logins (`sendHeld`), so a Get on a site with several
    /// logins sends no code until one is picked. A new Get replaces them.
    /// `marks`: the vault each login is of, in step with `found` (a list
    /// from two homes); `mark`: the one vault all are of.
    func hold(_ found: [Credential], host: String, mark: String? = nil, marks: [String?]? = nil) {
        let h = Sites.lookupHost(host) ?? host
        // A login found on one of its alternate sites is named by the site it is saved for.
        hold(found.map { FoundLogin(site: $0.home.isEmpty ? h : $0.home, username: $0.username, password: "", totp: $0.totp) }, host: h,
             mark: mark, marks: marks)
    }

    /// The app's own Get with several logins: the same, until one is opened
    /// from its list (`sendHeld(_:)`).
    func hold(_ found: [FoundLogin], host: String = "", mark: String? = nil, marks: [String?]? = nil) {
        let all: [(FoundLogin, String?)] = found.enumerated().map { i, f in
            (f, (marks.flatMap { i < $0.count ? $0[i] : nil }) ?? mark)
        }.filter { !$0.0.shared && $0.0.totp?.isPiece == true }
        lock.withLock { held = all.isEmpty ? nil : (host, all.map(\.0), Date(), all.map(\.1)) }
    }

    /// A login opened from the app's Get list: its held piece goes out.
    @discardableResult func sendHeld(_ login: FoundLogin) -> Bool {
        let found: (FoundLogin, String?)? = lock.withLock {
            guard let held, Date().timeIntervalSince(held.at) < Self.holdFor,
                  let i = held.logins.firstIndex(where: { $0.site == login.site && $0.username == login.username }) else { return nil }
            return (held.logins[i], held.marks[i])
        }
        guard let found else { return false }
        return send([found.0], mark: found.1)
    }

    /// The extension filled `username` on `host`: that login's held piece
    /// goes to the vault's other devices. Returns whether one was sent.
    @discardableResult func sendHeld(host: String, username: String) -> Bool {
        sendHeldForCode(host: host, username: username) != nil
    }

    /// The same, with the ask to send the code back (the extension fills it
    /// into the page): the piece's id, to ask `backState` with; nil: no
    /// piece was held for that login.
    /// `mark`: the vault the filled login is of, where the held list is of two.
    func sendHeldForCode(host: String, username: String, mark wanted: String? = nil) -> String? {
        let h = Sites.lookupHost(host) ?? host
        let got: (FoundLogin, String?)? = lock.withLock {
            guard let held, held.host == h, Date().timeIntervalSince(held.at) < Self.holdFor,
                  let i = held.logins.indices.first(where: {
                      held.logins[$0].username == username && (wanted == nil || held.marks[$0] == nil || held.marks[$0] == wanted)
                  }) else { return nil }
            return (held.logins[i], held.marks[i])
        }
        guard let login = got?.0, !login.shared, let t = login.totp, t.isPiece else { return nil }
        let id = UUID().uuidString
        _ = post(id: id, host: login.site, username: login.username, totp: t, at: Date(), back: true, mark: got?.1)
        return t.fixed ? nil : id
    }

    /// Sends this device's pieces of the found logins' codes. A whole code
    /// is never sent. Returns whether any session took one.
    /// `mark`: the vault they are of; they go to its devices only. `both`:
    /// the app's own Get shows them, so what is shown there shows here too
    /// (`shownThere`).
    @discardableResult func send(_ found: [FoundLogin], mark: String? = nil, both: Bool = true) -> Bool {
        let pieces = found.filter { !$0.shared && $0.totp?.isPiece == true }.prefix(Self.maxPerGet)
        var any = false
        for f in pieces {
            guard let t = f.totp else { continue }
            if post(id: UUID().uuidString, host: f.site, username: f.username, totp: t, at: Date(), mark: mark, both: both) { any = true }
        }
        return any
    }

    /// Pieces a fill in the AutoFill extension left in the shared container
    /// (`SharedContainer.takeCodesOut`): sent as after a Get here, each
    /// kept for `keepFor` from its fill. Returns whether any session took one.
    @discardableResult func send(_ out: [CodeOut], mark: String? = nil) -> Bool {
        var any = false
        for o in out where o.totp.isPiece {
            if post(id: o.id, host: o.host, username: o.username, totp: o.totp, at: o.at, back: o.back, mark: mark) { any = true }
        }
        return any
    }

    /// A locked owner device's Send code for a member's ask: its piece goes
    /// as for a Get, with `"ask":{"id","member","agent"}`, so another device
    /// of the vault can make the code. Returns whether any session took it.
    @discardableResult func send(_ t: Totp, host: String, username: String, ask: AskRef) -> Bool {
        var a: JSON = ["id": ask.id, "member": ask.member]
        if let agent = ask.agent { a["agent"] = agent }
        // Of the vault the member's ask is of.
        let mark = lock.withLock { markOf[ask.id]?.mark }
        return post(id: UUID().uuidString, host: host, username: username, totp: t, at: Date(), ask: a, mark: mark)
    }

    private func post(id: String, host: String, username: String, totp t: Totp, at: Date, ask: JSON? = nil,
                      back: Bool = false, mark: String? = nil, both: Bool = false) -> Bool {
        guard t.isPiece, Date().timeIntervalSince(at) < Self.keepFor else { return false }
        let others = roster(mark).map { r in Set(r.all.subtracting([r.me]).map(Int.init)) } ?? []
        var m = Self.pieceMessage(id: id, host: host, username: username, totp: t)
        if let mark { m["mark"] = mark }
        if let ask { m["ask"] = ask }
        // A code field waits on this device: the code is wanted back.
        if back, !t.fixed { m["back"] = true }
        // Shown there, it shows here too.
        if both { m["both"] = true }
        let open: [Peer] = lock.withLock {
            dropOld(Date())
            pending[id] = Sent(m: m, at: at, waiting: others, anyAck: others.isEmpty)
            if back, !t.fixed { backWanted[id] = at }
            if both { bothWanted[id] = (t, at, nil) }
            noteMark(m)
            return openPeers(for: m)
        }
        for s in open { s.send(m) }
        lock.withLock { postedHandler }?()
        return !open.isEmpty
    }

    private static func key(_ mark: String?, _ host: String, _ username: String) -> String {
        (mark ?? "") + "\u{0}" + host + "\u{0}" + username
    }

    /// A `code_piece` message.
    static func pieceMessage(id: String, host: String, username: String, totp t: Totp, back: Bool = false) -> JSON {
        var m: JSON = ["t": "code_piece", "id": id, "host": host, "username": username, "totp": json(t)]
        if back, !t.fixed { m["back"] = true }
        return m
    }

    /// An incoming `code_piece`; anything malformed is dropped. It shows
    /// here once (`onArrived`). It is acknowledged only once shown or set
    /// aside here (`shown`), so the device that sent it keeps sending it
    /// until then; `reply` sends on the session it came over.
    func received(_ m: JSON, assumed: Bool = false, reply: @escaping @Sendable (JSON) -> Void) {
        guard let host = m["host"] as? String,
              let username = m["username"] as? String, username.count <= 512,
              let t = Self.totp(m["totp"]) else { return }
        // A card's CVV (SPEC.md 6.24): `host` is the card's title, not a site.
        let title = host.trimmingCharacters(in: .whitespaces)
        guard let h = t.fixed ? (title.isEmpty || title.count > 256 ? nil : title) : Sites.lookupHost(host) else { return }
        // For a member's ask: its id, the member's name, the agent's.
        var ask: AskRef?
        if let a = m["ask"] {
            guard let o = a as? JSON, let aid = o["id"] as? String, (1...64).contains(aid.count),
                  let member = DeviceNames.clean(o["member"] as? String) else { return }
            ask = AskRef(id: aid, member: member, agent: DeviceNames.clean(o["agent"] as? String))
        }
        let wireId = (m["id"] as? String).flatMap { (1...64).contains($0.count) ? $0 : nil }
        let mark = (m["mark"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        if let id = wireId {
            let now = Date()
            let wantsBoth = ask == nil && (m["both"] as? NSNumber)?.boolValue == true
            // `again`: seen before, and nothing new about it. `answer`: what Show code here already sent for it.
            let (before, again, answer): ((at: Date, shown: Bool, mark: String?, assumed: Bool)?, Bool, JSON?) = lock.withLock {
                seen = seen.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
                here = here.mapValues { $0.filter { seen[$0] != nil } }.filter { !$0.value.isEmpty }
                let b = seen[id]
                guard let b else {
                    seen[id] = (now, false, mark, assumed)
                    here[Self.key(mark, h, username), default: []].insert(id)
                    if wantsBoth { bothHere[id] = (t, now, reply, nil) }
                    return (nil, false, nil)
                }
                // Come again (its session was cut): answered over this one from now on.
                if wantsBoth { bothHere[id]?.reply = reply }
                let answer = wantsBoth ? bothHere[id]?.answer : nil
                // It came first by a connection that named no vault and was
                // given to a home by guess; now it says which vault it is of:
                // it is that vault's, and shows again as such.
                if b.assumed, !assumed, let mark, b.mark != mark {
                    seen[id] = (b.at, false, mark, false)
                    here = here.mapValues { $0.subtracting([id]) }.filter { !$0.value.isEmpty }
                    here[Self.key(mark, h, username), default: []].insert(id)
                    return (b, false, answer)
                }
                return (b, true, answer)
            }
            if let answer { reply(stamped(answer)) }
            if again {
                if before?.shown == true { reply(ack(id)) }
                return
            }
        }
        var p = Piece(host: h, username: username, totp: t, at: Date(), wireId: wireId)
        p.mark = mark
        p.back = wireId != nil && !t.fixed && (m["back"] as? NSNumber)?.boolValue == true
        if let ask {
            // Of the ask's own host: the site may have the same username on another subdomain.
            p.host = Sites.clean(host)
            lock.withLock { askPieceHandler }?(p, ask)
            return
        }
        lock.withLock { arrivedHandler }?(p)
    }

    /// The piece with wire id `id` was used or set aside here (a member's
    /// ask answered): acknowledged as `shown` does, that piece only.
    func settled(_ id: String) {
        let (known, open): (Bool, [Peer]) = lock.withLock {
            guard let s = seen[id] else { return (false, []) }
            seen[id] = (s.at, true, s.mark, s.assumed)
            here = here.mapValues { $0.subtracting([id]) }.filter { !$0.value.isEmpty }
            return (true, sessions.values.filter { $0.isOpen() })
        }
        guard known else { return }
        let a = ack(id)
        for s in open where s.carries(a["mark"] as? String) { s.send(a) }
    }

    /// "<site> 2FA" for `host` (as `Piece.host`) and `username` was shown
    /// here, or set aside (Done, dismissed, replaced by another login's):
    /// each device that sent a piece of it hears so now, on every session
    /// and link open, and again if it sends the piece once more.
    /// `mark`: the vault the shown piece was of. The same site and
    /// username in the device's other vault is another login: its piece is
    /// not shown by this, and is not acknowledged. nil (the piece named no
    /// vault): every piece that arrived for that site and username.
    func shown(host: String, username: String, mark: String? = nil) {
        let (ids, open): ([String], [Peer]) = lock.withLock {
            var ids = Set<String>()
            if let mark, !mark.isEmpty {
                ids = here.removeValue(forKey: Self.key(mark, host, username)) ?? []
            } else {
                let end = "\u{0}" + host + "\u{0}" + username
                for k in here.keys where k.hasSuffix(end) { ids.formUnion(here.removeValue(forKey: k) ?? []) }
            }
            for id in ids { if let s = seen[id] { seen[id] = (s.at, true, s.mark, s.assumed) } }
            return (Array(ids), sessions.values.filter { $0.isOpen() })
        }
        for id in ids {
            let a = ack(id)
            for s in open where s.carries(a["mark"] as? String) { s.send(a) }
        }
    }

    static func json(_ t: Totp) -> JSON { TotpWire.json(t) }

    static func totp(_ v: Any?) -> Totp? { TotpWire.totp(v) }
}
