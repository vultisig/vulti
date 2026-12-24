// The browser bridge's requests, as the app answers them (docs/APP-PROTOCOL.md
// "Homes", "Outside the app"): everything outside the app reads and writes
// the active vault only, the home in front. A request belongs to the home
// that was in front when it arrived: that home is taken once, and nothing
// reads the front again after a user check. While a request waits on its
// check the front is held (`frontHolds`): nothing brings the other home
// forward meanwhile.
//
// The handlers are written against `BrowserModel`, the few things they need
// from the app's model, so the harness runs these same handlers over real
// homes and quick tiers.
import Foundation

#if os(macOS)
@MainActor
protocol BrowserModel: AnyObject {
    var homes: Homes { get }
    /// The home in front.
    var home: Home { get }
    func quick(of h: Home) -> QuickTier?
    var browserAuth: any Authenticator { get }
    /// A vault is open here.
    var vaultOpen: Bool { get }
    /// The open vault, and its entries.
    var device: UnlockedDevice? { get }
    var browserEntries: [Entry] { get }
    /// There is a vault or shared logins to look in.
    var hasAnyVault: Bool { get }
    /// The app is on its locked or unlocked home: a save may start.
    var browserIdle: Bool { get }
    /// Something holds the home in front (a flow, a user check, a setup,
    /// the colour picker, a request counted in `frontHolds`): the front
    /// does not change now.
    var frontBusy: Bool { get }
    var frontHolds: Int { get set }
    /// Brings `h` to the front, as a tap on its logo does. False: refused (`frontBusy`).
    @discardableResult func bringToFront(_ h: Home) -> Bool
    /// The Add flow with the browser's login; false: not saved.
    func browserAdd(site: String, username: String, password: String, loginPage: String) async -> Bool
    /// A locked save was made: the counts shown are read again.
    func browserSaved()
    /// The app comes forward on that entry's page.
    func browserShow(entry id: String)
    var browserAgent: AgentRotations? { get }
}

/// The bridge's requests, answered by the app's model (`BrowserModel`).
struct BrowserModelActions<M: BrowserModel & Sendable>: BrowserActions {
    weak var model: M?

    init(model: M) { self.model = model }

    private static var closing: BrowserFailure { BrowserFailure("Vulti is closing") }

    func query(host: String) async -> Result<[Credential], BrowserFailure> {
        await queryActive(host: host).map(\.rows)
    }

