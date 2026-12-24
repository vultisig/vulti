// What the iPhone's extensions share (AutoFill, and the share sheet's
// Vulti action): the files and key they get from the app, the Get list
// and the locked Add form. Built into the extensions only, not the app.
import SwiftUI

/// The files and key the app shares with its extensions.
///
/// A device has one or two vaults (docs/APP-PROTOCOL.md "Homes"): outside
/// the app only the active one counts, the one in front in the app. `quick`
/// looks in it alone and `shared` is its files, where a locked save goes.
struct ExtensionEnvironment {
    let shared: SharedContainer?
    let quick: ActiveQuick?
    /// The keychain the app shares with its extensions.
    let secrets: KeychainStore

    init() {
        let group = Bundle.main.object(forInfoDictionaryKey: "VultiSharedKeychainGroup") as? String
        let secrets = KeychainStore(service: PhoneShared.keychainService, accessGroup: group)
        self.secrets = secrets
        guard let root = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: PhoneShared.appGroup) else {
            shared = nil
            quick = nil
            return
        }
        let homes = Homes(shared: root, secrets: secrets)
        // (A root the app has not moved in: nothing is read or saved, "Open Vulti first".)
        // The home in front, read once: the files and the quick tier are the same home's.
        let front = homes.needsApp ? nil : homes.front
        shared = front?.main
        if let key = QuickKeyLoader.load(secrets, create: false), let front {
            // (Its user check holds the home in front in the app: `FrontHolds`.)
            let auth = FrontHoldingAuthenticator(inner: DeviceOwnerAuthenticator(), root: root)
            quick = ActiveQuick(homes, front: front) { h in
                QuickTier(url: h.main.quickURL, sharedURL: h.main.member.quickURL, key: key, auth: auth,
                          throttle: GetThrottle(secrets: secrets), activity: h.main)
            }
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
    let quick: ActiveQuick?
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
                        TextField(tr("Site or name, e.g. northbank"), text: $site)
                            .focused($editingSite)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .onSubmit(search)
                        Button(tr("Get"), action: search).disabled(site.isEmpty || busy || quick == nil)
                    }
                }
                if let blocked { Text(blocked).cautionStyle() }
                if quick == nil {
                    Text(Homes.noVaultText(tr("No vault on this device"))).foregroundStyle(.secondary)
                } else if let found {
                    if found.isEmpty {
                        Text(codes ? tr("No one-time code found. Try the site's name, e.g. northbank.")
                                   : tr("None found. Try the site's name, e.g. northbank.")).foregroundStyle(.secondary)
                    } else {
                        // Recent as its own group, apart from All (docs/APP-UI.md "Recent groups").
                        let recent = found.filter(\.recent)
                        let rest = found.filter { !$0.recent }
                        if !recent.isEmpty && !rest.isEmpty {
                            Section {
                                ForEach(Array(recent.enumerated()), id: \.offset) { _, c in row(c) }
                            } header: { Label(tr("Recent"), systemImage: "clock.arrow.circlepath") }
                        }
                        Section {
                            ForEach(Array((recent.isEmpty || rest.isEmpty ? found : rest).enumerated()), id: \.offset) { _, c in row(c) }
                        } header: {
                            if !recent.isEmpty && !rest.isEmpty { Text(tr("All")) }
                        } footer: {
                            if similar {
                                Text(tr("Saved for other sites named like {0}. Check this page really is that site before you fill.", asked))
                            }
                        }
                    }
                }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { done(nil) } }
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
                            .accessibilityLabel(tr("Recent"))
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
                TextField(tr("Site"), text: $draft.site)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                TextField(tr("Login page (optional)"), text: $draft.loginPage)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                TextField(tr("Username"), text: $draft.username)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                HStack {
                    Group {
                        if reveal { TextField(tr("Password"), text: $draft.password) } else { SecureField(tr("Password"), text: $draft.password) }
                    }
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
                    Button(action: generate) { Image(systemName: "wand.and.stars") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(tr("Generate password"))
                }
                if let failed { Text(failed).foregroundStyle(.red) }
            }
            .navigationTitle("Vulti")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { done(nil) } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(tr("Save"), action: save).disabled(busy || draft.site.isEmpty || draft.password.isEmpty)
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
        // The active vault, as it was when the sheet opened.
        guard let tier = env.quick, tier.main.vault() != nil || tier.main.member.vault() != nil else {
            failed = Homes.noVaultText(tr("No vault on this device"))
            return
        }
        let quick = tier.quick, shared = tier.main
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
/// devices itself (`ExtensionPiece.ask`) with the ask to send the code
/// back. Send code there (one user check) and it is filled here; nothing
/// to type.
struct CodeAskElsewhereView: View {
    let login: FoundLogin
    /// Sends the piece and waits; `took` is called for each device that has it.
    let ask: @Sendable (_ took: @escaping @Sendable () -> Void) async -> CodePieces.CodeBack?
    /// The code to fill, or nil: cancelled.
    let done: (String?) -> Void
    private enum Stage { case asking, waiting, declined, none, late }
    @State private var stage = Stage.asking

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.title3.weight(.semibold))
                Text(login.username.isEmpty ? login.site : "\(login.site) · \(login.username)")
                    .font(.callout).foregroundStyle(.secondary)
            }
            Group {
                switch stage {
                case .asking:
                    ProgressView()
                case .waiting:
                    VStack(alignment: .leading, spacing: 8) {
                        Label(tr("On your other device, press Share."), systemImage: "1.circle")
                        Label(tr("The code is filled in here."), systemImage: "2.circle")
                        HStack(spacing: 8) { ProgressView(); Text(tr("Waiting for the code…")).foregroundStyle(.secondary) }
                    }
                case .declined:
                    Text(tr("Declined on your other device."))
                case .none:
                    Text(tr("Open Vulti on this iPhone for a moment to ask again. Then press Show code on your other device and type the code here."))
                case .late:
                    Text(tr("No code came. Open Vulti on your other device, press Show code there and type it in."))
                }
            }
            .font(.callout)
            Spacer(minLength: 0)
            Button(action: { done(nil) }) { Text(stage == .asking || stage == .waiting ? tr("Cancel") : tr("OK")).frame(maxWidth: .infinity) }
                .buttonStyle(.bordered).controlSize(.large)
        }
        .padding(24)
        .task {
            guard stage == .asking else { return }
            let took = TookFlag()
            let back = await ask { Task { @MainActor in took.any = true; if stage == .asking { stage = .waiting } } }
            if Task.isCancelled { return }
            if let back {
                if back.declined { stage = .declined; return }
                let c = CodeIn(id: back.id, code: back.code, next: back.next, until: back.until)
                if let code = c.usable() { done(code); return }
            }
            stage = await MainActor.run { took.any } ? .late : .none
        }
    }

    private var title: String {
        switch stage {
        case .asking: return tr("Asking your other devices…")
        case .waiting: return tr("Send the code from your other device")
        case .declined: return tr("No code")
        case .none: return tr("Your other devices didn't answer")
        case .late: return tr("No code came")
        }
    }

    @MainActor private final class TookFlag { var any = false }
}
