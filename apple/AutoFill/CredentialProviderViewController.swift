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
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "")
    }

    @available(iOS 17.0, *)
    override func prepareInterfaceToProvideCredential(for credentialRequest: ASCredentialRequest) {
        showFill(site: Sites.clean(credentialRequest.credentialIdentity.serviceIdentifier.identifier))
    }

    /// Every fill needs a fresh user check, so never without interaction.
    @available(iOS 17.0, *)
    override func provideCredentialWithoutUserInteraction(for credentialRequest: ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    private func showFill(site: String) {
        let view = FillView(site: site, quick: env.quick, done: { [weak self] c in
            guard let self else { return }
            if let c {
                self.extensionContext.completeRequest(withSelectedCredential: ASPasswordCredential(user: c.username, password: c.password))
            } else {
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
            quick = QuickTier(url: shared.quickURL, key: key, auth: DeviceOwnerAuthenticator())
        } else {
            quick = nil
        }
    }
}

/// Site, Get, then the login(s) found; picking one fills it.
private struct FillView: View {
    @State var site: String
    let quick: QuickTier?
    let done: (Credential?) -> Void
    @State private var found: [Credential]?
    @State private var busy = false
    @State private var asked = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    HStack {
                        TextField("Site, e.g. bank.com", text: $site)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .onSubmit(get)
                        Button("Get", action: get).disabled(site.isEmpty || busy || quick == nil)
                    }
                }
                if quick == nil {
                    Text("No vault on this phone").foregroundStyle(.secondary)
                } else if let found {
                    if found.isEmpty {
                        Text("None found").foregroundStyle(.secondary)
                    } else {
                        Section {
                            ForEach(Array(found.enumerated()), id: \.offset) { _, c in
                                Button { done(c) } label: {
                                    VStack(alignment: .leading) {
                                        Text(c.username.isEmpty ? "—" : c.username)
                                        Text(site).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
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
            if !asked, !site.isEmpty { asked = true; get() }
        }
    }

    private func get() {
        guard let quick, !site.isEmpty, !busy else { return }
        busy = true
        let s = site
        Task {
            do {
                let creds = try await quick.get(site: s) ?? []
                busy = false
                if creds.count == 1 { done(creds[0]) } else { found = creds }
            } catch {
                // Cancelled or failed: stay, the user can press Get again.
                busy = false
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
        guard let quick = env.quick, let shared = env.shared, let vault = shared.vault() else {
            failed = "No vault on this phone"
            return
        }
        busy = true
        let entry = EntryList.new(site: draft.site, username: draft.username, password: draft.password)
        Task {
            do {
                try await quick.lockedAdd(entry) { try shared.addProposal(try vault.sealEntry(entry: $0)) }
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
