// Open in app (Mac + Chrome, Brave, Edge, Chromium, Vivaldi, Arc, Firefox or
// Safari): puts the bundled extension where the browsers load it
// (ExtensionInstall), installs the browsers' native-messaging manifests for
// it, and serves two sockets: the bundled helper's (Chrome and the others)
// and the Safari extension's, in the App Group container where its sandbox
// reaches.
import AppKit
import Foundation

@MainActor
final class BrowserService {
    /// Chrome's name for the host (extension/background.js NATIVE_HOST).
    static let hostName = "com.vulti.host"
    /// The extension's id, in the Chrome Web Store and unpacked: fixed by the
    /// `key` in extension/manifest.json, which is the store item's public key.
    static let extensionId = "lpoabbcehnneneflmhfkmfahdhieedgm"
    /// The id before the store's (until 2026-12-22): a browser runs a copy
    /// loaded then until its reload button, so it may still connect.
    static let earlierExtensionId = "cdjidhmjomifpbpcpkfaafcplpjeffge"
    /// The Firefox build's add-on id (scripts/build-extension.sh; the desktop
    /// app's NativeHost.FIREFOX_EXTENSION_ID). Firefox's manifest allows
    /// extension ids (allowed_extensions), not origins.
    static let firefoxExtensionId = "vulti@vulti.app"
    static let helperName = "vulti-native-host"
    static let helperIdentifier = "org.vulti.native-host"
    /// The Safari web extension (VultiSafari.appex in PlugIns).
    static let safariIdentifier = "org.vulti.app.safari"

    private let model: AppModel
    private var bridge: BrowserBridge?
    private var safariBridge: BrowserBridge?

    /// <App Group container>/safari.sock; the extension's handler computes the same.
    static func safariSocketPath() -> String? {
        guard let id = MacShared.appGroup,
              let dir = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: id) else { return nil }
        return dir.appendingPathComponent("safari.sock").path
    }

    private var safariExtension: URL? {
        Bundle.main.builtInPlugInsURL?.appendingPathComponent("VultiSafari.appex/Contents/MacOS/VultiSafari")
    }

    init(model: AppModel) { self.model = model }

    private var helper: URL { Bundle.main.bundleURL.appendingPathComponent("Contents/MacOS/\(Self.helperName)") }

    func start() {
        ExtensionInstall.install()
        startSafari()
        guard FileManager.default.isExecutableFile(atPath: helper.path) else {
            Log.net("browser: helper missing from the app bundle")
            return
        }
        installManifests()
        let b = BrowserBridge(path: BrowserBridge.defaultPath(),
                              check: .forBundledHelper(helper, identifier: Self.helperIdentifier),
                              actions: ModelActions(model: model))
        do {
            try b.start()
            bridge = b
        } catch {
            Log.net("browser: \(error.localizedDescription)")
        }
    }

    func stop() {
        bridge?.stop()
        bridge = nil
        safariBridge?.stop()
        safariBridge = nil
    }

    /// The Safari extension's socket: only that extension, by its signature.
    /// It is never "started by a browser" (its parent is launchd), so an
    /// agent's fill is not answered there.
    private func startSafari() {
        guard let exe = safariExtension, FileManager.default.isExecutableFile(atPath: exe.path),
              let path = Self.safariSocketPath() else { return }
        let b = BrowserBridge(path: path, check: .forBundledHelper(exe, identifier: Self.safariIdentifier),
                              actions: ModelActions(model: model))
        do {
            try b.start()
            safariBridge = b
        } catch {
            Log.net("browser: safari: \(error.localizedDescription)")
        }
    }

    /// Where each supported browser looks for native-messaging hosts, under
    /// ~/Library/Application Support. Chrome's is always written; another
    /// browser's only when that browser has a profile folder (`profile`) here.
    /// Firefox reads Mozilla/NativeMessagingHosts (MDN Native manifests) and
    /// keeps its profiles in Firefox/. Edge, Chromium, Vivaldi and Arc take
    /// the Chrome Web Store extension, so its id, and read NativeMessagingHosts
    /// in their own user data folder (Arc's is Arc/User Data).
    private static let browsers: [(profile: String, hosts: String, always: Bool, firefox: Bool)] = [
        ("Google/Chrome", "Google/Chrome/NativeMessagingHosts", true, false),
        ("BraveSoftware/Brave-Browser", "BraveSoftware/Brave-Browser/NativeMessagingHosts", false, false),
        ("Microsoft Edge", "Microsoft Edge/NativeMessagingHosts", false, false),
        ("Chromium", "Chromium/NativeMessagingHosts", false, false),
        ("Vivaldi", "Vivaldi/NativeMessagingHosts", false, false),
        ("Arc/User Data", "Arc/User Data/NativeMessagingHosts", false, false),
        ("Firefox", "Mozilla/NativeMessagingHosts", false, true),
    ]

    /// <hosts folder>/com.vulti.host.json for each browser.
    private func installManifests() {
        let fm = FileManager.default
        let support = fm.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support", isDirectory: true)
        let common: [String: Any] = [
            "name": Self.hostName,
            "description": "Vulti",
            "path": helper.path,
            "type": "stdio",
        ]
        let chromium = common.merging(["allowed_origins": [Self.extensionId, Self.earlierExtensionId].map { "chrome-extension://\($0)/" }]) { a, _ in a }
        let firefox = common.merging(["allowed_extensions": [Self.firefoxExtensionId]]) { a, _ in a }
        for browser in Self.browsers {
            let home = support.appendingPathComponent(browser.profile, isDirectory: true)
            guard browser.always || fm.fileExists(atPath: home.path) else { continue }
            let dir = support.appendingPathComponent(browser.hosts, isDirectory: true)
            let manifest = browser.firefox ? firefox : chromium
            do {
                try fm.createDirectory(at: dir, withIntermediateDirectories: true)
                let data = try JSONSerialization.data(withJSONObject: manifest, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes])
                let url = dir.appendingPathComponent("\(Self.hostName).json")
                if (try? Data(contentsOf: url)) != data { try data.write(to: url, options: .atomic) }
            } catch {
                Log.net("browser: could not install the manifest for \(browser.profile): \(error.localizedDescription)")
            }
        }
    }
}

