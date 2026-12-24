// The co-signer's own side (docs/SPEC.md 6.35, docs/APP-PROTOCOL.md
// "Co-signers"): a device that holds a key share at an id from 6 to 15 and
// never the vault. It helps an owner device unlock and show a 2FA code while
// it is online, unlocked, showing Vulti and nearby, with nothing for anyone
// to do on it.
//
// What it keeps, how it joins and what it answers. The watch app compiles
// this file; the owner device's side is CosignOwner.swift, which it does not.
import CryptoKit
import Foundation

// MARK: - Shared

enum Cosign {
    static func names(_ any: Any?) -> [UInt8: String] {
        var out: [UInt8: String] = [:]
        for (k, v) in (any as? [String: Any]) ?? [:] { if let id = UInt8(k), let s = v as? String { out[id] = s } }
        return out
    }

    static func namesJSON(_ n: [UInt8: String]) -> [String: String] {
        Dictionary(uniqueKeysWithValues: n.map { (String($0.key), $0.value) })
    }

    /// How long an owner device waits for a co-signer before its QR.
    #if targetEnvironment(simulator)
    /// Between simulators a message to the watch takes over a second.
    static let wait: Double = 14
    #else
    static let wait: Double = 3
    #endif

    static func validId(_ id: Int) -> Bool { id >= Int(cosignerFirstId()) && id <= Int(cosignerLastId()) }

    /// The co-signer id in a message (6 to 15).
    static func id(_ m: JSON, _ key: String = "id") throws -> UInt8 {
        let n = try m.int(key)
        guard validId(n) else { throw ProtocolError.malformed("bad co-signer id \(n)") }
        return UInt8(n)
    }
}

/// The co-signer's conditions (docs/SPEC.md 6.35) other than holding the
/// share: the app in front, and the nearby check with the asking device.
protocol CosignConditions: Sendable {
    /// Vulti is in the foreground.
    var foreground: Bool { get }
    /// The nearby check with the device on `ch`: "uwb", "ble", or nil (not near).
    func near(_ ch: SecureChannel, asker: UInt8) async -> String?
}

/// What a co-signer answers on a session with owner device `asker`.
enum CosignAnswer {
    static func handle(_ m: JSON, state: CosignerState, asker: UInt8, conditions: CosignConditions,
                       ch: SecureChannel) async -> JSON? {
        guard let id = m["id"] as? String else { return nil }
        func none(_ reason: String) -> JSON { ["t": "cosign_none", "id": id, "reason": reason] }
        switch m.t {
        case "cosign_unlock":
            guard let challenge = try? m.bytes("challenge") else { return none("challenge") }
            guard state.challenges.contains(challenge) else { return none("challenge") }
            if let e = (m["epoch"] as? NSNumber)?.uint32Value, e != state.epoch { return none("epoch") }
            guard conditions.foreground else { return none("locked") }
            guard let near = await conditions.near(ch, asker: asker) else { return none("far") }
            // The check took a while: still in front.
            guard conditions.foreground else { return none("locked") }
            guard let partial = try? cosignUnlock(share: state.share, challenge: challenge, allowed: state.challenges)
            else { return none("locked") }
            return ["t": "cosign_partial", "id": id, "partial": Wire.b64(partial), "near": near]
        case "cosign_code":
            guard let entry = m["entry"] as? String, let piece = state.pieces[entry] else { return none("none") }
            guard conditions.foreground else { return none("locked") }
            guard let near = await conditions.near(ch, asker: asker) else { return none("far") }
            // The check took a while: still in front.
            guard conditions.foreground else { return none("locked") }
            return ["t": "cosign_piece", "id": id, "totp": TotpWire.json(piece), "near": near]
        default:
            return nil
        }
    }

