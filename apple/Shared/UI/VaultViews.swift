// The unlocked vault list, identical on all devices: search, sort, detail,
// edit, delete, add, pending saves, link status, lock, settings.
import AuthenticationServices
import Combine
import SwiftUI
import UniformTypeIdentifiers

/// VaultList's sorted rows and what goes with them, for one key.
final class ListCache {
    struct Key: Equatable {
        let version: Int
        let query: String
        let sort: EntrySort
        let filter: EntryFilter
        let pill: ListPill
        let mode: ListMode
        let used: [String: UInt64]
    }
    struct Rows {
        let visible: [Entry]
        let recent: [Entry]
        /// A flat list's rows: `recent` first, then the rest of `visible`.
        let flat: [Entry]
        /// The ids of `recent`: their rows in a flat list show the clock.
        let recentIds: Set<String>
        let sections: [ListSection]
        let letters: [String]
        let hasFiles: Bool
    }
    private var key: Key?
    private var last: Rows?

    func rows(_ key: Key, _ make: () -> Rows) -> Rows {
        if key == self.key, let last { return last }
        let r = make()
        self.key = key
        last = r
        return r
    }
}

struct VaultList: View {
    @ObservedObject var model: AppModel
    @State private var query = ""
    @State private var sort: EntrySort = .name
    @State private var filter: EntryFilter = .all
    /// The pill: everything, what other people get, or what is in the decoy vault.
    @State private var pill: ListPill = .all
    @State private var path: [String] = []
    @State private var adding = false
    /// The item kind whose add form is open (+, Card / ID / ...).
    @State private var addingItem: ItemKind?
    /// What the one file picker is open for. SwiftUI honours only one
    /// `fileImporter` per view tree, so File and Import share it.
    @State private var pickTarget: PickTarget = .file
    @State private var picking = false
    /// The one-time-code importer (scan Google codes, or choose an export).
    @State private var importingCodes = false
    @State private var choosingPhotos = false
    @State private var takingPhoto = false
    @State private var settings = false
    @State private var help: HelpTopic?
    @State private var cache = ListCache()
    /// The letter tile that is open (docs/APP-UI.md "Long lists").
    @State private var openLetter: String?
    /// A flat list (a search, another sort or pill) draws this many rows; Show more adds to it.
    @State private var flatShown = EntryList.flatFirst
    /// Sort Label's groups the user folded, by label ("none" for No label), kept on this device.
    @AppStorage("list.collapsedLabels") private var collapsedLabels = ""
    /// Passwords (everything but files) or Files, the file explorer.
    @State private var mode: ListMode = .passwords
    /// The folder the explorer shows ("" for the top).
    @State private var folder = ""
    /// The New folder / Rename sheet that is open.
    @State private var naming: FolderNaming?
    /// The folder whose Delete is being confirmed.
    @State private var deletingFolder: String?

    /// The filter is only offered while the vault holds a file, a code or an item.
    private var hasFiles: Bool { list.hasFiles }
    /// What each filter option would show (the pill applies; the search does not).
    private func count(_ f: EntryFilter) -> Int {
        let ids: Set<String>? = switch pill {
        case .all: nil
        case .shared: model.sharedIds
        case .decoy: model.decoyIds
        case .withMe: []
        }
        // Inside a pill's set a retired login counts by its kind (the decoy shows it).
        return model.listed.filter { e in
            (pill == .shared || FileTree.folder(e) == nil) && (ids.map { $0.contains(e.id) && f.matches(EntryList.unretired(e)) } ?? f.matches(e))
        }.count
    }
    private var visible: [Entry] { list.visible }

    /// What the list shows, sorted and sectioned once per change of the
    /// vault or of the search, sort, filter and pill: not at every redraw.
    private var list: ListCache.Rows {
        let key = ListCache.Key(version: model.contentsVersion, query: query, sort: sort, filter: filter, pill: pill,
                                mode: mode, used: model.recentUsed)
        return cache.rows(key) {
            // Files and notes live in the explorer; this side holds
            // everything else. A search here still finds notes, and `shared`
            // lists what other people get of every kind, files and notes too.
            let searching = !query.trimmingCharacters(in: .whitespaces).isEmpty
            let entries = model.listed.filter {
                pill == .shared || ($0.file == nil && (searching || !FileTree.isNote($0)))
            }
            let hasFiles = EntryFilter.offered(entries)
            let all = EntryList.visible(entries, query: query, sort: sort, filter: hasFiles ? filter : .all)
            let shown: [Entry] = switch pill {
            case .all: all
            case .shared: all.filter { model.sharedIds.contains($0.id) }
            // With "Use retired logins as decoy" the decoy's retired logins are listed here too.
            case .decoy: EntryList.visible(entries, query: query, sort: sort, filter: hasFiles ? filter : .all, only: model.decoyIds)
            case .withMe: []
            }
            let sections = sectioned ? EntryList.sections(shown) : []
            let letters = sections.reduce(0) { $0 + $1.rows.count } >= EntryList.indexFrom ? sections.map(\.letter) : []
            let recent = EntryList.recent(shown, used: model.recentUsed)
            return ListCache.Rows(visible: shown, recent: recent,
                                  // Sort Label keeps its order: Recent is not moved first, or the label groups would split.
                                  flat: sectioned || sort == .label || sort == .retired ? shown : EntryList.recentFirst(shown, recent),
                                  recentIds: Set(recent.map(\.id)),
                                  sections: sections, letters: letters, hasFiles: hasFiles)
        }
    }

    /// The "with me" sites the search leaves.
    private var sharedSites: [String] {
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        return (model.sharedSites ?? []).filter { q.isEmpty || $0.lowercased().contains(q) }
    }

    private var deleteTitle: String {
        "Delete folder \u{201C}\(FileTree.name(deletingFolder ?? ""))\u{201D}?"
    }
    /// What happens to what the folder holds: nothing is deleted.
    private var deleteMessage: String {
        let p = deletingFolder ?? ""
        let n = FileTree.count(in: p, model.contents.entries)
        let up = FileTree.parent(p).isEmpty ? "Files" : FileTree.name(FileTree.parent(p))
        if n == 0 { return "It is empty." }
        return (n == 1 ? "Its 1 item moves" : "Its \(n) items move") + " to \(up). Nothing is deleted."
    }

