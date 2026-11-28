// Vulti's AutoFill Credential Provider (iPhone). Fill is the Get flow for
// the site Safari or the app names: Face ID / passcode, one quick-store
// lookup, the login goes back to the system. Save (iOS 26.2+) is the
// locked Add flow prefilled. Vulti never lists sites in the system's
// credential identity store: the quick store is blind by design.
import AuthenticationServices
import SwiftUI

final class CredentialProviderViewController: ASCredentialProviderViewController {
    private lazy var env = ExtensionEnvironment()

    // MARK: Fill

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "", codes: false)
    }

    /// A one-time-code field (iOS 18+): the same Get flow, but only logins
    /// with a code are offered and the current code is what gets filled.
    @available(iOS 18.0, *)
    override func prepareOneTimeCodeCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "", codes: true)
    }

    @available(iOS 17.0, *)
    override func prepareInterfaceToProvideCredential(for credentialRequest: ASCredentialRequest) {
        var codes = false
        if #available(iOS 18.0, *) { codes = credentialRequest.type == .oneTimeCode }
        showFill(site: Sites.clean(credentialRequest.credentialIdentity.serviceIdentifier.identifier), codes: codes)
    }

    /// Every fill needs a fresh user check, so never without interaction.
    @available(iOS 17.0, *)
    override func provideCredentialWithoutUserInteraction(for credentialRequest: ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    private func showFill(site: String, codes: Bool) {
        let view = FillView(site: site, quick: env.quick, codes: codes, done: { [weak self] c in
            guard let self else { return }
            guard let c else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
                return
            }
            if codes {
                guard #available(iOS 18.0, *), let code = OneTimeCode.now(c.totp) else {
                    self.extensionContext.cancelRequest(withError: ASExtensionError(.credentialIdentityNotFound))
                    return
                }
                self.extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code), completionHandler: nil)
            } else {
                self.extensionContext.completeRequest(withSelectedCredential: ASPasswordCredential(user: c.username, password: c.password))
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
        let draft = SaveDraft(site: Sites.clean(savePasswordRequest.serviceIdentifier.identifier),
                             username: savePasswordRequest.credential.user,
                             password: savePasswordRequest.credential.password)
        let view = SaveView(draft: draft, env: env, done: { [weak self] saved in
            guard let self else { return }
            if saved {
                self.extensionContext.completeSavePasswordRequest(completionHandler: nil)
            } else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
            }
        })
        embed(view)
    }

    private func embed<V: View>(_ view: V) {
        children.forEach { $0.willMove(toParent: nil); $0.view.removeFromSuperview(); $0.removeFromParent() }
        let host = UIHostingController(rootView: view)
        addChild(host)
        host.view.frame = self.view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        self.view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}

/// The files and key the app shares with this extension.
struct ExtensionEnvironment {
    let shared: SharedContainer?
    let quick: QuickTier?

    init() {
        shared = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.com.vulti.shared")
            .map { SharedContainer(dir: $0) }
        let group = Bundle.main.object(forInfoDictionaryKey: "VultiSharedKeychainGroup") as? String
        let secrets = KeychainStore(service: "com.vulti.shared", accessGroup: group)
        if let shared, let key = QuickKeyLoader.load(secrets, create: false) {
            quick = QuickTier(url: shared.quickURL, sharedURL: shared.member.quickURL, key: key, auth: DeviceOwnerAuthenticator(),
                              throttle: GetThrottle(secrets: secrets))
        } else {
            quick = nil
        }
    }
}

/// Site, Get, then the login(s) found; picking one fills it. The site the
/// system names is looked up exactly and filled at once if one login is
/// saved for it; otherwise logins for similar sites (same name) are listed
/// with their site and a warning. A typed search may be a bare name.
/// `codes`: a one-time-code field; only logins with a code are offered.
private struct FillView: View {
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
        NavigationStack {
            Form {
                Section {
                    HStack {
                        TextField("Site or name, e.g. westpac", text: $site)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .onSubmit(search)
                        Button("Get", action: search).disabled(site.isEmpty || busy || quick == nil)
                    }
                }
                if let blocked { Text(blocked).foregroundStyle(.orange) }
                if quick == nil {
                    Text("No vault on this phone").foregroundStyle(.secondary)
                } else if let found {
                    if found.isEmpty {
                        Text(codes ? "No one-time code found. Try the site's name, e.g. westpac."
                                   : "None found. Try the site's name, e.g. westpac.").foregroundStyle(.secondary)
                    } else {
                        Section {
                            ForEach(Array(found.enumerated()), id: \.offset) { _, c in
                                Button { done(c) } label: {
                                    VStack(alignment: .leading) {
                                        Text(FillLabel.title(c, codes: codes))
                                        Text(c.site).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        } footer: {
                            if similar {
                                Text("Saved for other sites named like \(asked). Check this page really is that site before you fill.")
                            }
                        }
                    }
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { done(nil) } }
            }
        }
        .task {
            // Straight to Face ID for the site the system asked about.
            if asked.isEmpty, !site.isEmpty { asked = site; lookUpAsked() }
        }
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
                found = codes ? r.filter { $0.totp != nil } : r
            } catch {
                // Cancelled or failed: stay, the user can press Get again.
                busy = false
                blocked = (error as? GetThrottled)?.errorDescription
            }
        }
    }
}

struct SaveDraft {
    var site: String
    var username: String
    var password: String
}

/// The locked Add form, prefilled from the system's save request.
private struct SaveView: View {
    @State var draft: SaveDraft
    let env: ExtensionEnvironment
    let done: (Bool) -> Void
    @State private var busy = false
    @State private var failed: String?

    var body: some View {
        NavigationStack {
            Form {
                TextField("Site", text: $draft.site)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                TextField("Username", text: $draft.username)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                SecureField("Password", text: $draft.password)
                if let failed { Text(failed).foregroundStyle(.red) }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { done(false) } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save).disabled(busy || draft.site.isEmpty || draft.password.isEmpty)
                }
            }
        }
    }

    private func save() {
        guard let quick = env.quick, let shared = env.shared, shared.vault() != nil || shared.member.vault() != nil else {
            failed = "No vault on this phone"
            return
        }
        busy = true
        let entry = EntryList.new(site: draft.site, username: draft.username, password: draft.password)
        Task {
            do {
                try await quick.lockedAdd(entry, main: shared)
                done(true)
            } catch is AuthCancelled {
                busy = false
            } catch {
                busy = false
                failed = FailureText.describe(error)
            }
        }
    }
}
