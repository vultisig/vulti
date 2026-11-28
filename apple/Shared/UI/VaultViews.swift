// The unlocked vault list, identical on all devices: search, sort, detail,
// edit, delete, add, pending saves, link status, lock, settings.
import SwiftUI
import UniformTypeIdentifiers

struct VaultList: View {
    @ObservedObject var model: AppModel
    @State private var query = ""
    @State private var sort: EntrySort = .name
    @State private var filter: EntryFilter = .all
    /// The pill: everything, or only what is in the decoy vault.
    @State private var decoyOnly = false
    @State private var path: [String] = []
    @State private var adding = false
    /// What the one file picker is open for. SwiftUI honours only one
    /// `fileImporter` per view tree, so File and Import share it.
    @State private var pickTarget: PickTarget = .file
    @State private var picking = false
    @State private var settings = false

    /// The filter is only offered while the vault holds a file.
    private var hasFiles: Bool { model.contents.entries.contains { $0.file != nil } }
    private var visible: [Entry] {
        let all = EntryList.visible(model.contents.entries, query: query, sort: sort, filter: hasFiles ? filter : .all)
        guard decoyOnly else { return all }
        let ids = model.decoyIds
        return all.filter { ids.contains($0.id) }
    }

    /// "+": Login or File.
    private func addMenu<L: View>(@ViewBuilder label: () -> L) -> some View {
        Menu {
            Button("Login") { adding = true }
            Button("File") { pickTarget = .file; picking = true }
            Divider()
            Button("Import Passwords…") { pickTarget = .passwords; picking = true }
        } label: { label() }
        .accessibilityLabel("Add")
    }

    /// Add to decoy / Remove from decoy, for a login.
    @ViewBuilder private func decoyButton(_ e: Entry) -> some View {
        if e.file == nil {
            let on = model.decoyIds.contains(e.id)
            Button(on ? "Remove from decoy" : "Add to decoy") { model.setDecoy(e, !on) }
        }
    }

    /// What both platforms' lists hold: the pill, pending saves, the rows.
    @ViewBuilder private var rows: some View {
        // "<vault> | decoy": the whole vault, or what a wrong name would show.
        Picker("Show", selection: $decoyOnly) {
            Text(model.vaultName).tag(false)
            Text("decoy").tag(true)
        }
        .pickerStyle(.segmented)
        .labelsHidden()
        .listRowSeparator(.hidden)
        if !model.contents.pending.isEmpty {
            Section {
                NavigationLink(value: "pending") {
                    Label(EntryList.pendingTitle(model.contents.pending.count), systemImage: "exclamationmark.circle.fill")
                        .foregroundStyle(Palette.review)
                }
            }
        }
        Section {
            ForEach(visible, id: \.id) { e in
                NavigationLink(value: e.id) {
                    if let f = e.file {
                        HStack(spacing: 10) {
                            Image(systemName: "doc").foregroundStyle(.secondary)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(f.label)
                                Text(EntryList.fileSummary(f)).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    } else {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(e.host.isEmpty ? "—" : e.host)
                                Text(e.username).font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer(minLength: 8)
                            if model.decoyIds.contains(e.id) { DecoyLabel() }
                        }
                    }
                }
                .swipeActions(edge: .trailing) { decoyButton(e).tint(Palette.review) }
                .contextMenu { decoyButton(e) }
            }
        }
    }