    func queryActive(host: String) async -> Result<Served<Credential>, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserGet(host)
    }

    func homes() async -> [BrowserVault] { await model?.browserHomes ?? [] }

    func front(mark: String) async -> BrowserFailure? {
        guard let model else { return Self.closing }
        return await model.browserFront(mark: mark)
    }

    func locked() async -> Bool? {
        guard let model else { return nil }
        return await model.browserLocked
    }

    func find(query: String) async -> Result<[FoundLogin], BrowserFailure> {
        await findActive(query: query).map(\.rows)
    }

    func findActive(query: String) async -> Result<Served<FoundLogin>, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserFind(query)
    }

    func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserSave(host: host, username: username, password: password, url: url)
    }

    func used(host: String, username: String, on: String?) async -> UsedReply {
        await used(host: host, username: username, on: on, mark: nil)
    }

    func used(host: String, username: String, on: String?, mark: String?) async -> UsedReply {
        await model?.browserUsed(host: host, username: username, on: on, mark: mark) ?? UsedReply()
    }

    func addCode(_ code: Totp, host: String, username: String) async -> Result<AddedCode, BrowserFailure> {
        await addCode(code, host: host, username: username, mark: nil)
    }

    func addCode(_ code: Totp, host: String, username: String, mark: String?) async -> Result<AddedCode, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserAddCode(code, host: host, username: username, mark: mark)
    }

    /// A member's Ask for code, of a login the active vault's Get gave.
    func codeAsk(host: String, username: String, mark: String?) async -> Result<String, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserCodeAsk(host: host, username: username, mark: mark)
    }

    func codeAskStatusActive(id: String) async -> Result<CodeAsks.Status?, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserCodeAskStatus(id: id)
    }

    /// The forms' Generate, with their kept options (VaultViews `generator.*`).
    /// The popup's own options change the kept ones; its longest length is
    /// for this password only.
    func generate(style: BrowserGenStyle?) async -> BrowserGenerated? {
        let d = UserDefaults.standard
        if let w = style?.words { d.set(min(max(w, 2), 5), forKey: "generator.words") }
        if let x = style?.digits { d.set(x, forKey: "generator.digits") }
        if let x = style?.special { d.set(x, forKey: "generator.special") }
        let words = min(max(d.object(forKey: "generator.words") as? Int ?? 3, 2), 5)
        let digits = d.object(forKey: "generator.digits") as? Bool ?? true
        let special = d.object(forKey: "generator.special") as? Bool ?? true
        guard let p = try? AgentPasswordStyle.fitted(PasswordStyle(words: UInt8(words), digits: digits, special: special), max: style?.max) else { return nil }
        return BrowserGenerated(password: p, words: words, digits: digits, special: special)
    }

    func edit(host: String, before: String, username: String, password: String, site: String?) async -> Result<Bool, BrowserFailure> {
        await edit(host: host, before: before, username: username, password: password, site: site, mark: nil)
    }

    func edit(host: String, before: String, username: String, password: String, site: String?, mark: String?) async -> Result<Bool, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserEdit(host: host, before: before, username: username, password: password, site: site, mark: mark)
    }

    func cards(host: String) async -> Result<[BrowserCard], BrowserFailure> {
        await cardsActive(host: host).map(\.rows)
    }

    func cardsActive(host: String) async -> Result<Served<BrowserCard>, BrowserFailure> {
        guard let model else { return .failure(Self.closing) }
        return await model.browserCards(host: host)
    }

    func agentFill(host: String) async -> AgentFill? {
        guard let agent = await MainActor.run(body: { model?.browserAgent }) else { return nil }
        return await agent.fill(host: host)
    }

    func agentFilled(rotation: String, report: AgentFillReport) async {
        guard let agent = await MainActor.run(body: { model?.browserAgent }) else { return }
        await agent.filled(rotation, report)
    }
}

/// The logins the last Get of each page found on one of their alternate
/// sites (SPEC.md 6.32), by page site and username: the site each is saved
/// for, so what the extension then asks about that login (used, Edit, Save
/// 2FA code) is done under its own site. In memory only.
final class BrowserHomes: @unchecked Sendable {
    static let shared = BrowserHomes()
    private let lock = NSLock()
    private var homes: [String: [String: String]] = [:]

    /// `vault`: the mark of the vault the logins are of. What the Get of
    /// one vault found says nothing once the other is the active one.
    private static func key(_ page: String, _ vault: String?) -> String { "\(vault ?? "") \(Sites.lookupHost(page) ?? page)" }

    func note(page: String, _ found: [Credential], vault: String?) {
        let m = Dictionary(found.filter { !$0.home.isEmpty }.map { ($0.username, $0.home) }, uniquingKeysWith: { a, _ in a })
        lock.withLock { homes[Self.key(page, vault)] = m.isEmpty ? nil : m }
    }

    func home(page: String, username: String, vault: String?) -> String? {
        lock.withLock { homes[Self.key(page, vault)]?[username] }
    }
}

extension BrowserModel {
    /// While a request waits on its user check the home in front is held:
    /// nothing brings the other one forward meanwhile (`frontBusy`).
    private func holdingFront<T>(_ body: () async -> T) async -> T {
        frontHolds += 1
        defer { frontHolds -= 1 }
        return await body()
    }

    /// The popup's search: the locked home's Get for what was typed (a
    /// bare name or a site), one user check, logins only. The popup shows
    /// them with Copy and never fills them into the page.
    func browserFind(_ query: String) async -> Result<Served<FoundLogin>, BrowserFailure> {
        await holdingFront { await browserFindHeld(query) }
    }

