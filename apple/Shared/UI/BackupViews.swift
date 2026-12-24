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
        // An automatic backup that cannot be written is said at once.
        if autoBackupFailed, stored.backup.auto != nil { return true }
        return stored.backup.due(contents.entries, now: VaultOps.now())
    }

    /// One-device vaults: "Last backup <date>", or "No backup yet".
    var lastBackupLine: String? {
        guard oneDeviceVault, let stored else { return nil }
        guard let m = stored.backup.mark else { return tr("No backup yet") }
        return tr("Last backup {0}", Date(timeIntervalSince1970: TimeInterval(m.at))
            .formatted(date: .abbreviated, time: stored.backup.auto == nil ? .omitted : .shortened))
    }

    // MARK: automatic backup (docs/SPEC.md 6.17)

    /// The name of the folder automatic backup writes to; nil when it is off.
    var autoBackupFolder: String? {
        guard oneDeviceVault, let auto = stored?.backup.auto else { return nil }
        return (try? VaultBackup.folder(of: auto.folder))?.lastPathComponent ?? tr("the chosen folder")
    }

    /// The folder picker's answer: automatic backup on, to that folder, and
    /// the first backup written now. False when nothing was chosen or it failed.
    func setAutoBackup(folder result: Result<URL, Error>) async -> Bool {
        guard oneDeviceVault, let stored, case .success(let url) = result else { return false }
        do {
            let auto = BackupMark.Auto(folder: try VaultBackup.bookmark(of: url), file: VaultBackup.autoFileName())
            try store.setAutoBackup(stored, auto)
        } catch {
            self.error = BackupError.describe(error)
            return false
        }
        autoBackupFailed = false
        await autoBackupNow()
        return !autoBackupFailed
    }

    /// Automatic backup off. The file it wrote stays where it is.
    func stopAutoBackup() {
        guard let stored else { return }
        autoBackupWait?.cancel()
        autoBackupWait = nil
        do { try store.setAutoBackup(stored, nil) } catch { self.error = BackupError.describe(error) }
        autoBackupFailed = false
        objectWillChange.send()
    }

    /// The vault changed (or was just unlocked): if it is not what the last
    /// backup held, a new one is written a moment later, so that a run of
    /// changes makes one write.
    func autoBackupIfChanged() {
        guard oneDeviceVault, device != nil, let stored, stored.backup.auto != nil else { return }
        let s = BackupMark.state(contents.entries)
        if let m = stored.backup.mark, (m.newest, m.count) == (s.newest, s.count), !autoBackupFailed { return }
        autoBackupWait?.cancel()
        autoBackupWait = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            await self?.autoBackupNow()
        }
    }

    /// Writes the backup over the last one, files included. One write at a
    /// time; a change during it is written after.
    func autoBackupNow() async {
        guard oneDeviceVault, let stored, let session = device?.session, let auto = stored.backup.auto else { return }
        if autoBackupWriting { autoBackupAgain = true; return }
        autoBackupWriting = true
        let entries = contents.entries
        do {
            try await Task.detached {
                let made = try await session.backup(withFiles: true)
                try VaultBackup.writeAuto(made.data, to: auto)
            }.value
            // Turned off or pointed elsewhere meanwhile: that file is not the backup any more.
            if stored.backup.auto == auto {
                try store.setBackedUp(stored, entries: entries, at: VaultOps.now())
                autoBackupFailed = false
            }
        } catch {
            Log.net("automatic backup: not written")
            if stored.backup.auto == auto { autoBackupFailed = true }
        }
        autoBackupWriting = false
        objectWillChange.send()
        if autoBackupAgain {
            autoBackupAgain = false
            autoBackupIfChanged()
        }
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
            var line = r.added == 0 ? tr("Backup of {0}: nothing was missing.", date) :
                trn(r.added, "Backup of {1}: {0} items added.", date)
            if r.files > 0 { line += " " + trn(r.files, "{0} files restored.") }
            if !r.withFiles { line += " " + tr("This backup has no files.") }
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

/// Chooses the folder automatic backup writes to, and turns it on. Its
/// own view, so its folder picker does not replace the section's pickers.
struct AutoBackupFolderButton: View {
    let title: String
    @ObservedObject var model: AppModel
    @State private var choosing = false
    @State private var busy = false

    var body: some View {
        Button(title) { choosing = true }
            .disabled(busy)
            .fileImporter(isPresented: $choosing, allowedContentTypes: [.folder]) { result in
                busy = true
                Task {
                    _ = await model.setAutoBackup(folder: result)
                    busy = false
                }
            }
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
                    SettingText(title: tr("Include files"),
                                detail: trn(files.count, "{0} files, {1}",
                                                ByteCountFormatter.string(fromByteCount: Int64(files.bytes), countStyle: .file)))
                }
            }
            if let line = model.lastBackupLine { Text(line).foregroundStyle(.secondary) }
            if model.oneDeviceVault {
                if let folder = model.autoBackupFolder {
                    Text(tr("Backs up to “{0}” after every change, replacing the last backup.", folder)).foregroundStyle(.secondary)
                    if model.autoBackupFailed {
                        Text(tr("Automatic backup failed. Choose the folder again.")).foregroundStyle(Palette.review)
                    }
                    AutoBackupFolderButton(title: tr("Change backup folder…"), model: model)
                    Button(tr("Stop automatic backup")) { model.stopAutoBackup() }
                } else {
                    AutoBackupFolderButton(title: tr("Back up automatically…"), model: model)
                }
            }
            Button(tr("Save encrypted backup…"), action: saveBackup).disabled(busy)
            Button(tr("Restore from backup…")) { restoring = true }.disabled(busy)
            Button(tr("Export passwords as CSV…")) { confirmCSV = true }.disabled(busy)
            if let message { Text(message).font(.callout).foregroundStyle(.secondary) }
        } footer: {
            Text(tr("A backup is encrypted. It opens only in this vault, unlocked with two of your devices. Restoring adds what is missing and never undoes a newer change."))
        }
        .task { files = await model.backupFiles() }
        .confirmationDialog(tr("Export every password in plain text?"), isPresented: $confirmCSV, titleVisibility: .visible) {
            Button(tr("Export CSV"), role: .destructive, action: saveCSV)
        } message: {
            Text(tr("The CSV is not encrypted: anyone who gets the file can read every password in it. Delete it as soon as the other app has imported it."))
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: type, defaultFilename: name) { result in
            document = nil
            // Whatever the dialog wrote for itself goes; the copy the user chose stays.
            VaultBackup.sweep(named: name)
            switch result {
            case .success(let url):
                if isCSV { savedCSV = url } else {
                    message = tr("Backup saved as {0}.", url.lastPathComponent)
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
        .alert(tr("CSV saved"), isPresented: Binding(get: { savedCSV != nil }, set: { if !$0 { savedCSV = nil } }),
               presenting: savedCSV) { url in
            Button(Self.trashButton, role: .destructive) {
                if model.discardImportFile(url) { message = tr("The CSV is gone.") + Self.emptyTrash }
            }
            Button(tr("Keep"), role: .cancel) { message = tr("Delete {0} when you are done with it.", url.lastPathComponent) }
        } message: { url in
            Text(tr("{0} holds every password in plain text. Delete it as soon as the other app has imported it.", url.lastPathComponent))
        }
    }

    #if os(macOS)
    private static var trashButton: String { tr("Move CSV to Trash") }
    private static var emptyTrash: String { " " + tr("Empty the Trash too.") }
    #else
    private static var trashButton: String { tr("Delete CSV") }
    private static let emptyTrash = ""
    #endif

    private func saveBackup() {
        busy = true
        message = nil
        Task {
            if let made = await model.makeBackup(withFiles: withFiles && files.count > 0) {
                if made.missing > 0 {
                    message = trn(made.missing, "{0} files are not on this device yet and not in the backup.")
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
