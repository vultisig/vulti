// The owner device's side of co-signers (docs/SPEC.md 6.35,
// docs/APP-PROTOCOL.md "Co-signers"): what it keeps about them, its asks,
// adding one with another device of the vault, and the parts that wait for
// one after a key change. The co-signer's own side is Cosigner.swift.
import CryptoKit
import Foundation

// MARK: - What an owner device keeps

/// An owner device's record of one co-signer, kept beside its main vault
/// (`roster.json`, "cosigners") and gossiped to the vault's other devices.
/// Never in `roster`: nothing that walks the roster sees a co-signer.
struct CosignerEntry: Equatable, Sendable {
    var id: UInt8
    /// Its identity key, for pinning its sessions.
    var pin: Data
    /// Its P-256 key (X9.63) that parts are sealed to.
    var key: Data
    var name: String
    /// When this record last changed (Unix seconds): the newer one wins.
    var at: Int64
    /// Removed: kept so an older copy does not bring it back.
    var gone = false
    /// The epoch of the share it holds.
    var epoch: UInt32 = 0

    init(id: UInt8, pin: Data, key: Data, name: String, at: Int64, gone: Bool = false, epoch: UInt32 = 0) {
        self.id = id; self.pin = pin; self.key = key; self.name = name; self.at = at; self.gone = gone; self.epoch = epoch
    }

    init?(json any: Any?) {
        guard let o = any as? JSON, let n = o["id"] as? NSNumber, Cosign.validId(n.intValue),
              let pin = (o["pin"] as? String).flatMap({ Data(base64Encoded: $0) }), Pin.valid(pin),
              let key = (o["key"] as? String).flatMap({ Data(base64Encoded: $0) }), key.count == 65,
              let at = (o["at"] as? NSNumber)?.int64Value else { return nil }
        self.init(id: UInt8(n.intValue), pin: pin, key: key,
                  name: DeviceNames.clean(o["name"] as? String) ?? DeviceNames.fallback, at: at,
                  gone: o["gone"] as? Bool ?? false, epoch: (o["epoch"] as? NSNumber)?.uint32Value ?? 0)
    }

    var json: JSON {
        var o: JSON = ["id": Int(id), "pin": Wire.b64(pin), "key": Wire.b64(key), "name": name, "at": Int(at), "epoch": Int(epoch)]
        if gone { o["gone"] = true }
        return o
    }
}

enum CosignerBook {
    static func parse(_ any: Any?) -> [CosignerEntry] {
        ((any as? [Any]) ?? []).compactMap { CosignerEntry(json: $0) }
    }

    /// `kept` with what was `heard`: each id's newer record (by `at`, then
    /// epoch). Nil when nothing changed.
    static func merge(_ kept: [CosignerEntry], _ heard: [CosignerEntry]) -> [CosignerEntry]? {
        var by = Dictionary(kept.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        var changed = false
        for h in heard {
            if let k = by[h.id], k.at > h.at || (k.at == h.at && k.epoch >= h.epoch) { continue }
            if by[h.id] == h { continue }
            by[h.id] = h
            changed = true
        }
        return changed ? by.values.sorted { $0.id < $1.id } : nil
    }

    /// `kept` with a co-signer just added. The same device under an earlier
    /// id (left out by a key change, then added again) counts no more.
    static func adding(_ new: CosignerEntry, to kept: [CosignerEntry]) -> [CosignerEntry] {
        let older = kept.map { k -> CosignerEntry in
            guard k.id != new.id, !k.gone, Pin.same(k.pin, new.pin) else { return k }
            var g = k
            g.gone = true
            g.at = max(new.at, k.at + 1)
            return g
        }
        return merge(older, [new]) ?? older
    }

    /// `kept` with co-signer `id` removed: it left, or the vault's keys
    /// changed without it. The record stays, so an older copy does not bring it back.
    static func removing(_ id: UInt8, from kept: [CosignerEntry]) -> [CosignerEntry] {
        kept.map { e in
            guard e.id == id, !e.gone else { return e }
            var g = e
            g.gone = true
            g.at = max(Int64(VaultOps.now()), e.at + 1)
            return g
        }
    }

    /// The co-signers that count: not removed.
    static func live(_ all: [CosignerEntry]) -> [CosignerEntry] { all.filter { !$0.gone } }
}

/// After a key change: what waits for one co-signer (docs/APP-PROTOCOL.md
/// "After a key change"). Each part is sealed to the co-signer: whichever
/// owner device meets it first hands both over.
struct CosignWaiting: Equatable, Sendable {
    var epoch: UInt32
    var publicShares: Data
    var parts: [Data]
    var vaultKey: Data
    var owners: [UInt8: Data]
    var names: [UInt8: String]

