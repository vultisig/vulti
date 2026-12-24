// Unlock (`unlock` session) from docs/APP-PROTOCOL.md v3. Any device can
// host (show the QR); any device can be the guest (the Mac scans with its
// camera). Partials go both ways,
// so both devices end unlocked; the caller then opens a `Link` on the
// returned channel.
import Foundation

struct UnlockOutcome: @unchecked Sendable {
    let unlocked: UnlockedVault
    let channel: SecureChannel
    let peerId: UInt8
    let peerName: String
    /// The peer's Tailscale addresses (docs/APP-PROTOCOL.md "Over Tailscale").
    var peerAddrs: [String] = []
    /// The peer's tailcat address (docs/APP-PROTOCOL.md "Over tailcat").
    var peerTailcat: String? = nil
    /// This unlock was made with the share this device kept from before its
    /// last key change (`PrevShare`): the peer (`peerId`) is a key change
    /// behind, and stays so until it takes part in one (Add device).
    var peerBehind = false
    /// A pin was refreshed at this unlock (`Repin.afterUnlock`): the vault
    /// as saved with it.
    var refreshed: StoredVault? = nil
}

enum UnlockHost {
    /// Shows a QR (`showQR`), waits for one of this vault's other devices,
    /// sends the challenge and this device's name, takes the guest's
    /// partial, answers with its own, and unlocks. `accepted` is called once
    /// the QR has been answered (stop advertising there).
    ///
    /// `refresh` (where pins are written): the offer pins nobody and the
    /// guest is checked here. Its whole pin as the roster holds it, or its
    /// P-256 key with another ML-DSA key (its key changed); once its partial
    /// has opened the vault, its new pin, and this device's own, are saved
    /// (`Repin.afterUnlock`, in `UnlockOutcome.refreshed`).
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                    refresh: VaultStore? = nil,
                    showQR: (String) -> Void, accepted: () -> Void = {}) async throws -> UnlockOutcome {
        let pinned = refresh == nil ? stored.peers(except: stored.deviceId) : nil
        // Unpinned (refresh), checked before `finish` leaves: a device of the
        // vault as pinned, or one whose ML-DSA key changed. Anyone else gets `error`.
        let refreshing = refresh != nil, roster = stored.roster, me = stored.deviceId
        let admits: @Sendable (Data) -> Bool = { peer in
            guard let id = roster.id(of: peer), id != me else { return false }
            return roster[id] == peer || (refreshing && Repin.changed(roster, id: id, pin: peer))
        }
        let offer = try server.offer(.unlock, identity: identity, allowedPeers: pinned, admits: admits)
        // The QR names the vault, so the scanning device can find its copy.
        showQR(try server.qrText(offer, vaultName: stored.name))
        let ch: SecureChannel
        do { ch = try await offer.accept() } catch { server.withdraw(offer); throw error }
        accepted()
        do {
            let peer = ch.session.peerIdentity()
            guard let peerId = stored.roster.id(of: peer), admits(peer) else { throw VultiError.UnknownDevice }
            // 1. Challenge and name.
            let challenge = try stored.vault.unlockChallenge()
            // `epoch`: this device's key change, so a guest that kept the
            // share of that one answers with it.
            var request: JSON = ["t": "unlock_request", "challenge": Wire.b64(challenge), "name": name,
                                 "epoch": Int(stored.share.epoch())]
            let mine0 = Tailnet.addresses()
            if !mine0.isEmpty { request["addrs"] = mine0 }
            if let tc = server.tailcat?.address { request["tc"] = tc }
            try ch.send(request)
            // 3. The guest's answer.
            let answer = try await ch.next { $0.t == "partial" || $0.t == "denied" }
            guard answer.t == "partial" else {
                ch.closeSoon()
                throw ProtocolError.denied
            }
            let theirs = try answer.bytes("partial")
            let peerName = DeviceNames.clean(answer["name"] as? String) ?? DeviceNames.fallback
            // 5 first: the guest's partial must unlock our vault before we
            // hand over ours.
            var mine = try stored.share.partialUnlock(challenge: challenge)
            var behind = false
            let unlocked: UnlockedVault
            do {
                unlocked = try UnlockError.combine(stored.vault, stored.share, mine, theirs, peer: peerName)
            } catch UnlockError.outOfStep {
                // The guest may be on the share this device kept from before
                // its last key change. Only if that fails too are they out of step.
                guard let prev = stored.prev.kept?.share else { throw UnlockError.outOfStep(peerName) }
                mine = try prev.partialUnlock(challenge: challenge)
                unlocked = try UnlockError.combine(stored.vault, prev, mine, theirs, peer: peerName)
                behind = true
            }
            // 4. Our own partial (no `name`: the guest has it from
            // `unlock_request`), so the guest unlocks too.
            try ch.send(["t": "partial", "partial": Wire.b64(mine)])
            // The guest's partial opened the vault: its pin, and this device's own, as they are now.
            let saved = refresh.flatMap {
                Repin.afterUnlock(stored, store: $0, peerId: peerId, peerPin: peer,
                                  own: (try? ownIdentity(identity: identity)) ?? Data(), peerName: peerName)
            }
            return UnlockOutcome(unlocked: unlocked, channel: ch, peerId: peerId, peerName: peerName,
                                 peerAddrs: Tailnet.parse(answer["addrs"]), peerTailcat: Tailcat.address(answer["tc"]),
                                 peerBehind: behind, refreshed: saved)
        } catch {
            if case ProtocolError.denied = error { throw error }
            if case UnlockError.outOfStep = error { ch.fail(UnlockError.outOfStepWire) } else { ch.fail(error.reason) }
            throw error
        }
    }
}

