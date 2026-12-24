// Add device (docs/APP-PROTOCOL.md "Adding a device"): a new device takes
// the place of a lost one. Any device that has the vault hosts it, unlocked
// (id h); the other device that still has the vault scans first (id s), then
// the new device, which takes the lost device's id (the third one). The host
// and that device reshare their key shares to all three ids, so the lost
// device's share stops working and the new one gets one. The vault key, the
// entry key and every record stay as they are. UI-free, like setup.
import Foundation

enum AddDeviceError: Error, LocalizedError, Equatable {
    /// Every failure the user cannot act on, and the end of a run in the
    /// decoy vault.
    case failed
    /// The second QR was scanned by a device that is already in the vault.
    case notNew

    var errorDescription: String? {
        switch self {
        case .failed: return tr("Could not add the device")
        case .notNew: return tr("Scan with the new device")
        }
    }
}

/// The third of the ids 1, 2 and 3.
func thirdId(_ a: UInt8, _ b: UInt8) -> UInt8 { 6 - a - b }

/// The two devices that reshare, in id order.
private func pair(_ a: UInt8, _ b: UInt8) -> Data { Data([min(a, b), max(a, b)]) }

/// A reshare whose dealers include an app from before the signing root
/// (0.1.6 to 0.1.12): the new shares have none (docs/SPEC.md 6.31), and the
/// SSH keys two devices sign with stop working for good. Asked on every
/// device whose share would lose it, while no device has saved: a guest
/// before its `ready`, a host once it has them all and before it lets
/// anyone save. So Cancel on one leaves every device on the share it has.
enum SigningRoot {
    /// "Two-device SSH keys will stop working": Continue (true) or Cancel.
    typealias Ask = @Sendable () async throws -> Bool

    /// Asks if `new` lost the root `old` has. Cancel, and a device of
    /// `channels` that leaves meanwhile, end the run.
    static func check(_ old: KeyShare, _ new: KeyShare, _ channels: [SecureChannel], ask: @escaping Ask) async throws {
        guard old.hasSigningRoot(), !new.hasSigningRoot() else { return }
        let go = try await withThrowingTaskGroup(of: Bool.self) { group in
            group.addTask { try await ask() }
            // Takes no message: it ends only with the connection.
            for ch in channels { group.addTask { _ = try await ch.next { _ in false }; return false } }
            defer { group.cancelAll() }
            return try await group.next() ?? false
        }
        guard go else { throw ProtocolError.cancelled }
    }
}

/// The host's end of Add device: the id the new device took, and the vault
/// opened again here (docs/APP-PROTOCOL.md "Ending unlocked"); nil: left locked.
struct AddedOnHost: @unchecked Sendable {
    let lost: UInt8
    let opened: Reopened?
}

