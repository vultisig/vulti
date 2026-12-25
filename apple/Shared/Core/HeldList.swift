// What the vault list's screens show, and the core's index (`list_model.rs`)
// they ask for it.
import Foundation

/// Some of a list's entries in the order shown: looked up as they are read,
/// so a key press in a big vault copies only the rows on screen.
struct EntryRows: RandomAccessCollection, Redacted {
    private let entries: [Entry]
    private let at: [UInt32]

    init(_ entries: [Entry], _ at: [UInt32]) { self.entries = entries; self.at = at }
    init(_ entries: [Entry] = []) { self.init(entries, Array(0..<UInt32(entries.count))) }
    /// `rows`: the core's row numbers, four bytes each, the lowest first, as every Apple device has them.
    fileprivate init(_ entries: [Entry], rows: Data) { self.init(entries, HeldList.numbers(rows)) }

    var startIndex: Int { 0 }
    var endIndex: Int { at.count }
    subscript(i: Int) -> Entry { entries[Int(at[i])] }

    /// `top`, then the rest of these.
    fileprivate func after(_ top: EntryRows) -> EntryRows {
        let first = Set(top.at)
        return first.isEmpty ? self : EntryRows(entries, top.at + at.filter { !first.contains($0) })
    }
}

/// What the Passwords side shows for one search, sort, filter and segment.
struct ListRows: Redacted {
    var visible = EntryRows()
    var recent: [Entry] = []
    /// A flat list's rows: `recent` first, then the rest of `visible`.
    var flat = EntryRows()
    /// The ids of `recent`: their rows in a flat list show the clock.
    var recentIds: Set<String> = []
    /// Long lists (docs/APP-UI.md): Recent, letter sections, site rows and the tiles; otherwise one flat list.
    var long = false
    var sections: [ListSection] = []
    /// The letter tiles, once there are enough rows for them.
    var letters: [String] = []
    /// The filter is only offered while the vault holds a code or an item.
    var hasFiles = false
    /// There is a retired login: sort Retired is offered.
    var retired = false
    /// The filter's menu, and what each option would show (the segment applies; the search does not).
    var kinds: [(kind: EntryFilter, count: Int)] = []
    /// Sort Label or Username: the headings in order, and how many of `visible` each has.
    var groups: [(key: String, name: String, count: Int)] = []

    /// The groups of the first `n` rows.
    func groups(first n: Int) -> [(key: String, name: String, entries: [Entry])] {
        var from = 0
        return groups.compactMap { g in
            defer { from += g.count }
            let to = Swift.min(from + g.count, n)
            return from < to ? (g.key, g.name, Array(visible[from..<to])) : nil
        }
    }
}

/// `entries` as the core lists them. The index is made at the first question,
/// from what the core kept of the vault state `number` (`VaultContents.list`),
/// so no entry goes back to it; without one, from `entries`. With
/// `RustCore.list` off, the list that was written here (`ListBefore`).
final class HeldList: Redacted {
    let entries: [Entry]
    private let number: UInt64
    private var picked: (ids: Set<String>, pick: IndexPick)?
    private lazy var index: EntryIndex = {
        // An item without a title is called, and sorted, by its kind in the app's language.
        var words: [String: String] = [:]
        if RustCore.items {
            for word in Items.kinds.flatMap({ $0.types + [$0.name] }) where say(word) != word { words[word] = say(word) }
        }
        return entryIndex(list: number, words: words) ?? EntryIndex(entries: entries, words: words)
    }()

    init(_ contents: VaultContents) { entries = contents.entries; number = contents.list }
    init(_ entries: [Entry]) { self.entries = entries; number = 0 }

    /// Each passkey shown with a login, and the login's id.
    private(set) lazy var passkeys: [(passkey: Entry, login: String)] = {
        // Most vaults hold no passkey: nothing to ask the core then.
        guard entries.contains(where: { $0.passkey != nil && !$0.deleted }) else { return [] }
        return RustCore.list ? index.passkeys().map { (entries[Int($0.passkey)], entries[Int($0.login)].id) } : ListBefore.passkeys(entries)
    }()

    /// The entries the lists show: all but a passkey shown with its login.
    private(set) lazy var listed: [Entry] = {
        let hidden = Set(passkeys.map(\.passkey.id))
        return hidden.isEmpty ? entries : entries.filter { !hidden.contains($0.id) }
    }()

