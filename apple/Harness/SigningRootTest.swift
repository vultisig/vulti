// A key change with a device whose app is from before the signing root (0.1.6
// to 0.1.12): the shares it makes have no root, so SSH keys two devices sign
// with would stop working (docs/SPEC.md 6.31). Every device that would lose
// the root asks first, while no device has saved, and Cancel on one leaves
// all of them as they were.
import Foundation

/// The parts of a key change an old app plays, written from
/// docs/APP-PROTOCOL.md: its dealing has no `sign` and its parts no `s`.
enum OldApp {
    static func without(_ field: String, _ blob: Data) throws -> Data {
        var o = try Wire.parse(blob)
        guard o.removeValue(forKey: field) != nil else { throw ProtocolError.mismatch("no \(field) to leave out") }
        return try Wire.json(o)
    }
    static func dealing(_ s: ReshareSession) throws -> Data { try without("sign", s.dealing()) }
    static func part(_ s: ReshareSession, _ to: UInt8) throws -> Data { try without("s", s.shareFor(recipient: to)) }

    /// The device that scans: the survivor of Add device, or a guest of an export.
    static func scan(_ d: Device, qr: String, stored: StoredVault, locator: HostLocator) async throws {
        let responder = try SessionResponder(qr: qr, identity: d.identity, allowedPeers: stored.peers(except: stored.deviceId))
        let ch = try await HostConnector.connect(locator: locator, sid: try readOffer(qr: qr).sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        defer { ch.closeSoon() }
        let me = stored.deviceId
        let h = stored.roster.id(of: ch.session.peerIdentity())!
        let old = try stored.share.publicShares()
        let request = try await ch.next { $0.t == "add_request" || $0.t == "emergency_request" }
        var roster = stored.roster
        let share: KeyShare
        if request.t == "add_request" {
            let lost = thirdId(h, me)
            try ch.send(["t": "add_ready"])
            roster = try Wire.parseIdMap(try await ch.next("roster")["devices"], field: "devices")
            let peer = try await SetupGuest.peerLink(ch, me: me, other: lost, roster: roster, identity: d.identity)
            let two = Data([h, me].sorted())
            let s = try ReshareSession(current: stored.share, participants: two)
            let mine = try dealing(s)
            try ch.send(["t": "dealing", "dealing": Wire.b64(mine)])
            let all = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
            try ch.send(["t": "share", "from": Int(me), "share": Wire.b64(try part(s, h))])
            try SetupGuest.sendPeer(ch, to: lost, peer: peer, ["t": "share", "from": Int(me), "share": Wire.b64(try part(s, lost))])
            let theirs = try await ch.next("share").bytes("share")
            share = try reshareFinalize(deviceId: me, oldPublicShares: old, participants: two, dealings: ordered(all),
                                        sharesForMe: [me: try part(s, me), h: theirs])
        } else {
            try ch.send(["t": "emergency_ready"])
            let deal = try await ch.next("emergency_deal")
            let ids = Data((deal["participants"] as! [NSNumber]).map(\.uint8Value))
            let s = try ReshareSession(current: stored.share, participants: ids)
            var out: [UInt8: Data] = [:]
            for r in [UInt8](emergencyMembers(participants: ids)) where r != me { out[r] = try part(s, r) }
            try ch.send(["t": "dealing", "dealing": Wire.b64(try dealing(s)), "shares": Wire.idMap(out)])
            let m = try await ch.next("dealings")
            var mine = try Wire.parseIdMap(m["shares"], field: "shares")
            mine[me] = try part(s, me)
            share = try emergencyFinalize(deviceId: me, oldPublicShares: old, participants: ids,
                                          dealings: ordered(try Wire.parseIdMap(m["dealings"], field: "dealings")), sharesForMe: mine)
        }
        try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])
        _ = try await ch.next { $0.t == "add_commit" || $0.t == "emergency_commit" }
        if !stored.isDecoy { try d.store.reshared(stored, share: share, roster: roster, pending: []) }
        try ch.send(["t": "saved"].merging(EndUnlocked.savedField(stored, store: d.store)) { $1 })
        _ = try await ch.next("done")
    }

    /// Add device, host, up to where the host would let the new device save.
    /// Returns whether the other device said `ready`.
    static func hostAdd(_ d: Device, stored: StoredVault, survivor: (_ qr: String) -> Void, new: (_ qr: String) -> Void,
                        server: HostServer) async throws -> Bool {
        let h = stored.deviceId
        let o1 = try server.offer(.unlock, identity: d.identity, allowedPeers: stored.peers(except: h))
        survivor(try server.qrText(o1, vaultName: stored.name))
        let chS = try await o1.accept()
        let s = stored.roster.id(of: chS.session.peerIdentity())!, lost = thirdId(h, s)
        try chS.send(["t": "add_request", "challenge": Wire.b64(try stored.vault.unlockChallenge()), "host": d.name])
        _ = try await chS.next("add_ready")
        let o2 = try server.offer(.reshare, identity: d.identity, allowedPeers: nil)
        new(try server.qrText(o2, vaultName: stored.name))
        let chN = try await o2.accept()
        defer { chS.fail("the end of the test"); chN.fail("the end of the test") }
        _ = try await chN.next("confirmed")
        try chN.send(["t": "assigned", "device_id": Int(lost)])
        var roster = stored.roster
        roster[lost] = chN.session.peerIdentity()
        for ch in [chS, chN] {
            try ch.send(["t": "roster", "devices": Wire.idMap(roster), "public_shares": Wire.b64(try stored.share.publicShares())])
        }
        let relays = [SetupHost.relay(from: s, chS, to: lost, chN), SetupHost.relay(from: lost, chN, to: s, chS)]
        defer { relays.forEach { $0.cancel() } }
        let me = try ReshareSession(current: stored.share, participants: Data([h, s].sorted()))
        let all: [UInt8: Data] = [h: try dealing(me), s: try await chS.next("dealing").bytes("dealing")]
        for (id, ch) in [(s, chS), (lost, chN)] {
            try ch.send(["t": "dealings", "dealings": Wire.idMap(all)])
            try ch.send(["t": "share", "from": Int(h), "share": Wire.b64(try part(me, id))])
        }
        _ = try await chN.next("ready")
        return (try? await chS.next("ready")) != nil
    }
}

