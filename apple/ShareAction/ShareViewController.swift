// Vulti in the share sheet (iPhone): from Safari or any app sharing a web
// address. It shows the page's site and two choices. Get is AutoFill's Get
// for that site (Face ID / passcode, one quick-store lookup, the same rate
// limit), with the login shown to copy from instead of being filled. New
// login is the locked Add form with the site and, as the login page, the
// shared address cut down to scheme, host and path (docs/SPEC.md 6.20).
// Nothing is unlocked here: it uses the quick store and the inbox only.
import SwiftUI
import UIKit
import UniformTypeIdentifiers

final class ShareViewController: UIViewController {
    private lazy var env = ExtensionEnvironment()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemGroupedBackground
        Task { @MainActor [weak self] in
            guard let self else { return }
            let address = await sharedAddress()
            show(ShareView(page: SharedPage(address), env: env, close: { [weak self] in self?.close() }))
        }
    }

    /// The one web address being shared; "" if there is none.
    private func sharedAddress() async -> String {
        let items = (extensionContext?.inputItems as? [NSExtensionItem]) ?? []
        for provider in items.flatMap({ $0.attachments ?? [] })
        where provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
            if let url = try? await provider.loadItem(forTypeIdentifier: UTType.url.identifier) as? URL {
                return url.absoluteString
            }
        }
        return ""
    }

    private func close() {
        extensionContext?.completeRequest(returningItems: nil, completionHandler: nil)
    }

    private func show<V: View>(_ root: V) {
        let host = UIHostingController(rootView: root)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}

/// What was shared, as Vulti reads it.
struct SharedPage {
    /// The page's host ("accounts.example.com"); "" when it is not a web address.
    let site: String
    /// The login page to offer with a new login; "" when the address is
    /// only the site, or not https or http.
    let loginPage: String

    init(_ address: String) {
        let lower = address.lowercased()
        guard lower.hasPrefix("https://") || lower.hasPrefix("http://"),
              Sites.lookupHost(address) != nil else {
            site = ""
            loginPage = ""
            return
        }
        site = Sites.clean(address)
        loginPage = EntryList.loginPage(address, site: site) ?? ""
    }
}

private enum ShareStep {
    case choose
    case get
    /// A login to copy from: one Get found, or the one just saved.
    case copy(FoundLogin, saved: Bool)
    case add
}

struct ShareView: View {
    let page: SharedPage
    let env: ExtensionEnvironment
    let close: () -> Void
    @State private var step = ShareStep.choose

    var body: some View {
        switch step {
        case .choose:
            choose
        case .get:
            FillView(site: page.site, quick: env.quick, codes: false, done: { found in
                if let found { step = .copy(found, saved: false) } else { close() }
            })
        case .copy(let login, let saved):
            CopyLoginView(login: login, saved: saved, close: close)
        case .add:
            SaveView(draft: SaveDraft(site: page.site, username: "", password: "", loginPage: page.loginPage),
                     env: env, done: { entry in
                guard let entry else { close(); return }
                // Shown once more, to copy into the site's own form.
                step = .copy(FoundLogin(site: entry.host, username: entry.username, password: entry.password), saved: true)
            })
        }
    }

    private var choose: some View {
        NavigationStack {
            Form {
                if page.site.isEmpty {
                    Text("Vulti works with a web page's address.").foregroundStyle(.secondary)
                } else if env.quick == nil {
                    LabeledContent("Site", value: page.site)
                    Text("No vault on this device").foregroundStyle(.secondary)
                } else {
                    Section {
                        LabeledContent("Site", value: page.site)
                    }
                    Section {
                        Button { step = .get } label: { Label("Get", systemImage: "key") }
                        Button { step = .add } label: { Label("New login", systemImage: "plus") }
                    } footer: {
                        Text("Get finds the login saved for this site. New login saves one for it; it joins the vault at its next unlock.")
                    }
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: close) }
            }
        }
    }
}

/// One login, to copy from: username, password and the current one-time
/// code. Every copy stays on this phone and leaves the clipboard after a
/// minute (`Clipboard.copy`, as the app copies secrets).
private struct CopyLoginView: View {
    let login: FoundLogin
    /// Shown straight after New login saved it.
    let saved: Bool
    let close: () -> Void
    @State private var reveal = false
    @State private var copied = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent("Site", value: login.site)
                } footer: {
                    if saved { Text("Saved. Joins the vault at next unlock.") }
                }
                Section {
                    if !login.username.isEmpty {
                        row("Username", shown: login.username) { login.username }
                    }
                    if !login.password.isEmpty {
                        HStack {
                            row("Password", shown: reveal ? login.password : String(repeating: "•", count: 10)) { login.password }
                            Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                                .buttonStyle(.borderless)
                                .accessibilityLabel(reveal ? "Hide" : "Reveal")
                        }
                    }
                    if login.totp != nil {
                        TimelineView(.periodic(from: .now, by: 1)) { t in
                            row("One-time code", shown: OneTimeCode.now(login.totp, at: t.date) ?? "—") {
                                OneTimeCode.now(login.totp) ?? ""
                            }
                        }
                    }
                } footer: {
                    Text(copied.isEmpty ? "Copies stay on this phone and leave the clipboard after a minute."
                                        : "\(copied) copied. It leaves the clipboard after a minute.")
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done", action: close) }
            }
        }
    }

    /// A value with Copy. `value` is read when Copy is tapped, so a
    /// one-time code is the current one.
    private func row(_ label: String, shown: String, value: @escaping () -> String) -> some View {
        LabeledContent(label) {
            HStack(spacing: 10) {
                Text(shown).font(.body.monospaced()).lineLimit(1).truncationMode(.middle)
                Button("Copy") {
                    let v = value()
                    guard !v.isEmpty else { return }
                    Clipboard.copy(v, secret: true)
                    copied = label
                }
                .buttonStyle(.borderless)
            }
        }
    }
}
