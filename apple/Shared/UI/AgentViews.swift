// The agent's access sheet and banner (Mac; docs/APP-UI.md "Agent access").
#if os(macOS)
import SwiftUI

/// "Let an agent change passwords?": which logins, for how long.
struct AgentAccessSheet: View {
    @ObservedObject var model: AppModel
    let ask: AgentAsk
    @State private var chosen: Set<String>
    @State private var minutes = 30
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
        VStack(spacing: 0) {
            VStack(spacing: 10) {
                Text("Let an agent change passwords?")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(Palette.onSurface)
                if !ask.reason.isEmpty {
                    Text("The agent says: “\(ask.reason)”")
                        .font(.callout)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .lineLimit(4)
                }
                Text("It can change the passwords of the logins you pick, through the Vulti extension. It never sees a password. Each new password waits as a pending save until the agent confirms the site took it.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal, 20)
            .padding(.top, 20)
            .padding(.bottom, 10)
            HStack(spacing: 12) {
                TextField("Filter", text: $filter).textFieldStyle(.roundedBorder)
                Button("At risk") { chosen = ask.suggested }.disabled(ask.suggested.isEmpty)
                Button("All") { chosen.formUnion(shown.map(\.id)) }
                Button("None") { chosen.subtract(shown.map(\.id)) }
            }
            .padding(.horizontal, 20)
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
                        .foregroundStyle(.secondary)
                    }
                }
                .toggleStyle(.checkbox)
            }
            .listStyle(.inset)
            HStack {
                Picker("For", selection: $minutes) {
                    Text("15 minutes").tag(15)
                    Text("30 minutes").tag(30)
                    Text("1 hour").tag(60)
                    Text("2 hours").tag(120)
                }
                .fixedSize()
                Spacer()
                Text("\(chosen.count) of \(ask.logins.count)").foregroundStyle(.secondary)
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 10)
            Primary("Allow") { model.answerAgent(AgentChoice(ids: chosen, minutes: minutes)) }
                .keyboardShortcut(.defaultAction)
                .disabled(chosen.isEmpty)
            Quiet("Cancel") { model.answerAgent(nil) }
                .keyboardShortcut(.cancelAction)
                .padding(.bottom, 12)
        }
        .background(Palette.surface)
        .frame(width: 460, height: 620)
    }

    static func flags(_ l: AgentLogin) -> [String] {
        (l.weak ? ["weak"] : []) + (l.reused ? ["reused"] : []) + (l.old ? ["\(l.ageDays) days old"] : [])
    }
}

/// Over the list while an agent may change passwords.
struct AgentBanner: View {
    @ObservedObject var model: AppModel
    let grant: AppModel.AgentGrantShown

    var body: some View {
        Section {
            HStack(spacing: 10) {
                Label("An agent may change \(grant.count) \(grant.count == 1 ? "password" : "passwords") until \(grant.until.formatted(date: .omitted, time: .shortened)).",
                      systemImage: "wand.and.stars")
                    .foregroundStyle(Palette.review)
                Spacer(minLength: 8)
                Button("End") { model.endAgent() }
            }
        }
    }
}
#endif