enum AddDeviceHost {
    /// `stored` is the unlocked vault; `decoyVault` its decoy vault's public
    /// material (`VaultContents.decoy.vault`), sent to the new device.
    /// `showQR` gets step 1 (the other device that has the vault) and step 2
    /// (the new device). Returns the id the new device took, and the vault
    /// opened with another device's partial at the end.
    @discardableResult
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, store: VaultStore,
                    decoyVault: Data?, name: String,
                    showQR: (_ step: UInt8, _ qr: String) -> Void,
                    working: @escaping @Sendable (_ title: String) -> Void = { _ in },
                    progress: (_ p: JoinProgress) -> Void = { _ in },
                    rootLoss: @escaping SigningRoot.Ask = { false }) async throws -> AddedOnHost {
        var channels: [SecureChannel] = []
        var offer: HostServer.Offer?
        var relays: [Task<Void, Never>] = []
        let abort = Abort(server: server)
        do {
            let myIdentity = try ownIdentity(identity: identity)
            let h = stored.deviceId
            var join = JoinProgress().with(h, name)
            progress(join)

            // 1. The other device that still has the vault: an unlock session.
            let o1 = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
            offer = o1
            showQR(1, try server.qrText(o1, vaultName: stored.name))
            let chS = try await o1.accept()
            offer = nil
            channels.append(chS)
            abort.add(chS)
            guard let s = stored.roster.id(of: chS.session.peerIdentity()),
                  s != h else { throw VultiError.UnknownDevice }
            let lost = thirdId(h, s)
            join = join.with(s, stored.names[s])
            join.newcomer = lost
            progress(join)
            var addRequest: JSON = ["t": "add_request", "challenge": Wire.b64(try stored.vault.unlockChallenge()), "host": name]
            let myTC = server.tailcat?.address
            if let myTC { addRequest["tc"] = myTC }
            try chS.send(addRequest)
            _ = try await chS.next("add_ready")

            // 2. The new device: unpinned, like setup.
            let o2 = try server.offer(.reshare, identity: identity, allowedPeers: nil)
            offer = o2
            abort.offer = o2
            showQR(2, try server.qrText(o2, vaultName: stored.name))
            let chN = try await o2.accept()
            offer = nil
            abort.offer = nil
            channels.append(chN)
            abort.add(chN)
            let confirmed = try await chN.next("confirmed")
            let newKey = chN.session.peerIdentity()
            guard !Pin.same(newKey, myIdentity), !Pin.same(newKey, stored.roster[s]) else { throw AddDeviceError.notNew }
            try chN.send(["t": "assigned", "device_id": Int(lost)])
            working(tr("Adding the new device"))
            join = join.with(lost, confirmed["name"] as? String)
            let newTC = Tailcat.address(confirmed["tc"])
            progress(join)

            // 3. The new roster, and the key shares as they are now.
            var roster = stored.roster
            roster[lost] = newKey
            let oldPublic = try stored.share.publicShares()
            var rosterMsg: JSON = ["t": "roster", "devices": Wire.idMap(roster), "public_shares": Wire.b64(oldPublic),
                                   "names": JoinProgress.wire(join.joined)]
            // The addresses this device knows: its own, the survivor's and
            // the new device's; never the lost device's.
            var tcs = stored.tcs.all.filter { $0.key == s }
            if let myTC { tcs[h] = myTC }
            if let newTC { tcs[lost] = newTC }
            if !tcs.isEmpty { rosterMsg["tcs"] = Tailcat.wire(tcs) }
            try chS.send(rosterMsg)
            try chN.send(rosterMsg)

            // 4. Peer link between the two guests, relayed.
            relays = [SetupHost.relay(from: s, chS, to: lost, chN), SetupHost.relay(from: lost, chN, to: s, chS)]

            // 5. Dealings: the host's and the other device's.
            let participants = pair(h, s)
            let me = try ReshareSession(current: stored.share, participants: participants)
            let dS = try await chS.next("dealing").bytes("dealing")
            let dealings: [UInt8: Data] = [h: try me.dealing(), s: dS]
            let dealingsMsg: JSON = ["t": "dealings", "dealings": Wire.idMap(dealings)]
            try chS.send(dealingsMsg)
            try chN.send(dealingsMsg)

            // 6. Private shares. The other device's share for the new device
            // goes over the peer link, never through the host in the clear.
            try chS.send(["t": "share", "from": Int(h), "share": Wire.b64(try me.shareFor(recipient: s))])
            try chN.send(["t": "share", "from": Int(h), "share": Wire.b64(try me.shareFor(recipient: lost))])
            var mine: [UInt8: Data] = [h: try me.shareFor(recipient: h)]
            let fromS = try await chS.next("share")
            guard try fromS.deviceId("from") == s else { throw ProtocolError.mismatch("share sender") }
            mine[s] = try fromS.bytes("share")

            // 7. New shares; all three must have the same vault key.
            let share = try reshareFinalize(deviceId: h, oldPublicShares: oldPublic, participants: participants,
                                            dealings: ordered(dealings), sharesForMe: mine)
            let vaultKey = share.vaultPublicKey()
            guard vaultKey == stored.vaultPublicKey else { throw ProtocolError.mismatch("vault key") }
            for ch in [chS, chN] {
                guard try await ch.next("ready").bytes("vault_key") == vaultKey else {
                    throw ProtocolError.mismatch("vault key")
                }
            }
            relays.forEach { $0.cancel() }
            try await SigningRoot.check(stored.share, share, [chS, chN], ask: rootLoss)

            // The decoy vault ends here: nothing is saved anywhere.
            if stored.isDecoy { throw AddDeviceError.failed }

            // 8. The new device saves first: until the host saves, nothing
            // that works changed.
            // The vault's records first, as `log` parts, so it opens there with its passwords.
            EndUnlocked.sendLog(chN, log: EndUnlocked.reloaded(stored, store: store)?.log ?? stored.log)
            var vaultMsg: JSON = ["t": "vault", "vault": Wire.b64(try stored.vault.toBytes())]
            if let decoyVault, !decoyVault.isEmpty { vaultMsg["decoy"] = Wire.b64(decoyVault) }
            try chN.send(vaultMsg)
            let newSaved = try await chN.next("saved")

            // 9. The host, then the other device. From here the host and the
            // new device can unlock together whatever happens next. The share
            // from before stays until the other device says it saved: if it
            // never does, the host still unlocks with it from that one.
            try store.reshared(stored, share: share, roster: roster, pending: [s])
            if let n = join.heard(except: h)[lost] { store.saveName(n, for: lost, in: (try? store.load(stored.slot, name: stored.name)) ?? stored) }
            if let newTC, var v = try? store.load(stored.slot, name: stored.name) {
                v.decoySlot = stored.decoySlot
                store.remember(tcs: [lost: newTC], in: v)
            }
            progress(join.completed())
            store.main.recordActivity("device_added")
            // This device has saved, so the run is no longer undone: Cancel
            // is ignored, and a guest that drops no longer fails the other.
            // Not without end either: the other device has
            // `KeyChangeWait.saved` to say it saved. Without that (an
            // `error`, its connection lost, or open and silent) it has not
            // confirmed. This device and the new one have saved and unlock
            // together, so the new device still gets its `done`, with this
            // device's partial from the share just saved: it opens the vault
            // there. This device keeps its previous share, with which the
            // other device still unlocks, stays locked, and says who to
            // bring back.
            for ch in [chS, chN] { ch.mailbox.onFail = nil }
            let survivorSaved: JSON
            do {
                try chS.send(["t": "add_commit"])
                survivorSaved = try await chS.next("saved", within: KeyChangeWait.saved)
            } catch {
                let saved = EndUnlocked.reloaded(stored, store: store)
                try? chN.send(["t": "done"].merging(EndUnlocked.field(saved)) { $1 })
                chN.closeSoon()
                chS.fail("not confirmed")
                channels = []
                throw KeyChangeError.survivorNotConfirmed(stored.names[s] ?? DeviceNames.fallback)
            }
            store.confirmed([s], epoch: share.epoch(), in: stored)

            // 10. Done, with this device's partial: both open the vault, and
            // so does this one with either of theirs. A guest that stopped
            // waiting has saved all the same.
            let saved = EndUnlocked.reloaded(stored, store: store)
            let done: JSON = ["t": "done"].merging(EndUnlocked.field(saved)) { $1 }
            for ch in [chS, chN] { try? ch.send(done) }
            channels.forEach { $0.closeSoon() }
            return AddedOnHost(lost: lost, opened: EndUnlocked.open(saved, withAny: [EndUnlocked.partial(of: survivorSaved),
                                                                                    EndUnlocked.partial(of: newSaved)]))
        } catch {
            if let offer { server.withdraw(offer) }
            relays.forEach { $0.cancel() }
            let reason = error.reason
            channels.forEach { $0.fail(reason) }
            throw error
        }
    }
}

