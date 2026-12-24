// An SSH key two devices sign with together (docs/SPEC.md 6.31): the ask
// from the device ssh runs on, and the other device's answer. The messages
// go over the sessions and links between two of the owner's devices, the
// ones code pieces use (`CodePieces`); docs/APP-PROTOCOL.md "SSH asks":
//
//   ssh_ask       {"id","key_id":<hex>,"data":<b64>,"commitment":<b64>,"from":<device id>,"name","program"}
//   ssh_signed    {"id","device":<device id>,"answer":<b64>}
//   ssh_declined  {"id","device":<device id>}
//   ssh_done      {"id"}     (the asker: answered elsewhere, or given up)
//
// With two homes (docs/APP-PROTOCOL.md "Sessions and asks, by vault") an
// ask is of the vault its key is in: `ssh_ask` carries that vault's
// "mark", goes only over that vault's sessions, and is answered with the
// share kept in that vault's home; the answers follow the ask's id.
//
// The asking device commits first and sends its commitment with the bytes;
// the other device shows what the bytes are (the core parses them there
// too, `sshDescribe`: nothing else is ever signed), and after one user
// check answers with its whole part. Neither device needs its vault
// unlocked: each signs with its kept share of the signing root
// (`QuickTier.sshShare`). An ask lives `askFor`; "Allow for 15 minutes"
// keeps the opened share in memory for that key and that asking device,
// until it runs out, is ended, or the app locks or leaves the screen.
import Foundation

final class SshAsks: @unchecked Sendable {
    static let shared = SshAsks()
    /// How long an ask waits for its answer.
    static let askFor: TimeInterval = 60
    /// "Allow for 15 minutes".
    static let allowFor: TimeInterval = 900
    /// The most bytes an ask carries (an SSH sign-in or signature is small).
    static let maxData = 16 * 1024

    /// An ask that arrived here: another device wants this one to co-sign.
    struct Incoming: Identifiable, Sendable {
        let id: String
        let key: SshListedKey
        let request: SshRequest
        /// The asking device: its id, and its name as it gave it.
        let from: UInt8
        let device: String
        let program: String
        let at: Date
        fileprivate let data: Data
        fileprivate let commitment: Data
        /// The mark the asking device named (or its session's); nil: none.
        var mark: String? = nil
        /// The home whose vault the key is in: the sheet's colour, and
        /// where the share that answers is kept.
        var home: Int { key.homeNumber }

        var what: String { SshAsk(key: key, request: request, program: program).what }
        var whatLine: String { SshAsk(key: key, request: request, program: program).whatLine }
    }

    enum Answer: Sendable { case once, allow, decline }

    /// An allowance in force, for the banner.
    struct Allowance: Identifiable, Sendable, Equatable {
        var id: String { "\(from)-\(keyId.hex)" }
        let keyId: Data
        let from: UInt8
        let keyName: String
        let device: String
        let until: Date
        /// Signatures given under it.
        var count: Int
    }

    private let lock = NSLock()
    private var opener: (@Sendable (_ reason: String, _ home: Int) async throws -> SshShare)?
    private var marks: (@Sendable (_ home: Int) -> String?)?
    private var keysProvider: (@Sendable () -> [SshListedKey])?
    private var askHandler: (@Sendable (Incoming) -> Void)?
    private var goneHandler: (@Sendable (String) -> Void)?
    private var allowancesHandler: (@Sendable ([Allowance]) -> Void)?

    // The asking side.
    private struct Waiting {
        let m: JSON
        let keyId: Data
        let at: Date
        let answer: CheckedContinuation<(device: UInt8, answer: Data)?, Never>
    }
    private var waiting: [String: Waiting] = [:]

    // The co-signing side.
    private var incoming: [String: Incoming] = [:]
    /// Ids seen within `askFor`: an ask sent again shows no second sheet.
    private var seen: [String: Date] = [:]
    private var allowed: [String: (allowance: Allowance, share: SshShare)] = [:]

    /// Where this device's kept share comes from: one user check that
    /// shows the reason it is given (`QuickTier.sshShare`).
    func useShare(_ f: (@Sendable (String) async throws -> SshShare)?) {
        lock.withLock { opener = f.map { f in { reason, _ in try await f(reason) } } }
    }
    /// The same with two homes: the share kept in home `home`.
    func useShares(_ f: (@Sendable (_ reason: String, _ home: Int) async throws -> SshShare)?) { lock.withLock { opener = f } }
    /// The mark of the vault in home `home` (nil: none there). With it an
    /// ask names its vault, and one that names another vault than its
    /// key's is dropped.
    func useMarks(_ f: (@Sendable (_ home: Int) -> String?)?) { lock.withLock { marks = f } }

    private func mark(ofHome n: Int) -> String? { lock.withLock { marks }?(n) }

