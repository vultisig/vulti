// Settings, Backup and export (docs/APP-UI.md "Settings"): save an
// encrypted backup of the open vault, restore one into it, and export its
// logins as a plain CSV behind a warning. The same in the decoy vault, on
// what it holds.
import SwiftUI
import UniformTypeIdentifiers

extension AppModel {
    /// Files a backup would hold: how many, and their size.
    func backupFiles() async -> (count: Int, bytes: UInt64) {
        guard let device else { return (0, 0) }
        return await device.session.backupFiles()
    }

    /// The backup file, or nil (with `error` set).
    func makeBackup(withFiles: Bool) async -> BackupMade? {
        guard let session = device?.session else { return nil }
        do { return try await Task.detached { try await session.backup(withFiles: withFiles) }.value } catch {
            self.error = BackupError.describe(error)
            return nil
        }
    }

    /// One-device vaults (docs/SPEC.md 6.27, "Reminders"): the list's top
    /// line asks for a backup, until one is saved or Not now is pressed.
    var backupDue: Bool {
        guard oneDeviceVault, let stored, let device, backupNotNow != ObjectIdentifier(device) else { return false }
        return stored.backup.due(contents.entries, now: VaultOps.now())
    }

    /// One-device vaults: "Last backup <date>", or "No backup yet".
    var lastBackupLine: String? {
        guard oneDeviceVault, let stored else { return nil }
        guard let m = stored.backup.mark else { return "No backup yet" }
        return "Last backup " + Date(timeIntervalSince1970: TimeInterval(m.at)).formatted(date: .abbreviated, time: .omitted)
    }

    /// A backup file was saved: the reminder waits for the next change and 7 days.
    func backupSaved() {
        guard let stored else { return }
        do { try store.setBackedUp(stored, entries: contents.entries, at: VaultOps.now()) } catch { self.error = BackupError.describe(error) }
        objectWillChange.send()
    }

    func backupLaterThisUnlock() {
        if let device { backupNotNow = ObjectIdentifier(device) }
    }

    /// Every login as CSV text.
    func loginsCSV() async -> Data? {
        guard let session = device?.session else { return nil }
        return await session.loginsCSV()
    }

    /// The picker's answer for Restore: what to say about it.
    func restoreBackup(_ result: Result<URL, Error>) async -> String? {
        guard let session = device?.session, case .success(let url) = result else { return nil }
        do {
            let r = try await Task.detached { try await VaultBackup.restore(from: url, into: session) }.value
            let date = Date(timeIntervalSince1970: TimeInterval(r.createdAt)).formatted(date: .abbreviated, time: .shortened)
            var line = r.added == 0 ? "Backup of \(date): nothing was missing." :
                "Backup of \(date): \(r.added == 1 ? "1 item" : "\(r.added) items") added."
            if r.files > 0 { line += " \(r.files == 1 ? "1 file" : "\(r.files) files") restored." }
            if !r.withFiles { line += " This backup has no files." }
            return line
        } catch {
            self.error = BackupError.describe(error)
            return nil
        }
    }
}

/// What the save dialog writes: an encrypted backup or the CSV.
struct ExportDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data, .commaSeparatedText] }
    let data: Data

    init(data: Data) { self.data = data }

    init(configuration: ReadConfiguration) throws {
        data = configuration.file.regularFileContents ?? Data()
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

struct ExportSection: View {
    @ObservedObject var model: AppModel
    @State private var withFiles = true
    @State private var files: (count: Int, bytes: UInt64) = (0, 0)
    @State private var document: ExportDocument?
    @State private var name = ""
    @State private var type: UTType = .data
    @State private var exporting = false
    @State private var isCSV = false
    @State private var confirmCSV = false
    @State private var restoring = false
    @State private var busy = false
    @State private var message: String?
    /// The CSV just saved, for "Delete it".
    @State private var savedCSV: URL?

    var body: some View {
        Section {
            if files.count > 0 {
                Toggle(isOn: $withFiles) {
                    SettingText(title: "Include files",
                                detail: "\(files.count == 1 ? "1 file" : "\(files.count) files"), "
                                    + ByteCountFormatter.string(fromByteCount: Int64(files.bytes), countStyle: .file))
                }
            }
            if let line = model.lastBackupLine { Text(line).foregroundStyle(.secondary) }
            Button("Save encrypted backup…", action: saveBackup).disabled(busy)
            Button("Restore from backup…") { restoring = true }.disabled(busy)
            Button("Export passwords as CSV…") { confirmCSV = true }.disabled(busy)
            if let message { Text(message).font(.callout).foregroundStyle(.secondary) }
        } footer: {
            Text("A backup is encrypted. It opens only in this vault, unlocked with two of your devices. Restoring adds what is missing and never undoes a newer change.")
        }
        .task { files = await model.backupFiles() }
        .confirmationDialog("Export every password in plain text?", isPresented: $confirmCSV, titleVisibility: .visible) {
            Button("Export CSV", role: .destructive, action: saveCSV)
        } message: {
            Text("The CSV is not encrypted: anyone who gets the file can read every password in it. Delete it as soon as the other app has imported it.")
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: type, defaultFilename: name) { result in
            document = nil
            // Whatever the dialog wrote for itself goes; the copy the user chose stays.
            VaultBackup.sweep(named: name)
            switch result {
            case .success(let url):
                if isCSV { savedCSV = url } else {
                    message = "Backup saved as \(url.lastPathComponent)."
                    model.backupSaved()
                }
            case .failure(let e):
                if (e as NSError).code != NSUserCancelledError { model.error = BackupError.describe(e) }
            }
        }
        .fileImporter(isPresented: $restoring, allowedContentTypes: [.data]) { result in
            busy = true
            Task {
                if let line = await model.restoreBackup(result) { message = line }
                files = await model.backupFiles()
                busy = false
            }
        }
        .alert("CSV saved", isPresented: Binding(get: { savedCSV != nil }, set: { if !$0 { savedCSV = nil } }),
               presenting: savedCSV) { url in
            Button(Self.trashButton, role: .destructive) {
                if model.discardImportFile(url) { message = "The CSV is gone." + Self.emptyTrash }
            }
            Button("Keep", role: .cancel) { message = "Delete \(url.lastPathComponent) when you are done with it." }
        } message: { url in
            Text("\(url.lastPathComponent) holds every password in plain text. Delete it as soon as the other app has imported it.")
        }
    }

    #if os(macOS)
    private static let trashButton = "Move CSV to Trash"
    private static let emptyTrash = " Empty the Trash too."
    #else
    private static let trashButton = "Delete CSV"
    private static let emptyTrash = ""
    #endif

    private func saveBackup() {
        busy = true
        message = nil
        Task {
            if let made = await model.makeBackup(withFiles: withFiles && files.count > 0) {
                if made.missing > 0 {
                    message = "\(made.missing == 1 ? "1 file is" : "\(made.missing) files are") not on this device yet and not in the backup."
                }
                present(made.data, name: VaultBackup.fileName(), type: .data, csv: false)
            }
            busy = false
        }
    }

    private func saveCSV() {
        message = nil
        Task {
            if let data = await model.loginsCSV() {
                present(data, name: VaultBackup.csvName(), type: .commaSeparatedText, csv: true)
            }
        }
    }

    private func present(_ data: Data, name: String, type: UTType, csv: Bool) {
        document = ExportDocument(data: data)
        self.name = name
        self.type = type
        isCSV = csv
        exporting = true
    }
}