    /// `cosign_pieces` from an unlocked owner device: replaces what it keeps.
    static func takePieces(_ m: JSON, into state: inout CosignerState) -> Bool {
        guard m.t == "cosign_pieces", let list = m["pieces"] as? [Any], list.count <= 4096 else { return false }
        var out: [String: Totp] = [:]
        for case let o as JSON in list {
            guard let e = o["entry"] as? String, !e.isEmpty, let t = TotpWire.totp(o["totp"]),
                  Int(t.piece) == Int(state.id) else { continue }
            out[e] = t
        }
        guard out != state.pieces else { return false }
        state.pieces = out
        return true
    }
}

// MARK: - What the co-signer keeps

/// One vault the co-signer helps: its share, the owner devices it answers,
/// the vault's unlock challenges and its code pieces. Never the vault.
struct CosignerState: @unchecked Sendable {
    var share: KeyShare
    /// The P-256 key parts are sealed to: a software key kept with the share,
    /// so it opens them with no user check (the share is no better kept).
    var partKey: Data
    var owners: [UInt8: Data]
    var names: [UInt8: String]
    var challenges: [Data]
    var pieces: [String: Totp]
    var vaultKey: Data
    var tcs: [UInt8: String] = [:]
    /// The marks its owners' asks name this vault by (the vault's and its
    /// decoy's, which change with the keys): the co-signer cannot work a
    /// mark out, so it keeps the ones it was told, newest last. A phone in
    /// two vaults it helps asks on one session: the mark says for which.
    var marks: [String] = []
    static let keptMarks = 8

    /// `mark` names this vault from now on. False: it already did.
    mutating func bind(_ mark: String?) -> Bool {
        guard let mark, !mark.isEmpty, mark.count <= 64, !marks.contains(mark) else { return false }
        marks = Array((marks + [mark]).suffix(Self.keptMarks))
        return true
    }

    var id: UInt8 { share.deviceId() }
    var epoch: UInt32 { share.epoch() }
    /// The store's name for it: the vault key's hash, so two vaults never meet.
    var account: String { Self.account(vaultKey) }
    static func account(_ vaultKey: Data) -> String {
        "cosigner." + Wire.hex(Data(SHA256.hash(data: vaultKey)).prefix(12))
    }

    var partPublic: Data { (try? P256.KeyAgreement.PrivateKey(rawRepresentation: partKey))?.publicKey.x963Representation ?? Data() }

    func json() throws -> Data {
        var pieces: JSON = [:]
        for (k, v) in self.pieces { pieces[k] = TotpWire.json(v) }
        return try Wire.json(["v": 1, "share": Wire.b64(try share.toBytes()), "part_key": Wire.b64(partKey),
                              "owners": Wire.idMap(owners), "names": Cosign.namesJSON(names),
                              "challenges": challenges.map(Wire.b64), "pieces": pieces,
                              "vault_key": Wire.b64(vaultKey), "tcs": Cosign.namesJSON(tcs), "marks": marks])
    }

    static func parse(_ data: Data) throws -> CosignerState {
        let j = try Wire.parse(data)
        guard (j["v"] as? NSNumber)?.intValue == 1 else { throw ProtocolError.malformed("co-signer state") }
        var pieces: [String: Totp] = [:]
        for (k, v) in (j["pieces"] as? JSON) ?? [:] { if let t = TotpWire.totp(v) { pieces[k] = t } }
        return CosignerState(share: try KeyShare.fromBytes(bytes: try j.bytes("share")), partKey: try j.bytes("part_key"),
                             owners: try Wire.parseIdMap(j["owners"], field: "owners"), names: Cosign.names(j["names"]),
                             challenges: ((j["challenges"] as? [String]) ?? []).compactMap { Data(base64Encoded: $0) },
                             pieces: pieces, vaultKey: try j.bytes("vault_key"), tcs: Cosign.names(j["tcs"]),
                             marks: Array(((j["marks"] as? [String]) ?? []).filter { !$0.isEmpty && $0.count <= 64 }.suffix(keptMarks)))
    }
}

