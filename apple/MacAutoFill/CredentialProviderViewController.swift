// Vulti's AutoFill Credential Provider on the Mac (Safari and apps). Fill is
// the Get flow for the site the system names: Touch ID or the Mac's
// password, one quick-store lookup, the login goes back to the system.
// The quick store and its key are shared with the app (MacShared.swift).
// Passkeys: a site's "save a passkey" is the locked Add flow for a new
// passkey; sign-in is one Touch ID and one lookup for exactly that site.
// Passkeys, and the sites and names of logins with a code, are what the
// system's credential identity store lists (PasskeyList); passwords stay
// unlisted.
//
// It is also what makes Passwords > Export to app list Vulti; the import
// itself happens in the app (CredentialExchange.swift). macOS gives
// third-party providers no password Save (passkey registration is separate).
import AuthenticationServices
import SwiftUI

final class CredentialProviderViewController: ASCredentialProviderViewController {
    /// The active vault's quick tier (docs/APP-PROTOCOL.md "Homes"): the
    /// one in front in the app, and the only one AutoFill looks in.
    private lazy var quick: ActiveQuick? = {
        guard let root = MacShared.container(), let secrets = MacShared.quickSecrets(),
              let key = QuickKeyLoader.load(secrets, create: false) else { return nil }
        // The home in front is held from before it is read here (and again by the user check:
        // `FrontHolds`), so the app brings no other forward between the two.
        frontHold = FrontHolds.begin(root.dir)
        let auth = FrontHoldingAuthenticator(inner: DeviceOwnerAuthenticator(), root: root.dir)
        return ActiveQuick(Homes(shared: root.dir, secrets: secrets)) { h in
            QuickTier(url: h.main.quickURL, sharedURL: h.main.member.quickURL, key: key, auth: auth,
                      throttle: GetThrottle(secrets: secrets), activity: h.main)
        }
    }()

    /// Taken when the sheet reads the home in front; let go with the sheet (or by its age).
    private var frontHold: URL?
    deinit { FrontHolds.end(frontHold) }

