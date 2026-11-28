// Vulti's AutoFill Credential Provider on the Mac (Safari and apps). Fill is
// the Get flow for the site the system names: Touch ID or the Mac's
// password, one quick-store lookup, the login goes back to the system.
// The quick store and its key are shared with the app (MacShared.swift);
// Vulti never lists sites in the system's credential identity store.
//
// It is also what makes Passwords > Export to app list Vulti; the import
// itself happens in the app (CredentialExchange.swift). macOS gives
// third-party providers no Save.
import AuthenticationServices
import SwiftUI

final class CredentialProviderViewController: ASCredentialProviderViewController {
    private lazy var quick: QuickTier? = {
        guard let shared = MacShared.container(), let secrets = MacShared.quickSecrets(),
              let key = QuickKeyLoader.load(secrets, create: false) else { return nil }
        return QuickTier(url: shared.quickURL, key: key, auth: DeviceOwnerAuthenticator())
    }()

    override func loadView() { view = NSView(frame: NSRect(x: 0, y: 0, width: 380, height: 300)) }

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        showFill(site: serviceIdentifiers.first.map { Sites.clean($0.identifier) } ?? "")
    }

    override func prepareInterfaceToProvideCredential(for credentialRequest: ASCredentialRequest) {
        showFill(site: Sites.clean(credentialRequest.credentialIdentity.serviceIdentifier.identifier))
    }

    /// Every fill needs a fresh user check, so never without interaction.
    override func provideCredentialWithoutUserInteraction(for credentialRequest: ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    private func showFill(site: String) {
        let fill = MacFillView(site: site, quick: quick) { [weak self] c in
            guard let self else { return }
            if let c {
                self.extensionContext.completeRequest(
                    withSelectedCredential: ASPasswordCredential(user: c.username, password: c.password))
            } else {
                self.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
            }
        }
        let host = NSHostingView(rootView: fill)
        host.frame = view.bounds
        host.autoresizingMask = [.width, .height]
        view.subviews.forEach { $0.removeFromSuperview() }
        view.addSubview(host)
        preferredContentSize = NSSize(width: 380, height: 300)
    }
}

/// Site, Get, then the login(s) found; picking one fills it.
private struct MacFillView: View {
    @State var site: String
    let quick: QuickTier?
    let done: (Credential?) -> Void
    @State private var found: [Credential]?
    @State private var busy = false
    @State private var asked = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Image(systemName: "shield.lefthalf.filled").foregroundStyle(.blue)
                Text("Vulti").font(.headline)
            }
            if quick == nil {
                Text("No vault on this Mac. Open Vulti and set one up first.").foregroundStyle(.secondary)
            } else {
                HStack {
                    TextField("Site, e.g. bank.com", text: $site)
                        .textFieldStyle(.roundedBorder)
                        .autocorrectionDisabled()
                        .onSubmit(get)
                    Button("Get", action: get).disabled(site.isEmpty || busy)
                }
                if busy { ProgressView().controlSize(.small) }
                if let found {
                    if found.isEmpty {
                        Text("None found").foregroundStyle(.secondary)
                    } else {
                        List(Array(found.enumerated()), id: \.offset) { _, c in
                            Button { done(c) } label: {
                                VStack(alignment: .leading) {
                                    Text(c.username.isEmpty ? "—" : c.username)
                                    Text(site).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            .buttonStyle(.plain)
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
        .frame(width: 380, height: 300)
        .task {
            // Straight to Touch ID for the site the system asked about.
            if !asked, !site.isEmpty, quick != nil { asked = true; get() }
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
