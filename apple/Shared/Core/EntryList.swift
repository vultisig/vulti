// The vault list's logic, shared by every screen that shows it: search,
// sort, and building new or edited entries.
import Foundation

enum EntrySort: String, CaseIterable, Identifiable, Sendable {
    case name = "Name" // shown
    case newest = "Newest" // shown
    case changed = "Recently changed" // shown
    /// Grouped by label (SPEC.md 6.29), in menu order, No label last.
    case label = "Label" // shown
    /// Grouped by username: each email, number or name A to Z, No username last.
    case username = "Username" // shown
    /// Retired logins (SPEC.md 6.28), newest retired first, and nothing
    /// else: the only place they are listed. Offered while there is one.
    case retired = "Retired" // shown
    var id: String { rawValue }

    /// The sorts the menu lists: Retired only while `entries` hold a
    /// retired login (or it is the current choice).
    static func shown(_ entries: [Entry], current: EntrySort) -> [EntrySort] {
        allCases.filter { $0 != .retired || current == .retired || entries.contains { $0.retiredAt != 0 } }
    }
}

/// Shown beside the sort menu once the vault holds a file, a code or an item.
enum EntryFilter: String, CaseIterable, Identifiable, Sendable {
    case passwords = "Passwords" // shown
    case files = "Files" // shown
    case codes = "2FA" // shown
    case cards = "card"
    case ids = "identity"
    case wifi = "wifi"
    case notes = "note"
    /// Secret keys: private keys, API keys, seed phrases and SSH keys.
    case secrets = "secret"
    case all = "All" // shown
    var id: String { rawValue }

    /// The item kind this filter shows, if it is one.
    var itemKind: ItemKind? { Items.kind(rawValue) }

    /// What the menu says: "Passwords", "Cards", "SSH keys".
    var label: String { say(itemKind?.plural ?? rawValue) }

    /// The kind of `e`: a login with a password (a code alone is 2FA only),
    /// a file, anything with a 2FA (a one-time code, or a second factor that
    /// goes elsewhere), or an item of one kind. A
    /// retired login is none of them: it is listed only by sort Retired.
    func matches(_ e: Entry) -> Bool {
        if e.retiredAt != 0 { return false }
        return switch self {
        case .all: true
        case .passwords: e.file == nil && e.item == nil && !(e.password.isEmpty && e.username.isEmpty && e.totp != nil)
        case .files: e.file != nil
        case .codes: e.totp != nil || (e.secondFactor != nil && e.file == nil && e.item == nil)
        default: e.item.map { Items.kind($0.kind)?.group ?? $0.kind } == rawValue
        }
    }

    /// The filter is offered once there is more than one kind to choose from.
    static func offered(_ entries: [Entry]) -> Bool {
        entries.contains { $0.retiredAt == 0 && ($0.file != nil || $0.totp != nil || $0.item != nil) }
    }

    /// The options the menu lists: the login kinds always, an item kind
    /// only while the vault holds one (or it is the current choice).
    static func shown(_ entries: [Entry], current: EntryFilter) -> [EntryFilter] {
        allCases.filter { f in f.itemKind == nil || f == current || entries.contains(where: f.matches) }
    }
}

/// The 2FA filter's own choices (docs/APP-UI.md "The list"): how a login's
/// second factor goes. A login can be under Vulti code and one other.
enum TwoFactor: Hashable, Sendable {
    /// A one-time code Vulti holds.
    case vulti
    /// Codes sent to this address (lowercased; "" when the login names none).
    case email(String)
    /// Codes texted to this number: its digits, and how the first login shows it.
    case number(digits: String, shown: String)
    /// An authenticator app, a security key, or another way.
    case other
    /// A login with no 2FA at all.
    case none

    var label: String {
        switch self {
        case .vulti: tr("Vulti code")
        case .email(let a): a.isEmpty ? tr("Email") : tr("Email · {0}", a)
        case .number(_, let shown): shown.isEmpty ? tr("Number") : tr("Number · {0}", shown)
        case .other: tr("Other")
        case .none: tr("None")
        }
    }

