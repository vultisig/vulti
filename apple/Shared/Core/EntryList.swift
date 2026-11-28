// The vault list's logic, shared by every screen that shows it: search,
// sort, and building new or edited entries.
import Foundation

enum EntrySort: String, CaseIterable, Identifiable, Sendable {
    case name = "Name"
    case newest = "Newest"
    case changed = "Recently changed"
    var id: String { rawValue }
}

/// Shown beside the sort menu once the vault holds a file.
enum EntryFilter: String, CaseIterable, Identifiable, Sendable {
    case passwords = "Passwords"
    case files = "Files"
    case codes = "2FA"
    case all = "All"
    var id: String { rawValue }

    /// The kind of `e`: a login with a password (a code alone is 2FA only),
    /// a file, or anything with a one-time code.
    func matches(_ e: Entry) -> Bool {
        switch self {
        case .all: true
        case .passwords: e.file == nil && !(e.password.isEmpty && e.username.isEmpty && e.totp != nil)
        case .files: e.file != nil
        case .codes: e.totp != nil
        }
    }

    /// The filter is offered once there is more than one kind to choose from.
    static func offered(_ entries: [Entry]) -> Bool {
        entries.contains { $0.file != nil } || entries.contains { $0.totp != nil }
    }
}

enum EntryList {
    /// What a row is called: a file's label, a login's site.
    static func title(_ e: Entry) -> String { e.file?.label ?? e.host }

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
    /// notes; for a file its label and file name; case-insensitive), in
    /// `sort` order. Ties fall back to name order; a file's name is its label.
    static func visible(_ entries: [Entry], query: String, sort: EntrySort, filter: EntryFilter = .all) -> [Entry] {
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        let kind = entries.filter(filter.matches)
        let matching = q.isEmpty ? kind : kind.filter {
            $0.host.lowercased().contains(q) || $0.username.lowercased().contains(q) || $0.notes.lowercased().contains(q)
                || ($0.file.map { $0.label.lowercased().contains(q) || $0.name.lowercased().contains(q) } ?? false)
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
    static func new(site: String, username: String, password: String, notes: String = "",
                    quick: Bool = true, totp: Totp? = nil, now: UInt64 = VaultOps.now()) -> Entry {
        Entry(id: VaultOps.newId(), host: Sites.clean(site), username: username.trimmingCharacters(in: .whitespaces),
              password: password, notes: notes, quick: quick, createdAt: now, updatedAt: now, deleted: false, totp: totp)
    }

    /// An edit keeps `id` and `createdAt`. A changed password goes into
    /// the login's password history (`withPasswordHistory`).
    static func edited(_ e: Entry, site: String, username: String, password: String, notes: String, quick: Bool,
                       totp: Totp? = nil, now: UInt64 = VaultOps.now()) -> Entry {
        var x = e
        x.host = Sites.clean(site)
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
