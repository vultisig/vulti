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
            self?.update(c.entries, unlocked: model?.isUnlocked ?? false)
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
    static let old = "Unchanged for over a year"
    static let noTotp = "No one-time code"

    /// Every line for one login, most serious first.
    static func lines(_ h: LoginHealth) -> [(icon: String, text: String, serious: Bool)] {
        var out: [(String, String, Bool)] = []
        if h.breaches > 0 { out.append(("exclamationmark.octagon.fill", breached(h.breaches), true)) }
        if h.reused > 0 { out.append(("square.on.square", reused(h.reused), true)) }
        if let w = h.weak { out.append(("lock.open", "Weak. \(w)", true)) }
        if h.old { out.append(("clock", old, false)) }
        if h.noTotp { out.append(("number.circle", noTotp, false)) }
        return out
    }
}

/// The issues of the page, in its order.
enum HealthIssue: CaseIterable, Identifiable {
    case breached, reused, weak, old, noTotp
    var id: Self { self }
    var title: String {
        switch self {
        case .breached: "Breached"
        case .reused: "Reused"
        case .weak: "Weak"
        case .old: "Old"
        case .noTotp: "No one-time code"
        }
    }
    func has(_ h: LoginHealth) -> Bool {
        switch self {
        case .breached: h.breaches > 0
        case .reused: h.reused > 0
        case .weak: h.weak != nil
        case .old: h.old
        case .noTotp: h.noTotp
        }
    }
    func count(_ r: PasswordHealth) -> UInt32 {
        switch self {
        case .breached: r.breached
        case .reused: r.reused
        case .weak: r.weak
        case .old: r.old
        case .noTotp: r.noTotp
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

/// The page: flagged logins grouped by issue, with counts.
struct HealthPage: View {
    /// The list's navigation value for this page.
    static let route = "health"
    @ObservedObject var model: AppModel
    @ObservedObject var health: HealthModel
    @Binding var path: [String]

    private var byId: [String: Entry] {
        Dictionary(model.contents.entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
    }

    var body: some View {
        let r = health.report
        let entries = byId
        Form { Group {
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
                if !logins.isEmpty {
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
            .buttonStyle(.plain)
            if issue != .noTotp { ChangePasswordButton(entry: e, small: true) }
        }
    }

    private func subtitle(_ e: Entry, _ h: LoginHealth, _ issue: HealthIssue) -> String {
        let extra: String? = switch issue {
        case .breached: HealthWords.breached(h.breaches)
        case .reused: HealthWords.reused(h.reused)
        default: nil
        }
        return [e.username.isEmpty ? nil : e.username, extra].compactMap { $0 }.joined(separator: " · ")
    }
}

/// On a login's detail: what is wrong with it, and "Change password on site".
struct HealthSection: View {
    @ObservedObject var health: HealthModel
    let entry: Entry

    var body: some View {
        let lines = health.health(of: entry.id).map(HealthWords.lines) ?? []
        let opens = openSiteUrl(host: entry.host, loginUrl: entry.loginUrl) != nil
        if !lines.isEmpty || opens, !entry.password.isEmpty {
            Section {
                ForEach(lines, id: \.text) { l in
                    Label(l.text, systemImage: l.icon)
                        .font(.callout)
                        .foregroundStyle(l.serious ? Palette.error : Palette.onSurfaceVariant)
                }
                ChangePasswordButton(entry: entry)
            } footer: {
                if opens { Text(HealthWords.afterChange) }
            }
        }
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
