// The vault list's logic, shared by every screen that shows it: search,
// sort, and building new or edited entries.
import Foundation

enum EntrySort: String, CaseIterable, Identifiable, Sendable {
    case name = "Name"
    case newest = "Newest"
    case changed = "Recently changed"
    var id: String { rawValue }
}

/// Shown beside the sort menu once the vault holds a file, a code or an item.
enum EntryFilter: String, CaseIterable, Identifiable, Sendable {
    case passwords = "Passwords"
    case files = "Files"
    case codes = "2FA"
    case cards = "card"
    case ids = "identity"
    case wifi = "wifi"
    case notes = "note"
    case ssh = "ssh"
    case all = "All"
    var id: String { rawValue }

    /// The item kind this filter shows, if it is one.
    var itemKind: ItemKind? { Items.kind(rawValue) }

    /// What the menu says: "Passwords", "Cards", "SSH keys".
    var label: String { itemKind?.plural ?? rawValue }

    /// The kind of `e`: a login with a password (a code alone is 2FA only),
    /// a file, anything with a one-time code, or an item of one kind.
    func matches(_ e: Entry) -> Bool {
        switch self {
        case .all: true
        case .passwords: e.file == nil && e.item == nil && !(e.password.isEmpty && e.username.isEmpty && e.totp != nil)
        case .files: e.file != nil
        case .codes: e.totp != nil
        default: e.item?.kind == rawValue
        }
    }

    /// The filter is offered once there is more than one kind to choose from.
    static func offered(_ entries: [Entry]) -> Bool {
        entries.contains { $0.file != nil || $0.totp != nil || $0.item != nil }
    }

    /// The options the menu lists: the login kinds always, an item kind
    /// only while the vault holds one (or it is the current choice).
    static func shown(_ entries: [Entry], current: EntryFilter) -> [EntryFilter] {
        allCases.filter { f in f.itemKind == nil || f == current || entries.contains(where: f.matches) }
    }
}

enum EntryList {
    /// What a row is called: a file's label, an item's title, a login's site.
    static func title(_ e: Entry) -> String { e.file?.label ?? e.item.map(Items.title) ?? e.host }

    /// "PDF · 1.2 MB": the file name's extension in capitals ("FILE" if it
    /// has none) and the size.
    static func fileSummary(_ f: FileRef) -> String { "\(fileKind(f.name)) · \(fileSize(f.size))" }

    static func fileKind(_ name: String) -> String {
        let ext = (name as NSString).pathExtension
        return ext.isEmpty ? "FILE" : ext.uppercased()
    }

    static func fileSize(_ bytes: UInt64) -> String {
        let f = ByteCountFormatter()
        f.countStyle = .file
        f.allowedUnits = [.useBytes, .useKB, .useMB]
        return f.string(fromByteCount: Int64(bytes))
    }

    /// Entries of the chosen kind matching `query` (site, username or
    /// notes; for a file its label and file name; for an item its title,
    /// kind and fields that are not secret; case-insensitive), in `sort`
    /// order. Ties fall back to name order; a file's name is its label, an
    /// item's its title.
    static func visible(_ entries: [Entry], query: String, sort: EntrySort, filter: EntryFilter = .all) -> [Entry] {
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        let kind = entries.filter(filter.matches)
        let matching = q.isEmpty ? kind : kind.filter {
            $0.host.lowercased().contains(q) || $0.username.lowercased().contains(q) || $0.notes.lowercased().contains(q)
                || ($0.file.map { $0.label.lowercased().contains(q) || $0.name.lowercased().contains(q) } ?? false)
                || ($0.item.map { itemSearchText(item: $0).contains(q) } ?? false)
        }
        let byName: (Entry, Entry) -> Bool = { a, b in
            let x = title(a).lowercased(), y = title(b).lowercased()
            if x != y { return x < y }
            let u = a.username.lowercased(), v = b.username.lowercased()
            if u != v { return u < v }
            return a.id < b.id
        }
        switch sort {
        case .name: return matching.sorted(by: byName)
        case .newest:
            return matching.sorted { $0.createdAt != $1.createdAt ? $0.createdAt > $1.createdAt : byName($0, $1) }
        case .changed:
            return matching.sorted { $0.updatedAt != $1.updatedAt ? $0.updatedAt > $1.updatedAt : byName($0, $1) }
        }
    }

    /// A new passkey's own entry: its site, its user name, no password.
    static func passkey(_ pk: Passkey, now: UInt64 = VaultOps.now()) -> Entry {
        Entry(id: VaultOps.newId(), host: pk.rpId, username: pk.userName, password: "", notes: "", quick: true,
              createdAt: now, updatedAt: now, deleted: false, passkey: pk)
    }

    /// A new entry from the + form (or a locked Add): new id, added now.
    /// `loginPage`: an address the user gave (typed, shared, a CSV row's
    /// URL); kept only as far as `loginPage(_:site:)` keeps it.
    static func new(site: String, username: String, password: String, notes: String = "",
                    quick: Bool = true, totp: Totp? = nil, loginPage: String = "", now: UInt64 = VaultOps.now()) -> Entry {
        let host = Sites.clean(site)
        return Entry(id: VaultOps.newId(), host: host, username: username.trimmingCharacters(in: .whitespaces),
                     password: password, notes: notes, quick: quick, createdAt: now, updatedAt: now, deleted: false, totp: totp,
                     loginUrl: Self.loginPage(loginPage, site: host))
    }

    /// The login page stored for what the user gave: scheme, host and path
    /// (the core's `normalizeLoginUrl`). nil: nothing to store.
    static func loginPage(_ address: String, site: String) -> String? {
        normalizeLoginUrl(address: address, site: Sites.clean(site))
    }

    /// An edit keeps `id` and `createdAt`. A changed password goes into
    /// the login's password history (`withPasswordHistory`).
    /// `loginPage`: what the form's Login page field holds; nil leaves the
    /// login page as it is.
    static func edited(_ e: Entry, site: String, username: String, password: String, notes: String, quick: Bool,
                       totp: Totp? = nil, loginPage: String? = nil, now: UInt64 = VaultOps.now()) -> Entry {
        var x = e
        x.host = Sites.clean(site)
        if let loginPage { x.loginUrl = Self.loginPage(loginPage, site: x.host) }
        x.username = username.trimmingCharacters(in: .whitespaces)
        x.password = password
        x.notes = notes
        x.quick = quick
        x.totp = totp
        return withPasswordHistory(previous: e, edited: x, now: now)
    }

    /// "Replaced 3 Mar 2026": when an earlier password stopped being used.
    static func replacedLine(_ p: PastPassword) -> String {
        "Replaced \(Date(timeIntervalSince1970: TimeInterval(p.replacedAt)).formatted(date: .abbreviated, time: .omitted))"
    }

    /// "N saved logins to review"
    static func pendingTitle(_ n: Int) -> String {
        n == 1 ? "1 saved login to review" : "\(n) saved logins to review"
    }
}
