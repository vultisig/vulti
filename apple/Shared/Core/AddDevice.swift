// Add device (docs/APP-PROTOCOL.md "Adding a device"): a new phone takes the
// place of a lost one. The Mac hosts with the vault unlocked; the phone that
// still has the vault scans first, then the new phone. The Mac and that phone
// reshare their key shares to all three ids, so the lost phone's share stops
// working and the new phone gets one. The vault key, the entry key and every
// record stay as they are. UI-free, like setup.
import Foundation

enum AddDeviceError: Error, LocalizedError, Equatable {
    /// Every failure the user cannot act on, and the end of a run in the
    /// decoy vault.
    case failed
    /// The second QR was scanned by a phone that is already in the vault.
    case notNew

    var errorDescription: String? {
        switch self {
        case .failed: return "Could not add the device"
        case .notNew: return "Scan with the new phone"
        }
    }
}

/// The other phone id: phones are 2 and 3, the Mac is 1.
private func otherPhone(_ id: UInt8) -> UInt8 { id == 2 ? 3 : 2 }

enum AddDeviceHost {
    /// `stored` is the unlocked vault; `decoyVault` its decoy vault's public
    /// material (`VaultContents.decoy.vault`), sent to the new phone.
    /// `showQR` gets step 1 (the phone that has the vault) and step 2 (the
    /// new phone). Returns the id the new phone took.
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, store: VaultStore,
                    decoyVault: Data?, name: String,
                    showQR: (_ step: UInt8, _ qr: String) -> Void,
                    working: @escaping @Sendable (_ title: String) -> Void = { _ in }) async throws -> UInt8 {
        var channels: [SecureChannel] = []
        var offer: HostServer.Offer?
        var relays: [Task<Void, Never>] = []
        let abort = Abort(server: server)
        do {
            let myIdentity = try identity.publicKey()

            // 1. The phone that still has the vault: an unlock session.
            let o1 = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
            offer = o1
            showQR(1, try qrWithVault(qr: o1.qr, vaultName: stored.name))
            let chS = try await o1.accept()
            offer = nil
            channels.append(chS)
            abort.add(chS)
            guard let s = stored.roster.first(where: { $0.value == chS.session.peerIdentity() })?.key,
                  s == 2 || s == 3 else { throw VultiError.UnknownDevice }
            let lost = otherPhone(s)
            try chS.send(["t": "add_request", "challenge": Wire.b64(try stored.vault.unlockChallenge()), "host": name])
            _ = try await chS.next("add_ready")

            // 2. The new phone: unpinned, like setup.
            let o2 = try server.offer(.reshare, identity: identity, allowedPeers: nil)
            offer = o2
            abort.offer = o2
            showQR(2, try qrWithVault(qr: o2.qr, vaultName: stored.name))
            let chN = try await o2.accept()
            offer = nil
            abort.offer = nil
            channels.append(chN)
            abort.add(chN)
            _ = try await chN.next("confirmed")
            let newKey = chN.session.peerIdentity()
            guard newKey != myIdentity, newKey != stored.roster[s] else { throw AddDeviceError.notNew }
            try chN.send(["t": "assigned", "device_id": Int(lost)])
            working("Adding the new phone")

            // 3. The new roster, and the key shares as they are now.
            var roster = stored.roster
            roster[lost] = newKey
            let oldPublic = try stored.share.publicShares()
            let rosterMsg: JSON = ["t": "roster", "devices": Wire.idMap(roster), "public_shares": Wire.b64(oldPublic)]
            try chS.send(rosterMsg)
            try chN.send(rosterMsg)

            // 4. Peer link between the phones, relayed.
            relays = [SetupHost.relay(from: s, chS, to: lost, chN), SetupHost.relay(from: lost, chN, to: s, chS)]

            // 5. Dealings: the Mac's and the phone's.
            let participants = Data([1, s])
            let me = try ReshareSession(current: stored.share, participants: participants)
            let dS = try await chS.next("dealing").bytes("dealing")
            let dealings: [UInt8: Data] = [1: try me.dealing(), s: dS]
            let dealingsMsg: JSON = ["t": "dealings", "dealings": Wire.idMap(dealings)]
            try chS.send(dealingsMsg)
            try chN.send(dealingsMsg)

            // 6. Private shares. The phone's share for the new phone goes
            // over the peer link, never through the Mac in the clear.
            try chS.send(["t": "share", "from": 1, "share": Wire.b64(try me.shareFor(recipient: s))])
            try chN.send(["t": "share", "from": 1, "share": Wire.b64(try me.shareFor(recipient: lost))])
            var mine: [UInt8: Data] = [1: try me.shareFor(recipient: 1)]
            let fromS = try await chS.next("share")
            guard try fromS.deviceId("from") == s else { throw ProtocolError.mismatch("share sender") }
            mine[s] = try fromS.bytes("share")

            // 7. New shares; all three must have the same vault key.
            let share = try reshareFinalize(deviceId: 1, oldPublicShares: oldPublic, participants: participants,
                                            dealings: ordered(dealings), sharesForMe: mine)
            let vaultKey = share.vaultPublicKey()
            guard vaultKey == stored.vaultPublicKey else { throw ProtocolError.mismatch("vault key") }
            for ch in [chS, chN] {
                guard try await ch.next("ready").bytes("vault_key") == vaultKey else {
                    throw ProtocolError.mismatch("vault key")
                }
            }
            relays.forEach { $0.cancel() }

            // The decoy vault ends here: nothing is saved anywhere.
            if stored.isDecoy { throw AddDeviceError.failed }

            // 8. The new phone saves first: until the Mac saves, nothing
            // that works changed.
            var vaultMsg: JSON = ["t": "vault", "vault": Wire.b64(try stored.vault.toBytes())]
            if let decoyVault, !decoyVault.isEmpty { vaultMsg["decoy"] = Wire.b64(decoyVault) }
            try chN.send(vaultMsg)
            _ = try await chN.next("saved")

            // 9. The Mac, then the other phone. From here the Mac and the
            // new phone can unlock together whatever happens next.
            try store.reshared(stored, share: share, roster: roster)
            try chS.send(["t": "add_commit"])
            _ = try await chS.next("saved")

            // 10. Done.
            for ch in [chS, chN] { try ch.send(["t": "done"]) }
            channels.forEach { $0.closeSoon() }
            return lost
        } catch {
            if let offer { server.withdraw(offer) }
            relays.forEach { $0.cancel() }
            let reason = (error as? LocalizedError)?.errorDescription ?? "\(error)"
            channels.forEach { $0.fail(reason) }
            throw error
        }
    }
}