enum UnlockGuest {
    /// Which of this vault's devices showed `qr`. Throws `UnknownDevice` for
    /// any other device (checked before connecting).
    static func host(of qr: String, stored: StoredVault) throws -> UInt8 {
        let info = try readOffer(qr: qr)
        guard info.purpose == .unlock else { throw ProtocolError.unexpected("not an unlock QR") }
        guard let id = stored.roster.id(of: info.identity),
              id != stored.deviceId else { throw VultiError.UnknownDevice }
        return id
    }

    /// What a scan of an unlock QR ended in.
    enum Answer {
        case unlocked(UnlockOutcome)
        /// The Mac renamed the vault; this is the new name, and the vault
        /// opened under it (docs/APP-PROTOCOL.md "Ending unlocked"; nil: left locked).
        case renamed(String, Reopened?)
        /// The host added a new device in place of a lost one; the vault
        /// opened here at the end (nil: left locked).
        case added(Reopened?)
        /// All the vault's devices made an emergency key (docs/APP-PROTOCOL.md
        /// "The emergency key"): the key the host made, to show here too; nil
        /// from a host that does not send it.
        case emergencyMade(EmergencyMade?)
        /// The host added a co-signer with this device's part
        /// (docs/APP-PROTOCOL.md "Co-signers"): keep it beside the vault.
        case cosignerAdded(CosignerEntry)
    }

    /// Refreshing a device's key (Refresh.swift): where pins are written,
    /// and "<host> will refresh its key" with Continue (true) or Cancel.
    struct Refresh: Sendable {
        let store: VaultStore
        let refreshing: @Sendable (_ hostName: String) async throws -> Bool
    }

    /// What this device needs to take part in a rename
    /// (docs/APP-PROTOCOL.md "Renaming the vault").
    struct Rename: Sendable {
        let store: VaultStore
        /// The slot for the new name; one key operation under the scan's
        /// user check.
        let slot: @Sendable (_ newName: String) throws -> VaultSlot
        /// "Renaming vault", with the new name, while the Mac waits for
        /// the other phone.
        let renaming: @Sendable (_ newName: String) -> Void
        /// Who has joined so far, for the joining steps.
        var joined: @Sendable (JoinProgress) -> Void = { _ in }
    }