    static func digits(_ s: String) -> String { String(s.filter(\.isNumber)) }

    /// Whether `e` (not retired) goes this way.
    func matches(_ e: Entry) -> Bool {
        let sf = e.secondFactor
        switch self {
        case .vulti: return e.totp != nil
        case .email(let a):
            return sf?.method == "email" && sf!.detail.trimmingCharacters(in: .whitespaces).lowercased() == a
        case .number(let d, _): return sf?.method == "sms" && Self.digits(sf!.detail) == d
        case .other: return sf.map { $0.method != "email" && $0.method != "sms" } ?? false
        case .none:
            return e.totp == nil && sf == nil && EntryFilter.passwords.matches(EntryList.unretired(e))
        }
    }

    /// The choices for these entries, in this order: Vulti code, each
    /// address, each number, Other, None; each only while a login has it.
    static func shown(_ entries: [Entry]) -> [TwoFactor] {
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
        if live.contains(where: TwoFactor.other.matches) { out.append(.other) }
        if live.contains(where: TwoFactor.none.matches) { out.append(.none) }
        return out
    }
}

enum EntryList {
    /// Whether the list shows `e` under `filter` and, with 2FA, `factor`.
    static func shows(_ e: Entry, _ filter: EntryFilter, _ factor: TwoFactor?) -> Bool {
        guard filter == .codes, let factor else { return filter.matches(e) }
        return e.retiredAt == 0 && factor.matches(e)
    }

    /// A retired login's tag in the list: "retired 3 Dec 2026".
    /// `e` as if not retired (its kind, for a pill's own set).
    static func unretired(_ e: Entry) -> Entry {
        guard e.retiredAt != 0 else { return e }
        var c = e; c.retiredAt = 0; return c
    }

    static func retiredTag(_ at: UInt64) -> String {
        tr("retired {0}", Date(timeIntervalSince1970: TimeInterval(at)).formatted(date: .abbreviated, time: .omitted))
    }

    /// Under sort Retired's group.
    static var retiredNote: String { tr("Retired logins stay out of the list, Get and AutoFill. Open one to restore it.") }

    /// What a row is called: a file's label, an item's title, a login's site.
    static func title(_ e: Entry) -> String { e.file?.label ?? e.item.map(Items.title) ?? Sites.shown(e.host) }

    /// The key site rows group logins by, and an import tells duplicates by:
    /// one registrable domain.
    static func rootKey(_ host: String) -> String { Sites.rootKey(host) }

    /// "PDF · 1.2 MB": the file name's extension in capitals ("FILE" if it
    /// has none) and the size.
    static func fileSummary(_ f: FileRef) -> String { "\(fileKind(f.name)) · \(fileSize(f.size))" }

    static func fileKind(_ name: String) -> String {
        let ext = (name as NSString).pathExtension
        return ext.isEmpty ? tr("FILE") : ext.uppercased()
    }

    /// "512 B", "340 KB", "1.2 MB" ("1,2 MB" in German): decimal units,
    /// halves up; the same on every platform.
    static func fileSize(_ bytes: UInt64) -> String {
        if bytes < 1000 { return "\(bytes) B" }
        if bytes < 999_500 { return "\((bytes + 500) / 1000) KB" }
        let tenths = (bytes / 50_000 + 1) / 2
        return "\(tenths / 10)\(Words.decimalPoint)\(tenths % 10) MB"
    }

