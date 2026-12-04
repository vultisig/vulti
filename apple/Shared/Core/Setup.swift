// Setup (`pair` sessions) from docs/APP-PROTOCOL.md v3. Any device can
// host; the host is device 1 and the others become 2 and 3 in the order
// they scan. With two devices (docs/APP-PROTOCOL.md "Setup with two
// devices") there is one guest, id 2, and the host also runs the emergency
// key's session (id 4) in memory. There is nothing for the user to confirm.
// UI-free: the apps and the loopback harness drive it through hooks.
import Foundation

struct SetupHostHooks {
    /// A QR to show for guest slot `slot` (2 or 3).
    var showQR: (_ slot: UInt8, _ qr: String) -> Void = { _, _ in }
    /// The guest for `slot` is paired (after `assigned`).
    var paired: (_ slot: UInt8) -> Void = { _ in }
    /// Who has joined so far (the host from the start).
    var progress: (_ p: JoinProgress) -> Void = { _ in }
}

enum SetupError: Error, LocalizedError, Equatable {
    /// Two-device setup with a phone that does not know `devices`.
    case updateOther
    var errorDescription: String? { "Update Vulti on the other device" }
}

enum SetupHost {
    struct Result: @unchecked Sendable {
        let stored: StoredVault
        /// The host created the vault, so it opens it straight away.
        let unlocked: UnlockedVault
        /// Two devices: the emergency key's share (id 4), in memory only,
        /// for the key screens. Never saved. One device: the QR code's.
        let emergency: KeyShare?
        /// One device: the picture key's share (id 5). Never saved.
        var spare: KeyShare? = nil
        /// The picture key, if the user makes one: the devices keep the
        /// key's share sealed under it (one device: share 5). In memory only.
        var picture: HiddenPicture? = nil
        /// One device: share 5 sealed under `picture`, for the code.
        var sealedSpare: Data? = nil
        /// Two devices: the picture key's live link to the guest, open
        /// through the key screens (`PictureKeyLink`).
        var link: PictureKeyLink? = nil
    }

    /// A one-device vault made but not saved yet: it is saved only once
    /// the code and the key are checked, since without them nothing could open it.
    struct Alone: @unchecked Sendable {
        let result: Result
        let decoy: Vault
    }

    /// One-device setup (docs/APP-PROTOCOL.md "Setup on one device"): no
    /// pairing and no network. This device runs the sessions of 1, 4 and 5
    /// itself and creates the vault (open here). Nothing is saved: `commit`
    /// does that, after the code and key are checked. The code's and the key's shares are in
    /// memory only.
    static func prepareAlone(identity: IdentityKeyProvider, name: String, slot: VaultSlot, decoySlot: VaultSlot? = nil) throws -> Alone {
        let name = try normalizeVaultName(name: name)
        let setupId = Wire.random(16)
        let k = emergencyDeviceId(), p = spareKeyId()
        let sessions: [UInt8: SetupSession] = [
            1: try SetupSession.oneDevice(deviceId: 1, context: setupId),
            k: try SetupSession.oneDevice(deviceId: k, context: setupId),
            p: try SetupSession.oneDevice(deviceId: p, context: setupId),
        ]
        var dealings: [UInt8: Data] = [:]
        for (id, s) in sessions { dealings[id] = try s.dealing() }
        var shares: [UInt8: KeyShare] = [:]
        for (me, s) in sessions {
            var forMe: [UInt8: Data] = [:]
            for (dealer, d) in sessions { forMe[dealer] = try d.shareFor(recipient: me) }
            shares[me] = try s.finalize(dealings: ordered(dealings), sharesForMe: forMe)
        }
        let key = shares[k]!, spare = shares[p]!
        let vaultKey = shares[1]!.vaultPublicKey()
        guard key.vaultPublicKey() == vaultKey, spare.vaultPublicKey() == vaultKey else {
            throw ProtocolError.mismatch("vault key")
        }
        // The picture key opens share 5, which this device and the code keep
        // sealed under it (docs/SPEC.md 6.18).
        let picture = HiddenPicture()
        let sealedSpare = try picture.seal(share: spare)
        let share = shares[1]!.withSealedKey(sealed: sealedSpare)
        let created = try createVaultUnlocked(share: share)
        let vault = created.vault
        let decoy = try created.unlocked.createDecoy(share: share)
        let log = VaultLog()
        let now = VaultOps.now()
        let record = try decoyEntry(state: DecoyState(vault: try decoy.toBytes(), ids: [], createdAt: now, updatedAt: now))
        log.add(sealed: try created.unlocked.sealEntry(vault: vault, entry: record))
        let stored = StoredVault(name: name, slot: slot, deviceId: 1, roster: [1: try ownIdentity(identity: identity)], vault: vault,
                                 share: share, log: log, decoySlot: decoySlot)
        return Alone(result: Result(stored: stored, unlocked: created.unlocked, emergency: key, spare: spare,
                                    picture: picture, sealedSpare: sealedSpare), decoy: decoy)
    }