    /// Answers a scanned QR of another device of this vault (`qr` is the
    /// offer part from `splitQr`; `stored` is the vault found under the name
    /// in it, which already took the user's device-owner authentication):
    /// its unlock, rename, Add device or emergency key export, as the first
    /// message says. `approve` is asked (with the host's name) after the
    /// challenge has been checked against that vault; the apps show
    /// "Unlocking with <name>" and return true.
    static func answer(qr: String, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                       locator: HostLocator,
                       approve: @escaping @Sendable (_ hostName: String) async throws -> Bool,
                       rename: Rename?, add: AddDeviceGuest.Survivor? = nil,
                       emergency: EmergencyGuest.Hooks? = nil, refresh: Refresh? = nil,
                       cosign: (@Sendable (_ hostName: String) async throws -> Bool)? = nil) async throws -> Answer {
        let hostId = try host(of: qr, stored: stored)
        let info = try readOffer(qr: qr)
        // With `refresh` the host is checked below, after the handshake: the
        // code carries only its P-256 key, and its ML-DSA key may be new.
        let responder = try SessionResponder(qr: qr, identity: identity,
                                             allowedPeers: refresh == nil ? stored.peers(except: stored.deviceId) : nil)
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            let hostPin = ch.session.peerIdentity()
            guard Pin.same(hostPin, info.identity) else { throw ProtocolError.mismatch("host identity") }
            // Its whole pin as kept, or (refreshing it) its P-256 key with another ML-DSA key.
            let hostChanged = Repin.changed(stored.roster, id: hostId, pin: hostPin)
            guard stored.roster[hostId] == hostPin || hostChanged else { throw VultiError.UnknownDevice }
            let request = try await ch.next {
                ["unlock_request", "rename_request", "add_request", "emergency_request", "cosign_request"].contains($0.t)
            }
            // A host whose key changed is refreshed at an unlock only.
            if hostChanged, request.t != "unlock_request" { throw VultiError.UnknownDevice }
            let challenge = try request.bytes("challenge")
            // 2. Must be our own vault's challenge.
            guard challenge == (try stored.vault.unlockChallenge()) else { throw UnlockError.wrongVault }
            if request.t == "cosign_request" {
                // Adding a co-signer: never the decoy vault, and only with the hook.
                guard let cosign, !stored.isDecoy else { throw ProtocolError.unexpected("co-signer") }
                let hostName = stored.names[hostId] ?? DeviceNames.fallback
                return .cosignerAdded(try await CosignSurvivor.take(ch, stored: stored, host: hostId, request: request,
                                                                    approve: { try await cosign(hostName) }))
            }
            if request.t == "emergency_request" {
                guard let emergency else { throw ProtocolError.unexpected("emergency key") }
                return .emergencyMade(try await EmergencyGuest.take(ch, stored: stored, host: hostId,
                                                                    request: request, name: name, emergency))
            }
            if request.t == "add_request" {
                guard let add else { throw ProtocolError.unexpected("add device") }
                return .added(try await AddDeviceGuest.survive(ch, stored: stored, host: hostId, request: request, add))
            }
            if request.t == "rename_request" {
                guard let rename else { throw ProtocolError.unexpected("rename") }
                let newName = try normalizeVaultName(name: try request.string("name"))
                let newSlot = try rename.slot(newName)
                rename.renaming(newName)
                // The steps: the host and this device have joined; the others while the host waits.
                let hostName = DeviceNames.clean(request["host"] as? String) ?? stored.names[hostId] ?? DeviceNames.fallback
                let join = JoinProgress.pairing(stored).with(hostId, hostName).with(stored.deviceId, name)
                rename.joined(join)
                try ch.send(["t": "rename_ready"])
                // Nothing is written before the Mac has both phones.
                _ = try await ch.next("rename_commit")
                rename.joined(join.allJoined())
                try rename.store.copy(stored, to: newSlot)
                // With its partial (unchanged by a rename): the host opens the vault with it at the end.
                try ch.send(["t": "renamed"].merging(EndUnlocked.savedField(stored, store: rename.store)) { $1 })
                // Without `rename_done` both names keep opening the vault.
                let done = try await ch.next("rename_done")
                rename.store.dropOld(stored, movedTo: newSlot)
                ch.close()
                let moved = EndUnlocked.renamed(stored, newSlot: newSlot, newName: newName, store: rename.store)
                return .renamed(newName, EndUnlocked.open(moved, with: EndUnlocked.partial(of: done)))
            }
            let hostName = DeviceNames.clean(request["name"] as? String) ?? DeviceNames.fallback
            let ok = try await withThrowingTaskGroup(of: Bool.self) { g in
                g.addTask {
                    if hostChanged, let refresh { return try await refresh.refreshing(hostName) }
                    return try await approve(hostName)
                }
                // A host that drops while we ask fails this branch.
                g.addTask { _ = try await ch.next("never"); return false }
                defer { g.cancelAll() }
                return try await g.next() ?? false
            }
            guard ok else {
                try? ch.send(["t": "denied"])
                ch.closeSoon()
                throw ProtocolError.denied
            }
            // 3. Only now: the step that lets the host decrypt. A host that
            // names the key change of the share this device kept from before
            // its last one gets that share's partial; any other, the current.
            var share = stored.share
            var behind = false
            if let theirEpoch = (request["epoch"] as? NSNumber)?.uint32Value, let prev = stored.prev.kept?.share,
               prev.epoch() == theirEpoch, theirEpoch != share.epoch() {
                share = prev
                behind = true
            }
            let mine = try share.partialUnlock(challenge: challenge)
            var partial: JSON = ["t": "partial", "partial": Wire.b64(mine), "name": name]
            let addrs = Tailnet.addresses()
            if !addrs.isEmpty { partial["addrs"] = addrs }
            if let tc = locator.tailcat?.node.address { partial["tc"] = tc }
            try ch.send(partial)
            // 4-5. The host's partial; unlock here too. A host that found the
            // shares out of step says so instead.
            let unlocked: UnlockedVault
            do {
                let theirs = try await ch.next("partial").bytes("partial")
                unlocked = try UnlockError.combine(stored.vault, share, mine, theirs, peer: hostName)
            } catch ProtocolError.remote(let why) where why == UnlockError.outOfStepWire {
                throw UnlockError.outOfStep(hostName)
            }
            // The vault opened with the host's share: its pin, and this device's own, as they are now.
            let saved = refresh.flatMap {
                Repin.afterUnlock(stored, store: $0.store, peerId: hostId, peerPin: hostPin,
                                  own: (try? ownIdentity(identity: identity)) ?? Data(), peerName: hostName)
            }
            return .unlocked(UnlockOutcome(unlocked: unlocked, channel: ch, peerId: hostId, peerName: hostName,
                                           peerAddrs: Tailnet.parse(request["addrs"]),
                                           peerTailcat: Tailcat.address(request["tc"]), peerBehind: behind,
                                           refreshed: saved))
        } catch {
            if case ProtocolError.denied = error { throw error }
            ch.fail(error.reason)
            throw error
        }
    }
}

