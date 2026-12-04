// The `share` session (docs/APP-PROTOCOL.md "Phones: the `share` session"):
// the owner's unlocked device hosts a QR that is exactly
// `SessionInitiator(.share).qr()`; another person's phone scans it to join,
// to get the current shared logins, and to deliver its saves.
import Foundation

/// Share host: where the other phone has got to, for the picture on the
/// owner's device. `receiving` false: its user confirms there; true: it
/// locks each site to its key, `done` of `total` (`share_progress`).
struct ShareSending: Equatable, Sendable {
    enum End: Equatable, Sendable { case running, done, failed }
    var name: String
    var receiving = false
    var done = 0
    var total = 0
    var end: End = .running
}

enum ShareHost {
    struct Shared: Sendable {
        /// The phone's name, as "Shared with <name>".
        let name: String
        /// A new member (the owner was asked), not an update.
        let joined: Bool
    }

    /// Shows the QR, waits for one phone and serves it. `ask` is asked
    /// "Share with <name>?" for a phone that is not a member yet. `from` is
    /// what the package shows as "Shared by".
    static func run(server: HostServer, identity: IdentityKeyProvider, device: UnlockedDevice, from: String,
                    showQR: (String) -> Void, accepted: () -> Void = {},
                    progress: @escaping @Sendable (ShareSending) -> Void = { _ in },
                    ask: @escaping @Sendable (_ name: String) async throws -> Bool) async throws -> Shared {
        // Anyone may scan: who it is comes from `share_hello`.
        let offer = try server.offer(.share, identity: identity, allowedPeers: nil)
        showQR(server.shareQRText(offer))
        let ch: SecureChannel
        do { ch = try await offer.accept() } catch { server.withdraw(offer); throw error }
        accepted()
        do {
            let hello = try await ch.next("share_hello")
            let name = DeviceNames.clean(hello["name"] as? String) ?? DeviceNames.fallback
            let key = try hello.bytes("key")
            let memberId = hello["member"] as? String ?? ""
            let peer = ch.session.peerIdentity()
            // One of this vault's own devices that still holds it (`holds`,
            // its main vault's mark; missing from a version before this). One
            // that deleted the vault is asked about like a new phone.
            if device.session.stored.roster.holds(peer),
               (hello["holds"] as? String).map({ $0 == ShareOps.mark((try? device.session.stored.vault.toBytes()) ?? Data()) }) ?? true {
                try? ch.send(["t": "share_denied"])
                ch.closeSoon()
                throw ShareError.ownVault
            }
            // A member of another vault (this device's decoy vault or its
            // real one, or another vault here) is asked about like a new
            // phone: on Share it moves here. Nothing of it is taken in, and a
            // host never removes a member of another vault.
            let ownMark = ShareOps.mark(try device.session.stored.vault.toBytes())
            let elsewhere = !memberId.isEmpty && hello["mark"] as? String != ownMark
            let state = ShareOps.state(await device.session.contents)
            let member: SharedMember
            var joined = false
            if memberId.isEmpty || elsewhere {
                guard ShareOps.isDeviceKey(key) else { throw ProtocolError.malformed("bad key in share_hello") }
                let ok = try await withThrowingTaskGroup(of: Bool.self) { g in
                    g.addTask { try await ask(name) }
                    // A phone that drops while the owner decides ends it.
                    g.addTask { _ = try await ch.next("never"); return false }
                    defer { g.cancelAll() }
                    return try await g.next() ?? false
                }
                guard ok else {
                    try? ch.send(["t": "share_denied"])
                    ch.closeSoon()
                    throw ShareError.denied
                }
                // Any saves of a phone that is not a member are ignored.
                member = try await device.addMember(ShareOps.newMember(name: name, kind: "phone", key: key,
                                                                       identity: peer, uid: 0))
                joined = true
            } else if let m = state.members.first(where: { $0.id == memberId }), !m.identity.isEmpty,
                      Pin.same(m.identity, peer), m.key == key || ShareOps.isDeviceKey(key) {
                // Pinned by P-256 alone (from before the ML-DSA keys): the whole identity now.
                await device.upgradePin(peer)
                let saves = ((hello["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves)
                    .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
                try await device.takeIn(saves, from: m.name)
                // The same device with a new quick key (Android moved it out of
                // StrongBox): the package is sealed to the new one.
                member = m.key == key ? m : (try await device.updateMemberKey(m.id, key) ?? m)
            } else {
                try? ch.send(["t": "share_removed"])
                ch.closeSoon()
                throw ShareError.removed
            }
            // The seq it holds, no further ahead than an hour.
            let held = joined ? 0 : min((hello["seq"] as? NSNumber)?.uint64Value ?? 0, VaultOps.now() + 3600)
            progress(ShareSending(name: member.name))
            let sealed = try await device.session.sealShare(for: member, from: from, after: held)
            try ch.send(["t": "share_package", "package": Wire.b64(sealed.bytes)])
            // A guest may ask its user only now (Android). Each share_progress
            // gives a big share the whole wait again.
            while true {
                let m = try await withTimeout(120) { try await ch.next { ["share_done", "share_progress"].contains($0.t) } }
                if m.t == "share_done" { break }
                guard let total = (m["total"] as? NSNumber)?.intValue, (0...1_000_000).contains(total),
                      let n = (m["done"] as? NSNumber)?.intValue else { continue }
                progress(ShareSending(name: member.name, receiving: true, done: min(max(n, 0), total), total: total))
            }
            ch.closeSoon()
            // Only after share_done: the member holds what this package was
            // built from. Recorded in the vault, so every owner device shows it.
            let now = VaultOps.now(), digest = sealed.digest, version = sealed.version
            do {
                try await device.trackMember(member.id) { $0.lastSeen = now; $0.synced = digest; $0.syncedVersion = version }
            } catch {
                Log.net("share: track: \(error)")
            }
            return Shared(name: member.name, joined: joined)
        } catch {
            if let e = error as? ShareError, e == .denied || e == .removed || e == .otherVault { throw error }
            ch.fail(error.reason)
            throw error
        }
    }
}

enum ShareGuest {
    enum Outcome: Equatable, Sendable {
        /// Joined: "Shared by <name>".
        case shared(from: String)
        /// A member's scan: "Updated".
        case updated(from: String)
    }

    /// Answers a scanned share QR (the whole text). `key` is the quick
    /// device key under the scan's one approval (`grant`), which also covers
    /// the quick-store rebuild. What it takes goes in `main.member`, beside
    /// any vault of the device's own. Throws `ShareError.ownVault` for this
    /// device's own vault, `.denied` when the owner chose Don't, and
    /// `.removed` (after leaving) when the owner no longer shares with it.
    static func run(qr: String, identity: IdentityKeyProvider, name: String, locator: HostLocator,
                    main: SharedContainer, quick: QuickTier, key: DeviceKeyProvider, ownKey: Data,
                    grant: AuthGrant,
                    reapprove: (@Sendable () async throws -> (DeviceKeyProvider, AuthGrant))? = nil) async throws -> Outcome {
        let info = try readOffer(qr: qr)
        guard info.purpose == .share else { throw ProtocolError.unexpected("not a share QR") }
        let member = main.member
        let membership = member.membership()
        // A member reaches only its own owner's devices.
        let pinned = membership.map { m in m.roster.sorted { $0.key < $1.key }.map(\.value) }
        if let pinned, !pinned.contains(where: { Pin.same($0, info.identity) }) { throw VultiError.UnknownDevice }
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: pinned)
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            guard Pin.same(ch.session.peerIdentity(), info.identity) else { throw ProtocolError.mismatch("host identity") }
            let queued = membership == nil ? [] : member.queuedSaves()
            try ch.send(["t": "share_hello", "name": name, "key": Wire.b64(ownKey),
                         "member": membership?.member ?? "", "mark": membership?.mark ?? "",
                         "holds": main.mainMark ?? "", "seq": membership?.seq ?? 0,
                         "saves": queued.map { Wire.b64($0.save) },
                         "notes": queued.map { member.peerNotes(of: $0.url) }])
            let reply = try await ch.next { ["share_package", "share_denied", "share_removed"].contains($0.t) }
            switch reply.t {
            case "share_denied":
                ch.close()
                throw ShareError.denied
            case "share_removed":
                ch.close()
                if membership != nil {
                    member.leave()
                    await quick.eraseShared()
                }
                throw ShareError.removed
            default: break
            }
            let sealed = try reply.bytes("package")
            // The package is opened under an approval that is still valid:
            // the scan's, or (if that one no longer works) a new one.
            var useKey = key, useGrant = grant
            let package: SharePackage
            do {
                package = try openSharePackage(key: useKey, ownKey: ownKey, sealed: sealed)
            } catch VultiError.DeviceKey(let why) {
                guard let reapprove else { throw VultiError.DeviceKey(reason: why) }
                (useKey, useGrant) = try await reapprove()
                package = try openSharePackage(key: useKey, ownKey: ownKey, sealed: sealed)
            }
            if package.vault == main.vaultBytes() {
                try? ch.send(["t": "share_done"])
                ch.closeSoon()
                throw ShareError.ownVault
            }
            // A package for another vault: the owner chose Share with that
            // vault open, and this device moves to it (its saves for the old
            // one go, as at Leave).
            let moving = membership.map { ShareOps.mark(package.vault) != $0.mark } ?? false
            if let a = try MemberOps.check(package, sealed: sealed, current: moving ? nil : membership, ownKey: ownKey, owner: nil) {
                if moving {
                    member.leave()
                    await quick.eraseShared()
                }
                // The owner's device draws the bar (share_progress): the start and the end here.
                let total = QuickTier.quickSites(a.entries)
                try? ch.send(["t": "share_progress", "done": 0, "total": total])
                try await MemberOps.accept(a, member: member, quick: quick, grant: useGrant)
                try? ch.send(["t": "share_progress", "done": total, "total": total])
            }
            // The host took them in before it sent the package (not when moving: it ignored them).
            if !moving { member.removeItems(queued.map(\.url)) }
            // The share code's tailcat address: automatic sync dials it from any network.
            member.rememberMemberTc(locator.tailcat?.address, identity: info.identity)
            // The owner's device, pinned by P-256 alone: its whole identity now.
            member.upgradeOwnerPin(ch.session.peerIdentity())
            try ch.send(["t": "share_done"])
            ch.closeSoon()
            return membership == nil || moving ? .shared(from: package.from) : .updated(from: package.from)
        } catch {
            if let e = error as? ShareError, e == .denied || e == .removed || e == .ownVault { throw error }
            ch.fail(error.reason)
            throw error
        }
    }
}
