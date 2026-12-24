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
        let factor: TwoFactor?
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
    /// With the 2FA filter: one way codes go (Vulti code, an address, a number, Other, None); nil for all.
    @State private var factor: TwoFactor?
    /// The pill: everything, what other people get, or what is in the decoy vault.
    @State private var pill: ListPill = .all
    @State private var path: [String] = []
    @State private var adding = false
    /// The item kind whose add form is open (+, Card / ID / ...).
    @State private var addingItem: ItemToAdd?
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
    /// Each vault's own (`FoldedLabels`): the other vault's labels are not this one's.
    @State private var foldedChanged = 0
    private var collapsedLabels: String {
        _ = foldedChanged
        return FoldedLabels.get(mark: model.home.mark, only: model.otherHome == nil)
    }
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
    /// The same for one way of 2FA.
    private func count(_ t: TwoFactor) -> Int {
        let ids: Set<String>? = switch pill {
        case .all: nil
        case .shared: model.sharedIds
        case .decoy: model.decoyIds
        case .withMe: []
        }
        return model.listed.filter { e in
            FileTree.folder(e) == nil && (ids.map { $0.contains(e.id) && t.matches(EntryList.unretired(e)) } ?? (e.retiredAt == 0 && t.matches(e)))
        }.count
    }
    private var visible: [Entry] { list.visible }

    /// What the list shows, sorted and sectioned once per change of the
    /// vault or of the search, sort, filter and pill: not at every redraw.
    private var list: ListCache.Rows {
        let key = ListCache.Key(version: model.contentsVersion, query: query, sort: sort, filter: filter,
                                factor: filter == .codes ? factor : nil, pill: pill,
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
            let twoFA = hasFiles && filter == .codes ? factor : nil
            let all = EntryList.visible(entries, query: query, sort: sort, filter: hasFiles ? filter : .all, factor: twoFA)
            let shown: [Entry] = switch pill {
            case .all: all
            case .shared: all.filter { model.sharedIds.contains($0.id) }
            // With "Use retired logins as decoy" the decoy's retired logins are listed here too.
            case .decoy: EntryList.visible(entries, query: query, sort: sort, filter: hasFiles ? filter : .all, factor: twoFA, only: model.decoyIds)
            case .withMe: []
            }
            let sections = sectioned ? EntryList.sections(shown) : []
            let letters = sections.reduce(0) { $0 + $1.rows.count } >= EntryList.indexFrom ? sections.map(\.letter) : []
            let recent = EntryList.recent(shown, used: model.recentUsed)
            return ListCache.Rows(visible: shown, recent: recent,
                                  // Sort Label keeps its order: Recent is not moved first, or the label groups would split.
                                  flat: sectioned || sort == .label || sort == .username || sort == .retired ? shown : EntryList.recentFirst(shown, recent),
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
        tr("Delete folder \u{201C}{0}\u{201D}?", FileTree.name(deletingFolder ?? ""))
    }
    /// What happens to what the folder holds: nothing is deleted.
    private var deleteMessage: String {
        let p = deletingFolder ?? ""
        let n = FileTree.count(in: p, model.contents.entries)
        let up = FileTree.parent(p).isEmpty ? tr("Files") : FileTree.name(FileTree.parent(p))
        if n == 0 { return tr("It is empty.") }
        return trn(n, "Its {0} items move to {1}. Nothing is deleted.", up)
    }

    /// "with me": one row per site, then per shared note, card, ID, Wi-Fi
    /// network, SSH key and file, names only, nothing to open; who shared
    /// them and Leave under them.
    @ViewBuilder private var sharedWithMe: some View {
        if let m = model.membership {
            Section {
                if model.sharedSitesMissing {
                    Text(tr("Scan {0}'s code again to see them", m.from)).foregroundStyle(.secondary)
                } else if model.sharedSites != nil, sharedSites.isEmpty {
                    Text(query.isEmpty ? tr("Nothing shared yet") : tr("None found")).foregroundStyle(.secondary)
                }
                ForEach(Array(sharedSites.enumerated()), id: \.offset) { Text($0.element) }
            } footer: {
                LeaveSharing(model: model, from: m.from)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.top, 8)
            }
        }
    }

    /// "+", per side, the likeliest first: Files has New Note, the photos and
    /// File (a Mac: File first), then New Folder; Passwords has Login, the item kinds (notes live on the Files side)
    /// and the imports.
    private func addMenu<L: View>(@ViewBuilder label: () -> L) -> some View {
        Menu {
            if mode == .files {
                Button(tr("New Note"), systemImage: "note.text") { path.append(NotePage.newRoute) }
                #if os(iOS)
                if CameraView.available { Button(tr("Take Photo"), systemImage: "camera") { takingPhoto = true } }
                Button(tr("Choose from Photos"), systemImage: "photo") { choosingPhotos = true }
                Button(tr("File"), systemImage: "doc") { pickTarget = .file; picking = true }
                #else
                Button(tr("File"), systemImage: "doc") { pickTarget = .file; picking = true }
                Button(tr("Choose from Photos"), systemImage: "photo") { choosingPhotos = true }
                #endif
                Divider()
                Button(tr("New Folder"), systemImage: "folder.badge.plus") { naming = .new(in: folder) }
            } else {
                Button(tr("Login"), systemImage: "person.badge.key") { adding = true }
                ItemAddButtons(except: ["note"]) { k, preset in addingItem = ItemToAdd(kind: k, preset: preset) }
                Divider()
                Button(tr("Import Passwords…")) { pickTarget = .passwords; picking = true }
                Button(tr("Import Codes…")) { model.codeImport = nil; importingCodes = true }
                Button(tr("How to import"), systemImage: "questionmark.circle") { help = .importing }
            }
        } label: { label() }
        .accessibilityLabel(tr("Add"))
    }

    /// Add to decoy / Remove from decoy, for a login.
    @ViewBuilder private func decoyButton(_ e: Entry) -> some View {
        if e.file == nil {
            let on = model.decoyIds.contains(e.id)
            Button(on ? tr("Remove from decoy") : tr("Add to decoy")) { model.setDecoy(e, !on) }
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
            Button(on ? tr("Stop sharing") : tr("Share")) { model.setShared(e, !on) }
        }
    }

    /// What both platforms' lists hold: the pill, pending saves, the rows.
    @ViewBuilder private var rows: some View {
        if mode == .files {
            // One row: where in the files this is (and the way back up), then
            // the side switch.
            HStack(spacing: 8) {
                if folder.isEmpty {
                    Text(tr("Files")).font(.headline)
                } else {
                    let up = FileTree.parent(folder)
                    Button { folder = up } label: {
                        Image(systemName: "chevron.left").font(.body.weight(.semibold))
                            .foregroundStyle(Palette.primary)
                            .frame(width: 28, height: 28)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.press)
                    .accessibilityLabel(tr("Back to {0}", up.isEmpty ? tr("Files") : FileTree.name(up)))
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
            Picker(tr("Show"), selection: $pill) {
                Text(model.vaultName).tag(ListPill.all)
                Text(tr("shared")).tag(ListPill.shared)
                Text(tr("decoy")).tag(ListPill.decoy)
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
                Button { model.shareWithPhone() } label: { Label(tr("Show share code"), systemImage: "qrcode") }
                    #if os(iOS)
                    .buttonStyle(.press)
                    #endif
            }
            Section(tr("Shared with")) { SharedWithRows(model: model) }
        }
        if model.keyUnsaved && !model.openedWithEmergency { KeyUnsavedBanner(model: model) }
        else if model.backupDue { BackupDueBanner(model: model) }
        LostDeviceBanners(model: model)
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
                    Text(tr("Syncing with your other device…")).foregroundStyle(.secondary)
                }
                .accessibilityElement(children: .combine)
            }
        }
        if model.quickBuilding {
            Section {
                HStack(spacing: 10) {
                    ProgressView().controlSize(.small)
                    Text(tr("Preparing Get and AutoFill for these logins…")).foregroundStyle(.secondary)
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
            let grouped = sort == .label || sort == .username || sort == .retired
            if !recentRows.isEmpty && !grouped {
                Section {
                    ForEach(recentRows, id: \.id) { e in entryRow(e, recent: true).id("recent:" + e.id) }
                } header: { RecentMark.header }
            }
            if sort == .label || sort == .username {
                // Grouped by label in menu order, No label last, or by username A to Z,
                // No username last; empty groups not shown.
                // A group folds and unfolds from its header.
                let groups = sort == .label
                    ? EntryList.labelGroups(rows).map { (key: $0.label, name: EntryList.labelText($0.label), entries: $0.entries) }
                    : EntryList.usernameGroups(rows)
                ForEach(groups, id: \.key) { g in
                    let folded = isFolded(g.key)
                    Section {
                        if !folded {
                            ForEach(g.entries, id: \.id) { e in entryRow(e, recent: recentIds.contains(e.id)) }
                        }
                    } header: {
                        Button { setFolded(g.key, !folded) } label: {
                            HStack(spacing: 6) {
                                Image(systemName: "chevron.right")
                                    .rotationEffect(.degrees(folded ? 0 : 90))
                                    .font(.caption.weight(.semibold))
                                Text(g.name).lineLimit(1).truncationMode(.middle)
                                Spacer()
                                Text("\(g.entries.count)").foregroundStyle(.secondary)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.press)
                        .accessibilityLabel("\(g.name), \(g.entries.count)")
                        .accessibilityHint(folded ? tr("Shows these logins") : tr("Hides these logins"))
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
                        Text(tr("Retired"))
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
                        .buttonStyle(.press)
                        #endif
                    }
                } header: {
                    if !recentRows.isEmpty && !grouped { Text(tr("All")) }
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
                            .accessibilityLabel(tr("Passkey"))
                    }
                    if model.sharedIds.contains(e.id) { DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared) }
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
                Text(trn(logins.count, "{0} accounts")).font(.caption).foregroundStyle(.secondary)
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
        FoldedLabels.set(set.sorted().joined(separator: ","), mark: model.home.mark)
        foldedChanged += 1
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
                    Text(tr("Nothing here yet")).foregroundStyle(.secondary)
                }
            }
            // Room under the last row, so the floating + never covers it.
            .contentMargins(.bottom, 84, for: .scrollContent)
            .overlay(alignment: .bottomTrailing) {
                // The one +: always at the bottom right, over the list.
                addMenu { FloatingPlus() }
                    .menuStyle(.button)
                    .buttonStyle(.press)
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
                } else if id.hasPrefix(ReusedWithPage.prefix) {
                    ReusedWithPage(health: model.health, id: String(id.dropFirst(ReusedWithPage.prefix.count)))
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
                    Text(tr("Deleted")).foregroundStyle(.secondary)
                }
            }
            .toolbar {
                ToolbarItem(placement: .navigation) {
                    Button { model.lock() } label: {
                        Label(tr("Lock"), systemImage: "lock").labelStyle(.titleAndIcon)
                    }
                    .vultiAction()
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    if mode == .passwords {
                    Menu {
                        Picker(tr("Sort"), selection: $sort) {
                            ForEach(EntrySort.shown(model.contents.entries, current: sort)) { Text(say($0.rawValue)).tag($0) }
                        }
                        .pickerStyle(.inline)
                    } label: { Image(systemName: "arrow.up.arrow.down") }
                    .vultiMenu()
                    .accessibilityLabel(tr("Sort"))
                    if hasFiles && sort != .retired {
                        Menu {
                            Picker(tr("Show"), selection: Binding(get: { filter }, set: { filter = $0; factor = nil })) {
                                ForEach(EntryFilter.shown(model.contents.entries, current: filter).filter { $0 != .files && $0 != .notes }) {
                                    Text("\($0.label) (\(count($0)))").tag($0)
                                }
                            }
                            .pickerStyle(.inline)
                            // 2FA by how it goes: Vulti code, each address, each number, Other, None.
                            let ways = TwoFactor.shown(model.listed)
                            if !ways.isEmpty {
                                Menu(tr("2FA by kind")) {
                                    Picker(tr("2FA"), selection: Binding(get: { filter == .codes ? factor : nil },
                                                                     set: { factor = $0; filter = .codes })) {
                                        ForEach(ways, id: \.self) { Text("\($0.label) (\(count($0)))").tag(Optional($0)) }
                                    }
                                    .pickerStyle(.inline)
                                }
                            }
                        } label: { Image(systemName: "line.3.horizontal.decrease.circle") }
                        .vultiMenu()
                        .accessibilityLabel(tr("Show"))
                    }
                    }
                    // The Inbox: here, who is connected, and any save still waiting; no user check.
                    InboxButton(model: model).vultiAction()
                    Button { settings = true } label: { Image(systemName: "gearshape") }
                        .vultiAction()
                        .accessibilityLabel(tr("Settings"))
                }
            }
            .safeAreaInset(edge: .bottom) {
                Group {
                    // Opened with the key there is no link to speak of: the bar says that instead.
                    // So does a one-device vault opened with its watch.
                    if model.openedWithEmergency || model.oneDeviceVault {
                        EmergencyStatus(model: model)
                    } else {
                        // A tap shows the unlock code again, for another device to open too.
                        Button { model.showLinkCode() } label: {
                            LinkStatus(linkedTo: model.linkedTo, lastSync: model.lastSync)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.press)
                        .accessibilityHint(tr("Shows the code your other device scans to open"))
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
        .sheet(item: $addingItem) { (k: ItemToAdd) in
            // After Save the list shows the item and opens its detail.
            ItemForm(model: model, kind: k.kind, editing: nil, preset: k.preset) { id in path = [id] }.vultiTheme()
        }
        .sheet(isPresented: $settings) { SettingsView(model: model).vultiTheme() }
        .sheet(item: $model.inboxList) { InboxSheet(model: model, list: $0).vultiTheme() }
        .sheet(item: $naming) { FolderNameSheet(model: model, naming: $0).vultiTheme() }
        .confirmationDialog(deleteTitle, isPresented: Binding(get: { deletingFolder != nil },
                                                              set: { if !$0 { deletingFolder = nil } }),
                            titleVisibility: .visible) {
            Button(tr("Delete Folder"), role: .destructive) {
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
    var text = tr("decoy")
    var spoken = tr("In decoy")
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
            .accessibilityLabel(tr("Recent"))
    }

    /// The Recent group's header (docs/APP-UI.md "Recent groups"): every
    /// list that shows Recent shows it as its own group, apart from All.
    static var header: some View { Label(tr("Recent"), systemImage: symbol) }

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
            Text(tr("with me"))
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
                if found.isEmpty { Text(tr("None found")).foregroundStyle(.secondary) }
                ForEach(found, id: \.id) { e in row(e) }
            }
        } else {
            let folders = FileTree.subfolders(of: folder, in: model.fileFolders)
            let files = FileTree.files(in: folder, entries)
            Section {
                ForEach(folders, id: \.self) { p in folderRow(p, entries) }
                ForEach(files, id: \.id) { e in row(e) }
                if folders.isEmpty && files.isEmpty {
                    Text(folder.isEmpty ? tr("No files yet") : tr("This folder is empty")).foregroundStyle(.secondary)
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
                Text(trn(n, "{0} items")).font(.caption).foregroundStyle(.secondary)
                Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundStyle(.tertiary)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.press)
        .fileDropTarget(p, model: model)
        .accessibilityIdentifier("folder-" + p)
        .swipeActions(edge: .trailing) {
            Button(tr("Delete")) { deleting = p }.tint(Palette.error)
            Button(tr("Rename")) { naming = .rename(p) }.tint(Palette.primary)
        }
        .contextMenu {
            Button(tr("Rename…"), systemImage: "pencil") { naming = .rename(p) }
            Button(tr("Delete"), systemImage: "trash", role: .destructive) { deleting = p }
        }
    }
}

/// Move to: the top or any folder, for a file or note.
struct MoveToMenu: View {
    @ObservedObject var model: AppModel
    let entry: Entry

    var body: some View {
        Menu(tr("Move to"), systemImage: "folder") {
            ForEach(model.moveTargets, id: \.self) { p in
                Button(p.isEmpty ? tr("Files") : p) { model.moveFile(entry, to: p) }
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
                TextField(tr("Folder name"), text: $name)
                    .onSubmit(done)
                    .onChange(of: name) { _, _ in taken = false }
                if taken {
                    Text(tr("There is already a folder with that name here.")).foregroundStyle(Palette.error)
                }
            }
            .formStyle(.grouped)
            .navigationTitle(isNew ? tr("New Folder") : tr("Rename Folder"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(isNew ? tr("Create") : tr("Rename"), action: done)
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
            .accessibilityLabel(tr("Add"))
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
    @Environment(\.openURL) private var openURL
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
                        Text(tr("Retired {0}", Date(timeIntervalSince1970: TimeInterval(entry.retiredAt)).formatted(date: .abbreviated, time: .omitted)))
                        Spacer()
                        Button(tr("Restore")) { model.setRetired(entry, false) }.vultiAction()
                    }
                }
            }
            if let pk = entry.passkey {
                Section {
                    LabeledContent(tr("Account"), value: pk.userName.isEmpty ? "—" : pk.userName)
                    LabeledContent(tr("Site"), value: pk.rpId)
                } header: {
                    Label(tr("Passkey"), systemImage: "person.badge.key.fill")
                } footer: {
                    Text(tr("When {0} asks for a passkey, choose Vulti and confirm it is you. Works while locked, on each device that has synced it.", pk.rpId))
                }
            }
            // A passkey for this login, kept as its own entry and shown here (`passkeyFolds`).
            ForEach(model.folded.of[entry.id] ?? [], id: \.id) { p in
                if let pk = p.passkey {
                    Section {
                        LabeledContent(tr("Passkey stored"), value: pk.rpId)
                        Button(tr("Remove passkey"), role: .destructive) { removing = p }.vultiDestructive()
                    } header: {
                        Label(tr("Passkey"), systemImage: "person.badge.key.fill")
                    } footer: {
                        Text(tr("When {0} asks for a passkey, choose Vulti and confirm it is you. Works while locked, on each device that has synced it.", pk.rpId))
                    }
                }
            }
            if !(entry.username.isEmpty && entry.password.isEmpty) && !(entry.passkey != nil && entry.password.isEmpty) {
                Section {
                    CopyRow(label: tr("Username"), value: entry.username)
                    CopyRow(label: tr("Password"), value: entry.password, secret: true)
                }
            }
            if let totp = entry.totp {
                Section { TotpRow(totp: totp) }
            }
            if let f = entry.secondFactor {
                Section {
                    LabeledContent(tr("Other two-factor"),
                                   value: [say(secondFactorLabel(method: f.method)), f.detail].filter { !$0.isEmpty }.joined(separator: " · "))
                }
            }
            // Label (SPEC.md 6.29): changed here, saved straight away.
            if entry.file == nil && entry.item == nil {
                Section {
                    LabelPicker(label: Binding(get: { entry.label }, set: { model.setLabel(entry, $0) }),
                                entries: model.contents.entries)
                }
            }
            HealthSection(health: model.health, entry: entry)
            UsageSection(model: model, id: entry.id, dates: dates)
            if entry.passkey == nil || !entry.password.isEmpty { OpenSiteSection(entry: entry) }
            if !entry.notes.isEmpty {
                Section(tr("Notes")) { Text(entry.notes).textSelection(.enabled) }
            }
            if !entry.passwordHistory.isEmpty {
                PasswordHistorySection(history: entry.passwordHistory)
            }
            if model.canShare(entry) { SharedSwitch(model: model, entry: entry) }
            Section {
                Toggle(tr("Show in decoy"), isOn: Binding(get: { model.decoyIds.contains(entry.id) },
                                                      set: { model.setDecoy(entry, $0) }))
                    // A retired login while "Use retired logins as decoy" is on.
                    .disabled(model.decoyFixed(entry))
            } footer: {
                Text(tr("The decoy vault opens when any other vault name is typed."))
            }
            // Retire and Delete, side by side at the end.
            Section {
                HStack {
                    // Retire (SPEC.md 6.28): the account is gone or unused; it leaves the list, Get and AutoFill.
                    if entry.retiredAt == 0 && entry.passkey == nil {
                        Button(tr("Retire")) { retire() }.vultiLink()
                            .help(tr("Retire: leaves the list, Get and AutoFill; restore it under sort Retired"))
                        Spacer()
                    }
                    Button(tr("Delete"), role: .destructive) { confirmDelete = true }.vultiDestructive()
                }
                .buttonStyle(.borderless)
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(entry.host.isEmpty ? "—" : Sites.shown(entry.host))
        .toolbar {
            // Open site (a gold icon) and Edit, at the top right.
            ToolbarItemGroup(placement: .primaryAction) {
                if entry.passkey == nil || !entry.password.isEmpty,
                   let s = openSiteUrl(host: entry.host, loginUrl: entry.loginUrl), let url = URL(string: s) {
                    Button { openURL(url) } label: { Label(tr("Open site"), systemImage: "safari").foregroundStyle(Palette.primary) }
                        .help(tr("Open site"))
                }
                // A passkey's site and account are the site's, not for editing.
                if entry.passkey == nil {
                    Button { editing = true } label: { Text(tr("Edit")).foregroundStyle(Palette.primary) }
                }
            }
        }
        .sheet(isPresented: $editing) { EntryForm(model: model, editing: entry, draft: nil, locked: false).vultiTheme() }
        .confirmationDialog(tr("Delete {0}?", entry.host), isPresented: $confirmDelete, titleVisibility: .visible) {
            Button(tr("Delete"), role: .destructive) {
                model.delete(entry)
                if !path.isEmpty { path.removeLast() }
            }
        } message: {
            if model.folded.of[entry.id] != nil { Text(tr("Its passkey stays in the vault as its own entry.")) }
        }
        .confirmationDialog(tr("Remove the passkey?"), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
                            titleVisibility: .visible) {
            Button(tr("Remove passkey"), role: .destructive) {
                if let p = removing { model.delete(p) }
                removing = nil
            }
        } message: {
            Text(tr("You can no longer sign in to {0} with it. The password stays.", removing?.passkey?.rpId ?? entry.host))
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
        Picker(tr("Label"), selection: Binding(get: { label }, set: { v in
            if v == Self.own { typed = ""; asking = true } else { label = v }
        })) {
            Text(EntryList.labelText("")).tag("")
            ForEach(menu, id: \.self) { l in Text(EntryList.labelText(l)).tag(l) }
            if !label.isEmpty && !menu.contains(label) { Text(EntryList.labelText(label)).tag(label) }
            Text(tr("Your own…")).tag(Self.own)
        }
        .alert(tr("Your own label"), isPresented: $asking) {
            TextField(tr("Label"), text: $typed)
            Button(tr("Cancel"), role: .cancel) {}
            Button(tr("Use")) { if let l = cleanLabel(text: typed), !l.isEmpty { label = l } }
                .disabled(cleanLabel(text: typed)?.isEmpty ?? true)
        } message: {
            Text(tr("24 characters at most."))
        }
    }
}

extension EntryDetail {
    /// "Added 2 Dec 2026 · Last used 4 Dec 2026 at 13:34", shown in Use.
    var dates: String? {
        entry.createdAt > 0 || (model.usedBefore[entry.id] ?? 0) > 0
            ? Dates.addedAndUsed(entry.createdAt, model.usedBefore[entry.id]) : nil
    }

    /// Retire, then back to the list, where it no longer shows.
    func retire() {
        model.setRetired(entry, true)
        if !path.isEmpty { path.removeLast() }
    }
}

/// A login's uses (SPEC.md 6.28): "Used 23 times · mostly on iPhone", how
/// many in the last 90 days, and a bar a month for the last 12. Before a
/// use is counted (opening the login counts one a moment later) it says
/// "Not used yet" over flat bars, at the same height, so the page does not
/// jump when the count comes in.
struct UsageSection: View {
    @ObservedObject var model: AppModel
    let id: String
    /// When it was added and last used, the section's last row.
    var dates: String? = nil

    var body: some View {
        if let (u, line) = model.usage(id) {
            let counted = u.total > 0 && line != nil
            Section(tr("Use")) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(counted ? line! : tr("Not used yet"))
                        .foregroundStyle(counted ? Palette.onSurface : .secondary)
                    Text(u.recent == 0 ? tr("None in the last 90 days") : tr("{0} in the last 90 days", u.recent))
                        .font(.callout).foregroundStyle(.secondary)
                    UsageBars(months: counted ? u.months.map(Int.init) : Array(repeating: 0, count: 12)).padding(.top, 6)
                }
                if let dates { Text(dates).foregroundStyle(.secondary) }
            }
        } else if let dates {
            Section { Text(dates).foregroundStyle(.secondary) }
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
        .accessibilityLabel(tr("Uses per month, last 12 months: {0}", months.map(String.init).joined(separator: ", ")))
    }
}

/// On a login's detail: its login page and alternate sites, if it has
/// them. Open site is the toolbar's.
struct OpenSiteSection: View {
    let entry: Entry

    var body: some View {
        if entry.loginUrl != nil || !entry.altHosts.isEmpty {
            Section {
                if let page = entry.loginUrl {
                    LabeledContent(tr("Login page")) {
                        Text(page).lineLimit(1).truncationMode(.middle).textSelection(.enabled)
                    }
                }
                if !entry.altHosts.isEmpty {
                    LabeledContent(tr("Alternate sites")) {
                        Text(entry.altHosts.joined(separator: ", ")).textSelection(.enabled)
                    }
                }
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
                Text(tr("Password history ({0})", history.count))
            }
        } footer: {
            Text(tr("Earlier passwords of this login. Only the current one is filled, shared or shown in the decoy."))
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
    /// Alternate sites (SPEC.md 6.32), as typed: commas between.
    @State private var altSites = ""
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
                    Picker(tr("Save to"), selection: $saveToShared) {
                        Text(tr("My vault")).tag(false)
                        Text(tr("Shared by {0}", from)).tag(true)
                    }
                }
                if lockedEdit {
                    // A locked Edit stays on its site: changing the site
                    // would be a different login.
                    LabeledContent(tr("Site"), value: site)
                    TextField(tr("Username"), text: $username).plainEntry()
                        #if os(iOS)
                        .textContentType(.username)
                        #endif
                } else {
                TextField(tr("Site"), text: $site).plainEntry()
                    #if os(iOS)
                    .keyboardType(.URL)
                    #endif
                TextField(tr("Username"), text: $username).plainEntry()
                    #if os(iOS)
                    .textContentType(.username)
                    #endif
                }
                HStack {
                    Group {
                        if reveal { TextField(tr("Password"), text: $password) } else { SecureField(tr("Password"), text: $password) }
                    }
                    .plainEntry()
                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.press)
                        .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
                    Button(action: generate) { Image(systemName: "wand.and.stars") }
                        .buttonStyle(.press)
                        .accessibilityLabel(generated ? tr("Generate another") : tr("Generate password"))
                        .help(tr("Generate password"))
                }
                if generated {
                    Stepper(trn(genWords, "{0} words"), value: $genWords, in: 2...5)
                        .onChange(of: genWords) { _, _ in generate() }
                    Toggle(tr("Numbers"), isOn: $genDigits)
                        .onChange(of: genDigits) { _, _ in generate() }
                    Toggle(tr("Special character"), isOn: $genSpecial)
                        .onChange(of: genSpecial) { _, _ in generate() }
                    Text(say(passwordStrength(style: genStyle)) + " " + tr("Turn off what a site does not allow; add a word to make up for it."))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                TextField(tr("Notes"), text: $notes, axis: .vertical).lineLimit(3...6)
                if !locked, editing != nil {
                    Section {
                        TextField(tr("Alternate sites"), text: $altSites).plainEntry()
                    } footer: {
                        Text(tr("Other sites this login also signs in on, with commas between. Filling it on another site adds that site here."))
                    }
                }
                if !locked {
                    LabelPicker(label: $label, entries: model.contents.entries)
                    Toggle(tr("Quick access"), isOn: $quick)
                    Section(tr("One-time code")) { oneTimeCodeSection }
                    Section(tr("Other two-factor")) {
                        Picker(tr("Method"), selection: $factorMethod) {
                            Text(tr("None")).tag("")
                            ForEach(secondFactorMethods(), id: \.self) { m in Text(say(secondFactorLabel(method: m))).tag(m) }
                        }
                        if !factorMethod.isEmpty {
                            TextField(factorDetailLabel, text: $factorDetail)
                                .autocorrectionDisabled()
                        }
                    }
                }
                if lockedEdit {
                    Section { EmptyView() } footer: { Text(tr("Approve at next unlock.")) }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(lockedEdit ? tr("Edit") : "")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { close(saved: false) }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) {
                    Button(tr("Save"), action: save).disabled(!canSave || saving).vultiAction()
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
            else { codeError = tr("That QR isn't a one-time-code setup code.") }
        }
    }

    /// The "One-time code" rows: a live preview with Remove once set, or the
    /// ways to add one (scan the site's QR, or enter a setup key).
    @ViewBuilder private var oneTimeCodeSection: some View {
        if let totp {
            TotpRow(totp: totp)
            // By default a code shows only with two of the vault's devices
            // (SPEC.md 6.23); on, it is whole on each device, as before.
            Toggle(tr("Code on one device"), isOn: Binding(get: { totp.alone }, set: { self.totp?.alone = $0 }))
            Button(tr("Remove code"), role: .destructive) { self.totp = nil }
        } else {
            Button { codeError = nil; scanning = true } label: { Label(tr("Scan QR code"), systemImage: "qrcode.viewfinder") }
            Button { codeError = nil; addingCode = true } label: { Label(tr("Enter setup key"), systemImage: "key") }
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
        guard locked, !lockedEdit, model.hasVault, let m = model.membership else { return nil }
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
        case "sms": tr("Phone number")
        case "email": tr("Email address")
        case "app": tr("Which app")
        case "key": tr("Which key")
        default: tr("How")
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
            altSites = EntryList.altSitesText(e)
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
            x.altHosts = EntryList.altSites(typed: altSites, host: x.host)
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
                        // An agent's new password (SPEC.md 6.22): kept only on purpose ("The site took it").
                        if p.agentChange {
                            Text(tr("An agent's new password that the site has not been seen to take. Keep it only if you saw the site accept it; otherwise the site still has the old one."))
                                .foregroundStyle(Palette.error)
                        }
                        // Colour by meaning: the one filled button applies it (gold Update, amber
                        // Retire), Keep both is neutral, Discard red, Keep it green.
                        HStack(spacing: 8) {
                            if let match = p.matches.first, p.agentChange {
                                Button(tr("The site took it")) { model.resolve(p, .update(entryId: match)) }
                                    .buttonStyle(.bordered)
                                    .tint(Palette.onSurfaceVariant)
                            }
                            if let match = p.matches.first, !p.agentChange {
                                // A member agent's Retire: retired as the user's Retire does (SPEC.md 6.28).
                                Button(p.retire ? tr("Retire") : tr("Update")) { model.resolve(p, .update(entryId: match)) }
                                    .buttonStyle(.borderedProminent)
                                    .tint(p.retire ? Palette.review : Palette.primary)
                            }
                            if !p.retire && !p.agentChange {
                                Button(tr("Keep both")) { model.resolve(p, .addAsNew) }
                                    .buttonStyle(.bordered)
                                    .tint(Palette.onSurfaceVariant)
                            }
                            Button(p.retire ? tr("Keep it") : tr("Discard"), role: p.retire ? nil : .destructive) { model.resolve(p, .reject) }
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
            if model.contents.pending.isEmpty { Text(tr("None")).foregroundStyle(.secondary) }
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
            var lines = [tr("Shared note edited")]
            if sets.contains("title") && current?.item?.title != item.title {
                lines.append(tr("Title: {0}", item.title.isEmpty ? tr("(none)") : item.title))
            }
            if sets.contains("notes") && current?.notes != p.notes {
                lines.append(p.notes.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? tr("Text removed") : tr("Text: {0}", p.notes))
            }
            return lines
        }
        if p.retire { return [p.username, tr("Asked to retire: no longer used")] }
        guard let current else { return [p.username] }
        let edit = p.editOf != nil
        // Only what Update sets (`changes`): the login keeps the rest.
        let sets = Set(p.changes)
        var lines: [String] = []
        lines.append(!edit || !sets.contains("username") || current.username == p.username
                     ? current.username : "\(current.username) → \(p.username)")
        if let line = EntryList.pendingPasswordLine(pendingPassword(save: p, current: current)) { lines.append(line) }
        if edit, sets.contains("notes"), current.notes != p.notes { lines.append(p.notes.isEmpty ? tr("Notes removed") : tr("Notes: {0}", p.notes)) }
        if edit, sets.contains("note_line") { lines.append(tr("Note added: {0}", p.noteLine)) }
        if edit, sets.contains("totp") { lines.append(current.totp != nil || current.ownerCode ? tr("New 2FA code") : tr("2FA code added")) }
        if edit, sets.contains("second_factor"), let f = p.secondFactor, f != current.secondFactor {
            lines.append(tr("Other two-factor: {0}", [say(secondFactorLabel(method: f.method)), f.detail].filter { !$0.isEmpty }.joined(separator: " · ")))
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
        LabeledContent(tr("One-time code")) {
            if failed {
                Text(tr("Invalid code")).foregroundStyle(Palette.error)
            } else {
                HStack(spacing: 12) {
                    Text(grouped(code))
                        .font(.title3.monospaced().weight(.medium))
                        .monospacedDigit()
                        .textSelection(.enabled)
                    CountdownRing(remaining: remaining, period: period)
                    Button { Clipboard.copy(code, secret: true) } label: { Image(systemName: "doc.on.doc") }
                        .buttonStyle(.press)
                        .foregroundStyle(Palette.primary)
                        .accessibilityLabel(tr("Copy code"))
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
        .accessibilityLabel(trn(remaining, "{0} seconds left"))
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
                TextField(tr("Setup key or otpauth:// link"), text: $key, axis: .vertical).plainEntry().lineLimit(1...4)
                if error {
                    Text(tr("That isn't a valid setup key.")).font(.caption).foregroundStyle(Palette.error)
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(tr("One-time code"))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(tr("Cancel")) { dismiss() }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) { Button(tr("Add"), action: add).disabled(key.isEmpty).vultiAction() }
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
            Button(tr("Cancel")) { dismiss() }
                .buttonStyle(SecondaryStyle(filled: true))
                .fixedSize()
                .padding()
        }
        .overlay(alignment: .bottomLeading) { GalleryButton(onCode: onCode).padding(24) }
        #else
        VStack(spacing: 20) {
            Text(tr("Hold the site's QR code up to the camera")).font(.headline)
            Text(tr("Or choose a picture of it, such as a screenshot.")).foregroundStyle(.secondary)
            QRScanner(onCode: onCode)
                .frame(width: 420, height: 315)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            HStack(spacing: 12) {
                Button { choosing = true } label: { Label(tr("Choose image"), systemImage: "photo") }
                Button(tr("Cancel"), role: .cancel) { dismiss() }.buttonStyle(SecondaryStyle())
            }
        }
        .padding(32)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let code = (try? Data(contentsOf: url)).flatMap(AppModel.qrText) { onCode(code) } else { noCode = true }
        }
        .alert(tr("No code in that image"), isPresented: $noCode) { Button(tr("OK")) {} }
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
        let keeps = model.oneDeviceVault ? tr("This is the vault's only device. Only a backup and the code and the key bring it back.")
            : model.twoDeviceVault ? tr("Your other device keeps the vault.") : tr("Your other two devices keep the vault.")
        return model.otherHome == nil ? keeps : keeps + " " + tr("Your other vault on this device stays.")
    }
    /// In the dialog: what goes with the home besides the vault.
    private var deleteLine: String {
        model.homes.holdsShared(model.home) ? keepsLine + " " + tr("Logins shared with this device are removed too.") : keepsLine
    }
    @State private var removing: CosignerRow?
    @State private var confirmRemove = false
    @State private var removeForm = false
    @State private var renaming = false
    /// On trial (Iroh.swift): this device's own setting, read at launch.
    @AppStorage(Iroh.offKey) private var irohOff = false

    var body: some View {
        NavigationStack {
            Form { Group {
                // On this device only, not in the vault.
                Toggle(tr("Remind me about unsynced passwords"), isOn: $model.remindUnsynced)
                if Iroh.isLinked {
                    Section {
                        Toggle(tr("Use iroh as well as tailcat"), isOn: Binding(get: { !irohOff }, set: { irohOff = !$0 }))
                        // What each has done when both were tried, on this device.
                        Text(NetTrial.line(.iroh)).font(.footnote).foregroundStyle(.secondary)
                        Text(NetTrial.line(.tailcat)).font(.footnote).foregroundStyle(.secondary)
                    } header: {
                        Text(tr("On trial"))
                    } footer: {
                        Text(tr("Between networks, Vulti tries both and uses the first to connect. Close and open Vulti after changing this."))
                    }
                }
                Section(tr("AutoFill")) {
                    HStack {
                        // Opens the system's AutoFill & Passwords settings, where Vulti is turned on.
                        Button {
                            ASSettingsHelper.openCredentialProviderAppSettings { _ in }
                        } label: {
                            // Gold, as every link is, so it reads as one to click.
                            Label {
                                SettingText(title: tr("Safari and apps"),
                                            detail: tr("Turn on Vulti in {0}.", HelpTopic.autofillSettings), link: true)
                            } icon: { Image(systemName: "key.viewfinder").foregroundStyle(Palette.primary) }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.press)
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
                            SettingText(title: tr("Sharing"), detail: model.sharingSummary)
                        } icon: { Image(systemName: "person.2") }
                    }
                }
                // The same in the decoy vault, on its own record.
                Section {
                    Toggle(isOn: Binding(get: { model.decoyRetired }, set: { model.setDecoyRetired($0) })) {
                        SettingText(title: tr("Use retired logins as decoy"),
                                    detail: tr("The decoy vault also shows every retired login."))
                    }
                } header: { Text(tr("Decoy")) }
                Section(tr("This vault")) {
                    LabeledContent(tr("Name")) {
                        HStack(spacing: 10) {
                            Text(model.vaultName)
                            Button(tr("Edit")) { renaming = true }.vultiLink()
                        }
                    }
                    // This vault's colour on this device: the app wears it.
                    LabeledContent(tr("Colour")) {
                        HStack(spacing: 10) {
                            Circle().fill(Palette.primary).frame(width: 16, height: 16)
                            Button(tr("Change")) { dismiss(); model.pickingColour = true }.vultiLink()
                        }
                    }
                    // Each device, and when it last synced (recorded in the vault).
                    ForEach(model.devices) { d in
                        LabeledContent(d.name) {
                            Text(d.isThis ? tr("This device")
                                 : d.syncedAt.map { tr("Synced {0}", $0.ago) } ?? tr("Not synced yet"))
                                .foregroundStyle(.secondary)
                        }
                        // Not seen for a month: Still have it?, under its row.
                        if let lost = model.lostDevices.first(where: { $0.id == d.id }) {
                            LostDeviceCard(model: model, lost: lost) { dismiss() }
                        }
                    }
                    // The watch that helps unlock: with the devices, though it holds no vault.
                    ForEach(model.cosigners) { c in
                        LabeledContent {
                            HStack(spacing: 14) {
                                if c.leftOut, model.canAddWatch {
                                    Button(tr("Add again")) { dismiss(); model.addCosigner() }.vultiLink()
                                }
                                Button(tr("Remove")) { removing = c; confirmRemove = true }.vultiLink()
                            }
                        } label: {
                            Label { SettingText(title: c.name, detail: c.detail) } icon: { Image(systemName: "applewatch") }
                        }
                    }
                    LabeledContent(tr("Key storage"), value: say(model.keyStorage.rawValue))
                    NavigationLink {
                        ActivityView(model: model).vultiTheme()
                    } label: {
                        Label {
                            SettingText(title: tr("Activity"), detail: tr("Unlocks, Gets and changes, on each device"))
                        } icon: { Image(systemName: "clock.arrow.circlepath") }
                    }
                }
                Section {
                    HStack {
                        Button(tr("Add device")) {
                            dismiss()
                            model.askAddDevice()
                        }
                        #if os(iOS)
                        .buttonStyle(.press) // the (?) beside it is a button of its own
                        #endif
                        Spacer()
                        HelpButton(topic: .newDevice)
                    }
                } footer: {
                    Text(model.oneDeviceVault
                         ? tr("Adds a second device. Needs only the new one. Your code and key stop working.")
                         : model.twoDeviceVault
                         ? tr("Adds a third device. Needs your other device and the new one. Your emergency key stops working.")
                         : tr("Replaces a lost device. Needs your other device and the new one. The lost device can no longer unlock the vault."))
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
                            SettingText(title: tr("Backup and export"), detail: tr("Encrypted backup, CSV, emergency key"))
                        } icon: { Image(systemName: "externaldrive") }
                    }
                }
                Section {
                    Button(tr("Delete vault"), role: .destructive) { typed = ""; deleting = true }.vultiDestructive()
                } footer: {
                    Text(keepsLine)
                }
                AboutSection()
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            // Delete vault, confirmed by typing DELETE in a dialog.
            .alert(tr("Delete vault"), isPresented: $deleting) {
                TextField(tr("Type DELETE"), text: $typed).plainEntry()
                Button(tr("Delete vault"), role: .destructive) {
                    guard typed == "DELETE" else { return }
                    dismiss()
                    model.deleteVault()
                }
                .disabled(typed != "DELETE")
                Button(tr("Cancel"), role: .cancel) {}
            } message: {
                Text(deleteLine)
            }
            .alert(tr("Remove {0}?", removing?.name ?? ""), isPresented: $confirmRemove, presenting: removing) { c in
                Button(tr("Remove"), role: .destructive) {
                    if c.dead { model.removeCosigner(c) }
                    else if model.oneDeviceVault { dismiss(); model.removeCosigner(c) }
                    else { removeForm = true }
                }
                Button(tr("Cancel"), role: .cancel) {}
            } message: { c in
                Text(c.dead ? tr("It already can't help unlock.")
                     : model.oneDeviceVault ? tr("Your code and spare key stop working too. You make new ones now.")
                     : model.twoDeviceVault ? tr("Your emergency key stops working too. You make a new one now, with both devices.")
                     : tr("Your emergency key stops working too. You make a new one now, with all three devices."))
            }
            .navigationDestination(isPresented: $removeForm) {
                ExportEmergencyView(model: model, removing: removing?.name ?? "", cancel: { removeForm = false }) { form in
                    guard let c = removing else { return }
                    dismiss()
                    model.removeCosigner(c, form: form)
                }
                .navigationBarBackButtonHidden()
                .vultiTheme()
            }
            .navigationTitle(tr("Settings"))
            #if !os(macOS)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button(tr("Done")) { dismiss() }.vultiAction() }
            }
            #endif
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
        // Top right, as on the iPhone: a Mac sheet puts its toolbar's buttons at the foot. Over the
        // title bar, so on Settings' own pages too; not on the forms that have their own Cancel.
        .overlay(alignment: .topTrailing) {
            if !renaming && !removeForm {
                Button { dismiss() } label: {
                    Text(tr("Done")).fontWeight(.semibold).foregroundStyle(Palette.primary)
                        .padding(.horizontal, 20).frame(height: 48).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .keyboardShortcut(.cancelAction)
                .ignoresSafeArea()
            }
        }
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
                    Button(tr("Make a new code and key"), action: newKeys)
                } footer: {
                    Text(tr("For when the code or key is lost. Both are replaced."))
                }
            } else {
                EmergencySettingsSection(twoDevices: model.twoDeviceVault) { exporting = true }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(tr("Backup and export"))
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
                    Text(tr("Nothing yet")).foregroundStyle(.secondary)
                }
                ForEach(model.activityRows) { row in
                    SettingText(title: row.text,
                                detail: "\(row.device) · \(row.at.formatted(date: .abbreviated, time: .shortened))")
                }
            } footer: {
                Text(tr("The last {0} events. Something you did not do here may mean someone else has one of your devices.", activityMaxShown()))
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(tr("Activity"))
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
                Guide(title: tr("Rename vault"), hint: model.oneDeviceVault ? nil
                    : model.twoDeviceVault ? tr("Needs your other device") : tr("Needs both other devices"))
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: tr("New name"), text: $name, focused: $focused, secure: true)
                    .onSubmit { focusedAgain = true }
                CapsuleField(icon: "key", prompt: tr("New name again"), text: $again, focused: $focusedAgain, secure: true)
                    .onSubmit(submit)
                if VaultNames.differ(name, again) { Hint(tr("The two names are not the same")) }
                Label(tr("Do not forget the new name. It is the only way in and cannot be recovered."),
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(Palette.review)
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Palette.review.opacity(0.12), in: RoundedRectangle(cornerRadius: 16))
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary(tr("Rename"), action: submit).disabled(!valid)
                Button(tr("Cancel"), role: .cancel, action: cancel)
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
                SettingText(title: tr("SSH agent"),
                            detail: tr("ssh and git sign with your SSH keys through Vulti. Vulti stays in the menu bar and opens at login."))
            }
            .onChange(of: on) { _, now in SshAgentSetting.openAtLogin(now) }
            if on {
                VStack(alignment: .leading, spacing: 6) {
                    Text(tr("Add to ~/.ssh/config")).font(.caption).foregroundStyle(.secondary)
                    Text(SshAgentSetting.configLines)
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                    Button {
                        Clipboard.copy(SshAgentSetting.configLines, secret: false)
                        copied = true
                    } label: { Image(systemName: copied ? "checkmark" : "doc.on.doc") }
                    .buttonStyle(.press)
                    .foregroundStyle(Palette.primary)
                    .accessibilityLabel(copied ? tr("Copied") : tr("Copy"))
                }
            }
        } header: { Text(tr("SSH agent")) }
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
            Toggle(tr("Shared"), isOn: Binding(get: { model.isMarkedShared(entry) },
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
                Button(tr("Show share code"), action: sharePhone)
            }
            Section(tr("Shared with")) { SharedWithRows(model: model, open: true) }
            #if os(macOS)
            Section(tr("Other accounts on this computer")) {
                // Those that have opened Vulti and do not get it yet.
                let accounts = model.shareAccounts.filter { c in !state.members.contains { $0.name == c.name && $0.kind == "mac" } }
                ForEach(accounts) { card in
                    HStack {
                        SettingText(title: card.name, detail: tr("Account here"))
                        Spacer()
                        Button(tr("Share")) { model.shareWithAccount(card) }.vultiLink()
                    }
                }
                if accounts.isEmpty {
                    Text(tr("No other account on this device has opened Vulti")).foregroundStyle(.secondary)
                }
            }
            #endif
            ShareChoiceSection(model: model, member: nil,
                               title: state.members.contains(where: \.own) ? tr("What they get by default") : tr("What they get"))
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(tr("Sharing"))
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
                if entries.isEmpty { Text(tr("None yet")).foregroundStyle(.secondary) }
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
                if whole && !locked && !entries.isEmpty { Text(tr("Turn off {0} to choose one by one", say(kind.plural))).textCase(nil) }
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(say(kind.plural))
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
            Text(tr("Not shared with anyone yet")).foregroundStyle(.secondary)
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
        let kind = m.kind == "mac" ? tr("Account here") : m.agent ? tr("Bot") : tr("Device")
        let status = m.synced.isEmpty ? tr("Nothing received yet") : m.synced == digest ? tr("Up to date") : tr("Update waiting")
        let seen = m.lastSeen == 0 ? tr("Never connected")
            : tr("Last connected {0}", Date(timeIntervalSince1970: TimeInterval(m.lastSeen)).ago)
        return "\(kind)\(m.own ? " · " + tr("Own choice") : "") · \(status) · \(seen)"
    }
}

/// "What they get" (docs/APP-UI.md "Sharing"): Everything, and a switch per
/// kind with "<n> of <m> shared", each row opening that kind's list. For
/// the default (`member` nil) or one member's own choice. `locked`: a
/// member on the default, shown greyed out.
struct ShareChoiceSection: View {
    @ObservedObject var model: AppModel
    let member: String?
    var title = tr("What they get")
    var locked = false

    var body: some View {
        let state = ShareOps.state(model.contents, member: member)
        Section {
            Toggle(tr("Everything"), isOn: Binding(get: { ShareOps.everything(state) },
                                               set: { model.setShareEverything($0, member: member) }))
                .disabled(locked)
            ForEach(model.shareRows(member: member)) { row in
                HStack {
                    NavigationLink {
                        ShareKindList(model: model, kind: row.kind, member: member, locked: locked).vultiTheme()
                    } label: {
                        SettingText(title: say(row.kind.plural), detail: row.count)
                    }
                    Toggle(say(row.kind.plural), isOn: Binding(get: { ShareOps.isOn(state, kind: row.kind.kind) },
                                                          set: { model.setShareKind(row.kind.kind, $0, member: member) }))
                        .labelsHidden()
                        .disabled(locked)
                }
            }
        } header: {
            Text(title)
        } footer: {
            VStack(alignment: .leading, spacing: 6) {
                Text(tr("Cards go without their CVV and PIN, and SSH keys without the private key. One-time codes stay with you. Photos on a card or ID are not shared."))
                Text(tr("They can look up, update and add to logins and notes, and only look at the rest. They can't unlock or see anything else."))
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
                        SettingText(title: tr("Same as everyone else"),
                                    detail: m.own ? tr("Off: {0} gets only what you choose here", m.name) : tr("{0} gets what Sharing chooses by default", m.name))
                    }
                } footer: {
                    Text(SharedWithRows.detail(m, digest: ShareOps.digest(model.contents, member: m.id)))
                }
                // On the default: what it gets now, greyed out.
                ShareChoiceSection(model: model, member: m.id, title: tr("What {0} gets", m.name), locked: !m.own)
                // A bot only (SPEC.md 6.33): Ask first or Always available, and its grants.
                if m.agent { BotLoginsSection(model: model, member: m) }
                Section {
                    Button(tr("Remove"), role: .destructive) { removing = true }.vultiDestructive()
                }
            } else {
                Text(tr("No longer shared with")).foregroundStyle(.secondary)
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(m?.name ?? tr("Sharing"))
        .confirmationDialog(m.map { tr("Stop sharing with {0}?", $0.name) } ?? "", isPresented: $removing, titleVisibility: .visible) {
            Button(tr("Remove"), role: .destructive) {
                if let m { model.removeMember(m) }
                dismiss()
            }
        } message: {
            Text(tr("Their device deletes what you shared next time it connects to an unlocked device of yours. Anything they copied or saved stays, files too, so change those passwords if it matters."))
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
    static var all: String { tr("All") }

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 52, maximum: 80), spacing: 8)], spacing: 8) {
            tile(Self.all, sections.reduce(0) { $0 + $1.rows.count }, spoken: tr("All"))
            ForEach(sections) { sec in
                tile(sec.letter, sec.rows.count, spoken: sec.letter == "#" ? tr("Other") : sec.letter)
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
            segment(.passwords, "key.fill", tr("Passwords"))
            segment(.files, "folder.fill", tr("Files"))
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
        Picker(tr("Show"), selection: $mode) {
            Image(systemName: "key.fill").accessibilityLabel(tr("Passwords")).help(tr("Passwords")).tag(ListMode.passwords)
            Image(systemName: "folder.fill").accessibilityLabel(tr("Files")).help(tr("Files")).tag(ListMode.files)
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
            .overlay { if logins.isEmpty { Text(tr("Deleted")).foregroundStyle(.secondary) } }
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
                Text(tr("All"))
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
                Text(trn(logins.count, "{0} accounts")).font(.subheadline).foregroundStyle(Palette.onSurfaceVariant)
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
                        Text(e.username.isEmpty ? tr("No username") : e.username)
                            .foregroundStyle(e.username.isEmpty ? Palette.onSurfaceVariant : Palette.onSurface)
                            .lineLimit(1).truncationMode(.middle)
                    }
                    Text(detail(e)).font(.caption).foregroundStyle(Palette.onSurfaceVariant).lineLimit(1)
                }
                Spacer(minLength: 8)
                if e.passkey != nil || model.folded.of[e.id] != nil {
                    Image(systemName: "person.badge.key.fill").foregroundStyle(.secondary).accessibilityLabel(tr("Passkey"))
                }
                if e.totp != nil {
                    Image(systemName: "clock.badge.checkmark").foregroundStyle(.secondary).accessibilityLabel(tr("2FA code"))
                }
                if model.sharedIds.contains(e.id) { DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared) }
                if model.decoyIds.contains(e.id) { DecoyLabel() }
            }
            .padding(.vertical, 4)
        }
    }

    private func detail(_ e: Entry) -> String {
        var parts: [String] = []
        let shown = Sites.shown(e.host)
        if shown != title { parts.append(shown) }
        parts.append(tr("Added {0}", Date(timeIntervalSince1970: TimeInterval(e.createdAt)).formatted(date: .abbreviated, time: .omitted)))
        if e.updatedAt > e.createdAt + 60 {
            parts.append(tr("changed {0}", Date(timeIntervalSince1970: TimeInterval(e.updatedAt)).formatted(date: .abbreviated, time: .omitted)))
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
            Text(tr("Getting your vault from {0}", fetching.from)).font(.subheadline.weight(.medium))
            ProgressView(value: Double(fetching.have), total: Double(max(fetching.total, 1)))
            Text(Self.count(fetching)).font(.caption).foregroundStyle(.secondary).monospacedDigit()
        }
        .padding(.vertical, 4)
        .accessibilityElement(children: .combine)
    }

    /// "340 of 1,234 changes".
    static func count(_ f: UnlockedDevice.Fetching) -> String {
        trn(f.total, "{1} of {0} changes", f.have.formatted())
    }
}