    /// The rows. The Mac shows them as a grouped form so they sit inset with
    /// margins and rounded corners, like the iPhone's list.
    @ViewBuilder private var entryList: some View {
        #if os(macOS)
        Form { Group { rows }.listRowBackground(Palette.surfaceContainerHigh) }
        .formStyle(.grouped)
        .vultiList()
        #else
        List { Group { rows }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        #endif
    }

    var body: some View {
        NavigationStack(path: $path) {
            entryList
            .overlay {
                if model.contents.entries.isEmpty {
                    VStack(spacing: 16) {
                        Text("Nothing here yet").foregroundStyle(.secondary)
                        addMenu { Image(systemName: "plus").font(.title.weight(.semibold)).padding(8) }
                            .buttonStyle(.borderedProminent)
                            .fixedSize()
                    }
                }
            }
            .searchable(text: $query)
            .navigationTitle("Vulti")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .navigationDestination(for: String.self) { id in
                if id == "pending" {
                    PendingList(model: model)
                } else if let e = model.contents.entries.first(where: { $0.id == id }) {
                    if let f = e.file {
                        FileDetail(model: model, entry: e, file: f, path: $path)
                    } else {
                        EntryDetail(model: model, entry: e, path: $path)
                    }
                } else {
                    Text("Deleted").foregroundStyle(.secondary)
                }
            }
            .toolbar {
                ToolbarItem(placement: .navigation) {
                    Button("Lock") { model.lock() }.vultiAction()
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    Menu {
                        Picker("Sort", selection: $sort) {
                            ForEach(EntrySort.allCases) { Text($0.rawValue).tag($0) }
                        }
                        .pickerStyle(.inline)
                    } label: { Image(systemName: "arrow.up.arrow.down") }
                    .vultiMenu()
                    .accessibilityLabel("Sort")
                    if hasFiles {
                        Menu {
                            Picker("Show", selection: $filter) {
                                ForEach(EntryFilter.allCases) { Text($0.rawValue).tag($0) }
                            }
                            .pickerStyle(.inline)
                        } label: { Image(systemName: "line.3.horizontal.decrease.circle") }
                        .vultiMenu()
                        .accessibilityLabel("Show")
                    }
                    Button { settings = true } label: { Image(systemName: "gearshape") }
                        .vultiAction()
                        .accessibilityLabel("Settings")
                    addMenu { Image(systemName: "plus") }.vultiMenu()
                }
            }
            .safeAreaInset(edge: .bottom) {
                LinkStatus(linkedTo: model.linkedTo, lastSync: model.lastSync)
                    .padding(.vertical, 6)
                    .frame(maxWidth: .infinity)
                    .background(.bar)
            }
        }
        .sheet(isPresented: $adding) { EntryForm(model: model, editing: nil, draft: nil, locked: false).vultiTheme() }
        .sheet(item: $model.draft) { d in
            // Browser Save while unlocked: the normal + form, prefilled.
            EntryForm(model: model, editing: nil, draft: d, locked: false).vultiTheme()
        }
        .sheet(isPresented: $settings) { SettingsView(model: model).vultiTheme() }
        .sheet(item: $model.importDraft) { d in ImportSheet(model: model, draft: d).vultiTheme() }
        .fileImporter(isPresented: $picking, allowedContentTypes: pickTarget.types) { result in
            switch pickTarget {
            case .passwords: model.pickedImport(result)
            case .file: model.pickedFile(result)
            }
        }
        .sheet(item: $model.fileDraft) { d in
            // After Save the list shows the file and opens its detail.
            FileForm(model: model, draft: d, editing: nil) { id in path = [id] }.vultiTheme()
        }
    }
}

/// Marks a row that also shows in the decoy vault.
struct DecoyLabel: View {
    var body: some View {
        Text("decoy")
            .font(.caption2.weight(.semibold))
            .padding(.horizontal, 7).padding(.vertical, 2)
            .foregroundStyle(Palette.review)
            .background(Palette.review.opacity(0.15), in: Capsule())
            .accessibilityLabel("In decoy")
    }
}

private enum PickTarget {
    case file, passwords
    var types: [UTType] { self == .passwords ? [.commaSeparatedText, .plainText] : [.item] }
}

struct EntryDetail: View {
    @ObservedObject var model: AppModel
    let entry: Entry
    @Binding var path: [String]
    @State private var editing = false
    @State private var confirmDelete = false

