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
}

enum UnlockHost {
    /// Shows a QR (`showQR`), waits for one of this vault's other devices,
    /// sends the challenge and this device's name, takes the guest's
    /// partial, answers with its own, and unlocks. `accepted` is called once
    /// the QR has been answered (stop advertising there).
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                    showQR: (String) -> Void, accepted: () -> Void = {}) async throws -> UnlockOutcome {
        let offer = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
        // The QR names the vault, so the scanning device can find its copy.
        showQR(try qrWithVault(qr: offer.qr, vaultName: stored.name))
        let ch: SecureChannel
        do { ch = try await offer.accept() } catch { server.withdraw(offer); throw error }
        accepted()
        do {
            guard let peerId = stored.roster.first(where: { $0.value == ch.session.peerIdentity() })?.key,
                  peerId != stored.deviceId else { throw VultiError.UnknownDevice }
            // 1. Challenge and name.
            let challenge = try stored.vault.unlockChallenge()
            var request: JSON = ["t": "unlock_request", "challenge": Wire.b64(challenge), "name": name]
            let mine0 = Tailnet.addresses()
            if !mine0.isEmpty { request["addrs"] = mine0 }
            try ch.send(request)
            // 3. The guest's answer.
            let answer = try await ch.next { $0.t == "partial" || $0.t == "denied" }
            guard answer.t == "partial" else {
                ch.closeSoon()
                throw ProtocolError.denied
            }
            let theirs = try answer.bytes("partial")
            let peerName = DeviceNames.clean(answer["name"] as? String) ?? DeviceNames.fallback(peerId)
            // 5 first: the guest's partial must unlock our vault before we
            // hand over ours.
            let mine = try stored.share.partialUnlock(challenge: challenge)
            let unlocked = try stored.vault.unlock(publicShares: try stored.share.publicShares(), partials: [mine, theirs])
            // 4. Our own partial (no `name`: the guest has it from
            // `unlock_request`), so the guest unlocks too.
            try ch.send(["t": "partial", "partial": Wire.b64(mine)])
            return UnlockOutcome(unlocked: unlocked, channel: ch, peerId: peerId, peerName: peerName,
                                 peerAddrs: Tailnet.parse(answer["addrs"]))
        } catch {
            if case ProtocolError.denied = error { throw error }
            ch.fail((error as? LocalizedError)?.errorDescription ?? "\(error)")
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
        guard let id = stored.roster.first(where: { $0.value == info.identity })?.key,
              id != stored.deviceId else { throw VultiError.UnknownDevice }
        return id
    }

    /// Answers a scanned unlock QR (`qr` is the offer part from `splitQr`;
    /// `stored` is the vault found under the name in it, which already took
    /// the user's device-owner authentication). `approve` is asked (with the
    /// host's name) after the challenge has been checked against that vault;
    /// the apps show "Unlocking with <name>" and return true.
    static func run(qr: String, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                    locator: HostLocator,
                    approve: @escaping @Sendable (_ hostName: String) async throws -> Bool) async throws -> UnlockOutcome {
        guard case .unlocked(let outcome) = try await answer(qr: qr, identity: identity, stored: stored, name: name,
                                                             locator: locator, approve: approve, rename: nil) else {
            throw ProtocolError.unexpected("rename")
        }
        return outcome
    }

    /// What a scan of an unlock QR ended in.
    enum Answer {
        case unlocked(UnlockOutcome)
        /// The Mac renamed the vault; this is the new name.
        case renamed(String)
        /// The host added a new device in place of a lost one.
        case added
        /// All three devices made an emergency key (docs/APP-PROTOCOL.md
        /// "The emergency key").
        case emergencyMade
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
    }

    /// `run`, for a QR that may be the Mac's unlock or its rename: the first
    /// message says which.
    static func answer(qr: String, identity: IdentityKeyProvider, stored: StoredVault, name: String,
                       locator: HostLocator,
                       approve: @escaping @Sendable (_ hostName: String) async throws -> Bool,
                       rename: Rename?, add: AddDeviceGuest.Survivor? = nil,
                       emergency: EmergencyGuest.Hooks? = nil) async throws -> Answer {
        let hostId = try host(of: qr, stored: stored)
        let info = try readOffer(qr: qr)
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            guard ch.session.peerIdentity() == info.identity else { throw ProtocolError.mismatch("host identity") }
            let request = try await ch.next {
                ["unlock_request", "rename_request", "add_request", "emergency_request"].contains($0.t)
            }
            let challenge = try request.bytes("challenge")
            // 2. Must be our own vault's challenge.
            guard challenge == (try stored.vault.unlockChallenge()) else { throw UnlockError.wrongVault }
            if request.t == "emergency_request" {
                guard let emergency else { throw ProtocolError.unexpected("emergency key") }
                try await EmergencyGuest.take(ch, stored: stored, host: hostId, request: request, emergency)
                return .emergencyMade
            }
            if request.t == "add_request" {
                guard let add else { throw ProtocolError.unexpected("add device") }
                try await AddDeviceGuest.survive(ch, stored: stored, host: hostId, request: request, add)
                return .added
            }
            if request.t == "rename_request" {
                guard let rename else { throw ProtocolError.unexpected("rename") }
                let newName = try normalizeVaultName(name: try request.string("name"))
                let newSlot = try rename.slot(newName)
                rename.renaming(newName)
                try ch.send(["t": "rename_ready"])
                // Nothing is written before the Mac has both phones.
                _ = try await ch.next("rename_commit")
                try rename.store.copy(stored, to: newSlot)
                try ch.send(["t": "renamed"])
                // Without `rename_done` both names keep opening the vault.
                _ = try await ch.next("rename_done")
                rename.store.dropOld(stored, movedTo: newSlot)
                ch.close()
                return .renamed(newName)
            }
            let hostName = DeviceNames.clean(request["name"] as? String) ?? DeviceNames.fallback(hostId)
            let ok = try await withThrowingTaskGroup(of: Bool.self) { g in
                g.addTask { try await approve(hostName) }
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
            // 3. Only now: the step that lets the host decrypt.
            let mine = try stored.share.partialUnlock(challenge: challenge)
            var partial: JSON = ["t": "partial", "partial": Wire.b64(mine), "name": name]
            let addrs = Tailnet.addresses()
            if !addrs.isEmpty { partial["addrs"] = addrs }
            try ch.send(partial)
            // 4-5. The host's partial; unlock here too.
            let theirs = try await ch.next("partial").bytes("partial")
            let unlocked = try stored.vault.unlock(publicShares: try stored.share.publicShares(), partials: [mine, theirs])
            return .unlocked(UnlockOutcome(unlocked: unlocked, channel: ch, peerId: hostId, peerName: hostName,
                                           peerAddrs: Tailnet.parse(request["addrs"])))
        } catch {
            if case ProtocolError.denied = error { throw error }
            ch.fail((error as? LocalizedError)?.errorDescription ?? "\(error)")
            throw error
        }
    }
}