enum SigningRootTest {
    static let typed = "root vault", other = "another name"

    /// What each device holds: its share, in the vault's slot and in its decoy's.
    static func held(_ ds: [Device]) throws -> [Data] {
        try ds.flatMap { [try $0.load(typed)!.share.toBytes(), try $0.find(other).vault!.share.toBytes()] }
    }
    static func roots(_ ds: [Device]) throws -> [Bool] { try ds.map { try $0.load(typed)!.share.hasSigningRoot() } }

    static func run() async throws {
        print("---- a key change that would lose the signing root")
        let m = Device("Root Mac"), p = Device("Root Phone"), o = Device("Root Old"), n = Device("Root New")
        let all = [m, p, o]
        try await setUp(typed, host: m, guests: [p, o])
        check(try roots(all) == [true, true, true], "three devices, each with a share of the root")
        let key = try m.load(typed)!.share.sshNewKey()
        let pass = EmergencyForm.qr(passphrase: "correct horse battery")

        // Current devices only: the root stays, and nothing is asked.
        let clean = try await exportRun(host: m, typed: typed, guests: [p, o], form: pass)
        check(try clean.made != nil && all.allSatisfy { $0.rootAsks == 0 } && roots(all) == [true, true, true]
              && m.load(typed)!.share.sshPublicKey(keyId: key.keyId) == key.publicKey,
              "an export with current apps keeps the root and the keys made from it, and asks nothing")

        // Export with an old app: Cancel on a guest, then on the host.
        o.old = true
        let before = try held(all)
        for (who, d) in [("the scanning device", p), ("the host", m)] {
            all.forEach { $0.rootAsks = 0; $0.rootAnswer = true }
            d.rootAnswer = false
            let no = try await exportRun(host: m, typed: typed, guests: [p, o], form: pass)
            check(d.rootAsks == 1 && no.made == nil && no.guests.allSatisfy { if case .failure = $0 { return true }; return false },
                  "an export with an old app: \(who) asks before anyone saves; Cancel ends it on every device")
            check(try held(all) == before, "and every device holds the share it had, with the root")
        }
        all.forEach { $0.rootAsks = 0; $0.rootAnswer = true }
        let still = try await unlock(host: m, guest: p, vault: typed)
        still.lock()

        // The decoy vault asks the same, on both, and saves nothing.
        let decoy = try await exportRun(host: m, typed: other, guests: [p, o], form: pass)
        check(try decoy.made != nil && m.rootAsks == 1 && p.rootAsks == 1 && held(all) == before,
              "in the decoy vault both ask the same, and Continue saves nothing")

        // A device that leaves while the question is up ends the run; nobody waits for an answer that can do nothing.
        all.forEach { $0.rootAsks = 0 }
        m.rootWaits = true
        p.leaves = true
        let gone = try await exportRun(host: m, typed: typed, guests: [p, o], form: pass)
        m.rootWaits = false
        p.leaves = false
        check(try m.rootAsks == 1 && gone.made == nil && held(all) == before, "a device that leaves while the host asks ends the run, unanswered")

        // Add device with an old survivor: the host asks.
        all.forEach { $0.rootAsks = 0 }
        m.rootAnswer = false
        let refused = try await addDeviceRun(host: m, typed: typed, survivor: o, newPhone: n)
        check(m.rootAsks == 1 && (refused.hostError as? ProtocolError) == .cancelled && refused.survivorError != nil && refused.newError != nil,
              "Add device with an old app: the host asks before the new device saves; Cancel ends it everywhere")
        check(try held(all) == before && !n.store.hasMain, "and the devices are as they were, the new one with no vault")
        // From the decoy vault it asks the same.
        let decoyAdd = try await addDeviceRun(host: m, typed: other, survivor: o, newPhone: n)
        check(try m.rootAsks == 2 && (decoyAdd.hostError as? ProtocolError) == .cancelled && held(all) == before,
              "from the decoy vault it asks the same, and Cancel ends the same")

        // An old host: the device that still has the vault asks, before its `ready`.
        for yes in [false, true] {
            p.rootAsks = 0
            p.rootAnswer = yes
            let ready = try await oldHost(o, survivor: p, new: n)
            check(try p.rootAsks == 1 && ready == yes && held(all) == before,
                  "Add device hosted by an old app: the other device asks before it says ready (\(yes ? "Continue" : "Cancel"): \(ready ? "ready" : "not ready"))")
        }

        // Continue: saved with no root. The next change with current apps makes a new one, for new keys only.
        all.forEach { $0.rootAsks = 0; $0.rootAnswer = true }
        let lost = try await exportRun(host: m, typed: typed, guests: [p, o], form: pass)
        check(try lost.made?.notConfirmed == nil && lost.made != nil && m.rootAsks == 1 && p.rootAsks == 1 && roots(all) == [false, false, false],
              "Continue on both: every device saves the new share, which has no root")
        o.old = false
        let next = try await exportRun(host: m, typed: typed, guests: [p, o], form: pass)
        check(try next.made != nil && m.rootAsks == 1 && p.rootAsks == 1 && roots(all) == [true, true, true]
              && m.load(typed)!.share.sshPublicKey(keyId: key.keyId) != key.publicKey,
              "with every app updated the next change makes a new root and asks nothing; keys from the old root do not come back")
    }

    static func oldHost(_ host: Device, survivor: Device, new: Device) async throws -> Bool {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let port = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [(host.name, ep(port))])
        let first = OneShot<String>(), second = OneShot<String>()
        let s = Task {
            let q = try splitQr(text: try await first.wait())
            _ = try await UnlockGuest.answer(qr: q.qr, identity: survivor.identity, stored: try survivor.find(q.vaultName).vault!,
                                             name: survivor.name, locator: loc, approve: { _ in true }, rename: nil,
                                             add: .init(store: survivor.store, identity: survivor.identity, adding: { _ in },
                                                        rootLoss: { await survivor.askRoot() }))
        }
        let n = Task {
            let q = try splitQr(text: try await second.wait())
            let f = try new.find(q.vaultName)
            _ = try await AddDeviceGuest.join(qr: q.qr, name: q.vaultName, slot: f.slot, decoySlot: f.decoySlot, store: new.store,
                                              identity: new.identity, locator: loc)
        }
        let ready = try await withTimeout(30) {
            try await OldApp.hostAdd(host, stored: try host.load(typed)!, survivor: { first.resolve($0) }, new: { second.resolve($0) }, server: server)
        }
        _ = try? await s.value
        _ = try? await n.value
        return ready
    }
}