enum AddDeviceGuest {
    /// What a device that has the vault needs to take part.
    struct Survivor: Sendable {
        let store: VaultStore
        let identity: IdentityKeyProvider
        /// "Adding a device", while the host (named) waits for the new device.
        let adding: @Sendable (_ hostName: String) -> Void
        /// This device's name, for the picture.
        var name: String? = nil
        /// Who has joined so far, as the host said.
        var progress: @Sendable (_ p: JoinProgress) -> Void = { _ in }
        var rootLoss: SigningRoot.Ask = { false }
    }

    /// The other device that still has the vault, after `add_request` from
    /// `h` (its challenge already checked against `stored`). Returns the
    /// vault opened here with the host's partial; nil: left locked.
    static func survive(_ ch: SecureChannel, stored: StoredVault, host h: UInt8, request: JSON,
                        _ s: Survivor) async throws -> Reopened? {
        let me = stored.deviceId
        guard h != me, (1...3).contains(h) else { throw ProtocolError.unexpected("add_request from this device") }
        let lost = thirdId(h, me)
        let hostName = DeviceNames.clean(request["host"] as? String) ?? stored.names[h] ?? DeviceNames.fallback
        s.adding(hostName)
        var join = JoinProgress(newcomer: lost).with(h, hostName).with(me, s.name)
        s.progress(join)
        try ch.send(["t": "add_ready"])

        // 3. The roster: only the lost device's key may change. In a
        // two-device vault `lost` is not in it yet, and is added.
        let rosterMsg = try await ch.next("roster")
        let roster = try Wire.parseIdMap(rosterMsg["devices"], field: "devices")
        var tcs = Tailcat.addresses(rosterMsg["tcs"])
        if let tc = Tailcat.address(request["tc"]) { tcs[h] = tc }
        guard Set(roster.keys) == [1, 2, 3], Set(stored.roster.keys).isSubset(of: [1, 2, 3]),
              Pin.same(roster[h], stored.roster[h]), Pin.same(roster[me], stored.roster[me]),
              roster.values.allSatisfy(Pin.valid), Pin.distinct(roster.values) else { throw ProtocolError.mismatch("roster") }
        join = join.with(lost, JoinProgress.parse(rosterMsg["names"])[lost])
        s.progress(join)

        // 4. Peer link to the new device.
        let peer = try await SetupGuest.peerLink(ch, me: me, other: lost, roster: roster, identity: s.identity)

        // 5. Dealings.
        let participants = pair(h, me)
        let session = try ReshareSession(current: stored.share, participants: participants)
        let myDealing = try session.dealing()
        try ch.send(["t": "dealing", "dealing": Wire.b64(myDealing)])
        let dealings = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
        guard Set(dealings.keys) == [h, me], dealings[me] == myDealing else { throw ProtocolError.mismatch("dealings") }

        // 6. Private shares.
        try ch.send(["t": "share", "from": Int(me), "share": Wire.b64(try session.shareFor(recipient: h))])
        try SetupGuest.sendPeer(ch, to: lost, peer: peer,
                                ["t": "share", "from": Int(me), "share": Wire.b64(try session.shareFor(recipient: lost))])
        var mine: [UInt8: Data] = [me: try session.shareFor(recipient: me)]
        let fromHost = try await ch.next("share")
        guard try fromHost.deviceId("from") == h else { throw ProtocolError.mismatch("host share sender") }
        mine[h] = try fromHost.bytes("share")

        // 7. New share.
        let share = try reshareFinalize(deviceId: me, oldPublicShares: try stored.share.publicShares(),
                                        participants: participants, dealings: ordered(dealings), sharesForMe: mine)
        // Before `ready`: without it the host lets nobody save.
        try await SigningRoot.check(stored.share, share, [ch], ask: s.rootLoss)
        try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

        // 9. Save when the host has.
        _ = try await ch.next("add_commit")
        if !stored.isDecoy {
            try s.store.reshared(stored, share: share, roster: roster, pending: [])
            s.store.main.recordActivity("device_added")
            if let n = join.heard(except: me)[lost], let v = try? s.store.load(stored.slot, name: stored.name) {
                s.store.saveName(n, for: lost, in: v)
            }
            if var v = try? s.store.load(stored.slot, name: stored.name) {
                v.decoySlot = stored.decoySlot
                s.store.remember(tcs: tcs, in: v)
            }
        }
        s.progress(join.completed())
        // With its partial: the host opens the vault with it at the end.
        let saved = EndUnlocked.reloaded(stored, store: s.store)
        try ch.send(["t": "saved"].merging(EndUnlocked.field(saved)) { $1 })
        // Saved: Cancel no longer ends the run, and the host has
        // `KeyChangeWait.done` to answer, then "No answer" (left locked).
        let done = try await ch.next("done", within: KeyChangeWait.done)
        ch.close()
        return EndUnlocked.open(saved, with: EndUnlocked.partial(of: done))
    }