    init(epoch: UInt32, publicShares: Data, parts: [Data], vaultKey: Data, owners: [UInt8: Data], names: [UInt8: String]) {
        self.epoch = epoch; self.publicShares = publicShares; self.parts = parts
        self.vaultKey = vaultKey; self.owners = owners; self.names = names
    }

    init?(json any: Any?) {
        guard let o = any as? JSON, let e = (o["epoch"] as? NSNumber)?.uint32Value,
              let pub = (o["public"] as? String).flatMap({ Data(base64Encoded: $0) }),
              let parts = (o["parts"] as? [String])?.compactMap({ Data(base64Encoded: $0) }), parts.count == 2,
              let vk = (o["vault_key"] as? String).flatMap({ Data(base64Encoded: $0) }),
              let owners = try? Wire.parseIdMap(o["owners"], field: "owners") else { return nil }
        self.init(epoch: e, publicShares: pub, parts: parts, vaultKey: vk, owners: owners,
                  names: Cosign.names(o["names"]))
    }

    var json: JSON {
        ["epoch": Int(epoch), "public": Wire.b64(publicShares), "parts": parts.map(Wire.b64),
         "vault_key": Wire.b64(vaultKey), "owners": Wire.idMap(owners), "names": Cosign.namesJSON(names)]
    }

    static func parse(_ any: Any?) -> [UInt8: CosignWaiting] {
        var out: [UInt8: CosignWaiting] = [:]
        for (k, v) in (any as? [String: Any]) ?? [:] {
            guard let n = Int(k), Cosign.validId(n), let w = CosignWaiting(json: v) else { continue }
            out[UInt8(n)] = w
        }
        return out
    }

    static func json(_ all: [UInt8: CosignWaiting]) -> JSON {
        Dictionary(uniqueKeysWithValues: all.map { (String($0.key), $0.value.json as Any) })
    }

    /// `kept` with `heard`: the greater epoch per co-signer. Nil when nothing changed.
    static func merge(_ kept: [UInt8: CosignWaiting], _ heard: [UInt8: CosignWaiting]) -> [UInt8: CosignWaiting]? {
        var out = kept
        var changed = false
        for (id, w) in heard where (out[id]?.epoch ?? 0) < w.epoch {
            out[id] = w
            changed = true
        }
        return changed ? out : nil
    }
}

extension SharedContainer {
    /// The co-signers kept beside the main vault, removed ones too.
    func keptCosigners() -> [CosignerEntry] { CosignerBook.parse(rosterValue("cosigners")) }

    func keepCosigners(_ all: [CosignerEntry]) { setRosterValue("cosigners", all.map(\.json)) }

    /// Parts waiting for a co-signer after a key change, by its id.
    func keptCosignWaiting() -> [UInt8: CosignWaiting] { CosignWaiting.parse(rosterValue("cosign_parts")) }

    func keepCosignWaiting(_ all: [UInt8: CosignWaiting]) {
        setRosterValue("cosign_parts", all.isEmpty ? nil : CosignWaiting.json(all))
    }

