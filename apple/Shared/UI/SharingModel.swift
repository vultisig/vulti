// Sharing in the app model (docs/APP-UI.md "Sharing"; docs/APP-PROTOCOL.md
// "Sharing"). The owner's side works on whatever vault is unlocked, the
// decoy vault included, on that vault's own state. The member's side is
// the `member` folder, beside any vault of the device's own: Get, Add and
// AutoFill use it while locked, and the unlocked vault lists its sites.
import Foundation

extension AppModel {
    // MARK: member device

    /// At launch: the membership, and on a Mac this account's side of the
    /// shared folder (its card, offers, a `.removed` from its owner).
    func setUpSharing() {
        #if os(macOS)
        macMember = MacMember(folder: SharedFolder(), main: store.main, blobs: store.memberBlobs)
        #endif
        refreshSharing()
    }

    /// Mac: what the shared folder says now (at launch and whenever the app
    /// comes to the front while locked).
    func refreshSharing() {
        membership = store.member.membership()
        // A package the AutoFill extension accepted: the files it no longer names go.
        MemberOps.prune(member: store.member, blobs: store.memberBlobs)
        guard let macMember else { return }
        _ = leftIfRemoved()
        if let key = try? quickKey?.publicKey() { macMember.publishCard(name: Self.accountName, key: key) }
        if membership != nil { macMember.deliver() }
        shareOffers = macMember.offers().filter { !offersPutOff.contains($0.id) }
    }

    /// The account's full name ("Shared by" on its packages, its card).
    static var accountName: String {
        #if os(macOS)
        let n = NSFullUserName()
        return n.isEmpty ? NSUserName() : n
        #else
        return ""
        #endif
    }

    /// Mac member account: a `.removed` from the owner makes it leave and
    /// say "No longer shared" once. True if it left.
    func leftIfRemoved() -> Bool {
        guard let macMember, macMember.leaveIfRemoved() else { return false }
        Task { await quick?.eraseShared() }
        membership = nil
        sharedSites = nil
        hasVault = store.hasVault
        notice = ShareError.removed.errorDescription
        refreshUnsynced()
        return true
    }

    /// Mac member account: a changed package is opened under the Get's own
    /// check, before the lookup.
    var memberRefresh: (@Sendable (DeviceKeyProvider) throws -> QuickRefresh?)? {
        guard let macMember, membership?.owner != nil else { return nil }
        return { try macMember.refresh(key: $0) }
    }

    /// After a locked Add on a member: where the save goes, and (Mac
    /// account) its delivery to the shared inbox.
    func memberSaved() {
        guard let m = membership else { return }
        if isMac {
            macMember?.deliver()
            notice = tr("Saved. {0} gets it at their next unlock.", m.from)
        } else {
            notice = tr("Saved. Scan {0}'s code to send it.", m.from)
        }
    }

    /// Leave (confirmed): the shared logins go from this device.
    func leaveSharing() {
        if let macMember { macMember.leave() } else { store.member.leave(blobs: store.memberBlobs) }
        Task { await quick?.eraseShared() }
        membership = nil
        sharedSites = nil
        hasVault = store.hasVault
        notice = nil
        refreshUnsynced()
        memberUpdated = nil
        refreshSharing()
        startAutoSync()
    }

