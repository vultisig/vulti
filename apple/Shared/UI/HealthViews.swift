// Password health (docs/APP-UI.md "Password health"), unlocked only:
// the list's "Password health" row and page, the flags on a login's detail,
// "Change password on site", and the breach check's switch in Settings.
// Everything is computed by the core (`passwordHealth`) from the unlocked
// entries; nothing is stored or synced, and it is all gone at lock.
import SwiftUI

extension HealthModel {
    /// The app's: follows the model's contents, which change at every
    /// reconcile and become empty at lock (after the device is gone).
    convenience init(model: AppModel) {
        self.init()
        sub = model.$contents.sink { [weak self, weak model] c in
            self?.update(c.entries, unlocked: model?.isUnlocked ?? false, usage: c.usage)
        }
    }
}

/// The words, the same on every app.
enum HealthWords {
    static let title = "Password health"
    static let change = "Change password on site"
    static let breachSwitch = "Check for breached passwords"
    static let breachFooter = "Sends Have I Been Pwned the first 5 characters of each password's SHA-1 hash, never the password, and compares the rest here."
    static let afterChange = "After changing it on the site, Edit this login to save the new password."

    static func breached(_ n: UInt64) -> String {
        n == 1 ? "Seen once in leaked password lists" : "Seen \(n.formatted()) times in leaked password lists"
    }
    static func reused(_ n: UInt32) -> String {
        n == 2 ? "Also used on 1 other login" : "Also used on \(n - 1) other logins"
    }
    static let reusedIcon = "square.on.square"
    /// The header over one group of logins sharing a password.
    static func samePassword(_ n: Int) -> String { "Same password on \(n) logins" }
    static let old = "Unchanged for over a year"
    static let noTotp = "No one-time code"
    static let retire = "Retire"
    static let retireLine = "Retire it if the account is gone or you no longer use it. It leaves the list, Get and AutoFill, and stays under Retired."
    /// "Not used since March 2026" (SPEC.md 6.28).
    static func unused(_ since: UInt64) -> String {
        "Not used since " + Date(timeIntervalSince1970: TimeInterval(since)).formatted(.dateTime.month(.wide).year())
    }

    /// Every line for one login, most serious first.
    static func lines(_ h: LoginHealth) -> [(icon: String, text: String, serious: Bool)] {
        var out: [(String, String, Bool)] = []
        if h.breaches > 0 { out.append(("exclamationmark.octagon.fill", breached(h.breaches), true)) }
        if h.reused > 0 { out.append((reusedIcon, reused(h.reused), true)) }
        if let w = h.weak { out.append(("lock.open", "Weak. \(w)", true)) }
        if h.old { out.append(("clock", old, false)) }
        if h.noTotp { out.append(("number.circle", noTotp, false)) }
        if h.unusedSince > 0 { out.append(("moon.zzz", unused(h.unusedSince), false)) }
        return out
    }
}

/// The issues of the page, in its order.
enum HealthIssue: CaseIterable, Identifiable {
    case breached, reused, weak, old, noTotp, unused
    var id: Self { self }
    var title: String {
        switch self {
        case .breached: "Breached"
        case .reused: "Reused"
        case .weak: "Weak"
        case .old: "Old"
        case .noTotp: "No one-time code"
        case .unused: "Not used in 6 months"
        }
    }
    func has(_ h: LoginHealth) -> Bool {
        switch self {
        case .breached: h.breaches > 0
        case .reused: h.reused > 0
        case .weak: h.weak != nil
        case .old: h.old
        case .noTotp: h.noTotp
        case .unused: h.unusedSince > 0
        }
    }
    func count(_ r: PasswordHealth) -> UInt32 {
        switch self {
        case .breached: r.breached
        case .reused: r.reused
        case .weak: r.weak
        case .old: r.old
        case .noTotp: r.noTotp
        case .unused: r.unused
        }
    }
}

/// "Change password on site": the login's login page in the browser, or
/// https://<host>/ without one.
struct ChangePasswordButton: View {
    let entry: Entry
    var small = false
    @Environment(\.openURL) private var openURL

    var body: some View {
        if let s = openSiteUrl(host: entry.host, loginUrl: entry.loginUrl), let url = URL(string: s) {
            Button {
                openURL(url)
            } label: {
                Label(HealthWords.change, systemImage: "safari")
                    .font(small ? .caption : .body)
            }
            .buttonStyle(.borderless)
            .foregroundStyle(Palette.primary)
        }
    }
}

