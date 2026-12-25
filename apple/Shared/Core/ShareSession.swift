// The `share` session (docs/APP-PROTOCOL.md "Phones: the `share` session"):
// the owner's unlocked device hosts a QR that is exactly
// `SessionInitiator(.share).qr()`; another person's phone scans it to join,
// to get what is shared now (the shared files' blobs after the package, on
// the same session), and to deliver its saves.
import Foundation

/// Share host: where the other phone has got to, for the picture on the
/// owner's device. `receiving` false: its user confirms there; true: it
/// locks each site to its key, `done` of `total` (`share_progress`).
/// `files`: the shared files follow, `done` of the `total` it asked for.
struct ShareSending: Equatable, Sendable {
    enum End: Equatable, Sendable { case running, done, failed }
    var name: String
    var receiving = false
    var files = false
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
                    tailcat: TailcatNode? = TailcatNode.shared,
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
            // `holds_also`: the vaults in the scanning device's other homes
            // that this host is a device of; this vault among them is the
            // same answer.
            let mine = ShareOps.mark((try? device.session.stored.vault.toBytes()) ?? Data())
            if device.session.stored.roster.holds(peer),
               (hello["holds"] as? String).map({ $0 == mine }) ?? true
                || ((hello["holds_also"] as? [Any]) ?? []).prefix(4).contains(where: { $0 as? String == mine }) {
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
                // Any saves of a phone that is not a member are ignored. One that
                // joined with vulti-agent is a bot, on Ask first (SPEC.md 6.33).
                let agent = (hello["agent"] as? NSNumber)?.boolValue == true
                member = try await device.addMember(ShareOps.newMember(name: name, kind: "phone", key: key,
                                                                       identity: peer, uid: 0, agent: agent))
                joined = true
            } else if let m = state.members.first(where: { $0.id == memberId }), !m.identity.isEmpty,
                      Pin.same(m.identity, peer), m.key == key || ShareOps.isDeviceKey(key) {
                let saves = ((hello["saves"] as? [Any]) ?? []).prefix(ShareOps.maxSaves)
                    .compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
                try await device.takeIn(saves, from: m.name, memberId: m.id)
                // The same device with a new quick key (Android moved it out of
                // StrongBox): the package is sealed to the new one.
                member = m.key == key ? m : (try await device.updateMemberKey(m.id, key) ?? m)
            } else if !state.members.contains(where: { $0.id == memberId }), !memberRemoved(state: state, memberId: memberId) {
                // Never a member as far as this device knows: it may not have
                // synced since the member was added.
                try? ch.send(["t": "share_denied"])
                ch.closeSoon()
                throw ShareError.denied
            } else {
                try? ch.send(["t": "share_removed"])
                ch.closeSoon()
                throw ShareError.removed
            }
            // The seq it holds, no further ahead than an hour.
            let held = joined ? 0 : min((hello["seq"] as? NSNumber)?.uint64Value ?? 0, VaultOps.now() + 3600)
            progress(ShareSending(name: member.name))
            let sealed = try await device.session.sealShare(for: member, from: from, after: held)
            var pkg: JSON = ["t": "share_package", "package": Wire.b64(sealed.bytes), "blobs": sealed.blobs]
            for (k, v) in device.tailcatFields(own: tailcat?.address, at: tailcat?.addressAt ?? 0, to: nil) { pkg[k] = v }
            try ch.send(pkg)
            // The shared files' blobs it asks for: only those shared now, only
            // while unlocked; anything else gets `blob_none`.
            let moved = Box<Date>(), asked = Box<Int>(), answered = Box<Int>()
            let shownName = member.name
            let pieces = BlobPieces(channel: ch, read: { device.sharedBlob($0, member: member.id) }, store: { _, _ in }, sent: { done in
                moved.value = Date()
                guard done else { return }
                let n = (answered.value ?? 0) + 1
                answered.value = n
                progress(ShareSending(name: shownName, receiving: true, files: true, done: n, total: max(asked.value ?? 0, n)))
            })
            defer { pieces.stop() }
            // A guest may ask its user only now (Android). Each share_progress,
            // each blob_want and each piece sent gives the whole wait again.
            while true {
                let m: JSON
                do {
                    m = try await withTimeout(120) {
                        try await ch.next { ["share_done", "share_progress", "blob_want"].contains($0.t) }
                    }
                } catch ProtocolError.timeout {
                    if let at = moved.value, Date().timeIntervalSince(at) < 120 { continue }
                    throw ProtocolError.timeout
                }
                if m.t == "share_done" { break }
                if m.t == "blob_want" {
                    asked.value = (asked.value ?? 0) + ((m["ids"] as? [Any])?.count ?? 0)
                    _ = await pieces.handle(m)
                    continue
                }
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
    /// any vault of the device's own; the shared files' blobs in `blobs`
    /// (this device's `member/blobs/`), `files` saying how many of those it
    /// asked for have been answered. Throws `ShareError.ownVault` for this
    /// device's own vault, `.denied` when the owner chose Don't, and
    /// `.removed` (after leaving) when the owner no longer shares with it.
    static func run(qr: String, identity: IdentityKeyProvider, name: String, locator: HostLocator,
                    main: SharedContainer, quick: QuickTier, key: DeviceKeyProvider, ownKey: Data,
                    grant: AuthGrant, blobs: BlobStore? = nil,
                    files: @escaping @Sendable (_ done: Int, _ total: Int) -> Void = { _, _ in },
                    reapprove: (@Sendable () async throws -> (DeviceKeyProvider, AuthGrant))? = nil) async throws -> Outcome {
        let info = try readOffer(qr: qr)
        guard info.purpose == .share else { throw ProtocolError.unexpected("not a share QR") }
        let member = main.member
        let membership = member.membership()
        // A member trusts its owner's devices it knows. The code carries
        // only the host's P-256 key, so the session opens as a guest's would
        // (this code was scanned here) and the host counts as known only if
        // its whole identity, ML-DSA key too, is in the roster. One not known
        // (added, or a key replaced since its last package) must still be
        // named by the package; its saves wait for a device it knows.
        let responder = try SessionResponder(qr: qr, identity: identity, allowedPeers: nil)
        let ch = try await HostConnector.connect(locator: locator, sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        do {
            guard Pin.same(ch.session.peerIdentity(), info.identity) else { throw ProtocolError.mismatch("host identity") }
            let known = membership.map { m in m.roster.values.contains(ch.session.peerIdentity()) } ?? false
            let queued = known ? member.queuedSaves() : []
            var hello: JSON = ["t": "share_hello", "name": name, "key": Wire.b64(ownKey),
                               "member": membership?.member ?? "", "mark": membership?.mark ?? "",
                               "holds": main.mainMark ?? "", "seq": membership?.seq ?? 0,
                               "saves": queued.map { Wire.b64($0.save) },
                               "notes": queued.map { member.peerNotes(of: $0.url) }]
            // The vaults in this device's other home that the host is a
            // device of ("Homes"): the owner never makes one of its vault's
            // own devices a member of it, whichever home holds it.
            let also = main.heldAlso(ch.session.peerIdentity())
            if !also.isEmpty { hello["holds_also"] = also }
            try ch.send(hello)
            let reply = try await ch.next { ["share_package", "share_denied", "share_removed"].contains($0.t) }
            switch reply.t {
            case "share_denied":
                ch.close()
                throw ShareError.denied
            case "share_removed":
                ch.close()
                // Only a device it knows may end its membership.
                if membership != nil && !known { throw VultiError.UnknownDevice }
                if membership != nil {
                    member.leave(blobs: blobs)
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
            // The roster names the host: a code from a device not pinned here is vouched for by nothing else.
            guard package.roster.values.contains(where: { Pin.same($0, ch.session.peerIdentity()) }) else {
                throw ProtocolError.mismatch("roster")
            }
            // This device's own vault, in this home or in its other one: a
            // device never becomes a member of a vault it holds.
            if main.heldHere(package.vault) {
                try? ch.send(["t": "share_done"])
                ch.closeSoon()
                throw ShareError.ownVault
            }
            // A package for another vault: the owner chose Share with that
            // vault open, and this device moves to it (its saves for the old
            // one go, as at Leave).
            let moving = membership.map { ShareOps.mark(package.vault) != $0.mark } ?? false
            // Only a device it knows may move it.
            if moving && !known { throw VultiError.UnknownDevice }
            if let a = try MemberOps.check(package, sealed: sealed, current: moving ? nil : membership, ownKey: ownKey, owner: nil) {
                if moving {
                    member.leave(blobs: blobs)
                    await quick.eraseShared()
                }
                // The owner's device draws the bar (share_progress): the start and the end here.
                let total = QuickTier.quickSites(a.entries)
                try? ch.send(["t": "share_progress", "done": 0, "total": total])
                try await MemberOps.accept(a, member: member, quick: quick, grant: useGrant, blobs: blobs)
                try? ch.send(["t": "share_progress", "done": total, "total": total])
            }
            // The host took them in before it sent the package (not when moving: it ignored them).
            if !moving { member.removeItems(queued.map(\.url)) }
            // The share code's tailcat address: automatic sync dials it from any network.
            member.rememberMemberTc(locator.tailcat?.address, identity: info.identity)
            // And every owner device's address the host sent with the package.
            if let tc = reply["tc"] as? String { member.rememberMemberTc(tc, at: Tailcat.stamp(reply), identity: ch.session.peerIdentity()) }
            if reply["tcs"] != nil { member.learnMemberTcs(Tailcat.addresses(reply["tcs"]), at: Tailcat.stamps(reply["tcs_at"])) }
            // Then the shared files' blobs this device does not hold yet. A
            // host from before this sends no `blobs`: nothing is asked for.
            if let blobs, let ids = reply["blobs"] as? [Any] {
                await fetch(ids.compactMap { $0 as? String }, ch, member: member, into: blobs, progress: files)
            }
            try ch.send(["t": "share_done"])
            ch.closeSoon()
            return membership == nil || moving ? .shared(from: package.from) : .updated(from: package.from)
        } catch {
            if let e = error as? ShareError, e == .denied || e == .removed || e == .ownVault { throw error }
            ch.fail(error.reason)
            throw error
        }
    }

    /// Asks the host for the blobs of `ids` that are not in `blobs` yet and
    /// waits until each has arrived whole, failed its check or been
    /// answered `blob_none`. A blob is kept only if it was asked for here,
    /// came without a gap, is at most `maxBlobSize()` and matches its id
    /// (`BlobPieces`). One that does not come is asked for at a later
    /// session: it never fails the share.
    private static func fetch(_ ids: [String], _ ch: SecureChannel, member: SharedContainer, into blobs: BlobStore,
                              progress: @escaping @Sendable (Int, Int) -> Void) async {
        MemberOps.prune(member: member, blobs: blobs)
        // At most 4096 from one host: more than a package can name.
        let want = blobs.missing(Array(Set(ids.prefix(4096).filter { isFileBlobId(id: $0) })).sorted())
        guard !want.isEmpty else { return }
        let pieces = BlobPieces(channel: ch, read: { _ in nil }, store: { blob, id in
            do { try blobs.write(id, blob) } catch { Log.net("share: blob: \(error)") }
        })
        defer { pieces.stop() }
        progress(0, want.count)
        pieces.want(want)
        do {
            while pieces.waiting > 0 {
                let m = try await withTimeout(120) { try await ch.next { ["blob", "blob_none"].contains($0.t) } }
                _ = await pieces.handle(m)
                progress(want.count - pieces.waiting, want.count)
            }
        } catch {
            Log.net("share: files: \(error)")
        }
    }
}