private struct ModelActions: BrowserActions {
    weak var model: AppModel?

    func query(host: String) async -> Result<[Credential], BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserGet(host)
    }

    func locked() async -> Bool? {
        guard let model else { return nil }
        return await model.browserLocked
    }

    func find(query: String) async -> Result<[FoundLogin], BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserFind(query)
    }

    func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserSave(host: host, username: username, password: password, url: url)
    }

    func used(host: String, username: String, on: String?) async -> UsedReply {
        await model?.browserUsed(host: host, username: username, on: on) ?? UsedReply()
    }

    func addCode(_ code: Totp, host: String, username: String) async -> Result<AddedCode, BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserAddCode(code, host: host, username: username)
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
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserEdit(host: host, before: before, username: username, password: password, site: site)
    }

    func cards(host: String) async -> Result<[BrowserCard], BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserCards(host: host)
    }

    func agentFill(host: String) async -> AgentFill? {
        guard let agent = await MainActor.run(body: { model?.agent }) else { return nil }
        return await agent.fill(host: host)
    }

    func agentFilled(rotation: String, report: AgentFillReport) async {
        guard let agent = await MainActor.run(body: { model?.agent }) else { return }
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

    func note(page: String, _ found: [Credential]) {
        let key = Sites.lookupHost(page) ?? page
        let m = Dictionary(found.filter { !$0.home.isEmpty }.map { ($0.username, $0.home) }, uniquingKeysWith: { a, _ in a })
        lock.withLock { homes[key] = m.isEmpty ? nil : m }
    }

    func home(page: String, username: String) -> String? {
        lock.withLock { homes[Sites.lookupHost(page) ?? page]?[username] }
    }
}