/// The Mac's side of a rename (docs/APP-PROTOCOL.md "Renaming the vault"):
/// both phones scan in turn, then all three move the vault to the new
/// name's slot together.
enum RenameError: Error, LocalizedError {
    /// Another vault on this device has the new name.
    case nameInUse
    var errorDescription: String? { tr("Not renamed: another vault here has that name") }
}

enum RenameHost {
    /// Before anything is written: another vault under the new name here
    /// would be written over (`nameInUse`). The decoy vault writes nothing.
    static func checkFree(stored: StoredVault, store: VaultStore, newSlot: VaultSlot, newName: String) throws {
        guard !stored.isDecoy, newSlot.tag() != stored.slot.tag() else { return }
        if store.holds(newSlot) { throw RenameError.nameInUse }
    }

    /// A one-device vault (docs/SPEC.md 6.27) renames here alone, with no
    /// QR: the host's last two steps, the vault into the new name's slot,
    /// then the old slot goes. Nothing is written in the decoy vault
    /// (`copy` and `dropOld` skip it); its screens are the same.
    static func alone(stored: StoredVault, store: VaultStore, newSlot: VaultSlot) throws {
        try checkFree(stored: stored, store: store, newSlot: newSlot, newName: stored.name)
        try store.copy(stored, to: newSlot)
        store.dropOld(stored, movedTo: newSlot)
    }

