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
    private lazy var quick: QuickTier? = {
        guard let shared = MacShared.container(), let secrets = MacShared.quickSecrets(),
              let key = QuickKeyLoader.load(secrets, create: false) else { return nil }
        return QuickTier(url: shared.quickURL, sharedURL: shared.member.quickURL, key: key, auth: DeviceOwnerAuthenticator(),
                         throttle: GetThrottle(secrets: secrets), activity: shared)
    }()
    private lazy var shared: SharedContainer? = MacShared.container()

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

    private func showFill(site: String, codes: Bool) {
        let fill = MacFillView(site: site, quick: quick, codes: codes) { [weak self] c in
            guard let self else { return }
            guard let c else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                return
            }
            // This device's piece of the code: it fills nothing; the app sends
            // it to the vault's other devices, where the code shows (SPEC.md 6.23).
            if codes, c.totp?.isPiece == true {
                self.filled(c) {
                    self.embed(CodeElsewhereView(login: c, phone: false) { [weak self] in
                        self?.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                    })
                }
                return
            }
            self.filled(c) { self.complete(c, codes: codes) }
        }
        embed(fill)
    }

    /// A login filled: noted for Recent, and its piece of the code left
    /// for the app to send to the vault's other devices (SPEC.md 6.23),
    /// before the request completes and the system may end this process.
    private func filled(_ c: FoundLogin, then: @escaping @MainActor () -> Void) {
        let quick = self.quick, shared = self.shared
        Task {
            if !c.shared { await quick?.used(site: c.site, username: c.username) }
            shared?.addCodesOut([c])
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
        let host = NSHostingView(rootView: v)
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
        let v = MacPasskeySignInView(request: request, quick: quick,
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
        let v = MacPasskeySaveView(request: request, quick: quick, shared: shared, done: { [weak self] outcome in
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
    let quick: QuickTier?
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
                Image(systemName: "shield.lefthalf.filled").foregroundStyle(.blue)
                Text("Vulti").font(.headline)
            }
            if quick == nil {
                Text("No vault on this device. Open Vulti and set one up first.").foregroundStyle(.secondary)
            } else {
                HStack {
                    TextField("Site or name, e.g. westpac", text: $site)
                        .textFieldStyle(.roundedBorder)
                        .autocorrectionDisabled()
                        .onSubmit(search)
                    Button("Get", action: search).disabled(site.isEmpty || busy)
                }
                if busy { ProgressView().controlSize(.small) }
                if let blocked { Text(blocked).foregroundStyle(.orange) }
                if let found {
                    if found.isEmpty {
                        Text(codes ? "No one-time code found. Try the site's name, e.g. westpac."
                                   : "None found. Try the site's name, e.g. westpac.").foregroundStyle(.secondary)
                    } else {
                        if similar {
                            Text("Saved for other sites named like \(asked). Check this page really is that site before you fill.")
                                .font(.caption).foregroundStyle(.orange)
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
                                } header: { Label("Recent", systemImage: "clock.arrow.circlepath") }
                                Section("All") {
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
                Button("Cancel") { done(nil) }.keyboardShortcut(.cancelAction)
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
                                                .foregroundStyle(Color.accentColor)
                                                .accessibilityLabel("Recent")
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

    /// What the person typed: a site, or a bare name ("westpac").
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
                Image(systemName: "person.badge.key.fill").foregroundStyle(.blue)
                Text("Save a passkey").font(.headline)
            }
            LabeledContent("Site", value: request.rpId)
            LabeledContent("Account", value: request.userName.isEmpty ? "—" : request.userName)
            Text("You sign in to \(request.rpId) with Touch ID, no password. The passkey joins your vault at its next unlock and works on your other devices then.")
                .font(.caption).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            if let failed { Text(failed).foregroundStyle(.red) }
            Spacer(minLength: 0)
            HStack {
                Spacer()
                Button("Cancel") { done(.cancelled) }.keyboardShortcut(.cancelAction)
                Button("Save", action: save).keyboardShortcut(.defaultAction).disabled(busy)
            }
        }
        .padding(16)
        .frame(width: 380, height: 320)
    }

    private func save() {
        guard let quick, let shared, shared.vault() != nil else {
            failed = "No vault on this device. Open Vulti and set one up first."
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
private struct MacPasskeySignInView: View {
    let request: PasskeySignIn
    let quick: QuickTier?
    let usePassword: (() -> Void)?
    let done: (Passkey?) -> Void
    @State private var found: [Passkey]?
    @State private var busy = false
    @State private var blocked: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Image(systemName: "person.badge.key.fill").foregroundStyle(.blue)
                Text("Sign in to \(request.rpId)").font(.headline)
            }
            if quick == nil {
                Text("No vault on this device. Open Vulti and set one up first.").foregroundStyle(.secondary)
            } else if let found {
                if found.isEmpty {
                    Text("No passkey for \(request.rpId) in Vulti.").foregroundStyle(.secondary)
                } else {
                    List(found, id: \.credentialId) { pk in
                        Button(pk.userName.isEmpty ? "Passkey" : pk.userName) { done(pk) }.buttonStyle(.plain)
                    }
                    .frame(minHeight: 120)
                }
            } else if busy {
                ProgressView().controlSize(.small)
            } else {
                Button("Sign in with Touch ID", action: lookUp)
            }
            if let blocked { Text(blocked).foregroundStyle(.orange) }
            Spacer(minLength: 0)
            HStack {
                if let usePassword { Button("Use a password instead", action: usePassword) }
                Spacer()
                Button("Cancel") { done(nil) }.keyboardShortcut(.cancelAction)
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

/// A code field, and the login picked has only this device's piece of the
/// code (SPEC.md 6.23): the piece goes to the vault's other devices and the
/// code shows there, to be typed in. The Mac app sends it at once.
private struct CodeElsewhereView: View {
    let login: FoundLogin
    /// iPhone: Vulti must open here for a moment to send it.
    let phone: Bool
    let done: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 4) {
                Text("The code shows on your other device").font(.title3.weight(.semibold))
                Text(login.username.isEmpty ? login.site : "\(login.site) · \(login.username)")
                    .font(.callout).foregroundStyle(.secondary)
            }
            VStack(alignment: .leading, spacing: 8) {
                if phone {
                    Label("Open Vulti on this iPhone for a moment. That sends the ask.", systemImage: "1.circle")
                    Label("On your Mac or other phone, press Show code.", systemImage: "2.circle")
                    Label("Type the code here.", systemImage: "3.circle")
                } else {
                    Label("Asked. On your other device, press Show code.", systemImage: "1.circle")
                    Label("Type the code here.", systemImage: "2.circle")
                }
            }
            .font(.callout)
            Spacer(minLength: 0)
            Button(action: done) { Text("OK").frame(maxWidth: .infinity) }
                .buttonStyle(.borderedProminent).controlSize(.large)
        }
        .padding(24)
    }
}
