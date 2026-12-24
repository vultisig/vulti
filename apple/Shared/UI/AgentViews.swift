// The agent's access sheet and banner (Mac; docs/APP-UI.md "Agent access").
#if os(macOS)
import SwiftUI

/// "Let an agent work on your logins?": which logins, for how long.
struct AgentAccessSheet: View {
    @ObservedObject var model: AppModel
    let ask: AgentAsk
    @State private var chosen: Set<String>
    /// The time picked last time (a week, usually, for a long cleanup).
    @AppStorage("agentGrantMinutes") private var minutes = 60
    @State private var filter = ""

    init(model: AppModel, ask: AgentAsk) {
        self.model = model
        self.ask = ask
        _chosen = State(initialValue: ask.suggested)
    }

    private var shown: [AgentLogin] {
        let f = filter.trimmingCharacters(in: .whitespaces).lowercased()
        return f.isEmpty ? ask.logins : ask.logins.filter { $0.site.lowercased().contains(f) || $0.username.lowercased().contains(f) }
    }

    /// One margin for every part of the sheet, so the text, the filter row,
    /// the list and the footer all line up.
    private static let margin: CGFloat = 24

    var body: some View {
        VStack(spacing: 14) {
            VStack(spacing: 10) {
                Text(tr("Let an agent work on your logins?"))
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(Palette.onSurface)
                if !ask.reason.isEmpty {
                    Text("“\(ask.reason)”")
                        .font(.callout)
                        .foregroundStyle(Palette.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                        .lineLimit(4)
                }
                Text(tr("It can sign in, change passwords, and edit labels, notes and 2FA on the logins you tick. It never gets a password, but it can see one filled on a page."))
                    .font(.caption)
                    .foregroundStyle(Palette.onSurfaceVariant)
                    .multilineTextAlignment(.center)
            }
            .padding(.top, 24)
            HStack(spacing: 8) {
                TextField(tr("Filter"), text: $filter).textFieldStyle(.roundedBorder)
                Button(tr("At risk")) { chosen = ask.suggested }.disabled(ask.suggested.isEmpty)
                Button(tr("All")) { chosen.formUnion(shown.map(\.id)) }
                Button(tr("None")) { chosen.subtract(shown.map(\.id)) }
            }
            // The logins in a rounded card inside the margins, not a grey band edge to edge.
            List(shown, id: \.id) { login in
                Toggle(isOn: Binding(get: { chosen.contains(login.id) },
                                     set: { if $0 { chosen.insert(login.id) } else { chosen.remove(login.id) } })) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(login.site).foregroundStyle(Palette.onSurface)
                        HStack(spacing: 6) {
                            if !login.username.isEmpty { Text(login.username) }
                            ForEach(Self.flags(login), id: \.self) { Text($0).foregroundStyle(Palette.review) }
                        }
                        .font(.caption)
                        .foregroundStyle(Palette.onSurfaceVariant)
                    }
                    .padding(.leading, 4)
                }
                .toggleStyle(.checkbox)
                .padding(.vertical, 3)
                .listRowSeparatorTint(Palette.outlineVariant.opacity(0.5))
                .listRowBackground(Color.clear)
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
            .background(Palette.surfaceContainer, in: RoundedRectangle(cornerRadius: 12))
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Palette.outlineVariant.opacity(0.6)))
            HStack {
                Picker(tr("For"), selection: $minutes) {
                    Text(tr("1 hour")).tag(60)
                    Text(tr("1 day")).tag(1440)
                    Text(tr("1 week")).tag(10080)
                }
                .fixedSize()
                Spacer()
                Text(tr("{0} of {1}", chosen.count, ask.logins.count)).foregroundStyle(Palette.onSurfaceVariant)
            }
            VStack(spacing: 4) {
                Primary(tr("Allow")) { model.answerAgent(AgentChoice(ids: chosen, minutes: minutes)) }
                    .keyboardShortcut(.defaultAction)
                    .disabled(chosen.isEmpty)
                Quiet(tr("Cancel")) { model.answerAgent(nil) }
                    .keyboardShortcut(.cancelAction)
            }
            .padding(.bottom, 16)
        }
        .padding(.horizontal, Self.margin)
        .background(Palette.surface)
        .frame(width: 480, height: 640)
    }

    static func flags(_ l: AgentLogin) -> [String] {
        (l.weak ? [tr("weak")] : []) + (l.reused ? [tr("reused")] : []) + (l.old ? [trn(l.ageDays, "{0} days old")] : [])
    }
}

/// Over the list while an agent may change passwords.
struct AgentBanner: View {
    @ObservedObject var model: AppModel
    let grant: AppModel.AgentGrantShown

    var body: some View {
        Section {
            HStack(spacing: 10) {
                Label(trn(grant.count, "An agent may change {0} passwords until {1}.", grant.until.formatted(date: .omitted, time: .shortened)),
                      systemImage: "wand.and.stars")
                    .foregroundStyle(Palette.review)
                Spacer(minLength: 8)
                Button(tr("End")) { model.endAgent() }
            }
        }
    }
}
#endif