    override func loadView() { view = NSView(frame: NSRect(x: 0, y: 0, width: 380, height: 300)) }

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "", codes: false)
    }

    /// A one-time-code field (macOS 15+): the same Get flow, but only logins
    /// with a code are offered and the current code is what gets filled.
    @available(macOS 15.0, *)
    override func prepareOneTimeCodeCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "", codes: true)
    }

    override func prepareInterfaceToProvideCredential(for credentialRequest: ASCredentialRequest) {
        // A listed passkey the person picked: that one, for its site.
        if let r = credentialRequest as? ASPasskeyCredentialRequest,
           let id = r.credentialIdentity as? ASPasskeyCredentialIdentity {
            showPasskeySignIn(PasskeySignIn(rpId: id.relyingPartyIdentifier, allow: [id.credentialID],
                                            clientDataHash: r.clientDataHash), passwordSite: nil)
            return
        }
        var codes = false
        if #available(macOS 15.0, *) { codes = credentialRequest.type == .oneTimeCode }
        showFill(site: Sites.clean(credentialRequest.credentialIdentity.serviceIdentifier.identifier), codes: codes)
    }

    /// Every fill needs a fresh user check, so never without interaction.
    override func provideCredentialWithoutUserInteraction(for credentialRequest: ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    /// The site the system asked about: a login filled here that is saved
    /// for another site gets this one as an alternate site (SPEC.md 6.32).
    private var pageSite = ""

    private func showFill(site: String, codes: Bool) {
        pageSite = site
        let flow = CodeFlow()
        let fill = MacFillView(site: site, quick: quick, codes: codes) { [weak self] c in
            guard let self else { return }
            guard let c else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                return
            }
            // This device's piece of the code: the app sends it to the vault's
            // other devices with the ask to send the code back; Send code
            // there, and it is filled here (SPEC.md 6.23).
            if codes, c.totp?.isPiece == true {
                self.asked(c) { id in flow.waiting = CodeFlow.Waiting(login: c, id: id) }
                return
            }
            self.filled(c) { self.complete(c, codes: codes) }
        }
        // One view for the whole flow: the list, then the wait for the code.
        embed(CodeFlowView(flow: flow, fill: fill, quick: quick) { [weak self] code in
            guard let self else { return }
            if #available(macOS 15.0, *), let code {
                self.extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code), completionHandler: nil)
            } else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
            }
        })
    }

    /// A login picked for a code field whose code needs two devices: noted
    /// for Recent, and its piece left for the app to send with the ask to
    /// send the code back. `then` gets the piece's id (nil: none was left).
    private func asked(_ c: FoundLogin, then: @escaping @MainActor (String?) -> Void) {
        // The home the login came from: its Recent, its code piece.
        let quick = self.quick, shared = quick?.main, page = pageSite
        Task {
            if !c.shared { await quick?.used(c, page: page) }
            let id = shared?.addedCodesOut([c], back: true).first?.id
            await MainActor.run { then(id) }
        }
    }

    /// A login filled: noted for Recent, and its piece of the code left
    /// for the app to send to the vault's other devices (SPEC.md 6.23),
    /// before the request completes and the system may end this process.
    private func filled(_ c: FoundLogin, then: @escaping @MainActor () -> Void) {
        // The home the login came from: its Recent, its code piece.
        let quick = self.quick, shared = quick?.main, page = pageSite
        Task {
            if !c.shared { await quick?.used(c, page: page) }
            shared?.addCodesOut([c])
            // The code field that follows names this login (not a shared one: it is not listed).
            if !c.shared, c.totp != nil { await PasskeyList.pickCode(site: c.site, username: c.username) }
            await MainActor.run { then() }
        }
    }

    private func complete(_ c: FoundLogin, codes: Bool) {
        if codes {
            guard #available(macOS 15.0, *), let code = OneTimeCode.now(c.totp) else {
                extensionContext.cancelRequest(withError: ASExtensionError(.credentialIdentityNotFound))
                return
            }
            extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code), completionHandler: nil)
        } else {
            extensionContext.completeRequest(
                withSelectedCredential: ASPasswordCredential(user: c.username, password: c.password))
        }
    }

    private func embed<V: View>(_ v: V) {
        let host = NSHostingView(rootView: v.activeTint(quick?.colour))
        host.frame = view.bounds
        host.autoresizingMask = [.width, .height]
        view.subviews.forEach { $0.removeFromSuperview() }
        view.addSubview(host)
        preferredContentSize = NSSize(width: 380, height: 320)
    }

    // MARK: Passkeys

    /// A sign-in that takes a passkey (or a password): the passkeys for
    /// the site, with the password list one click away.
    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier],
                                        requestParameters: ASPasskeyCredentialRequestParameters) {
        showPasskeySignIn(PasskeySignIn(rpId: requestParameters.relyingPartyIdentifier,
                                        allow: requestParameters.allowedCredentials,
                                        clientDataHash: requestParameters.clientDataHash),
                          passwordSite: serviceIdentifiers.first.map { Sites.clean($0.identifier) }
                              ?? requestParameters.relyingPartyIdentifier)
    }

    private func showPasskeySignIn(_ request: PasskeySignIn, passwordSite: String?) {
        pageSite = passwordSite ?? ""
        let v = MacPasskeySignInView(request: request, quick: quick, site: passwordSite,
                                     pick: { [weak self] c in
                                         guard let self else { return }
                                         self.filled(c) { self.complete(c, codes: false) }
                                     },
                                     usePassword: passwordSite.map { site in { [weak self] in self?.showFill(site: site, codes: false) } },
                                     done: { [weak self] pk in
            guard let self else { return }
            guard let pk else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                return
            }
            do {
                let answer = try PasskeyAnswer.assertion(pk, clientDataHash: request.clientDataHash)
                self.extensionContext.completeAssertionRequest(using: answer, completionHandler: nil)
            } catch {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.failed))
            }
        })
        embed(v)
    }

    /// A site asks to save a passkey: always with the person confirming.
    @available(macOS 15.0, *)
    override func performWithoutUserInteractionIfPossible(passkeyRegistration registrationRequest: ASPasskeyCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    override func prepareInterface(forPasskeyRegistration registrationRequest: ASCredentialRequest) {
        guard let r = registrationRequest as? ASPasskeyCredentialRequest,
              let id = r.credentialIdentity as? ASPasskeyCredentialIdentity,
              r.supportedAlgorithms.contains(.ES256) else {
            extensionContext.cancelRequest(withError: ASExtensionError(.failed))
            return
        }
        var excluded: [Data] = []
        if #available(macOS 15.0, *) { excluded = r.excludedCredentials?.map(\.credentialID) ?? [] }
        let request = PasskeySave(rpId: id.relyingPartyIdentifier, userName: id.userName, userHandle: id.userHandle,
                                  clientDataHash: r.clientDataHash, excluded: excluded)
        // A new passkey is a locked save: it goes to the active vault.
        let v = MacPasskeySaveView(request: request, quick: quick?.quick, shared: quick?.main, done: { [weak self] outcome in
            guard let self else { return }
            switch outcome {
            case .saved(let pk):
                do {
                    let answer = try PasskeyAnswer.registration(pk, clientDataHash: request.clientDataHash)
                    // Listed before the request completes: the system may end
                    // the extension as soon as it does.
                    PasskeyList.add(pk) { self.extensionContext.completeRegistrationRequest(using: answer, completionHandler: nil) }
                } catch {
                    self.extensionContext.cancelRequest(withError: ASExtensionError(.failed))
                }
            case .exists:
                if #available(macOS 15.0, *) {
                    self.extensionContext.cancelRequest(withError: ASExtensionError(.matchedExcludedCredential))
                } else {
                    self.extensionContext.cancelRequest(withError: ASExtensionError(.failed))
                }
            case .cancelled:
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
            }
        })
        embed(v)
    }
}