/// The vault list's row: "Password health" and how many logins want a new password.
struct HealthListRow: View {
    @ObservedObject var health: HealthModel

    var body: some View {
        if health.report.checked > 0 {
            Section {
                NavigationLink(value: HealthPage.route) {
                    HStack {
                        Label(HealthWords.title, systemImage: health.report.atRisk > 0 ? "exclamationmark.shield" : "checkmark.shield")
                        Spacer()
                        if health.report.atRisk > 0 {
                            Text("\(health.report.atRisk)").foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
    }
}

/// The page. Mac: what to change, how long it takes, and how an agent can
/// do it (docs/SPEC.md 6.22). iPhone: flagged logins grouped by issue.
struct HealthPage: View {
    /// The list's navigation value for this page.
    static let route = "health"
    /// The Mac page's Reused and Weak rows: their logins (HealthLoginsPage).
    static let reusedRoute = "health:reused"
    static let weakRoute = "health:weak"
    @ObservedObject var model: AppModel
    @ObservedObject var health: HealthModel
    @Binding var path: [String]
    #if os(macOS)
    @State private var setup = AgentMCP.Setup.claudeCode
    #endif

    private var byId: [String: Entry] {
        Dictionary(model.contents.entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
    }

    var body: some View {
        #if os(macOS)
        macPage
        #else
        loginList
        #endif
    }

    #if os(macOS)
    /// The agent's helper inside this copy of the app: the one the app accepts.
    static var helperPath: String { Bundle.main.bundleURL.appendingPathComponent("Contents/MacOS/vulti-mcp").path }

    private var macPage: some View {
        let r = health.report
        // Once per draw: the rows below look their entries up here.
        let entries = byId
        let plan = HealthPlan(r, passwords: entries.mapValues(\.password))
        return Form { Group {
            Section {
                opening(plan.reusedLogins > 0, Self.reusedRoute) {
                    LabeledContent("Reused") {
                        Text(plan.reusedLogins == 0 ? "None"
                             : "\(plan.reusedLogins) logins share \(plan.reusedPasswords) \(plan.reusedPasswords == 1 ? "password" : "passwords")")
                    }
                }
                opening(plan.weak > 0, Self.weakRoute) {
                    LabeledContent("Weak") {
                        Text(plan.weak == 0 ? "None" : plan.weak == 1 ? "1 login" : "\(plan.weak) logins")
                    }
                }
                LabeledContent("To change") {
                    Text(plan.toChange == 1 ? "1 of \(r.checked) logins" : "\(plan.toChange) of \(r.checked) logins")
                        .foregroundStyle(plan.toChange > 0 ? Palette.error : Palette.onSurfaceVariant)
                }
            } header: {
                Text("Reused and weak passwords")
            } footer: {
                Text("Click Reused or Weak to see those logins.")
            }
            let unused = r.logins.filter { $0.unusedSince > 0 }
            if !unused.isEmpty {
                Section {
                    ForEach(unused, id: \.id) { h in
                        if let e = entries[h.id] {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(e.host.isEmpty ? "—" : Sites.shown(e.host))
                                    Text([e.username.isEmpty ? nil : e.username, HealthWords.unused(h.unusedSince)].compactMap { $0 }.joined(separator: " · "))
                                        .font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button(HealthWords.retire) { model.setRetired(e, true) }
                            }
                        }
                    }
                } header: {
                    Text("Not used in 6 months (\(r.unused))")
                } footer: {
                    Text(HealthWords.retireLine)
                }
            }
            if plan.toChange > 0 {
                Section("Estimated time to change") {
                    LabeledContent("By hand", value: "About \(plan.byHand)")
                    LabeledContent("With an agent", value: "About \(plan.withAgent), mostly unattended")
                }
                Section {
                    Picker("Agent", selection: $setup) {
                        ForEach(AgentMCP.Setup.allCases) { Text($0.name).tag($0) }
                    }
                    .pickerStyle(.segmented)
                    if setup.isRemote {
                        step(1, "Copy this to the bot (Grok bot, Muse, Dot, or any bot on its own server). It installs Vulti's agent from the latest release, joins, then changes them.")
                        PromptBox(text: setup.prompt(helper: Self.helperPath))
                        step(2, "Share the logins it should change: mark them Shared in the shared filter. Then Show share code, Copy code, and send the code to the bot. Keep the code open, and Share when Vulti asks.")
                        step(3, "Keep Vulti unlocked and open. Each new password waits under pending saves until you Update it.")
                    } else {
                        step(1, "Copy this to your agent. It installs Vulti's MCP server, then changes them.")
                        PromptBox(text: setup.prompt(helper: Self.helperPath))
                        step(2, "Keep Vulti unlocked. When Vulti asks which logins the agent may change, pick them, and Allow.")
                    }
                } header: {
                    Text("Let an agent change them")
                } footer: {
                    if setup.isRemote {
                        Text("A bot on its own server sees the passwords you share with it, and nothing else. It never gets 2FA codes: it asks you in its chat. Remove it under Sharing to stop it.")
                    } else {
                        Text("For an agent on this Mac. Chat websites (chatgpt.com, grok.com, Kimi, DeepSeek) cannot run it; their models can, through a tool like these. The agent never sees a password: the Vulti extension fills them in on each site. Every new password waits under pending saves until the agent says the site took it.")
                    }
                }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(HealthWords.title)
    }

    /// The whole prompt, readable and selectable, with Copy.
    private struct PromptBox: View {
        let text: String
        /// Set by Copy prompt for two seconds: the button says so.
        @State private var copied = false
        var body: some View {
            VStack(alignment: .trailing, spacing: 8) {
                Text(text)
                    .font(.callout)
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(12)
                    .background(Palette.surfaceContainer, in: RoundedRectangle(cornerRadius: 8))
                Button {
                    Clipboard.copy(text, secret: false)
                    withAnimation { copied = true }
                    Task { try? await Task.sleep(for: .seconds(2)); withAnimation { copied = false } }
                } label: {
                    Label(copied ? "Copied" : "Copy prompt", systemImage: copied ? "checkmark" : "doc.on.doc")
                        .contentTransition(.symbolEffect(.replace))
                }
                .buttonStyle(.borderedProminent)
                .tint(copied ? Palette.shared : Palette.primary)
                .onChange(of: text) { copied = false }
            }
        }
    }

    /// A row that opens `route` when `on`, and is plain text otherwise.
    @ViewBuilder private func opening(_ on: Bool, _ route: String, @ViewBuilder _ row: () -> some View) -> some View {
        if on { NavigationLink(value: route) { row() } } else { row() }
    }

    private func step(_ n: Int, _ text: String) -> some View {
        Label { Text(text) } icon: { Text("\(n)").font(.callout.weight(.semibold)).foregroundStyle(Palette.primary) }
    }
    #endif

    private var loginList: some View {
        let r = health.report
        let entries = byId
        return Form { Group {
            Section {
                Text(r.atRisk == 0 ? "No password needs changing."
                     : r.atRisk == 1 ? "1 of \(r.checked) logins needs a new password."
                     : "\(r.atRisk) of \(r.checked) logins need a new password.")
                    .foregroundStyle(.secondary)
            } footer: {
                if !health.breachCheck { Text("Turn on the breach check in Settings.") }
            }
            ForEach(HealthIssue.allCases) { issue in
                let logins = r.logins.filter { issue.has($0) }
                if issue == .reused {
                    ReuseGroups(health: health)
                } else if !logins.isEmpty {
                    Section("\(issue.title) (\(issue.count(r)))") {
                        ForEach(logins, id: \.id) { h in
                            if let e = entries[h.id] { row(e, h, issue) }
                        }
                    }
                }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(HealthWords.title)
    }

    private func row(_ e: Entry, _ h: LoginHealth, _ issue: HealthIssue) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Button { path.append(e.id) } label: {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(e.host.isEmpty ? "—" : Sites.shown(e.host)).foregroundStyle(Palette.onSurface)
                        Text(subtitle(e, h, issue)).font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.press)
            if issue == .unused {
                Button(HealthWords.retire) { model.setRetired(e, true) }
                    .buttonStyle(.borderless).font(.caption).foregroundStyle(Palette.primary)
            } else if issue != .noTotp { ChangePasswordButton(entry: e, small: true) }
        }
    }

    private func subtitle(_ e: Entry, _ h: LoginHealth, _ issue: HealthIssue) -> String {
        let extra: String? = switch issue {
        case .breached: HealthWords.breached(h.breaches)
        case .reused: HealthWords.reused(h.reused)
        case .unused: HealthWords.unused(h.unusedSince)
        default: nil
        }
        return [e.username.isEmpty ? nil : e.username, extra].compactMap { $0 }.joined(separator: " · ")
    }
}

/// On a login's detail: what is wrong with it, and "Change password on site".
struct HealthSection: View {
    @ObservedObject var health: HealthModel
    let entry: Entry
    /// Retire, shown when the login is unused (SPEC.md 6.28).
    var retire: (() -> Void)? = nil

    var body: some View {
        let lines = health.health(of: entry.id).map(HealthWords.lines) ?? []
        let opens = openSiteUrl(host: entry.host, loginUrl: entry.loginUrl) != nil
        if !lines.isEmpty || opens, !entry.password.isEmpty {
            Section {
                ForEach(lines, id: \.text) { l in
                    Label(l.text, systemImage: l.icon)
                        .font(.callout)
                        .foregroundStyle(l.serious ? Palette.error : Palette.onSurfaceVariant)
                    // Reused: the logins with the same password, each opening its page.
                    if l.icon == HealthWords.reusedIcon {
                        ForEach(health.sharesWith(entry.id), id: \.id) { e in
                            NavigationLink(value: e.id) { HealthLoginLabel(entry: e, line: nil) }
                        }
                    }
                }
                ChangePasswordButton(entry: entry)
                if let retire, (health.health(of: entry.id)?.unusedSince ?? 0) > 0 {
                    Button(HealthWords.retire, systemImage: "archivebox", action: retire)
                        .buttonStyle(.borderless).foregroundStyle(Palette.primary)
                }
            } footer: {
                if opens { Text(HealthWords.afterChange) }
            }
        }
    }
}

/// A login's site, and under it the username and `line`.
struct HealthLoginLabel: View {
    let entry: Entry
    let line: String?
    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(entry.host.isEmpty ? "—" : Sites.shown(entry.host)).foregroundStyle(Palette.onSurface)
            let sub = [entry.username.isEmpty ? nil : entry.username, line].compactMap { $0 }.joined(separator: " · ")
            if !sub.isEmpty { Text(sub).font(.caption).foregroundStyle(.secondary) }
        }
    }
}

/// The reused logins, one section per shared password, each row opening the
/// login's page, with Change password on site.
struct ReuseGroups: View {
    @ObservedObject var health: HealthModel
    var body: some View {
        ForEach(Array(health.reuseGroups.enumerated()), id: \.offset) { _, group in
            Section(HealthWords.samePassword(group.count)) {
                ForEach(group, id: \.id) { e in HealthLoginRow(entry: e, line: nil) }
            }
        }
    }
}

/// One login of a health list: opens its page; Change password on site under it.
struct HealthLoginRow: View {
    let entry: Entry
    let line: String?
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            NavigationLink(value: entry.id) { HealthLoginLabel(entry: entry, line: line) }
            ChangePasswordButton(entry: entry, small: true)
        }
    }
}

/// The Mac page's Reused or Weak row, opened: those logins.
struct HealthLoginsPage: View {
    @ObservedObject var model: AppModel
    @ObservedObject var health: HealthModel
    let weak: Bool
    var body: some View {
        let entries = Dictionary(model.contents.entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        Form { Group {
            if weak {
                Section {
                    ForEach(health.report.logins.filter { $0.weak != nil }, id: \.id) { h in
                        if let e = entries[h.id] { HealthLoginRow(entry: e, line: h.weak.map { "Weak. \($0)" }) }
                    }
                }
            } else {
                ReuseGroups(health: health)
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(weak ? "Weak passwords" : "Reused passwords")
    }
}

/// Settings: the breach check's switch and its one sentence.
struct BreachCheckSection: View {
    @ObservedObject var health: HealthModel

    var body: some View {
        Section {
            Toggle(HealthWords.breachSwitch, isOn: $health.breachCheck)
        } header: {
            Text(HealthWords.title)
        } footer: {
            Text(HealthWords.breachFooter)
        }
    }
}
