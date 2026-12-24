// The vault list as it was written here: what `HeldList`, `EntryList` and
// `FileTree` answer with `RustCore.list` off, and what the core's is compared
// with (Harness/ListTest.swift).
import Foundation

enum ListBefore {
    static func passkeys(_ entries: [Entry]) -> [(passkey: Entry, login: String)] {
        let byId = Dictionary(entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        return passkeyFolds(entries: entries).compactMap { f in byId[f.passkey].map { ($0, f.login) } }
    }

    /// The Passwords side, as VaultList put it together (`HeldList.view`).
    static func view(_ list: HeldList, query: String, sort: EntrySort, filter: EntryFilter, factor: TwoFactor?,
                     only: Set<String>?, shared: Bool, used: [String: UInt64]) -> ListRows {
        // Files and notes live in the explorer; this side holds everything
        // else. A search here still finds notes, and `shared` lists what
        // other people get of every kind, files and notes too.
        let searching = !Sites.trim(query).isEmpty
        let entries = list.listed.filter { shared || ($0.file == nil && (searching || !FileTree.isNote($0))) }
        var r = ListRows()
        r.hasFiles = offered(entries)
        r.retired = list.entries.contains { $0.retiredAt != 0 }
        let kind = r.hasFiles ? filter : .all, way = kind == .codes ? factor : nil
        // With "Use retired logins as decoy" the decoy's retired logins are listed here too; what is shared is not.
        let shown = visible(entries, query: query, sort: sort, filter: kind, factor: way, only: shared ? nil : only)
            .filter { e in !shared || only?.contains(e.id) ?? true }
        r.long = sort == .name && !searching && only == nil
        r.sections = r.long ? sections(shown) : []
        r.letters = r.sections.reduce(0) { $0 + $1.rows.count } >= EntryList.indexFrom ? r.sections.map(\.letter) : []
        r.visible = EntryRows(shown)
        // Sort Retired has no Recent group.
        r.recent = sort == .retired ? [] : EntryList.recent(shown, used: used)
        r.recentIds = Set(r.recent.map(\.id))
        // Sort Label keeps its order: Recent is not moved first, or the label groups would split.
        r.flat = r.long || sort == .label || sort == .username || sort == .retired ? r.visible : EntryRows(EntryList.recentFirst(shown, r.recent))
        // Inside a segment's set a retired login counts by its kind (the decoy shows it).
        let counted = list.listed.filter { e in (shared || FileTree.folder(e) == nil) && only?.contains(e.id) ?? (e.retiredAt == 0) }.map(unretired)
        r.kinds = !r.hasFiles ? [] : filters(list.entries, current: filter).filter { $0 != .files && $0 != .notes }
            .map { f in (f, counted.filter { matches($0, f) }.count) }
        if sort == .label { r.groups = labelGroups(shown).map { ($0.label, EntryList.labelText($0.label), $0.entries.count) } }
        if sort == .username { r.groups = usernameGroups(shown).map { ($0.key, $0.name, $0.entries.count) } }
        return r
    }

    static func ways(_ list: HeldList, only: Set<String>?) -> [(way: TwoFactor, count: Int)] {
        let counted = list.listed.filter { e in FileTree.folder(e) == nil && only?.contains(e.id) ?? (e.retiredAt == 0) }.map(unretired)
        return shownWays(list.listed).map { w in (w, counted.filter { goes($0, w) }.count) }
    }

    // MARK: the filters

    /// Whether `e` is of `kind`: a login with a password (a code alone is 2FA only),
    /// a file, anything with a 2FA (a one-time code, or a second factor that
    /// goes elsewhere), or an item of one kind. A
    /// retired login is none of them: it is listed only by sort Retired.
    static func matches(_ e: Entry, _ kind: EntryFilter) -> Bool {
        if e.retiredAt != 0 { return false }
        return switch kind {
        case .all: true
        case .passwords: e.file == nil && e.item == nil && !(e.password.isEmpty && e.username.isEmpty && e.totp != nil)
        case .files: e.file != nil
        case .codes: e.totp != nil || (e.secondFactor != nil && e.file == nil && e.item == nil)
        default: e.item.map { Items.kind($0.kind)?.group ?? $0.kind } == kind.rawValue
        }
    }

    /// The filter is offered once there is more than one kind to choose from.
    static func offered(_ entries: [Entry]) -> Bool {
        entries.contains { $0.retiredAt == 0 && ($0.file != nil || $0.totp != nil || $0.item != nil) }
    }

    /// The options the menu lists: the login kinds always, an item kind
    /// only while the vault holds one (or it is the current choice).
    static func filters(_ entries: [Entry], current: EntryFilter) -> [EntryFilter] {
        EntryFilter.allCases.filter { f in f.itemKind == nil || f == current || entries.contains { matches($0, f) } }
    }

    static func digits(_ s: String) -> String { String(s.filter(\.isNumber)) }

    /// Whether `e` (not retired) goes this way.
    static func goes(_ e: Entry, _ way: TwoFactor) -> Bool {
        let sf = e.secondFactor
        switch way {
        case .vulti: return e.totp != nil
        case .email(let a):
            return sf?.method == "email" && sf!.detail.trimmingCharacters(in: .whitespaces).lowercased() == a
        case .number(let d, _): return sf?.method == "sms" && digits(sf!.detail) == d
        case .other: return sf.map { $0.method != "email" && $0.method != "sms" } ?? false
        case .none:
            return e.totp == nil && sf == nil && matches(unretired(e), .passwords)
        }
    }

    static func shownWays(_ entries: [Entry]) -> [TwoFactor] {
        let live = entries.filter { $0.retiredAt == 0 && $0.file == nil && $0.item == nil }
        var out: [TwoFactor] = []
        if live.contains(where: { $0.totp != nil }) { out.append(.vulti) }
        let emails = Set(live.compactMap { e in e.secondFactor.flatMap {
            $0.method == "email" ? $0.detail.trimmingCharacters(in: .whitespaces).lowercased() : nil } })
        out += emails.sorted().map { .email($0) }
        var numbers: [String: String] = [:]
        for e in live { if let sf = e.secondFactor, sf.method == "sms" {
            let d = digits(sf.detail)
            if numbers[d] == nil { numbers[d] = sf.detail.trimmingCharacters(in: .whitespaces) }
        } }
        out += numbers.keys.sorted().map { .number(digits: $0, shown: numbers[$0]!) }
        if live.contains(where: { goes($0, .other) }) { out.append(.other) }
        if live.contains(where: { goes($0, TwoFactor.none) }) { out.append(.none) }
        return out
    }

    // MARK: the rows

    /// Whether the list shows `e` under `filter` and, with 2FA, `factor`.
    static func shows(_ e: Entry, _ filter: EntryFilter, _ factor: TwoFactor?) -> Bool {
        guard filter == .codes, let factor else { return matches(e, filter) }
        return e.retiredAt == 0 && goes(e, factor)
    }

    /// `e` as if not retired (its kind, for a pill's own set).
    static func unretired(_ e: Entry) -> Entry {
        guard e.retiredAt != 0 else { return e }
        var c = e; c.retiredAt = 0; return c
    }

    static func fileType(_ name: String) -> String { (name as NSString).pathExtension.uppercased() }

    static func fileSize(_ bytes: UInt64) -> String {
        if bytes < 1000 { return "\(bytes) B" }
        if bytes < 999_500 { return "\((bytes + 500) / 1000) KB" }
        let tenths = (bytes / 50_000 + 1) / 2
        return "\(tenths / 10)\(Words.decimalPoint)\(tenths % 10) MB"
    }

    static func visible(_ entries: [Entry], query: String, sort: EntrySort, filter: EntryFilter = .all,
                        factor: TwoFactor? = nil, only: Set<String>? = nil) -> [Entry] {
        let q = Sites.fold(Sites.trim(query))
        let pool = only.map { ids in entries.filter { ids.contains($0.id) } } ?? entries
        let kind = sort == .retired ? pool.filter { $0.retiredAt != 0 }
            : only != nil ? pool.filter { shows(unretired($0), filter, factor) }
            : pool.filter { shows($0, filter, factor) }
        // A number searched for matches a 2FA number however it is spaced.
        let qDigits = digits(q)
        let byNumber = qDigits.count >= 4 && q.allSatisfy { $0.isNumber || " +-().".contains($0) }
        let matching = q.isEmpty ? kind : kind.filter {
            Sites.rootName($0.host).contains(q) || (Sites.has(q, ".") && Sites.fold(Sites.shown($0.host)).unicodeScalars.starts(with: q.unicodeScalars)) || Sites.fold($0.username).contains(q)
                || ($0.item != nil && Sites.fold($0.notes).contains(q))
                || ($0.file.map { Sites.fold($0.label).contains(q) || Sites.fold($0.name).contains(q) } ?? false)
                || ($0.item.map { Sites.fold(itemSearchText(item: $0)).contains(q) } ?? false)
                || ($0.secondFactor.map { sf in Sites.fold(sf.detail).contains(q)
                    || (byNumber && digits(sf.detail).contains(qDigits)) } ?? false)
        }
        // Each entry's lowercased title and user name once, not at every comparison.
        typealias Keyed = (e: Entry, t: String, u: String)
        let keyed: [Keyed] = matching.map { ($0, Sites.fold(EntryList.title($0)), Sites.fold($0.username)) }
        let byName: (Keyed, Keyed) -> Bool = { a, b in
            if a.t != b.t { return a.t < b.t }
            if a.u != b.u { return a.u < b.u }
            return a.e.id < b.e.id
        }
        switch sort {
        case .name: return keyed.sorted(by: byName).map(\.e)
        case .newest:
            return keyed.sorted { $0.e.createdAt != $1.e.createdAt ? $0.e.createdAt > $1.e.createdAt : byName($0, $1) }.map(\.e)
        case .changed:
            return keyed.sorted { $0.e.updatedAt != $1.e.updatedAt ? $0.e.updatedAt > $1.e.updatedAt : byName($0, $1) }.map(\.e)
        case .retired:
            return keyed.sorted { $0.e.retiredAt != $1.e.retiredAt ? $0.e.retiredAt > $1.e.retiredAt : byName($0, $1) }.map(\.e)
        case .username:
            return usernameGroups(keyed.sorted(by: byName).map(\.e)).flatMap(\.entries)
        case .label:
            let place = labelPlaces(matching, menu: EntryList.labelChoices(matching))
            return keyed.map { ($0, place($0.e)) }
                .sorted { $0.1 != $1.1 ? $0.1 < $1.1 : byName($0.0, $1.0) }.map(\.0.e)
        }
    }

    /// Each of `rows`' place in `menu`, their menu: its own label, or the one
    /// the menu kept for it. Which of two labels are one is the core's to say
    /// (`labelMenu` keeps one of them), never this platform's idea of upper
    /// and lower case or of equal text: a login under a label the menu does
    /// not have would be under No label. That, the last place, is for none.
    private static func labelPlaces(_ rows: [Entry], menu: [String]) -> (Entry) -> Int {
        // By bytes: two Swift strings are equal when they only look the same.
        let exact = Dictionary(menu.enumerated().map { (Data($0.element.utf8), $0.offset) }, uniquingKeysWith: { a, _ in a })
        var places: [Data: Int] = [Data(): menu.count]
        for e in rows {
            let l = EntryList.labelOf(e), k = Data(l.utf8)
            if places[k] != nil { continue }
            places[k] = exact[k] ?? menu.firstIndex {
                !EntryList.labels.contains($0) && labelMenu(inUse: [$0, l]).count == EntryList.labels.count + 1
            } ?? menu.count
        }
        return { places[Data(EntryList.labelOf($0).utf8)] ?? menu.count }
    }

    static func labelGroups(_ rows: [Entry]) -> [(label: String, entries: [Entry])] {
        let menu = EntryList.labelChoices(rows)
        let by = Dictionary(grouping: rows, by: labelPlaces(rows, menu: menu))
        return (menu + [""]).enumerated().compactMap { i, l in by[i].map { (l, $0) } }
    }

    /// The username `e` is grouped under, lowercased and trimmed; "" (No
    /// username) for a file or an item.
    static func usernameKey(_ e: Entry) -> String {
        e.file == nil && e.item == nil ? Sites.fold(Sites.trim(e.username)) : ""
    }

    static func usernameGroups(_ rows: [Entry]) -> [(key: String, name: String, entries: [Entry])] {
        let by = Dictionary(grouping: rows, by: usernameKey)
        let named = by.keys.filter { !$0.isEmpty }.sorted().map { k in
            ("user:" + k, Sites.trim(by[k]![0].username), by[k]!)
        }
        return named + (by[""].map { [("user:", EntryList.noUsername, $0)] } ?? [])
    }

    static func letter(_ title: String) -> String {
        let folded = title.trimmingCharacters(in: .whitespaces)
            .folding(options: [.diacriticInsensitive, .caseInsensitive, .widthInsensitive], locale: nil).uppercased()
        guard let c = folded.unicodeScalars.first, c.isASCII, c.properties.isAlphabetic else { return "#" }
        return String(Character(c))
    }

    /// A login (not a file or an item) with a site: what site rows group.
    static func groupable(_ e: Entry) -> Bool { e.file == nil && e.item == nil && !e.host.isEmpty }

    static func sections(_ byName: [Entry]) -> [ListSection] {
        var bySite: [String: [Entry]] = [:]
        for e in byName where groupable(e) { bySite[EntryList.rootKey(e.host), default: []].append(e) }
        var rows: [String: [ListRow]] = [:]
        var placed = Set<String>()
        for e in byName {
            let key = letter(EntryList.title(e))
            if groupable(e), let same = bySite[EntryList.rootKey(e.host)], same.count > 1 {
                let site = EntryList.rootKey(e.host)
                guard placed.insert(site).inserted else { continue }
                let logins = same.sorted { a, b in
                    let u = Sites.fold(a.username), v = Sites.fold(b.username)
                    return u != v ? u < v : a.id < b.id
                }
                rows[key, default: []].append(.site(Sites.shown(e.host), logins))
            } else {
                rows[key, default: []].append(.entry(e))
            }
        }
        return rows.keys.sorted { a, b in a == "#" ? b != "#" : (b == "#" ? false : a < b) }
            .map { ListSection(letter: $0, rows: rows[$0]!) }
    }

    static func siteLogins(_ entries: [Entry], site: String, used: [String: UInt64]) -> [Entry] {
        entries.filter { groupable($0) && $0.retiredAt == 0 && EntryList.rootKey($0.host) == site }.sorted { a, b in
            let x = used[a.id], y = used[b.id]
            if x != y { return EntryList.later(x, y) }
            let u = Sites.fold(a.username), v = Sites.fold(b.username)
            return u != v ? u < v : a.id < b.id
        }
    }

    // MARK: the folders

    /// Paths or names in the order shown; two that compare as equal by their bytes.
    static func before(_ a: String, _ b: String) -> Bool {
        switch a.localizedStandardCompare(b) {
        case .orderedAscending: true
        case .orderedDescending: false
        case .orderedSame: a.utf8.lexicographicallyPrecedes(b.utf8)
        }
    }

    private static func byLabel(_ a: Entry, _ b: Entry) -> Bool {
        FileTree.label(a).localizedStandardCompare(FileTree.label(b)) == .orderedAscending
    }

    /// The live files and notes.
    static func files(_ entries: [Entry]) -> [Entry] {
        entries.filter { FileTree.folder($0) != nil && !$0.deleted }
    }

    static func folders(_ entries: [Entry], extra: some Sequence<String>) -> FolderPaths {
        var all = FolderPaths()
        for p in files(entries).map({ FileTree.folder($0)! }) + Array(extra) {
            var p = p
            while !p.isEmpty, all.insert(p) { p = FileTree.parent(p) }
        }
        return all
    }

    static func subfolders(of folder: String, in folders: some Sequence<String>) -> [String] {
        folders.filter { !$0.isEmpty && FileTree.same(FileTree.parent($0), folder) }.sorted { before(FileTree.name($0), FileTree.name($1)) }
    }

    static func files(in folder: String, _ entries: [Entry]) -> [Entry] {
        files(entries).filter { FileTree.same(FileTree.folder($0)!, folder) }.sorted(by: byLabel)
    }

    /// True when `path` is `folder` or inside it.
    static func within(_ path: String, _ folder: String) -> Bool {
        folder.isEmpty || FileTree.same(path, folder) || path.utf8.starts(with: (folder + "/").utf8)
    }

    static func count(in folder: String, _ entries: [Entry]) -> Int {
        files(entries).filter { within(FileTree.folder($0)!, folder) }.count
    }

    static func moved(_ path: String, from: String, to: String) -> String {
        guard within(path, from), !from.isEmpty else { return path }
        return folderPath(folder: to + String(decoding: path.utf8.dropFirst(from.utf8.count), as: UTF8.self))
    }

    static func movedFiles(_ entries: [Entry], from: String, to: String) -> [Entry] {
        files(entries).compactMap { e in
            let old = FileTree.folder(e)!
            let new = moved(old, from: from, to: to)
            return FileTree.same(new, old) ? nil : FileTree.placed(e, in: new)
        }
    }

    static func search(_ entries: [Entry], _ query: String) -> [Entry] {
        let q = Sites.fold(Sites.trim(query))
        return files(entries).filter { e in
            guard !q.isEmpty else { return true }
            let other = e.file?.name ?? e.notes
            return Sites.fold(FileTree.label(e)).contains(q) || Sites.fold(other).contains(q)
                || Sites.fold(FileTree.folder(e)!).contains(q)
        }
        .sorted(by: byLabel)
    }

    static func named(_ name: String, in parent: String, taken: FolderPaths, renaming: String?) -> String? {
        let path = FileTree.join(parent, name.replacingOccurrences(of: "/", with: "-"))
        guard !path.isEmpty, FileTree.same(FileTree.parent(path), parent) else { return nil }
        if let renaming, FileTree.same(path, renaming) { return path }
        return taken.contains(path) ? nil : path
    }
}