    // MARK: the Passwords side

    /// Files and notes are on the Files side, and a search here still finds
    /// notes; the shared segment (`shared`) lists what other people get of
    /// every kind. `only`: a segment's own set, in which a retired login is
    /// listed by its kind; nil for the whole vault. `used`: when entries were
    /// opened on this device.
    func view(query: String = "", sort: EntrySort = .name, filter: EntryFilter = .all, factor: TwoFactor? = nil,
              only: Set<String>? = nil, shared: Bool = false, used: [String: UInt64] = [:]) -> ListRows {
        guard RustCore.list else {
            return ListBefore.view(self, query: query, sort: sort, filter: filter, factor: factor, only: only, shared: shared, used: used)
        }
        return byCore(query: query, sort: sort, filter: filter, factor: factor, only: only, shared: shared, used: used)
    }

    /// `view` by the core, whichever is built in.
    func byCore(query: String, sort: EntrySort, filter: EntryFilter, factor: TwoFactor?, only: Set<String>?, shared: Bool,
                used: [String: UInt64]) -> ListRows {
        let v = ask(query, sort, filter, factor, only, shared ? .shared : only != nil ? .decoy : .all, used)
        var r = ListRows()
        r.visible = EntryRows(entries, rows: v.rows)
        r.recent = Array(EntryRows(entries, rows: v.recent))
        r.recentIds = Set(r.recent.map(\.id))
        r.long = v.long
        r.sections = sections(v)
        r.letters = v.lines.count / 4 >= EntryList.indexFrom ? r.sections.map(\.letter) : []
        r.hasFiles = v.filter
        r.retired = v.retired
        r.kinds = !v.filter ? [] : EntryFilter.allCases.enumerated()
            .filter { i, f in f != .files && f != .notes && (f.itemKind == nil || f == filter || v.held[i]) }
            .map { ($1, Int(v.counts[$0])) }
        r.groups = v.groups.map { g in
            (g.key, sort == .label ? EntryList.labelText(g.name) : g.name.isEmpty ? EntryList.noUsername : g.name, Int(g.count))
        }
        // Under a label or a username Recent is not moved first, or the groups would split.
        r.flat = v.long || !v.groups.isEmpty ? r.visible : r.visible.after(EntryRows(entries, rows: v.recent))
        return r
    }

    /// The 2FA filter's choices, and how many logins (of `only`) go each way.
    func ways(only: Set<String>? = nil) -> [(way: TwoFactor, count: Int)] {
        RustCore.list ? waysByCore(only: only) : ListBefore.ways(self, only: only)
    }

    func waysByCore(only: Set<String>?) -> [(way: TwoFactor, count: Int)] {
        index.factors(only: only.map(pick)).map { c in
            let way: TwoFactor = switch c.factor {
            case .vulti: .vulti
            case .email(let address): .email(address)
            case .number(let digits): .number(digits: digits, shown: c.shown)
            case .other: .other
            case .none: .none
            }
            return (way, Int(c.count))
        }
    }

    /// A site page: the logins of `site` (a `rootKey`), those in Recent
    /// (`used`) first, newest first, then the rest by username.
    func logins(site: String, used: [String: UInt64]) -> [Entry] {
        RustCore.list ? Array(rows(index.site(host: site, used: used))) : ListBefore.siteLogins(listed, site: site, used: used)
    }

    // MARK: the Files side

    func folders(extra: some Sequence<String> = [String]()) -> FolderPaths {
        RustCore.list ? FolderPaths(index.folders(extra: Array(extra))) : ListBefore.folders(entries, extra: extra)
    }
    /// The files and notes right inside `folder`, by label.
    func files(in folder: String) -> [Entry] {
        RustCore.list ? Array(rows(index.filesIn(folder: folder))) : ListBefore.files(in: folder, entries)
    }
    /// How many files and notes are in `folder`, at any depth.
    func count(in folder: String) -> Int {
        RustCore.list ? Int(index.countIn(folder: folder)) : ListBefore.count(in: folder, entries)
    }
    func filesFound(_ query: String) -> [Entry] {
        RustCore.list ? Array(rows(index.filesFound(query: query))) : ListBefore.search(entries, query)
    }
    /// What to save so that folder `from` becomes `to` (`FileTree.movedFiles`).
    func moved(from: String, to: String) -> [Entry] {
        RustCore.list ? index.moved(from: from, to: to).map { FileTree.placed(entries[Int($0.row)], in: $0.folder) }
            : ListBefore.movedFiles(entries, from: from, to: to)
    }