    /// Saves a one-device vault once its code and key are checked.
    static func commit(_ alone: Alone, store: VaultStore) throws {
        try store.saveSetup(alone.result.stored, decoy: alone.decoy)
    }

    /// Runs the whole setup of the vault called `name`, whose (empty) slot
    /// on this device is `slot`, with `devices` devices (2 or 3). On success
    /// the vault has been saved to `store` (with the "key not checked" flag
    /// for two devices) and `done` sent to every guest.
    static func run(server: HostServer, identity: IdentityKeyProvider, store: VaultStore,
                    name: String, slot: VaultSlot, decoySlot: VaultSlot? = nil, deviceName: String? = nil,
                    devices: Int = 3, hooks: SetupHostHooks) async throws -> Result {
        let two = devices == 2
        var channels: [UInt8: SecureChannel] = [:]
        var offer: HostServer.Offer?
        var relays: [Task<Void, Never>] = []
        let abort = Abort(server: server)
        do {
            let setupId = Wire.random(16)
            let me = try two ? SetupSession.twoDevices(deviceId: 1, context: setupId)
                             : MigrateV3.setUpVersion1 ? SetupSession.version1(deviceId: 1, context: setupId)
                             : SetupSession(deviceId: 1, context: setupId)
            // Two devices: the emergency key's session, run here.
            let keySession = two ? try SetupSession.twoDevices(deviceId: emergencyDeviceId(), context: setupId) : nil
            let k = emergencyDeviceId()
            let myIdentity = try ownIdentity(identity: identity)
            let guestIds: [UInt8] = two ? [2] : [2, 3]

            // Steps 1-3: pair the guests in turn.
            let name = try normalizeVaultName(name: name)
            var join = JoinProgress(devices: two ? 2 : 3).with(1, deviceName)
            hooks.progress(join)
            // Tailcat addresses by id: this device's, then each guest's.
            var tcs: [UInt8: String] = [:]
            if let tc = server.tailcat?.address { tcs[1] = tc }
            for slot in guestIds {
                let o = try server.offer(.pair, identity: identity, allowedPeers: nil)
                offer = o
                abort.offer = o
                hooks.showQR(slot, try server.qrText(o, vaultName: name))
                let ch = try await o.accept()
                offer = nil
                abort.offer = nil
                channels[slot] = ch
                // If any guest drops, abort everything rather than wait.
                abort.add(ch)
                let confirmed = try await ch.next("confirmed")
                let peer = ch.session.peerIdentity()
                guard !Pin.same(peer, myIdentity), !channels.filter({ $0.key != slot }).values
                    .contains(where: { Pin.same($0.session.peerIdentity(), peer) }) else {
                    throw ProtocolError.mismatch("device already paired")
                }
                join = join.with(slot, confirmed["name"] as? String)
                if let tc = Tailcat.address(confirmed["tc"]) { tcs[slot] = tc }
                var assigned: JSON = ["t": "assigned", "device_id": Int(slot), "setup_id": Wire.b64(setupId),
                                      "names": JoinProgress.wire(join.joined)]
                if two { assigned["devices"] = 2 }
                if !tcs.isEmpty { assigned["tcs"] = Tailcat.wire(tcs) }
                try ch.send(assigned)
                hooks.paired(slot)
                hooks.progress(join)
            }
            let guests = guestIds.map { ($0, channels[$0]!) }

            // Step 4: roster.
            var roster: [UInt8: Data] = [1: myIdentity]
            for (id, ch) in guests { roster[id] = ch.session.peerIdentity() }
            var rosterMsg: JSON = ["t": "roster", "devices": Wire.idMap(roster), "names": JoinProgress.wire(join.joined)]
            if two { rosterMsg["members"] = [1, 2, Int(k)] }
            if !tcs.isEmpty { rosterMsg["tcs"] = Tailcat.wire(tcs) }
            for (_, ch) in guests { try ch.send(rosterMsg) }

            // Peer link and peer shares: relay 2 <-> 3 without interpreting `m`.
            if !two {
                let c2 = channels[2]!, c3 = channels[3]!
                relays = [relay(from: 2, c2, to: 3, c3), relay(from: 3, c3, to: 2, c2)]
            }

            // Step 8: dealings.
            var dealings: [UInt8: Data] = [1: try me.dealing()]
            if let keySession { dealings[k] = try keySession.dealing() }
            for (id, ch) in guests {
                do {
                    dealings[id] = try await ch.next("dealing").bytes("dealing")
                } catch ProtocolError.remote where two {
                    // An older phone refuses a roster of two.
                    throw SetupError.updateOther
                }
            }
            let dealingsMsg: JSON = ["t": "dealings", "dealings": Wire.idMap(dealings)]
            for (_, ch) in guests { try ch.send(dealingsMsg) }

            // Step 9: private shares host <-> guests (and the key's, for 2).
            for (id, ch) in guests {
                try ch.send(["t": "share", "from": 1, "share": Wire.b64(try me.shareFor(recipient: id))])
                if let keySession {
                    try ch.send(["t": "share", "from": Int(k), "share": Wire.b64(try keySession.shareFor(recipient: id))])
                }
            }
            var mine: [UInt8: Data] = [1: try me.shareFor(recipient: 1)]
            var forKey: [UInt8: Data] = [:]
            if let keySession {
                mine[k] = try keySession.shareFor(recipient: 1)
                forKey[1] = try me.shareFor(recipient: k)
                forKey[k] = try keySession.shareFor(recipient: k)
            }
            for (id, ch) in guests {
                // Two devices: one share for the host, one (`to` 4) for the key.
                for _ in 0 ..< (two ? 2 : 1) {
                    let m = try await ch.next("share")
                    guard try m.deviceId("from") == id else { throw ProtocolError.mismatch("share sender") }
                    if m["to"] == nil {
                        guard mine[id] == nil else { throw ProtocolError.mismatch("share twice") }
                        mine[id] = try m.bytes("share")
                    } else {
                        guard two, try m.int("to") == Int(k), forKey[id] == nil else { throw ProtocolError.mismatch("share to") }
                        forKey[id] = try m.bytes("share")
                    }
                }
            }

            // Step 10: finalize and compare vault keys.
            var share = try me.finalize(dealings: ordered(dealings), sharesForMe: mine)
            let vaultKey = share.vaultPublicKey()
            let emergency = try keySession?.finalize(dealings: ordered(dealings), sharesForMe: forKey)
            if let emergency, emergency.vaultPublicKey() != vaultKey { throw ProtocolError.mismatch("vault key") }
            // Two devices: a picture key, should the user pick a picture;
            // each device keeps the key's share sealed under it.
            let picture = emergency == nil ? nil : HiddenPicture()
            if let picture, let emergency { share = share.withSealedKey(sealed: try picture.seal(share: emergency)) }
            for (_, ch) in guests {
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
            log.add(sealed: try created.unlocked.sealEntry(vault: vault, entry: record))
            let vaultMsg: JSON = ["t": "vault", "vault": Wire.b64(try vault.toBytes()),
                                  "decoy": Wire.b64(try decoy.toBytes())]
            for (_, ch) in guests { try ch.send(vaultMsg) }

            // Step 12: done; save when sent. Two devices: the key is not
            // checked yet (epoch 0).
            let stored = StoredVault(name: name, slot: slot, deviceId: 1, roster: roster, vault: vault, share: share,
                                     log: log, names: NameBook(join.heard(except: 1)),
                                     tcs: TailcatBook(tcs.filter { $0.key != 1 }), decoySlot: decoySlot,
                                     keyCheck: KeyCheckFlag(two ? share.epoch() : nil))
            relays.forEach { $0.cancel() }
            // Two devices: the key goes to the guest too, which shows it as
            // well (in memory only there, as here).
            var doneMsg: JSON = ["t": "done"]
            if let emergency {
                doneMsg["key"] = Wire.b64(try emergency.toBytes())
                if let picture { doneMsg["picture_key"] = Wire.b64(picture.bytes()) }
            }
            // Three devices: this device's partial unlock instead, so each guest opens the vault too.
            else { doneMsg["partial"] = Wire.b64(try share.partialUnlock(challenge: try vault.unlockChallenge())) }
            for (_, ch) in guests { try ch.send(doneMsg) }
            try store.saveSetup(stored, decoy: decoy)
            // Two devices: the connection stays open through the key
            // screens, for the picture key ("The picture on every device").
            var link: PictureKeyLink?
            if let picture {
                let l = PictureKeyLink(host: guests.map(\.1), key: picture, name: deviceName ?? DeviceNames.fallback, setup: true)
                l.clearFlag = PictureKeyLink.flagClearer(store: store, vault: stored)
                link = l
            } else {
                guests.forEach { $0.1.closeSoon() }
            }
            hooks.progress(join.completed())
            return Result(stored: stored, unlocked: created.unlocked, emergency: emergency, picture: picture, link: link)
        } catch {
            if let offer { server.withdraw(offer) }
            relays.forEach { $0.cancel() }
            let reason = error.reason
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
    /// The host answered and assigned this device its id (2 or 3), in a
    /// setup of `devices` devices (2 or 3).
    var assigned: (_ deviceId: UInt8, _ devices: Int) -> Void = { _, _ in }
    /// Every guest is paired; the vault is being created.
    var creating: () -> Void = {}
    /// Who has joined so far, as the host said.
    var progress: (_ p: JoinProgress) -> Void = { _ in }
}

enum SetupGuest {
    /// Answers a scanned setup QR (`qr` and `name` from `splitQr`) and runs
    /// setup to the host's `done`. `slot` is this device's empty slot for
    /// `name`. Returns the new vault state WITHOUT saving it; the caller
    /// saves it (`VaultStore.saveSetup`), so a failure leaves nothing behind.
    struct Result: @unchecked Sendable {
        let stored: StoredVault
        /// The vault's decoy vault, to store in the decoy slot.
        let decoy: Vault?
        /// Two devices: the emergency key's share (id 4) the host sent, in
        /// memory only, for the key screens. Never saved. Nil from a host
        /// that sends none.
        let emergency: KeyShare?
        /// Three devices: the host's partial unlock for the vault, which with
        /// this device's opens it here. Nil from an older host.
        var hostPartial: Data? = nil
        /// Two devices: the picture key the host made (`SetupHost.Result`).
        var picture: HiddenPicture? = nil
        /// Two devices with a picture key: the live link to the host, open
        /// through the key screens (`PictureKeyLink`).
        var link: PictureKeyLink? = nil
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
            let myIdentity = try ownIdentity(identity: identity)
            guard Pin.same(ch.session.peerIdentity(), info.identity) else { throw ProtocolError.mismatch("host identity") }

            // Step 1: nothing to confirm; this device's name for the picture.
            var confirmed: JSON = ["t": "confirmed"]
            if let n = DeviceNames.clean(deviceName) { confirmed["name"] = n }
            if let tc = locator.tailcat?.node.address { confirmed["tc"] = tc }
            try ch.send(confirmed)

            // Step 2: id and setup id.
            let assigned = try await ch.next("assigned")
            let me = try assigned.deviceId("device_id")
            guard me == 2 || me == 3 else { throw ProtocolError.malformed("device id \(me)") }
            let setupId = try assigned.bytes("setup_id")
            // Two devices: the host, this device and the emergency key.
            let two: Bool
            switch assigned["devices"] {
            case nil: two = false
            case let n as NSNumber where n.intValue == 2 || n.intValue == 3: two = n.intValue == 2
            default: throw ProtocolError.malformed("devices")
            }
            guard !two || me == 2 else { throw ProtocolError.malformed("device id \(me)") }
            hooks.assigned(me, two ? 2 : 3)
            var tcs = Tailcat.addresses(assigned["tcs"])
            var join = JoinProgress(devices: two ? 2 : 3).with(1, nil).merging(JoinProgress.parse(assigned["names"])).with(me, deviceName)
            hooks.progress(join)
            // The other guest, or the emergency key (in the host's memory).
            let other: UInt8 = two ? emergencyDeviceId() : me == 2 ? 3 : 2

            // Step 4: roster.
            let rosterMsg = try await ch.next("roster")
            let roster = try Wire.parseIdMap(rosterMsg["devices"], field: "devices")
            let devices: Set<UInt8> = two ? [1, 2] : [1, 2, 3]
            guard Set(roster.keys) == devices else { throw ProtocolError.malformed("roster ids") }
            if two {
                guard let members = rosterMsg["members"] as? [NSNumber], members.map(\.intValue) == [1, 2, 4] else {
                    throw ProtocolError.malformed("roster members")
                }
            }
            guard roster[1] == ch.session.peerIdentity() else { throw ProtocolError.mismatch("roster host key") }
            guard roster[me] == myIdentity else { throw ProtocolError.mismatch("roster own key") }
            guard roster.values.allSatisfy(Pin.valid), Pin.distinct(roster.values) else {
                throw ProtocolError.mismatch("duplicate keys in roster")
            }
            join = join.merging(JoinProgress.parse(rosterMsg["names"]))
            tcs.merge(Tailcat.addresses(rosterMsg["tcs"])) { _, new in new }
            if !two { join = join.with(other, nil) }
            hooks.creating()
            hooks.progress(join)

            // Steps 5-7: peer link to the other guest, relayed by the host.
            // None with two devices.
            var peer: SecureSession?
            if !two { peer = try await peerLink(ch, me: me, other: other, roster: roster, identity: identity) }

            // Step 8: dealings.
            let setup = try two ? SetupSession.twoDevices(deviceId: me, context: setupId)
                                : MigrateV3.setUpVersion1 ? SetupSession.version1(deviceId: me, context: setupId)
                                : SetupSession(deviceId: me, context: setupId)
            let myDealing = try setup.dealing()
            try ch.send(["t": "dealing", "dealing": Wire.b64(myDealing)])
            let dealings = try Wire.parseIdMap(try await ch.next("dealings")["dealings"], field: "dealings")
            guard Set(dealings.keys) == Set(setup.members()), dealings[me] == myDealing else {
                throw ProtocolError.mismatch("dealings")
            }

            // Step 9: private shares.
            try ch.send(["t": "share", "from": Int(me), "share": Wire.b64(try setup.shareFor(recipient: 1))])
            var mine: [UInt8: Data] = [me: try setup.shareFor(recipient: me)]
            if let peer {
                let peerShare: JSON = ["t": "share", "from": Int(me), "share": Wire.b64(try setup.shareFor(recipient: other))]
                try sendPeer(ch, to: other, peer: peer, peerShare)
                let fromHost = try await ch.next("share")
                guard try fromHost.deviceId("from") == 1 else { throw ProtocolError.mismatch("host share sender") }
                mine[1] = try fromHost.bytes("share")
                let fromPeer = try await nextPeer(ch, from: other, peer: peer)
                guard fromPeer.t == "share", try fromPeer.deviceId("from") == other else {
                    throw ProtocolError.unexpected("peer sent \(fromPeer.t)")
                }
                mine[other] = try fromPeer.bytes("share")
            } else {
                // The key's share goes to the host, marked `to` 4.
                try ch.send(["t": "share", "from": Int(me), "to": Int(other),
                             "share": Wire.b64(try setup.shareFor(recipient: other))])
                // The host's and the key's, in either order.
                for _ in 0 ..< 2 {
                    let m = try await ch.next("share")
                    let from = try m.int("from")
                    guard from == 1 || from == Int(other), mine[UInt8(from)] == nil, m["to"] == nil else {
                        throw ProtocolError.mismatch("host share sender")
                    }
                    mine[UInt8(from)] = try m.bytes("share")
                }
            }

            // Step 10: finalize, ready.
            var share = try setup.finalize(dealings: ordered(dealings), sharesForMe: mine)
            try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

            // Step 11: vault.
            let vaultMsg = try await ch.next("vault")
            let vault = try Vault.fromBytes(bytes: try vaultMsg.bytes("vault"))
            let decoy = vaultMsg["decoy"] == nil ? nil : try Vault.fromBytes(bytes: try vaultMsg.bytes("decoy"))
            // Step 12: the host's done; with two devices, the key in it.
            let done = try await ch.next("done")
            var emergency: KeyShare?
            var picture: HiddenPicture?
            if done["key"] != nil {
                guard two else { throw ProtocolError.malformed("key") }
                let key = try KeyShare.fromBytes(bytes: try done.bytes("key"))
                guard key.deviceId() == emergencyDeviceId(), key.vaultPublicKey() == share.vaultPublicKey() else {
                    throw ProtocolError.mismatch("emergency key")
                }
                emergency = key
                // The picture key, should the user pick a picture here: this
                // device keeps the key's share sealed under it too.
                if done["picture_key"] != nil {
                    let p = try HiddenPicture.fromBytes(bytes: try done.bytes("picture_key"))
                    share = share.withSealedKey(sealed: try p.seal(share: key))
                    picture = p
                }
            }
            // Three devices: the host's partial unlock, which with this device's opens the vault here.
            var hostPartial: Data?
            if done["partial"] != nil {
                guard !two else { throw ProtocolError.malformed("partial") }
                hostPartial = try done.bytes("partial")
            }
            let stored = StoredVault(name: try normalizeVaultName(name: name), slot: slot, deviceId: me, roster: roster,
                                     vault: vault, share: share, log: VaultLog(),
                                     names: NameBook(join.heard(except: me)),
                                     tcs: TailcatBook(tcs.filter { $0.key != me && roster[$0.key] != nil }), decoySlot: decoySlot,
                                     keyCheck: KeyCheckFlag(emergency != nil ? share.epoch() : nil))
            // A picture key: the connection stays open through the key
            // screens ("The picture on every device"). The caller saves the
            // vault and sets the link's `clearFlag`.
            var link: PictureKeyLink?
            if let picture {
                link = PictureKeyLink(guest: ch, key: picture, name: deviceName ?? DeviceNames.fallback,
                                      hostName: join.heard(except: me)[1] ?? DeviceNames.fallback, setup: true)
            } else {
                ch.close()
            }
            hooks.progress(join.completed())
            return Result(stored: stored, decoy: decoy, emergency: emergency, hostPartial: hostPartial, picture: picture,
                          link: link)
        } catch {
            ch.fail(error.reason)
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
