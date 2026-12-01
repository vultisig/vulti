// Files in the unlocked vault (docs/APP-UI.md "Files"): the add / edit
// form and the detail with Open (Quick Look), Export, Edit and Delete.
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

/// Add: Label (prefilled), the file's name and size, Notes, Save. Also
/// for one file dropped on the locked app, saved into the inbox.
/// Edit: Label and Notes only.
struct FileForm: View {
    @ObservedObject var model: AppModel
    let draft: FileDraft?
    let editing: Entry?
    /// Called with the new entry's id after an add.
    var saved: (String) -> Void = { _ in }
    /// The app is locked: Save is a locked save into the inbox.
    var locked = false
    @Environment(\.dismiss) private var dismiss
    @State private var label = ""
    @State private var notes = ""
    @State private var saving = false

    private var name: String { draft?.name ?? editing?.file?.name ?? "" }
    private var size: UInt64 { draft.map { UInt64($0.data.count) } ?? editing?.file?.size ?? 0 }

    var body: some View {
        NavigationStack {
            Form { Group {
                TextField("Label", text: $label)
                Section {
                    LabeledContent("File", value: name)
                    LabeledContent("Size", value: EntryList.fileSize(size))
                }
                Section {
                    TextField("Notes", text: $notes, axis: .vertical).lineLimit(3...6)
                } footer: {
                    // Dropped on the locked app: it waits in the inbox.
                    if locked { Text("Joins the vault at next unlock") }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { close() }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save)
                        .disabled(saving || label.trimmingCharacters(in: .whitespaces).isEmpty)
                        .vultiAction()
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 300)
        #endif
        .onAppear {
            if let e = editing, let f = e.file {
                label = f.label
                notes = e.notes
            } else if let d = draft {
                label = VaultFiles.defaultLabel(d.name)
            }
        }
    }

    private func close() {
        if draft != nil { model.fileDraft = nil }
        dismiss()
    }

    private func save() {
        if let e = editing {
            model.save(VaultFiles.edited(e, label: label, notes: notes))
            dismiss()
            return
        }
        guard let d = draft else { return }
        saving = true
        Task {
            let id = await model.addFile(d, label: label, notes: notes)
            saving = false
            if let id {
                close()
                saved(id)
            }
        }
    }
}

struct FileDetail: View {
    @ObservedObject var model: AppModel
    let entry: Entry
    let file: FileRef
    @Binding var path: [String]
    @State private var editing = false
    @State private var confirmDelete = false
    @State private var previewURL: URL?
    @State private var exported: ExportedFile?
    @State private var exporting = false
    @State private var busy = false
    @State private var noPreview = false

    private var here: Bool { model.isHere(entry) }

    var body: some View {
        Form { Group {
            Section {
                if Photos.isImage(file) && here { PhotoImage(model: model, entry: entry) }
                Text(file.label).font(.headline)
                LabeledContent("File", value: file.name)
                LabeledContent("Size", value: EntryList.fileSize(file.size))
            }
            if !entry.notes.isEmpty {
                Section { Text(entry.notes).textSelection(.enabled) }
            }
            if entry.createdAt > 0 {
                Section {
                    Text("Added \(Date(timeIntervalSince1970: TimeInterval(entry.createdAt)).formatted(date: .abbreviated, time: .omitted))")
                        .foregroundStyle(.secondary)
                }
            }
            Section {
                if here {
                    Text("On this device")
                } else {
                    Text("Not on this device yet")
                    Text("Unlock with a device that has it").font(.callout).foregroundStyle(.secondary)
                }
            }
            Section {
                Button("Open", action: open).vultiLink()
                Button("Export", action: export).vultiLink()
                if noPreview { Text("No preview. Use Export").foregroundStyle(.secondary) }
            }
            .disabled(!here || busy)
            Section {
                Button("Delete", role: .destructive) { confirmDelete = true }.vultiDestructive()
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(file.label)
        .toolbar {
            ToolbarItem(placement: .primaryAction) { Button("Edit") { editing = true }.vultiAction() }
        }
        .sheet(isPresented: $editing) { FileForm(model: model, draft: nil, editing: entry).vultiTheme() }
        .quickLookPreview($previewURL)
        .onChange(of: previewURL) { _, now in
            // The preview closed: its decrypted copy goes.
            if now == nil { AppModel.clearPreviews() }
        }
        .fileExporter(isPresented: $exporting, document: exported, contentType: .data, defaultFilename: file.name) { _ in
            exported = nil
        }
        .confirmationDialog("Delete \(file.label)?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                model.delete(entry)
                if !path.isEmpty { path.removeLast() }
            }
        } message: {
            Text("Deletes it from all your devices")
        }
    }

    private func open() {
        busy = true
        noPreview = false
        Task {
            let url = await model.preview(entry)
            busy = false
            guard let url else { return }
            #if os(iOS)
            // Quick Look cannot show it: no decrypted copy stays.
            guard QLPreviewController.canPreview(url as NSURL) else {
                AppModel.clearPreviews()
                noPreview = true
                return
            }
            #endif
            previewURL = url
        }
    }

    private func export() {
        busy = true
        Task {
            if let data = await model.fileData(entry) {
                exported = ExportedFile(data: data)
                exporting = true
            }
            busy = false
        }
    }
}

/// What Export hands to the system "save as" dialog: the decrypted file.
struct ExportedFile: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data

    init(data: Data) { self.data = data }

    init(configuration: ReadConfiguration) throws {
        data = configuration.file.regularFileContents ?? Data()
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}
