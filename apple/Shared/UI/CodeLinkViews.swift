// A site's "set up two-factor" link or QR (otpauth://), sent to Vulti
// because it is picked under "Set Up Codes In": which login the code
// belongs to, or a new login with it. Logins that look like the code's
// issuer or account come first.
import SwiftUI

struct AddCodeSheet: View {
    @ObservedObject var model: AppModel
    let draft: CodeDraft
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    private var totp: Totp { draft.totp }
    private var logins: [Entry] { model.contents.entries.filter { $0.file == nil && $0.item == nil && !$0.deleted } }
    private var suggested: [Entry] { logins.filter { CodeMatch.likely($0, totp) } }
    private var others: [Entry] {
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        let ids = Set(suggested.map(\.id))
        return logins
            .filter { !ids.contains($0.id) }
            .filter { q.isEmpty || $0.host.lowercased().contains(q) || $0.username.lowercased().contains(q) }
            .sorted { $0.host < $1.host }
    }

    var body: some View {
        NavigationStack {
            Form { Group {
                Section {
                    if !totp.issuer.isEmpty { LabeledContent(tr("For"), value: totp.issuer) }
                    if !totp.account.isEmpty { LabeledContent(tr("Account"), value: totp.account) }
                } header: {
                    Text(tr("One-time code"))
                }
                if !suggested.isEmpty {
                    Section(tr("Suggested")) { ForEach(suggested, id: \.id, content: row) }
                }
                Section {
                    Button { newLogin() } label: { Label(tr("New login with this code"), systemImage: "plus") }
                        .vultiLink()
                }
                Section(tr("All logins")) {
                    TextField(tr("Search"), text: $query).plainEntry()
                    ForEach(others.prefix(200), id: \.id, content: row)
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(tr("Add code to"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { dismiss() }.vultiAction() }
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 480)
        #endif
    }

    private func row(_ e: Entry) -> some View {
        Button {
            model.addCode(totp, to: e)
            dismiss()
        } label: {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(e.host.isEmpty ? "—" : Sites.shown(e.host)).foregroundStyle(Palette.onSurface)
                    Text(e.username).font(.caption).foregroundStyle(.secondary)
                }
                Spacer(minLength: 8)
                if e.totp != nil {
                    Text(tr("Replaces its code")).font(.caption).foregroundStyle(Palette.review)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.press)
    }

    /// The normal + form, with the code and what the link says filled in.
    private func newLogin() {
        let t = totp
        let site = CodeMatch.site(t.issuer)
        dismiss()
        // After this sheet has gone: SwiftUI presents one sheet at a time.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
            model.draft = AddDraft(site: site, username: t.account, totp: t)
        }
    }
}

enum CodeMatch {
    /// Letters and digits only, lowercased: "Northbank Bank" -> "northbankbank".
    static func squash(_ s: String) -> String { String(s.lowercased().filter { $0.isLetter || $0.isNumber }) }

    /// The login looks like the code's: same site name as the issuer or,
    /// for a code with no issuer, the same account.
    static func likely(_ e: Entry, _ t: Totp) -> Bool {
        let issuer = squash(t.issuer)
        let name = squash(Sites.siteName(e.host) ?? e.host)
        let nameMatch = !issuer.isEmpty && !name.isEmpty && (issuer.contains(name) || name.contains(issuer))
        if nameMatch { return true }
        let account = t.account.lowercased()
        return issuer.isEmpty && !account.isEmpty && e.username.lowercased() == account
    }

    /// A starting site for a new login: the issuer as a bare name, to be
    /// corrected in the form.
    static func site(_ issuer: String) -> String {
        let s = issuer.lowercased().filter { !$0.isWhitespace }
        return s.contains(".") ? s : (s.isEmpty ? "" : Sites.fullSite(s))
    }
}
