// Import passwords from a CSV export (Apple Passwords and others) or from
// another app over credential exchange: what will be added, then, for a
// CSV, a reminder to get rid of the plain-text file.
import SwiftUI

struct ImportSheet: View {
    @ObservedObject var model: AppModel
    let draft: ImportDraft
    @Environment(\.dismiss) private var dismiss
    @State private var saving = false
    /// How many were saved, once Import is done.
    @State private var imported: Int?
    @State private var fileGone = false

    private var plan: ImportPlan { draft.plan }

    private static func logins(_ n: Int) -> String { trn(n, "{0} logins") }

    var body: some View {
        NavigationStack {
            Form { Group {
                if let imported {
                    Section {
                        Label(trn(imported, "Imported {0} logins"), systemImage: "checkmark.circle.fill")
                            .foregroundStyle(.green)
                    }
                    if let file = draft.file { trashSection(file) }
                } else {
                    Section {
                        LabeledContent(tr("New"), value: Self.logins(plan.count))
                        if plan.duplicates > 0 { LabeledContent(tr("Already in Vulti"), value: "\(plan.duplicates)") }
                        if plan.other > 0 { LabeledContent(tr("Already in Vulti, with other notes or codes"), value: "\(plan.other)") }
                        if plan.repeated > 0 { LabeledContent(tr("Repeated in the file"), value: "\(plan.repeated)") }
                        if plan.added > 0 { LabeledContent(tr("Notes or codes added from repeated rows"), value: "\(plan.added)") }
                        if plan.unusable > 0 { LabeledContent(tr("Empty rows skipped"), value: "\(plan.unusable)") }
                        if plan.unsupported > 0 { LabeledContent(tr("Passkeys and other items skipped"), value: "\(plan.unsupported)") }
                    } header: {
                        Text(draft.file == nil ? tr("From {0}", draft.source) : draft.source)
                    } footer: {
                        if plan.noPasswords { Text(tr("No row of this file has a password. If it should have them, export it again.")).foregroundStyle(.red) }
                    }
                    if plan.count > 0 {
                        Section(tr("To import")) {
                            ForEach(Array(plan.listed.enumerated()), id: \.offset) { _, e in
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(e.host.isEmpty ? tr("Note") : e.host)
                                    if !e.username.isEmpty {
                                        Text(e.username).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                            if plan.count > plan.listed.count {
                                Text(tr("and {0} more", plan.count - plan.listed.count)).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(tr("Import passwords"))
            .toolbar {
                if imported != nil {
                    ToolbarItem(placement: .confirmationAction) { Button(tr("Done")) { dismiss() }.vultiAction() }
                } else {
                    ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { dismiss() }.vultiAction() }
                    ToolbarItem(placement: .confirmationAction) {
                        Button(tr("Import"), action: runImport).disabled(plan.count == 0 || saving).vultiAction()
                    }
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 420)
        #endif
        .interactiveDismissDisabled(saving)
    }

    private func trashSection(_ file: URL) -> some View {
        Section {
            if fileGone {
                Label(trashedText, systemImage: "trash").foregroundStyle(.secondary)
            } else {
                Button(trashButton, role: .destructive) { fileGone = model.discardImportFile(file) }
            }
        } footer: {
            Text(tr("{0} holds every password in plain text.", file.lastPathComponent) + " "
                 + (fileGone ? tr("Empty the Trash too.") : tr("Delete it now that the logins are in Vulti.")))
        }
    }

    #if os(macOS)
    private let trashButton = tr("Move CSV to Trash")
    private let trashedText = tr("Moved to the Trash")
    #else
    private let trashButton = tr("Delete CSV")
    private let trashedText = tr("Deleted")
    #endif

    private func runImport() {
        saving = true
        Task {
            imported = await model.importEntries(draft)
            saving = false
        }
    }
}

// MARK: importing one-time codes (Google Authenticator, Aegis, 2FAS, ...)

/// Import one-time codes: scan Google Authenticator transfer QR codes
/// (several in a row) or choose an authenticator app's export file, then
/// place each code on a login. A picture is a "key", a QR is a "code".
struct CodeImportSheet: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var scanning = false
    @State private var choosingFile = false
    @State private var choice: [Int: String] = [:]
    @State private var saving = false
    @State private var saved: Int?

    private var state: AppModel.CodeImportState? { model.codeImport }
    private var reviewing: Bool { (state?.codes.isEmpty == false) || (state?.skipped.isEmpty == false) }

    var body: some View {
        NavigationStack {
            Group {
                if let saved {
                    doneView(saved)
                } else if reviewing, let state {
                    review(state)
                } else {
                    chooser
                }
            }
            .navigationTitle(tr("Import codes"))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(saved == nil ? tr("Cancel") : tr("Done")) { finish() }.vultiAction()
                }
                if saved == nil, reviewing {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(tr("Import"), action: runImport).disabled(saving || (state?.codes.isEmpty ?? true)).vultiAction()
                    }
                }
            }
        }
        #if os(iOS)
        .fullScreenCover(isPresented: $scanning) { CodeScanSheet(model: model) }
        #else
        .sheet(isPresented: $scanning) { CodeScanSheet(model: model).vultiTheme() }
        .frame(minWidth: 460, minHeight: 480)
        #endif
        .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.json, .plainText, .text, .data]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let data = try? Data(contentsOf: url) {
                model.importCodeFile(data, source: url.lastPathComponent)
            }
        }
    }

    private var chooser: some View {
        Form { Group {
            Section {
                Button { scanning = true } label: { Label(tr("Scan codes"), systemImage: "qrcode.viewfinder") }.vultiLink()
                Button { choosingFile = true } label: { Label(tr("Choose an export file"), systemImage: "doc") }.vultiLink()
            } footer: {
                Text(tr("Scan Google Authenticator's export codes (its Transfer accounts screen), one after another. Or choose an Aegis or 2FAS export, or a text file of otpauth:// links. An encrypted backup can't be read — export again without a password."))
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList().formStyle(.grouped)
    }

    private func review(_ state: AppModel.CodeImportState) -> some View {
        let plan = model.codePlacements()
        return Form { Group {
            if state.codes.isEmpty {
                Section { Text(tr("No time-based codes were found.")) }
            }
            ForEach(Array(state.codes.enumerated()), id: \.offset) { i, code in
                Section {
                    LabeledContent(code.issuer.isEmpty ? tr("Code") : code.issuer,
                                   value: code.account.isEmpty ? "" : code.account)
                    destination(i, code, plan)
                }
            }
            if !state.skipped.isEmpty {
                Section(tr("Not imported")) {
                    ForEach(Array(state.skipped.enumerated()), id: \.offset) { _, s in
                        VStack(alignment: .leading, spacing: 2) {
                            Text([s.issuer, s.account].filter { !$0.isEmpty }.joined(separator: " · "))
                            Text(Self.skipReason(s.reason)).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList().formStyle(.grouped)
    }

    /// Where one code will go: fixed for a match or a new login, a picker
    /// when more than one login fits or the user must choose.
    @ViewBuilder private func destination(_ i: Int, _ code: Totp, _ plan: [CodePlacement]) -> some View {
        switch (plan.indices.contains(i) ? plan[i] : .newLogin(site: "")) {
        case .alreadyThere:
            LabeledContent(tr("Already in Vulti"), value: "")
        case .attach(let id):
            LabeledContent(tr("Add to"), value: loginName(id))
        case .newLogin:
            LabeledContent(tr("New login"), value: CodeImport.site(code.issuer))
        case .place:
            let offered = CodeImport.offered(model.contents.entries, plan, choice: choice, i)
            // As Import has it: a new login until the user picks.
            Picker(tr("Add to"), selection: Binding(get: { choice[i].flatMap { offered.contains($0) ? $0 : nil } ?? "" },
                                                set: { choice[i] = $0 })) {
                ForEach(offered, id: \.self) { Text(loginName($0)).tag($0) }
                Text(tr("New login")).tag("")
            }
        }
    }

    private func loginName(_ id: String) -> String {
        guard let e = model.contents.entries.first(where: { $0.id == id }) else { return "" }
        let host = e.host.isEmpty ? "—" : Sites.shown(e.host)
        return e.username.isEmpty ? host : "\(host) · \(e.username)"
    }

    private func doneView(_ n: Int) -> some View {
        Form {
            Section {
                Label(trn(n, "Imported {0} codes"), systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.green)
            }.listRowBackground(Palette.surfaceContainerHigh)
        }.vultiList().formStyle(.grouped)
    }

    private static func skipReason(_ r: CodeSkipReason) -> String {
        switch r {
        case .counter: return tr("A counter-based (HOTP) code — set it up by hand.")
        case .otherKind: return tr("Steam or another kind Vulti can't make codes for.")
        case .unreadable: return tr("Its secret or settings couldn't be read.")
        }
    }

    private func runImport() {
        saving = true
        Task {
            saved = await model.applyCodeImport(choice: choice)
            saving = false
        }
    }

    private func finish() {
        model.codeImport = nil
        dismiss()
    }
}

/// The camera (and, on the Mac, a picture) for scanning Google
/// Authenticator transfer codes one after another; a running count shows
/// how many have been read.
struct CodeScanSheet: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var error: String?
    #if os(macOS)
    @State private var choosing = false
    #endif

    private var count: Int { model.codeImport?.codes.count ?? 0 }
    private var waiting: Bool { model.codeImport?.batchIncomplete ?? false }
    private var status: String {
        if count == 0 { return tr("Point at a code") }
        return waiting ? tr("{0} so far — scan the next code", count) : tr("{0} read", count)
    }

    private func took(_ text: String) { error = model.addImportCode(text) }

    var body: some View {
        #if os(iOS)
        ZStack(alignment: .bottom) {
            QRScanner(onCode: took).ignoresSafeArea()
            VStack(spacing: 16) {
                Text(error ?? status)
                    .font(.callout.weight(.medium))
                    .foregroundStyle(error == nil ? .primary : Color.red)
                    .padding(.horizontal, 14).padding(.vertical, 8)
                    .background(.ultraThinMaterial, in: Capsule())
                HStack(spacing: 8) {
                    GalleryButton(onCode: took)
                    Button(tr("Done")) { dismiss() }.buttonStyle(SecondaryStyle(filled: true))
                    Color.clear.frame(width: 56, height: 56)
                }
            }
            .padding(.bottom, 40)
        }
        #else
        VStack(spacing: 20) {
            Text(tr("Hold a Google Authenticator export code up to the camera")).font(.headline)
            Text(error ?? status).foregroundStyle(error == nil ? .secondary : Color.red)
            QRScanner(onCode: took)
                .frame(width: 420, height: 315)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            HStack(spacing: 12) {
                Button { choosing = true } label: { Label(tr("Choose a picture"), systemImage: "photo") }
                Button(tr("Done")) { dismiss() }.buttonStyle(SecondaryStyle())
            }
        }
        .padding(32)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let code = (try? Data(contentsOf: url)).flatMap(AppModel.qrText) { took(code) }
            else { error = tr("No code in that picture.") }
        }
        #endif
    }
}