    struct NewPhoneHooks {
        /// The host took this device in, as `deviceId`.
        var assigned: (_ deviceId: UInt8) -> Void = { _ in }
        /// Who has joined so far, as the host said.
        var progress: (_ p: JoinProgress) -> Void = { _ in }
        /// A one-device vault's new emergency key (id 4), from the host's
        /// `done`: shown here too, never saved.
        var key: (_ key: KeyShare) -> Void = { _ in }
        /// The vault, opened here with the host's partial at the end
        /// (docs/APP-PROTOCOL.md "Ending unlocked"); not called when it is
        /// left locked (an older host).
        var opened: (_ opened: Reopened) -> Void = { _ in }
    }

    /// The new device: answers the host's second QR (`qr` and `name` from
    /// `splitQr`; `slot` is this device's empty slot for `name`) and saves
    /// the vault when the host sends it. Returns what it saved.
    ///
    /// `existing` is what this device already holds under that name
    /// (`VaultStore.Found.vault`): its vault, or its decoy vault (its vault
    /// has another name). Then only a device it knows may host: the session
    /// is pinned to the identity keys in the stored roster other than its
    /// own (the decoy vault's slot holds a copy of that roster). A code from
    /// anyone else is refused before any connection, `alreadySetUp`, the
    /// same for the vault and the decoy. A device that missed a roster
    /// change pins the roster it still has: its host must be a device whose
    /// key did not change.
    ///
    /// Rejoin: a device a key change left behind takes a fresh share this
    /// way, under its own id (the host finds its identity key in the lost
    /// device's place). It runs the same steps and keeps its slot as it is
    /// (records, log, Recent), taking only the new share and roster, in the
    /// vault's slot and its decoy's, with no previous share kept. Only if
    /// all of this holds, checked together at step 7, after its new share
    /// is made and before `ready`: the name found the vault and not the
    /// decoy; the host's vault is this one (the same vault key); the new
    /// share is of a later key change than the one held; the host's roster
    /// keeps this device at its own id and the host at its id; the host's
    /// vault is no one-device vault, and the host is not adding with the
    /// emergency key. Otherwise `alreadySetUp` there, and
    /// nothing changes: the decoy vault and another vault of that name
    /// send the same messages up to the same step and fail the same way.
    static func join(qr: String, name: String, slot: VaultSlot, decoySlot: VaultSlot?, store: VaultStore,
                     identity: IdentityKeyProvider, locator: HostLocator, deviceName: String? = nil,
                     existing: StoredVault? = nil,
                     hooks: NewPhoneHooks = NewPhoneHooks()) async throws -> StoredVault {
        let info = try readOffer(qr: qr)
        guard info.purpose == .reshare else { throw ProtocolError.unexpected("not an add-device QR") }
        // A device that holds something under this name: only a device in
        // its stored roster may host. A new device: unpinned, like setup.
        let known = existing.map { $0.peers(except: $0.deviceId) }
        if let known, !known.contains(where: { Pin.same($0, info.identity) }) { throw VaultNameError.alreadySetUp }
        // Why this is no rejoin, told at step 7 only.
        var refused = existing?.isDecoy == true
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: known)
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            let myIdentity = try ownIdentity(identity: identity)
            guard Pin.same(ch.session.peerIdentity(), info.identity) else { throw ProtocolError.mismatch("host identity") }
            var confirmed: JSON = ["t": "confirmed"]
            if let n = DeviceNames.clean(deviceName) { confirmed["name"] = n }
            if let tc = locator.tailcat?.node.address { confirmed["tc"] = tc }
            try ch.send(confirmed)