/// Opens parts sealed to a co-signer's part key.
final class SoftwareDeviceKey: DeviceKeyProvider, @unchecked Sendable {
    let key: P256.KeyAgreement.PrivateKey
    init(raw: Data) throws { key = try P256.KeyAgreement.PrivateKey(rawRepresentation: raw) }
    func ecdh(peerPublicKey: Data) throws -> Data {
        let peer = try P256.KeyAgreement.PublicKey(x963Representation: peerPublicKey)
        return try key.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) }
    }
}

/// The vaults this device co-signs for. In the keychain under "device
/// unlocked" (`kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly` on a
/// device): a locked device cannot read them, and a device whose passcode
/// is removed loses them.
final class CosignerStore: @unchecked Sendable {
    let secrets: SecretStore
    private static let index = "cosigner.index"
    init(secrets: SecretStore) { self.secrets = secrets }

    private func accounts() -> [String] {
        (secrets.get(Self.index).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String] }) ?? []
    }

    private func setAccounts(_ a: [String]) throws {
        try secrets.set(Self.index, try JSONSerialization.data(withJSONObject: Array(Set(a)).sorted()))
    }

    /// Every vault this device helps; none while the device is locked.
    func all() -> [CosignerState] { accounts().compactMap { a in secrets.get(a).flatMap { try? CosignerState.parse($0) } } }

    func find(vaultKey: Data) -> CosignerState? {
        secrets.get(CosignerState.account(vaultKey)).flatMap { try? CosignerState.parse($0) }
    }

    func save(_ s: CosignerState) throws {
        try secrets.set(s.account, try s.json())
        try setAccounts(accounts() + [s.account])
    }

    func remove(vaultKey: Data) {
        let a = CosignerState.account(vaultKey)
        secrets.delete(a)
        try? setAccounts(accounts().filter { $0 != a })
    }
}

// MARK: - Joining

/// What the host sends a co-signer to join, or to come back after a key change.
struct CosignEnrollMessage: @unchecked Sendable {
    var id: UInt8
    var publicShares: Data
    var parts: [Data]
    var challenges: [Data]
    var owners: [UInt8: Data]
    var names: [UInt8: String]
    var vaultKey: Data
    var pieces: [CosignerPiece] = []
    /// The vault's mark, as its devices' asks will name it. nil: not said (an older build).
    var mark: String?

    var json: JSON {
        var m: JSON = ["t": "cosign_enroll", "id": Int(id), "public": Wire.b64(publicShares), "parts": parts.map(Wire.b64),
         "challenges": challenges.map(Wire.b64), "owners": Wire.idMap(owners), "names": Cosign.namesJSON(names),
         "vault_key": Wire.b64(vaultKey),
         "pieces": pieces.map { ["entry": $0.entryId, "totp": TotpWire.json($0.piece)] as JSON }]
        if let mark, !mark.isEmpty { m["mark"] = mark }
        return m
    }

    init(id: UInt8, publicShares: Data, parts: [Data], challenges: [Data], owners: [UInt8: Data],
         names: [UInt8: String], vaultKey: Data, pieces: [CosignerPiece] = []) {
        self.id = id; self.publicShares = publicShares; self.parts = parts; self.challenges = challenges
        self.owners = owners; self.names = names; self.vaultKey = vaultKey; self.pieces = pieces
    }

    init(_ m: JSON) throws {
        guard let parts = (m["parts"] as? [String])?.compactMap({ Data(base64Encoded: $0) }), parts.count == 2 else {
            throw ProtocolError.malformed("parts")
        }
        self.init(id: try Cosign.id(m), publicShares: try m.bytes("public"), parts: parts,
                  challenges: ((m["challenges"] as? [String]) ?? []).compactMap { Data(base64Encoded: $0) },
                  owners: try Wire.parseIdMap(m["owners"], field: "owners"), names: Cosign.names(m["names"]),
                  vaultKey: try m.bytes("vault_key"))
        mark = (m["mark"] as? String).flatMap { $0.isEmpty || $0.count > 64 ? nil : $0 }
    }