/// The Mac's side of a rename (docs/APP-PROTOCOL.md "Renaming the vault"):
/// both phones scan in turn, then all three move the vault to the new
/// name's slot together.
enum RenameHost {
    /// `stored` is the unlocked vault, `newSlot` the slot for `newName` on
    /// this Mac. `showQR` gets the QR for phone 1, then for phone 2.
    static func run(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, store: VaultStore,
                    newName: String, newSlot: VaultSlot, name: String,
                    showQR: (_ phone: UInt8, _ qr: String) -> Void,
                    committing: () -> Void = {}) async throws {
        let newName = try normalizeVaultName(name: newName)
        var channels: [SecureChannel] = []
        do {
            let challenge = try stored.vault.unlockChallenge()
            // Every other device of the vault: one in a two-device vault.
            let others = max(1, stored.roster.count - 1)
            for phone in 1 ... UInt8(others) {
                let offer = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
                showQR(phone, try qrWithVault(qr: offer.qr, vaultName: stored.name))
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
                guard !channels.contains(where: { $0.session.peerIdentity() == ch.session.peerIdentity() }) else {
                    ch.fail("scan with your other device")
                    throw ProtocolError.mismatch("same phone twice")
                }
                channels.append(ch)
                try ch.send(["t": "rename_request", "challenge": Wire.b64(challenge), "name": newName, "host": name])
                _ = try await ch.next("rename_ready")
            }
            committing()
            for ch in channels { try ch.send(["t": "rename_commit"]) }
            for ch in channels { _ = try await ch.next("renamed") }
            try store.copy(stored, to: newSlot)
            for ch in channels { try ch.send(["t": "rename_done"]) }
            store.dropOld(stored, movedTo: newSlot)
            channels.forEach { $0.closeSoon() }
        } catch {
            let reason = (error as? LocalizedError)?.errorDescription ?? "\(error)"
            channels.forEach { $0.fail(reason) }
            throw error
        }
    }
}

enum UnlockError: Error, LocalizedError, Equatable {
    case wrongVault
    var errorDescription: String? { "Not your vault" }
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
        case .taken: return "This device already has a vault"
        case .alreadySetUp: return "Already set up"
        case .missing: return "No vault on this device"
        }
    }
}

enum DeviceNames {
    /// Used when a device has not sent its name (matches Android).
    static func fallback(_ id: UInt8) -> String { _ = id; return "Other device" }

    /// Trims a received name; nil if empty. Capped so a peer cannot flood the UI.
    static func clean(_ s: String?) -> String? {
        guard let t = s?.trimmingCharacters(in: .whitespacesAndNewlines), !t.isEmpty else { return nil }
        return String(t.prefix(64))
    }
}

/// One short line for a failed flow (the cross screen).
enum FailureText {
    static func describe(_ error: Error) -> String {
        switch error {
        case ProtocolError.denied: return "Denied"
        case ProtocolError.noHub, ProtocolError.timeout: return "Other device not found"
        case ProtocolError.closed: return "Connection lost"
        case ProtocolError.remote(let why): return why == "denied" ? "Denied" : "The other device stopped"
        case VultiError.UnknownDevice: return "Not one of your devices"
        case UnlockError.wrongVault: return "Not your vault"
        case VultiError.HandshakeFailed: return "Could not connect securely"
        case let e as LocalizedError: return e.errorDescription ?? "Failed"
        default:
            let ns = error as NSError
            if ns.domain == "Network.NWError" || ns.domain == NSPOSIXErrorDomain { return "Connection lost" }
            return "Failed"
        }
    }
}