    /// `key` is of the vault its home holds now: a home's number can come
    /// to hold another vault (Delete vault, then (+)), and a key listed for
    /// the one that was there is never asked for, shown or signed with.
    private func current(_ key: SshListedKey) -> Bool {
        guard let marks = lock.withLock({ marks }), let was = key.mark else { return true }
        return marks(key.homeNumber) == was
    }
    /// The keys this device signs with (`SshKeyList.load`).
    func useKeys(_ f: (@Sendable () -> [SshListedKey])?) { lock.withLock { keysProvider = f } }
    /// An ask arrived (show its sheet), and an ask is over (close it).
    func onAsk(_ ask: @escaping @Sendable (Incoming) -> Void, gone: @escaping @Sendable (String) -> Void) {
        lock.withLock { askHandler = ask; goneHandler = gone }
    }
    /// The allowances in force changed.
    func onAllowances(_ f: @escaping @Sendable ([Allowance]) -> Void) { lock.withLock { allowancesHandler = f } }

    // MARK: asking

    /// The asks still waiting, for a session that just opened.
    func openAsks() -> [JSON] {
        lock.withLock {
            let now = Date()
            return waiting.values.filter { now.timeIntervalSince($0.at) < Self.askFor }.sorted { $0.at < $1.at }.map(\.m)
        }
    }