    /// What this device adds to its first message to another owner device.
    func cosignFields() -> JSON {
        var j: JSON = [:]
        let all = keptCosigners()
        if !all.isEmpty { j["cosigners"] = all.map(\.json) }
        let waiting = keptCosignWaiting()
        if !waiting.isEmpty { j["cosign_parts"] = CosignWaiting.json(waiting) }
        return j
    }

    /// What another owner device said it keeps: the newer records win. A
    /// co-signer whose epoch caught up with what waits for it drops that.
    /// True when anything changed.
    @discardableResult func hearCosign(_ m: JSON) -> Bool {
        var changed = false
        var all = keptCosigners()
        if let merged = CosignerBook.merge(all, CosignerBook.parse(m["cosigners"])) {
            all = merged
            keepCosigners(all)
            changed = true
        }
        var waiting = keptCosignWaiting()
        if let merged = CosignWaiting.merge(waiting, CosignWaiting.parse(m["cosign_parts"])) {
            waiting = merged
            changed = true
        }
        let done = waiting.filter { id, w in all.contains { $0.id == id && $0.epoch >= w.epoch } || all.contains { $0.id == id && $0.gone } }
        if !done.isEmpty { done.keys.forEach { waiting[$0] = nil }; changed = true }
        if changed { keepCosignWaiting(waiting) }
        return changed
    }

    /// The pins an owner host adds to its `allowedPeers`.
    func cosignerPins() -> [Data] { CosignerBook.live(keptCosigners()).map(\.pin) }
}

// MARK: - Asking

/// The owner device's asks to its co-signers.
enum CosignAsk {
    /// `cosign_unlock`. Its mark is the home's real vault's; `stored`'s own
    /// only in a home that has no vault's public bytes.
    static func unlockAsk(id: String, challenge: Data, stored: StoredVault, home: String?) -> JSON {
        let mark = home ?? (try? stored.vault.toBytes()).map(ShareOps.mark) ?? ""
        return ["t": "cosign_unlock", "id": id, "challenge": Wire.b64(challenge), "epoch": Int(stored.share.epoch()), "mark": mark]
    }

    /// Asks each co-signer session at once for its partial on `challenge`;
    /// the first that opens the vault with this device's own partial wins.
    /// Nil when none answers in `Cosign.wait` seconds (then the QR).
    /// The ask names its home (`mark`, docs/APP-PROTOCOL.md "Sessions and
    /// asks, by vault"): a co-signer of two vaults answers from that one.
    /// `home`: the mark of the home's real vault, said whether `stored` is
    /// that vault or its decoy, so a co-signer cannot tell which is opened.
    static func unlock(_ sessions: [(id: UInt8, ch: SecureChannel)], stored: StoredVault, home: String?,
                       wait: Double = Cosign.wait) async -> (unlocked: UnlockedVault, cosigner: UInt8, near: String)? {
        guard !sessions.isEmpty, let challenge = try? stored.vault.unlockChallenge(),
              let mine = try? stored.share.partialUnlock(challenge: challenge) else { return nil }
        let ask = UUID().uuidString
        return await withTaskGroup(of: (UnlockedVault, UInt8, String)?.self) { group in
            for (id, ch) in sessions {
                group.addTask {
                    do {
                        try ch.send(unlockAsk(id: ask, challenge: challenge, stored: stored, home: home))
                        let a = try await withTimeout(wait) {
                            try await ch.next { ($0.t == "cosign_partial" || $0.t == "cosign_none") && $0["id"] as? String == ask }
                        }
                        guard a.t == "cosign_partial" else { return nil }
                        let shares = try shareWithCosigner(share: stored.share, id: id)
                        let u = try stored.vault.unlock(publicShares: try shares.publicShares(),
                                                        partials: [mine, try a.bytes("partial")])
                        return (u, id, a["near"] as? String ?? "")
                    } catch { return nil }
                }
            }
            for await r in group { if let r { group.cancelAll(); return (r.0, r.1, r.2) } }
            return nil
        }
    }

