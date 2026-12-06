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
        macMember = MacMember(folder: SharedFolder(), main: store.main)
        #endif
        refreshSharing()
    }

    /// Mac: what the shared folder says now (at launch and whenever the app
    /// comes to the front while locked).
    func refreshSharing() {
        membership = store.member.membership()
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
        hasMain = store.hasMain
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
            notice = "Saved. \(m.from) gets it at their next unlock."
        } else {
            notice = "Saved. Scan \(m.from)'s code to send it."
        }
    }

    /// Leave (confirmed): the shared logins go from this device.
    func leaveSharing() {
        if let macMember { macMember.leave() } else { store.member.leave() }
        Task { await quick?.eraseShared() }
        membership = nil
        sharedSites = nil
        hasMain = store.hasMain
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
        let question = "Get shared logins?"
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
                self.show(.working(title: "Finding \(from ?? "their device")", hint: nil, done: false), id)
                let outcome = try await ShareGuest.run(qr: qr, identity: identity, name: deviceName,
                                                       locator: BonjourHosts(tailcat: self.tailcatTarget(tailcat)), main: store.main, quick: quick,
                                                       key: key.provider(g), ownKey: ownKey, grant: g,
                                                       reapprove: { [auth = self.auth] in
                    // The scan's approval no longer works: ask again.
                    g.invalidate()
                    let again = try await auth.authenticate(reason: question)
                    grant = again
                    return (key.provider(again), again)
                })
                grant?.invalidate()
                self.membership = store.member.membership()
                self.hasMain = store.hasMain
                self.sharedSites = nil
                // The scan delivered this device's saves to their owner.
                self.refreshUnsynced()
                if id == self.flow { self.task = nil }
                if self.autoSync.browser == nil { self.startAutoSync() }
                switch outcome {
                case .shared(let name): self.show(.finished(title: "Shared by \(name)", hint: ""), id)
                case .updated: self.show(.finished(title: "Updated", hint: ""), id)
                }
            } catch {
                grant?.invalidate()
                self.membership = store.member.membership()
                self.hasMain = store.hasMain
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
                let g = try await auth.authenticate(reason: "Use shared logins")
                grant = g
                let ownKey = try key.publicKey()
                _ = try await macMember.use(offer, key: key.provider(g), ownKey: ownKey, quick: quick, grant: g)
                g.invalidate()
            } catch is AuthCancelled {
            } catch {
                grant?.invalidate()
                self.error = FailureText.describe(error)
            }
            self.hasMain = self.store.hasMain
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
                let grant = try await device.grant.grant(auth, reason: "Show shared sites")
                let sites = try await Task.detached { try MemberOps.sites(member: member, key: key.provider(grant)) }.value
                self.sharedSites = sites ?? []
                self.sharedSitesMissing = sites == nil
            } catch is AuthCancelled {
            } catch {
                self.error = FailureText.describe(error)
            }
        }
    }

    // MARK: owner (unlocked)

    /// Mac: packages for other accounts follow the unlocked vault.
    var shareContext: ShareContext? {
        macMember.map { ShareContext(folder: $0.folder, from: Self.accountName) }
    }

    var sharedState: SharedState { ShareOps.state(contents) }

    /// Ids of what members get now (`sharedLogins`).
    var sharedIds: Set<String> { idSets.shared }

    /// The "Shared" switch: marked (or every login shared). A secure note is
    /// shared one by one, whatever "Share all logins" says (SPEC.md 6.11).
    func isMarkedShared(_ e: Entry) -> Bool {
        if Self.isNote(e) { return sharedState.ids.contains(e.id) }
        return sharedState.all || sharedState.ids.contains(e.id)
    }

    /// A secure note: the one kind of item that can be shared.
    static func isNote(_ e: Entry) -> Bool { e.item?.kind == "note" }

    func setShared(_ e: Entry, _ on: Bool) {
        guard let device, e.file == nil, e.item == nil || Self.isNote(e), Self.isNote(e) || !sharedState.all else { return }
        Task {
            do { try await device.setShared(e.id, on) } catch { self.error = FailureText.describe(error) }
        }
    }

    func setShareAll(_ on: Bool) {
        guard let device else { return }
        Task {
            do { try await device.setShareAll(on) } catch { self.error = FailureText.describe(error) }
        }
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
                        self.show(.working(title: p.receiving ? "Sending to \(p.name)" : "Confirm on \(p.name)", hint: nil, done: false), id)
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
                self.show(.finished(title: "Shared with \(r.name)", hint: ""), id)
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

    /// The share ended (shared, failed, Don't or Cancel). Ended while the phone
    /// was in another app: it locks now, as it would have on leaving.
    private func shareHostEnded(_ id: Int) {
        // Cancel, or another flow, already cleared it (`stopFlow`).
        guard id == flow else { return }
        hostingShare = false
        guard awayWhileSharing else { return }
        awayWhileSharing = false
        if device != nil { lock() }
        done()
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
