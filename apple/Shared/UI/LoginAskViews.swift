// Ask first on the owner's screens (docs/APP-UI.md "Sharing"; SPEC.md
// 6.33): a bot asking for logins, and a bot's Logins choice on its page.
import SwiftUI

/// "<name> wants 3 logins" / "<name> wants to change 3 passwords", shown
/// like a member's ask for a code, on an unlocked owner device.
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
        VStack(alignment: .leading, spacing: 20) {
            HStack(alignment: .top, spacing: 12) {
                if model.twoHomes { VultiMark(colour: colour).frame(width: 24, height: 24) }
                VStack(alignment: .leading, spacing: 6) {
                    Text(LoginAsks.title(a)).font(.title2.weight(.semibold)).foregroundStyle(tones.onSurface)
                    if !a.reason.isEmpty {
                        // The bot's own words, never Vulti's.
                        Text("\u{201C}\(a.reason)\u{201D}").font(.body).foregroundStyle(tones.onSurfaceVariant)
                    }
                }
                .fixedSize(horizontal: false, vertical: true)
            }
            VStack(alignment: .leading, spacing: 10) {
                list(a)
                if let codes = LoginAsks.codesLine(a, ticked: ticked) {
                    Text(codes).font(.callout).foregroundStyle(tones.onSurfaceVariant)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            VStack(alignment: .leading, spacing: 8) {
                Text(tr("For")).font(.callout).foregroundStyle(tones.onSurfaceVariant)
                duration
            }
            VStack(spacing: 8) {
                Button { Task { await model.allowLoginAsk(ticked, minutes: minutes) } } label: {
                    Text(tr("Allow")).fontWeight(.semibold).frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(cur.phase == .allowing)
                Button { model.declineLoginAsk() } label: {
                    Text(tr("Decline")).font(.body.weight(.medium)).foregroundStyle(tones.primary)
                        .frame(maxWidth: .infinity, minHeight: Self.declineHeight)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.press)
            }
        }
        .padding(.horizontal, 24)
        .padding(.top, 28)
        .padding(.bottom, 16)
        #if os(macOS)
        .frame(width: 400)
        #else
        .fixedSize(horizontal: false, vertical: true)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        .frame(maxHeight: .infinity, alignment: .top)
        .presentationDetents([height > 0 ? .height(height) : .medium])
        #endif
    }

    #if os(macOS)
    private static let declineHeight: CGFloat = 32
    #else
    private static let declineHeight: CGFloat = 44
    #endif

    /// 1 day / 1 week / 1 month / 1 year, as wide as the sheet's other parts.
    /// The Mac's own segmented picker is only as wide as its words.
    @ViewBuilder private var duration: some View {
        #if os(macOS)
        HStack(spacing: 0) {
            ForEach(LoginAsks.choices, id: \.self) { m in
                let on = minutes == m
                Button { minutes = m } label: {
                    Text(LoginAsks.duration(m)).font(.body.weight(on ? .semibold : .regular))
                        .lineLimit(1).minimumScaleFactor(0.65)
                        .padding(.horizontal, 6)
                        .frame(maxWidth: .infinity, minHeight: 28)
                        .foregroundStyle(on ? tones.onPrimary : tones.onSurface)
                        .background(on ? tones.primary : .clear, in: RoundedRectangle(cornerRadius: 7))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.press)
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(3)
        .background(tones.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 10))
        .accessibilityElement(children: .contain)
        .accessibilityLabel(tr("For"))
        #else
        Picker(tr("For"), selection: $minutes) {
            ForEach(LoginAsks.choices, id: \.self) { Text(LoginAsks.duration($0)).tag($0) }
        }
        .labelsHidden()
        .pickerStyle(.segmented)
        #endif
    }

    /// The sheet wears its vault's colour, whatever is in front.
    private var colour: HomeColour { model.colour(ofAsk: ask.ask.mark) }
    private var tones: Palette.Tones { Palette.tones(colour) }

    /// The login list's most height; more scrolls.
    static let listMax: CGFloat = 260
    @State private var rowsHeight: CGFloat = 0
    #if !os(macOS)
    @State private var height: CGFloat = 0
    #endif

    /// A card as tall as its rows, up to [listMax]; past that it scrolls instead of growing the sheet.
    private func list(_ a: LoginAsks.Pending) -> some View {
        ScrollView {
            VStack(spacing: 0) {
                ForEach(a.logins) { l in
                    if l.id != a.logins.first?.id { Divider().overlay(tones.outlineVariant).padding(.horizontal, 16) }
                    // One login has nothing to choose: Allow or Decline is the answer.
                    if a.logins.count > 1 { tickRow(l) } else { rowText(l).padding(.horizontal, 16).padding(.vertical, 12) }
                }
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { rowsHeight = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .frame(height: min(rowsHeight, Self.listMax))
        .background(tones.surfaceContainerHigh)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    private func tickRow(_ l: LoginAsks.Login) -> some View {
        let on = ticked.contains(l.id)
        return Button {
            if on { ticked.remove(l.id) } else { ticked.insert(l.id) }
        } label: {
            HStack(spacing: 14) {
                Image(systemName: on ? "checkmark.square.fill" : "square")
                    .font(.title2).foregroundStyle(on ? tones.primary : tones.onSurfaceVariant)
                rowText(l)
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.press)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// The site, whole (it wraps, never cut), and the username under it.
    private func rowText(_ l: LoginAsks.Login) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(l.rowTitle.isEmpty ? "\u{2014}" : l.rowTitle).font(.body.weight(.semibold)).foregroundStyle(tones.onSurface)
            if !l.rowDetail.isEmpty { Text(l.rowDetail).font(.callout).foregroundStyle(tones.onSurfaceVariant) }
        }
        .multilineTextAlignment(.leading)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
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
                        SettingText(title: Sites.withoutWww(e.host), detail: e.username)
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
                            SettingText(title: Sites.withoutWww(e.host), detail: e.username)
                        }
                    }
                }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(LoginAsks.line(grant))
    }
}
