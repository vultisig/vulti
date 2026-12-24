// Vulti's AutoFill Credential Provider (iPhone). Fill is the Get flow for
// the site Safari or the app names: Face ID / passcode, one quick-store
// lookup, the login goes back to the system. Save (iOS 26.2+) is the
// locked Add flow prefilled. Passkeys (iOS 17+): a site's "save a
// passkey" is the locked Add flow for a new passkey, and sign-in is one
// Face ID and one lookup for exactly that site. Passkeys, and the sites
// and names of logins with a code, are what the system's credential
// identity store lists (PasskeyList); passwords stay unlisted.
import AuthenticationServices
import SwiftUI

final class CredentialProviderViewController: ASCredentialProviderViewController {
    private lazy var env = ExtensionEnvironment()

    /// A one-time-code field (iOS 26) shows the sheet at the size asked
    /// for here; with none it is only as tall as its Cancel button.
    override func viewDidLoad() {
        super.viewDidLoad()
        preferredContentSize = CGSize(width: 390, height: 560)
        AutoFillTrace.note("viewDidLoad bounds \(view.bounds.size)")
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        AutoFillTrace.note("viewDidAppear bounds \(view.bounds.size) window \(view.window?.bounds.size ?? .zero) children \(children.count)")
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        AutoFillTrace.note("layout bounds \(view.bounds.size)")
    }

    // MARK: Fill

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        AutoFillTrace.note("prepareCredentialList \(serviceIdentifiers.count)")
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "", codes: false)
    }

    /// A one-time-code field (iOS 18+): the same Get flow, but only logins
    /// with a code are offered and the current code is what gets filled.
    @available(iOS 18.0, *)
    override func prepareOneTimeCodeCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        AutoFillTrace.note("prepareOneTimeCodeCredentialList \(serviceIdentifiers.count)")
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "", codes: true)
    }

    override func prepareInterfaceToProvideCredential(for credentialRequest: ASCredentialRequest) {
        AutoFillTrace.note("prepareInterfaceToProvideCredential \(type(of: credentialRequest))")
        // A listed passkey the person picked: that one, for its site.
        if let r = credentialRequest as? ASPasskeyCredentialRequest,
           let id = r.credentialIdentity as? ASPasskeyCredentialIdentity {
            showPasskeySignIn(PasskeySignIn(rpId: id.relyingPartyIdentifier, allow: [id.credentialID],
                                            clientDataHash: r.clientDataHash), passwordSite: nil)
            return
        }
        var codes = false
        if #available(iOS 18.0, *) { codes = credentialRequest.type == .oneTimeCode }
        showFill(site: Sites.clean(credentialRequest.credentialIdentity.serviceIdentifier.identifier), codes: codes)
    }

    /// Every fill needs a fresh user check, so never without interaction.
    override func provideCredentialWithoutUserInteraction(for credentialRequest: ASCredentialRequest) {
        AutoFillTrace.note("provideCredentialWithoutUserInteraction \(type(of: credentialRequest))")
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    /// The site the system asked about: a login filled here that is saved
    /// for another site gets this one as an alternate site (SPEC.md 6.32).
    private var pageSite = ""

    private func showFill(site: String, codes: Bool) {
        pageSite = site
        let view = FillView(site: site, quick: env.quick, codes: codes, done: { [weak self] c in
            guard let self else { return }
            guard let c else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                return
            }
            // This device's piece of the code: it fills nothing; it goes to
            // the vault's other devices, where the code shows (SPEC.md 6.23).
            if codes, c.totp?.isPiece == true {
                // The home the login came from: its Recent, its code piece.
                let quick = self.env.quick, shared = quick?.main, secrets = self.env.secrets, page = self.pageSite
                // With the ask to send the code back: Send code on the other
                // device, and it is filled here.
                self.embed(CodeAskElsewhereView(login: c, ask: { took in
                    if !c.shared { await quick?.used(c, page: page) }
                    // Left for the app too (acknowledged sends, devices away now); the same id.
                    guard let shared, let out = shared.addedCodesOut([c], back: true).first else { return nil }
                    return await ExtensionPiece.ask(out, main: shared, secrets: secrets, took: took)
                }, done: { [weak self] code in
                    guard let self else { return }
                    if #available(iOS 18.0, *), let code {
                        self.extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code), completionHandler: nil)
                    } else {
                        self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                    }
                }))
                return
            }
            self.filled(c) { self.complete(c, codes: codes) }
        })
        embed(view)
    }

    /// A login filled: noted for Recent, and its piece of the code left
    /// for the app to send to the vault's other devices (SPEC.md 6.23),
    /// before the request completes and the system may end this process.
    private func filled(_ c: FoundLogin, then: @escaping @MainActor () -> Void) {
        // The home the login came from: its Recent, its code piece.
        let quick = env.quick, shared = quick?.main, page = pageSite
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
            guard #available(iOS 18.0, *), let code = OneTimeCode.now(c.totp) else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.credentialIdentityNotFound))
                return
            }
            self.extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code), completionHandler: nil)
        } else {
            self.extensionContext.completeRequest(withSelectedCredential: ASPasswordCredential(user: c.username, password: c.password))
        }
    }

    // MARK: Passkeys

    /// A sign-in that takes a passkey (or a password): the passkeys for
    /// the site, with the password list one tap away.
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
        let view = PasskeySignInView(request: request, quick: env.quick, site: passwordSite,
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
        embed(view)
    }

    /// A site asks to save a passkey: always with the person confirming.
    @available(iOS 18.0, *)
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
        if #available(iOS 18.0, *) { excluded = r.excludedCredentials?.map(\.credentialID) ?? [] }
        let request = PasskeySave(rpId: id.relyingPartyIdentifier, userName: id.userName, userHandle: id.userHandle,
                                  clientDataHash: r.clientDataHash, excluded: excluded)
        let view = PasskeySaveView(request: request, env: env, done: { [weak self] outcome in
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
                if #available(iOS 18.0, *) {
                    self.extensionContext.cancelRequest(withError: ASExtensionError(.matchedExcludedCredential))
                } else {
                    self.extensionContext.cancelRequest(withError: ASExtensionError(.failed))
                }
            case .cancelled:
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
            }
        })
        embed(view)
    }

    // MARK: Save (iOS 26.2+)

    @available(iOS 26.2, *)
    override func performWithoutUserInteractionIfPossible(savePasswordRequest: ASSavePasswordRequest) {
        // A save is the Add flow: the user checks the form and confirms.
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    @available(iOS 26.2, *)
    override func prepareInterface(for savePasswordRequest: ASSavePasswordRequest) {
        // A page's full address, when the system gives one (not for an
        // app, which is named by its domain), is offered as the login page.
        let service = savePasswordRequest.serviceIdentifier
        let site = Sites.clean(service.identifier)
        let draft = SaveDraft(site: site,
                             username: savePasswordRequest.credential.user,
                             password: savePasswordRequest.credential.password,
                             loginPage: service.type == .URL ? EntryList.loginPage(service.identifier, site: site) ?? "" : "")
        let view = SaveView(draft: draft, env: env, done: { [weak self] saved in
            guard let self else { return }
            if saved != nil {
                self.extensionContext.completeSavePasswordRequest(completionHandler: nil)
            } else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
            }
        })
        embed(view)
    }

    private func embed<V: View>(_ view: V) {
        children.forEach { $0.willMove(toParent: nil); $0.view.removeFromSuperview(); $0.removeFromParent() }
        let host = UIHostingController(rootView: view.activeTint(env.quick?.colour))
        addChild(host)
        host.view.frame = self.view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        self.view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}