    /// Phone: a scanned share QR. One approval ("Get shared logins?")
    /// covers the package and the quick-store rebuild.
    func scannedShare(_ qr: String, _ id: Int, tailcat: String = "") {
        guard let identity, let key = quickKey, let quick else { return }
        let question = tr("Get shared logins?")
        let store = self.store
        let deviceName = platform.deviceName
        let from = membership?.from
        screen = .working(title: question, hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let g = try await self.auth.authenticate(reason: question)
                grant = g
                let ownKey = try key.publicKey()
                self.show(.working(title: tr("Finding {0}", from ?? tr("their device")), hint: nil, done: false), id)
                let outcome = try await ShareGuest.run(qr: qr, identity: identity, name: deviceName,
                                                       locator: BonjourHosts(tailcat: self.tailcatTarget(tailcat)), main: store.main, quick: quick,
                                                       key: key.provider(g), ownKey: ownKey, grant: g,
                                                       blobs: store.memberBlobs,
                                                       files: { n, total in Task { @MainActor in
                    // Shared files come after the logins; one the owner's device lacks is skipped.
                    self.show(.working(title: tr("Receiving files"), hint: "\(n) / \(total)", done: false), id)
                } },
                                                       reapprove: { [auth = self.auth] in
                    // The scan's approval no longer works: ask again.
                    g.invalidate()
                    let again = try await auth.authenticate(reason: question)
                    grant = again
                    return (key.provider(again), again)
                })
                grant?.invalidate()
                self.membership = store.member.membership()
                self.hasVault = store.hasVault
                self.sharedSites = nil
                // The scan delivered this device's saves to their owner.
                self.refreshUnsynced()
                if id == self.flow { self.task = nil }
                if self.autoSync.browser == nil { self.startAutoSync() }
                switch outcome {
                case .shared(let name): self.show(.finished(title: tr("Shared by {0}", name), hint: ""), id)
                case .updated: self.show(.finished(title: tr("Updated"), hint: ""), id)
                }
            } catch {
                grant?.invalidate()
                self.membership = store.member.membership()
                self.hasVault = store.hasVault
                self.refreshUnsynced()
                if (error as? ShareError) == .removed, id == self.flow {
                    // "No longer shared" once; the device has no vault now.
                    self.stopFlow()
                    self.notice = ShareError.removed.errorDescription
                    self.screen = self.resting
                    return
                }
                self.fail(error, id)
            }
        }
    }

    /// Mac account: Use. One approval, then the package is opened and
    /// accepted, and its file's owner is pinned.
    func useOffer(_ offer: SharedFolder.Offer) {
        guard let macMember, let key = quickKey, let quick else { return }
        Task {
            var grant: AuthGrant?
            do {
                let g = try await auth.authenticate(reason: tr("Use shared logins"))
                grant = g
                let ownKey = try key.publicKey()
                _ = try await macMember.use(offer, key: key.provider(g), ownKey: ownKey, quick: quick, grant: g)
                g.invalidate()
            } catch is AuthCancelled {
            } catch {
                grant?.invalidate()
                self.error = FailureText.describe(error)
            }
            self.hasVault = self.store.hasVault
            self.refreshSharing()
            if self.autoSync.browser == nil { self.startAutoSync() }
        }
    }

    /// Mac account: Not now (until the app starts again).
    func putOff(_ offer: SharedFolder.Offer) {
        offersPutOff.insert(offer.id)
        shareOffers.removeAll { $0.id == offer.id }
    }

    /// Mac: the app came to the front. Unlocked: take in the shared inbox;
    /// locked: look at the shared folder again.
    func cameToFront() {
        remindAboutInbox()
        sendCodesOut()
        if let device {
            Task {
                do { try await device.cameToFront() } catch { Log.net("share: \(error)") }
                self.refreshShareAccounts()
            }
        } else {
            refreshSharing()
            refreshUnsynced()
        }
    }

    /// The unlocked vault's "with me" list: the sites in the last package
    /// taken, opened under the session's user check. nil until loaded, or
    /// when there is no package to open (scan the owner's code again).
    func loadSharedSites() {
        guard membership != nil, let device, let key = quickKey else { return }
        let member = store.member
        let auth = self.auth
        Task {
            do {
                let grant = try await device.grant.grant(auth, reason: tr("Show shared sites"))
                let sites = try await Task.detached { try MemberOps.sites(member: member, key: key.provider(grant)) }.value
                self.sharedSites = sites ?? []
                self.sharedSitesMissing = sites == nil
            } catch is AuthCancelled {
            } catch {
                self.error = FailureText.describe(error)
            }
        }
    }

    // MARK: a file shared with this device

    /// Where a member's shared files are: its `member/blobs/`, or (an
    /// account on the owner's Mac) the shared folder, read in place.
    var memberFiles: MemberFiles {
        MemberFiles(member: store.member, blobs: store.memberBlobs, folder: macMember?.folder)
    }

    /// The file is on this device (false: "Not on this device yet").
    func hasSharedFile(_ ref: FileRef) -> Bool { memberFiles.has(ref) }

    /// A shared file a Get found, decrypted: no unlock is needed.
    func sharedFileData(_ ref: FileRef) async -> Data? {
        let files = memberFiles
        do { return try await Task.detached { try files.open(ref) }.value } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Open: a decrypted copy for Quick Look, as an unlocked vault makes.
    func sharedPreview(_ ref: FileRef) async -> URL? {
        guard let data = await sharedFileData(ref) else { return nil }
        return await previewCopy(data, name: ref.name)
    }

    // MARK: owner (unlocked)

    /// Mac: packages for other accounts follow the unlocked vault.
    var shareContext: ShareContext? {
        macMember.map { ShareContext(folder: $0.folder, from: Self.accountName) }
    }

    var sharedState: SharedState { ShareOps.state(contents) }

    /// Ids of what members get now (`sharedLogins`).
    var sharedIds: Set<String> { idSets.shared }

    /// The entry can be shared (`shareableKinds`): it gets a Share control.
    /// Not a login with only a passkey or a one-time code, a retired entry,
    /// or a photo kept with a card or an ID.
    func canShare(_ e: Entry) -> Bool { shareable[e.id] != nil }

    /// The entry's whole kind is switched on in Settings, Sharing: it is
    /// shared whatever `ids` says, and its own control is on and disabled.
    func kindShared(_ e: Entry, member: String? = nil) -> Bool {
        let s = ShareOps.state(contents, member: member)
        return shareable[e.id].map { ShareOps.isOn(s, kind: $0) } ?? false
    }

    /// The "Shared" switch: marked, or its kind switched on. `member`: in
    /// that member's own choice; nil: the default.
    func isMarkedShared(_ e: Entry, member: String? = nil) -> Bool {
        kindShared(e, member: member) || (canShare(e) && ShareOps.state(contents, member: member).ids.contains(e.id))
    }

    func setShared(_ e: Entry, _ on: Bool, member: String? = nil) {
        guard let device, canShare(e), !kindShared(e, member: member) else { return }
        Task {
            do { try await device.setShared(e.id, on, member: member) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// A whole kind's switch in the Sharing pane (`shareKinds()`).
    func setShareKind(_ kind: String, _ on: Bool, member: String? = nil) {
        guard let device else { return }
        Task {
            do { try await device.setShareKind(kind, on, member: member) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// Everything: every kind's switch at once.
    func setShareEverything(_ on: Bool, member: String? = nil) {
        guard let device else { return }
        Task {
            do { try await device.setShareEverything(on, member: member) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// A member's "Same as everyone else" off: its own choice, starting as the default.
    func setOwnChoice(_ m: SharedMember, _ on: Bool) {
        guard let device else { return }
        Task {
            do { try await device.setOwnChoice(m.id, on) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// A bot's Logins: Ask first or Always available (SPEC.md 6.33).
    func setAskFirst(_ m: SharedMember, _ on: Bool) {
        guard let device else { return }
        Task {
            do { try await device.setAskFirst(m.id, on) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// Under Ask first, one login Always available for the bot, or not.
    func setAlwaysAvailable(_ m: SharedMember, id: String, _ on: Bool) {
        guard let device else { return }
        Task {
            do { try await device.setAlwaysAvailable(m.id, id: id, on) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// The logins a bot gets (Always available or not), A to Z.
    func botLogins(_ m: SharedMember) -> [Entry] {
        ShareOps.logins(contents, member: m.id).filter { $0.item == nil && $0.file == nil }.sorted {
            let order = Sites.shown($0.host).localizedCaseInsensitiveCompare(Sites.shown($1.host))
            return order != .orderedSame ? order == .orderedAscending : $0.username < $1.username
        }
    }

    /// The Sharing pane's rows: each kind with its entries that can be
    /// shared, A to Z by title, and how many of them are shared (with
    /// `member`, or by default).
    func shareRows(member: String? = nil) -> [ShareKindRow] {
        let shared = member == nil ? sharedIds : ShareOps.ids(contents, member: member)
        return ShareOps.rows(contents, shareable: shareable, shared: shared)
    }

    /// The quiet line under Settings' Sharing row: "Off" while nobody is
    /// shared with, else "<p> people · <n> shared".
    var sharingSummary: String {
        let p = sharedState.members.count
        return p == 0 ? tr("Off") : trn(p, "{0} people · {1} shared", sharedIds.count)
    }

    func removeMember(_ m: SharedMember) {
        guard let device else { return }
        Task {
            do { try await device.removeMember(m.id) } catch { self.error = FailureText.describe(error) }
            self.refreshShareAccounts()
        }
    }

    /// Mac: accounts with a valid card that are not members.
    func refreshShareAccounts() {
        guard let macMember, device != nil else { shareAccounts = []; return }
        let members = Set(sharedState.members.filter { $0.kind == "mac" }.map(\.uid))
        shareAccounts = macMember.folder.cards().filter { !members.contains($0.uid) }
    }

    /// Mac: Share with a Mac account.
    func shareWithAccount(_ card: SharedFolder.Card) {
        guard let device else { return }
        Task {
            do {
                try await device.addMember(ShareOps.newMember(name: card.name, kind: "mac", key: card.key,
                                                              identity: Data(), uid: card.uid))
            } catch {
                self.error = FailureText.describe(error)
            }
            self.refreshShareAccounts()
        }
    }

    /// Share with a phone: the share QR. A new phone is asked about
    /// ("Share with <name>?"); a member gets its update with no question.
    func shareWithPhone() {
        guard let identity, let device else { return }
        let id = begin()
        let deviceName = platform.deviceName
        screen = .working(title: "", hint: nil, done: false)
        hostingShare = true
        task = Task {
            defer { shareHostEnded(id) }
            do {
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let r = try await ShareHost.run(
                    server: server, identity: identity, device: device, from: deviceName,
                    showQR: { qr in Task { @MainActor in self.show(.sharing(qr: qr), id) } },
                    accepted: { Task { @MainActor in self.show(.working(title: "", hint: nil, done: false), id) } },
                    progress: { p in Task { @MainActor in
                        guard id == self.flow else { return }
                        self.shareSend = p
                        let title = p.files ? tr("Sending files to {0}", p.name) : p.receiving ? tr("Sending to {0}", p.name) : tr("Confirm on {0}", p.name)
                        self.show(.working(title: title, hint: nil, done: false), id)
                    } },
                    ask: { name in try await self.askShare(name, id) })
                guard id == self.flow else { return }
                self.server?.stop()
                self.server = nil
                self.task = nil
                // The picture ends ticked, its bar full.
                if var p = self.shareSend {
                    p.receiving = true
                    p.done = p.total
                    p.end = .done
                    self.shareSend = p
                }
                self.show(.finished(title: tr("Shared with {0}", r.name), hint: ""), id)
            } catch {
                // Don't: back to the vault.
                if (error as? ShareError) == .denied, id == self.flow {
                    self.stopFlow()
                    self.screen = self.resting
                    return
                }
                // The picture stays, red at the step it reached.
                let sending = id == self.flow ? self.shareSend : nil
                self.fail(error, id)
                if var p = sending, case .failed = self.screen {
                    p.end = .failed
                    self.shareSend = p
                }
            }
        }
    }

    /// The share ended (shared, failed, Don't or Cancel).
    private func shareHostEnded(_ id: Int) {
        // Cancel, or another flow, already cleared it (`stopFlow`).
        guard id == flow else { return }
        hostingShare = false
    }

    private func askShare(_ name: String, _ id: Int) async throws -> Bool {
        let answer = OneShot<Bool>()
        guard id == flow else { throw ProtocolError.cancelled }
        shareAnswer = answer
        screen = .shareAsk(name: name)
        return try await answer.wait()
    }

    /// Share / Don't.
    func answerShare(_ yes: Bool) {
        let a = shareAnswer
        shareAnswer = nil
        if yes { screen = .working(title: "", hint: nil, done: false) }
        a?.resolve(yes)
    }
}
