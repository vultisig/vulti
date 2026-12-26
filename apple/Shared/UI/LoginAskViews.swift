// Ask first on the owner's screens (docs/APP-UI.md "Sharing"; SPEC.md
// 6.33): a bot asking for logins, and a bot's Logins choice on its page.
import SwiftUI

/// "<name> wants 3 logins" / "<name> wants to change 3 passwords", shown
/// like a member's ask for a code, on an unlocked owner device, or on a
/// locked one once `LockedLoginAskSheet`'s Review was checked.
struct LoginAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: AppModel.LoginAskShown
    @State private var ticked: Set<String>
    @State private var minutes = LoginAsks.defaultMinutes

    init(model: AppModel, ask: AppModel.LoginAskShown) {
        self.model = model
        self.ask = ask
        _ticked = State(initialValue: Set(ask.ask.logins.map(\.id)))
    }

    var body: some View {
        let cur = model.loginAsk?.id == ask.id ? model.loginAsk! : ask
        let a = cur.ask
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                AskFirstLine(model: model, colour: colour) {
                    Text(LoginAsks.title(a)).font(.title3.weight(.semibold)).foregroundStyle(tones.onSurface)
                }
                if !a.reason.isEmpty {
                    // The bot's own words, never Vulti's.
                    Text("\u{201C}\(a.reason)\u{201D}")
                        .font(.callout).italic().foregroundStyle(tones.onSurfaceVariant)
                }
            }
            Group {
                list(a)
                if let codes = LoginAsks.codesLine(a, ticked: ticked) {
                    Text(codes).font(.caption).foregroundStyle(tones.onSurfaceVariant)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if let more = LoginAsks.needUnlockLine(cur.needUnlock) {
                    Text(more).font(.caption).foregroundStyle(tones.onSurfaceVariant)
                        .fixedSize(horizontal: false, vertical: true)
                }
                VStack(alignment: .leading, spacing: 4) {
                    Text(tr("For")).font(.caption).foregroundStyle(tones.onSurfaceVariant)
                    Picker(tr("For"), selection: $minutes) {
                        ForEach(LoginAsks.choices, id: \.self) { Text(LoginAsks.duration($0)).tag($0) }
                    }
                    .labelsHidden()
                    .pickerStyle(.segmented)
                }
                Button { Task { await model.allowLoginAsk(ticked, minutes: minutes) } } label: {
                    Text(tr("Allow")).frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(cur.phase == .allowing)
                Button(tr("Decline")) { model.declineLoginAsk() }.frame(maxWidth: .infinity)
            }
        }
        .padding(24)
        #if os(macOS)
        .frame(width: 400)
        #else
        .fixedSize(horizontal: false, vertical: true)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        .frame(maxHeight: .infinity, alignment: .top)
        .presentationDetents([height > 0 ? .height(height) : .medium])
        #endif
    }

    /// The sheet wears its vault's colour, whatever is in front.
    private var colour: HomeColour { model.colour(ofAsk: ask.ask.mark) }
    private var tones: Palette.Tones { Palette.tones(colour) }

    /// The login list's most height; more scrolls.
    static let listMax: CGFloat = 300
    @State private var rowsHeight: CGFloat = 0
    #if !os(macOS)
    @State private var height: CGFloat = 0
    #endif

    /// As tall as its rows, up to [listMax]; past that it scrolls instead of growing the sheet.
    private func list(_ a: LoginAsks.Pending) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                ForEach(a.logins) { l in row(l, change: a.change) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { rowsHeight = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .frame(height: min(rowsHeight, Self.listMax))
    }

    private func row(_ l: LoginAsks.Login, change: Bool) -> some View {
        let on = ticked.contains(l.id)
        return Button {
            if on { ticked.remove(l.id) } else { ticked.insert(l.id) }
        } label: {
            HStack(alignment: .top, spacing: 10) {
                Image(systemName: on ? "checkmark.square.fill" : "square")
                    .font(.title3).foregroundStyle(on ? tones.primary : tones.onSurfaceVariant)
                VStack(alignment: .leading, spacing: 2) {
                    (Text(l.rowTitle).foregroundStyle(tones.onSurface)
                     + Text(l.rowDetail.isEmpty ? "" : " · \(l.rowDetail)").foregroundStyle(tones.onSurfaceVariant))
                        .font(.callout)
                }
                Spacer(minLength: 0)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.press)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// A bot asks for logins and the vault is locked: that one asks, and
/// nothing of who or what, as anyone holding the device sees this. Review
/// is one user check, and opens `LoginAskSheet`. Nothing it asks for in
/// quick access: Unlock in its place.
struct LockedLoginAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: AppModel.LockedAskShown

    var body: some View {
        let cur = model.lockedAsk?.id == ask.id ? model.lockedAsk! : ask
        let colour = model.colour(ofAsk: ask.ask.mark), t = Palette.tones(colour)
        VStack(spacing: 28) {
            VStack(spacing: 6) {
                AskFirstLine(model: model, colour: colour) {
                    Text(LoginAsks.lockedTitle).font(.title2.weight(.semibold)).foregroundStyle(t.primary)
                }
                Text(cur.needsUnlock ? LoginAsks.needsUnlock : LoginAsks.lockedLine)
                    .font(.callout).foregroundStyle(t.onSurfaceVariant)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .multilineTextAlignment(.center)
            VStack(spacing: 14) {
                Button {
                    if cur.needsUnlock { model.closeLockedAsk(); model.askUnlock() } else { Task { await model.reviewLoginAsk() } }
                } label: {
                    Text(cur.needsUnlock ? tr("Unlock") : tr("Review")).frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .keyboardShortcut(.defaultAction)
                .disabled(cur.checking)
                Button(tr("Not now")) { model.closeLockedAsk() }
                    .controlSize(.large)
                    .frame(maxWidth: .infinity)
                    .disabled(cur.checking)
            }
        }
        .padding(.horizontal, 32)
        .padding(.top, 36)
        .padding(.bottom, 28)
        #if os(macOS)
        .frame(width: 400)
        #else
        .presentationDetents([.medium])
        #endif
    }
}

/// A bot's page (only for a member that joined with vulti-agent): Logins,
/// Ask first or Always available, the logins always available under Ask
/// first, and the grants running, each with End access.
struct BotLoginsSection: View {
    @ObservedObject var model: AppModel
    let member: SharedMember

    var body: some View {
        let _ = model.loginGrants
        let grants = LoginAsks.shared.grants(member: member.id, mark: model.home.mark)
        let gets = Set(model.botLogins(member).map(\.id))
        let open = Set(member.openIds).intersection(gets).count
        Section {
            Picker(tr("Logins"), selection: Binding(get: { member.ask }, set: { model.setAskFirst(member, $0) })) {
                Text(tr("Ask first")).tag(true)
                Text(tr("Always available")).tag(false)
            }
            .pickerStyle(.segmented)
            if member.ask {
                NavigationLink { BotAlwaysList(model: model, memberId: member.id).vultiTheme() } label: {
                    SettingText(title: tr("Always available"), detail: open == 0 ? tr("None") : LoginAsks.logins(open))
                }
            }
            ForEach(grants) { g in
                NavigationLink { GrantLogins(model: model, grant: g).vultiTheme() } label: {
                    Text(LoginAsks.line(g))
                }
                Button(tr("End access")) { model.endLoginAccess(g) }.vultiLink()
            }
        } header: {
            Text(tr("Logins"))
        } footer: {
            Text(member.ask
                 ? tr("{0} sees which logins it may use and which passwords need changing, and asks you before it gets a password.", member.name)
                 : tr("{0} holds the passwords of the logins it gets.", member.name))
        }
    }

}

/// Under Ask first: the logins the bot gets, each with a switch; on, it
/// stays always available, for jobs that run with nobody to approve them.
struct BotAlwaysList: View {
    @ObservedObject var model: AppModel
    let memberId: String

    var body: some View {
        let m = model.sharedState.members.first { $0.id == memberId }
        let logins = m.map { model.botLogins($0) } ?? []
        Form { Group {
            Section {
                if logins.isEmpty { Text(tr("None yet")).foregroundStyle(.secondary) }
                ForEach(logins, id: \.id) { e in
                    Toggle(isOn: Binding(get: { m?.openIds.contains(e.id) ?? false },
                                         set: { on in if let m { model.setAlwaysAvailable(m, id: e.id, on) } })) {
                        SettingText(title: Sites.shown(e.host), detail: e.username)
                    }
                }
            } footer: {
                Text(tr("On: always available, for jobs that run with nobody to approve them."))
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(tr("Always available"))
    }
}

/// The logins of a grant running.
struct GrantLogins: View {
    @ObservedObject var model: AppModel
    let grant: LoginAsks.Grant

    var body: some View {
        let byId = Dictionary(model.contents.entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        Form { Group {
            Section {
                ForEach(grant.ids, id: \.self) { id in
                    if let e = byId[id] {
                        if let it = e.item, it.kind == LoginAsks.Login.secretKind {
                            SettingText(title: LoginAsks.keyName(it.title), detail: it.fields["type"].map(say) ?? tr("Secret key"))
                        } else {
                            SettingText(title: Sites.shown(e.host), detail: e.username)
                        }
                    }
                }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(LoginAsks.line(grant))
    }
}