    /// Asks each co-signer session for its piece of `entry`'s code and joins
    /// the first with `mine`. Nil after `Cosign.wait` seconds with none.
    static func code(_ sessions: [(id: UInt8, ch: SecureChannel)], entry: String, mine: Totp, mark: String? = nil,
                     wait: Double = Cosign.wait) async -> (totp: Totp, cosigner: UInt8)? {
        guard !sessions.isEmpty else { return nil }
        let ask = UUID().uuidString
        return await withTaskGroup(of: (Totp, UInt8)?.self) { group in
            for (id, ch) in sessions {
                group.addTask {
                    do {
                        var m: JSON = ["t": "cosign_code", "id": ask, "entry": entry]
                        if let mark, !mark.isEmpty { m["mark"] = mark }
                        try ch.send(m)
                        let a = try await withTimeout(wait) {
                            try await ch.next { ($0.t == "cosign_piece" || $0.t == "cosign_none") && $0["id"] as? String == ask }
                        }
                        guard a.t == "cosign_piece", let theirs = CodePieces.totp(a["totp"]), theirs.piece == id else { return nil }
                        return (try totpJoin(mine: mine, theirs: theirs), id)
                    } catch { return nil }
                }
            }
            for await r in group { if let r { group.cancelAll(); return r } }
            return nil
        }
    }

    /// What an unlocked owner device sends co-signer `id`: its pieces of
    /// every split code, by entry id, naming no site.
    /// `mark`: the vault they are of. A co-signer of two of this device's
    /// vaults keeps them for that one, and never in place of the other's.
    /// `vaultKey`: the vault's public key, which the co-signer knows it by
    /// whatever marks it was told.
    static func pieces(_ unlocked: UnlockedVault, entries: [Entry], id: UInt8, mark: String? = nil,
                       vaultKey: Data? = nil) throws -> JSON {
        let list = try unlocked.cosignerPieces(entries: entries, id: id)
        var m: JSON = ["t": "cosign_pieces", "pieces": list.map { ["entry": $0.entryId, "totp": CodePieces.json($0.piece)] as JSON }]
        if let mark, !mark.isEmpty { m["mark"] = mark }
        if let vaultKey { m["vault_key"] = Wire.b64(vaultKey) }
        return m
    }
}

// MARK: - Adding one

/// The challenges a co-signer answers: the real vault's and its decoy's,
/// in random order (it cannot tell them apart).
func cosignChallenges(_ stored: StoredVault, decoy: Vault?) -> [Data] {
    ([try? stored.vault.unlockChallenge(), try? decoy?.unlockChallenge()].compactMap { $0 }).shuffled()
}

/// The owner's side of adding a co-signer: the host, with the other device
/// that already answered its unlock QR on `other`.
enum CosignHost {
    struct Added: @unchecked Sendable {
        let entry: CosignerEntry
    }

    /// The second of the two members that make the new share: the vault's
    /// other device, over the link an unlock left open or after its scan, or
    /// the emergency key held here (a one-device vault).
    private struct Helper: Sendable {
        let id: UInt8
        /// Its part for the co-signer, sealed to the co-signer's key.
        let part: @Sendable (_ new: UInt8, _ seed: Data, _ key: Data, _ pin: Data, _ name: String) async throws -> Data
        /// Returns only by throwing: it left.
        let gone: @Sendable () async throws -> Void
        let done: @Sendable (CosignerEntry) -> Void
        let failed: @Sendable (Error) -> Void
    }