    /// `stored` is the unlocked vault, `newSlot` the slot for `newName` on
    /// this Mac. `showQR` gets the QR for phone 1, then for phone 2. Returns
    /// the vault under its new name, opened with another device's partial
    /// (docs/APP-PROTOCOL.md "Ending unlocked"); nil: left locked.
    @discardableResult
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, store: VaultStore,
                    newName: String, newSlot: VaultSlot, name: String,
                    showQR: (_ phone: UInt8, _ qr: String) -> Void,
                    committing: () -> Void = {},
                    joined: (JoinProgress) -> Void = { _ in }) async throws -> Reopened? {
        let newName = try normalizeVaultName(name: newName)
        var channels: [SecureChannel] = []
        do {
            let challenge = try stored.vault.unlockChallenge()
            // Every other device of the vault: one in a two-device vault.
            let others = max(1, stored.roster.count - 1)
            var join = JoinProgress.pairing(stored).with(stored.deviceId, name)
            joined(join)
            for phone in 1 ... UInt8(others) {
                let offer = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
                showQR(phone, try server.qrText(offer, vaultName: stored.name))
                let ch: SecureChannel
                do {
                    ch = try await withThrowingTaskGroup(of: SecureChannel.self) { g in
                        g.addTask { try await offer.accept() }
                        // A first phone that drops while the second is awaited ends the rename.
                        for waiting in channels { g.addTask { _ = try await waiting.next("never"); throw ProtocolError.closed } }
                        defer { g.cancelAll() }
                        return try await g.next()!
                    }
                } catch { server.withdraw(offer); throw error }
                guard !channels.contains(where: { Pin.same($0.session.peerIdentity(), ch.session.peerIdentity()) }) else {
                    ch.fail("scan with your other device")
                    throw ProtocolError.mismatch("same phone twice")
                }
                channels.append(ch)
                try ch.send(["t": "rename_request", "challenge": Wire.b64(challenge), "name": newName, "host": name])
                _ = try await ch.next("rename_ready")
                if let id = stored.roster.id(of: ch.session.peerIdentity()) {
                    join = join.with(id, stored.names[id])
                    joined(join)
                }
            }
            committing()
            for ch in channels { try ch.send(["t": "rename_commit"]) }
            var partials: [Data?] = []
            for ch in channels { partials.append(EndUnlocked.partial(of: try await ch.next("renamed"))) }
            try store.copy(stored, to: newSlot)
            // With this device's partial (a rename leaves the share as it is), so each opens the vault under its new name.
            let done: JSON = ["t": "rename_done"].merging(EndUnlocked.field(stored)) { $1 }
            for ch in channels { try ch.send(done) }
            store.dropOld(stored, movedTo: newSlot)
            channels.forEach { $0.closeSoon() }
            return EndUnlocked.open(EndUnlocked.renamed(stored, newSlot: newSlot, newName: newName, store: store), withAny: partials)
        } catch {
            let reason = error.reason
            channels.forEach { $0.fail(reason) }
            throw error
        }
    }
}

enum UnlockError: Error, LocalizedError, Equatable {
    case wrongVault
    /// The two devices' shares are from different key changes (core
    /// EpochMismatch): one of them missed an Export emergency key or Add
    /// device the other took part in, and the other no longer holds (or
    /// never kept) the share from before it (`PrevShare`). Names the other
    /// device.
    case outOfStep(String)

    /// The reason the host fails with, so the guest says the same.
    static let outOfStepWire = "keys out of step"

    var errorDescription: String? {
        switch self {
        case .wrongVault: tr("Not your vault")
        case .outOfStep(let peer):
            tr("{0} and this device are out of step: one missed the last key change. Unlock with another of your devices, then bring the one left out back with Add device", DeviceNames.display(peer))
        }
    }

    /// Step 5: the vault unlocked from both partials, `mine` made from
    /// `share` (the current one, or the one kept from before the last key
    /// change); shares of two key changes say which device this is with.
    static func combine(_ vault: Vault, _ share: KeyShare, _ mine: Data, _ theirs: Data, peer: String) throws -> UnlockedVault {
        do {
            return try vault.unlock(publicShares: try share.publicShares(), partials: [mine, theirs])
        } catch VultiError.StaleShare {
            throw outOfStep(peer)
        }
    }
}

enum VaultNameError: Error, LocalizedError {
    /// Add vault on a Mac that already has a vault.
    case taken
    /// A phone that already has a vault scanned a setup QR.
    case alreadySetUp
    /// A phone with no vault scanned an unlock QR.
    case missing

    var errorDescription: String? {
        switch self {
        case .taken: return tr("This device already has a vault")
        case .alreadySetUp: return tr("Already set up")
        case .missing: return tr("No vault on this device")
        }
    }
}

/// One short line for a failed flow (the cross screen).
enum FailureText {
    static var staleShare: String { tr("Keys out of step: a device missed the last key change. Unlock with your other devices.") }