    /// "with me": one row per site, then per shared note, card, ID, Wi-Fi
    /// network, SSH key and file, names only, nothing to open; who shared
    /// them and Leave under them.
    @ViewBuilder private var sharedWithMe: some View {
        if let m = model.membership {
            Section {
                if model.sharedSitesMissing {
                    Text("Scan \(m.from)'s code again to see them").foregroundStyle(.secondary)
                } else if model.sharedSites != nil, sharedSites.isEmpty {
                    Text(query.isEmpty ? "Nothing shared yet" : "None found").foregroundStyle(.secondary)
                }
                ForEach(Array(sharedSites.enumerated()), id: \.offset) { Text($0.element) }
            } footer: {
                LeaveSharing(model: model, from: m.from)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.top, 8)
            }
        }
    }

    /// "+": Login, File, or one of the item kinds.
    private func addMenu<L: View>(@ViewBuilder label: () -> L) -> some View {
        Menu {
            if mode == .files {
                Button("New Note", systemImage: "note.text") { path.append(NotePage.newRoute) }
                Button("New Folder", systemImage: "folder.badge.plus") { naming = .new(in: folder) }
                Divider()
            }
            Button("Login", systemImage: "person.badge.key") { adding = true }
            Button("File", systemImage: "doc") { pickTarget = .file; picking = true }
            #if os(iOS)
            if CameraView.available { Button("Take Photo", systemImage: "camera") { takingPhoto = true } }
            #endif
            Button("Choose from Photos", systemImage: "photo") { choosingPhotos = true }
            // Notes live on the Files side, so they are added there.
            ForEach(Items.kinds.filter { $0.kind != "note" }) { k in
                Button(k.name, systemImage: ItemLook.symbol(k.kind)) { addingItem = k }
            }
            Divider()
            Button("Import Passwords…") { pickTarget = .passwords; picking = true }
            Button("Import Codes…") { model.codeImport = nil; importingCodes = true }
            Button("How to import", systemImage: "questionmark.circle") { help = .importing }
        } label: { label() }
        .accessibilityLabel("Add")
    }

    /// Add to decoy / Remove from decoy, for a login.
    @ViewBuilder private func decoyButton(_ e: Entry) -> some View {
        if e.file == nil {
            let on = model.decoyIds.contains(e.id)
            Button(on ? "Remove from decoy" : "Add to decoy") { model.setDecoy(e, !on) }
                .disabled(model.decoyFixed(e))
        }
    }

    /// Share / Stop sharing, for every entry that can be shared
    /// (`shareableKinds`): a login, note, card, ID, Wi-Fi network, SSH key
    /// or file. Neither while its kind is switched on in Settings, Sharing:
    /// it is shared anyway.
    @ViewBuilder private func shareButton(_ e: Entry) -> some View {
        if model.canShare(e), !model.kindShared(e) {
            let on = model.isMarkedShared(e)
            Button(on ? "Stop sharing" : "Share") { model.setShared(e, !on) }
        }
    }

    /// What both platforms' lists hold: the pill, pending saves, the rows.
    @ViewBuilder private var rows: some View {
        if mode == .files {
            // One row: where in the files this is (and the way back up), then
            // the side switch.
            HStack(spacing: 8) {
                if folder.isEmpty {
                    Text("Files").font(.headline)
                } else {
                    let up = FileTree.parent(folder)
                    Button { folder = up } label: {
                        Image(systemName: "chevron.left").font(.body.weight(.semibold))
                            .foregroundStyle(Palette.primary)
                            .frame(width: 28, height: 28)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.press)
                    .accessibilityLabel("Back to \(up.isEmpty ? "Files" : FileTree.name(up))")
                    // A file dropped here goes up a folder.
                    .fileDropTarget(up, model: model)
                    Text(FileTree.name(folder)).font(.headline).lineLimit(1).truncationMode(.middle)
                }
                Spacer(minLength: 8)
                ModeSwitch(mode: $mode)
            }
            .listRowSeparator(.hidden)
            FileExplorer(model: model, folder: $folder, query: query, naming: $naming,
                         deleting: $deletingFolder) { e in entryRow(e) }
        } else {
            passwordRows
        }
    }

    /// The passwords side: the pill, banners, pending saves, the rows.
    @ViewBuilder private var passwordRows: some View {
        // "<vault> | shared | decoy": the whole vault, what other people
        // get, or what a wrong name would show.
        HStack(spacing: 6) {
            Picker("Show", selection: $pill) {
                Text(model.vaultName).tag(ListPill.all)
                Text("shared").tag(ListPill.shared)
                Text("decoy").tag(ListPill.decoy)
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            .fixedSize()
            // Each pill's own help: the vault, sharing, or the decoy.
            let topic: HelpTopic = pill == .decoy ? .decoy : pill == .all ? .vault : .sharing
            HelpButton(topic: topic).id(topic)
            // Someone else's logins: apart from this vault's, at the right end.
            Spacer(minLength: 8)
            if model.membership != nil {
                WithMePill(on: pill == .withMe) { pill = pill == .withMe ? .all : .withMe }
            }
            // Passwords | Files, at the right end of the same row.
            ModeSwitch(mode: $mode)
        }
        .listRowSeparator(.hidden)
        if pill == .withMe { sharedWithMe }
        // How what is listed here is got while locked: holding Get.
        if pill == .decoy {
            Text(Draw.decoyGetLine)
                .font(.footnote).foregroundStyle(.secondary)
                .listRowSeparator(.hidden)
        }
        if pill == .shared {
            // Where sharing is run from: the share code, and who gets it.
            Section {
                Button { model.shareWithPhone() } label: { Label("Show share code", systemImage: "qrcode") }
                    #if os(iOS)
                    .buttonStyle(.borderless)
                    #endif
            }
            Section("Shared with") { SharedWithRows(model: model) }
        }
        if model.keyUnsaved && !model.openedWithEmergency { KeyUnsavedBanner(model: model) }
        else if model.backupDue { BackupDueBanner(model: model) }
        #if os(macOS)
        if let grant = model.agentGrant { AgentBanner(model: model, grant: grant) }
        #endif
        if !model.contents.pending.isEmpty {
            Section {
                NavigationLink(value: "pending") {
                    Label(EntryList.pendingTitle(model.contents.pending.count), systemImage: "exclamationmark.circle.fill")
                        .foregroundStyle(Palette.review)
                }
            }
        }
        if let f = model.fetching {
            Section { FetchProgress(fetching: f) }
        } else if model.loadingVault {
            Section {
                HStack(spacing: 10) {
                    ProgressView().controlSize(.small)
                    Text("Syncing with your other device…").foregroundStyle(.secondary)
                }
                .accessibilityElement(children: .combine)
            }
        }
        if model.quickBuilding {
            Section {
                HStack(spacing: 10) {
                    ProgressView().controlSize(.small)
                    Text("Preparing Get and AutoFill for these logins…").foregroundStyle(.secondary)
                }
                .accessibilityElement(children: .combine)
            }
        }
        if pill == .all { HealthListRow(health: model.health) }
        if sectioned {
            let recent = list.recent
            if !recent.isEmpty {
                Section {
                    ForEach(recent, id: \.id) { e in entryRow(e).id("recent:" + e.id) }
                } header: { RecentMark.header }
            }
            if list.letters.isEmpty {
                ForEach(list.sections) { sec in section(sec) }
            } else {
                // Long: the letters as tiles, and the open one's section under them.
                Section {
                    LetterTiles(sections: list.sections, open: $openLetter)
                }
                if openLetter == LetterTiles.all {
                    ForEach(list.sections) { sec in section(sec) }
                } else if let sec = list.sections.first(where: { $0.letter == openLetter }) {
                    section(sec)
                }
            }
        } else {
            // The Mac's grouped form draws every row at once: a short search in a big
            // vault would draw thousands at each keystroke. The first ones, then Show more.
            // Those in Recent first, each with the clock.
            // Recent is its own group, apart from the rest (docs/APP-UI.md "Recent groups").
            let all = list.flat
            let recentIds = list.recentIds
            let rows = Array(all.prefix(flatShown))
            let recentRows = rows.filter { recentIds.contains($0.id) }
            // Sort Label has no Recent group: every row is under its label, No label last.
            // Sort Retired neither: its rows are all under Retired.
            let grouped = sort == .label || sort == .retired
            if !recentRows.isEmpty && !grouped {
                Section {
                    ForEach(recentRows, id: \.id) { e in entryRow(e, recent: true).id("recent:" + e.id) }
                } header: { RecentMark.header }
            }
            if sort == .label {
                // Grouped by label in menu order, No label last; empty groups not shown.
                // A group folds and unfolds from its header.
                ForEach(EntryList.labelGroups(rows), id: \.label) { g in
                    let folded = isFolded(g.label)
                    Section {
                        if !folded {
                            ForEach(g.entries, id: \.id) { e in entryRow(e, recent: recentIds.contains(e.id)) }
                        }
                    } header: {
                        Button { setFolded(g.label, !folded) } label: {
                            HStack(spacing: 6) {
                                Image(systemName: "chevron.right")
                                    .rotationEffect(.degrees(folded ? 0 : 90))
                                    .font(.caption.weight(.semibold))
                                Text(loginLabelName(label: g.label))
                                Spacer()
                                Text("\(g.entries.count)").foregroundStyle(.secondary)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.press)
                        .accessibilityLabel("\(loginLabelName(label: g.label)), \(g.entries.count)")
                        .accessibilityHint(folded ? "Shows this label's logins" : "Hides this label's logins")
                    }
                }
            }
            if sort == .retired {
                // Retired logins (SPEC.md 6.28), apart under their own header, each with its date.
                Section {
                    ForEach(rows, id: \.id) { e in entryRow(e) }
                } header: {
                    HStack(spacing: 6) {
                        Image(systemName: "archivebox").font(.caption.weight(.semibold))
                        Text("Retired")
                        Spacer()
                        Text("\(all.count)").foregroundStyle(.secondary)
                    }
                    .accessibilityElement(children: .combine)
                } footer: {
                    Text(EntryList.retiredNote)
                }
            }
            if !grouped || all.count > flatShown {
                Section {
                    if !grouped {
                        ForEach(rows.filter { !recentIds.contains($0.id) }, id: \.id) { e in entryRow(e) }
                    }
                    if all.count > flatShown {
                        Button {
                            flatShown += EntryList.flatMore
                        } label: {
                            Label(EntryList.moreTitle(all.count - flatShown), systemImage: "chevron.down")
                        }
                        #if os(iOS)
                        .buttonStyle(.borderless)
                        #endif
                    }
                } header: {
                    if !recentRows.isEmpty && !grouped { Text("All") }
                }
            }
        }
    }

    /// One letter's section: its site rows and entries, under its letter.
    private func section(_ sec: ListSection) -> some View {
        Section {
            ForEach(sec.rows) { r in
                switch r {
                case .entry(let e): entryRow(e)
                case .site(let host, let logins): siteRow(host, logins)
                }
            }
        } header: {
            Text(sec.letter).id(sec.id)
        }
    }

    /// One entry's row: it opens the entry's detail. `recent`: the Recent clock by its name.
    @ViewBuilder private func entryRow(_ e: Entry, recent: Bool = false) -> some View {
        NavigationLink(value: e.id) {
            if let f = e.file {
                HStack(spacing: 10) {
                    Image(systemName: "doc").foregroundStyle(.secondary)
                    VStack(alignment: .leading, spacing: 2) {
                        RecentMark.after(recent) { Text(f.label) }
                        Text(EntryList.fileSummary(f)).font(.caption).foregroundStyle(.secondary)
                    }
                }
            } else if let item = e.item {
                HStack(spacing: 10) {
                    Image(systemName: ItemLook.symbol(item.kind)).foregroundStyle(.secondary)
                        .frame(width: 22)
                    VStack(alignment: .leading, spacing: 2) {
                        RecentMark.after(recent) { Text(Items.title(item)) }
                        Text(ItemLook.subtitle(item)).font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 8)
                    if model.decoyIds.contains(e.id) { DecoyLabel() }
                }
            } else {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        RecentMark.after(recent) { Text(e.host.isEmpty ? "—" : Sites.shown(e.host)) }
                        Text(e.username).font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 8)
                    if e.retiredAt != 0 { DecoyLabel(text: EntryList.retiredTag(e.retiredAt), spoken: EntryList.retiredTag(e.retiredAt), color: Palette.onSurfaceVariant) }
                    if e.passkey != nil || model.folded.of[e.id] != nil {
                        Image(systemName: "person.badge.key.fill").foregroundStyle(.secondary)
                            .accessibilityLabel("Passkey")
                    }
                    if model.sharedIds.contains(e.id) { DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared) }
                    if model.decoyIds.contains(e.id) { DecoyLabel() }
                }
            }
        }
        .swipeActions(edge: .trailing) {
            decoyButton(e).tint(Palette.review)
            shareButton(e).tint(Palette.primary)
        }
        .contextMenu {
            shareButton(e)
            decoyButton(e)
            if FileTree.folder(e) != nil { moveMenu(e) }
        }
        .fileDraggable(e)
    }

    /// Move to: the top or any folder, for a file or note.
    private func moveMenu(_ e: Entry) -> some View {
        MoveToMenu(model: model, entry: e)
    }

    /// One site's logins as one row: it opens the site page.
    private func siteRow(_ host: String, _ logins: [Entry]) -> some View {
        NavigationLink(value: ListRow.siteRoute(host)) {
            VStack(alignment: .leading, spacing: 2) {
                Text(host)
                Text("\(logins.count) accounts").font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    private func isFolded(_ label: String) -> Bool {
        collapsedLabels.split(separator: ",").contains(Substring(label.isEmpty ? "none" : label))
    }

    private func setFolded(_ label: String, _ on: Bool) {
        let key = label.isEmpty ? "none" : label
        var set = Set(collapsedLabels.split(separator: ",").map(String.init))
        if on { set.insert(key) } else { set.remove(key) }
        collapsedLabels = set.sorted().joined(separator: ",")
    }

    /// Long lists (docs/APP-UI.md): Recent, letter sections, site rows and
    /// the index, with sort Name, no search and the whole vault.
    private var sectioned: Bool {
        sort == .name && query.trimmingCharacters(in: .whitespaces).isEmpty && pill == .all
    }

    /// The rows. The Mac shows them as a grouped form so they sit inset with
    /// margins and rounded corners, like the iPhone's list.
    @ViewBuilder private var plainList: some View {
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
            plainList
            .overlay {
                if model.contents.entries.isEmpty && pill != .withMe && mode == .passwords
                    && model.fetching == nil && !model.loadingVault {
                    Text("Nothing here yet").foregroundStyle(.secondary)
                }
            }
            // Room under the last row, so the floating + never covers it.
            .contentMargins(.bottom, 84, for: .scrollContent)
            .overlay(alignment: .bottomTrailing) {
                // The one +: always at the bottom right, over the list.
                addMenu { FloatingPlus() }
                    .menuStyle(.button)
                    .buttonStyle(.plain)
                    .menuIndicator(.hidden)
                    .fixedSize()
                    .padding(20)
            }
            .onChange(of: mode) { _, m in model.fileFolder = m == .files ? folder : "" }
            .onChange(of: folder) { _, f in model.fileFolder = mode == .files ? f : "" }
            .searchable(text: $query)
            .onChange(of: pill) { _, p in if p == .withMe && model.sharedSites == nil { model.loadSharedSites() } }
            .onChange(of: model.membership) { _, m in if m == nil && pill == .withMe { pill = .all } }
            .navigationTitle("Vulti")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .navigationDestination(for: String.self) { id in
                if id == "pending" {
                    PendingList(model: model)
                } else if id == HealthPage.route {
                    HealthPage(model: model, health: model.health, path: $path)
                } else if id == HealthPage.reusedRoute || id == HealthPage.weakRoute {
                    HealthLoginsPage(model: model, health: model.health, weak: id == HealthPage.weakRoute)
                } else if id == NotePage.newRoute {
                    NotePage(model: model, entry: nil, path: $path)
                } else if id.hasPrefix("site:") {
                    SitePage(model: model, site: String(id.dropFirst(5)))
                } else if let e = model.contents.entries.first(where: { $0.id == id }) {
                    Group {
                    if let f = e.file {
                        FileDetail(model: model, entry: e, file: f, path: $path)
                    } else if let item = e.item, item.kind == "note" {
                        NotePage(model: model, entry: e, path: $path)
                    } else if let item = e.item {
                        ItemDetail(model: model, entry: e, item: item, path: $path)
                    } else {
                        EntryDetail(model: model, entry: e, path: $path)
                    }
                    }
                    .onAppear { model.noteUsed(e) }
                } else {
                    Text("Deleted").foregroundStyle(.secondary)
                }
            }
            .toolbar {
                ToolbarItem(placement: .navigation) {
                    Button { model.lock() } label: {
                        Label("Lock", systemImage: "lock").labelStyle(.titleAndIcon)
                    }
                    .vultiAction()
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    if mode == .passwords {
                    Menu {
                        Picker("Sort", selection: $sort) {
                            ForEach(EntrySort.shown(model.contents.entries, current: sort)) { Text($0.rawValue).tag($0) }
                        }
                        .pickerStyle(.inline)
                    } label: { Image(systemName: "arrow.up.arrow.down") }
                    .vultiMenu()
                    .accessibilityLabel("Sort")
                    if hasFiles && sort != .retired {
                        Menu {
                            Picker("Show", selection: $filter) {
                                ForEach(EntryFilter.shown(model.contents.entries, current: filter).filter { $0 != .files && $0 != .notes }) {
                                    Text("\($0.label) (\(count($0)))").tag($0)
                                }
                            }
                            .pickerStyle(.inline)
                        } label: { Image(systemName: "line.3.horizontal.decrease.circle") }
                        .vultiMenu()
                        .accessibilityLabel("Show")
                    }
                    }
                    // The Inbox: here, who is connected (nothing waits in an unlocked vault).
                    InboxButton(model: model).vultiAction()
                    Button { settings = true } label: { Image(systemName: "gearshape") }
                        .vultiAction()
                        .accessibilityLabel("Settings")
                }
            }
            .safeAreaInset(edge: .bottom) {
                Group {
                    // Opened with the key there is no link to speak of: the bar says that instead.
                    if model.openedWithEmergency {
                        EmergencyStatus(model: model)
                    } else {
                        // A tap shows the unlock code again, for another device to open too.
                        Button { model.showLinkCode() } label: {
                            LinkStatus(linkedTo: model.linkedTo, lastSync: model.lastSync)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.press)
                        .accessibilityHint("Shows the code your other device scans to open")
                    }
                }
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
        .sheet(item: $addingItem) { k in
            // After Save the list shows the item and opens its detail.
            ItemForm(model: model, kind: k, editing: nil) { id in path = [id] }.vultiTheme()
        }
        .sheet(isPresented: $settings) { SettingsView(model: model).vultiTheme() }
        .sheet(item: $model.inboxList) { InboxSheet(model: model, list: $0).vultiTheme() }
        .sheet(item: $naming) { FolderNameSheet(model: model, naming: $0).vultiTheme() }
        .confirmationDialog(deleteTitle, isPresented: Binding(get: { deletingFolder != nil },
                                                              set: { if !$0 { deletingFolder = nil } }),
                            titleVisibility: .visible) {
            Button("Delete Folder", role: .destructive) {
                if let p = deletingFolder { model.deleteFolder(p) }
                deletingFolder = nil
            }
        } message: {
            Text(deleteMessage)
        }
        // A new search, sort, filter or pill starts again from the first rows.
        .onChange(of: query) { _, _ in flatShown = EntryList.flatFirst }
        .onChange(of: sort) { _, _ in flatShown = EntryList.flatFirst }
        .onChange(of: filter) { _, _ in flatShown = EntryList.flatFirst }
        .onChange(of: pill) { _, _ in flatShown = EntryList.flatFirst }
        .onChange(of: model.contentsVersion) { _, _ in
            // The open folder went away (renamed or deleted elsewhere): back to the top.
            if !folder.isEmpty && !model.fileFolders.contains(folder) { folder = "" }
        }
        .sheet(item: $help) { HelpSheet(topic: $0).vultiTheme() }
        .sheet(item: $model.codeDraft) { AddCodeSheet(model: model, draft: $0).vultiTheme() }
        // Save 2FA code from the browser: the login's detail, code showing.
        .onChange(of: model.openEntry) { _, id in
            guard let id else { return }
            path = [id]
            model.openEntry = nil
        }
        // Filling in browsers: once, after the first unlock on this device.
        .helpOnce(.autofill)
        .sheet(item: $model.importDraft) { d in ImportSheet(model: model, draft: d).vultiTheme() }
        .sheet(isPresented: $importingCodes) { CodeImportSheet(model: model).vultiTheme() }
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
        .modifier(PhotoSources(model: model, choosing: $choosingPhotos, taking: $takingPhoto))
        // Another device's ask to scan locks and opens the scanner only while nothing here is in use.
        .onChange(of: inUse, initial: true) { _, v in model.vaultListInUse = v }
        .onDisappear { model.vaultListInUse = false }
    }

    /// An entry or page open, a search typed, a sheet, picker or dialog up:
    /// not at rest (`AppModel.vaultListInUse`).
    private var inUse: Bool {
        !query.isEmpty || !path.isEmpty || adding || addingItem != nil || picking || importingCodes || choosingPhotos
            || takingPhoto || settings || help != nil || naming != nil || deletingFolder != nil
    }
}

/// Marks a row that also shows in the decoy vault (or, with "shared",
/// one that other people get).
struct DecoyLabel: View {
    var text = "decoy"
    var spoken = "In decoy"
    var color = Palette.decoy
    var body: some View {
        Text(text)
            .font(.caption2.weight(.semibold))
            .padding(.horizontal, 7).padding(.vertical, 2)
            .foregroundStyle(color)
            .background(color.opacity(0.15), in: Capsule())
            .accessibilityLabel(spoken)
    }
}

/// The small clock by a login in Recent (docs/APP-UI.md "Recent"), in
/// every list of logins.
struct RecentMark: View {
    static let symbol = "clock.arrow.circlepath"
    var body: some View {
        Image(systemName: Self.symbol)
            .font(.caption)
            .foregroundStyle(Palette.primary)
            .accessibilityLabel("Recent")
    }

    /// The Recent group's header (docs/APP-UI.md "Recent groups"): every
    /// list that shows Recent shows it as its own group, apart from All.
    static var header: some View { Label("Recent", systemImage: symbol) }

    /// `text` with the clock after it when `recent`.
    @ViewBuilder static func after<T: View>(_ recent: Bool, @ViewBuilder _ text: () -> T) -> some View {
        if recent {
            HStack(spacing: 6) { text(); RecentMark() }
        } else {
            text()
        }
    }
}

/// "with me": its own capsule at the right end of the pill row, gold when on.
struct WithMePill: View {
    let on: Bool
    let tap: () -> Void
    var body: some View {
        Button(action: tap) {
            Text("with me")
                .font(.callout.weight(.medium))
                .padding(.horizontal, 12).padding(.vertical, 5)
                .foregroundStyle(on ? Palette.onPrimary : Palette.primary)
                .background(Capsule().fill(on ? Palette.primary : Color.clear))
                .overlay(Capsule().stroke(Palette.primary, lineWidth: 1))
                .contentShape(Capsule())
        }
        .buttonStyle(.press)
        .accessibilityAddTraits(on ? .isSelected : [])
        .animation(.smooth(duration: 0.2), value: on)
    }
}

// MARK: files

/// New folder (inside a folder) or Rename (of a folder).
enum FolderNaming: Identifiable {
    case new(in: String)
    case rename(String)
    var id: String {
        switch self {
        case .new(let p): "new:" + p
        case .rename(let p): "rename:" + p
        }
    }
}

/// The file explorer (docs/APP-UI.md "Files"): the way back up, the
/// folders inside this one, then its files. A search looks in every folder.
struct FileExplorer<Row: View>: View {
    @ObservedObject var model: AppModel
    @Binding var folder: String
    let query: String
    @Binding var naming: FolderNaming?
    @Binding var deleting: String?
    @ViewBuilder let row: (Entry) -> Row

    var body: some View {
        let entries = model.contents.entries
        if !query.trimmingCharacters(in: .whitespaces).isEmpty {
            let found = FileTree.search(entries, query)
            Section {
                if found.isEmpty { Text("None found").foregroundStyle(.secondary) }
                ForEach(found, id: \.id) { e in row(e) }
            }
        } else {
            let folders = FileTree.subfolders(of: folder, in: model.fileFolders)
            let files = FileTree.files(in: folder, entries)
            Section {
                ForEach(folders, id: \.self) { p in folderRow(p, entries) }
                ForEach(files, id: \.id) { e in row(e) }
                if folders.isEmpty && files.isEmpty {
                    Text(folder.isEmpty ? "No files yet" : "This folder is empty").foregroundStyle(.secondary)
                }
            }
        }
    }

    /// One folder: open it; Rename and Delete from its menu or a swipe.
    private func folderRow(_ p: String, _ entries: [Entry]) -> some View {
        let n = FileTree.count(in: p, entries)
        return Button { folder = p } label: {
            HStack(spacing: 10) {
                Image(systemName: "folder.fill").foregroundStyle(Palette.primary).frame(width: 22)
                Text(FileTree.name(p)).foregroundStyle(Palette.onSurface)
                Spacer(minLength: 8)
                Text(n == 1 ? "1 item" : "\(n) items").font(.caption).foregroundStyle(.secondary)
                Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundStyle(.tertiary)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.press)
        .fileDropTarget(p, model: model)
        .accessibilityIdentifier("folder-" + p)
        .swipeActions(edge: .trailing) {
            Button("Delete") { deleting = p }.tint(Palette.error)
            Button("Rename") { naming = .rename(p) }.tint(Palette.primary)
        }
        .contextMenu {
            Button("Rename…", systemImage: "pencil") { naming = .rename(p) }
            Button("Delete", systemImage: "trash", role: .destructive) { deleting = p }
        }
    }
}

/// Move to: the top or any folder, for a file or note.
struct MoveToMenu: View {
    @ObservedObject var model: AppModel
    let entry: Entry

    var body: some View {
        Menu("Move to", systemImage: "folder") {
            ForEach(model.moveTargets, id: \.self) { p in
                Button(p.isEmpty ? "Files" : p) { model.moveFile(entry, to: p) }
                    .disabled(p == FileTree.folder(entry))
            }
        }
    }
}

/// Dragging a file onto a folder (docs/APP-UI.md "Files"): the drag
/// carries only the file's id, so nothing of the file leaves the vault.
enum FileDrag {
    static let prefix = "vulti-file:"
    static func payload(_ e: Entry) -> String { prefix + e.id }
    static func id(_ s: String) -> String? { s.hasPrefix(prefix) ? String(s.dropFirst(prefix.count)) : nil }
}

extension View {
    /// A file's row can be dragged onto a folder; other rows can't.
    @ViewBuilder func fileDraggable(_ e: Entry) -> some View {
        if FileTree.folder(e) != nil {
            draggable(FileDrag.payload(e)) {
                Label(FileTree.label(e), systemImage: FileTree.isNote(e) ? "note.text" : "doc")
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 10))
            }
        } else {
            self
        }
    }

    /// A folder (or the way up) a dragged file can be dropped on: it moves there.
    func fileDropTarget(_ folder: String, model: AppModel) -> some View {
        modifier(FileDropTarget(folder: folder, model: model))
    }
}

private struct FileDropTarget: ViewModifier {
    let folder: String
    @ObservedObject var model: AppModel
    @State private var over = false

    func body(content: Content) -> some View {
        content
            .background(RoundedRectangle(cornerRadius: 8).fill(Palette.primary.opacity(over ? 0.14 : 0)).padding(-4))
            .dropDestination(for: String.self) { items, _ in
                let ids = Set(items.compactMap(FileDrag.id))
                let files = model.contents.entries.filter { ids.contains($0.id) && (FileTree.folder($0) ?? folder) != folder }
                for e in files { model.moveFile(e, to: folder) }
                return !files.isEmpty
            } isTargeted: { over = $0 }
            .animation(.smooth(duration: 0.15), value: over)
    }
}

/// New Folder / Rename Folder: one name. A name already in this folder is refused.
struct FolderNameSheet: View {
    @ObservedObject var model: AppModel
    let naming: FolderNaming
    @Environment(\.dismiss) private var dismiss
    @State private var name: String
    @State private var taken = false

    init(model: AppModel, naming: FolderNaming) {
        self.model = model
        self.naming = naming
        if case .rename(let p) = naming { _name = State(initialValue: FileTree.name(p)) } else { _name = State(initialValue: "") }
    }

    private var isNew: Bool { if case .new = naming { true } else { false } }

    var body: some View {
        NavigationStack {
            Form {
                TextField("Folder name", text: $name)
                    .onSubmit(done)
                    .onChange(of: name) { _, _ in taken = false }
                if taken {
                    Text("There is already a folder with that name here.").foregroundStyle(Palette.error)
                }
            }
            .formStyle(.grouped)
            .navigationTitle(isNew ? "New Folder" : "Rename Folder")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(isNew ? "Create" : "Rename", action: done)
                        .disabled(name.trimmingCharacters(in: .whitespaces).isEmpty)
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 360, minHeight: 180)
        #endif
    }

    private func done() {
        guard !name.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        let ok: String? = switch naming {
        case .new(let parent): model.newFolder(name, in: parent)
        case .rename(let p): model.renameFolder(p, to: name)
        }
        if ok == nil { taken = true } else { dismiss() }
    }
}

/// The round + at the bottom right of the list.
struct FloatingPlus: View {
    var body: some View {
        Image(systemName: "plus")
            .font(.title2.weight(.semibold))
            .foregroundStyle(Palette.onPrimary)
            .frame(width: 56, height: 56)
            .background(Circle().fill(Palette.primary))
            .shadow(color: .black.opacity(0.25), radius: 6, y: 3)
            .contentShape(Circle())
            .accessibilityLabel("Add")
    }
}

/// The list's two sides: logins and items, or the file explorer.
enum ListMode: Hashable { case passwords, files }

enum ListPill: Hashable {
    /// `withMe`: the sites someone shared with this device (names only).
    case all, shared, decoy, withMe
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
    /// The passkey entry "Remove passkey" asks about.
    @State private var removing: Entry?

    var body: some View {
        Form { Group {
            // Retired (SPEC.md 6.28): said first, with Restore.
            if entry.retiredAt > 0 {
                Section {
                    HStack {
                        Text("Retired \(Date(timeIntervalSince1970: TimeInterval(entry.retiredAt)).formatted(date: .abbreviated, time: .omitted))")
                        Spacer()
                        Button("Restore") { model.setRetired(entry, false) }.vultiAction()
                    }
                }
            }
            if let pk = entry.passkey {
                Section {
                    LabeledContent("Account", value: pk.userName.isEmpty ? "—" : pk.userName)
                    LabeledContent("Site", value: pk.rpId)
                } header: {
                    Label("Passkey", systemImage: "person.badge.key.fill")
                } footer: {
                    Text("When \(pk.rpId) asks for a passkey, choose Vulti and confirm it is you. Works while locked, on each device that has synced it.")
                }
            }
            // A passkey for this login, kept as its own entry and shown here (`passkeyFolds`).
            ForEach(model.folded.of[entry.id] ?? [], id: \.id) { p in
                if let pk = p.passkey {
                    Section {
                        LabeledContent("Passkey stored", value: pk.rpId)
                        Button("Remove passkey", role: .destructive) { removing = p }.vultiDestructive()
                    } header: {
                        Label("Passkey", systemImage: "person.badge.key.fill")
                    } footer: {
                        Text("When \(pk.rpId) asks for a passkey, choose Vulti and confirm it is you. Works while locked, on each device that has synced it.")
                    }
                }
            }
            if !(entry.username.isEmpty && entry.password.isEmpty) && !(entry.passkey != nil && entry.password.isEmpty) {
                Section {
                    CopyRow(label: "Username", value: entry.username)
                    CopyRow(label: "Password", value: entry.password, secret: true)
                }
            }
            if let totp = entry.totp {
                Section { TotpRow(totp: totp) }
            }
            if let f = entry.secondFactor {
                Section {
                    LabeledContent("Other two-factor",
                                   value: [secondFactorLabel(method: f.method), f.detail].filter { !$0.isEmpty }.joined(separator: " · "))
                }
            }
            // Label (SPEC.md 6.29): changed here, saved straight away.
            if entry.file == nil && entry.item == nil {
                Section {
                    LabelPicker(label: Binding(get: { entry.label }, set: { model.setLabel(entry, $0) }),
                                entries: model.contents.entries)
                }
            }
            HealthSection(health: model.health, entry: entry, retire: { retire() })
            UsageSection(model: model, id: entry.id)
            if entry.passkey == nil || !entry.password.isEmpty { OpenSiteSection(entry: entry) }
            if !entry.notes.isEmpty {
                Section("Notes") { Text(entry.notes).textSelection(.enabled) }
            }
            if !entry.passwordHistory.isEmpty {
                PasswordHistorySection(history: entry.passwordHistory)
            }
            if model.canShare(entry) { SharedSwitch(model: model, entry: entry) }
            Section {
                Toggle("Show in decoy", isOn: Binding(get: { model.decoyIds.contains(entry.id) },
                                                      set: { model.setDecoy(entry, $0) }))
                    // A retired login while "Use retired logins as decoy" is on.
                    .disabled(model.decoyFixed(entry))
            } footer: {
                Text("The decoy vault opens when any other vault name is typed.")
            }
            if entry.createdAt > 0 || (model.usedBefore[entry.id] ?? 0) > 0 {
                Section {
                    Text(Dates.addedAndUsed(entry.createdAt, model.usedBefore[entry.id]))
                        .foregroundStyle(.secondary)
                }
            }
            Section {
                // Retire (SPEC.md 6.28): the account is gone or unused; it leaves the list, Get and AutoFill.
                if entry.retiredAt == 0 && entry.passkey == nil {
                    Button("Retire", systemImage: "archivebox") { retire() }.vultiAction()
                }
                Button("Delete", role: .destructive) { confirmDelete = true }.vultiDestructive()
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(entry.host.isEmpty ? "—" : Sites.shown(entry.host))
        .toolbar {
            // A passkey's site and account are the site's, not for editing.
            if entry.passkey == nil {
                ToolbarItem(placement: .primaryAction) { Button("Edit") { editing = true }.vultiAction() }
            }
        }
        .sheet(isPresented: $editing) { EntryForm(model: model, editing: entry, draft: nil, locked: false).vultiTheme() }
        .confirmationDialog("Delete \(entry.host)?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                model.delete(entry)
                if !path.isEmpty { path.removeLast() }
            }
        } message: {
            if model.folded.of[entry.id] != nil { Text("Its passkey stays in the vault as its own entry.") }
        }
        .confirmationDialog("Remove the passkey?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
                            titleVisibility: .visible) {
            Button("Remove passkey", role: .destructive) {
                if let p = removing { model.delete(p) }
                removing = nil
            }
        } message: {
            Text("You can no longer sign in to \(removing?.passkey?.rpId ?? entry.host) with it. The password stays.")
        }
    }
}

/// A login's Label picker (SPEC.md 6.29): No label, then the built-ins and
/// the labels `entries` use in menu order, by name, then "Your own…", which
/// asks for a label of the user's own.
struct LabelPicker: View {
    @Binding var label: String
    let entries: [Entry]
    @State private var asking = false
    @State private var typed = ""
    /// The tag of "Your own…": no label can be it (a label has no control characters).
    private static let own = "\u{1}own"

    var body: some View {
        let menu = EntryList.labelChoices(entries.filter { !$0.deleted })
        Picker("Label", selection: Binding(get: { label }, set: { v in
            if v == Self.own { typed = ""; asking = true } else { label = v }
        })) {
            Text(loginLabelName(label: "")).tag("")
            ForEach(menu, id: \.self) { l in Text(loginLabelName(label: l)).tag(l) }
            if !label.isEmpty && !menu.contains(label) { Text(loginLabelName(label: label)).tag(label) }
            Text("Your own…").tag(Self.own)
        }
        .alert("Your own label", isPresented: $asking) {
            TextField("Label", text: $typed)
            Button("Cancel", role: .cancel) {}
            Button("Use") { if let l = cleanLabel(text: typed), !l.isEmpty { label = l } }
                .disabled(cleanLabel(text: typed)?.isEmpty ?? true)
        } message: {
            Text("24 characters at most.")
        }
    }
}

extension EntryDetail {
    /// Retire, then back to the list, where it no longer shows.
    func retire() {
        model.setRetired(entry, true)
        if !path.isEmpty { path.removeLast() }
    }
}

/// A login's uses (SPEC.md 6.28): "Used 23 times · mostly on iPhone", how
/// many in the last 90 days, and a bar a month for the last 12. Nothing
/// when no use was counted.
struct UsageSection: View {
    @ObservedObject var model: AppModel
    let id: String

    var body: some View {
        if let (u, line) = model.usage(id), u.total > 0, let line {
            Section("Use") {
                VStack(alignment: .leading, spacing: 4) {
                    Text(line)
                    Text(u.recent == 0 ? "None in the last 90 days" : "\(u.recent) in the last 90 days")
                        .font(.callout).foregroundStyle(.secondary)
                    UsageBars(months: u.months.map(Int.init)).padding(.top, 6)
                }
            }
        }
    }
}

/// A bar a month, the current month last, scaled to the busiest; months without a use are a thin line.
struct UsageBars: View {
    let months: [Int]
    var body: some View {
        let top = max(months.max() ?? 0, 1)
        GeometryReader { g in
            HStack(alignment: .bottom, spacing: 4) {
                ForEach(Array(months.enumerated()), id: \.offset) { _, c in
                    RoundedRectangle(cornerRadius: 1.5)
                        .fill(c == 0 ? Palette.outlineVariant : Palette.primary)
                        .frame(height: c == 0 ? 2 : max(3, g.size.height * CGFloat(c) / CGFloat(top)))
                }
            }
            .frame(maxHeight: .infinity, alignment: .bottom)
        }
        .frame(height: 40)
        .accessibilityElement()
        .accessibilityLabel("Uses per month, last 12 months: \(months.map(String.init).joined(separator: ", "))")
    }
}

/// On a login's detail: its login page, if it has one, and "Open site",
/// which opens that page, or https://<site>/ without one.
struct OpenSiteSection: View {
    let entry: Entry
    @Environment(\.openURL) private var openURL

    var body: some View {
        if let s = openSiteUrl(host: entry.host, loginUrl: entry.loginUrl), let url = URL(string: s) {
            Section {
                if let page = entry.loginUrl {
                    LabeledContent("Login page") {
                        Text(page).lineLimit(1).truncationMode(.middle).textSelection(.enabled)
                    }
                }
                Button { openURL(url) } label: { Label("Open site", systemImage: "safari") }
                    .buttonStyle(.borderless)
                    .foregroundStyle(Palette.primary)
            }
        }
    }
}

/// "Password history": the login's earlier passwords, folded away until
/// opened; each masked until revealed, with Copy.
struct PasswordHistorySection: View {
    let history: [PastPassword]
    @State private var open = false

    var body: some View {
        Section {
            DisclosureGroup(isExpanded: $open) {
                ForEach(Array(history.enumerated()), id: \.offset) { _, p in
                    CopyRow(label: EntryList.replacedLine(p), value: p.password, secret: true)
                }
            } label: {
                Text("Password history (\(history.count))")
            }
        } footer: {
            Text("Earlier passwords of this login. Only the current one is filled, shared or shown in the decoy.")
        }
    }
}

/// Add (locked or unlocked) and Edit.
struct EntryForm: View {
    @ObservedObject var model: AppModel
    let editing: Entry?
    let draft: AddDraft?
    /// Locked Add: no Quick access and no one-time code.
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
    @State private var totp: Totp?
    /// Two-factor that is not a code here (SPEC.md 6.28): "" for none.
    @State private var factorMethod = ""
    @State private var factorDetail = ""
    /// The login's label (SPEC.md 6.29): "" for No label.
    @State private var label = ""
    @State private var addingCode = false
    @State private var codeError: String?
    @State private var scanning = false
    /// Generate was pressed: show its options under the password.
    @State private var generated = false
    // Generator options, kept between forms (a site's rules tend to repeat).
    @AppStorage("generator.words") private var genWords = 3
    /// Add's "Save to": the shared logins rather than this device's own vault. Kept for the next Add.
    @AppStorage("saveTo.shared") private var saveToShared = false
    @AppStorage("generator.digits") private var genDigits = true
    @AppStorage("generator.special") private var genSpecial = true

    private var genStyle: PasswordStyle {
        PasswordStyle(words: UInt8(clamping: min(max(genWords, 2), 5)), digits: genDigits, special: genSpecial)
    }

    private func generate() {
        guard let p = try? generatePassword(style: genStyle) else { return }
        password = p
        reveal = true
        generated = true
    }

    var body: some View {
        NavigationStack {
            Form { Group {
                if let from = saveToChoice {
                    Picker("Save to", selection: $saveToShared) {
                        Text("My vault").tag(false)
                        Text("Shared by \(from)").tag(true)
                    }
                }
                if lockedEdit {
                    // A locked Edit stays on its site: changing the site
                    // would be a different login.
                    LabeledContent("Site", value: site)
                    TextField("Username", text: $username).plainEntry()
                        #if os(iOS)
                        .textContentType(.username)
                        #endif
                } else {
                TextField("Site", text: $site).plainEntry()
                    #if os(iOS)
                    .keyboardType(.URL)
                    #endif
                TextField("Username", text: $username).plainEntry()
                    #if os(iOS)
                    .textContentType(.username)
                    #endif
                }
                HStack {
                    Group {
                        if reveal { TextField("Password", text: $password) } else { SecureField("Password", text: $password) }
                    }
                    .plainEntry()
                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(reveal ? "Hide" : "Reveal")
                    Button(action: generate) { Image(systemName: "wand.and.stars") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(generated ? "Generate another" : "Generate password")
                        .help("Generate password")
                }
                if generated {
                    Stepper("\(genWords) words", value: $genWords, in: 2...5)
                        .onChange(of: genWords) { _, _ in generate() }
                    Toggle("Numbers", isOn: $genDigits)
                        .onChange(of: genDigits) { _, _ in generate() }
                    Toggle("Special character", isOn: $genSpecial)
                        .onChange(of: genSpecial) { _, _ in generate() }
                    Text(passwordStrength(style: genStyle) + " Turn off what a site does not allow; add a word to make up for it.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                TextField("Notes", text: $notes, axis: .vertical).lineLimit(3...6)
                if !locked {
                    LabelPicker(label: $label, entries: model.contents.entries)
                    Toggle("Quick access", isOn: $quick)
                    Section("One-time code") { oneTimeCodeSection }
                    Section("Other two-factor") {
                        Picker("Method", selection: $factorMethod) {
                            Text("None").tag("")
                            ForEach(secondFactorMethods(), id: \.self) { m in Text(secondFactorLabel(method: m)).tag(m) }
                        }
                        if !factorMethod.isEmpty {
                            TextField(factorDetailLabel, text: $factorDetail)
                                .autocorrectionDisabled()
                        }
                    }
                }
                if lockedEdit {
                    Section { EmptyView() } footer: { Text("Approve at next unlock.") }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(lockedEdit ? "Edit" : "")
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
        .sheet(isPresented: $addingCode) {
            TotpManualSheet(issuer: site, account: username) { setCode($0) }.vultiTheme()
        }
        #if os(iOS)
        .fullScreenCover(isPresented: $scanning) { totpScan }
        #else
        .sheet(isPresented: $scanning) { totpScan.vultiTheme() }
        #endif
    }

    private var totpScan: some View {
        TotpScanSheet { text in
            scanning = false
            if let t = TotpInput.parse(text, issuer: site, account: username) { setCode(t) }
            else { codeError = "That QR isn't a one-time-code setup code." }
        }
    }

    /// The "One-time code" rows: a live preview with Remove once set, or the
    /// ways to add one (scan the site's QR, or enter a setup key).
    @ViewBuilder private var oneTimeCodeSection: some View {
        if let totp {
            TotpRow(totp: totp)
            // By default a code shows only with two of the vault's devices
            // (SPEC.md 6.23); on, it is whole on each device, as before.
            Toggle("Code on one device", isOn: Binding(get: { totp.alone }, set: { self.totp?.alone = $0 }))
            Button("Remove code", role: .destructive) { self.totp = nil }
        } else {
            Button { codeError = nil; scanning = true } label: { Label("Scan QR code", systemImage: "qrcode.viewfinder") }
            Button { codeError = nil; addingCode = true } label: { Label("Enter setup key", systemImage: "key") }
            if let codeError {
                Text(codeError).font(.caption).foregroundStyle(Palette.error)
            }
        }
    }

    private func setCode(_ t: Totp) {
        totp = t
        codeError = nil
        // Help the standalone case: fill empty site/username from the code.
        if site.trimmingCharacters(in: .whitespaces).isEmpty, !t.issuer.isEmpty { site = t.issuer }
        if username.trimmingCharacters(in: .whitespaces).isEmpty, !t.account.isEmpty { username = t.account }
    }

    /// Locked Edit of a found login (not a new one).
    private var lockedEdit: Bool { locked && draft?.editing == true }

    /// Locked Add on a device with its own vault and logins someone shared
    /// with it: their name, for "Save to". Nil: no choice.
    private var saveToChoice: String? {
        guard locked, !lockedEdit, model.hasMain, let m = model.membership else { return nil }
        return m.from
    }

    private var canSave: Bool {
        if lockedEdit, let d = draft {
            let changed = password != d.password || username != d.username || notes != d.notes
            return !password.isEmpty && changed
        }
        let hasSite = !site.trimmingCharacters(in: .whitespaces).isEmpty
        return locked ? hasSite && !password.isEmpty : hasSite || !notes.isEmpty
    }

    private var factorDetailLabel: String {
        switch factorMethod {
        case "sms": "Phone number"
        case "email": "Email address"
        case "app": "Which app"
        case "key": "Which key"
        default: "How"
        }
    }

    private var secondFactor: SecondFactor? {
        factorMethod.isEmpty ? nil
            : SecondFactor(method: factorMethod, detail: factorDetail.trimmingCharacters(in: .whitespaces))
    }

    private func fill() {
        if let f = editing?.secondFactor { factorMethod = f.method; factorDetail = f.detail }
        if let e = editing {
            // The full login address when there is one: Site is where the login is.
            site = e.loginUrl ?? e.host; username = e.username; password = e.password; notes = e.notes; quick = e.quick; totp = e.totp
            label = e.label
        } else if let d = draft {
            site = d.loginPage.isEmpty ? d.site : d.loginPage
            username = d.username; password = d.password; notes = d.notes
            if let t = d.totp { totp = t }
        }
    }

    private func save() {
        if let e = editing {
            var x = EntryList.edited(e, site: site, username: username, password: password, notes: notes,
                                     quick: quick, totp: totp, loginPage: site, label: label)
            x.secondFactor = secondFactor
            model.save(x)
            close(saved: true)
            return
        }
        saving = true
        Task {
            let ok = await model.add(site: site, username: username, password: password,
                                     notes: notes, quick: locked ? true : quick,
                                     totp: locked ? (lockedEdit ? totp : nil) : totp,
                                     editOf: lockedEdit ? draft?.username : nil,
                                     toShared: lockedEdit ? draft?.shared == true : (saveToChoice != nil ? saveToShared : nil),
                                     loginPage: lockedEdit ? "" : site,
                                     secondFactor: locked ? nil : secondFactor,
                                     keepsPassword: lockedEdit && password == draft?.password,
                                     label: locked ? "" : label,
                                     changes: [password != draft?.password ? "password" : nil,
                                               username != draft?.username ? "username" : nil,
                                               notes != draft?.notes ? "notes" : nil,
                                               totp != draft?.totp ? "totp" : nil].compactMap { $0 })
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
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        // One inset card per held save, as on the detail screens.
        Form { Group {
            ForEach(model.contents.pending, id: \.record) { p in
                Section {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(heading(p)).font(.headline)
                        ForEach(changes(p), id: \.self) { line in
                            Text(line).foregroundStyle(.secondary).lineLimit(3)
                        }
                        // Colour by meaning: the one filled button applies it (gold Update, amber
                        // Retire), Keep both is neutral, Discard red, Keep it green.
                        HStack(spacing: 8) {
                            if let match = p.matches.first {
                                // A member agent's Retire: retired as the user's Retire does (SPEC.md 6.28).
                                Button(p.retire ? "Retire" : "Update") { model.resolve(p, .update(entryId: match)) }
                                    .buttonStyle(.borderedProminent)
                                    .tint(p.retire ? Palette.review : Palette.primary)
                            }
                            if !p.retire {
                                Button("Keep both") { model.resolve(p, .addAsNew) }
                                    .buttonStyle(.bordered)
                                    .tint(Palette.onSurfaceVariant)
                            }
                            Button(p.retire ? "Keep it" : "Discard", role: p.retire ? nil : .destructive) { model.resolve(p, .reject) }
                                .buttonStyle(.bordered)
                                .tint(p.retire ? Palette.shared : Palette.error)
                        }
                        .buttonBorderShape(.capsule)
                        .padding(.top, 6)
                    }
                    .padding(.vertical, 6)
                }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }
        .formStyle(.grouped)
        .vultiList()
        // Resolved rows slide away; the rest close the gap.
        .animation(.smooth(duration: 0.3), value: model.contents.pending.map(\.record))
        .navigationTitle(EntryList.pendingTitle(model.contents.pending.count))
        .overlay {
            if model.contents.pending.isEmpty { Text("None").foregroundStyle(.secondary) }
        }
        // Nothing left to review: back to the list.
        .onChange(of: model.contents.pending.isEmpty) { _, empty in if empty { dismiss() } }
    }

    /// What a held save would change, against the login it matches.
    /// The site, or for a member's Edit of a shared note the note's title now.
    private func heading(_ p: PendingSave) -> String {
        guard let item = p.item else { return p.host }
        let current = model.contents.entries.first { $0.id == p.matches.first }
        return current?.item?.title ?? item.title
    }

    private func changes(_ p: PendingSave) -> [String] {
        let current = model.contents.entries.first { $0.id == p.matches.first }
        // A member's Edit of a shared secure note (SPEC.md 6.11): its new title and text.
        if let item = p.item {
            let sets = Set(p.changes)
            var lines = ["Shared note edited"]
            if sets.contains("title") && current?.item?.title != item.title {
                lines.append("Title: \(item.title.isEmpty ? "(none)" : item.title)")
            }
            if sets.contains("notes") && current?.notes != p.notes {
                lines.append(p.notes.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Text removed" : "Text: \(p.notes)")
            }
            return lines
        }
        if p.retire { return [p.username, "Asked to retire: no longer used"] }
        guard let current else { return [p.username] }
        let edit = p.editOf != nil
        // Only what Update sets (`changes`): the login keeps the rest.
        let sets = Set(p.changes)
        var lines: [String] = []
        lines.append(!edit || !sets.contains("username") || current.username == p.username
                     ? current.username : "\(current.username) → \(p.username)")
        if let line = EntryList.pendingPasswordLine(pendingPassword(save: p, current: current)) { lines.append(line) }
        if edit, sets.contains("notes"), current.notes != p.notes { lines.append(p.notes.isEmpty ? "Notes removed" : "Notes: \(p.notes)") }
        if edit, sets.contains("note_line") { lines.append("Note added: \(p.noteLine)") }
        if edit, sets.contains("totp") { lines.append(current.totp != nil || current.ownerCode ? "New 2FA code" : "2FA code added") }
        if edit, sets.contains("second_factor"), let f = p.secondFactor, f != current.secondFactor {
            lines.append("Other two-factor: " + [secondFactorLabel(method: f.method), f.detail].filter { !$0.isEmpty }.joined(separator: " · "))
        }
        return lines
    }
}

// MARK: one-time codes

/// Turns scanned or pasted text into a `Totp`: a full `otpauth://` link, or a
/// bare base32 setup key (issuer/account fall back to the entry's own).
enum TotpInput {
    static func parse(_ text: String, issuer: String, account: String) -> Totp? {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.lowercased().hasPrefix("otpauth://") {
            return try? parseOtpauth(uri: t)
        }
        return try? totpFromSecret(secret: t, issuer: issuer.trimmingCharacters(in: .whitespaces),
                                   account: account.trimmingCharacters(in: .whitespaces))
    }
}

/// A live one-time code: grouped digits, a copy button and a countdown ring
/// that rolls the code over each period. Shows an error if the secret is bad.
struct TotpRow: View {
    let totp: Totp
    @State private var code = ""
    @State private var remaining: UInt32 = 0
    @State private var period: UInt32 = 30
    @State private var failed = false
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        LabeledContent("One-time code") {
            if failed {
                Text("Invalid code").foregroundStyle(Palette.error)
            } else {
                HStack(spacing: 12) {
                    Text(grouped(code))
                        .font(.title3.monospaced().weight(.medium))
                        .monospacedDigit()
                        .textSelection(.enabled)
                    CountdownRing(remaining: remaining, period: period)
                    Button { Clipboard.copy(code, secret: true) } label: { Image(systemName: "doc.on.doc") }
                        .buttonStyle(.borderless)
                        .foregroundStyle(Palette.primary)
                        .accessibilityLabel("Copy code")
                }
            }
        }
        .onAppear(perform: refresh)
        .onReceive(tick) { _ in refresh() }
    }

    private func refresh() {
        do {
            let c = try totpCode(totp: totp, unixSeconds: UInt64(Date().timeIntervalSince1970))
            code = c.code; remaining = c.secondsRemaining; period = c.period; failed = false
        } catch {
            failed = true
        }
    }

    /// "123 456" / "1234 5678"; left as-is for other lengths.
    private func grouped(_ s: String) -> String {
        guard s.count == 6 || s.count == 8 else { return s }
        let mid = s.index(s.startIndex, offsetBy: s.count / 2)
        return "\(s[s.startIndex..<mid]) \(s[mid...])"
    }
}

/// A shrinking ring with the seconds left, red in the last five seconds.
struct CountdownRing: View {
    let remaining: UInt32
    let period: UInt32
    var body: some View {
        let frac = period == 0 ? 0 : Double(remaining) / Double(period)
        ZStack {
            Circle().stroke(Palette.outlineVariant, lineWidth: 3)
            Circle().trim(from: 0, to: frac)
                .stroke(remaining <= 5 ? Palette.error : Palette.primary,
                        style: StrokeStyle(lineWidth: 3, lineCap: .round))
                .rotationEffect(.degrees(-90))
            Text("\(remaining)").font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
        }
        .frame(width: 30, height: 30)
        .animation(.linear(duration: 0.25), value: remaining)
        .accessibilityLabel("\(remaining) seconds left")
    }
}

/// Enter a setup key by hand (or paste an `otpauth://` link). Issuer and
/// account default to the entry being edited.
struct TotpManualSheet: View {
    let issuer: String
    let account: String
    let onAdd: (Totp) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var key = ""
    @State private var error = false

    var body: some View {
        NavigationStack {
            Form { Group {
                TextField("Setup key or otpauth:// link", text: $key, axis: .vertical).plainEntry().lineLimit(1...4)
                if error {
                    Text("That isn't a valid setup key.").font(.caption).foregroundStyle(Palette.error)
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle("One-time code")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) { Button("Add", action: add).disabled(key.isEmpty).vultiAction() }
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 200)
        #endif
    }

    private func add() {
        if let t = TotpInput.parse(key, issuer: issuer, account: account) {
            onAdd(t)
            dismiss()
        } else {
            error = true
        }
    }
}

/// QR scan for adding a one-time code: full screen with a Cancel button on
/// iPhone; on the Mac the camera in a sheet, or a picture of the site's QR
/// (a screenshot), as on the Wi-Fi form.
struct TotpScanSheet: View {
    let onCode: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    #if os(macOS)
    @State private var choosing = false
    @State private var noCode = false
    #endif
    var body: some View {
        #if os(iOS)
        ZStack(alignment: .topLeading) {
            QRScanner(onCode: onCode).ignoresSafeArea()
            Button("Cancel") { dismiss() }
                .buttonStyle(SecondaryStyle(filled: true))
                .fixedSize()
                .padding()
        }
        .overlay(alignment: .bottomLeading) { GalleryButton(onCode: onCode).padding(24) }
        #else
        VStack(spacing: 20) {
            Text("Hold the site's QR code up to the camera").font(.headline)
            Text("Or choose a picture of it, such as a screenshot.").foregroundStyle(.secondary)
            QRScanner(onCode: onCode)
                .frame(width: 420, height: 315)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            HStack(spacing: 12) {
                Button { choosing = true } label: { Label("Choose image", systemImage: "photo") }
                Button("Cancel", role: .cancel) { dismiss() }.buttonStyle(SecondaryStyle())
            }
        }
        .padding(32)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let code = (try? Data(contentsOf: url)).flatMap(AppModel.qrText) { onCode(code) } else { noCode = true }
        }
        .alert("No code in that image", isPresented: $noCode) { Button("OK") {} }
        #endif
    }
}

struct SettingsView: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var deleting = false
    @State private var typed = ""

    /// Under Delete vault, and in its dialog.
    private var keepsLine: String {
        model.twoDeviceVault ? "Your other device keeps the vault." : "Your other two devices keep the vault."
    }
    @State private var renaming = false
    /// On trial (Iroh.swift): this device's own setting, read at launch.
    @AppStorage(Iroh.offKey) private var irohOff = false

    var body: some View {
        NavigationStack {
            Form { Group {
                Picker("Auto-lock", selection: $model.autoLockMinutes) {
                    Text("1 minute").tag(1)
                    Text("5 minutes").tag(5)
                    Text("15 minutes").tag(15)
                }
                // On this device only, not in the vault.
                Toggle("Remind me about unsynced passwords", isOn: $model.remindUnsynced)
                if Iroh.isLinked {
                    Section {
                        Toggle("Use iroh as well as tailcat", isOn: Binding(get: { !irohOff }, set: { irohOff = !$0 }))
                        // What each has done when both were tried, on this device.
                        Text(NetTrial.line(.iroh)).font(.footnote).foregroundStyle(.secondary)
                        Text(NetTrial.line(.tailcat)).font(.footnote).foregroundStyle(.secondary)
                    } header: {
                        Text("On trial")
                    } footer: {
                        Text("Between networks, Vulti tries both and uses the first to connect. Close and open Vulti after changing this.")
                    }
                }
                Section("AutoFill") {
                    HStack {
                        // Opens the system's AutoFill & Passwords settings, where Vulti is turned on.
                        Button {
                            ASSettingsHelper.openCredentialProviderAppSettings { _ in }
                        } label: {
                            // Gold, as every link is, so it reads as one to click.
                            Label {
                                SettingText(title: "Safari and apps",
                                            detail: "Turn on Vulti in \(HelpTopic.autofillSettings).", link: true)
                            } icon: { Image(systemName: "key.viewfinder").foregroundStyle(Palette.primary) }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        Spacer()
                        HelpButton(topic: .autofill)
                    }
                    // The browser extension, from inside the app (BrowserExtensionViews.swift).
                    if model.isMac { BrowserExtensionRows() }
                }
                #if os(macOS)
                SshAgentSection()
                #endif
                BreachCheckSection(health: model.health)
                Section {
                    NavigationLink {
                        SharingPane(model: model) {
                            dismiss()
                            model.shareWithPhone()
                        }
                        .vultiTheme()
                    } label: {
                        Label {
                            SettingText(title: "Sharing", detail: model.sharingSummary)
                        } icon: { Image(systemName: "person.2") }
                    }
                }
                // The same in the decoy vault, on its own record.
                Section {
                    Toggle(isOn: Binding(get: { model.decoyRetired }, set: { model.setDecoyRetired($0) })) {
                        SettingText(title: "Use retired logins as decoy",
                                    detail: "The decoy vault also shows every retired login.")
                    }
                } header: { Text("Decoy") }
                Section("This vault") {
                    LabeledContent("Name") {
                        HStack(spacing: 10) {
                            Text(model.vaultName)
                            Button("Edit") { renaming = true }.vultiLink()
                        }
                    }
                    // Each device, and when it last synced (recorded in the vault).
                    ForEach(model.devices) { d in
                        LabeledContent(d.name) {
                            Text(d.isThis ? "This device"
                                 : d.syncedAt.map { "Synced \($0.ago)" } ?? "Not synced yet")
                                .foregroundStyle(.secondary)
                        }
                    }
                    LabeledContent("Key storage", value: model.keyStorage.rawValue)
                    NavigationLink {
                        ActivityView(model: model).vultiTheme()
                    } label: {
                        Label {
                            SettingText(title: "Activity", detail: "Unlocks, Gets and changes, on each device")
                        } icon: { Image(systemName: "clock.arrow.circlepath") }
                    }
                }
                Section {
                    HStack {
                        Button("Add device") {
                            dismiss()
                            model.addDevice()
                        }
                        #if os(iOS)
                        .buttonStyle(.borderless) // the (?) beside it is a button of its own
                        #endif
                        Spacer()
                        HelpButton(topic: .newDevice)
                    }
                } footer: {
                    Text(model.twoDeviceVault
                         ? "Adds a third device. Needs your other device and the new one. Your emergency key stops working."
                         : "Replaces a lost device. Needs your other device and the new one. The lost device can no longer unlock the vault.")
                }
                Section {
                    NavigationLink {
                        BackupPage(model: model, newKeys: {
                            dismiss()
                            model.makeNewKeys()
                        }) { form in
                            dismiss()
                            model.exportEmergencyKey(form)
                        }
                        .vultiTheme()
                    } label: {
                        Label {
                            SettingText(title: "Backup and export", detail: "Encrypted backup, CSV, emergency key")
                        } icon: { Image(systemName: "externaldrive") }
                    }
                }
                Section {
                    Button("Delete vault", role: .destructive) { typed = ""; deleting = true }.vultiDestructive()
                } footer: {
                    Text(keepsLine)
                }
                AboutSection()
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            // Delete vault, confirmed by typing DELETE in a dialog.
            .alert("Delete vault", isPresented: $deleting) {
                TextField("Type DELETE", text: $typed).plainEntry()
                Button("Delete vault", role: .destructive) {
                    guard typed == "DELETE" else { return }
                    dismiss()
                    model.deleteVault()
                }
                .disabled(typed != "DELETE")
                Button("Cancel", role: .cancel) {}
            } message: {
                Text(keepsLine)
            }
            .navigationTitle("Settings")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.vultiAction() }
            }
            .navigationDestination(isPresented: $renaming) {
                RenameVaultView(model: model, cancel: { renaming = false }) { name in
                    dismiss()
                    model.renameVault(name)
                }
                .navigationBarBackButtonHidden()
                .vultiTheme()
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 480)
        #endif
    }
}

/// Settings, Backup and export (docs/APP-UI.md "Settings"): the encrypted
/// backup, restore, the CSV, and the emergency key, on a page of their own.
struct BackupPage: View {
    @ObservedObject var model: AppModel
    /// One-device vault, Make a new code and key: Settings closes and the key screens run.
    var newKeys: () -> Void = {}
    /// Export on the emergency key form: Settings closes and the export runs.
    let exportKey: (EmergencyForm) -> Void
    @State private var exporting = false

    var body: some View {
        Form { Group {
            ExportSection(model: model)
            if model.oneDeviceVault {
                Section {
                    Button("Make a new code and key", action: newKeys)
                } footer: {
                    Text("For when the code or key is lost. Both are replaced.")
                }
            } else {
                EmergencySettingsSection(twoDevices: model.twoDeviceVault) { exporting = true }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle("Backup and export")
        .navigationDestination(isPresented: $exporting) {
            ExportEmergencyView(model: model, cancel: { exporting = false }, export: exportKey)
                .navigationBarBackButtonHidden()
                .vultiTheme()
        }
    }
}

/// Settings, Activity (docs/APP-UI.md "Activity"): what happened with the
/// vault on each device, newest first. Readable only while unlocked.
struct ActivityView: View {
    @ObservedObject var model: AppModel

    var body: some View {
        Form { Group {
            Section {
                if model.activityRows.isEmpty {
                    Text("Nothing yet").foregroundStyle(.secondary)
                }
                ForEach(model.activityRows) { row in
                    SettingText(title: row.text,
                                detail: "\(row.device) · \(row.at.formatted(date: .abbreviated, time: .shortened))")
                }
            } footer: {
                Text("The last \(activityMaxShown()) events. Something you did not do here may mean someone else has one of your devices.")
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle("Activity")
    }
}

/// Rename vault: its own screen, laid out like Unlock vault.
struct RenameVaultView: View {
    @ObservedObject var model: AppModel
    let cancel: () -> Void
    let rename: (String) -> Void
    @State private var name = ""
    @State private var again = ""
    @FocusState private var focused: Bool
    @FocusState private var focusedAgain: Bool

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "pencil")
                // A one-device vault renames here alone (SPEC.md 6.27).
                Guide(title: "Rename vault", hint: model.oneDeviceVault ? nil
                    : model.twoDeviceVault ? "Needs your other device" : "Needs both other devices")
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: "New name", text: $name, focused: $focused, secure: true)
                    .onSubmit { focusedAgain = true }
                CapsuleField(icon: "key", prompt: "New name again", text: $again, focused: $focusedAgain, secure: true)
                    .onSubmit(submit)
                if VaultNames.differ(name, again) { Hint("The two names are not the same") }
                Label("Do not forget the new name. It is the only way in and cannot be recovered.",
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(Palette.review)
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Palette.review.opacity(0.12), in: RoundedRectangle(cornerRadius: 16))
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary("Rename", action: submit).disabled(!valid)
                Button("Cancel", role: .cancel, action: cancel)
                    .buttonStyle(.press)
                    .foregroundStyle(Palette.primary)
                    .frame(width: PageButton.width, height: 44)
                    .contentShape(Rectangle())
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { focused = true }
    }

    private var valid: Bool { VaultNames.same(name, again) }

    private func submit() {
        guard valid else { return }
        rename(name)
    }
}

/// A Settings row's title with a one-line explanation under it.
#if os(macOS)
/// Settings, SSH agent (docs/APP-UI.md "SSH agent"): off until turned on.
/// On, ssh and git sign with the vault's SSH keys through Vulti, which then
/// stays in the menu bar and opens at login.
struct SshAgentSection: View {
    @AppStorage(SshAgentSetting.key) private var on = false
    @State private var copied = false

    var body: some View {
        Section {
            Toggle(isOn: $on) {
                SettingText(title: "SSH agent",
                            detail: "ssh and git sign with your SSH keys through Vulti. Vulti stays in the menu bar and opens at login.")
            }
            .onChange(of: on) { _, now in SshAgentSetting.openAtLogin(now) }
            if on {
                VStack(alignment: .leading, spacing: 6) {
                    Text("Add to ~/.ssh/config").font(.caption).foregroundStyle(.secondary)
                    Text(SshAgentSetting.configLines)
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                    Button(copied ? "Copied" : "Copy") {
                        Clipboard.copy(SshAgentSetting.configLines, secret: false)
                        copied = true
                    }.vultiLink()
                }
            }
        } header: { Text("SSH agent") }
    }
}
#endif

struct SettingText: View {
    let title: String
    let detail: String
    /// A row that opens something: its title in gold.
    var link = false
    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).foregroundStyle(link ? Palette.primary : Color.primary)
            Text(detail).font(.caption).foregroundStyle(.secondary)
        }
    }
}

/// The "Shared" switch on an entry's detail (docs/APP-UI.md "Sharing"):
/// on and disabled while the entry's kind is switched on in Settings.
struct SharedSwitch: View {
    @ObservedObject var model: AppModel
    let entry: Entry

    var body: some View {
        Section {
            Toggle("Shared", isOn: Binding(get: { model.isMarkedShared(entry) },
                                           set: { model.setShared(entry, $0) }))
                .disabled(model.kindShared(entry))
        }
    }
}

/// Settings, Sharing (docs/APP-UI.md "Sharing"): its own pane. Show share
/// code, who it is shared with (Remove) and on a Mac the other accounts;
/// then what they get: Everything, and a switch per kind with "<n> of <m>
/// shared", each row opening that kind's list. The same in the decoy
/// vault, on what it holds.
struct SharingPane: View {
    @ObservedObject var model: AppModel
    let sharePhone: () -> Void

    var body: some View {
        let state = model.sharedState
        Form { Group {
            Section {
                Button("Show share code", action: sharePhone)
            }
            Section("Shared with") { SharedWithRows(model: model, open: true) }
            #if os(macOS)
            Section("Other accounts on this computer") {
                // Those that have opened Vulti and do not get it yet.
                let accounts = model.shareAccounts.filter { c in !state.members.contains { $0.name == c.name && $0.kind == "mac" } }
                ForEach(accounts) { card in
                    HStack {
                        SettingText(title: card.name, detail: "Account here")
                        Spacer()
                        Button("Share") { model.shareWithAccount(card) }.vultiLink()
                    }
                }
                if accounts.isEmpty {
                    Text("No other account on this device has opened Vulti").foregroundStyle(.secondary)
                }
            }
            #endif
            ShareChoiceSection(model: model, member: nil,
                               title: state.members.contains(where: \.own) ? "What they get by default" : "What they get")
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle("Sharing")
        .onAppear { model.refreshShareAccounts() }
    }
}

/// One kind's list in the Sharing pane: every entry of the kind that can
/// be shared, A to Z, each with its "Shared" switch. While the kind's own
/// switch is on they all show on and disabled; `locked` (a member on the
/// default), all disabled.
struct ShareKindList: View {
    @ObservedObject var model: AppModel
    let kind: ShareKind
    /// That member's own choice; nil: the default.
    var member: String? = nil
    var locked = false

    var body: some View {
        let entries = model.shareRows(member: member).first { $0.id == kind.kind }?.entries ?? []
        let whole = ShareOps.isOn(ShareOps.state(model.contents, member: member), kind: kind.kind)
        Form { Group {
            Section {
                if entries.isEmpty { Text("None yet").foregroundStyle(.secondary) }
                ForEach(entries, id: \.id) { e in
                    Toggle(isOn: Binding(get: { model.isMarkedShared(e, member: member) },
                                         set: { model.setShared(e, $0, member: member) })) {
                        if e.file == nil && e.item == nil {
                            SettingText(title: Sites.shown(e.host), detail: e.username)
                        } else {
                            Text(EntryList.title(e))
                        }
                    }
                    .disabled(whole || locked)
                }
            } header: {
                if whole && !locked && !entries.isEmpty { Text("Turn off \(kind.plural) to choose one by one").textCase(nil) }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(kind.plural)
    }
}

/// "Shared with" (docs/APP-UI.md "Sharing"): one row per person or device,
/// from the vault, so every device of the owner shows the same. Remove is
/// on the member's page.
struct SharedWithRows: View {
    @ObservedObject var model: AppModel
    /// Each row opens that member's page (`MemberSharePage`): what it gets.
    var open = false

    var body: some View {
        let members = model.sharedState.members
        if members.isEmpty {
            Text("Not shared with anyone yet").foregroundStyle(.secondary)
        } else {
            ForEach(members, id: \.id) { m in
                HStack {
                    let text = SettingText(title: m.name, detail: Self.detail(m, digest: ShareOps.digest(model.contents, member: m.id)))
                    if open {
                        NavigationLink { MemberSharePage(model: model, memberId: m.id).vultiTheme() } label: { text }
                    } else {
                        text
                    }
                    Spacer()
                }
            }
        }
    }

    /// "Phone · Up to date · Last connected 2 hr. ago". `digest`: what is
    /// shared now (`sharedDigest`).
    static func detail(_ m: SharedMember, digest: String) -> String {
        let kind = m.kind == "mac" ? "Account here" : "Device"
        let status = m.synced.isEmpty ? "Nothing received yet" : m.synced == digest ? "Up to date" : "Update waiting"
        let seen = m.lastSeen == 0 ? "Never connected"
            : "Last connected \(Date(timeIntervalSince1970: TimeInterval(m.lastSeen)).ago)"
        return "\(kind)\(m.own ? " · Own choice" : "") · \(status) · \(seen)"
    }
}

/// "What they get" (docs/APP-UI.md "Sharing"): Everything, and a switch per
/// kind with "<n> of <m> shared", each row opening that kind's list. For
/// the default (`member` nil) or one member's own choice. `locked`: a
/// member on the default, shown greyed out.
struct ShareChoiceSection: View {
    @ObservedObject var model: AppModel
    let member: String?
    var title = "What they get"
    var locked = false

    var body: some View {
        let state = ShareOps.state(model.contents, member: member)
        Section {
            Toggle("Everything", isOn: Binding(get: { ShareOps.everything(state) },
                                               set: { model.setShareEverything($0, member: member) }))
                .disabled(locked)
            ForEach(model.shareRows(member: member)) { row in
                HStack {
                    NavigationLink {
                        ShareKindList(model: model, kind: row.kind, member: member, locked: locked).vultiTheme()
                    } label: {
                        SettingText(title: row.kind.plural, detail: row.count)
                    }
                    Toggle(row.kind.plural, isOn: Binding(get: { ShareOps.isOn(state, kind: row.kind.kind) },
                                                          set: { model.setShareKind(row.kind.kind, $0, member: member) }))
                        .labelsHidden()
                        .disabled(locked)
                }
            }
        } header: {
            Text(title)
        } footer: {
            VStack(alignment: .leading, spacing: 6) {
                Text("Cards go without their CVV and PIN, and SSH keys without the private key. One-time codes stay with you. Photos on a card or ID are not shared.")
                Text("They can look up, update and add to logins and notes, and only look at the rest. They can't unlock or see anything else.")
            }
        }
    }
}

/// One member, from Sharing's "Shared with": "Same as everyone else" (the
/// default), or off, its own choice of what it gets, starting as a copy of
/// the default.
struct MemberSharePage: View {
    @ObservedObject var model: AppModel
    let memberId: String
    @Environment(\.dismiss) private var dismiss
    @State private var removing = false

    var body: some View {
        let m = model.sharedState.members.first { $0.id == memberId }
        Form { Group {
            if let m {
                Section {
                    Toggle(isOn: Binding(get: { !m.own }, set: { model.setOwnChoice(m, !$0) })) {
                        SettingText(title: "Same as everyone else",
                                    detail: m.own ? "Off: \(m.name) gets only what you choose here" : "\(m.name) gets what Sharing chooses by default")
                    }
                } footer: {
                    Text(SharedWithRows.detail(m, digest: ShareOps.digest(model.contents, member: m.id)))
                }
                // On the default: what it gets now, greyed out.
                ShareChoiceSection(model: model, member: m.id, title: "What \(m.name) gets", locked: !m.own)
                Section {
                    Button("Remove", role: .destructive) { removing = true }.vultiDestructive()
                }
            } else {
                Text("No longer shared with").foregroundStyle(.secondary)
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(m?.name ?? "Sharing")
        .confirmationDialog(m.map { "Stop sharing with \($0.name)?" } ?? "", isPresented: $removing, titleVisibility: .visible) {
            Button("Remove", role: .destructive) {
                if let m { model.removeMember(m) }
                dismiss()
            }
        } message: {
            Text("Their device deletes what you shared next time it connects to an unlocked device of yours. Anything they copied or saved stays, files too, so change those passwords if it matters.")
        }
    }
}

extension Date {
    /// "2 hr. ago", "yesterday": how Settings says when something last
    /// happened. Never in the future (another device's clock may be ahead).
    var ago: String { min(self, Date()).formatted(.relative(presentation: .named)) }
}

/// A long list's letters as tiles (docs/APP-UI.md "Long lists"): each
/// with its letter and how many rows it holds; tap one to open its
/// section under them, again to close it.
struct LetterTiles: View {
    let sections: [ListSection]
    @Binding var open: String?
    /// The first tile: every letter's section at once.
    static let all = "All"

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 52, maximum: 80), spacing: 8)], spacing: 8) {
            tile(Self.all, sections.reduce(0) { $0 + $1.rows.count }, spoken: "All")
            ForEach(sections) { sec in
                tile(sec.letter, sec.rows.count, spoken: sec.letter == "#" ? "Other" : sec.letter)
            }
        }
        .padding(.vertical, 6)
    }

    private func tile(_ letter: String, _ count: Int, spoken: String) -> some View {
        let on = open == letter
        return Button {
            withAnimation(.snappy(duration: 0.2)) { open = on ? nil : letter }
        } label: {
            VStack(spacing: 2) {
                Text(letter).font(letter == Self.all ? .headline : .title3.weight(.semibold))
                Text("\(count)").font(.caption2.monospacedDigit())
                    .foregroundStyle(on ? Palette.onPrimary.opacity(0.8) : Palette.onSurfaceVariant)
            }
            .foregroundStyle(on ? Palette.onPrimary : Palette.primary)
            .frame(maxWidth: .infinity, minHeight: 52)
            .background(on ? Palette.primary : Palette.surfaceContainer, in: RoundedRectangle(cornerRadius: 10))
            .contentShape(RoundedRectangle(cornerRadius: 10))
        }
        .buttonStyle(.press)
        .accessibilityLabel("\(spoken), \(count)")
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// Passwords | Files as two icons, at the right end of the list's top row.
struct ModeSwitch: View {
    @Binding var mode: ListMode
    var body: some View {
        #if os(macOS)
        picker
        #else
        // iOS 26's segmented Picker slides a glass lens between segments; two
        // plain icons in a pill switch instantly instead.
        HStack(spacing: 2) {
            segment(.passwords, "key.fill", "Passwords")
            segment(.files, "folder.fill", "Files")
        }
        .padding(2)
        .background(Palette.surfaceContainer, in: Capsule())
        #endif
    }

    private func segment(_ m: ListMode, _ icon: String, _ name: String) -> some View {
        let on = mode == m
        return Button { mode = m } label: {
            Image(systemName: icon)
                .font(.subheadline)
                .foregroundStyle(on ? Palette.onPrimary : Palette.onSurfaceVariant)
                .frame(width: 44, height: 30)
                .background(on ? Palette.primary : Color.clear, in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(.press)
        .accessibilityLabel(name)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private var picker: some View {
        Picker("Show", selection: $mode) {
            Image(systemName: "key.fill").accessibilityLabel("Passwords").help("Passwords").tag(ListMode.passwords)
            Image(systemName: "folder.fill").accessibilityLabel("Files").help("Files").tag(ListMode.files)
        }
        .pickerStyle(.segmented)
        .labelsHidden()
        .fixedSize()
    }
}

/// One site's logins (docs/APP-UI.md "Long lists"): its usernames, each
/// opening its own detail.
struct SitePage: View {
    @ObservedObject var model: AppModel
    let site: String

    /// Those in Recent first, newest first, then the rest by username.
    private var logins: [Entry] { EntryList.siteLogins(model.listed, site: site, used: model.recentUsed) }

    private var title: String { logins.first.map { Sites.shown($0.host) } ?? site }

    var body: some View {
        page
            .navigationTitle(title)
            .overlay { if logins.isEmpty { Text("Deleted").foregroundStyle(.secondary) } }
    }

    /// Inset and rounded, like the main list: a Mac grouped form, an iPhone grouped list.
    @ViewBuilder private var page: some View {
        #if os(macOS)
        Form { content }.formStyle(.grouped).vultiList()
        #else
        List { content }.listStyle(.insetGrouped).vultiList()
        #endif
    }

    @ViewBuilder private var content: some View {
        // Recent as its own group, apart from All (docs/APP-UI.md "Recent groups").
        let recent = logins.filter { model.recentUsed[$0.id] != nil }
        let rest = logins.filter { model.recentUsed[$0.id] == nil }
        if recent.isEmpty || rest.isEmpty {
            if !logins.isEmpty {
                Section {
                    ForEach(logins, id: \.id) { e in row(e) }
                        .listRowBackground(Palette.surfaceContainerHigh)
                } header: {
                    header
                }
            }
        } else {
            Section {
                ForEach(recent, id: \.id) { e in row(e) }
                    .listRowBackground(Palette.surfaceContainerHigh)
            } header: {
                VStack(alignment: .leading, spacing: 4) { header; RecentMark.header }
            }
            Section {
                ForEach(rest, id: \.id) { e in row(e) }
                    .listRowBackground(Palette.surfaceContainerHigh)
            } header: {
                Text("All")
            }
        }
    }

    /// The site, big, and how many accounts it has.
    private var header: some View {
        HStack(spacing: 14) {
            Text(String(title.prefix(1)).uppercased())
                .font(.title2.weight(.semibold))
                .foregroundStyle(Palette.onPrimary)
                .frame(width: 48, height: 48)
                .background(Palette.primary, in: RoundedRectangle(cornerRadius: 12))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.title3.weight(.semibold)).foregroundStyle(Palette.onSurface)
                Text("\(logins.count) accounts").font(.subheadline).foregroundStyle(Palette.onSurfaceVariant)
            }
            Spacer(minLength: 0)
        }
        .textCase(nil)
        .padding(.bottom, 8)
    }

    /// One account: its name's letter, the name, and what tells two of the
    /// same name apart (another host, when it was added and last changed).
    private func row(_ e: Entry) -> some View {
        NavigationLink(value: e.id) {
            HStack(spacing: 12) {
                Text(String((e.username.isEmpty ? "?" : e.username).prefix(1)).uppercased())
                    .font(.headline)
                    .foregroundStyle(Palette.primary)
                    .frame(width: 34, height: 34)
                    .background(Palette.primary.opacity(0.14), in: Circle())
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    RecentMark.after(model.recentUsed[e.id] != nil) {
                        Text(e.username.isEmpty ? "No username" : e.username)
                            .foregroundStyle(e.username.isEmpty ? Palette.onSurfaceVariant : Palette.onSurface)
                            .lineLimit(1).truncationMode(.middle)
                    }
                    Text(detail(e)).font(.caption).foregroundStyle(Palette.onSurfaceVariant).lineLimit(1)
                }
                Spacer(minLength: 8)
                if e.passkey != nil || model.folded.of[e.id] != nil {
                    Image(systemName: "person.badge.key.fill").foregroundStyle(.secondary).accessibilityLabel("Passkey")
                }
                if e.totp != nil {
                    Image(systemName: "clock.badge.checkmark").foregroundStyle(.secondary).accessibilityLabel("2FA code")
                }
                if model.sharedIds.contains(e.id) { DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared) }
                if model.decoyIds.contains(e.id) { DecoyLabel() }
            }
            .padding(.vertical, 4)
        }
    }

    private func detail(_ e: Entry) -> String {
        var parts: [String] = []
        let shown = Sites.shown(e.host)
        if shown != title { parts.append(shown) }
        parts.append("Added " + Date(timeIntervalSince1970: TimeInterval(e.createdAt)).formatted(date: .abbreviated, time: .omitted))
        if e.updatedAt > e.createdAt + 60 {
            parts.append("changed " + Date(timeIntervalSince1970: TimeInterval(e.updatedAt)).formatted(date: .abbreviated, time: .omitted))
        }
        return parts.joined(separator: " · ")
    }
}


/// Getting the vault from the linked device: "Getting your vault from Mac",
/// a bar, and how many changes to its log have come of how many (records,
/// and the retirements that come before them).
struct FetchProgress: View {
    let fetching: UnlockedDevice.Fetching

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Getting your vault from \(fetching.from)").font(.subheadline.weight(.medium))
            ProgressView(value: Double(fetching.have), total: Double(max(fetching.total, 1)))
            Text(Self.count(fetching)).font(.caption).foregroundStyle(.secondary).monospacedDigit()
        }
        .padding(.vertical, 4)
        .accessibilityElement(children: .combine)
    }

    /// "340 of 1,234 changes".
    static func count(_ f: UnlockedDevice.Fetching) -> String {
        "\(f.have.formatted()) of \(f.total.formatted()) changes"
    }
}