    /// Adds a co-signer to the open vault. The second member is `key` (the
    /// emergency key, in hand), else the first of `links` whose device is
    /// ready, else the device that scans the unlock QR (`showOtherQR`).
    /// Then the `cosign` offer (`showQR`: as a QR, or sent to the watch);
    /// both parts, sealed to the co-signer's key, go to it.
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                    decoy: Vault?, entries: [Entry], unlocked: UnlockedVault?, kept: [CosignerEntry],
                    links: [Link] = [], key: KeyShare? = nil,
                    showOtherQR: (String) -> Void, showQR: (String) -> Void) async throws -> Added {
        // The lowest id neither in this device's shares nor kept (removed ones too: never reused).
        var id = try nextCosignerId(share: stored.share)
        let taken = Set(kept.map(\.id))
        while taken.contains(id) { id += 1 }
        guard Cosign.validId(Int(id)) else { throw ProtocolError.unexpected("too many co-signers") }
        let seed = newEnrollSeed()
        let helper: Helper
        if let key {
            helper = inHand(key, stored: stored)
        } else if let unlocked, let l = await linked(links, stored: stored, unlocked: unlocked, id: id, seed: seed) {
            helper = l
        } else {
            helper = try await scanned(server: server, identity: identity, stored: stored, id: id, seed: seed, showQR: showOtherQR)
        }
        do {
            return try await enroll(server: server, identity: identity, stored: stored, helper: helper, id: id, seed: seed,
                                    decoy: decoy, entries: entries, unlocked: unlocked, showQR: showQR)
        } catch {
            helper.failed(error)
            throw error
        }
    }

    private static func inHand(_ key: KeyShare, stored: StoredVault) -> Helper {
        Helper(id: key.deviceId(), part: { new, seed, to, _, _ in
            let p = Data([stored.deviceId, key.deviceId()].sorted())
            return try sealEnrollPart(part: try enrollPart(share: key, participants: p, newId: new, seed: seed), cosignerKey: to)
        }, gone: { while true { try await Task.sleep(nanoseconds: 3_600_000_000_000) } }, done: { _ in }, failed: { _ in })
    }

    /// The first linked device that says it is ready. An older one says
    /// nothing, and then the scan does it.
    private static func linked(_ links: [Link], stored: StoredVault, unlocked: UnlockedVault, id: UInt8, seed: Data) async -> Helper? {
        for l in links where l.isOpen && l.peerId != stored.deviceId && stored.deviceIds.contains(l.peerId) {
            let run = UUID().uuidString, host = stored.deviceId
            func next(_ type: String, _ seconds: Double) async throws -> JSON {
                let m = try await withTimeout(seconds) {
                    try await l.cosignReplies.next { $0["run"] as? String == run && ($0.t == type || $0.t == "cosign_none") }
                }
                guard m.t == type else { throw ProtocolError.denied }
                return m
            }
            do {
                try l.channel.send(["t": "cosign_request", "run": run, "id": Int(id), "seed": Wire.b64(seed)])
                let nonce = try await next("cosign_ready", 3).bytes("nonce")
                return Helper(id: l.peerId, part: { new, seed, key, pin, name in
                    let proof = unlocked.cosignProof(request: CosignLinkHelp.request(nonce: nonce, id: new, host: host, seed: seed, key: key, pin: pin))
                    try l.channel.send(["t": "cosign_key", "run": run, "key": Wire.b64(key), "pin": Wire.b64(pin), "name": name, "proof": Wire.b64(proof)])
                    return try await next("cosign_part", 15).bytes("part")
                }, gone: { _ = try await l.cosignReplies.next { _ in false } },
                done: { try? l.channel.send(["t": "cosign_done", "run": run, "cosigner": $0.json]) },
                failed: { _ in try? l.channel.send(["t": "cosign_end", "run": run]) })
            } catch { Log.net("co-signer: \(l.peerName) over the link: \(error)") }
        }
        return nil
    }