/// Site, Get, then the login(s) found; picking one fills it. The site the
/// system names is looked up exactly and filled at once if one login is
/// saved for it; otherwise logins for similar sites (same name) are listed
/// with their site and a warning. A typed search may be a bare name.
/// `codes`: a one-time-code field; only logins with a code are offered.
private struct MacFillView: View {
    @State var site: String
    let quick: ActiveQuick?
    let codes: Bool
    let done: (FoundLogin?) -> Void
    @State private var found: [FoundLogin]?
    /// The list shows other sites' logins (same name), not this site's.
    @State private var similar = false
    /// The site the system asked about, for the warning.
    @State private var asked = ""
    @State private var busy = false
    /// "Too many tries. Wait ...": the rate limit refused the lookup.
    @State private var blocked: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Image(systemName: "shield.lefthalf.filled").foregroundStyle(.tint)
                Text("Vulti").font(.headline)
            }
            if quick == nil {
                Text(Homes.noVaultText(tr("No vault on this device. Open Vulti and set one up first."))).foregroundStyle(.secondary)
            } else {
                HStack {
                    TextField(tr("Site or name, e.g. northbank"), text: $site)
                        .textFieldStyle(.roundedBorder)
                        .autocorrectionDisabled()
                        .onSubmit(search)
                    Button(tr("Get"), action: search).disabled(site.isEmpty || busy)
                }
                if busy { ProgressView().controlSize(.small) }
                if let blocked { Text(blocked).cautionStyle() }
                if let found {
                    if found.isEmpty {
                        Text(codes ? tr("No one-time code found. Try the site's name, e.g. northbank.")
                                   : tr("None found. Try the site's name, e.g. northbank.")).foregroundStyle(.secondary)
                    } else {
                        if similar {
                            Text(tr("Saved for other sites named like {0}. Check this page really is that site before you fill.", asked))
                                .font(.caption).cautionStyle()
                        }
                        // Recent as its own group, apart from All (docs/APP-UI.md "Recent groups").
                        let rows = Array(found.enumerated())
                        let recent = rows.filter { $0.element.recent }
                        let rest = rows.filter { !$0.element.recent }
                        List {
                            if recent.isEmpty || rest.isEmpty {
                                ForEach(rows, id: \.offset) { _, c in row(c) }
                            } else {
                                Section {
                                    ForEach(recent, id: \.offset) { _, c in row(c) }
                                } header: { Label(tr("Recent"), systemImage: "clock.arrow.circlepath") }
                                Section(tr("All")) {
                                    ForEach(rest, id: \.offset) { _, c in row(c) }
                                }
                            }
                        }
                        .frame(minHeight: 120)
                    }
                }
            }
            Spacer(minLength: 0)
            HStack {
                Spacer()
                Button(tr("Cancel")) { done(nil) }.keyboardShortcut(.cancelAction)
            }
        }
        .padding(16)
        .frame(width: 380, height: 320)
        .task {
            // Straight to Touch ID for the site the system asked about.
            if asked.isEmpty, !site.isEmpty, quick != nil { asked = site; lookUpAsked() }
        }
    }

    private func row(_ c: FoundLogin) -> some View {
                            Button { done(c) } label: {
                                VStack(alignment: .leading) {
                                    HStack(spacing: 6) {
                                        Text(FillLabel.title(c, codes: codes))
                                        // In Recent: listed first, with the small clock.
                                        if c.recent {
                                            Image(systemName: "clock.arrow.circlepath").font(.caption)
                                                .foregroundStyle(.tint)
                                                .accessibilityLabel(tr("Recent"))
                                        }
                                    }
                                    Text(c.site).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            .buttonStyle(.plain)
    }

    /// The system's site: exact, else similar sites (never filled at once).
    private func lookUpAsked() {
        guard let quick, !busy else { return }
        busy = true
        blocked = nil
        let s = site
        Task {
            do {
                let all = try await quick.fill(site: s)
                let m = codes ? all?.withCodes : all
                busy = false
                if let m, m.exact.count == 1 {
                    done(m.exact[0])
                } else {
                    similar = m?.exact.isEmpty ?? false
                    found = (m?.exact.isEmpty ?? true) ? (m?.similar ?? []) : m?.exact
                }
            } catch {
                busy = false
                blocked = (error as? GetThrottled)?.errorDescription
            }
        }
    }

    /// What the person typed: a site, or a bare name ("northbank").
    private func search() {
        guard let quick, !site.isEmpty, !busy else { return }
        busy = true
        blocked = nil
        let s = site
        Task {
            do {
                let r = try await quick.find(site: s) ?? []
                busy = false
                similar = false
                found = codes ? r.filter(FillMatches.hasCode) : r
            } catch {
                // Cancelled or failed: stay, the user can press Get again.
                busy = false
                blocked = (error as? GetThrottled)?.errorDescription
            }
        }
    }
}

/// "Save a passkey for jo at example.com?": the locked Add flow for a new
/// passkey. Touch ID, then it is usable here at once and goes to the vault.
private struct MacPasskeySaveView: View {
    let request: PasskeySave
    let quick: QuickTier?
    let shared: SharedContainer?
    let done: (PasskeySaveOutcome) -> Void
    @State private var busy = false
    @State private var failed: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Image(systemName: "person.badge.key.fill").foregroundStyle(.tint)
                Text(tr("Save a passkey")).font(.headline)
            }
            LabeledContent(tr("Site"), value: request.rpId)
            LabeledContent(tr("Account"), value: request.userName.isEmpty ? "—" : request.userName)
            Text(tr("You sign in to {0} with Touch ID, no password. The passkey joins your vault at its next unlock and works on your other devices then.", request.rpId))
                .font(.caption).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            if let failed { Text(failed).foregroundStyle(.red) }
            Spacer(minLength: 0)
            HStack {
                Spacer()
                Button(tr("Cancel")) { done(.cancelled) }.keyboardShortcut(.cancelAction)
                Button(tr("Save"), action: save).keyboardShortcut(.defaultAction).disabled(busy)
            }
        }
        .padding(16)
        .frame(width: 380, height: 320)
    }

    private func save() {
        guard let quick, let shared, shared.vault() != nil else {
            failed = Homes.noVaultText(tr("No vault on this device. Open Vulti and set one up first."))
            return
        }
        busy = true
        failed = nil
        let r = request
        Task {
            do {
                let pk = try await quick.createPasskey(rpId: r.rpId, userName: r.userName, userHandle: r.userHandle,
                                                       excluded: r.excluded, main: shared)
                done(.saved(pk))
            } catch is AuthCancelled {
                busy = false
            } catch is PasskeyExists {
                done(.exists)
            } catch {
                busy = false
                failed = FailureText.describe(error)
            }
        }
    }
}

