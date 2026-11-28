// Setup (`pair` sessions) from docs/APP-PROTOCOL.md v3. The Mac always
// hosts and is device 1; the phones become 2 and 3 in the order they scan.
// There is nothing for the user to confirm. UI-free: the apps and the
// loopback harness drive it through hooks.
import Foundation

struct SetupHostHooks {
    /// A QR to show for phone slot `slot` (2 or 3).
    var showQR: (_ slot: UInt8, _ qr: String) -> Void = { _, _ in }
    /// The phone for `slot` is paired (after `assigned`).
    var paired: (_ slot: UInt8) -> Void = { _ in }
    /// Who has joined so far (the Mac from the start).
    var progress: (_ p: JoinProgress) -> Void = { _ in }
}

enum SetupHost {
    struct Result: @unchecked Sendable {
        let stored: StoredVault
        /// The Mac created the vault, so it opens it straight away.
        let unlocked: UnlockedVault
    }

    /// Runs the whole three-device setup of the vault called `name`, whose
    /// (empty) slot on this Mac is `slot`. On success the vault has been
    /// saved to `store` and `done` sent to both phones.
    static func run(server: HostServer, identity: IdentityKeyProvider, store: VaultStore,
                    name: String, slot: VaultSlot, decoySlot: VaultSlot? = nil, deviceName: String? = nil,
                    hooks: SetupHostHooks) async throws -> Result {
        var channels: [UInt8: SecureChannel] = [:]
        var offer: HostServer.Offer?
        var relays: [Task<Void, Never>] = []
        let abort = Abort(server: server)
        do {
            let setupId = Wire.random(16)
            let me = try SetupSession(deviceId: 1, context: setupId)
            let myIdentity = try identity.publicKey()

            // Steps 1-3: pair two phones in turn.
            let name = try normalizeVaultName(name: name)
            var join = JoinProgress().with(1, deviceName)
            hooks.progress(join)
            for slot: UInt8 in [2, 3] {
                let o = try server.offer(.pair, identity: identity, allowedPeers: nil)
                offer = o
                abort.offer = o
                hooks.showQR(slot, try qrWithVault(qr: o.qr, vaultName: name))
                let ch = try await o.accept()
                offer = nil
                abort.offer = nil
                channels[slot] = ch
                // If any phone drops, abort everything rather than wait.
                abort.add(ch)
                let confirmed = try await ch.next("confirmed")
                let peer = ch.session.peerIdentity()
                guard peer != myIdentity, !channels.filter({ $0.key != slot }).values
                    .contains(where: { $0.session.peerIdentity() == peer }) else {
                    throw ProtocolError.mismatch("device already paired")
                }
                join = join.with(slot, confirmed["name"] as? String)
                try ch.send(["t": "assigned", "device_id": Int(slot), "setup_id": Wire.b64(setupId),
                             "names": JoinProgress.wire(join.joined)])
                hooks.paired(slot)
                hooks.progress(join)
            }
            let c2 = channels[2]!, c3 = channels[3]!

            // Step 4: roster.
            let roster: [UInt8: Data] = [1: myIdentity, 2: c2.session.peerIdentity(), 3: c3.session.peerIdentity()]
            let rosterMsg: JSON = ["t": "roster", "devices": Wire.idMap(roster), "names": JoinProgress.wire(join.joined)]
            try c2.send(rosterMsg)
            try c3.send(rosterMsg)

            // Peer link and peer shares: relay 2 <-> 3 without interpreting `m`.
            relays = [relay(from: 2, c2, to: 3, c3), relay(from: 3, c3, to: 2, c2)]

            // Step 8: dealings.
            let d2 = try await c2.next("dealing").bytes("dealing")
            let d3 = try await c3.next("dealing").bytes("dealing")
            let dealings: [UInt8: Data] = [1: try me.dealing(), 2: d2, 3: d3]
            let dealingsMsg: JSON = ["t": "dealings", "dealings": Wire.idMap(dealings)]
            try c2.send(dealingsMsg)
            try c3.send(dealingsMsg)

            // Step 9: private shares Mac <-> phones.
            for (id, ch) in [(UInt8(2), c2), (UInt8(3), c3)] {
                try ch.send(["t": "share", "from": 1, "share": Wire.b64(try me.shareFor(recipient: id))])
            }
            var mine: [UInt8: Data] = [1: try me.shareFor(recipient: 1)]
            for (id, ch) in [(UInt8(2), c2), (UInt8(3), c3)] {
                let m = try await ch.next("share")
                guard try m.deviceId("from") == id else { throw ProtocolError.mismatch("share sender") }
                mine[id] = try m.bytes("share")
            }

            // Step 10: finalize and compare vault keys.
            let share = try me.finalize(dealings: ordered(dealings), sharesForMe: mine)
            let vaultKey = share.vaultPublicKey()
            for ch in [c2, c3] {
                let ready = try await ch.next("ready")
                guard try ready.bytes("vault_key") == vaultKey else { throw ProtocolError.mismatch("vault key") }
            }

            // Step 11: vault.
            let created = try createVaultUnlocked(share: share)
            let vault = created.vault
            // Its decoy vault: what opens on every device for any other name.
            let decoy = try created.unlocked.createDecoy(share: share)
            let log = VaultLog()
            let now = VaultOps.now()
            let record = try decoyEntry(state: DecoyState(vault: try decoy.toBytes(), ids: [], createdAt: now, updatedAt: now))
            _ = log.add(sealed: try created.unlocked.sealEntry(vault: vault, entry: record))
            let vaultMsg: JSON = ["t": "vault", "vault": Wire.b64(try vault.toBytes()),
                                  "decoy": Wire.b64(try decoy.toBytes())]
            try c2.send(vaultMsg)
            try c3.send(vaultMsg)

            // Step 12: done; save when sent.
            let stored = StoredVault(name: name, slot: slot, deviceId: 1, roster: roster, vault: vault, share: share,
                                     log: log, names: NameBook(join.heard(except: 1)), decoySlot: decoySlot)
            relays.forEach { $0.cancel() }
            try c2.send(["t": "done"])
            try c3.send(["t": "done"])
            try store.saveSetup(stored, decoy: decoy)
            c2.closeSoon()
            c3.closeSoon()
            hooks.progress(join.completed())
            return Result(stored: stored, unlocked: created.unlocked)
        } catch {
            if let offer { server.withdraw(offer) }
            relays.forEach { $0.cancel() }
            let reason = (error as? LocalizedError)?.errorDescription ?? "\(error)"
            channels.values.forEach { $0.fail(reason) }
            throw error
        }
    }