            // 2. The lost device's id.
            let me = try await ch.next("assigned").deviceId("device_id")
            guard (1...3).contains(me) else { throw ProtocolError.malformed("device id \(me)") }
            // A device that has the vault comes back as itself or not at all.
            if let existing, existing.deviceId != me { refused = true }
            hooks.assigned(me)
            var join = JoinProgress(newcomer: me).with(me, deviceName)
            hooks.progress(join)

            // 3. Roster and the key shares as they are now. The host is
            // whichever id holds the key this session was opened with. A
            // two-device vault opened with the key has two ids in it.
            let rosterMsg = try await ch.next("roster")
            let roster = try Wire.parseIdMap(rosterMsg["devices"], field: "devices")
            guard Set(roster.keys).isSubset(of: [1, 2, 3]), roster.count >= 2, Pin.same(roster[me], myIdentity),
                  roster.values.allSatisfy(Pin.valid), Pin.distinct(roster.values),
                  let h = roster.id(of: ch.session.peerIdentity()), h != me
            else { throw ProtocolError.mismatch("roster") }
            let oldPublic = try rosterMsg.bytes("public_shares")
            // From a device opened with the emergency key, the key (id 4,
            // in the host's memory) is the other participant: no peer
            // link, and both shares come from the host.
            let withKey = rosterMsg["emergency"] as? Bool == true
            // A one-device vault opened with its picture key: id 5.
            let keyId = (rosterMsg["key_id"] as? NSNumber).map { $0.uint8Value } ?? emergencyDeviceId()
            guard keyId == emergencyDeviceId() || keyId == spareKeyId() else { throw ProtocolError.mismatch("key id") }
            // A one-device vault becomes a two-device vault (1, 2 and a new
            // key), in this one step.
            let one = rosterMsg["one_device"] as? Bool == true
            guard !one || (withKey && h == 1 && me == 2 && roster.count == 2) else { throw ProtocolError.mismatch("roster") }
            // Rejoin is no step from a one-device vault, never from a host
            // adding with the emergency key (that host refuses a device it
            // knows), and the roster keeps this device's key and the host's
            // where they were.
            if let existing, one || withKey || !Pin.same(roster[existing.deviceId], myIdentity)
                || existing.roster.id(of: ch.session.peerIdentity()) != h { refused = true }
            let other = withKey ? keyId : thirdId(h, me)
            join = join.merging(JoinProgress.parse(rosterMsg["names"]).filter { $0.key != me }).with(h, nil)
            // With the key the run has two steps, the host and this device:
            // the key stands in for the other device, which never joins.
            if withKey { join.devices = 2; join.members = [h, me].sorted() } else { join = join.with(other, nil) }
            hooks.progress(join)