    private static func scanned(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, id: UInt8, seed: Data,
                                showQR: (String) -> Void) async throws -> Helper {
        let first = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: stored.deviceId),
                                     admits: { _ in true })
        showQR(try server.qrText(first, vaultName: stored.name))
        let other: SecureChannel
        do { other = try await first.accept() } catch { server.withdraw(first); throw error }
        do {
            guard let otherId = stored.roster.id(of: other.session.peerIdentity()), stored.deviceIds.contains(otherId),
                  otherId != stored.deviceId else { throw VultiError.UnknownDevice }
            try other.send(["t": "cosign_request", "challenge": Wire.b64(try stored.vault.unlockChallenge()), "id": Int(id), "seed": Wire.b64(seed)])
            let ready = try await withTimeout(120) { try await other.next { $0.t == "cosign_ready" || $0.t == "denied" } }
            guard ready.t == "cosign_ready" else { throw ProtocolError.denied }
            return Helper(id: otherId, part: { _, _, key, pin, name in
                try other.send(["t": "cosign_key", "key": Wire.b64(key), "pin": Wire.b64(pin), "name": name])
                return try await withTimeout(30) { try await other.next("cosign_part") }.bytes("part")
            }, gone: { _ = try await other.next("never") },
            done: { try? other.send(["t": "cosign_done", "cosigner": $0.json]) },
            failed: { other.fail($0.reason) })
        } catch {
            other.fail(error.reason)
            throw error
        }
    }

    private static func enroll(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, helper: Helper,
                               id: UInt8, seed: Data, decoy: Vault?, entries: [Entry], unlocked: UnlockedVault?,
                               showQR: (String) -> Void) async throws -> Added {
        let offer = try server.offer(.cosign, identity: identity, allowedPeers: nil, admits: { _ in true })
        // Like a share code: never the vault's name.
        showQR(server.shareQRText(offer))
        let ch: SecureChannel
        do {
            ch = try await withThrowingTaskGroup(of: SecureChannel.self) { g in
                g.addTask { try await offer.accept() }
                // The other device leaving ends it.
                g.addTask { try await helper.gone(); throw ProtocolError.closed }
                defer { g.cancelAll() }
                return try await g.next()!
            }
        } catch { server.withdraw(offer); throw error }
        do {
            let hello = try await withTimeout(60) { try await ch.next("cosign_hello") }
            let key = try hello.bytes("key"), pin = ch.session.peerIdentity()
            guard key.count == 65 else { throw ProtocolError.malformed("key") }
            let cosignerName = DeviceNames.clean(hello["name"] as? String) ?? DeviceNames.fallback
            let theirs = try await helper.part(id, seed, key, pin, cosignerName)
            let participants = Data([stored.deviceId, helper.id].sorted())
            let mine = try sealEnrollPart(part: try enrollPart(share: stored.share, participants: participants, newId: id, seed: seed),
                                          cosignerKey: key)
            let pieces = try unlocked.map { try $0.cosignerPieces(entries: entries, id: id) } ?? []
            var msg = CosignEnrollMessage(id: id, publicShares: try stored.share.publicShares(),
                                          parts: [mine, theirs],
                                          challenges: cosignChallenges(stored, decoy: decoy),
                                          owners: stored.roster.filter { stored.deviceIds.contains($0.key) },
                                          names: stored.names.all, vaultKey: stored.vaultPublicKey, pieces: pieces)
            // The mark its asks will name the vault by (never the decoy's: that one is learned at its unlock).
            if !stored.isDecoy { msg.mark = (try? stored.vault.toBytes()).map(ShareOps.mark) }
            try ch.send(msg.json)
            _ = try await withTimeout(30) { try await ch.next("cosign_saved") }
            ch.closeSoon()
            let entry = CosignerEntry(id: id, pin: pin, key: key, name: cosignerName,
                                      at: Int64(VaultOps.now()), epoch: stored.share.epoch())
            helper.done(entry)
            return Added(entry: entry)
        } catch {
            ch.fail(error.reason)
            throw error
        }
    }
}

/// The other owner device's side over an open link (docs/APP-PROTOCOL.md
/// "Adding one"): both devices have the vault open, so nobody is asked
/// anything. A link may have opened on the other's word that it is unlocked:
/// it shows that with a proof only an open vault can make, over a number
/// made here, before this device's part goes to it.
final class CosignLinkHelp: @unchecked Sendable {
    static let messages: Set<String> = ["cosign_request", "cosign_key", "cosign_done", "cosign_end"]

