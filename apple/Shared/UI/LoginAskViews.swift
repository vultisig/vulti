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
        // The reason is the bot's own words, never Vulti's.
        RequestSheet(model: model, colour: colour, title: LoginAsks.title(a),
                     notes: a.reason.isEmpty ? [] : ["\u{201C}\(a.reason)\u{201D}"]) {
            VStack(spacing: 10) {
                list(a)
                if let codes = LoginAsks.codesLine(a, ticked: ticked) {
                    Text(codes).font(.callout).foregroundStyle(tones.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if let more = LoginAsks.needUnlockLine(cur.needUnlock) {
                    Text(more).font(.callout).foregroundStyle(tones.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            RequestTimes(colour: colour, choices: LoginAsks.choices, minutes: $minutes, name: LoginAsks.duration)
        } buttons: {
            RequestMain(tr("Allow"), colour: colour) { Task { await model.allowLoginAsk(ticked, minutes: minutes) } }
                .disabled(cur.phase == .allowing)
            RequestQuiet(tr("Decline"), colour: colour) { model.declineLoginAsk() }
        }
    }

    /// The sheet wears its vault's colour, whatever is in front.
    private var colour: HomeColour { model.colour(ofAsk: ask.ask.mark) }
    private var tones: Palette.Tones { Palette.tones(colour) }

    /// Every login is in sight before Allow. On a phone the list is whole and the
    /// sheet scrolls, so Allow comes after the last row. On the Mac more than five
    /// scroll in their card, cut in the middle of a row so it shows there are more.
    private func list(_ a: LoginAsks.Pending) -> some View {
        #if os(macOS)
        ScrollView {
            rows(a).onGeometryChange(for: CGFloat.self) { $0.size.height } action: { rowsHeight = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .scrollIndicatorsFlash(onAppear: true)
        .frame(height: a.logins.count > 5 ? rowsHeight / CGFloat(a.logins.count) * 5.7 : rowsHeight)
        .background(tones.surfaceContainerHigh)
        .clipShape(RoundedRectangle(cornerRadius: 16))
        #else
        rows(a)
            .background(tones.surfaceContainerHigh)
            .clipShape(RoundedRectangle(cornerRadius: 16))
        #endif
    }
    #if os(macOS)
    @State private var rowsHeight: CGFloat = 0
    #endif

    private func rows(_ a: LoginAsks.Pending) -> some View {
        VStack(spacing: 0) {
            ForEach(a.logins) { l in
                if l.id != a.logins.first?.id { Divider().overlay(tones.outlineVariant).padding(.horizontal, 16) }
                // One login has nothing to choose: Allow or Decline is the answer.
                if a.logins.count > 1 { tickRow(l) } else { rowText(l, centred: true).padding(.horizontal, 16).padding(.vertical, 12) }
            }
        }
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
    private func rowText(_ l: LoginAsks.Login, centred: Bool = false) -> some View {
        VStack(alignment: centred ? .center : .leading, spacing: 3) {
            ExactText(l.rowTitle.isEmpty ? "\u{2014}" : l.rowTitle).font(.body.weight(.semibold)).foregroundStyle(tones.onSurface)
            if !l.rowDetail.isEmpty { ExactText(l.rowDetail).font(.callout).foregroundStyle(tones.onSurfaceVariant) }
        }
        .multilineTextAlignment(centred ? .center : .leading)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: centred ? .center : .leading)
        .accessibilityElement(children: .combine)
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
        let colour = model.colour(ofAsk: ask.ask.mark)
        RequestSheet(model: model, colour: colour, title: LoginAsks.lockedTitle,
                     notes: [cur.needsUnlock ? LoginAsks.needsUnlock : LoginAsks.lockedLine]) {
        } buttons: {
            RequestMain(cur.needsUnlock ? tr("Unlock") : tr("Review"), colour: colour) {
                if cur.needsUnlock { model.closeLockedAsk(); model.askUnlock() } else { Task { await model.reviewLoginAsk() } }
            }
            .disabled(cur.checking)
            RequestQuiet(tr("Not now"), colour: colour) { model.closeLockedAsk() }
                .disabled(cur.checking)
        }
    }
}

/// Both sheets of a bot's ask, apart from `RootView`'s own: one more there
/// and the compiler can't type-check its body in reasonable time.
struct LoginAskSheets: ViewModifier {
    @ObservedObject var model: AppModel
    /// No code ask is open: those go first.
    private var free: Bool { model.codeAsk == nil && model.memberAsk == nil }

    func body(content: Content) -> some View {
        content
            // A bot asks for logins (SPEC.md 6.33), on the locked home: that one asks, and no more, until Review.
            .sheet(item: Binding(get: { free ? model.lockedAskShown : nil },
                                 set: { if $0 == nil, model.lockedAskShown != nil { model.closeLockedAsk() } })) { ask in
                LockedLoginAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofAsk: ask.ask.mark))
            }
            // The ask itself: on an unlocked device, or reviewed on a locked one; after the code asks.
            .sheet(item: Binding(get: { free ? model.loginAsk : nil },
                                 set: { if $0 == nil, model.loginAsk != nil { model.closeLoginAsk() } })) { ask in
                LoginAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofAsk: ask.ask.mark))
            }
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
                 ? tr("{0} sees its logins, and asks before it gets a password.", member.name)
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
                Text(tr("For jobs that run with nobody to approve them."))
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