            // 4. Peer link to the other device that has the vault.
            var peer: SecureSession?
            if !withKey {
                peer = try await SetupGuest.peerLink(ch, me: me, other: other, roster: roster, identity: identity)
            }

            // 5. Dealings (this device deals nothing).
            let dealings = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
            guard Set(dealings.keys) == [h, other] else { throw ProtocolError.mismatch("dealings") }

            // 6. One share from each.
            var mine: [UInt8: Data] = [:]
            let fromHost = try await ch.next("share")
            guard try fromHost.deviceId("from") == h else { throw ProtocolError.mismatch("host share sender") }
            mine[h] = try fromHost.bytes("share")
            if let peer {
                let fromPeer = try await SetupGuest.nextPeer(ch, from: other, peer: peer)
                guard fromPeer.t == "share", try fromPeer.deviceId("from") == other else {
                    throw ProtocolError.unexpected("peer sent \(fromPeer.t)")
                }
                mine[other] = try fromPeer.bytes("share")
            } else {
                let fromKey = try await ch.next("share")
                guard try fromKey.int("from") == Int(other) else { throw ProtocolError.mismatch("key share sender") }
                mine[other] = try fromKey.bytes("share")
            }

            // 7. This device's share. `reshareFinalize` checks that it adds
            // up to the vault key in `oldPublic`.
            let share = one
                ? try addDeviceFinalize(deviceId: me, oldPublicShares: oldPublic, participants: pair(h, other),
                                        dealings: ordered(dealings), sharesForMe: mine)
                : try reshareFinalize(deviceId: me, oldPublicShares: oldPublic, participants: pair(h, other),
                                      dealings: ordered(dealings), sharesForMe: mine)
            // Rejoin: only the vault this device holds, and only a later
            // key change than its own. Anything else under this name (the
            // decoy vault too) is refused here, before anyone saves.
            if let existing {
                if share.vaultPublicKey() != existing.vaultPublicKey || share.epoch() <= existing.share.epoch() { refused = true }
                if refused { throw VaultNameError.alreadySetUp }
            }
            try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