enum AddDeviceGuest {
    /// What the phone that has the vault needs to take part.
    struct Survivor: Sendable {
        let store: VaultStore
        let identity: IdentityKeyProvider
        /// "Adding a device", while the Mac waits for the new phone.
        let adding: @Sendable () -> Void
    }

    /// The phone that still has the vault, after `add_request` (its
    /// challenge already checked against `stored`).
    static func survive(_ ch: SecureChannel, stored: StoredVault, _ s: Survivor) async throws {
        let me = stored.deviceId
        guard me == 2 || me == 3 else { throw ProtocolError.unexpected("add_request on the Mac") }
        let lost = otherPhone(me)
        s.adding()
        try ch.send(["t": "add_ready"])

        // 3. The roster: only the lost phone's key may change.
        let roster = try Wire.parseIdMap(try await ch.next("roster")["devices"], field: "devices")
        guard Set(roster.keys) == [1, 2, 3], roster[1] == stored.roster[1], roster[me] == stored.roster[me],
              Set(roster.values).count == 3 else { throw ProtocolError.mismatch("roster") }

        // 4. Peer link to the new phone.
        let peer = try await SetupGuest.peerLink(ch, me: me, other: lost, roster: roster, identity: s.identity)

        // 5. Dealings.
        let participants = Data([1, me])
        let session = try ReshareSession(current: stored.share, participants: participants)
        let myDealing = try session.dealing()
        try ch.send(["t": "dealing", "dealing": Wire.b64(myDealing)])
        let dealings = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
        guard Set(dealings.keys) == [1, me], dealings[me] == myDealing else { throw ProtocolError.mismatch("dealings") }

        // 6. Private shares.
        try ch.send(["t": "share", "from": Int(me), "share": Wire.b64(try session.shareFor(recipient: 1))])
        try SetupGuest.sendPeer(ch, to: lost, peer: peer,
                                ["t": "share", "from": Int(me), "share": Wire.b64(try session.shareFor(recipient: lost))])
        var mine: [UInt8: Data] = [me: try session.shareFor(recipient: me)]
        let fromHost = try await ch.next("share")
        guard try fromHost.deviceId("from") == 1 else { throw ProtocolError.mismatch("Mac share sender") }
        mine[1] = try fromHost.bytes("share")

        // 7. New share.
        let share = try reshareFinalize(deviceId: me, oldPublicShares: try stored.share.publicShares(),
                                        participants: participants, dealings: ordered(dealings), sharesForMe: mine)
        try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

        // 9. Save when the Mac has.
        _ = try await ch.next("add_commit")
        if !stored.isDecoy { try s.store.reshared(stored, share: share, roster: roster) }
        try ch.send(["t": "saved"])
        _ = try await ch.next("done")
        ch.close()
    }

