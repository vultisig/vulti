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

    var body: some View {
        // The look of a RequestSheet, taller: its list may be the whole vault.
        let colour = model.homeColour
        VStack(spacing: 20) {
            RequestHeader(colour: colour, title: tr("Let an agent work on your logins?"),
                          notes: (ask.reason.isEmpty ? [] : ["“\(ask.reason)”"])
                              + [tr("It can sign in, change passwords, and edit labels, notes and 2FA on the logins you tick. It never gets a password, but it can see one filled on a page.")])
            VStack(spacing: 10) {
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
                        VStack(alignment: .leading, spacing: 3) {
                            Text(login.site).font(.body.weight(.semibold)).foregroundStyle(Palette.onSurface)
                            HStack(spacing: 6) {
                                if !login.username.isEmpty { Text(login.username) }
                                ForEach(Self.flags(login), id: \.self) { Text($0).foregroundStyle(Palette.review) }
                            }
                            .font(.callout)
                            .foregroundStyle(Palette.onSurfaceVariant)
                        }
                        .padding(.leading, 4)
                    }
                    .toggleStyle(.checkbox)
                    .padding(.vertical, 4)
                    .listRowSeparatorTint(Palette.outlineVariant.opacity(0.5))
                    .listRowBackground(Color.clear)
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                .background(Palette.surfaceContainerHigh)
                .clipShape(RoundedRectangle(cornerRadius: 16))
                Text(tr("{0} of {1}", chosen.count, ask.logins.count)).font(.callout).foregroundStyle(Palette.onSurfaceVariant)
            }
            RequestTimes(colour: colour, choices: [60, 1440, 10080], minutes: $minutes) {
                $0 == 60 ? tr("1 hour") : $0 == 1440 ? tr("1 day") : tr("1 week")
            }
            VStack(spacing: 8) {
                RequestMain(tr("Allow"), colour: colour) { model.answerAgent(AgentChoice(ids: chosen, minutes: minutes)) }
                    .keyboardShortcut(.defaultAction)
                    .disabled(chosen.isEmpty)
                RequestQuiet(tr("Decline"), colour: colour) { model.answerAgent(nil) }
                    .keyboardShortcut(.cancelAction)
            }
        }
        .padding(.horizontal, 32)
        .padding(.top, 36)
        .padding(.bottom, 20)
        .background(Palette.surface)
        .frame(width: 480, height: 700)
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