/// Passkey sign-in: Touch ID, one lookup for exactly the site, and the
/// passkey goes back to the system; with several, the person picks.
/// `site`: reached by "Vulti…" on a sign-in that also takes a password
/// (no passkey was picked): the same check finds the page's saved logins
/// too, and they are listed with the passkeys; only a lone password is filled at once.
private struct MacPasskeySignInView: View {
    let request: PasskeySignIn
    let quick: ActiveQuick?
    let site: String?
    let pick: (FoundLogin) -> Void
    let usePassword: (() -> Void)?
    let done: (Passkey?) -> Void
    @State private var found: [Passkey]?
    @State private var logins: [FoundLogin] = []
    @State private var busy = false
    @State private var blocked: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Image(systemName: "person.badge.key.fill").foregroundStyle(.tint)
                Text(tr("Sign in to {0}", request.rpId)).font(.headline)
            }
            if quick == nil {
                Text(Homes.noVaultText(tr("No vault on this device. Open Vulti and set one up first."))).foregroundStyle(.secondary)
            } else if let found {
                if found.isEmpty && logins.isEmpty {
                    Text(site == nil ? tr("No passkey for {0} in Vulti.", request.rpId)
                                     : tr("No passkey or password for {0} in Vulti.", request.rpId)).foregroundStyle(.secondary)
                } else {
                    List {
                        ForEach(found, id: \.credentialId) { pk in
                            Button { done(pk) } label: {
                                VStack(alignment: .leading) {
                                    HStack(spacing: 6) {
                                        Text(pk.userName.isEmpty ? tr("Passkey") : pk.userName)
                                    }
                                    Text(tr("Passkey · {0}", request.rpId)).font(.caption).foregroundStyle(.secondary)
                                }
                            }.buttonStyle(.plain)
                        }
                        ForEach(Array(logins.enumerated()), id: \.offset) { _, c in
                            Button { pick(c) } label: {
                                VStack(alignment: .leading) {
                                    HStack(spacing: 6) {
                                        Text(FillLabel.title(c, codes: false))
                                    }
                                    Text(tr("Password · {0}", c.site)).font(.caption).foregroundStyle(.secondary)
                                }
                            }.buttonStyle(.plain)
                        }
                    }
                    .frame(minHeight: 120)
                }
            } else if busy {
                ProgressView().controlSize(.small)
            } else {
                Button(tr("Sign in with Touch ID"), action: lookUp)
            }
            if let blocked { Text(blocked).cautionStyle() }
            Spacer(minLength: 0)
            HStack {
                if let usePassword { Button(logins.isEmpty ? tr("Use a password instead") : tr("Search"), action: usePassword) }
                Spacer()
                Button(tr("Cancel")) { done(nil) }.keyboardShortcut(.cancelAction)
            }
        }
        .padding(16)
        .frame(width: 380, height: 320)
        .task { if found == nil { lookUp() } }
    }

    private func lookUp() {
        guard let quick, !busy else { return }
        busy = true
        blocked = nil
        let r = request
        Task {
            do {
                if let site {
                    let c = try await quick.signIn(rpId: r.rpId, allow: r.allow, site: site)
                    busy = false
                    // "Vulti…" was picked, not the passkey the system listed: a passkey is never used unasked.
                    if let one = c.onlyLogin { pick(one) }
                    else { logins = c.logins; found = c.passkeys }
                    return
                }
                let pks = try await quick.passkeys(rpId: r.rpId, allow: r.allow)
                busy = false
                if pks.count == 1 { done(pks[0]) } else { found = pks }
            } catch {
                busy = false
                blocked = (error as? GetThrottled)?.errorDescription
            }
        }
    }
}