    /// The SSH signature blob of `data` with the co-signed key of `ask`:
    /// one user check here, then another device's answer, for at most
    /// `askFor`. nil: cancelled here, declined there, no device answered,
    /// or an ask for this key is already open.
    func sign(_ ask: SshAsk, _ data: Data, me: UInt8, name: String) async -> Data? {
        guard let keyId = ask.key.keyId, data.count <= Self.maxData, let opener = lock.withLock({ opener }) else { return nil }
        guard current(ask.key) else { return nil }
        guard !lock.withLock({ waiting.values.contains { $0.keyId == keyId } }) else {
            Log.net("ssh ask: one is already open for that key")
            return nil
        }
        let session: SshSignSession
        do {
            // Shown as "Vulti is trying to <reason>."
            let share = try await opener(ask.reason(for: say(ask.program)), ask.key.homeNumber)
            guard share.deviceId() == me else { return nil }
            session = try share.sign(keyId: keyId)
        } catch {
            Log.net("ssh ask: not started (\(ask.what))")
            return nil
        }
        let id = UUID().uuidString
        var m: JSON = ["t": "ssh_ask", "id": id, "key_id": keyId.hex, "data": Wire.b64(data),
                       "commitment": Wire.b64(session.commitment()), "from": Int(me), "name": name,
                       "program": String(ask.program.prefix(64))]
        // Of the key's vault: only that vault's devices get it.
        if let mark = mark(ofHome: ask.key.homeNumber) { m["mark"] = mark }
        let timeout = Task.detached { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(Self.askFor * 1_000_000_000))
            self?.settle(id, nil)
        }
        let got: (device: UInt8, answer: Data)? = await withCheckedContinuation { c in
            lock.withLock { waiting[id] = Waiting(m: m, keyId: keyId, at: Date(), answer: c) }
            if !CodePieces.shared.broadcast(m) { Log.net("ssh ask: no device connected yet; waiting") }
        }
        timeout.cancel()
        // Every device that showed it puts it away.
        CodePieces.shared.broadcast(["t": "ssh_done", "id": id])
        guard let got else { return nil }
        do { return try session.finish(data: data, cosigner: got.device, cosigned: got.answer) } catch {
            Log.net("ssh ask: the answer did not make a signature")
            return nil
        }
    }

    /// Ends the wait of ask `id`, once.
    private func settle(_ id: String, _ answer: (device: UInt8, answer: Data)?) {
        let w = lock.withLock { waiting.removeValue(forKey: id) }
        w?.answer.resume(returning: answer)
    }

    // MARK: messages

    /// Every message of an SSH ask that came over a session or link between
    /// two of the owner's devices. False: not one of them.
    @discardableResult func handle(_ m: JSON) -> Bool {
        switch m.t {
        case "ssh_ask": received(m)
        case "ssh_signed":
            guard let id = m["id"] as? String, let device = (m["device"] as? NSNumber)?.intValue, (1...255).contains(device),
                  let answer = (m["answer"] as? String).flatMap({ Data(base64Encoded: $0) }), answer.count <= 1024 else { return true }
            settle(id, (UInt8(device), answer))
        case "ssh_declined":
            if let id = m["id"] as? String { settle(id, nil) }
        case "ssh_done":
            guard let id = m["id"] as? String else { return true }
            let (was, gone) = lock.withLock { (incoming.removeValue(forKey: id) != nil, goneHandler) }
            if was { gone?(id) }
        default: return false
        }
        return true
    }

    /// An incoming `ssh_ask`; anything malformed, for a key this device does
    /// not sign with, or that is not an SSH request is dropped unanswered.
    private func received(_ m: JSON) {
        guard let id = m["id"] as? String, (1...64).contains(id.count),
              let keyId = (m["key_id"] as? String).flatMap(Data.init(hex:)), keyId.count == 16,
              let data = (m["data"] as? String).flatMap({ Data(base64Encoded: $0) }), data.count <= Self.maxData,
              let commitment = (m["commitment"] as? String).flatMap({ Data(base64Encoded: $0) }), commitment.count <= 256,
              let from = (m["from"] as? NSNumber)?.intValue, (1...255).contains(from) else { return }
        let keys = lock.withLock { keysProvider }?() ?? []
        // The vault the ask names (`CodePieces.handle` puts its session's there when it names none).
        let said = (m["mark"] as? String).flatMap { $0.isEmpty || $0.count > 64 ? nil : $0 }
        guard let key = keys.first(where: { $0.isCoSigned && $0.keyId == keyId && current($0) }),
              let request = try? sshDescribe(data: data, key: key.blob) else {
            Log.net("ssh ask: dropped (not a key or a request this device signs)")
            return
        }
        // A key of one vault is never signed with for an ask of another.
        if let said, let own = mark(ofHome: key.homeNumber), own != said {
            Log.net("ssh ask: dropped (the key is not in the vault the ask names)")
            return
        }
        let now = Date()
        let ask = Incoming(id: id, key: key, request: request, from: UInt8(from),
                           device: DeviceNames.clean(m["name"] as? String) ?? DeviceNames.fallback,
                           program: DeviceNames.clean(m["program"] as? String) ?? "a program", at: now,
                           data: data, commitment: commitment, mark: said)
        let (fresh, under, handler): (Bool, SshShare?, (@Sendable (Incoming) -> Void)?) = lock.withLock {
            seen = seen.filter { now.timeIntervalSince($0.value) < Self.askFor }
            guard seen[id] == nil else { return (false, nil, nil) }
            seen[id] = now
            dropOld(now)
            let k = Self.allowanceKey(keyId, UInt8(from))
            if var a = allowed[k] {
                a.allowance.count += 1
                allowed[k] = a
                return (true, a.share, nil)
            }
            incoming[id] = ask
            return (true, nil, askHandler)
        }
        guard fresh else { return }
        if let under {
            // Under an allowance: answered with no tap.
            answer(ask, with: under)
            tellAllowances()
            return
        }
        handler?(ask)
    }

    // MARK: answering

    /// The sheet's choice for the ask `id`. Sign once and Allow each take
    /// one user check here; Allow keeps the opened share for `allowFor`.
    /// Returns false if nothing was signed (declined, cancelled, too late).
    @discardableResult func answer(_ id: String, _ choice: Answer, me: UInt8) async -> Bool {
        guard let ask = lock.withLock({ incoming.removeValue(forKey: id) }) else { return false }
        guard choice != .decline, Date().timeIntervalSince(ask.at) < Self.askFor, current(ask.key),
              let opener = lock.withLock({ opener }) else {
            CodePieces.shared.broadcast(["t": "ssh_declined", "id": id, "device": Int(me)])
            return false
        }
        do {
            let share = try await opener(SshAsk(key: ask.key, request: ask.request, program: ask.program).reason(for: DeviceNames.display(ask.device)),
                                         ask.home)
            guard answer(ask, with: share) else { return false }
            if choice == .allow, let keyId = ask.key.keyId {
                let a = Allowance(keyId: keyId, from: ask.from, keyName: ask.key.name, device: ask.device,
                                  until: Date().addingTimeInterval(Self.allowFor), count: 1)
                lock.withLock { allowed[Self.allowanceKey(keyId, ask.from)] = (a, share) }
                tellAllowances()
            }
            return true
        } catch {
            // The user check was cancelled: as Decline.
            CodePieces.shared.broadcast(["t": "ssh_declined", "id": id, "device": Int(me)])
            return false
        }
    }

    /// This device's part for `ask`, sent to the asking device.
    @discardableResult private func answer(_ ask: Incoming, with share: SshShare) -> Bool {
        guard let keyId = ask.key.keyId,
              let part = try? share.cosign(keyId: keyId, data: ask.data, asker: ask.from, commitment: ask.commitment) else {
            Log.net("ssh ask: could not sign (keys out of step?)")
            CodePieces.shared.broadcast(["t": "ssh_declined", "id": ask.id, "device": Int(share.deviceId())])
            return false
        }
        CodePieces.shared.broadcast(["t": "ssh_signed", "id": ask.id, "device": Int(share.deviceId()), "answer": Wire.b64(part)])
        return true
    }

    // MARK: allowances

    private static func allowanceKey(_ keyId: Data, _ from: UInt8) -> String { "\(from)-\(keyId.hex)" }

    /// Under `lock`.
    private func dropOld(_ now: Date) { allowed = allowed.filter { $0.value.allowance.until > now } }

    var allowances: [Allowance] {
        lock.withLock {
            dropOld(Date())
            return allowed.values.map(\.allowance).sorted { $0.until < $1.until }
        }
    }

    private func tellAllowances() {
        let (all, handler) = (allowances, lock.withLock { allowancesHandler })
        handler?(all)
    }

    /// The banner's End for one allowance; nil: all of them (the app locked
    /// or left the screen). The shares kept in memory go with them.
    func endAllowances(_ id: String? = nil) {
        lock.withLock {
            if let id { allowed[id] = nil } else { allowed = [:] }
        }
        tellAllowances()
    }
}
