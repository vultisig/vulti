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
        try conn.send(["t": "offer", "qr": qr])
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
        let ch = SecureChannel(conn: conn, session: done.session, peerName: "auto")
        try conn.send(["t": "finish", "finish": Wire.b64(done.finishMessage)])
        return ch
    }
}

// MARK: - files beside the main vault

/// What automatic sync keeps beside the main vault (iPhone and Mac: in the
/// App Group container, so the AutoFill extensions' Get applies it too):
///
///   roster.json   {"v":1,"device":N,"roster":{"1":"<b64>",...},"tcs":{"1":"<tailcat address>",...}}
///                 public keys, and the other devices' tailcat addresses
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
    func saveRoster(device: UInt8, roster: [UInt8: Data], tcs: [UInt8: String] = [:], seen: Bool = false) throws {
        // Addresses learned while locked (`rememberTailcat`) that the vault
        // has not heard of stay, while the device keeps its key.
        var kept: [UInt8: String] = [:]
        if let old = mainRoster(), old.device == device {
            kept = old.tcs.filter { old.roster[$0.key] == roster[$0.key] }
        }
        let all = kept.merging(tcs.filter { $0.key != device && roster[$0.key] != nil }) { _, new in new }
        var j: JSON = ["v": 1, "device": Int(device), "roster": Wire.idMap(roster)]
        if !all.isEmpty { j["tcs"] = Tailcat.wire(all) }
        if seen {
            j["seen"] = Int(VaultOps.now())
        } else if let old = rosterJSON() {
            for k in ["seen", "mine", "news"] { if let v = old[k] { j[k] = v } }
        }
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

    /// A locked save for the main vault: the id its entry will have, so an
    /// unlocked device does not count it among the changes from the other
    /// devices (SPEC.md 6.26). At most 256, newest last.
    func noteMine(_ id: String) {
        guard var j = rosterJSON(), j["seen"] != nil else { return }
        var mine = ((j["mine"] as? [Any]) ?? []).compactMap { $0 as? String }.filter { $0 != id }
        mine.append(id)
        j["mine"] = Array(mine.suffix(256))
        writeRosterJSON(j)
    }

    /// For `device_hello` (SPEC.md 6.26): when this device last saved the
    /// main vault, and the ids of its locked saves since. Nil: not known.
    func seenAndMine() -> (seen: UInt64, mine: [String])? {
        guard let j = rosterJSON(), let seen = (j["seen"] as? NSNumber)?.uint64Value, seen > 0 else { return nil }
        return (seen, ((j["mine"] as? [Any]) ?? []).compactMap { $0 as? String })
    }

    /// An unlocked device's count of changes since `seenAndMine`, for the locked home.
    func saveNews(_ count: Int) {
        guard var j = rosterJSON(), (j["news"] as? NSNumber)?.intValue != count else { return }
        j["news"] = count
        writeRosterJSON(j)
    }

    /// "2 changes from your other devices"; 0: none or not known.
    var news: Int { max(0, (rosterJSON()?["news"] as? NSNumber)?.intValue ?? 0) }

    /// "1 change from your other devices", "2 changes from your other devices" (SPEC.md 6.26).
    static func newsLabel(_ count: Int) -> String {
        count == 1 ? "1 change from your other devices" : "\(count) changes from your other devices"
    }

    /// The main vault's device id, roster and the other devices' tailcat
    /// addresses, as last saved.
    func mainRoster() -> (device: UInt8, roster: [UInt8: Data], tcs: [UInt8: String])? {
        guard let d = try? Data(contentsOf: rosterURL), let j = try? Wire.parse(d),
              (j["v"] as? NSNumber)?.intValue == 1, let device = try? j.deviceId("device"),
              let roster = try? Wire.parseIdMap(j["roster"], field: "roster"), roster[device] != nil else { return nil }
        return (device, roster, Tailcat.addresses(j["tcs"]).filter { $0.key != device && roster[$0.key] != nil })
    }

    /// A locked device learned device `id`'s tailcat address (automatic
    /// sync): kept beside the roster, for the next dial and the next unlock.
    func rememberTailcat(_ tc: String?, for id: UInt8) {
        guard let tc = Tailcat.address(tc), let r = mainRoster(), id != r.device, r.roster[id] != nil, r.tcs[id] != tc else { return }
        var all = r.tcs
        all[id] = tc
        do { try saveRoster(device: r.device, roster: r.roster, tcs: all) } catch { Log.net("auto: tcs: \(error)") }
    }

    /// The main vault's mark, or nil without a main vault.
    var mainMark: String? { vaultBytes().map(ShareOps.mark) }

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
        for u in [rosterURL, devicePackageURL, deviceSyncURL, peersURL] { try? FileManager.default.removeItem(at: u) }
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
        for (f, _) in files {
            guard out.count < limit, let d = try? Data(contentsOf: f), d.count > prefix.count,
                  d.prefix(prefix.count) == prefix, d.count - prefix.count <= ShareOps.maxSave else { continue }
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

// MARK: - the next Get opens what arrived

/// A device package (owner device) or share package (member) waiting
/// beside the main vault is opened by the next Get or Fill, under that
/// Get's own approval, and rebuilds the quick store before the lookup.
struct PendingPackages: Sendable {
    let main: SharedContainer
    /// This device's quick key, public half.
    let ownKey: @Sendable () throws -> Data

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
                PasskeyList.replace(with: p.entries)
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
        let member = main.member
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
                try MemberOps.commit(a, member: member)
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
                if now.timeIntervalSince(self.channel.lastSent) >= self.timing.ping { self.send(["t": "ping"]) }
            }
        }
        lock.withLock { tasks = [reader, timers] }
    }

    func send(_ m: JSON) {
        guard isOpen else { return }
        do { try channel.send(m) } catch { finish(bye: false) }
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
        guard cb != nil || !all.isEmpty else { return }
        if bye { try? channel.send(["t": "bye"]) }
        channel.closeSoon()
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

// MARK: - host

/// The automatic-sync host of one unlocked vault (docs/APP-PROTOCOL.md
/// "Who advertises, who connects"). Runs from unlock to lock.
final class AutoSyncHost: SyncHosting, @unchecked Sendable {
    let device: UnlockedDevice
    let identity: IdentityKeyProvider
    /// "Shared by" on share packages.
    let from: String
    let timing: Link.Timing
    private let listener: NWListener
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
    var serviceName: String? { listener.service?.name }

    /// `advertise` false: no Bonjour (the harness, on loopback).
    init(device: UnlockedDevice, identity: IdentityKeyProvider, from: String, advertise: Bool = true,
         loopbackOnly: Bool = false, timing: Link.Timing = Link.Timing(),
         tailcat: TailcatNode? = TailcatNode.shared) throws {
        self.device = device
        self.tailcat = tailcat
        self.identity = identity
        self.from = from
        self.timing = timing
        listener = try AutoSync.listener(advertise: advertise, loopbackOnly: loopbackOnly)
    }

    /// Starts listening; returns the port.
    func start() async throws -> UInt16 {
        let ready = OneShot<UInt16>()
        listener.stateUpdateHandler = { [listener] state in
            switch state {
            case .ready: ready.resolve(listener.port?.rawValue ?? 0)
            case .failed(let e): Log.net("auto: listener failed: \(e)"); ready.fail(e)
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
        tailcat?.stopHosting(sync: self)
        listener.cancel()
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
            let hello = try await withTimeout(15) { try await ch.next("sync_hello") }
            let stored = device.session.stored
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
                device.rememberTailcat(hello["tc"] as? String, for: id)
                var mine: JSON = [:]
                if let tc = tailcat?.address { mine["tc"] = tc }
                if hello["unlocked"] as? Bool == true {
                    // Already linked (an unlock, or the other side connected first).
                    guard !device.isLinked(to: id) else { ch.closeSoon(); return }
                    device.attachLink(channel: ch, peerId: id, peerName: device.name(of: id), timing: timing, first: mine)
                } else {
                    try await serveDevice(ch, id, first: mine)
                }
            } else if ShareOps.state(device.state.contents).members.contains(where: { $0.kind == "phone" && $0.identity == peer }) {
                try await serveMember(ch, peer)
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

    // MARK: a locked device of the vault

    private func serveDevice(_ ch: SecureChannel, _ id: UInt8, first extra: JSON = [:]) async throws {
        let dh = try await withTimeout(15) { try await ch.next("device_hello") }
        let key = try dh.bytes("key")
        guard ShareOps.isDeviceKey(key) else { throw ProtocolError.malformed("bad key in device_hello") }
        let held = min((dh["seq"] as? NSNumber)?.uint64Value ?? 0, VaultOps.now() + 3600)
        // When it last saved the vault, and its own saves since: what is new to it is counted (SPEC.md 6.26).
        let seenAt = (dh["seen"] as? NSNumber)?.uint64Value
        let mine = Array(((dh["mine"] as? [Any]) ?? []).compactMap { $0 as? String }.prefix(256))
        // 2. Its locked saves join the log, as at an unlock.
        let items = ((dh["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves)
            .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
        // A save already in the vault, or retired there, changes nothing
        // (`VaultLog.add` never fails): the others still count.
        try await device.takeInInbox(items)
        let session = KeptSession(channel: ch, timing: timing)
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
        /// 3. A package, or `device_same` when it would hold what the
        /// device has.
        let push: @Sendable (_ first: Bool) -> Void = { [weak self] first in
            guard let self, session.isOpen else { return }
            // The logins in the vault's Recent order, those in Recent marked,
            // so the device's locked Get lists them as this one's does.
            let used = device.recentUses()
            let now = PackageContents(entries: EntryList.byRecent(device.state.contents.entries, used: used),
                                      recent: used.keys.sorted())
            let entries = now.entries
            // How many changes the guest has not seen, beside the package, in the session only.
            var news: JSON = [:]
            if let seenAt { news["news"] = Int(changedSince(entries: device.state.contents.entries, seen: seenAt, mine: mine)) }
            if !first, sent.value == now { return }
            let last = self.lock.withLock { self.lastSent[id] }
            if first, let last, last.seq == held, last.contents == now {
                sent.value = now
                send(["t": "device_same"].merging(news) { a, _ in a })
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
                send(["t": "device_package", "package": Wire.b64(sealed)].merging(news) { a, _ in a })
            } catch {
                Log.net("auto: device package: \(error)")
                session.close()
            }
        }
        let coalesce = Coalescer { push(false) }
        let watch = device.watch { _ in coalesce.trigger() }
        let codes = CodePieces.shared.register(session)
        session.start(handle: { [weak self] m in
            if m.t == "code_piece" { CodePieces.shared.received(m) { session.send($0) }; return true }
            if m.t == "code_piece_ack" { CodePieces.shared.acked(m); return true }
            if await pieces.handle(m) { return true }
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
        pieces.want(Array(await vault.missing))
        push(true)
        CodePieces.shared.opened(codes)
    }

    // MARK: a phone member

    private func serveMember(_ ch: SecureChannel, _ peer: Data) async throws {
        let sh = try await withTimeout(15) { try await ch.next("share_hello") }
        let memberId = sh["member"] as? String ?? ""
        let key = (try? sh.bytes("key")) ?? Data()
        let state = ShareOps.state(device.state.contents)
        // No question here: anything but a current member gets share_removed.
        guard !memberId.isEmpty, let member = state.members.first(where: { $0.id == memberId }),
              member.identity == peer, member.key == key else {
            try? ch.send(["t": "share_removed"])
            ch.closeSoon()
            return
        }
        let saves = ((sh["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves)
            .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
        try await device.takeIn(saves)
        let held = min((sh["seq"] as? NSNumber)?.uint64Value ?? 0, VaultOps.now() + 3600)
        let session = KeptSession(channel: ch, timing: timing)
        guard let token = keep(session) else { ch.close(); return }
        let device = self.device, from = self.from
        /// Digests and versions of the packages sent and not yet answered, oldest first.
        let waiting = Box<[(digest: String, version: UInt64)]>()
        waiting.value = []
        let lastDigest = Box<String>()
        let push: @Sendable () async -> Void = {
            guard session.isOpen else { return }
            let contents = device.state.contents
            guard let m = ShareOps.state(contents).members.first(where: { $0.id == memberId }),
                  m.identity == peer, m.key == key else {
                // Removed while connected.
                session.send(["t": "share_removed"])
                session.close()
                return
            }
            let digest = ShareOps.digest(contents)
            if lastDigest.value == digest { return }
            do {
                let sealed = try await device.session.sealShare(for: m, from: from, after: held)
                lastDigest.value = sealed.digest
                waiting.value = (waiting.value ?? []) + [(sealed.digest, sealed.version)]
                session.send(["t": "share_package", "package": Wire.b64(sealed.bytes),
                              "version": sealed.version, "seq": sealed.seq])
            } catch {
                Log.net("auto: share package: \(error)")
                session.close()
            }
        }
        let coalesce = Coalescer(push)
        let watch = device.watch { _ in coalesce.trigger() }
        session.start(handle: { [weak self] m in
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
    /// The device's blob store: a locked device answers `blob_want` from it
    /// and keeps the blobs of the copies it carries there.
    var blobs: BlobStore? = nil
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
    private var closed = false

    init(timing: Link.Timing = Link.Timing(), yield: TimeInterval = 3,
         context: @escaping @Sendable () -> AutoSyncContext?,
         events: @escaping @Sendable (Event) -> Void) {
        self.timing = timing
        self.yield = yield
        self.context = context
        self.events = events
    }

    /// Ends every session (`bye`): the app went to the background, or the
    /// device locked or unlocked (it connects again in its new role).
    func closeAll() {
        let all: [KeptSession] = lock.withLock { defer { sessions = [:]; hostOf = [:] }; return Array(sessions.values) }
        all.forEach { $0.close() }
    }

    var openSessions: Int { lock.withLock { sessions.count } }

    /// A session with the host whose identity key is `identity` is open.
    func isConnected(to identity: Data) -> Bool {
        lock.withLock { hostOf.contains { $0.value == identity && sessions[$0.key]?.isOpen == true } }
    }

    /// Seconds before a guest tries a host again (see `connect`).
    static let retryShort: UInt64 = 5
    static let retryRefused: UInt64 = 30

    /// One host seen: connect, open the session, and keep it if it stays
    /// open. Nothing is shown for a failure. Returns the seconds to wait
    /// before trying again, or nil for not again: 5 when this device shows a
    /// QR or the host closed before its offer (busy with a QR session of its
    /// own); 30 when the host refused the handshake (an owner device that has
    /// not yet learned of this membership, until a sync brings it).
    @discardableResult
    func connect(_ endpoint: NWEndpoint) async -> UInt64? {
        guard context() != nil else { return Self.retryShort }
        return await run(FramedConnection(endpoint: endpoint))
    }

    /// The same over tailcat: dials the sync port at `address`
    /// (docs/APP-PROTOCOL.md "Over tailcat", "Automatic sync").
    @discardableResult
    func connect(tailcat address: String, node: TailcatNode) async -> UInt64? {
        guard context() != nil else { return Self.retryShort }
        guard let conn = try? await node.dial(address, port: Tailcat.syncPort) else { return Self.retryShort }
        return await run(conn)
    }

    private func run(_ conn: FramedConnection) async -> UInt64? {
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
                conn.close()
                return nil
            }
            let me = try ctx.identity.publicKey()
            let own = ctx.main.mainRoster()
            let membership = ctx.main.member.membership()
            let ownPeers = own.map { $0.roster.sorted { $0.key < $1.key }.map(\.value).filter { $0 != me } } ?? []
            let memberPeers = membership.map { $0.roster.sorted { $0.key < $1.key }.map(\.value) } ?? []
            // Always pinned: the main vault's other devices, the owner's devices.
            let pinned = ownPeers + memberPeers.filter { !ownPeers.contains($0) }
            guard !pinned.isEmpty, pinned.contains(info.identity) else {
                Log.net("auto: not one of this device's hosts")
                conn.close()
                return nil
            }
            let responder = try SessionResponder(qr: qr, identity: ctx.identity, allowedPeers: pinned)
            try conn.send(["t": "hello", "sid": Wire.hex(info.sessionId), "response": Wire.b64(responder.response())])
            let reply = try await withTimeout(15) { try await conn.receive() }
            guard reply.t == "finish" else {
                Log.net("auto: host refused: \(reply["reason"] as? String ?? reply.t)")
                conn.close()
                return Self.retryRefused
            }
            let ch = SecureChannel(conn: conn, session: try responder.complete(finishMessage: try reply.bytes("finish")),
                                   peerName: "auto")
            let host = ch.session.peerIdentity()
            // Already in a session with that device by the other way: one per pair.
            if isConnected(to: host) { ch.close(); return nil }
            if let own, ownPeers.contains(host), let hostId = own.roster.id(of: host) {
                try await asOwner(ch, ctx, device: own.device, host: hostId)
            } else if let membership, memberPeers.contains(host) {
                try await asMember(ch, ctx, membership)
            } else {
                ch.close()
            }
        } catch {
            Log.net("auto: \(error)")
            conn.close()
        }
        return nil
    }

    /// Nil: a session with `host` is open already (the other way got there first).
    private func keep(_ s: KeptSession, host: Data) -> UUID? {
        let id = UUID()
        return lock.withLock {
            if hostOf.contains(where: { $0.value == host && sessions[$0.key]?.isOpen == true }) { return nil }
            sessions[id] = s
            hostOf[id] = host
            return id
        }
    }

    private func drop(_ id: UUID) { lock.withLock { sessions[id] = nil; hostOf[id] = nil } }

    private func asOwner(_ ch: SecureChannel, _ ctx: AutoSyncContext, device me: UInt8, host: UInt8) async throws {
        guard let mark = ctx.main.mainMark else { ch.close(); return }
        if let unlocked = ctx.unlocked {
            // Two unlocked devices: the lower id connects at once, the higher
            // one after a wait and only if no link between them exists by then.
            guard !unlocked.isLinked(to: host) else { ch.close(); return }
            if me > host {
                try? await Task.sleep(nanoseconds: UInt64(yield * 1_000_000_000))
                guard !unlocked.isLinked(to: host) else { ch.close(); return }
            }
            var hello: JSON = ["t": "sync_hello", "mark": mark, "device": Int(me), "unlocked": true, "member": ""]
            if let tc = ctx.tailcat { hello["tc"] = tc }
            try ch.send(hello)
            let first = try await withTimeout(15) { try await ch.next { _ in true } }
            if first.t == "sync_none" { ch.closeSoon(); events(.synced); return }
            unlocked.rememberTailcat(first["tc"] as? String, for: host)
            ch.mailbox.putBack(first)
            unlocked.attachLink(channel: ch, peerId: host, peerName: unlocked.name(of: host), timing: timing)
            events(.linked)
            return
        }
        let main = ctx.main
        // Two locked devices both host: the lower id connects at once, the
        // higher one after a wait and only if no session exists by then.
        if let hosted = ctx.lockedSession {
            if hosted(host) || isConnected(to: ch.session.peerIdentity()) { ch.close(); return }
            if me > host {
                try? await Task.sleep(nanoseconds: UInt64(yield * 1_000_000_000))
                if hosted(host) || isConnected(to: ch.session.peerIdentity()) { ch.close(); return }
            }
        }
        main.dropDone()
        let items = main.inboxEntries()
        let done = main.doneList()
        let session = KeptSession(channel: ch, timing: timing)
        guard let token = keep(session, host: ch.session.peerIdentity()) else { ch.close(); return }
        let events = self.events
        let sync = LockedInboxSync(session: session, main: main, blobs: ctx.blobs, noteKey: ctx.ownKey, name: ctx.name,
                                   timing: timing, changed: { events(.inbox) })
        sync.sent(items, done: done)
        var hello: JSON = ["t": "sync_hello", "mark": mark, "device": Int(me), "unlocked": false, "member": ""]
        if let tc = ctx.tailcat { hello["tc"] = tc }
        var dh = main.inboxFields(items, done: done, ownKey: ctx.ownKey)
        dh["t"] = "device_hello"
        dh["key"] = Wire.b64(ctx.ownKey)
        dh["seq"] = main.usedDeviceSeq
        dh["name"] = ctx.name
        if let s = main.seenAndMine() { dh["seen"] = Int(s.seen); dh["mine"] = s.mine }
        do {
            try ch.send(hello)
            try ch.send(dh)
        } catch {
            drop(token)
            throw error
        }
        let delivered = Box<Bool>()
        let polling = Box<Bool>()
        let poll = ctx.pollInterval
        let codes = CodePieces.shared.register(session)
        session.start(handle: { m in
            switch m.t {
            case "code_piece":
                CodePieces.shared.received(m) { session.send($0) }
                return true
            case "code_piece_ack":
                CodePieces.shared.acked(m)
                return true
            case "sync_none":
                events(.synced)
                return false
            case "inbox":
                // A locked host: its tailcat address comes with its inbox.
                if polling.value != true {
                    polling.value = true
                    main.rememberTailcat(m["tc"] as? String, for: host)
                    sync.poll(every: poll)
                }
                _ = await sync.handle(m)
                events(.synced)
                return true
            case "blob_want", "blob", "blob_none":
                return await sync.handle(m)
            case "device_package", "device_same":
                // The host's tailcat address comes with its first answer.
                main.rememberTailcat(m["tc"] as? String, for: host)
                // H took the saves before it answered (its own and the
                // copies carried here): they are in the vault now.
                if delivered.value != true {
                    delivered.value = true
                    main.removeItems(items.map(\.url))
                    main.addDone(items.map(\.hash))
                }
                if m.t == "device_package" {
                    guard let sealed = try? m.bytes("package"),
                          (try? main.storeDevicePackage(sealed)) != nil else { return false }
                }
                // What the other devices changed that this one has not seen (SPEC.md 6.26).
                if let n = (m["news"] as? NSNumber)?.intValue { main.saveNews(min(max(n, 0), 1_000_000)) }
                session.send(["t": "device_done"])
                events(.synced)
                return true
            default:
                return true
            }
        }, end: { [weak self] in
            CodePieces.shared.unregister(codes)
            sync.stop()
            self?.drop(token)
        })
        CodePieces.shared.opened(codes)
    }

    private func asMember(_ ch: SecureChannel, _ ctx: AutoSyncContext, _ m: Membership) async throws {
        let member = ctx.main.member
        let queued = member.queuedSaves()
        try ch.send(["t": "sync_hello", "mark": m.mark, "device": 0, "unlocked": false, "member": m.member])
        try ch.send(["t": "share_hello", "name": ctx.name, "key": Wire.b64(m.key), "member": m.member, "mark": m.mark,
                     "seq": m.seq, "saves": queued.map { Wire.b64($0.save) }])
        let session = KeptSession(channel: ch, timing: timing)
        guard let token = keep(session, host: ch.session.peerIdentity()) else { ch.close(); return }
        let delivered = Box<Bool>()
        let events = self.events
        session.start(handle: { msg in
            switch msg.t {
            case "sync_none":
                member.noteUpdated()
                events(.updated)
                return false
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
                session.send(["t": "share_done"])
                member.noteUpdated()
                events(.updated)
                return true
            case "share_removed":
                member.leave()
                events(.removed)
                return false
            case "share_denied":
                return false
            default:
                return true
            }
        }, end: { [weak self] in self?.drop(token) })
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

    func start() {
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            var now: [String: NWEndpoint] = [:]
            for r in results {
                guard case .bonjour(let txt) = r.metadata, txt[AutoSync.txtKey] == "1" else { continue }
                now["\(r.endpoint)"] = r.endpoint
            }
            let new: [NWEndpoint] = self.lock.withLock {
                // Gone from the list: the next appearance connects again.
                self.seen = self.seen.intersection(now.keys)
                let fresh = now.filter { !self.seen.contains($0.key) }
                self.seen.formUnion(fresh.keys)
                return Array(fresh.values)
            }
            new.forEach(self.found)
        }
        browser.stateUpdateHandler = { s in Log.net("auto browser \(s)") }
        browser.start(queue: DispatchQueue(label: "vulti.autobrowse"))
    }

    func stop() { browser.cancel() }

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
final class AutoSyncDialer: @unchecked Sendable {
    let node: TailcatNode
    let guest: AutoSyncGuest
    let main: SharedContainer
    let interval: TimeInterval
    /// This device already has a link or session with device `id` (as a host, or linked).
    private let connected: @Sendable (_ id: UInt8) -> Bool
    private let lock = NSLock()
    private var loop: Task<Void, Never>?
    private var dialing: Set<UInt8> = []

    /// The local network's head start before the first round.
    let after: TimeInterval

    init(node: TailcatNode, guest: AutoSyncGuest, main: SharedContainer, interval: TimeInterval = Tailcat.syncInterval,
         after: TimeInterval = Tailcat.headStart,
         connected: @escaping @Sendable (_ id: UInt8) -> Bool = { _ in false }) {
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
    }

    /// One round: a dial for each device with an address and no session.
    func round() {
        guard let r = main.mainRoster(), !node.disabled else { return }
        for (id, tc) in r.tcs.sorted(by: { $0.key < $1.key }) {
            guard let identity = r.roster[id], id != r.device, !connected(id), !guest.isConnected(to: identity) else { continue }
            let claimed: Bool = lock.withLock { dialing.insert(id).inserted }
            guard claimed else { continue }
            Task.detached { [weak self] in
                guard let self else { return }
                await self.guest.connect(tailcat: tc, node: self.node)
                _ = self.lock.withLock { self.dialing.remove(id) }
            }
        }
    }
}

// MARK: codes need two devices (SPEC.md 6.23)

extension Totp {
    /// This device's piece of a code (`piece` = its device id): alone it
    /// gives no code; "Show code" joins it with another device's.
    var isPiece: Bool { piece != 0 }
}

/// After a Get on one device, its piece of each code goes to the vault's
/// other devices it has an automatic-sync session with (`code_piece`;
/// docs/APP-PROTOCOL.md). The other device shows "site · username · 2FA";
/// "Show code" there joins its own piece with this one. A piece arrived is
/// kept in memory only, for two minutes.
final class CodePieces: @unchecked Sendable {
    static let shared = CodePieces()
    static let keepFor: TimeInterval = 120
    /// Pieces sent per Get.
    static let maxPerGet = 3

    struct Piece: Sendable, Identifiable {
        let id = UUID()
        let host: String
        let username: String
        let totp: Totp
        let at: Date
    }

    private let lock = NSLock()
    private struct Peer {
        let send: @Sendable (JSON) -> Void
        let isOpen: @Sendable () -> Bool
    }
    private var sessions: [UUID: Peer] = [:]
    private var arrivedHandler: (@Sendable (Piece) -> Void)?
    /// Pieces sent and not yet acknowledged (`code_piece_ack`), by id: sent
    /// again on each session that opens within `keepFor` of the Get, so a
    /// device that was locked or closed gets the code when Vulti opens there.
    private var pending: [String: (m: JSON, at: Date)] = [:]
    /// Ids of pieces that arrived here (`keepFor`): one sent again shows no
    /// second ask, only another acknowledgement.
    private var seen: [String: Date] = [:]

    /// Called when a piece arrives (on any thread).
    func onArrived(_ f: @escaping @Sendable (Piece) -> Void) { lock.withLock { arrivedHandler = f } }

    /// A session between two of the owner's devices: pieces go over it
    /// while it is open. Returns the token for `unregister`.
    func register(_ s: KeptSession) -> UUID {
        register(send: { [weak s] m in s?.send(m) }, isOpen: { [weak s] in s?.isOpen == true })
    }

    /// The same for any channel between two of the owner's devices (a link
    /// between two unlocked ones).
    func register(send: @escaping @Sendable (JSON) -> Void, isOpen: @escaping @Sendable () -> Bool) -> UUID {
        let id = UUID()
        lock.withLock { sessions[id] = Peer(send: send, isOpen: isOpen) }
        return id
    }

    func unregister(_ id: UUID) { _ = lock.withLock { sessions.removeValue(forKey: id) } }

    /// The session `register` returned `id` for has started: the pieces not
    /// yet acknowledged go over it.
    func opened(_ id: UUID) {
        let (peer, waiting): (Peer?, [JSON]) = lock.withLock {
            let now = Date()
            pending = pending.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
            return (sessions[id], pending.values.sorted { $0.at < $1.at }.map(\.m))
        }
        guard let peer, peer.isOpen() else { return }
        for m in waiting { peer.send(m) }
    }

    /// `{"t":"code_piece_ack","id":I}`: a device got piece I; it is not sent again.
    func acked(_ m: JSON) {
        guard let id = m["id"] as? String else { return }
        _ = lock.withLock { pending.removeValue(forKey: id) }
    }

    /// After a fill from the browser: the same for what `QuickTier.get` found.
    @discardableResult func send(_ found: [Credential], host: String) -> Bool {
        send(found.map { FoundLogin(site: host, username: $0.username, password: "", totp: $0.totp) })
    }

    /// How long a browser Get's pieces wait for the login the user picks
    /// (the extension holds its list as long: background.js HELD_TTL_MS).
    static let holdFor: TimeInterval = 60
    private var held: (host: String, logins: [FoundLogin], at: Date)?

    /// A browser Get: its pieces wait here, in memory, until the extension
    /// fills one of its logins (`sendHeld`), so a Get on a site with several
    /// logins sends no code until one is picked. A new Get replaces them.
    func hold(_ found: [Credential], host: String) {
        let h = Sites.lookupHost(host) ?? host
        hold(found.map { FoundLogin(site: h, username: $0.username, password: "", totp: $0.totp) }, host: h)
    }

    /// The app's own Get with several logins: the same, until one is opened
    /// from its list (`sendHeld(_:)`).
    func hold(_ found: [FoundLogin], host: String = "") {
        let logins = found.filter { !$0.shared && $0.totp?.isPiece == true }
        lock.withLock { held = logins.isEmpty ? nil : (host, logins, Date()) }
    }

    /// A login opened from the app's Get list: its held piece goes out.
    @discardableResult func sendHeld(_ login: FoundLogin) -> Bool {
        let found: FoundLogin? = lock.withLock {
            guard let held, Date().timeIntervalSince(held.at) < Self.holdFor else { return nil }
            return held.logins.first { $0.site == login.site && $0.username == login.username }
        }
        guard let found else { return false }
        return send([found])
    }

    /// The extension filled `username` on `host`: that login's held piece
    /// goes to the vault's other devices. Returns whether one was sent.
    @discardableResult func sendHeld(host: String, username: String) -> Bool {
        let h = Sites.lookupHost(host) ?? host
        let login: FoundLogin? = lock.withLock {
            guard let held, held.host == h, Date().timeIntervalSince(held.at) < Self.holdFor else { return nil }
            return held.logins.first { $0.username == username }
        }
        guard let login else { return false }
        return send([login])
    }

    /// Sends this device's pieces of the found logins' codes. A whole code
    /// is never sent. Returns whether any session took one.
    @discardableResult func send(_ found: [FoundLogin]) -> Bool {
        let pieces = found.filter { !$0.shared && $0.totp?.isPiece == true }.prefix(Self.maxPerGet)
        guard !pieces.isEmpty else { return false }
        let now = Date()
        let open: [Peer] = lock.withLock {
            pending = pending.filter { now.timeIntervalSince($0.value.at) < Self.keepFor }
            return sessions.values.filter { $0.isOpen() }
        }
        for f in pieces {
            guard let t = f.totp else { continue }
            let id = UUID().uuidString
            let m: JSON = ["t": "code_piece", "id": id, "host": f.site, "username": f.username, "totp": Self.json(t)]
            lock.withLock { pending[id] = (m, now) }
            for s in open { s.send(m) }
        }
        return !open.isEmpty
    }

    /// An incoming `code_piece`; anything malformed is dropped. `reply`
    /// sends on the session it came over: the acknowledgement.
    func received(_ m: JSON, reply: (JSON) -> Void) {
        guard let host = m["host"] as? String,
              let username = m["username"] as? String, username.count <= 512,
              let t = Self.totp(m["totp"]) else { return }
        // A card's CVV (SPEC.md 6.24): `host` is the card's title, not a site.
        let title = host.trimmingCharacters(in: .whitespaces)
        guard let h = t.fixed ? (title.isEmpty || title.count > 256 ? nil : title) : Sites.lookupHost(host) else { return }
        if let id = m["id"] as? String, id.count <= 64 {
            reply(["t": "code_piece_ack", "id": id])
            let now = Date()
            let again: Bool = lock.withLock {
                seen = seen.filter { now.timeIntervalSince($0.value) < Self.keepFor }
                defer { seen[id] = now }
                return seen[id] != nil
            }
            if again { return }
        }
        let p = Piece(host: h, username: username, totp: t, at: Date())
        lock.withLock { arrivedHandler }?(p)
    }

    static func json(_ t: Totp) -> JSON {
        let alg: String
        switch t.algorithm {
        case .sha1: alg = "SHA1"
        case .sha256: alg = "SHA256"
        case .sha512: alg = "SHA512"
        }
        var j: JSON = ["secret": t.secret, "piece": Int(t.piece), "issuer": t.issuer, "account": t.account,
                       "digits": Int(t.digits), "period": Int(t.period), "algorithm": alg]
        // A card's CVV (SPEC.md 6.24): the value itself, not a time-based code.
        if t.fixed { j["fixed"] = true }
        return j
    }

    static func totp(_ v: Any?) -> Totp? {
        guard let o = v as? JSON, let secret = o["secret"] as? String, (1...256).contains(secret.count),
              let piece = (o["piece"] as? NSNumber)?.intValue, (1...255).contains(piece),
              let digits = (o["digits"] as? NSNumber)?.intValue, (6...8).contains(digits),
              let period = (o["period"] as? NSNumber)?.intValue else { return nil }
        let alg: TotpAlgorithm
        switch o["algorithm"] as? String {
        case "SHA1": alg = .sha1
        case "SHA256": alg = .sha256
        case "SHA512": alg = .sha512
        default: return nil
        }
        return Totp(secret: secret, issuer: o["issuer"] as? String ?? "", account: o["account"] as? String ?? "",
                    digits: UInt8(digits), period: UInt32(min(max(period, 1), 3600)), algorithm: alg,
                    piece: UInt8(piece), alone: false, fixed: o["fixed"] as? Bool == true)
    }
}