    static func relay(from: UInt8, _ src: SecureChannel, to: UInt8, _ dst: SecureChannel) -> Task<Void, Never> {
        Task.detached {
            while !Task.isCancelled {
                do {
                    let m = try await src.next("relay")
                    guard try m.deviceId("to") == to else { throw ProtocolError.malformed("relay to \(m["to"] ?? "")") }
                    try dst.send(["t": "relay", "from": Int(from), "m": try m.object("m")])
                } catch {
                    if case ProtocolError.cancelled = error { return }
                    // Errors on the connection itself surface in the main flow.
                    if src.mailbox.failed == nil { src.mailbox.fail(error) }
                    return
                }
            }
        }
    }
}

/// Fails every channel's mailbox (and the open offer) when one fails, so
/// the main flow never waits on a device that is still fine for a message
/// that will never come because the other one dropped.
final class Abort: @unchecked Sendable {
    let server: HostServer
    private let lock = NSLock()
    private var channels: [SecureChannel] = []
    private var _offer: HostServer.Offer?
    init(server: HostServer) { self.server = server }

    var offer: HostServer.Offer? {
        get { lock.lock(); defer { lock.unlock() }; return _offer }
        set { lock.lock(); _offer = newValue; lock.unlock() }
    }

    func add(_ ch: SecureChannel) {
        lock.lock(); channels.append(ch); lock.unlock()
        ch.mailbox.onFail = { [weak self] e in self?.fire(e) }
    }