    private struct Run { let run: String; let id: UInt8; let seed: Data; let nonce: Data; var key: Data?; var pin: Data? }
    private let stored: StoredVault
    private let unlocked: UnlockedVault
    private let host: UInt8
    private let keep: @Sendable (CosignerEntry) -> Void
    private let lock = NSLock()
    private var run: Run?

    /// Nil where it never helps: in the decoy vault, or for a device that is not one of the vault's.
    init?(stored: StoredVault, unlocked: UnlockedVault, host: UInt8, keep: @escaping @Sendable (CosignerEntry) -> Void) {
        guard !stored.isDecoy, host != stored.deviceId, stored.deviceIds.contains(host) else { return nil }
        self.stored = stored; self.unlocked = unlocked; self.host = host; self.keep = keep
    }

    /// What the proof is over.
    static func request(nonce: Data, id: UInt8, host: UInt8, seed: Data, key: Data, pin: Data) -> Data {
        nonce + Data([id, host]) + seed + key + pin
    }

    /// The answer to one of `messages`, if it has one.
    func answer(_ m: JSON) -> JSON? {
        guard let name = m["run"] as? String, (1...64).contains(name.count) else { return nil }
        do { return try step(m, name) } catch {
            Log.net("co-signer: not helped over the link: \(error)")
            lock.withLock { run = nil }
            return ["t": "cosign_none", "run": name]
        }
    }

    private func step(_ m: JSON, _ name: String) throws -> JSON? {
        if m.t == "cosign_request" {
            let seed = try m.bytes("seed"), nonce = Wire.random(32)
            guard seed.count == 32 else { throw ProtocolError.malformed("seed") }
            let r = Run(run: name, id: try Cosign.id(m), seed: seed, nonce: nonce)
            lock.withLock { run = r }
            return ["t": "cosign_ready", "run": name, "nonce": Wire.b64(nonce)]
        }
        guard var r = lock.withLock({ run }), r.run == name else { throw ProtocolError.unexpected(m.t) }
        switch m.t {
        case "cosign_key":
            let key = try m.bytes("key"), pin = try m.bytes("pin")
            // One part for one request.
            guard r.key == nil, key.count == 65, Pin.valid(pin) else { throw ProtocolError.malformed("cosign_key") }
            guard unlocked.cosignProofOk(request: Self.request(nonce: r.nonce, id: r.id, host: host, seed: r.seed, key: key, pin: pin),
                                         proof: try m.bytes("proof")) else { throw ProtocolError.mismatch("co-signer proof") }
            let part = try sealEnrollPart(part: try enrollPart(share: stored.share, participants: Data([stored.deviceId, host].sorted()),
                                                               newId: r.id, seed: r.seed), cosignerKey: key)
            r.key = key; r.pin = pin
            lock.withLock { run = r }
            return ["t": "cosign_part", "run": name, "part": Wire.b64(part)]
        case "cosign_done":
            guard let e = CosignerEntry(json: m["cosigner"]), e.id == r.id, e.key == r.key, e.pin == r.pin else { throw ProtocolError.mismatch("co-signer") }
            lock.withLock { run = nil }
            keep(e)
            return nil
        default:
            lock.withLock { run = nil }
            return nil
        }
    }
}

/// What two linked devices tell each other of the vault's co-signers
/// (docs/APP-PROTOCOL.md "Gossip"), with a proof only an open vault can make:
/// a link may have opened on the other's word that it is unlocked, and a
/// record taken from a locked device could add a co-signer of a thief's.
struct CosignNews: @unchecked Sendable {
    let main: SharedContainer
    let unlocked: UnlockedVault

    /// What the proof is over: 32 bytes, so never a `CosignLinkHelp.request`.
    static func request(_ list: Data) -> Data { Data(SHA256.hash(data: Data("vulti/cosigners/v1".utf8) + list)) }