    var body: some View {
        Form { Group {
            Section {
                CopyRow(label: "Username", value: entry.username)
                CopyRow(label: "Password", value: entry.password, secret: true)
            }
            if !entry.notes.isEmpty {
                Section { Text(entry.notes).textSelection(.enabled) }
            }
            Section {
                Toggle("Show in decoy", isOn: Binding(get: { model.decoyIds.contains(entry.id) },
                                                      set: { model.setDecoy(entry, $0) }))
            } footer: {
                Text("The decoy vault opens when any other vault name is typed.")
            }
            if entry.createdAt > 0 {
                Section {
                    Text("Added \(Date(timeIntervalSince1970: TimeInterval(entry.createdAt)).formatted(date: .abbreviated, time: .omitted))")
                        .foregroundStyle(.secondary)
                }
            }
            Section {
                Button("Delete", role: .destructive) { confirmDelete = true }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(entry.host.isEmpty ? "—" : entry.host)
        .toolbar {
            ToolbarItem(placement: .primaryAction) { Button("Edit") { editing = true }.vultiAction() }
        }
        .sheet(isPresented: $editing) { EntryForm(model: model, editing: entry, draft: nil, locked: false).vultiTheme() }
        .confirmationDialog("Delete \(entry.host)?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                model.delete(entry)
                if !path.isEmpty { path.removeLast() }
            }
        }
    }
}

/// Add (locked or unlocked) and Edit.
struct EntryForm: View {
    @ObservedObject var model: AppModel
    let editing: Entry?
    let draft: AddDraft?
    /// Locked Add: Site, Username, Password only.
    let locked: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var site = ""
    @State private var username = ""
    @State private var password = ""
    @State private var notes = ""
    @State private var quick = true
    @State private var reveal = false
    @State private var saving = false
    @State private var answered = false

    var body: some View {
        NavigationStack {
            Form { Group {
                TextField("Site", text: $site).plainEntry()
                    #if os(iOS)
                    .keyboardType(.URL)
                    #endif
                TextField("Username", text: $username).plainEntry()
                    #if os(iOS)
                    .textContentType(.username)
                    #endif
                HStack {
                    Group {
                        if reveal { TextField("Password", text: $password) } else { SecureField("Password", text: $password) }
                    }
                    .plainEntry()
                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(reveal ? "Hide" : "Reveal")
                }
                if !locked {
                    TextField("Notes", text: $notes, axis: .vertical).lineLimit(3...6)
                    Toggle("Quick access", isOn: $quick)
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { close(saved: false) }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save).disabled(!canSave || saving).vultiAction()
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: locked ? 220 : 320)
        #endif
        .onAppear(perform: fill)
        .onDisappear { if !answered && draft != nil { model.finishDraft(saved: false) } }
    }

    private var canSave: Bool {
        let hasSite = !site.trimmingCharacters(in: .whitespaces).isEmpty
        return locked ? hasSite && !password.isEmpty : hasSite || !notes.isEmpty
    }

    private func fill() {
        if let e = editing {
            site = e.host; username = e.username; password = e.password; notes = e.notes; quick = e.quick
        } else if let d = draft {
            site = d.site; username = d.username; password = d.password
        }
    }

    private func save() {
        if let e = editing {
            model.save(EntryList.edited(e, site: site, username: username, password: password, notes: notes, quick: quick))
            close(saved: true)
            return
        }
        saving = true
        Task {
            let ok = await model.add(site: site, username: username, password: password,
                                     notes: locked ? "" : notes, quick: locked ? true : quick)
            saving = false
            if ok { close(saved: true) }
        }
    }

    private func close(saved: Bool) {
        answered = true
        if draft != nil { model.finishDraft(saved: saved) }
        dismiss()
    }
}

/// "N saved logins to review": site, username, Update / Keep both / Discard.
struct PendingList: View {
    @ObservedObject var model: AppModel

    var body: some View {
        List { Group {
            ForEach(model.contents.pending, id: \.record) { p in
                VStack(alignment: .leading, spacing: 8) {
                    Text(p.host)
                    Text(p.username).font(.caption).foregroundStyle(.secondary)
                    HStack {
                        if let match = p.matches.first {
                            Button("Update") { model.resolve(p, .update(entryId: match)) }
                        }
                        Button("Keep both") { model.resolve(p, .addAsNew) }
                        Button("Discard", role: .destructive) { model.resolve(p, .reject) }
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                }
                .padding(.vertical, 4)
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .navigationTitle(EntryList.pendingTitle(model.contents.pending.count))
        .overlay {
            if model.contents.pending.isEmpty { Text("None").foregroundStyle(.secondary) }
        }
    }
}

struct SettingsView: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var deleting = false
    @State private var typed = ""
    @State private var newName = ""

    var body: some View {
        NavigationStack {
            Form { Group {
                Picker("Auto-lock", selection: $model.autoLockMinutes) {
                    Text("1 minute").tag(1)
                    Text("5 minutes").tag(5)
                    Text("15 minutes").tag(15)
                }
                Section("This vault") {
                    LabeledContent("Name", value: model.vaultName)
                    Text("Device \(model.deviceId) of 3")
                    LabeledContent("Key storage", value: model.keyStorage.rawValue)
                }
                Section {
                    Toggle("Use for Get and Add", isOn: Binding(get: { model.isMainVault }, set: { model.setMain($0) }))
                } footer: {
                    Text("Get and Add on the locked screen use this vault.")
                }
                if model.isMac {
                    Section {
                        TextField("New name", text: $newName).plainEntry()
                        Button("Rename") {
                            let name = newName
                            dismiss()
                            model.renameVault(name)
                        }
                        .disabled((try? normalizeVaultName(name: newName)) == nil)
                    } header: {
                        Text("Rename vault")
                    } footer: {
                        Text("Needs both phones, on this Wi-Fi. Do not forget the new name. It is the only way into the vault and cannot be shown or recovered.")
                    }
                }
                Section {
                    if deleting {
                        TextField("Type DELETE", text: $typed).plainEntry()
                        Button("Delete vault", role: .destructive) {
                            dismiss()
                            model.deleteVault()
                        }
                        .disabled(typed != "DELETE")
                    } else {
                        Button("Delete vault", role: .destructive) { deleting = true }
                    }
                } footer: {
                    Text("Your other two devices keep the vault.")
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle("Settings")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.vultiAction() }
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 360)
        #endif
    }
}