    /// The code pieces of a `cosign_enroll`.
    static func pieces(_ m: JSON) -> [CosignerPiece] {
        ((m["pieces"] as? [Any]) ?? []).prefix(4096).compactMap { v in
            guard let o = v as? JSON, let e = o["entry"] as? String, let t = TotpWire.totp(o["totp"]) else { return nil }
            return CosignerPiece(entryId: e, piece: t)
        }
    }

    /// The co-signer's new state: both parts opened with its part key, its
    /// share made and checked against the vault key. `old` (after a key
    /// change) must be of the same vault and at a lower epoch.
    func state(partKey: Data, old: CosignerState?) throws -> CosignerState {
        let opener = try SoftwareDeviceKey(raw: partKey)
        let own = opener.key.publicKey.x963Representation
        let opened = try parts.map { try openEnrollPart(key: opener, ownKey: own, sealed: $0) }
        let share = try enrollCosigner(newId: id, publicShares: publicShares, parts: opened)
        guard share.vaultPublicKey() == vaultKey else { throw ProtocolError.mismatch("vault key") }
        if let old {
            guard old.vaultKey == vaultKey, share.epoch() > old.epoch else { throw ProtocolError.mismatch("epoch") }
        }
        guard !challenges.isEmpty, !owners.isEmpty else { throw ProtocolError.malformed("cosign_enroll") }
        var pieces: [String: Totp] = old?.pieces ?? [:]
        for p in self.pieces where p.piece.piece == id { pieces[p.entryId] = p.piece }
        var state = CosignerState(share: share, partKey: partKey, owners: owners, names: names, challenges: challenges,
                                  pieces: pieces, vaultKey: vaultKey, tcs: old?.tcs ?? [:], marks: old?.marks ?? [])
        _ = state.bind(mark)
        return state
    }
}

/// The co-signer's side of a `cosign` session.
enum CosignJoin {
    /// Opens the session of an offer: `HostConnector` for a scanned code,
    /// `WatchLink` for one the watch's phone sent.
    typealias Connect = (_ sid: Data, _ response: Data, _ complete: @escaping (Data) throws -> SecureSession) async throws -> SecureChannel

    /// After its user's "Be a co-signer": answers the owner's `cosign` offer
    /// unpinned (as a new device), takes its share and saves it. `text`: the bare offer, or
    /// with the host's tailcat address (`shareQRText`).
    static func run(qr text: String, identity: IdentityKeyProvider, name: String, store: CosignerStore,
                    connect: Connect) async throws -> CosignerState {
        let qr = (try? splitQr(text: text))?.qr ?? text
        let info = try readOffer(qr: qr)
        guard info.purpose == .cosign else { throw ProtocolError.unexpected("not a co-signer code") }
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: nil)
        let ch = try await connect(info.sessionId, responder.response(), { try responder.complete(finishMessage: $0) })
        do {
            guard Pin.same(ch.session.peerIdentity(), info.identity) else { throw ProtocolError.mismatch("host identity") }
            let partKey = P256.KeyAgreement.PrivateKey()
            try ch.send(["t": "cosign_hello", "key": Wire.b64(partKey.publicKey.x963Representation), "name": name])
            let m = try await withTimeout(60) { try await ch.next("cosign_enroll") }
            var msg = try CosignEnrollMessage(m)
            msg.pieces = CosignEnrollMessage.pieces(m)
            if let mark = msg.mark, store.all().contains(where: { $0.vaultKey != msg.vaultKey && $0.marks.contains(mark) }) { msg.mark = nil }
            let state = try msg.state(partKey: partKey.rawRepresentation, old: nil)
            guard state.owners.values.contains(where: { Pin.same($0, info.identity) }) else { throw ProtocolError.mismatch("owners") }
            try store.save(state)
            try ch.send(["t": "cosign_saved", "epoch": Int(state.epoch)])
            ch.closeSoon()
            return state
        } catch {
            ch.fail(error.reason)
            throw error
        }
    }

    /// A `cosign_enroll` after a key change, on a session with owner device
    /// `from`: taken with no question when it comes from one of the
    /// co-signer's owners, for the same vault and a greater epoch.
    static func again(_ m: JSON, from pin: Data, store: CosignerStore) throws -> CosignerState {
        var msg = try CosignEnrollMessage(m)
        guard let old = store.find(vaultKey: msg.vaultKey), old.owners.values.contains(pin), msg.id == old.id else {
            throw VultiError.UnknownDevice
        }
        msg.pieces = CosignEnrollMessage.pieces(m)
        // A mark another vault here is named by is not this one's too.
        if let mark = msg.mark, store.all().contains(where: { $0.vaultKey != msg.vaultKey && $0.marks.contains(mark) }) { msg.mark = nil }
        let state = try msg.state(partKey: old.partKey, old: old)
        try store.save(state)
        return state
    }
}

