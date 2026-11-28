// Unlock (`unlock` session) from docs/APP-PROTOCOL.md v3. Any device can
// host (show the QR); any phone can be the guest. Partials go both ways,
// so both devices end unlocked; the caller then opens a `Link` on the
// returned channel.
import Foundation

struct UnlockOutcome: @unchecked Sendable {
    let unlocked: UnlockedVault
    let channel: SecureChannel
    let peerId: UInt8
    let peerName: String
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
            try ch.send(["t": "unlock_request", "challenge": Wire.b64(challenge), "name": name])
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
            return UnlockOutcome(unlocked: unlocked, channel: ch, peerId: peerId, peerName: peerName)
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
        let hostId = try host(of: qr, stored: stored)
        let info = try readOffer(qr: qr)
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: stored.peers(except: stored.deviceId))
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            guard ch.session.peerIdentity() == info.identity else { throw ProtocolError.mismatch("host identity") }
            let request = try await ch.next("unlock_request")
            let challenge = try request.bytes("challenge")
            // 2. Must be our own vault's challenge.
            guard challenge == (try stored.vault.unlockChallenge()) else { throw UnlockError.wrongVault }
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
            try ch.send(["t": "partial", "partial": Wire.b64(mine), "name": name])
            // 4-5. The host's partial; unlock here too.
            let theirs = try await ch.next("partial").bytes("partial")
            let unlocked = try stored.vault.unlock(publicShares: try stored.share.publicShares(), partials: [mine, theirs])
            return UnlockOutcome(unlocked: unlocked, channel: ch, peerId: hostId, peerName: hostName)
        } catch {
            if case ProtocolError.denied = error { throw error }
            ch.fail((error as? LocalizedError)?.errorDescription ?? "\(error)")
            throw error
        }
    }
}

enum UnlockError: Error, LocalizedError, Equatable {
    case wrongVault
    var errorDescription: String? { "Not your vault" }
}

enum VaultNameError: Error, LocalizedError {
    /// Add vault on the Mac: the name is in use there.
    case taken
    /// A phone scanned a setup QR for a name it already has a vault under.
    case alreadySetUp
    /// A phone scanned an unlock QR for a vault it does not have.
    case missing(String)

    var errorDescription: String? {
        switch self {
        case .taken: return "Already a vault with that name"
        case .alreadySetUp: return "Already set up"
        case .missing(let name): return "No vault \(name) on this phone"
        }
    }
}

enum DeviceNames {
    /// Used when a device has not sent its name (matches Android).
    static func fallback(_ id: UInt8) -> String { id == 1 ? "Mac" : "phone" }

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
