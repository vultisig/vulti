// Vulti in the share sheet (iPhone): from Safari or any app sharing a web
// address. It shows the page's site, which can be changed (tap it), and
// two choices. Get is AutoFill's Get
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
        let host = UIHostingController(rootView: root.activeTint(env.quick?.colour))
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
    /// `edit`: back from a found login to change the site; nothing is
    /// looked up until Get.
    case get(edit: Bool)
    /// A login to copy from: one Get found, or the one just saved.
    case copy(FoundLogin, saved: Bool)
    case add
}

struct ShareView: View {
    let page: SharedPage
    let env: ExtensionEnvironment
    let close: () -> Void
    @State private var step = ShareStep.choose
    /// The site Get and New login are for: the page's, until it is changed.
    @State private var site: String

    init(page: SharedPage, env: ExtensionEnvironment, close: @escaping () -> Void) {
        self.page = page
        self.env = env
        self.close = close
        _site = State(initialValue: page.site)
    }

    private var typedSite: String { site.trimmingCharacters(in: .whitespaces) }

    var body: some View {
        switch step {
        case .choose:
            choose
        case .get(let edit):
            // The page's own site is looked up exactly; a changed one is
            // searched, so a bare name ("northbank") works too.
            FillView(site: typedSite, quick: env.quick, codes: false,
                     start: edit ? .wait : (typedSite == page.site ? .asked : .typed), done: { found in
                if let found { step = .copy(found, saved: false) } else { close() }
            })
        case .copy(let login, let saved):
            // A login Get found: its site can be changed, then Get again.
            CopyLoginView(login: login, saved: saved, change: saved ? nil : { step = .get(edit: true) }, close: close)
        case .add:
            // The page's address is the login page only for the page's own site.
            SaveView(draft: SaveDraft(site: typedSite, username: "", password: "",
                                      loginPage: typedSite == page.site ? page.loginPage : ""),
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
                    Text(tr("Vulti works with a web page's address.")).foregroundStyle(.secondary)
                } else if env.quick == nil {
                    LabeledContent(tr("Site"), value: page.site)
                    Text(Homes.noVaultText(tr("No vault on this device"))).foregroundStyle(.secondary)
                } else {
                    Section {
                        LabeledContent(tr("Site")) {
                            TextField(tr("Site or name, e.g. northbank"), text: $site)
                                .multilineTextAlignment(.trailing)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .keyboardType(.URL)
                                .submitLabel(.go)
                                .onSubmit { if !typedSite.isEmpty { step = .get(edit: false) } }
                        }
                    } footer: {
                        Text(tr("Tap the site to change it."))
                    }
                    Section {
                        Button { step = .get(edit: false) } label: { Label(tr("Get"), systemImage: "key") }
                        Button { step = .add } label: { Label(tr("New login"), systemImage: "plus") }
                    } footer: {
                        Text(tr("Get finds the login saved for this site. New login saves one for it; it joins the vault at its next unlock."))
                    }
                    .disabled(typedSite.isEmpty)
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel"), action: close) }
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
    /// Change the site and Get again; nil for a login just saved.
    let change: (() -> Void)?
    let close: () -> Void
    @State private var reveal = false
    @State private var copied = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if let change {
                        Button(action: change) {
                            LabeledContent(tr("Site")) {
                                HStack(spacing: 6) {
                                    Text(login.site)
                                    Image(systemName: "pencil").font(.caption)
                                }
                            }
                        }
                        .foregroundStyle(.primary)
                        .accessibilityHint(tr("Change the site and Get again"))
                    } else {
                        LabeledContent(tr("Site"), value: login.site)
                    }
                } footer: {
                    if saved { Text(tr("Saved. Joins the vault at next unlock.")) }
                    else if change != nil { Text(tr("Not the right site? Tap it to change it, then Get again.")) }
                }
                Section {
                    if !login.username.isEmpty {
                        row(tr("Username"), shown: login.username) { login.username }
                    }
                    if !login.password.isEmpty {
                        HStack {
                            row(tr("Password"), shown: reveal ? login.password : String(repeating: "•", count: 10)) { login.password }
                            Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                                .buttonStyle(.borderless)
                                .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
                        }
                    }
                    if login.totp != nil {
                        TimelineView(.periodic(from: .now, by: 1)) { t in
                            row(tr("One-time code"), shown: OneTimeCode.now(login.totp, at: t.date) ?? "—") {
                                OneTimeCode.now(login.totp) ?? ""
                            }
                        }
                    }
                } footer: {
                    Text(copied.isEmpty ? tr("Copies stay on this phone and leave the clipboard after a minute.")
                                        : tr("{0} copied. It leaves the clipboard after a minute.", copied))
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button(tr("Done"), action: close) }
            }
        }
    }

    /// A value with Copy. `value` is read when Copy is tapped, so a
    /// one-time code is the current one.
    private func row(_ label: String, shown: String, value: @escaping () -> String) -> some View {
        LabeledContent(label) {
            HStack(spacing: 10) {
                Text(shown).font(.body.monospaced()).lineLimit(1).truncationMode(.middle)
                Button {
                    let v = value()
                    guard !v.isEmpty else { return }
                    Clipboard.copy(v, secret: true)
                    copied = label
                } label: { Image(systemName: "doc.on.doc") }
                .buttonStyle(.borderless)
                .accessibilityLabel(tr("Copy {0}", Words.inline(label)))
            }
        }
    }
}
