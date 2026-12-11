// The Inbox (docs/APP-UI.md "Inbox"): a tray at the top right of the home
// screens, with a count while something waits. Behind one user check, two
// tabs: Vault (saves on their way into the vault) and Drops (files handed
// over from another device, and the ones dropped here and not taken yet).
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

extension AppModel {
    /// The drops of this device's own vault: none in the decoy, none
    /// without a vault of its own.
    var dropHub: DropHub? {
        if let device { return device.dropHub }
        return hasMain ? DropHub.of(store) : nil
    }

    /// A member's drops with the owner of the logins shared with this device (not in the decoy).
    var memberHub: DropHub? {
        guard membership != nil, device == nil || device?.dropHub != nil else { return nil }
        return DropHub.member(store.member)
    }

    var dropHubs: [DropHub] { [dropHub, memberHub].compactMap { $0 } }

    /// Whom a file can be dropped to from here.
    /// Who a drop made here is for: "For your other devices", "For <member>", or on a member's phone "For <owner>".
    func sentFor(_ s: InboxSent) -> String {
        if !s.with.isEmpty {
            return "For \(device?.dropMembers.first { $0.id == s.with }?.name ?? "a member")"
        }
        if s.hub.withOwner { return "For \(membership?.from ?? "the owner")" }
        return "For your other devices"
    }

    /// Drops the clipboard's text: "Link" for one web address, else "Text". False: nothing dropped.
    func dropClipboard(to target: DropTarget) async -> Bool {
        guard let text = Clipboard.text()?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else {
            notice = "Nothing to drop: no text on the clipboard."
            return false
        }
        let link = AppModel.isLink(text)
        return await drop(FileDraft(name: link ? AppModel.dropLink : AppModel.dropText, mime: link ? "text/uri-list" : "text/plain",
                                    data: Data(text.utf8)), to: target)
    }

    /// The names a dropped clipboard goes under: such a drop is copied, not opened.
    nonisolated static let dropText = "Text", dropLink = "Link"
    nonisolated static let dropTextMax: UInt64 = 256 * 1024

    nonisolated static func isLink(_ text: String) -> Bool {
        guard !text.contains(where: \.isWhitespace), let u = URL(string: text), let s = u.scheme?.lowercased() else { return false }
        return (s == "https" || s == "http") && u.host != nil
    }

    /// A drop that is the clipboard of another device: Copy instead of Open.
    nonisolated static func isClipDrop(_ f: FileRef) -> Bool {
        f.size <= dropTextMax && ((f.name == dropText && f.mime == "text/plain") || (f.name == dropLink && f.mime == "text/uri-list"))
    }

    /// Copy on such a drop: its text goes to this device's clipboard.
    func copyDrop(_ f: InboxFile) async {
        do {
            let data = try await f.hub.data(f.ticket)
            guard let text = String(data: data, encoding: .utf8) else { throw FileError.notHere }
            Clipboard.copy(text, secret: true)
            notice = "Copied"
        } catch {
            self.error = FailureText.describe(error)
        }
    }

    var dropTargets: [DropTarget] {
        var all: [DropTarget] = dropHub != nil ? [.own] : []
        for m in device?.dropMembers ?? [] { all.append(.member(id: m.id, name: m.name)) }
        if let m = membership, memberHub != nil { all.append(.owner(name: m.from)) }
        return all
    }

    /// What the tray counts: saves waiting for the vault, and files from other devices.
    var inboxCount: Int { unsyncedCount + inboxDrops }

    /// Counts the files waiting again, and keeps counting as drops come and go.
    func refreshInbox() {
        let hubs = dropHubs
        for hub in hubs where inboxWatches[hub.main.dir.path] == nil {
            inboxWatches[hub.main.dir.path] = hub.watch { [weak self] in Task { @MainActor in self?.refreshInbox() } }
        }
        Task {
            let n = await Task.detached { hubs.reduce(0) { $0 + $1.store.all().filter { !$0.mine }.count } }.value
            if n != inboxDrops { inboxDrops = n }
        }
    }