// MARK: - The co-signer's session

/// The co-signer's side of a pinned session with owner device `asker`
/// (docs/APP-PROTOCOL.md "The co-signer's sessions"): answers asks, takes
/// pieces and a `cosign_enroll` after a key change, until it closes.
enum CosignerServe {
    /// What the co-signer's screen says about an answer.
    enum Event: Equatable, Sendable {
        case unlocked(asker: UInt8)
        case code(asker: UInt8)
        /// It did not answer: `reason` as in `cosign_none`.
        case refused(asker: UInt8, reason: String)
    }

    static let asks: Set<String> = ["cosign_unlock", "cosign_code", "cosign_pieces", "cosign_enroll", "bye"]

    /// The vaults the session's peer is an owner device of, with its id in
    /// each. A phone in two vaults this device helps has two.
    static func vaults(of peer: Data, in store: CosignerStore) -> [(state: CosignerState, asker: UInt8)] {
        store.all().compactMap { s in s.owners.first { Pin.same($0.value, peer) }.map { (s, $0.key) } }
    }

    /// Which of `all` an ask is for.
    enum Which {
        case one(CosignerState, UInt8)
        /// None of them, with `cosign_none`'s reason.
        case none(String)
    }

    /// The vault `m` is about, among those the peer is an owner device of
    /// (docs/APP-PROTOCOL.md "The co-signer's sessions"): an unlock's is
    /// the one whose challenge it asks; a code's and the pieces' is the
    /// one the ask's mark names. A mark that names another vault here is
    /// never answered from this one. With no mark (an older build): the
    /// only vault it can be, else none.
    static func which(_ m: JSON, among all: [(state: CosignerState, asker: UInt8)], store: CosignerStore) -> Which {
        let mark = (m["mark"] as? String).flatMap { $0.isEmpty || $0.count > 64 ? nil : $0 }
        let named = mark.flatMap { mark in all.first { $0.state.marks.contains(mark) } }
        func bound(_ c: (state: CosignerState, asker: UInt8)) -> Which {
            var s = c.state
            if s.bind(mark) { try? store.save(s) }
            return .one(s, c.asker)
        }
        switch m.t {
        case "cosign_unlock":
            guard let challenge = try? m.bytes("challenge"),
                  let c = all.first(where: { $0.state.challenges.contains(challenge) }) else { return .none("challenge") }
            // Its mark is another vault's: the ask is not what it says.
            if let named, named.state.vaultKey != c.state.vaultKey { return .none("challenge") }
            // Never bound here: an unlock may be the decoy's, whose mark is not the
            // vault's, and a mark kept for it would turn away the vault's own asks
            // for a code. Marks are learned from the pieces (by the vault's key),
            // the enrolment, and the one-vault rule of `cosign_code` only.
            return .one(c.state, c.asker)
        case "cosign_code":
            if let named { return .one(named.state, named.asker) }
            if mark == nil {
                // An older build names no vault: the one that keeps this entry, if only one does.
                let entry = m["entry"] as? String ?? ""
                let with = all.filter { $0.state.pieces[entry] != nil }
                return with.count == 1 ? .one(with[0].state, with[0].asker) : .none("none")
            }
            // Named by a mark not heard before: the only vault here with no mark yet, kept from before marks.
            let unnamed = all.filter { $0.state.marks.isEmpty }
            return unnamed.count == 1 && all.count == 1 ? bound(unnamed[0]) : .none("none")
        case "cosign_pieces":
            // By the vault's key when the owner says it: the mark it says is that vault's from now on.
            if let key = m["vault_key"] as? String {
                guard let k = Data(base64Encoded: key), let c = all.first(where: { $0.state.vaultKey == k }),
                      named == nil || named?.state.vaultKey == k else { return .none("none") }
                // Said with the vault's own key, so it is the real vault's mark: kept as the newest,
                // which is the one `cosign_left` names in `mark` (an older build may have kept a decoy's after it).
                var s = c.state
                if let mark, s.marks.last != mark {
                    s.marks = Array((s.marks.filter { $0 != mark } + [mark]).suffix(CosignerState.keptMarks))
                    try? store.save(s)
                }
                return .one(s, c.asker)
            }
            if let named { return .one(named.state, named.asker) }
            if all.count == 1, mark == nil || all[0].state.marks.isEmpty { return bound(all[0]) }
            return .none("none")
        default:
            return .none("none")
        }
    }