    /// Entries of the chosen kind matching `query` (a login's root name,
    /// not a subdomain or ".com" (`Sites.rootName`), username or the address
    /// or number its 2FA goes to, never its notes; for a file its label and file name;
    /// for an item its title, kind, fields that are not secret and notes;
    /// case-insensitive), in `sort`
    /// order. Ties fall back to name order; a file's name is its label, an
    /// item's its title. Retired logins only with sort Retired, and then
    /// nothing else, whatever the filter.
    /// `only`: a pill's own set (the decoy's ids); inside it a retired login is
    /// listed by its kind like any other ("Use retired logins as decoy").
    /// `factor`: with the 2FA filter, only logins whose second factor goes that way.
    static func visible(_ entries: [Entry], query: String, sort: EntrySort, filter: EntryFilter = .all,
                        factor: TwoFactor? = nil, only: Set<String>? = nil) -> [Entry] {
        let q = Sites.fold(Sites.trim(query))
        let pool = only.map { ids in entries.filter { ids.contains($0.id) } } ?? entries
        let kind = sort == .retired ? pool.filter { $0.retiredAt != 0 }
            : only != nil ? pool.filter { shows(EntryList.unretired($0), filter, factor) }
            : pool.filter { shows($0, filter, factor) }
        // A number searched for matches a 2FA number however it is spaced.
        let qDigits = TwoFactor.digits(q)
        let byNumber = qDigits.count >= 4 && q.allSatisfy { $0.isNumber || " +-().".contains($0) }
        let matching = q.isEmpty ? kind : kind.filter {
            Sites.rootName($0.host).contains(q) || (Sites.has(q, ".") && Sites.fold(Sites.shown($0.host)).unicodeScalars.starts(with: q.unicodeScalars)) || Sites.fold($0.username).contains(q)
                || ($0.item != nil && Sites.fold($0.notes).contains(q))
                || ($0.file.map { Sites.fold($0.label).contains(q) || Sites.fold($0.name).contains(q) } ?? false)
                || ($0.item.map { Sites.fold(itemSearchText(item: $0)).contains(q) } ?? false)
                || ($0.secondFactor.map { sf in Sites.fold(sf.detail).contains(q)
                    || (byNumber && TwoFactor.digits(sf.detail).contains(qDigits)) } ?? false)
        }
        // Each entry's lowercased title and user name once, not at every comparison.
        typealias Keyed = (e: Entry, t: String, u: String)
        let keyed: [Keyed] = matching.map { ($0, Sites.fold(title($0)), Sites.fold($0.username)) }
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
            let place = labelPlaces(matching, menu: labelChoices(matching))
            return keyed.map { ($0, place($0.e)) }
                .sorted { $0.1 != $1.1 ? $0.1 < $1.1 : byName($0.0, $1.0) }.map(\.0.e)
        }
    }

    // MARK: labels (SPEC.md 6.29)

    /// The built-in labels in menu order: Finance, Work, … Other.
    static let labels: [String] = loginLabels()

    /// The labels `entries` use and the built-ins, in menu order: the
    /// built-ins, the user's own A to Z, Other (`labelMenu`).
    static func labelChoices(_ entries: [Entry]) -> [String] {
        labelMenu(inUse: entries.map(labelOf).filter { !$0.isEmpty })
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
            let l = labelOf(e), k = Data(l.utf8)
            if places[k] != nil { continue }
            places[k] = exact[k] ?? menu.firstIndex {
                !labels.contains($0) && labelMenu(inUse: [$0, l]).count == labels.count + 1
            } ?? menu.count
        }
        return { places[Data(labelOf($0).utf8)] ?? menu.count }
    }

    /// A label's words on screen: a built-in's in the device's language, the user's own as typed.
    static func labelText(_ label: String) -> String {
        let name = loginLabelName(label: label)
        return label.isEmpty || name != label ? say(name) : label
    }

    /// The label `e` is grouped under: a login's own label, built-in or the
    /// user's own; "" (No label) for a file or an item.
    static func labelOf(_ e: Entry) -> String {
        e.file == nil && e.item == nil ? e.label : ""
    }

    /// `rows` as groups: each label that has rows, in menu order, then No
    /// label; one group a label whatever its case, whatever order `rows` is
    /// in (the order inside each kept).
    static func labelGroups(_ rows: [Entry]) -> [(label: String, entries: [Entry])] {
        let menu = labelChoices(rows)
        let by = Dictionary(grouping: rows, by: labelPlaces(rows, menu: menu))
        return (menu + [""]).enumerated().compactMap { i, l in by[i].map { (l, $0) } }
    }

    // MARK: usernames

    static var noUsername: String { tr("No username") }

    /// The username `e` is grouped under, lowercased and trimmed; "" (No
    /// username) for a file or an item.
    static func usernameKey(_ e: Entry) -> String {
        e.file == nil && e.item == nil ? Sites.fold(Sites.trim(e.username)) : ""
    }

    /// `rows` grouped by username, so the logins on one email, number or
    /// name sit together: one group a username whatever its case, headed
    /// as its first login has it, A to Z, then No username; the order
    /// inside each kept. `key` is "user:" and the lowercased username.
    static func usernameGroups(_ rows: [Entry]) -> [(key: String, name: String, entries: [Entry])] {
        let by = Dictionary(grouping: rows, by: usernameKey)
        let named = by.keys.filter { !$0.isEmpty }.sorted().map { k in
            ("user:" + k, Sites.trim(by[k]![0].username), by[k]!)
        }
        return named + (by[""].map { [("user:", noUsername, $0)] } ?? [])
    }

    // MARK: long lists (docs/APP-UI.md "Long lists")

    /// Recent, at most this many.
    static let recentShown = 5
    /// Opened entries kept per vault on this device.
    static let recentKept = 20
    /// How many uses a device's Recent record keeps (`recentEntry`), so each
    /// entry's last use outlives Recent's 20.
    static let usesKept = 500
    /// A reopen of the vault's top Recent entry is written to the vault again
    /// only this long (seconds) after its last use.
    static let reuseWriteAfter: UInt64 = 3_600
    /// The activity event a locked use writes into the device's box (site,
    /// username): read at an unlock, on this device or another, into
    /// Recent, never shown as activity (docs/APP-PROTOCOL.md "Activity
    /// while locked").
    static let usedEvent = "used"
    /// The activity event for a login filled, while locked, on a site it
    /// is not saved for (SPEC.md 6.32): `site` is the login's site, a
    /// space, then the site it was filled on; `name` its username. Read
    /// at an unlock into the login's alternate sites, never shown.
    static let altSiteEvent = "alt_site"

    /// `e` with `site` among its alternate sites; nil when it is the
    /// login's own site, there already, not a site, or `e` is not a login.
    static func addingAltSite(_ e: Entry, _ site: String, now: UInt64 = VaultOps.now()) -> Entry? {
        guard e.isLive, e.item == nil, e.file == nil, !e.password.isEmpty || e.totp != nil,
              let alt = try? normalizeHost(host: Sites.lookupHost(site) ?? site) else { return nil }
        let was = cleanAltHosts(host: e.host, alt: e.altHosts)
        let next = cleanAltHosts(host: e.host, alt: was + [alt])
        guard next != was else { return nil }
        var x = e
        x.altHosts = next
        x.updatedAt = max(now, e.updatedAt + 1)
        return x
    }

    /// The live logins saved for `site` under `username` (a password or a code; never a passkey alone).
    static func logins(_ entries: [Entry], site: String, username: String) -> [Entry] {
        guard let h = Sites.ofLogin(Sites.lookupHost(site) ?? site) else { return [] }
        return entries.filter {
            $0.isLive && $0.item == nil && $0.file == nil && $0.username == username
                && (!$0.password.isEmpty || $0.totp != nil) && Sites.ofLogin($0.host) == h
        }
    }

    /// What Edit's "Alternate sites" shows, and what it saves from what was typed (commas or spaces between).
    static func altSitesText(_ e: Entry) -> String { e.altHosts.joined(separator: ", ") }
    static func altSites(typed: String, host: String) -> [String] {
        cleanAltHosts(host: host, alt: typed.unicodeScalars.split(whereSeparator: { $0 == "," || $0 == " " || $0 == "\n" })
            .compactMap { Sites.lookupHost(String($0)) })
    }
    /// The letter tiles show from this many rows in the sections.
    static let indexFrom = 40
    /// A flat list (a search, another sort or pill) shows this many rows first.
    static let flatFirst = 50
    /// Each Show more adds this many.
    static let flatMore = 100

    /// The row under a flat list that holds more: "Show 120 more", at most `flatMore` at a time.
    static func moreTitle(_ left: Int) -> String {
        left > flatMore ? tr("Show {0} more of {1}", flatMore, left) : tr("Show {0} more", left)
    }

    /// The section of a row titled `title`: its first letter, folded, A-Z;
    /// "#" for anything else.
    static func letter(_ title: String) -> String {
        let folded = title.trimmingCharacters(in: .whitespaces)
            .folding(options: [.diacriticInsensitive, .caseInsensitive, .widthInsensitive], locale: nil).uppercased()
        guard let c = folded.unicodeScalars.first, c.isASCII, c.properties.isAlphabetic else { return "#" }
        return String(Character(c))
    }

    /// A login (not a file or an item) with a site: what site rows group.
    static func groupable(_ e: Entry) -> Bool { e.file == nil && e.item == nil && !e.host.isEmpty }

    /// `byName` (in name order) as letter sections, "#" first, with logins
    /// of one site (two or more) as one site row, its logins by username.
    static func sections(_ byName: [Entry]) -> [ListSection] {
        var bySite: [String: [Entry]] = [:]
        for e in byName where groupable(e) { bySite[rootKey(e.host), default: []].append(e) }
        var rows: [String: [ListRow]] = [:]
        var placed = Set<String>()
        for e in byName {
            let key = letter(title(e))
            if groupable(e), let same = bySite[rootKey(e.host)], same.count > 1 {
                let site = rootKey(e.host)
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

    /// Recent: of `shown`, those opened on this device (`used`: id to
    /// time), newest first, at most `recentShown`.
    static func recent(_ shown: [Entry], used: [String: UInt64]) -> [Entry] {
        guard !used.isEmpty else { return [] }
        return shown.filter { used[$0.id] != nil }
            .sorted { used[$0.id]! != used[$1.id]! ? used[$0.id]! > used[$1.id]! : $0.id < $1.id }
            .prefix(recentShown).map { $0 }
    }

    /// `shown` with `recent` (from `recent(_:used:)`) moved to the top, in
    /// Recent order: a flat list, a search or a site's logins.
    static func recentFirst(_ shown: [Entry], _ recent: [Entry]) -> [Entry] {
        guard !recent.isEmpty else { return shown }
        let ids = Set(recent.map(\.id))
        return recent + shown.filter { !ids.contains($0.id) }
    }

    /// `entries` with the most recently used first (`used`: id to when),
    /// the rest in their order: the order a site's logins take in the quick
    /// store, and so in a locked Get (docs/APP-UI.md "Locked home").
    static func byRecent(_ entries: [Entry], used: [String: UInt64]) -> [Entry] {
        guard !used.isEmpty else { return entries }
        return entries.enumerated().sorted { a, b in
            let x = used[a.element.id], y = used[b.element.id]
            return x != y ? later(x, y) : a.offset < b.offset
        }.map(\.element)
    }

    /// Whether a last use at `x` comes before one at `y`: the later first, never used last.
    private static func later(_ x: UInt64?, _ y: UInt64?) -> Bool {
        guard let x else { return false }
        return y.map { x > $0 } ?? true
    }

    /// A site page: the logins of `site` (a `rootKey`) among `entries`,
    /// those in Recent (`used`) first, newest first, then the rest by username.
    /// A retired login is not one of them (it is under sort Retired).
    static func siteLogins(_ entries: [Entry], site: String, used: [String: UInt64] = [:]) -> [Entry] {
        entries.filter { groupable($0) && $0.retiredAt == 0 && rootKey($0.host) == site }.sorted { a, b in
            let x = used[a.id], y = used[b.id]
            if x != y { return later(x, y) }
            let u = Sites.fold(a.username), v = Sites.fold(b.username)
            return u != v ? u < v : a.id < b.id
        }
    }

    /// `used` with `id` opened at `at`: the newest `recentKept`.
    static func noting(_ used: [String: UInt64], _ id: String, at: UInt64) -> [String: UInt64] {
        var u = used
        u[id] = at
        guard u.count > recentKept else { return u }
        let keep = u.sorted { $0.value != $1.value ? $0.value > $1.value : $0.key < $1.key }.prefix(recentKept)
        return Dictionary(uniqueKeysWithValues: keep.map { ($0.key, $0.value) })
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
                    quick: Bool = true, totp: Totp? = nil, loginPage: String = "", label: String = "",
                    now: UInt64 = VaultOps.now()) -> Entry {
        var e = RustCore.imports
            ? newLogin(site: site, username: username, password: password, notes: notes, quick: quick, totp: totp, loginPage: loginPage, now: now)
            : PasswordImportBefore.newEntry(site: site, username: username, password: password, notes: notes, quick: quick, totp: totp,
                                            loginPage: loginPage, now: now)
        e.label = label
        return e
    }

    /// The login page stored for what the user gave: scheme, host and path
    /// (the core's `normalizeLoginUrl`). nil: nothing to store.
    static func loginPage(_ address: String, site: String) -> String? {
        normalizeLoginUrl(address: address, site: Sites.clean(site))
    }

    /// `e`'s login page as it is shown and edited: what the core would store
    /// today for it, so the address a browser would open. One stored by an
    /// earlier version may carry a session's id or token; that is never put
    /// on screen. nil without one.
    static func shownPage(_ e: Entry) -> String? { e.loginUrl.flatMap { loginPage($0, site: e.host) } }

    /// Where an AI agent is told to start for `e`: `shownPage` when it is on
    /// the login's own site, else the site's root; never the stored text.
    static func agentPage(_ e: Entry) -> String? {
        if let p = shownPage(e), let site = Sites.ofLogin(Sites.clean(e.host)),
           site == (try? normalizeHost(host: Sites.clean(p))) { return p }
        return changePasswordUrl(host: e.host)
    }

    /// An edit keeps `id` and `createdAt`. A changed password goes into
    /// the login's password history (`withPasswordHistory`).
    /// `loginPage`: what the form's Login page field holds; nil leaves the
    /// login page as it is; `label` nil leaves the label as it is.
    static func edited(_ e: Entry, site: String, username: String, password: String, notes: String, quick: Bool,
                       totp: Totp? = nil, loginPage: String? = nil, label: String? = nil, now: UInt64 = VaultOps.now()) -> Entry {
        var x = e
        if let label { x.label = label }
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
        tr("Replaced {0}", Date(timeIntervalSince1970: TimeInterval(p.replacedAt)).formatted(date: .abbreviated, time: .omitted))
    }

    /// A held save's password line (APP-UI.md "Pending saves"): "New password" only when the
    /// login never had it. Nil: the same password.
    static func pendingPasswordLine(_ p: PendingPassword) -> String? {
        func day(_ t: UInt64) -> String { Date(timeIntervalSince1970: TimeInterval(t)).formatted(date: .abbreviated, time: .omitted) }
        switch p {
        case .same: return nil
        case .earlier(let until): return tr("Earlier password, used until {0}", day(until))
        case .older(let changed): return tr("Older password, saved before the change on {0}", day(changed))
        case .new: return tr("New password")
        }
    }

    /// "N saved logins to review"
    static func pendingTitle(_ n: Int) -> String {
        trn(n, "{0} saved logins to review")
    }
}

/// A row of the long list: one entry, or one site's logins.
enum ListRow: Identifiable {
    case entry(Entry)
    case site(String, [Entry])
    var id: String {
        switch self {
        case .entry(let e): e.id
        case .site(let host, _): ListRow.siteRoute(host)
        }
    }
    /// The site page's route in the list's navigation.
    static func siteRoute(_ host: String) -> String { "site:" + EntryList.rootKey(host) }
}

/// A letter section of the long list.
struct ListSection: Identifiable {
    let letter: String
    let rows: [ListRow]
    var id: String { "section:" + letter }
}

/// Folder paths, each once, told apart by their bytes. A `Set<String>` holds
/// one of two names that only look the same (K and the Kelvin sign), and
/// the files in the other were in no folder on screen.
struct FolderPaths: Sequence, Equatable, ExpressibleByArrayLiteral {
    private var paths: [Data: String] = [:]

    init(_ paths: some Sequence<String> = [String]()) { for p in paths { insert(p) } }
    init(arrayLiteral paths: String...) { self.init(paths) }

    /// True if it was not there yet.
    @discardableResult mutating func insert(_ path: String) -> Bool {
        paths.updateValue(path, forKey: Data(path.utf8)) == nil
    }

    func contains(_ path: String) -> Bool { paths[Data(path.utf8)] != nil }
    func makeIterator() -> Dictionary<Data, String>.Values.Iterator { paths.values.makeIterator() }
    static func == (a: Self, b: Self) -> Bool { a.paths.keys == b.paths.keys }
}

extension String {
    /// A folder path as a list's row id: `\.self` is one id for two names that only look the same.
    var pathBytes: Data { Data(utf8) }
}

/// The file explorer's folders (docs/APP-UI.md "Files"). A folder is a
/// path of names joined by "/" ("Taxes/2025"), "" for the top. It is held
/// on each file (`FileRef.folder`) and each secure note (`Item.folder`); a
/// folder with nothing in it yet lives only on this device until something
/// goes in.
enum FileTree {
    /// The folder above `path` ("" for a top folder).
    static func parent(_ path: String) -> String {
        guard let i = path.utf8.lastIndex(of: slash) else { return "" }
        return String(decoding: path.utf8[..<i], as: UTF8.self)
    }

    /// The last name of `path`.
    static func name(_ path: String) -> String {
        path.utf8.split(separator: slash).last.map { String(decoding: $0, as: UTF8.self) } ?? ""
    }

    private static let slash = UInt8(ascii: "/")

    /// The same folder: the same bytes, not only the same look.
    static func same(_ a: String, _ b: String) -> Bool { a.utf8.elementsEqual(b.utf8) }

    /// Paths or names in the order shown; two that compare as equal by their bytes.
    static func before(_ a: String, _ b: String) -> Bool {
        switch a.localizedStandardCompare(b) {
        case .orderedAscending: true
        case .orderedDescending: false
        case .orderedSame: a.utf8.lexicographicallyPrecedes(b.utf8)
        }
    }

    /// `name` inside `folder`.
    static func join(_ folder: String, _ name: String) -> String {
        folderPath(folder: folder.isEmpty ? name : folder + "/" + name)
    }

    /// True for a secure note: notes sit in folders beside the files.
    static func isNote(_ e: Entry) -> Bool { e.file == nil && e.item?.kind == "note" }

    /// The folder `e` sits in, nil when it is neither a file nor a note.
    static func folder(_ e: Entry) -> String? {
        if let f = e.file { return f.folder }
        return isNote(e) ? e.item!.folder : nil
    }

    /// A file's label, or a note's title.
    static func label(_ e: Entry) -> String { e.file?.label ?? e.item?.title ?? "" }

    /// `e` placed in `folder`.
    static func placed(_ e: Entry, in folder: String) -> Entry {
        var x = e
        if x.file != nil { x.file!.folder = folder } else if isNote(x) { x.item!.folder = folder }
        return x
    }

    private static func byLabel(_ a: Entry, _ b: Entry) -> Bool {
        label(a).localizedStandardCompare(label(b)) == .orderedAscending
    }

    /// The live files and notes.
    static func files(_ entries: [Entry]) -> [Entry] {
        entries.filter { folder($0) != nil && !$0.deleted }
    }

    /// Every folder: those the files and notes sit in, their parents, and `extra`.
    static func folders(_ entries: [Entry], extra: some Sequence<String> = [String]()) -> FolderPaths {
        var all = FolderPaths()
        for p in files(entries).map({ folder($0)! }) + Array(extra) {
            var p = p
            while !p.isEmpty, all.insert(p) { p = parent(p) }
        }
        return all
    }

    /// The folders right inside `folder`, by name.
    static func subfolders(of folder: String, in folders: some Sequence<String>) -> [String] {
        folders.filter { !$0.isEmpty && same(parent($0), folder) }.sorted { before(name($0), name($1)) }
    }

    /// The files and notes right inside `folder`, by label.
    static func files(in folder: String, _ entries: [Entry]) -> [Entry] {
        files(entries).filter { same(Self.folder($0)!, folder) }.sorted(by: byLabel)
    }

    /// True when `path` is `folder` or inside it.
    static func within(_ path: String, _ folder: String) -> Bool {
        folder.isEmpty || same(path, folder) || path.utf8.starts(with: (folder + "/").utf8)
    }

    /// How many files are in `folder`, at any depth.
    static func count(in folder: String, _ entries: [Entry]) -> Int {
        files(entries).filter { within(Self.folder($0)!, folder) }.count
    }

    /// `path` with the folder `from` (and what is in it) renamed to `to`.
    static func moved(_ path: String, from: String, to: String) -> String {
        guard within(path, from), !from.isEmpty else { return path }
        return folderPath(folder: to + String(decoding: path.utf8.dropFirst(from.utf8.count), as: UTF8.self))
    }

    /// The files to save so that folder `from` becomes `to`: rename it, or,
    /// with `to` its parent, delete it and move what it held up one level.
    static func movedFiles(_ entries: [Entry], from: String, to: String) -> [Entry] {
        files(entries).compactMap { e in
            let old = folder(e)!
            let new = moved(old, from: from, to: to)
            return same(new, old) ? nil : placed(e, in: new)
        }
    }

    /// Files whose label, name or folder matches `query`, and notes whose
    /// title, text or folder does, by label.
    static func search(_ entries: [Entry], _ query: String) -> [Entry] {
        let q = Sites.fold(Sites.trim(query))
        return files(entries).filter { e in
            guard !q.isEmpty else { return true }
            let other = e.file?.name ?? e.notes
            return Sites.fold(label(e)).contains(q) || Sites.fold(other).contains(q)
                || Sites.fold(folder(e)!).contains(q)
        }
        .sorted(by: byLabel)
    }
}

/// The detail's date line (docs/APP-UI.md "Entry detail"): "Added <day>",
/// then "Last used <day, time>" for the use before this open.
enum Dates {
    static func addedAndUsed(_ created: UInt64, _ used: UInt64?, now: Date = Date()) -> String {
        var parts: [String] = []
        if created > 0 { parts.append(tr("Added {0}", Date(timeIntervalSince1970: TimeInterval(created)).formatted(date: .abbreviated, time: .omitted))) }
        if let used, used > 0 { parts.append(tr("Last used {0}", lastUsed(used, now: now))) }
        return parts.joined(separator: " · ")
    }

    /// "today 14:05", "yesterday 09:30", or the day and time.
    static func lastUsed(_ t: UInt64, now: Date = Date()) -> String {
        let d = Date(timeIntervalSince1970: TimeInterval(t))
        let time = d.formatted(date: .omitted, time: .shortened)
        let cal = Calendar.current
        if cal.isDate(d, inSameDayAs: now) { return tr("today {0}", time) }
        if let y = cal.date(byAdding: .day, value: -1, to: now), cal.isDate(d, inSameDayAs: y) { return tr("yesterday {0}", time) }
        return d.formatted(date: .abbreviated, time: .shortened)
    }
}
