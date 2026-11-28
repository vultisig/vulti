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
        preferredContentSize = NSSize(width: 380, height: 320)
    }
}

/// Site, Get, then the login(s) found; picking one fills it. The site the
/// system names is looked up exactly and filled at once if one login is
/// saved for it; otherwise logins for similar sites (same name) are listed
/// with their site and a warning. A typed search may be a bare name.
private struct MacFillView: View {
    @State var site: String
    let quick: QuickTier?
    let done: (Credential?) -> Void
    @State private var found: [FoundLogin]?
    /// The list shows other sites' logins (same name), not this site's.
    @State private var similar = false
    /// The site the system asked about, for the warning.
    @State private var asked = ""
    @State private var busy = false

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
                    TextField("Site or name, e.g. westpac", text: $site)
                        .textFieldStyle(.roundedBorder)
                        .autocorrectionDisabled()
                        .onSubmit(search)
                    Button("Get", action: search).disabled(site.isEmpty || busy)
                }
                if busy { ProgressView().controlSize(.small) }
                if let found {
                    if found.isEmpty {
                        Text("None found. Try the site's name, e.g. westpac.").foregroundStyle(.secondary)
                    } else {
                        if similar {
                            Text("Saved for other sites named like \(asked). Check this page really is that site before you fill.")
                                .font(.caption).foregroundStyle(.orange)
                        }
                        List(Array(found.enumerated()), id: \.offset) { _, c in
                            Button { done(Credential(username: c.username, password: c.password)) } label: {
                                VStack(alignment: .leading) {
                                    Text(c.username.isEmpty ? "—" : c.username)
                                    Text(c.site).font(.caption).foregroundStyle(.secondary)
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
        .frame(width: 380, height: 320)
        .task {
            // Straight to Touch ID for the site the system asked about.
            if asked.isEmpty, !site.isEmpty, quick != nil { asked = site; lookUpAsked() }
        }
    }

    /// The system's site: exact, else similar sites (never filled at once).
    private func lookUpAsked() {
        guard let quick, !busy else { return }
        busy = true
        let s = site
        Task {
            do {
                let m = try await quick.fill(site: s)
                busy = false
                if let m, m.exact.count == 1 {
                    done(Credential(username: m.exact[0].username, password: m.exact[0].password))
                } else {
                    similar = m?.exact.isEmpty ?? false
                    found = (m?.exact.isEmpty ?? true) ? (m?.similar ?? []) : m?.exact
                }
            } catch {
                busy = false
            }
        }
    }

    /// What the person typed: a site, or a bare name ("westpac").
    private func search() {
        guard let quick, !site.isEmpty, !busy else { return }
        busy = true
        let s = site
        Task {
            do {
                let r = try await quick.find(site: s) ?? []
                busy = false
                similar = false
                found = r
            } catch {
                // Cancelled or failed: stay, the user can press Get again.
                busy = false
            }
        }
    }
}
