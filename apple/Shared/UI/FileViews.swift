// Files in the unlocked vault (docs/APP-UI.md "Files"): the add / edit
// form and the detail with Open (Quick Look), Export, Edit and Delete.
import PDFKit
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
    private var size: UInt64 { draft?.size ?? editing?.file?.size ?? 0 }
    /// Over the vault's file limit: it can be dropped, not saved.
    private var large: Bool { draft?.large != nil }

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
                    if large { Text("Too large for the vault (16 MB at most). It can be dropped.") }
                    else if locked { Text("Joins the vault at next unlock") }
                }
                // Instead of saving it: hand it to the other devices, outside the vault.
                if let d = draft, let first = model.dropTargets.first {
                    Section {
                        if model.dropTargets.count == 1 {
                            Button { drop(d, first) } label: {
                                Label(first.isOwnDevices ? "Drop to my other devices" : "Drop to \(first.label)", systemImage: "paperplane")
                            }
                            .disabled(saving)
                        } else {
                            Menu {
                                ForEach(model.dropTargets) { t in
                                    Button(t.label, systemImage: t.isOwnDevices ? "laptopcomputer.and.iphone" : "person") { drop(d, t) }
                                }
                            } label: { Label("Drop to…", systemImage: "paperplane") }
                            .disabled(saving)
                        }
                    } footer: {
                        Text("Not saved in the vault. It goes from this device once another one has taken it.")
                    }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { close() }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save)
                        .disabled(saving || large || label.trimmingCharacters(in: .whitespaces).isEmpty)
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

    private func drop(_ d: FileDraft, _ target: DropTarget) {
        saving = true
        Task {
            let done = await model.drop(d, to: target)
            saving = false
            if done { close() }
        }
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
    /// The preview, once read; nil while it is read or when there is none.
    @State private var peek: FilePeek.Peek?

    private var here: Bool { model.isHere(entry) }

    var body: some View {
        Form { Group {
            Section {
                if here, let peek { FilePeek(peek: peek, file: file, open: open).disabled(busy) }
                // The read hangs on a row that is always there: on a view that
                // shows nothing until it has read, `.task` would never run.
                Text(file.label).font(.headline)
                    .task(id: here ? file.blob : "") {
                        peek = here ? await FilePeek.load(model: model, entry: entry, file: file) : nil
                    }
                LabeledContent("File", value: file.name)
                LabeledContent("Size", value: EntryList.fileSize(file.size))
            }
            if !entry.notes.isEmpty {
                Section { Text(entry.notes).textSelection(.enabled) }
            }
            // Not on a photo kept with a card or an ID.
            if model.canShare(entry) { SharedSwitch(model: model, entry: entry) }
            if entry.createdAt > 0 || (model.usedBefore[entry.id] ?? 0) > 0 {
                Section {
                    Text(Dates.addedAndUsed(entry.createdAt, model.usedBefore[entry.id]))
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

/// A file's preview on its detail: an image, a PDF's first page or a
/// text's first lines, with "Tap to open" under it. A tap opens it, as
/// Open does. Nothing shows for a file it can't preview, or while it is
/// read. Decoded in memory: no decrypted copy is written for it.
struct FilePeek: View {
    let peek: Peek
    let file: FileRef
    let open: () -> Void

    enum Peek {
        /// An image, or a PDF's first page (`page`: drawn with an edge).
        case picture(Image, page: Bool)
        case text(String)
    }

    enum Kind { case image, pdf, text }

    /// What the preview can show for `f`, as Open sorts them on Android and desktop.
    static func kind(_ f: FileRef) -> Kind? {
        let ext = (f.name as NSString).pathExtension.lowercased()
        let mime = f.mime.lowercased()
        if ext == "pdf" || mime == "application/pdf" { return .pdf }
        if Photos.isImage(f) { return .image }
        if textTypes.contains(ext) || (ext.isEmpty && mime.hasPrefix("text/")) { return .text }
        return nil
    }

    static let textTypes: Set<String> = ["txt", "md", "csv", "log", "json", "xml", "yaml", "yml", "ini", "conf", "pem", "asc"]
    /// Same cut as the engine's `peekText`.
    static let textBytes = 4096
    static let textLines = 12
    /// The preview's longest side in points on screen.
    static let height: CGFloat = 280

    var body: some View {
        Button(action: open) {
            VStack(spacing: 6) {
                content(peek)
                Text(Self.hint).font(.footnote).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Preview of \(file.label.isEmpty ? file.name : file.label)")
        .accessibilityHint("Opens it")
        // Locking leaves the vault screens, and the preview goes with them.
    }

    /// Reads and decodes the preview of `entry`, off the main thread; nil
    /// when it has none or is not on this device.
    static func load(model: AppModel, entry: Entry, file: FileRef) async -> Peek? {
        guard let kind = kind(file), let data = await model.peekData(entry) else { return nil }
        return await Task.detached(priority: .userInitiated) { make(kind, data) }.value
    }

    #if os(macOS)
    static let hint = "Click to open"
    #else
    static let hint = "Tap to open"
    #endif

    @ViewBuilder private func content(_ p: Peek) -> some View {
        switch p {
        case .picture(let image, let page):
            image.resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: Self.height)
                .clipShape(RoundedRectangle(cornerRadius: 8))
                .overlay { if page { RoundedRectangle(cornerRadius: 8).strokeBorder(.separator) } }
                .fixedSize(horizontal: false, vertical: true)
        case .text(let text):
            Text(text).font(.caption.monospaced()).lineLimit(Self.textLines + 1)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(12)
                .background(RoundedRectangle(cornerRadius: 8).fill(Palette.surfaceContainer))
        }
    }

    private nonisolated static func make(_ kind: Kind, _ data: Data) -> Peek? {
        switch kind {
        case .image:
            return image(data).map { .picture($0, page: false) }
        case .pdf:
            guard let doc = PDFDocument(data: data), !doc.isLocked, let page = doc.page(at: 0) else { return nil }
            let box = page.bounds(for: .cropBox).size
            guard box.width > 0, box.height > 0 else { return nil }
            let side = 2 * height
            let scale = side / max(box.width, box.height)
            let thumb = page.thumbnail(of: CGSize(width: box.width * scale, height: box.height * scale), for: .cropBox)
            #if os(macOS)
            return .picture(Image(nsImage: thumb), page: true)
            #else
            return .picture(Image(uiImage: thumb), page: true)
            #endif
        case .text:
            let head = String(decoding: data.prefix(textBytes), as: UTF8.self)
            let lines = head.components(separatedBy: .newlines)
            var shown = lines.prefix(textLines).joined(separator: "\n")
            while shown.last?.isWhitespace == true { shown.removeLast() }
            guard !shown.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            return .text(lines.count > textLines || data.count > textBytes ? shown + "\n…" : shown)
        }
    }

    private nonisolated static func image(_ data: Data) -> Image? {
        // A thumbnail, not the whole picture: ImageIO scales it as it decodes.
        guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: Int(3 * height),
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return nil }
        return Image(decorative: cg, scale: 1)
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