    /// `vaultKey`, `asker`: the vault the session was opened for and the
    /// peer's id in it, said when no state can be read (a locked device).
    static func run(_ ch: SecureChannel, vaultKey: Data, asker: UInt8, store: CosignerStore,
                    conditions: CosignConditions, event: @Sendable (Event) -> Void = { _ in }) async {
        let peer = ch.session.peerIdentity()
        while true {
            guard let m = try? await ch.next({ asks.contains($0.t) }) else { return }
            // Read at each message: a vault may have joined or left since.
            let all = vaults(of: peer, in: store)
            switch m.t {
            case "bye":
                ch.close()
                return
            case "cosign_enroll":
                do {
                    let s = try CosignJoin.again(m, from: peer, store: store)
                    try? ch.send(["t": "cosign_saved", "epoch": Int(s.epoch)])
                } catch {
                    // Refused, and the session stays: an `error` would close it.
                    try? ch.send(["t": "cosign_refused", "reason": error.reason])
                }
            case "cosign_pieces":
                // A locked device reads nothing: the pieces wait for the next session.
                // Pieces of a vault it cannot tell are not kept: they are never another vault's.
                guard case .one(var s, _) = which(m, among: all, store: store) else { continue }
                if CosignAnswer.takePieces(m, into: &s) { try? store.save(s) }
            default:
                guard let id = m["id"] as? String else { continue }
                guard !all.isEmpty else {
                    try? ch.send(["t": "cosign_none", "id": id, "reason": "locked"])
                    event(.refused(asker: asker, reason: "locked"))
                    continue
                }
                let w = which(m, among: all, store: store)
                guard case .one(let s, let from) = w else {
                    if case .none(let reason) = w {
                        try? ch.send(["t": "cosign_none", "id": id, "reason": reason])
                        event(.refused(asker: asker, reason: reason))
                    }
                    continue
                }
                if let reply = await CosignAnswer.handle(m, state: s, asker: from, conditions: conditions, ch: ch) {
                    guard (try? ch.send(reply)) != nil else { continue }
                    switch reply.t {
                    case "cosign_partial": event(.unlocked(asker: from))
                    case "cosign_piece": event(.code(asker: from))
                    default: event(.refused(asker: from, reason: reply["reason"] as? String ?? ""))
                    }
                }
            }
        }
    }
}