    static func describe(_ error: Error) -> String {
        switch error {
        case ProtocolError.denied: return tr("Denied")
        case ProtocolError.noHub, ProtocolError.timeout: return tr("Other device not found")
        case ProtocolError.closed: return tr("Connection lost")
        case ProtocolError.remote(let why): return why == "denied" ? tr("Denied") : tr("The other device stopped")
        case VultiError.UnknownDevice: return tr("Not one of your devices")
        case UnlockError.wrongVault: return tr("Not your vault")
        case VultiError.HandshakeFailed: return tr("Could not connect securely")
        // Shares from two different key changes (core EpochMismatch): one device missed an
        // Export emergency key or Add device that the others took part in.
        case VultiError.StaleShare: return staleShare
        case VultiError.NotEnoughDevices: return tr("Needs another of your devices")
        // Never the binding's own description ("Vulti.VultiError.StaleShare").
        case is VultiError: return tr("Failed")
        case let e as LocalizedError: return e.errorDescription ?? tr("Failed")
        default:
            let ns = error as NSError
            if ns.domain == "Network.NWError" || ns.domain == NSPOSIXErrorDomain { return tr("Connection lost") }
            return tr("Failed")
        }
    }
}

/// A run that paired this device with others ends with the vault open here
/// (docs/APP-PROTOCOL.md "Ending unlocked"): each device sends its partial
/// unlock of the vault as saved, read from its slot after its own save (in
/// the decoy vault nothing is saved, so the decoy's, the same look), and
/// opens the vault with its own and another device's. With no link, as after
/// a setup. A device that sends none (an older version) leaves the others
/// locked, as before; unknown fields are ignored, so it stays locked too.
struct Reopened: @unchecked Sendable {
    let stored: StoredVault
    let unlocked: UnlockedVault
}

enum EndUnlocked {
    /// `v` as its slot holds it now, under `name` (default its own), keeping
    /// what is held in memory only: decoy or not, and the decoy slot.
    static func reloaded(_ v: StoredVault, store: VaultStore, name: String? = nil) -> StoredVault? {
        guard var s = try? store.load(v.slot, name: name ?? v.name) else { return nil }
        s.isDecoy = v.isDecoy
        s.decoySlot = v.decoySlot
        return s
    }

    /// The vault under its new name after a rename: the real vault from
    /// `newSlot`, the decoy vault from the decoy slot (where it stays).
    static func renamed(_ v: StoredVault, newSlot: VaultSlot, newName: String, store: VaultStore) -> StoredVault? {
        if v.isDecoy { return reloaded(v, store: store, name: newName) }
        var moved = v
        moved.slot = newSlot
        return reloaded(moved, store: store, name: newName)
    }

    /// This device's partial of `v` (as saved), as message fields; empty if
    /// it cannot be made.
    static func field(_ v: StoredVault?) -> JSON {
        guard let v, let p = try? v.share.partialUnlock(challenge: try v.vault.unlockChallenge()) else { return [:] }
        return ["partial": Wire.b64(p)]
    }

    /// [field] of `v` as its slot holds it now.
    static func savedField(_ v: StoredVault, store: VaultStore) -> JSON { field(reloaded(v, store: store)) }

    /// Another device's `partial`, or nil (an older device sends none).
    static func partial(of m: JSON) -> Data? {
        guard m["partial"] is String else { return nil }
        return try? m.bytes("partial")
    }

    /// `v` opened with its own share and `theirs`; nil when there is none or
    /// it does not open the vault.
    static func open(_ v: StoredVault?, with theirs: Data?) -> Reopened? {
        guard let v, let theirs else { return nil }
        guard let u = try? { () throws -> UnlockedVault in
            let challenge = try v.vault.unlockChallenge()
            return try v.vault.unlock(publicShares: try v.share.publicShares(),
                                      partials: [try v.share.partialUnlock(challenge: challenge), theirs])
        }() else { return nil }
        return Reopened(stored: v, unlocked: u)
    }

    /// The first of `partials` that opens `v`.
    static func open(_ v: StoredVault?, withAny partials: [Data?]) -> Reopened? {
        for p in partials { if let r = open(v, with: p) { return r } }
        return nil
    }

    /// Add device, host: the vault's records as `log` parts, each fitting a
    /// frame, before `vault`, so the new device opens with its passwords.
    static func sendLog(_ ch: SecureChannel, log: VaultLog) {
        guard let empty = try? VaultLog().summary(),
              let parts = try? log.deltaPartsFor(theirSummary: empty, maxBytes: UInt64(Wire.maxFrame / 2)) else { return }
        // The bytes themselves: a raw frame carries them as they are, packed (a third of the base64 of the JSON).
        for part in parts { try? ch.send(["t": "log", "delta": part, "of": parts.count]) }
    }
}