            // 8. The vault: save it, then say so.
            // The vault's records come first, as `log` parts: counted as they arrive, for the steps.
            var parts: [JSON] = []
            var got = try await ch.next { $0.t == "log" || $0.t == "vault" }
            while got.t == "log" {
                parts.append(got)
                if let of = (got["of"] as? NSNumber)?.intValue, of > 1, parts.count <= of {
                    join.received = .init(got: parts.count, of: of)
                    hooks.progress(join)
                }
                got = try await ch.next { $0.t == "log" || $0.t == "vault" }
            }
            let vaultMsg = got
            let vault = try Vault.fromBytes(bytes: try vaultMsg.bytes("vault"))
            let decoy = vaultMsg["decoy"] == nil ? nil : try Vault.fromBytes(bytes: try vaultMsg.bytes("decoy"))
            if let existing {
                // Rejoin: this device's own vault and everything in its slot
                // stay; the share and the roster are replaced, as on a
                // device that took part, and no previous share is kept. The
                // host's `log` parts are not needed: this device has its own
                // log, and the next link brings what it is missing.
                guard try vault.unlockChallenge() == (try existing.vault.unlockChallenge()) else {
                    throw VaultNameError.alreadySetUp
                }
                try store.reshared(existing, share: share, roster: roster, pending: [])
                guard var now = try store.load(existing.slot, name: existing.name) else { throw VaultNameError.missing }
                now.decoySlot = existing.decoySlot
                // A device that lost its decoy vault's slot gets it again.
                if let decoy, let slot = now.decoySlot, !store.holds(slot), let d = store.newDecoy(of: now, vault: decoy) {
                    try store.save(d)
                }
                for (id, n) in join.heard(except: me) where roster[id] != nil { store.saveName(n, for: id, in: now) }
                store.remember(tcs: Tailcat.addresses(rosterMsg["tcs"]), in: now)
                hooks.progress(join.completed())
                // With its partial, from the share just saved: the host opens the vault with it at the end.
                let saved = EndUnlocked.reloaded(now, store: store)
                try ch.send(["t": "saved"].merging(EndUnlocked.field(saved)) { $1 })
                let done = try await ch.next("done", within: KeyChangeWait.done)
                ch.close()
                // The host's partial: the vault opens here too, with everything this device held.
                if let opened = EndUnlocked.open(saved, with: EndUnlocked.partial(of: done)) { hooks.opened(opened) }
                return now
            }
            // The vault's records from the host, sent before `vault`: the vault opens here with its
            // passwords. Parts that do not apply are left out: the next link brings what is missing.
            let log = VaultLog()
            for part in parts {
                guard let delta = try? part.bytes("delta") else { continue }
                _ = try? log.apply(vault: vault, delta: delta)
            }
            let stored = StoredVault(name: try normalizeVaultName(name: name), slot: slot, deviceId: me, roster: roster,
                                     vault: vault, share: share, log: log,
                                     names: NameBook(join.heard(except: me)),
                                     tcs: TailcatBook(Tailcat.addresses(rosterMsg["tcs"]).filter { $0.key != me && roster[$0.key] != nil }),
                                     decoySlot: decoySlot,
                                     keyCheck: KeyCheckFlag(one ? share.epoch() : nil))
            try store.saveSetup(stored, decoy: decoy)
            hooks.progress(join.completed())
            let saved = EndUnlocked.reloaded(stored, store: store)
            try ch.send(["t": "saved"].merging(EndUnlocked.field(saved)) { $1 })

            // 10. A one-device vault: the new key, to show here too. Saved:
            // Cancel no longer ends the run, and the host has
            // `KeyChangeWait.done` to answer, then "No answer" (left locked;
            // the vault stays saved here).
            let done = try await ch.next("done", within: KeyChangeWait.done)
            ch.close()
            if let opened = EndUnlocked.open(saved, with: EndUnlocked.partial(of: done)) { hooks.opened(opened) }
            // Saved already: a key that does not read is not shown, and the
            // vault says its key is not saved.
            if one, let key = try? KeyShare.fromBytes(bytes: try done.bytes("key")),
               key.deviceId() == emergencyDeviceId(), key.vaultPublicKey() == share.vaultPublicKey(),
               key.epoch() == share.epoch() {
                hooks.key(key)
            }
            return stored
        } catch {
            ch.fail(error.reason)
            throw error
        }
    }
}