    /// Nil with nothing to tell.
    func message() -> JSON? {
        let fields = main.cosignFields()
        guard !fields.isEmpty, let list = try? Wire.json(fields) else { return nil }
        return ["t": "cosigners", "list": Wire.b64(list), "proof": Wire.b64(unlocked.cosignProof(request: Self.request(list)))]
    }

    /// True when it changed what this device keeps.
    func hear(_ m: JSON) -> Bool {
        guard let list = try? m.bytes("list"), let proof = try? m.bytes("proof"),
              unlocked.cosignProofOk(request: Self.request(list), proof: proof), let j = try? Wire.parse(list) else { return false }
        return main.hearCosign(j)
    }
}

/// The other owner device's side after a scan: it scanned the host's unlock
/// QR and the first message was `cosign_request`.
enum CosignSurvivor {
    /// `approve`: take part, for the host named (the scan is the approval).
    /// Then this device's part, sealed to the co-signer's key as the host
    /// gives it. Returns the new entry.
    static func take(_ ch: SecureChannel, stored: StoredVault, host: UInt8, request: JSON,
                     approve: @Sendable () async throws -> Bool) async throws -> CosignerEntry {
        func next(_ type: String, _ seconds: Double) async throws -> JSON {
            try await withTimeout(seconds) { try await ch.next(type) }
        }
        let id = try Cosign.id(request)
        let seed = try request.bytes("seed")
        guard try await approve() else { try? ch.send(["t": "denied"]); ch.closeSoon(); throw ProtocolError.denied }
        try ch.send(["t": "cosign_ready"])
        let k = try await next("cosign_key", 180)
        let key = try k.bytes("key"), pin = try k.bytes("pin")
        guard key.count == 65, Pin.valid(pin) else { throw ProtocolError.malformed("cosign_key") }
        let participants = Data([stored.deviceId, host].sorted())
        let part = try sealEnrollPart(part: try enrollPart(share: stored.share, participants: participants, newId: id, seed: seed),
                                      cosignerKey: key)
        try ch.send(["t": "cosign_part", "part": Wire.b64(part)])
        let done = try await next("cosign_done", 60)
        guard let entry = CosignerEntry(json: done["cosigner"]), entry.id == id, entry.key == key, entry.pin == pin else {
            throw ProtocolError.mismatch("co-signer")
        }
        ch.closeSoon()
        return entry
    }
}

// MARK: - After a key change

enum CosignAfterKeyChange {
    /// Run by both participants of a reshare once they hold their new
    /// shares: each seals its part for every live co-signer. `seeds` comes
    /// from the reshare's host (one per co-signer). Returns this device's
    /// sealed parts by co-signer id.
    static func parts(newShare: KeyShare, participants: [UInt8], seeds: [UInt8: Data],
                      cosigners: [CosignerEntry]) -> [UInt8: Data] {
        var out: [UInt8: Data] = [:]
        let p = Data(participants.sorted())
        for c in CosignerBook.live(cosigners) {
            guard let seed = seeds[c.id],
                  let part = try? enrollPart(share: newShare, participants: p, newId: c.id, seed: seed),
                  let sealed = try? sealEnrollPart(part: part, cosignerKey: c.key) else { continue }
            out[c.id] = sealed
        }
        return out
    }

    /// What waits for each co-signer, from both participants' parts.
    static func waiting(newShare: KeyShare, mine: [UInt8: Data], theirs: [UInt8: Data],
                        owners: [UInt8: Data], names: [UInt8: String]) -> [UInt8: CosignWaiting] {
        guard let pub = try? newShare.publicShares() else { return [:] }
        var out: [UInt8: CosignWaiting] = [:]
        for (id, a) in mine { if let b = theirs[id] {
            out[id] = CosignWaiting(epoch: newShare.epoch(), publicShares: pub, parts: [a, b],
                                    vaultKey: newShare.vaultPublicKey(), owners: owners, names: names)
        } }
        return out
    }
}