    struct NewPhoneHooks {
        /// The Mac took this phone in, as `deviceId`.
        var assigned: (_ deviceId: UInt8) -> Void = { _ in }
    }

    /// The new phone: answers the Mac's second QR (`qr` and `name` from
    /// `splitQr`; `slot` is this phone's empty slot for `name`) and saves the
    /// vault when the Mac sends it. Returns what it saved.
    static func join(qr: String, name: String, slot: VaultSlot, decoySlot: VaultSlot?, store: VaultStore,
                     identity: IdentityKeyProvider, locator: HostLocator,
                     hooks: NewPhoneHooks = NewPhoneHooks()) async throws -> StoredVault {
        let info = try readOffer(qr: qr)
        guard info.purpose == .reshare else { throw ProtocolError.unexpected("not an add-device QR") }
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: nil)
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            let myIdentity = try identity.publicKey()
            guard ch.session.peerIdentity() == info.identity else { throw ProtocolError.mismatch("Mac identity") }
            try ch.send(["t": "confirmed"])

            // 2. The lost phone's id.
            let me = try await ch.next("assigned").deviceId("device_id")
            guard me == 2 || me == 3 else { throw ProtocolError.malformed("device id \(me)") }
            let other = otherPhone(me)
            hooks.assigned(me)

            // 3. Roster and the key shares as they are now.
            let rosterMsg = try await ch.next("roster")
            let roster = try Wire.parseIdMap(rosterMsg["devices"], field: "devices")
            guard Set(roster.keys) == [1, 2, 3], roster[1] == ch.session.peerIdentity(), roster[me] == myIdentity,
                  Set(roster.values).count == 3 else { throw ProtocolError.mismatch("roster") }
            let oldPublic = try rosterMsg.bytes("public_shares")

            // 4. Peer link to the phone that has the vault.
            let peer = try await SetupGuest.peerLink(ch, me: me, other: other, roster: roster, identity: identity)

            // 5. Dealings (this phone deals nothing).
            let dealings = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
            guard Set(dealings.keys) == [1, other] else { throw ProtocolError.mismatch("dealings") }

            // 6. One share from each.
            var mine: [UInt8: Data] = [:]
            let fromHost = try await ch.next("share")
            guard try fromHost.deviceId("from") == 1 else { throw ProtocolError.mismatch("Mac share sender") }
            mine[1] = try fromHost.bytes("share")
            let fromPeer = try await SetupGuest.nextPeer(ch, from: other, peer: peer)
            guard fromPeer.t == "share", try fromPeer.deviceId("from") == other else {
                throw ProtocolError.unexpected("peer sent \(fromPeer.t)")
            }
            mine[other] = try fromPeer.bytes("share")

            // 7. This phone's share. `reshareFinalize` checks that it adds
            // up to the vault key in `oldPublic`.
            let share = try reshareFinalize(deviceId: me, oldPublicShares: oldPublic, participants: Data([1, other]),
                                            dealings: ordered(dealings), sharesForMe: mine)
            try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

            // 8. The vault: save it, then say so.
            let vaultMsg = try await ch.next("vault")
            let vault = try Vault.fromBytes(bytes: try vaultMsg.bytes("vault"))
            let decoy = vaultMsg["decoy"] == nil ? nil : try Vault.fromBytes(bytes: try vaultMsg.bytes("decoy"))
            let stored = StoredVault(name: try normalizeVaultName(name: name), slot: slot, deviceId: me, roster: roster,
                                     vault: vault, share: share, log: VaultLog(), decoySlot: decoySlot)
            try store.saveSetup(stored, decoy: decoy)
            try ch.send(["t": "saved"])

            // 10.
            _ = try await ch.next("done")
            ch.close()
            return stored
        } catch {
            ch.fail((error as? LocalizedError)?.errorDescription ?? "\(error)")
            throw error
        }
    }
}
