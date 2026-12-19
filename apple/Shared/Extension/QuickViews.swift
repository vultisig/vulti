// What the iPhone's extensions share (AutoFill, and the share sheet's
// Vulti action): the files and key they get from the app, the Get list
// and the locked Add form. Built into the extensions only, not the app.
import SwiftUI

/// The files and key the app shares with its extensions.
struct ExtensionEnvironment {
    let shared: SharedContainer?
    let quick: QuickTier?
    /// The keychain the app shares with its extensions.
    let secrets: KeychainStore

    init() {
        shared = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.org.vulti.shared")
            .map { SharedContainer(dir: $0) }
        let group = Bundle.main.object(forInfoDictionaryKey: "VultiSharedKeychainGroup") as? String
        let secrets = KeychainStore(service: "org.vulti.shared", accessGroup: group)
        self.secrets = secrets
        if let shared, let key = QuickKeyLoader.load(secrets, create: false) {
            quick = QuickTier(url: shared.quickURL, sharedURL: shared.member.quickURL, key: key, auth: DeviceOwnerAuthenticator(),
                              throttle: GetThrottle(secrets: secrets), activity: shared)
        } else {
            quick = nil
        }
    }
}

/// How the view opens.
enum FillStart {
    /// The site the system named: looked up at once, exactly.
    case asked
    /// A site the person typed or changed: searched at once, as Get does.
    case typed
    /// Nothing is looked up: the site waits to be changed, then Get.
    case wait
}