extension AppModel {
    /// The popup's search: the locked home's Get for what was typed (a
    /// bare name or a site), one user check, logins only. The popup shows
    /// them with Copy and never fills them into the page.
    func browserFind(_ query: String) async -> Result<[FoundLogin], BrowserFailure> {
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard let quick else { return .failure(BrowserFailure("No device key")) }
        do {
            guard let found = try await quick.findWithFiles(site: query) else { return .failure(BrowserFailure("Not a site")) }
            return .success(found.filter { $0.file == nil && $0.card == nil && $0.item == nil })
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// Fill: the Get flow for the browser's site.
    func browserGet(_ host: String) async -> Result<[Credential], BrowserFailure> {
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard let quick else { return .failure(BrowserFailure("No device key")) }
        do {
            let stale = device?.staleEntries()
            var found = try await quick.get(site: host, rebuildFirst: stale, recent: device?.recentIds() ?? []) ?? []
            if stale != nil { device?.markFresh() }
            // Unlocked here: the vault's whole code fills, as Show code
            // would show it; no piece goes out (SPEC.md 6.23).
            if let device { found = Self.wholeCodes(found, host: host, entries: device.state.contents.entries) }
            // Its piece of a code goes to the vault's devices that are here,
            // which show "site · username · 2FA" (SPEC.md 6.23), once the
            // extension fills that login (`browserUsed`): not every login's
            // when the site has several.
            CodePieces.shared.hold(found, host: host)
            BrowserHomes.shared.note(page: host, found)
            // A member's shared login whose code the owner keeps: Ask for code may follow (SPEC.md 6.30).
            for c in found where c.totp?.isOwnerMarker == true { CodeAsks.shared.noteAskable(host: host, username: c.username) }
            return .success(found)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }

    /// Each piece of a code swapped for the vault's whole code of the same
    /// login (its site and username), when this device has the vault open.
    nonisolated static func wholeCodes(_ found: [Credential], host: String, entries: [Entry]) -> [Credential] {
        let site = Sites.lookupHost(host) ?? host
        return found.map { c in
            guard let t = c.totp, t.isPiece, !t.fixed else { return c }
            let own = c.home.isEmpty ? site : c.home
            let whole = entries.first {
                $0.isLive && $0.username == c.username && Sites.ofLogin(Sites.clean($0.host)) == own
            }?.totp
            guard let whole, !whole.isPiece, !whole.secret.isEmpty else { return c }
            var out = c
            out.totp = whole
            return out
        }
    }

    /// Save 2FA code from the browser extension: the code goes on the
    /// site's login named `username` (or its only login) after one user
    /// check ("Save host"), like an edit. Unlocked, the app comes forward
    /// on the login's page, code showing, and sends its piece to the
    /// vault's other devices, which show "site · username · 2FA" (SPEC.md
    /// 6.23). Locked, it is a locked Edit.
    func browserAddCode(_ code: Totp, host: String, username: String) async -> Result<AddedCode, BrowserFailure> {
        guard hasMain else { return .failure(BrowserFailure("No vault")) }
        // Got on one of its alternate sites: the code goes on the login under the site it is saved for.
        let h = Sites.lookupHost(BrowserHomes.shared.home(page: host, username: username) ?? host) ?? host
        let none = BrowserFailure("No login for \(h) in Vulti. Add it first, then save its 2FA code.")
        do {
            if let device {
                // A password login, not a passkey or an item (a passkey often has the same username).
                let logins = contents.entries.filter {
                    $0.isLive && $0.file == nil && $0.item == nil && $0.passkey == nil && $0.retiredAt == 0
                        && Sites.ofLogin(Sites.clean($0.host)) == h && (username.isEmpty || $0.username == username)
                }
                guard let e = logins.first else { return .failure(none) }
                // Asked only when the usernames differ: one username twice would be asked again and again.
                let names = logins.map(\.username).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
                if names.count > 1 { return .success(.pick(names)) }
                let grant = try await auth.authenticate(reason: tr("Save {0}", h))
                grant.invalidate() // no key operation: the check is the user's yes
                var t = code
                t.alone = e.totp?.alone == true
                let saved = EntryList.edited(e, site: e.host, username: e.username, password: e.password, notes: e.notes,
                                             quick: e.quick, totp: t, loginPage: e.loginUrl)
                try await device.save(saved)
                NSApp.activate()
                NSApp.windows.first { $0.styleMask.contains(.titled) && $0.identifier?.rawValue.hasPrefix("help") != true }?.makeKeyAndOrderFront(nil)
                openEntry = e.id
                CodePieces.shared.send(device.quickEntries([saved]).map {
                    FoundLogin(site: h, username: $0.username, password: "", totp: $0.totp)
                }, both: false)
                return .success(.saved(username: e.username, locked: false))
            }
            guard let quick else { return .failure(BrowserFailure("No device key")) }
            guard let added = try await quick.browserAddCode(site: host, username: username, code: code, main: store.main) else {
                return .failure(none)
            }
            refreshUnsynced()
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
    var browserLocked: Bool { device == nil }

    func browserCards(host: String) async -> Result<[BrowserCard], BrowserFailure> {
        guard device != nil else { return .failure(BrowserFailure("locked")) }
        let cards = BrowserCard.of(contents.entries)
        guard !cards.isEmpty else { return .success([]) }
        do {
            let grant = try await auth.authenticate(reason: tr("Fill a card on {0}", Sites.lookupHost(host) ?? host))
            grant.invalidate() // no key operation: the check is the user's yes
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
    func browserUsed(host: String, username: String, on: String? = nil) async -> UsedReply {
        var reply = UsedReply(codeId: CodePieces.shared.sendHeldForCode(host: host, username: username))
        // Got on one of its alternate sites: Recent is kept under the site it is saved for.
        let site = BrowserHomes.shared.home(page: host, username: username) ?? host
        guard hasMain, let quick else { return reply }
        await quick.used(site: site, username: username)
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
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard screen == .locked || screen == .unlocked else { return .failure(BrowserFailure("Vulti is busy")) }
        guard !password.isEmpty, Sites.lookupHost(host) != nil else { return .failure(BrowserFailure("Not a site")) }
        // No form: the extension's own was the form. One user check
        // ("Save host"), as its Edit has; locked, the locked Add makes it.
        let wasLocked = device == nil
        if !wasLocked {
            do {
                let grant = try await auth.authenticate(reason: tr("Save {0}", Sites.lookupHost(host) ?? host))
                grant.invalidate() // no key operation: the check is the user's yes
            } catch is AuthCancelled {
                return .failure(BrowserFailure("Cancelled"))
            } catch {
                return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
            }
        }
        // The page it was saved on is the login's Site, as the Add form has it.
        let page = EntryList.loginPage(url, site: host) ?? ""
        let saved = await add(site: page.isEmpty ? host : page, username: username, password: password,
                              loginPage: page.isEmpty ? host : page)
        return saved ? .success(wasLocked) : .failure(BrowserFailure("Not saved"))
    }

    /// Edit from the browser extension: the login on `host` named `before`
    /// gets `username` and `password`, its notes and code kept. No form:
    /// one user check ("Save host"). Unlocked, the vault's login changes.
    /// Locked, it is a locked Edit, approved at the next unlock. True:
    /// saved while locked. `site`: the login's new site, when the form
    /// changed it (unlocked only: a locked Edit keeps the login's site).
    func browserEdit(host page: String, before: String, username: String, password: String,
                     site: String? = nil) async -> Result<Bool, BrowserFailure> {
        guard hasMain else { return .failure(BrowserFailure("No vault")) }
        // Got on one of its alternate sites: the login is edited under the site it is saved for.
        let host = BrowserHomes.shared.home(page: page, username: before) ?? page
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
                guard let e = contents.entries.first(where: {
                    !$0.deleted && $0.username == before && Sites.ofLogin($0.host) == h
                }) else { return .failure(BrowserFailure("This login is no longer in the vault.")) }
                let grant = try await auth.authenticate(reason: tr("Save {0}", h ?? host))
                grant.invalidate() // no key operation: the check is the user's yes
                try await device.save(EntryList.edited(e, site: moved ?? e.host, username: username, password: password, notes: e.notes,
                                                       quick: e.quick, totp: e.totp, loginPage: e.loginUrl))
                return .success(false)
            }
            guard let quick else { return .failure(BrowserFailure("No device key")) }
            guard try await quick.browserEdit(site: host, before: before, username: username, password: password,
                                              main: store.main) else {
                return .failure(BrowserFailure("This login is no longer saved for this site."))
            }
            refreshUnsynced()
            return .success(true)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(Words.inEnglish { FailureText.describe(error) }))
        }
    }
}
