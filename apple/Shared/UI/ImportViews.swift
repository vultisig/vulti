// Import passwords from a CSV export (Apple Passwords and others): what
// will be added, then a reminder to get rid of the plain-text file.
import SwiftUI

struct ImportSheet: View {
    @ObservedObject var model: AppModel
    let draft: ImportDraft
    @Environment(\.dismiss) private var dismiss
    @State private var saving = false
    @State private var imported = false
    @State private var fileGone = false

    private var plan: ImportPlan { draft.plan }

    private static func logins(_ n: Int) -> String { n == 1 ? "1 login" : "\(n) logins" }

    var body: some View {
        NavigationStack {
            Form {
                if imported {
                    Section {
                        Label("Imported \(Self.logins(plan.entries.count))", systemImage: "checkmark.circle.fill")
                            .foregroundStyle(.green)
                    }
                    Section {
                        if fileGone {
                            Label(trashedText, systemImage: "trash").foregroundStyle(.secondary)
                        } else {
                            Button(trashButton, role: .destructive) { fileGone = model.discardImportFile(draft.file) }
                        }
                    } footer: {
                        Text("\(draft.file.lastPathComponent) holds every password in plain text. "
                             + (fileGone ? "Empty the Trash too." : "Delete it now that the logins are in Vulti."))
                    }
                } else {
                    Section {
                        LabeledContent("New", value: Self.logins(plan.entries.count))
                        if plan.duplicates > 0 { LabeledContent("Already in Vulti", value: "\(plan.duplicates)") }
                        if plan.unusable > 0 { LabeledContent("Empty rows skipped", value: "\(plan.unusable)") }
                    } header: {
                        Text(draft.file.lastPathComponent)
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
            }
            .formStyle(.grouped)
            .navigationTitle("Import passwords")
            .toolbar {
                if imported {
                    ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
                } else {
                    ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Import", action: runImport).disabled(plan.entries.isEmpty || saving)
                    }
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 420)
        #endif
        .interactiveDismissDisabled(saving)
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