    /// A tap on the tray: one user check, then the Inbox.
    func showInbox() {
        guard let quick, inboxList == nil else { return }
        let main = store.main, hubs = dropHubs
        Task {
            do {
                inboxList = try await quick.inbox(main: main, hubs: hubs)
            } catch is AuthCancelled {
            } catch {
                self.error = FailureText.describe(error)
            }
            refreshUnsynced()
        }
    }

    /// Open: a decrypted copy in the app's temporary directory, for Quick
    /// Look, removed when the preview closes, on lock and at app start.
    func previewDrop(_ f: InboxFile) async -> URL? {
        let hub = f.hub
        let url = Self.previewDir.appendingPathComponent(UUID().uuidString, isDirectory: true)
            .appendingPathComponent(VaultFiles.safeName(f.ticket.file.name))
        do {
            try await hub.write(f.ticket, to: url)
            return url
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Deletes a drop from this device: a file taken, one still waiting, or one dropped here.
    func deleteDrop(_ id: String, in hub: DropHub) {
        hub.stopTaking(id)
        // One dropped here goes from the other devices too.
        if hub.store.get(id)?.mine == true { hub.store.finished([id]) } else { hub.store.remove(id) }
        hub.changed()
        inboxList?.files.removeAll { $0.id == id }
        inboxList?.sent.removeAll { $0.id == id }
        refreshInbox()
    }

    /// Save to vault (unlocked, a file small enough for it): the file
    /// becomes a file of the vault, and the drop goes.
    func saveDropToVault(_ f: InboxFile) async -> Bool {
        guard let device, f.ticket.file.size <= maxFileSize() else { return false }
        do {
            let data = try await f.hub.data(f.ticket)
            _ = try await device.addFile(data, name: f.ticket.file.name, mime: f.ticket.file.mime, label: "", notes: "", folder: "")
            deleteDrop(f.id, in: f.hub)
            notice = "Saved to your vault."
            return true
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }

    /// Drop (the file form): hands the file to the vault's other devices,
    /// to someone its logins are shared with, or to the owner of the
    /// logins shared with this device, instead of saving it.
    func drop(_ d: FileDraft, to target: DropTarget) async -> Bool {
        let from = platform.deviceName, own = quick?.ownPublicKey
        do {
            let hub: DropHub?, member: (id: String, key: Data)?
            switch target {
            case .own: (hub, member) = (dropHub, nil)
            case .member(let id, _): (hub, member) = (dropHub, try device?.dropMember(id))
            case .owner: (hub, member) = (memberHub, nil)
            }
            guard let hub, target.isOwnDevices || target.isOwner || member != nil else { throw FileError.noOtherDevice }
            _ = try await Task.detached {
                // Over the vault's limit: sealed from its copy, never whole in memory.
                if let url = d.large { return try hub.drop(file: url, name: d.name, mime: d.mime, from: from, ownKey: own, to: member) }
                return try hub.drop(data: d.data, name: d.name, mime: d.mime, from: from, ownKey: own, to: member)
            }.value
            switch target {
            case .own: notice = "Dropped. Open Vulti on another device to take it."
            case .member(_, let name), .owner(let name): notice = "Dropped for \(name). It goes from here once they take it."
            }
            Haptics.success()
            refreshInbox()
            return true
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }
}

/// Whom a file is dropped to.
enum DropTarget: Hashable, Identifiable {
    /// This vault's other devices.
    case own
    /// Someone this vault shares logins with (a phone member).
    case member(id: String, name: String)
    /// The owner of the logins shared with this device.
    case owner(name: String)

    var id: Self { self }
    var isOwnDevices: Bool { self == .own }
    var isOwner: Bool { if case .owner = self { true } else { false } }
    var label: String {
        switch self {
        case .own: "My other devices"
        case .member(_, let name), .owner(let name): name
        }
    }
}

/// The tray. A tap asks for the user check and opens the Inbox.
struct InboxButton: View {
    @ObservedObject var model: AppModel

    var body: some View {
        Button { model.showInbox() } label: {
            Image(systemName: model.inboxCount > 0 ? "tray.full" : "tray")
                .font(.system(size: 19, weight: .medium))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
                .overlay(alignment: .topTrailing) {
                    if model.inboxCount > 0 {
                        Text(model.inboxCount > 99 ? "99+" : "\(model.inboxCount)")
                            .font(.caption2.weight(.bold))
                            .monospacedDigit()
                            .foregroundStyle(Palette.onPrimary)
                            .padding(.horizontal, 5)
                            .frame(minWidth: 18, minHeight: 18)
                            .background(Palette.primary, in: Capsule())
                            .offset(x: -2, y: 4)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
        }
        .animation(.snappy(duration: 0.2), value: model.inboxCount)
        .accessibilityLabel(model.inboxCount > 0 ? "Inbox, \(model.inboxCount) waiting" : "Inbox")
    }
}

struct InboxSheet: View {
    enum Tab: String, CaseIterable, Identifiable {
        case vault = "Vault"
        case drops = "Drops"
        var id: String { rawValue }
    }

    @ObservedObject var model: AppModel
    let list: InboxList
    @Environment(\.dismiss) private var dismiss
    @State private var tab: Tab = .drops
    @State private var previewURL: URL?
    /// A decrypted copy on its way to where the user saves it.
    @State private var moving: URL?
    @State private var showMover = false

    /// The lists as the model holds them now (a delete here changes them).
    private var now: InboxList { model.inboxList ?? list }
    private var own: [UnsyncedChange] { now.vault.changes.filter { !$0.shared } }
    private var shared: [UnsyncedChange] { now.vault.changes.filter(\.shared) }

    var body: some View {
        VStack(spacing: 0) {
            VStack(spacing: 14) {
                Text("Inbox")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(Palette.onSurface)
                Picker("", selection: $tab) {
                    Text(title(.vault, now.vault.changes.count + now.vault.more)).tag(Tab.vault)
                    Text(title(.drops, now.files.count)).tag(Tab.drops)
                }
                .pickerStyle(.segmented)
                .labelsHidden()
                .frame(maxWidth: 320)
            }
            .padding(.top, 20)
            .padding(.horizontal, 20)
            ScrollView {
                VStack(spacing: 18) {
                    switch tab {
                    case .vault: vault
                    case .drops: drops
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 18)
            }
            Primary("Done") { dismiss() }
                .keyboardShortcut(.defaultAction)
                .padding(.vertical, 16)
        }
        .background(Palette.surface)
        #if os(macOS)
        .frame(width: 420, height: 580)
        #else
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        #endif
        .onAppear { tab = list.files.isEmpty && list.sent.isEmpty && !list.vault.changes.isEmpty ? .vault : .drops }
        .quickLookPreview($previewURL)
        .onChange(of: previewURL) { _, url in
            // The preview closed: its decrypted copy goes.
            if url == nil { AppModel.clearPreviews() }
        }
        .fileMover(isPresented: $showMover, file: moving) { _ in
            moving = nil
            AppModel.clearPreviews()
        }
    }

    private func title(_ t: Tab, _ n: Int) -> String { n > 0 ? "\(t.rawValue) (\(n))" : t.rawValue }

    // MARK: Vault

    @ViewBuilder private var vault: some View {
        if own.isEmpty && shared.isEmpty {
            empty("tray", "Nothing waiting", "Saves made while locked wait here until they join your vault.")
        }
        if !own.isEmpty {
            rows(own, lines: UnsyncedText.own(model.isMac ? "Mac" : "phone", carried: own.filter(\.carried).count, of: own.count))
            if model.screen == .locked {
                HStack(spacing: 12) {
                    Button("Unlock") { leave { model.askUnlock() } }.buttonStyle(WordStyle())
                    Button { leave { model.scan() } } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                        .buttonStyle(WordStyle())
                }
            }
        }
        if !shared.isEmpty {
            rows(shared, lines: UnsyncedText.shared(from: model.membership?.from ?? "their owner", folder: model.isMac))
        }
        if now.vault.more > 0 { Hint("and \(now.vault.more) more") }
    }

    private func rows(_ changes: [UnsyncedChange], lines: [String]) -> some View {
        VStack(spacing: 10) {
            card {
                ForEach(Array(changes.enumerated()), id: \.element.id) { i, c in
                    if i > 0 { line }
                    UnsyncedRow(change: c)
                }
            }
            VStack(spacing: 2) { ForEach(lines, id: \.self) { Hint($0) } }
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 6)
        }
    }

    // MARK: Drops

    @ViewBuilder private var drops: some View {
        if now.files.isEmpty && now.sent.isEmpty {
            empty("square.and.arrow.down", "No files", "Open a file in Vulti on another device and choose Drop. It lands here.")
        }
        // The clipboard's text, handed over like a file.
        if let first = model.dropTargets.first {
            if model.dropTargets.count == 1 {
                Button { Task { _ = await model.dropClipboard(to: first) } } label: {
                    Label(first.isOwnDevices ? "Drop clipboard" : "Drop clipboard to \(first.label)", systemImage: "doc.on.clipboard")
                }
                .buttonStyle(WordStyle())
            } else {
                Menu {
                    ForEach(model.dropTargets) { t in
                        Button(t.label, systemImage: t.isOwnDevices ? "laptopcomputer.and.iphone" : "person") {
                            Task { _ = await model.dropClipboard(to: t) }
                        }
                    }
                } label: { Label("Drop clipboard to…", systemImage: "doc.on.clipboard") }
                .menuStyle(.button)
                .buttonStyle(WordStyle())
            }
        }
        if !now.files.isEmpty {
            VStack(spacing: 10) {
                card {
                    ForEach(Array(now.files.enumerated()), id: \.element.id) { i, f in
                        if i > 0 { line }
                        InboxFileRow(model: model, hub: f.hub, file: f, open: { open(f) }, save: { save(f) })
                    }
                }
                Hint("A file you take is deleted from the device that dropped it.")
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        if !now.sent.isEmpty {
            VStack(spacing: 10) {
                card {
                    ForEach(Array(now.sent.enumerated()), id: \.element.id) { i, s in
                        if i > 0 { line }
                        HStack(spacing: 12) {
                            Image(systemName: "paperplane").foregroundStyle(Palette.onSurfaceVariant).frame(width: 28)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(model.sentFor(s)).font(.headline).foregroundStyle(Palette.onSurface).lineLimit(1)
                                Text("\(EntryList.fileSize(s.size)) · \(s.at.ago) · not taken yet")
                                    .font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                            }
                            Spacer(minLength: 8)
                            Button("Cancel", role: .destructive) { model.deleteDrop(s.id, in: s.hub) }
                                .buttonStyle(.borderless)
                                .foregroundStyle(Palette.error)
                        }
                        .padding(.horizontal, 16).padding(.vertical, 12)
                    }
                }
                Hint("Waits seven days for another device to take it, then it is deleted.")
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private func open(_ f: InboxFile) {
        Task {
            guard let url = await model.previewDrop(f) else { return }
            #if os(iOS)
            guard QLPreviewController.canPreview(url as NSURL) else {
                AppModel.clearPreviews()
                model.notice = "No preview for this kind of file. Save it instead."
                return
            }
            #endif
            previewURL = url
        }
    }

    /// Save: a decrypted copy, moved to where the user chooses.
    private func save(_ f: InboxFile) {
        Task {
            guard let url = await model.previewDrop(f) else { return }
            moving = url
            showMover = true
        }
    }

    // MARK: pieces

    private func card<C: View>(@ViewBuilder _ content: () -> C) -> some View {
        VStack(spacing: 0) { content() }
            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
    }

    private var line: some View { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 16) }

    private func empty(_ symbol: String, _ title: String, _ text: String) -> some View {
        VStack(spacing: 8) {
            Image(systemName: symbol).font(.system(size: 34, weight: .light)).foregroundStyle(Palette.onSurfaceVariant)
            Text(title).font(.headline).foregroundStyle(Palette.onSurface)
            Hint(text).fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: 300)
        .padding(.top, 48)
    }

    /// Closes the Inbox, then the home screen's own Unlock or Scan.
    private func leave(_ then: @escaping () -> Void) {
        dismiss()
        Task { @MainActor in then() }
    }
}

/// One file from another device: what it is, how much of it is here, and
/// what can be done with it.
struct InboxFileRow: View {
    @ObservedObject var model: AppModel
    let hub: DropHub
    let file: InboxFile
    let open: () -> Void
    let save: () -> Void
    @State private var progress = 0.0
    @State private var taking = false
    @State private var busy = false

    private var ref: FileRef { file.ticket.file }
    private var here: Bool { progress >= 1 }

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: Self.symbol(ref.mime)).font(.title3).foregroundStyle(Palette.primary).frame(width: 28)
            VStack(alignment: .leading, spacing: 3) {
                Text(ref.name).font(.headline).foregroundStyle(Palette.onSurface).lineLimit(1).truncationMode(.middle)
                Text(detail).font(.callout).foregroundStyle(Palette.onSurfaceVariant).lineLimit(1)
                if taking && !here {
                    ProgressView(value: progress).tint(Palette.primary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .layoutPriority(1)
            Group {
                if here, AppModel.isClipDrop(ref) {
                    Button("Copy") { Task { await model.copyDrop(file) } }
                } else if here {
                    Button("Open", action: open)
                } else if !taking {
                    Button("Get") { taking = true; hub.take(file.id) }
                }
            }
            .buttonStyle(.borderless)
            .font(.headline)
            .foregroundStyle(Palette.primary)
            .fixedSize()
            Menu {
                if here {
                    Button("Save…", systemImage: "square.and.arrow.down", action: save)
                    if model.device != nil, ref.size <= maxFileSize() {
                        Button("Save to vault", systemImage: "lock.doc") {
                            busy = true
                            Task { _ = await model.saveDropToVault(file); busy = false }
                        }
                    }
                }
                Button("Delete", systemImage: "trash", role: .destructive) { model.deleteDrop(file.id, in: hub) }
            } label: {
                Image(systemName: "ellipsis.circle").font(.title3).frame(width: 32, height: 32)
            }
            .menuStyle(.button)
            .menuIndicator(.hidden)
            .buttonStyle(.borderless)
            .disabled(busy)
            .accessibilityLabel("More")
        }
        .padding(.horizontal, 16).padding(.vertical, 12)
        .task(id: file.id) {
            // How much is here, while the row is up.
            while !Task.isCancelled {
                let p = hub.progress(file.id)
                if p != progress { progress = p }
                if p > 0 && p < 1 { taking = true }
                try? await Task.sleep(nanoseconds: 400_000_000)
            }
        }
    }

    private var detail: String {
        let size = EntryList.fileSize(ref.size)
        if taking && !here {
            guard hub.isComing(file.id) else { return "Waiting for \(file.ticket.from)" }
            return "\(Int(progress * 100))% of \(size)" + (hub.isFar(file.id) ? " · Not on the same Wi-Fi: slower" : "")
        }
        return "\(size) · from \(file.ticket.from)"
    }

    static func symbol(_ mime: String) -> String {
        if mime.hasPrefix("image/") { return "photo" }
        if mime.hasPrefix("video/") { return "film" }
        if mime.hasPrefix("audio/") { return "waveform" }
        if mime == "text/uri-list" { return "link" }
        if mime.hasPrefix("text/") { return "doc.text" }
        return "doc"
    }
}