/// Site, Get, then the login(s) found; picking one hands it to `done`
/// (AutoFill fills it; the share sheet shows it to copy from). The site the
/// system names is looked up exactly and filled at once if one login is
/// saved for it; otherwise logins for similar sites (same name) are listed
/// with their site and a warning. A typed search may be a bare name.
/// `codes`: a one-time-code field; only logins with a code are offered.
struct FillView: View {
    @State var site: String
    let quick: QuickTier?
    let codes: Bool
    var start = FillStart.asked
    let done: (FoundLogin?) -> Void
    @State private var found: [FoundLogin]?
    /// The list shows other sites' logins (same name), not this site's.
    @State private var similar = false
    /// The site the system asked about, for the warning.
    @State private var asked = ""
    @State private var busy = false
    /// "Too many tries. Wait ...": the rate limit refused the lookup.
    @State private var blocked: String?
    @FocusState private var editingSite: Bool

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    HStack {
                        TextField("Site or name, e.g. westpac", text: $site)
                            .focused($editingSite)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .onSubmit(search)
                        Button("Get", action: search).disabled(site.isEmpty || busy || quick == nil)
                    }
                }
                if let blocked { Text(blocked).foregroundStyle(.orange) }
                if quick == nil {
                    Text("No vault on this device").foregroundStyle(.secondary)
                } else if let found {
                    if found.isEmpty {
                        Text(codes ? "No one-time code found. Try the site's name, e.g. westpac."
                                   : "None found. Try the site's name, e.g. westpac.").foregroundStyle(.secondary)
                    } else {
                        // Recent as its own group, apart from All (docs/APP-UI.md "Recent groups").
                        let recent = found.filter(\.recent)
                        let rest = found.filter { !$0.recent }
                        if !recent.isEmpty && !rest.isEmpty {
                            Section {
                                ForEach(Array(recent.enumerated()), id: \.offset) { _, c in row(c) }
                            } header: { Label("Recent", systemImage: "clock.arrow.circlepath") }
                        }
                        Section {
                            ForEach(Array((recent.isEmpty || rest.isEmpty ? found : rest).enumerated()), id: \.offset) { _, c in row(c) }
                        } header: {
                            if !recent.isEmpty && !rest.isEmpty { Text("All") }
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
            guard asked.isEmpty, !site.isEmpty else { return }
            asked = site
            switch start {
            // Straight to Face ID for the site the system asked about.
            case .asked: lookUpAsked()
            case .typed: search()
            // The site is there to be changed: the keyboard is up, Get waits.
            case .wait: editingSite = true
            }
        }
    }

    private func row(_ c: FoundLogin) -> some View {
        Button { done(c) } label: {
            VStack(alignment: .leading) {
                HStack(spacing: 6) {
                    Text(FillLabel.title(c, codes: codes))
                    // In Recent: with the small clock.
                    if c.recent {
                        Image(systemName: "clock.arrow.circlepath").font(.caption)
                            .accessibilityLabel("Recent")
                    }
                }
                Text(c.site).font(.caption).foregroundStyle(.secondary)
            }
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
                found = codes ? r.filter(FillMatches.hasCode) : r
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
    /// The optional login page (SPEC 6.20), as given: the page's address.
    var loginPage = ""
}

/// The locked Add form, prefilled from the system's save request or from
/// a shared page. `done`: the login that was saved, or nil if cancelled.
struct SaveView: View {
    @State var draft: SaveDraft
    let env: ExtensionEnvironment
    let done: (Entry?) -> Void
    @State private var busy = false
    @State private var failed: String?
    @State private var reveal = false

    var body: some View {
        NavigationStack {
            Form {
                TextField("Site", text: $draft.site)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                TextField("Login page (optional)", text: $draft.loginPage)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                TextField("Username", text: $draft.username)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                HStack {
                    Group {
                        if reveal { TextField("Password", text: $draft.password) } else { SecureField("Password", text: $draft.password) }
                    }
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(reveal ? "Hide" : "Reveal")
                    Button(action: generate) { Image(systemName: "wand.and.stars") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("Generate password")
                }
                if let failed { Text(failed).foregroundStyle(.red) }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { done(nil) } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save).disabled(busy || draft.site.isEmpty || draft.password.isEmpty)
                }
            }
        }
    }

    /// A new password in the default style, shown so it can be checked.
    private func generate() {
        guard let p = try? generatePassword(style: defaultPasswordStyle()) else { return }
        draft.password = p
        reveal = true
    }

    private func save() {
        guard let quick = env.quick, let shared = env.shared, shared.vault() != nil || shared.member.vault() != nil else {
            failed = "No vault on this device"
            return
        }
        busy = true
        let entry = EntryList.new(site: draft.site, username: draft.username, password: draft.password,
                                  loginPage: draft.loginPage)
        Task {
            do {
                try await quick.lockedAdd(entry, main: shared)
                done(entry)
            } catch is AuthCancelled {
                busy = false
            } catch {
                busy = false
                failed = FailureText.describe(error)
            }
        }
    }
}

/// A code field, and the login picked has only this device's piece of the
/// code (SPEC.md 6.23): the sheet sends the piece to the vault's other
/// devices itself (`ExtensionPiece`), and the code shows there, to be typed
/// in. If no device took it, the app sends it when Vulti next opens here.
struct CodeElsewhereView: View {
    let login: FoundLogin
    /// Sends the piece; how many devices took it.
    let send: @Sendable () async -> Int
    let done: () -> Void
    @State private var took: Int?

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 4) {
                Text(took == nil ? "Asking your other devices…" : took! > 0 ? "Check your other device" : "Your other devices didn't answer")
                    .font(.title3.weight(.semibold))
                Text(login.username.isEmpty ? login.site : "\(login.site) · \(login.username)")
                    .font(.callout).foregroundStyle(.secondary)
            }
            Group {
                if took == nil {
                    ProgressView()
                } else if took! > 0 {
                    Text("Press Show code there, then type the code here.")
                } else {
                    Text("Open Vulti on this iPhone for a moment to ask again. Then press Show code on your other device and type the code here.")
                }
            }
            .font(.callout)
            Spacer(minLength: 0)
            Button(action: done) { Text("OK").frame(maxWidth: .infinity) }
                .buttonStyle(.borderedProminent).controlSize(.large)
        }
        .padding(24)
        .task { if took == nil { took = await send() } }
    }
}