    private func browserFindHeld(_ query: String) async -> Result<Served<FoundLogin>, BrowserFailure> {
        // The active vault, as it is when the request arrives: nothing of the other is looked in.
        let target = home
        guard browserHasVault else { return .failure(BrowserFailure("No vault")) }
        guard let quick = quick(of: target) else { return .failure(BrowserFailure("No device key")) }
        do {
            guard let found = try await quick.findWithFiles(site: query) else { return .failure(BrowserFailure("Not a site")) }
            // Another vault came to the front during the user check: nothing of this one goes out for it.
            guard home === target else { return .failure(ActiveVault.gone) }
            return .success(Served(found.filter { $0.file == nil && $0.card == nil && $0.item == nil }, mark: target.mark))
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// Fill: the Get flow for the browser's site, in the active vault.
    func browserGet(_ host: String) async -> Result<Served<Credential>, BrowserFailure> {
        await holdingFront { await browserGetHeld(host) }
    }

    private func browserGetHeld(_ host: String) async -> Result<Served<Credential>, BrowserFailure> {
        // The active vault, as it is when the request arrives.
        let target = home, mark = target.mark
        guard browserHasVault else { return .failure(BrowserFailure("No vault")) }
        guard let quick = quick(of: target) else { return .failure(BrowserFailure("No device key")) }
        do {
            // Open here: its stale store is rebuilt under the same check.
            let before = device
            let stale = before?.staleEntries()
            let recent = before?.recentIds() ?? []
            var found = try await quick.get(site: host, rebuildFirst: stale, recent: recent) ?? []
            // Another vault came to the front during the user check: nothing of this one goes out for it.
            guard home === target else { return .failure(ActiveVault.gone) }
            // Unlocked here, now that the check has ended (a vault locked
            // during it gives no whole code): the vault's whole code fills,
            // as Show code would show it; no piece goes out (SPEC.md 6.23).
            // The front was held and is `target`, so an open vault is its.
            let open = device
            if let open, !open.isLocked { found = BrowserRequests.wholeCodes(found, host: host, entries: open.state.contents.entries) }
            if stale != nil, open === before { before?.markFresh() }
            // Its piece of a code goes to the vault's devices that are here,
            // which show "site · username · 2FA" (SPEC.md 6.23), once the
            // extension fills that login (`browserUsed`): not every login's
            // when the site has several.
            CodePieces.shared.hold(found, host: host, mark: mark)
            BrowserHomes.shared.note(page: host, found, vault: mark)
            // A member's shared login whose code the owner keeps: Ask for code may follow (SPEC.md 6.30).
            // (Of the vault those logins are shared from: the home's membership.)
            let shared = target.store.member.membership()?.mark
            for c in found where c.totp?.isOwnerMarker == true { CodeAsks.shared.noteAskable(host: host, username: c.username, mark: shared) }
            return .success(Served(found, mark: mark))
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// Save 2FA code from the browser extension: the code goes on the
    /// site's login named `username` (or its only login) after one user
    /// check ("Save host"), like an edit. Unlocked, the app comes forward
    /// on the login's page, code showing, and sends its piece to the
    /// vault's other devices, which show "site · username · 2FA" (SPEC.md
    /// 6.23). Locked, it is a locked Edit.
    func browserAddCode(_ code: Totp, host: String, username: String, mark: String? = nil) async -> Result<AddedCode, BrowserFailure> {
        await holdingFront { await browserAddCodeHeld(code, host: host, username: username, mark: mark) }
    }

    private func browserAddCodeHeld(_ code: Totp, host: String, username: String, mark: String?) async -> Result<AddedCode, BrowserFailure> {
        guard let target = browserTarget(mark) else { return .failure(ActiveVault.gone) }
        guard target.store.hasVault else { return .failure(BrowserFailure("No vault")) }
        // Got on one of its alternate sites: the code goes on the login under the site it is saved for.
        let h = Sites.lookupHost(BrowserHomes.shared.home(page: host, username: username, vault: target.mark) ?? host) ?? host
        let none = BrowserFailure("No login for \(h) in Vulti. Add it first, then save its 2FA code.")
        do {
            if let device {
                // A password login, not a passkey or an item (a passkey often has the same username).
                let logins = browserEntries.filter {
                    $0.isLive && $0.file == nil && $0.item == nil && $0.passkey == nil && $0.retiredAt == 0
                        && Sites.lookupHost($0.host) == h && (username.isEmpty || $0.username == username)
                }
                guard let e = logins.first else { return .failure(none) }
                // Asked only when the usernames differ: one username twice would be asked again and again.
                let names = logins.map(\.username).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
                if names.count > 1 { return .success(.pick(names)) }
                let grant = try await browserAuth.authenticate(reason: tr("Save {0}", h))
                grant.invalidate() // no key operation: the check is the user's yes
                guard home === target else { return .failure(ActiveVault.gone) }
                var t = code
                t.alone = e.totp?.alone == true
                let saved = EntryList.edited(e, site: e.host, username: e.username, password: e.password, notes: e.notes,
                                             quick: e.quick, totp: t, loginPage: e.loginUrl)
                try await device.save(saved)
                browserShow(entry: e.id)
                CodePieces.shared.send(device.quickEntries([saved]).map {
                    FoundLogin(site: h, username: $0.username, password: "", totp: $0.totp)
                }, mark: target.mark, both: false)
                return .success(.saved(username: e.username, locked: false))
            }
            guard let quick = quick(of: target) else { return .failure(BrowserFailure("No device key")) }
            guard let added = try await quick.browserAddCode(site: host, username: username, code: code, main: target.store.main) else {
                return .failure(none)
            }
            browserSaved()
            return .success(added)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// Fill a card from the browser extension (SPEC.md 6.24): unlocked
    /// only, the open vault's cards after one user check. Locked, none:
    /// no device holds a whole card then.
    /// For the extension's `status`: no vault is open on this Mac.
    var browserLocked: Bool { !vaultOpen }

    /// For `status`: the device's two vaults, the active one first, each
    /// with its colour and mark. Empty with one.
    var browserHomes: [BrowserVault] {
        guard homes.count > 1 else { return [] }
        return homes.frontFirst.compactMap { h in
            h.mark.map { BrowserVault(home: h.number, colour: homes.colour(of: h).rawValue, mark: $0, active: h === home) }
        }
    }

    /// The vault a request about a row is done in: the active one, as it
    /// is when the request arrives. nil: the row was another vault's
    /// (`mark` is not the active one's), and the answer is "gone".
    func browserTarget(_ mark: String?) -> Home? { ActiveVault.serves(home.mark, echo: mark) ? home : nil }

    /// `front`: the vault with `mark` becomes the active one, as a tap on
    /// its logo on the locked home does. Never while a vault is open.
    /// Refused "busy" while anything holds the home in front: a request's
    /// user check, a flow, a setup, the colour picker (`frontBusy`).
    func browserFront(mark: String) -> BrowserFailure? {
        guard let h = homes.home(mark: mark), !homes.isNew(h) else { return ActiveVault.gone }
        if h === home { return nil }
        guard !vaultOpen else { return BrowserFailure("open") }
        guard !frontBusy, bringToFront(h) else { return ActiveVault.busy }
        return nil
    }

    /// A member's Ask for code, of a shared login the active vault's Get
    /// gave: asked of the vault it is shared from (the home's membership).
    func browserCodeAsk(host: String, username: String, mark: String?) -> Result<String, BrowserFailure> {
        guard let target = browserTarget(mark) else { return .failure(ActiveVault.gone) }
        let shared = target.store.member.membership()?.mark
        guard CodeAsks.shared.isAskable(host: host, username: username, mark: shared) else {
            return .failure(BrowserFailure("not a login whose code the owner keeps"))
        }
        return .success(CodeAsks.shared.ask(host: host, username: username, mark: shared))
    }

    /// What became of that ask: only an ask of the active vault's. One of
    /// the other vault's (made before it left the front): "gone".
    func browserCodeAskStatus(id: String) -> Result<CodeAsks.Status?, BrowserFailure> {
        guard let st = CodeAsks.shared.status(id) else { return .success(nil) }
        if let of = CodeAsks.shared.mark(of: id), of != home.store.member.membership()?.mark { return .failure(ActiveVault.gone) }
        return .success(st)
    }

    /// The active vault has a vault, or shared logins, to look in.
    var browserHasVault: Bool { hasAnyVault || home.store.hasVault }

    func browserCards(host: String) async -> Result<Served<BrowserCard>, BrowserFailure> {
        await holdingFront { await browserCardsHeld(host: host) }
    }

    private func browserCardsHeld(host: String) async -> Result<Served<BrowserCard>, BrowserFailure> {
        guard device != nil else { return .failure(BrowserFailure("locked")) }
        // The open vault's: it is the active one.
        let target = home
        let cards = Served(BrowserCard.of(browserEntries), mark: target.mark)
        guard !cards.rows.isEmpty else { return .success(cards) }
        do {
            let grant = try await browserAuth.authenticate(reason: tr("Fill a card on {0}", Sites.lookupHost(host) ?? host))
            grant.invalidate() // no key operation: the check is the user's yes
            guard home === target else { return .failure(ActiveVault.gone) }
            return .success(cards)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// A login the extension got and filled: its code's piece to the other
    /// devices, and noted for Recent, as a Copy from a locked Get is. Read in at the main vault's next unlock.
    /// Returns the id of the piece sent with the ask to send the code back.
    /// `on`: the page a login the search found was filled on: that site
    /// joins the login's alternate sites (SPEC.md 6.32), now when the vault
    /// is open here, else at the next unlock.
    func browserUsed(host: String, username: String, on: String? = nil, mark: String? = nil) async -> UsedReply {
        await holdingFront { await browserUsedHeld(host: host, username: username, on: on, mark: mark) }
    }

    private func browserUsedHeld(host: String, username: String, on: String?, mark: String?) async -> UsedReply {
        // The active vault's row: its code piece, its Recent. Another vault's: nothing.
        guard let target = browserTarget(mark) else { return UsedReply(gone: true) }
        var reply = UsedReply(codeId: CodePieces.shared.sendHeldForCode(host: host, username: username, mark: target.mark))
        // Got on one of its alternate sites: Recent is kept under the site it is saved for.
        let site = BrowserHomes.shared.home(page: host, username: username, vault: target.mark) ?? host
        guard target.store.hasVault, let quick = quick(of: target) else { return reply }
        await quick.used(site: site, username: username)
        // (The front is held, and still `target`: a vault open now is that home's.)
        guard home === target else { return reply }
        if let on {
            if let device { reply.addedSite = await device.addAltSite(site: site, username: username, alt: on) > 0 }
            else { reply.addedSite = await quick.usedOn(site: site, username: username, page: on) }
        }
        return reply
    }

    /// Save: the Add flow prefilled with the browser's login. The answer
    /// comes when the user saves or closes the form. `url`: the page it was
    /// saved on, shown in the form as the login page when it is one.
    func browserSave(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        await holdingFront { await browserSaveHeld(host: host, username: username, password: password, url: url) }
    }

    private func browserSaveHeld(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        // The active vault, settled once, when the request arrives: the user
        // check below takes a while, and what is saved goes where it was asked.
        let target = home
        guard hasAnyVault else { return .failure(BrowserFailure("No vault")) }
        guard browserIdle else { return .failure(BrowserFailure("Vulti is busy")) }
        guard !password.isEmpty, Sites.lookupHost(host) != nil else { return .failure(BrowserFailure("Not a site")) }
        // No form: the extension's own was the form. One user check
        // ("Save host"), as its Edit has; locked, the locked Add makes it.
        let wasLocked = device == nil
        if !wasLocked {
            do {
                let grant = try await browserAuth.authenticate(reason: tr("Save {0}", Sites.lookupHost(host) ?? host))
                grant.invalidate() // no key operation: the check is the user's yes
            } catch is AuthCancelled {
                return .failure(BrowserFailure("Cancelled"))
            } catch {
                return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
            }
        }
        // The page it was saved on is the login's Site, as the Add form has it.
        let page = EntryList.loginPage(url, site: host) ?? ""
        if target === home {
            let saved = await browserAdd(site: page.isEmpty ? host : page, username: username, password: password,
                                         loginPage: page.isEmpty ? host : page)
            return saved ? .success(wasLocked) : .failure(BrowserFailure("Not saved"))
        }
        // The other vault came to the front during the check (the open one
        // locked then): a locked save into the one it was asked of.
        guard target.store.hasVault, homes.all.contains(where: { $0 === target }), let quick = quick(of: target) else {
            return .failure(BrowserFailure("No vault"))
        }
        let entry = EntryList.new(site: page.isEmpty ? host : page, username: username, password: password, notes: "",
                                  quick: true, totp: nil, loginPage: page.isEmpty ? host : page, label: "")
        do {
            try await quick.lockedAdd(entry, main: target.store.main, toShared: false)
            browserSaved()
            return .success(true)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// Edit from the browser extension: the login on `host` named `before`
    /// gets `username` and `password`, its notes and code kept. No form:
    /// one user check ("Save host"). Unlocked, the vault's login changes.
    /// Locked, it is a locked Edit, approved at the next unlock. True:
    /// saved while locked. `site`: the login's new site, when the form
    /// changed it (unlocked only: a locked Edit keeps the login's site).
    func browserEdit(host page: String, before: String, username: String, password: String,
                     site: String? = nil, mark: String? = nil) async -> Result<Bool, BrowserFailure> {
        await holdingFront { await browserEditHeld(host: page, before: before, username: username, password: password, site: site, mark: mark) }
    }

    private func browserEditHeld(host page: String, before: String, username: String, password: String,
                                 site: String?, mark: String?) async -> Result<Bool, BrowserFailure> {
        // The active vault's row, settled when the request arrives; another vault's: "gone".
        guard let target = browserTarget(mark) else { return .failure(ActiveVault.gone) }
        let device = self.device
        guard target.store.hasVault else { return .failure(BrowserFailure("No vault")) }
        // Got on one of its alternate sites: the login is edited under the site it is saved for.
        let host = BrowserHomes.shared.home(page: page, username: before, vault: target.mark) ?? page
        var moved: String?
        if let site {
            guard let to = Sites.lookupHost(site) else { return .failure(BrowserFailure("Not a site")) }
            if to != Sites.lookupHost(host) { moved = Sites.clean(site) }
        }
        if moved != nil, device == nil {
            return .failure(BrowserFailure("Unlock Vulti to change a login's site."))
        }
        do {
            if let device {
                let h = try? normalizeHost(host: host)
                guard let e = browserEntries.first(where: {
                    !$0.deleted && $0.username == before && (try? normalizeHost(host: $0.host)) == h
                }) else { return .failure(BrowserFailure("This login is no longer in the vault.")) }
                let grant = try await browserAuth.authenticate(reason: tr("Save {0}", h ?? host))
                grant.invalidate() // no key operation: the check is the user's yes
                guard home === target else { return .failure(ActiveVault.gone) }
                try await device.save(EntryList.edited(e, site: moved ?? e.host, username: username, password: password, notes: e.notes,
                                                       quick: e.quick, totp: e.totp, loginPage: e.loginUrl))
                return .success(false)
            }
            guard let quick = quick(of: target) else { return .failure(BrowserFailure("No device key")) }
            guard try await quick.browserEdit(site: host, before: before, username: username, password: password,
                                              main: target.store.main) else {
                return .failure(BrowserFailure("This login is no longer saved for this site."))
            }
            browserSaved()
            return .success(true)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }
}
#endif
