// The vault list's logic, shared by every screen that shows it: search,
// sort, and building new or edited entries.
import Foundation

enum EntrySort: String, CaseIterable, Identifiable, Sendable {
    case name = "Name"
    case newest = "Newest"
    case changed = "Recently changed"
    var id: String { rawValue }
}

enum EntryList {
    /// Entries matching `query` (site, username or notes, case-insensitive),
    /// in `sort` order. Ties fall back to name order.
    static func visible(_ entries: [Entry], query: String, sort: EntrySort) -> [Entry] {
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        let matching = q.isEmpty ? entries : entries.filter {
            $0.host.lowercased().contains(q) || $0.username.lowercased().contains(q) || $0.notes.lowercased().contains(q)
        }
        let byName: (Entry, Entry) -> Bool = { a, b in
            let x = a.host.lowercased(), y = b.host.lowercased()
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

    /// A new entry from the + form (or a locked Add): new id, added now.
    static func new(site: String, username: String, password: String, notes: String = "",
                    quick: Bool = true, now: UInt64 = VaultOps.now()) -> Entry {
        Entry(id: VaultOps.newId(), host: Sites.clean(site), username: username.trimmingCharacters(in: .whitespaces),
              password: password, notes: notes, quick: quick, createdAt: now, updatedAt: now, deleted: false)
    }

    /// An edit keeps `id` and `createdAt`.
    static func edited(_ e: Entry, site: String, username: String, password: String, notes: String, quick: Bool) -> Entry {
        var x = e
        x.host = Sites.clean(site)
        x.username = username.trimmingCharacters(in: .whitespaces)
        x.password = password
        x.notes = notes
        x.quick = quick
        return x
    }

    /// "N saved logins to review"
    static func pendingTitle(_ n: Int) -> String {
        n == 1 ? "1 saved login to review" : "\(n) saved logins to review"
    }
}