/// Where a code field's flow is: the list, or waiting for the code.
@MainActor private final class CodeFlow: ObservableObject {
    struct Waiting {
        let login: FoundLogin
        /// The id of the piece left for the app; nil: none could be left.
        let id: String?
    }
    @Published var waiting: Waiting?
}

/// The list, then (a login whose code needs two devices) the wait for its
/// code. One view, so the sheet's content is never swapped under it.
private struct CodeFlowView: View {
    @ObservedObject var flow: CodeFlow
    let fill: MacFillView
    let quick: ActiveQuick?
    /// The code to fill, or nil: cancelled.
    let done: (String?) -> Void

    var body: some View {
        if let w = flow.waiting {
            // The app leaves the code with the home the login is of.
            CodeWaitView(login: w.login, id: w.id, shared: quick?.main, done: done)
        } else {
            fill
        }
    }
}

/// A code field, and the login picked has only this device's piece of the
/// code (SPEC.md 6.23): the Mac app sends the piece to the vault's other
/// devices at once, with the ask to send the code back. Send code there
/// (one user check) and it is filled here; nothing to type.
private struct CodeWaitView: View {
    let login: FoundLogin
    let id: String?
    let shared: SharedContainer?
    let done: (String?) -> Void
    /// How long the sheet waits before saying how to go on by hand.
    static let waitFor: TimeInterval = 120
    @State private var late = false
    @State private var declined = false

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 4) {
                Text(tr("Send the code from your other device")).font(.title3.weight(.semibold))
                Text(login.username.isEmpty ? login.site : "\(login.site) · \(login.username)")
                    .font(.callout).foregroundStyle(.secondary)
            }
            VStack(alignment: .leading, spacing: 8) {
                Label(tr("Asked. On your other device, press Share."), systemImage: "1.circle")
                Label(tr("The code is filled in here."), systemImage: "2.circle")
            }
            .font(.callout)
            if declined {
                Text(tr("Declined on your other device.")).font(.callout).cautionStyle()
            } else if late || id == nil {
                Text(tr("No code came. Open Vulti on your other device, press Show code there and type it in."))
                    .font(.callout).cautionStyle()
            } else {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(tr("Waiting for the code…")).font(.callout).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 0)
            HStack {
                Spacer()
                Button(tr("Cancel")) { done(nil) }.keyboardShortcut(.cancelAction)
            }
        }
        .padding(16)
        .frame(width: 380, height: 320)
        .task {
            // The app leaves the code in the shared container when it comes back.
            guard let id, let shared else { return }
            let began = Date()
            while !Task.isCancelled {
                let back = shared.codeIn(id: id)
                if back?.declined == true { declined = true; return }
                if let code = back?.usable() {
                    done(code)
                    return
                }
                if Date().timeIntervalSince(began) > Self.waitFor { late = true }
                try? await Task.sleep(nanoseconds: 400_000_000)
            }
        }
    }
}