    private func fire(_ e: Error) {
        lock.lock(); let all = channels; let o = _offer; lock.unlock()
        if let o { server.withdraw(o) }
        all.forEach { $0.mailbox.fail(e) }
    }
}

/// Dealings in device-id order.
func ordered(_ map: [UInt8: Data]) -> [Data] { map.sorted { $0.key < $1.key }.map(\.value) }

struct SetupGuestHooks {
    /// The Mac answered and assigned this phone its id (2 or 3).
    var assigned: (_ deviceId: UInt8) -> Void = { _ in }
    /// Both phones are paired; the vault is being created.
    var creating: () -> Void = {}
    /// Who has joined so far, as the Mac said.
    var progress: (_ p: JoinProgress) -> Void = { _ in }
}

enum SetupGuest {
    /// Answers a scanned setup QR (`qr` and `name` from `splitQr`) and runs
    /// setup to the Mac's `done`. `slot` is this phone's empty slot for
    /// `name`. Returns the new vault state WITHOUT saving it; the caller
    /// saves it (`VaultStore.saveSetup`), so a failure leaves nothing behind.
    struct Result: @unchecked Sendable {
        let stored: StoredVault
        /// The vault's decoy vault, to store in the decoy slot.
        let decoy: Vault?
    }

    static func run(qr: String, name: String, slot: VaultSlot, decoySlot: VaultSlot? = nil, deviceName: String? = nil,
                    identity: IdentityKeyProvider, locator: HostLocator,
                    hooks: SetupGuestHooks) async throws -> Result {
        let info = try readOffer(qr: qr)
        guard info.purpose == .pair else { throw ProtocolError.unexpected("not a setup QR") }
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: nil)
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            let myIdentity = try identity.publicKey()
            guard ch.session.peerIdentity() == info.identity else { throw ProtocolError.mismatch("Mac identity") }

            // Step 1: nothing to confirm; this phone's name for the picture.
            var confirmed: JSON = ["t": "confirmed"]
            if let n = DeviceNames.clean(deviceName) { confirmed["name"] = n }
            try ch.send(confirmed)

            // Step 2: id and setup id.
            let assigned = try await ch.next("assigned")
            let me = try assigned.deviceId("device_id")
            guard me == 2 || me == 3 else { throw ProtocolError.malformed("device id \(me)") }
            let setupId = try assigned.bytes("setup_id")
            hooks.assigned(me)
            var join = JoinProgress().with(1, nil).merging(JoinProgress.parse(assigned["names"])).with(me, deviceName)
            hooks.progress(join)
            let other: UInt8 = me == 2 ? 3 : 2

            // Step 4: roster.
            let rosterMsg = try await ch.next("roster")
            let roster = try Wire.parseIdMap(rosterMsg["devices"], field: "devices")
            guard Set(roster.keys) == [1, 2, 3] else { throw ProtocolError.malformed("roster ids") }
            guard roster[1] == ch.session.peerIdentity() else { throw ProtocolError.mismatch("roster Mac key") }
            guard roster[me] == myIdentity else { throw ProtocolError.mismatch("roster own key") }
            guard Set(roster.values).count == 3 else { throw ProtocolError.mismatch("duplicate keys in roster") }
            join = join.merging(JoinProgress.parse(rosterMsg["names"])).with(other, nil)
            hooks.creating()
            hooks.progress(join)

            // Steps 5-7: peer link to the other phone, relayed by the Mac.
            let peer = try await peerLink(ch, me: me, other: other, roster: roster, identity: identity)

            // Step 8: dealings.
            let setup = try SetupSession(deviceId: me, context: setupId)
            let myDealing = try setup.dealing()
            try ch.send(["t": "dealing", "dealing": Wire.b64(myDealing)])
            let dealings = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
            guard Set(dealings.keys) == [1, 2, 3], dealings[me] == myDealing else {
                throw ProtocolError.mismatch("dealings")
            }