/// "Save a passkey for jo at example.com?": the locked Add flow for a new
/// passkey. Face ID, then it is usable here at once and goes to the vault.
private struct PasskeySaveView: View {
    let request: PasskeySave
    let env: ExtensionEnvironment
    let done: (PasskeySaveOutcome) -> Void
    @State private var busy = false
    @State private var failed: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent(tr("Site"), value: request.rpId)
                    LabeledContent(tr("Account"), value: request.userName.isEmpty ? "—" : request.userName)
                } footer: {
                    Text(tr("You sign in to {0} with Face ID, no password. The passkey joins your vault at its next unlock and works on your other devices then.", request.rpId))
                }
                if let failed { Text(failed).foregroundStyle(.red) }
            }
            .navigationTitle(tr("Save a passkey"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { done(.cancelled) } }
                ToolbarItem(placement: .confirmationAction) { Button(tr("Save"), action: save).disabled(busy) }
            }
        }
    }

    private func save() {
        // A new passkey is a locked save: it goes to the active vault.
        guard let tier = env.quick, tier.main.vault() != nil else {
            failed = Homes.noVaultText(tr("No vault on this device"))
            return
        }
        let quick = tier.quick, shared = tier.main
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

/// Passkey sign-in: Face ID, one lookup for exactly the site, and the
/// passkey goes back to the system; with several, the person picks.
/// `site`: reached by "Vulti…" on a sign-in that also takes a password:
/// the same check finds the page's saved logins too, listed with the
/// passkeys; only a lone password is filled at once.
private struct PasskeySignInView: View {
    let request: PasskeySignIn
    let quick: ActiveQuick?
    let site: String?
    let pick: (FoundLogin) -> Void
    /// "Use a password instead", when the site also takes one.
    let usePassword: (() -> Void)?
    let done: (Passkey?) -> Void
    @State private var found: [Passkey]?
    @State private var logins: [FoundLogin] = []
    @State private var busy = false
    @State private var blocked: String?

    var body: some View {
        NavigationStack {
            Form {
                if quick == nil {
                    Text(Homes.noVaultText(tr("No vault on this device"))).foregroundStyle(.secondary)
                } else if let found {
                    if found.isEmpty && logins.isEmpty {
                        Text(site == nil ? tr("No passkey for {0} in Vulti.", request.rpId)
                                         : tr("No passkey or password for {0} in Vulti.", request.rpId)).foregroundStyle(.secondary)
                    } else {
                        Section(tr("Sign in to {0}", request.rpId)) {
                            ForEach(found, id: \.credentialId) { pk in
                                Button { done(pk) } label: {
                                    VStack(alignment: .leading) {
                                        HStack(spacing: 6) {
                                            Text(pk.userName.isEmpty ? tr("Passkey") : pk.userName)
                                        }
                                        Text(tr("Passkey · {0}", request.rpId)).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                            ForEach(Array(logins.enumerated()), id: \.offset) { _, c in
                                Button { pick(c) } label: {
                                    VStack(alignment: .leading) {
                                        HStack(spacing: 6) {
                                            Text(FillLabel.title(c, codes: false))
                                        }
                                        Text(tr("Password · {0}", c.site)).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                } else if !busy {
                    Button(tr("Sign in to {0}", request.rpId), action: lookUp)
                }
                if let blocked { Text(blocked).cautionStyle() }
                if let usePassword {
                    Button(logins.isEmpty ? tr("Use a password instead") : tr("Search"), action: usePassword)
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { done(nil) } }
            }
        }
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
                // Cancelled or refused: stay, the person can try again.
                busy = false
                blocked = (error as? GetThrottled)?.errorDescription
            }
        }
    }
}
