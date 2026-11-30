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

    private static func logins(_ n: Int) -> String { n == 1 ? "1 login" : "\(n) logins" }

    var body: some View {
        NavigationStack {
            Form { Group {
                if let imported {
                    Section {
                        Label("Imported \(Self.logins(imported))", systemImage: "checkmark.circle.fill")
                            .foregroundStyle(.green)
                    }
                    if let file = draft.file { trashSection(file) }
                } else {
                    Section {
                        LabeledContent("New", value: Self.logins(plan.entries.count))
                        if plan.duplicates > 0 { LabeledContent("Already in Vulti", value: "\(plan.duplicates)") }
                        if plan.repeated > 0 { LabeledContent("Repeated in the file", value: "\(plan.repeated)") }
                        if plan.unusable > 0 { LabeledContent("Empty rows skipped", value: "\(plan.unusable)") }
                        if plan.unsupported > 0 { LabeledContent("Passkeys and other items skipped", value: "\(plan.unsupported)") }
                    } header: {
                        Text(draft.file == nil ? "From \(draft.source)" : draft.source)
                    }
                    if !plan.entries.isEmpty {
                        Section("To import") {
                            ForEach(plan.entries.prefix(200), id: \.id) { e in
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(e.host.isEmpty ? "Note" : e.host)
                                    if !e.username.isEmpty {
                                        Text(e.username).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                            if plan.entries.count > 200 {
                                Text("and \(plan.entries.count - 200) more").foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle("Import passwords")
            .toolbar {
                if imported != nil {
                    ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.vultiAction() }
                } else {
                    ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.vultiAction() }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Import", action: runImport).disabled(plan.entries.isEmpty || saving).vultiAction()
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
            Text("\(file.lastPathComponent) holds every password in plain text. "
                 + (fileGone ? "Empty the Trash too." : "Delete it now that the logins are in Vulti."))
        }
    }

    #if os(macOS)
    private let trashButton = "Move CSV to Trash"
    private let trashedText = "Moved to the Trash"
    #else
    private let trashButton = "Delete CSV"
    private let trashedText = "Deleted"
    #endif

    private func runImport() {
        saving = true
        Task {
            imported = await model.importEntries(draft)
            saving = false
        }
    }
}