            // Step 9: private shares.
            try ch.send(["t": "share", "from": Int(me), "share": Wire.b64(try setup.shareFor(recipient: 1))])
            let peerShare: JSON = ["t": "share", "from": Int(me), "share": Wire.b64(try setup.shareFor(recipient: other))]
            try sendPeer(ch, to: other, peer: peer, peerShare)
            var mine: [UInt8: Data] = [me: try setup.shareFor(recipient: me)]
            let fromHost = try await ch.next("share")
            guard try fromHost.deviceId("from") == 1 else { throw ProtocolError.mismatch("Mac share sender") }
            mine[1] = try fromHost.bytes("share")
            let fromPeer = try await nextPeer(ch, from: other, peer: peer)
            guard fromPeer.t == "share", try fromPeer.deviceId("from") == other else {
                throw ProtocolError.unexpected("peer sent \(fromPeer.t)")
            }
            mine[other] = try fromPeer.bytes("share")

            // Step 10: finalize, ready.
            let share = try setup.finalize(dealings: ordered(dealings), sharesForMe: mine)
            try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

            // Step 11: vault.
            let vaultMsg = try await ch.next("vault")
            let vault = try Vault.fromBytes(bytes: try vaultMsg.bytes("vault"))
            let decoy = vaultMsg["decoy"] == nil ? nil : try Vault.fromBytes(bytes: try vaultMsg.bytes("decoy"))
            let stored = StoredVault(name: try normalizeVaultName(name: name), slot: slot, deviceId: me, roster: roster,
                                     vault: vault, share: share, log: VaultLog(),
                                     names: NameBook(join.heard(except: me)), decoySlot: decoySlot)

            // Step 12: the Mac's done.
            _ = try await ch.next("done")
            ch.close()
            hooks.progress(join.completed())
            return Result(stored: stored, decoy: decoy)
        } catch {
            ch.fail((error as? LocalizedError)?.errorDescription ?? "\(error)")
            throw error
        }
    }

    static func peerLink(_ ch: SecureChannel, me: UInt8, other: UInt8, roster: [UInt8: Data],
                                 identity: IdentityKeyProvider) async throws -> SecureSession {
        // The lower id makes the offer (device 2 in setup).
        if me < other {
            let initiator = try SessionInitiator(purpose: .pair, identity: identity)
            try relay(ch, to: other, ["t": "peer_offer", "qr": initiator.qr()])
            let r = try await nextRelay(ch, from: other, type: "peer_response")
            let done = try initiator.finish(response: try r.bytes("response"), allowedPeers: [roster[other]!])
            try relay(ch, to: other, ["t": "peer_finish", "finish": Wire.b64(done.finishMessage)])
            return done.session
        } else {
            let o = try await nextRelay(ch, from: other, type: "peer_offer")
            let qr = try o.string("qr")
            guard try readOffer(qr: qr).purpose == .pair else { throw ProtocolError.unexpected("peer offer purpose") }
            let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: [roster[other]!])
            try relay(ch, to: other, ["t": "peer_response", "response": Wire.b64(responder.response())])
            let f = try await nextRelay(ch, from: other, type: "peer_finish")
            return try responder.complete(finishMessage: try f.bytes("finish"))
        }
    }

    static func relay(_ ch: SecureChannel, to: UInt8, _ m: JSON) throws {
        try ch.send(["t": "relay", "to": Int(to), "m": m])
    }

    /// Takes the next relayed message of `type` from `from`; returns `m`.
    static func nextRelay(_ ch: SecureChannel, from: UInt8, type: String) async throws -> JSON {
        let env = try await ch.next { env in
            env.t == "relay" && (try? env.deviceId("from")) == from && (env["m"] as? JSON)?.t == type
        }
        return try env.object("m")
    }

    static func sendPeer(_ ch: SecureChannel, to: UInt8, peer: SecureSession, _ inner: JSON) throws {
        let c = try peer.seal(plaintext: try Wire.json(inner))
        try relay(ch, to: to, ["t": "peer", "c": Wire.b64(c)])
    }

    static func nextPeer(_ ch: SecureChannel, from: UInt8, peer: SecureSession) async throws -> JSON {
        let m = try await nextRelay(ch, from: from, type: "peer")
        return try Wire.parse(try peer.open(ciphertext: try m.bytes("c")))
    }
}