    // MARK: the old names (EntryList), whatever side an entry is on

    func visible(query: String, sort: EntrySort, filter: EntryFilter, factor: TwoFactor?, only: Set<String>?) -> [Entry] {
        RustCore.list ? Array(rows(ask(query, sort, filter, factor, only, nil, [:]).rows))
            : ListBefore.visible(entries, query: query, sort: sort, filter: filter, factor: factor, only: only)
    }
    func filters(current: EntryFilter) -> [EntryFilter] {
        guard RustCore.list else { return ListBefore.filters(entries, current: current) }
        let held = ask("", .name, .all, nil, nil, nil, [:]).held
        return EntryFilter.allCases.enumerated().filter { i, f in f.itemKind == nil || f == current || held[i] }.map(\.element)
    }
    func sections() -> [ListSection] { sections(ask("", .name, .all, nil, nil, nil, [:])) }
    /// Every entry under its heading, in the order it has here.
    func grouped(_ sort: EntrySort) -> [(key: String, name: String, entries: [Entry])] {
        let v = ask("", sort, .all, nil, Set(entries.map(\.id)), nil, [:])
        let at = Self.numbers(v.rows)
        var from = 0
        return v.groups.map { g in
            defer { from += Int(g.count) }
            return (g.key, g.name.isEmpty ? EntryList.noUsername : g.name, Array(EntryRows(entries, at[from..<from + Int(g.count)].sorted())))
        }
    }

    // MARK: asking the core

    private func pick(_ ids: Set<String>) -> IndexPick {
        if let picked, picked.ids == ids { return picked.pick }
        let pick = index.pick(ids: Array(ids))
        picked = (ids, pick)
        return pick
    }

    private func ask(_ query: String, _ sort: EntrySort, _ filter: EntryFilter, _ factor: TwoFactor?, _ only: Set<String>?,
                     _ pill: IndexPill?, _ used: [String: UInt64]) -> IndexView {
        let sort: IndexSort = switch sort {
        case .name: .name
        case .newest: .newest
        case .changed: .changed
        case .label: .label
        case .username: .username
        case .retired: .retired
        }
        let way: IndexFactor? = factor.map {
            switch $0 {
            case .vulti: .vulti
            case .email(let a): .email(address: a)
            case .number(let digits, _): .number(digits: digits)
            case .other: .other
            case .none: IndexFactor.none
            }
        }
        return index.view(ask: IndexAsk(query: query, sort: sort, kind: Self.kind(filter), factor: way, pill: pill, used: used),
                          only: only.map(pick))
    }

    private static func kind(_ f: EntryFilter) -> IndexKind {
        switch f {
        case .passwords: .passwords
        case .files: .files
        case .codes: .codes
        case .cards: .cards
        case .ids: .ids
        case .wifi: .wifi
        case .notes: .notes
        case .secrets: .secrets
        case .all: .all
        }
    }

    fileprivate static func numbers(_ rows: Data) -> [UInt32] {
        [UInt32](unsafeUninitializedCapacity: rows.count / 4) { to, n in
            n = rows.copyBytes(to: UnsafeMutableRawBufferPointer(to)) / 4
        }
    }
    private func rows(_ d: Data) -> EntryRows { EntryRows(entries, rows: d) }

    private func sections(_ v: IndexView) -> [ListSection] {
        guard v.long else { return [] }
        let lines = Self.numbers(v.lines)
        let sites = Dictionary(uniqueKeysWithValues: v.sites.map { (Int($0.line), $0) })
        var from = 0
        return zip(v.letters, v.letterLines).map { letter, n in
            defer { from += Int(n) }
            return ListSection(letter: String(letter), rows: (from..<from + Int(n)).map { i in
                sites[i].map { .site($0.shown, Array(rows($0.logins))) } ?? .entry(entries[Int(lines[i])])
            })
        }
    }
}

/// The core's `file_size`, in the app's language (`EntryList.fileSize` hides its name).
func coreFileSize(_ bytes: UInt64) -> String { fileSize(bytes: bytes, point: "\(Words.decimalPoint)") }
