// Importing logins from a password-manager CSV export: Apple Passwords
// (Title, URL, Username, Password, Notes, OTPAuth), Safari, Chrome and
// most others that name their columns the same way, by the core's rule. The
// plan's entries are saved in one batch.
import Foundation

enum ImportError: Error, LocalizedError {
    case notText
    case noColumns
    case empty
    case tooLarge

    var errorDescription: String? {
        switch self {
        case .notText: return tr("That file is not a text CSV.")
        case .noColumns: return tr("That CSV has no URL, Username or Password column.")
        case .empty: return tr("That CSV has no logins in it.")
        case .tooLarge: return tr("That file is too large for a password export.")
        }
    }
}

/// What the import sheet shows before anything is saved. The logins themselves
/// stay in the core (Rust) until `toSave`; `wipe` drops them there.
struct ImportPlan: Sendable {
    /// New logins, ready to save.
    let count: Int
    /// The first of them as (site, username), as many as the sheet lists.
    let listed: [ListedLogin]
    /// Rows already in the vault (same site, username and password).
    let duplicates: Int
    /// Of those, the rows with a note or a code the vault's login has not.
    let other: Int
    /// Rows repeating an earlier row of the same file, imported once.
    let repeated: Int
    /// Of those, the rows whose note or code was added to the first's.
    let added: Int
    /// Rows with nothing in them.
    let unusable: Int
    /// Items Vulti does not store (passkeys, cards, ...): from an app
    /// exchange only.
    var unsupported = 0
    /// Not one row of the file has a password: the sheet says so (the
    /// column may have a name Vulti does not know).
    let noPasswords: Bool

    private enum Logins {
        case core(LoginImport)
        case before([Entry])
    }
    private let logins: Logins

    /// How many logins the sheet lists.
    static let most = 200

    init(_ core: LoginImport) {
        let c = core.counts()
        count = Int(c.new)
        listed = core.listed(most: UInt32(Self.most))
        duplicates = Int(c.duplicates)
        other = Int(c.other)
        repeated = Int(c.repeated)
        added = Int(c.added)
        unusable = Int(c.unusable)
        noPasswords = c.noPasswords
        logins = .core(core)
    }

    init(_ p: PasswordImportBefore.Plan) {
        count = p.entries.count
        listed = p.entries.prefix(Self.most).map { ListedLogin(host: $0.host, username: $0.username) }
        duplicates = p.duplicates
        other = p.other
        repeated = p.repeated
        added = p.added
        unusable = p.unusable
        noPasswords = p.noPasswords
        logins = .before(p.entries)
    }

    /// The new entries but for those already in `existing` (logins that
    /// reached the vault since the sheet opened). Throws after `wipe`.
    func toSave(_ existing: [Entry]) throws -> [Entry] {
        switch logins {
        case .core(let c): return try c.toSave(existing: existing)
        case .before(let e): return PasswordImport.notIn(existing, e)
        }
    }

    /// The new entries, with their passwords; none after `wipe`.
    var entries: [Entry] {
        switch logins {
        case .core(let c): return (try? c.toSave(existing: [])) ?? []
        case .before(let e): return e
        }
    }

    /// The logins are saved, or will not be.
    func wipe() {
        if case .core(let c) = logins { c.wipe() }
    }
}

/// One login to import, from a CSV row or an exchanged item.
struct ImportRow: Sendable {
    var title = ""
    var url = ""
    var username = ""
    var password = ""
    var notes = ""
    var otp = ""
}

/// The core's importer (crates/vulti-core/src/password_import.rs) under the
/// names the app uses.
enum PasswordImport {
    /// Largest CSV read: a password export is far smaller. The core's limit
    /// too (`maxPasswordImport`).
    static let maxBytes = 32 << 20

    /// The CSV file's rows as new entries, minus duplicates of `existing`
    /// and of each other. `now` is every entry's date added.
    static func plan(_ data: Data, existing: [Entry], now: UInt64 = VaultOps.now()) throws -> ImportPlan {
        guard RustCore.imports else { return ImportPlan(try PasswordImportBefore.plan(data, existing: existing, now: now)) }
        // Not worth carrying across to be refused there.
        guard data.count <= maxBytes else { throw ImportError.tooLarge }
        do {
            return ImportPlan(try planPasswordImport(data: data, existing: existing, now: now))
        } catch let e as LoginImportError {
            switch e {
            case .NotText: throw ImportError.notText
            case .NoColumns: throw ImportError.noColumns
            case .Empty: throw ImportError.empty
            case .TooLarge: throw ImportError.tooLarge
            }
        }
    }

    /// Rows as new entries, minus duplicates of `existing` and of each other.
    static func plan(_ rows: [ImportRow], existing: [Entry], now: UInt64 = VaultOps.now()) -> ImportPlan {
        guard RustCore.imports else { return ImportPlan(PasswordImportBefore.plan(rows, existing: existing, now: now)) }
        let rows = rows.map { LoginImportRow(title: $0.title, url: $0.url, username: $0.username, password: $0.password, notes: $0.notes, otp: $0.otp) }
        return ImportPlan(planImportRows(rows: rows, existing: existing, now: now))
    }

    /// `entries` without those an import takes for one of `existing`.
    static func notIn(_ existing: [Entry], _ entries: [Entry]) -> [Entry] {
        RustCore.imports ? importNotIn(existing: existing, entries: entries).map { entries[Int($0)] } : PasswordImportBefore.notIn(existing, entries)
    }
}

/// The importer as it was written here: what `PasswordImport` answers with
/// when `RustCore.imports` is off, and what the core's is compared with
/// (ImportTest.swift). To go once the core's has shipped.
enum PasswordImportBefore {
    struct Plan {
        var entries: [Entry]
        var duplicates: Int
        var other = 0
        var repeated: Int = 0
        var added = 0
        var unusable: Int
        var noPasswords = false
    }

    /// RFC 4180 CSV: quoted fields may hold commas, quotes ("") and line
    /// breaks; CRLF, LF or CR line ends; leading BOMs are ignored.
    static func parseCSV(_ text: String) -> [[String]] {
        var rows: [[String]] = []
        var row: [String] = []
        var field = ""
        var quoted = false
        let chars = Array(text.unicodeScalars.drop { $0 == "\u{FEFF}" })
        var i = 0
        func endField() { row.append(field); field = "" }
        func endRow() {
            endField()
            if !(row.count == 1 && row[0].isEmpty) { rows.append(row) }
            row = []
        }
        while i < chars.count {
            let c = chars[i]
            if quoted {
                if c == "\"" {
                    if i + 1 < chars.count && chars[i + 1] == "\"" { field.unicodeScalars.append("\""); i += 1 } else { quoted = false }
                } else {
                    field.unicodeScalars.append(c)
                }
            } else {
                switch c {
                case "\"": quoted = true
                case ",": endField()
                case "\r":
                    endRow()
                    if i + 1 < chars.count && chars[i + 1] == "\n" { i += 1 }
                case "\n": endRow()
                default: field.unicodeScalars.append(c)
                }
            }
            i += 1
        }
        if !field.isEmpty || !row.isEmpty { endRow() }
        return rows
    }

    /// Column positions found in the header row. Covers Apple Passwords,
    /// Chrome, Firefox, Bitwarden, 1Password, Dashlane (otpSecret/otpUrl for
    /// the code, username2/username3 as extra identifiers) and RoboForm
    /// (Name/Url/Login/Pwd/Note).
    struct Columns {
        var title, url, username, password, notes, otp: Int?
        /// Dashlane's secondary logins: kept in the notes so nothing is lost.
        var extras: [Int] = []

        init(_ header: [String]) {
            let clean = header.map { Sites.lower(Sites.trim($0)) }
            /// The first name in `names` that is a column (names in priority order).
            func find(_ names: [String]) -> Int? {
                names.lazy.compactMap { clean.firstIndex(of: $0) }.first
            }
            title = find(["title", "name"])
            url = find(["url", "website", "login_uri", "web site", "login url"])
            username = find(["username", "user name", "login", "login_username", "email"])
            password = find(["password", "login_password", "pwd"])
            notes = find(["notes", "note", "comments", "extra"])
            otp = find(["otpauth", "otp", "totp", "login_totp", "otpsecret", "otpurl"])
            extras = clean.enumerated().filter { ["username2", "username3"].contains($0.element) }.map(\.offset)
        }

        var usable: Bool { url != nil || username != nil || password != nil }
    }

    /// The CSV file's rows as new entries, minus duplicates of `existing`
    /// and of each other. `now` is every entry's date added.
    static func plan(_ data: Data, existing: [Entry], now: UInt64 = VaultOps.now()) throws -> Plan {
        guard data.count <= PasswordImport.maxBytes else { throw ImportError.tooLarge }
        guard let text = String(data: data, encoding: .utf8) else { throw ImportError.notText }
        let rows = parseCSV(text)
        guard let header = rows.first else { throw ImportError.empty }
        let cols = Columns(header)
        let imports: [ImportRow]
        if cols.usable {
            imports = rows.dropFirst().map { row -> ImportRow in
                func cell(_ i: Int?) -> String {
                    guard let i, i < row.count else { return "" }
                    return Sites.trim(row[i])
                }
                var notes = kept(row, cols.notes)
                for i in cols.extras where !cell(i).isEmpty {
                    notes = notes.isEmpty ? cell(i) : "\(notes)\n\(cell(i))"
                }
                return ImportRow(title: cell(cols.title), url: cell(cols.url), username: cell(cols.username),
                                 password: password(row, cols.password), notes: notes, otp: cell(cols.otp))
            }
        } else if Self.keeperShaped(rows) {
            // Keeper exports have no header row: fixed columns, then custom name/value pairs.
            imports = rows.map(keeperRow)
        } else {
            throw ImportError.noColumns
        }
        var plan = plan(imports, existing: existing, now: now)
        plan.noPasswords = !imports.isEmpty && imports.allSatisfy(\.password.isEmpty)
        guard !plan.entries.isEmpty || plan.duplicates + plan.repeated > 0 else { throw ImportError.empty }
        return plan
    }

    /// A password as the export has it: its spaces are part of it, and only
    /// line ends at its ends go.
    private static func password(_ row: [String], _ i: Int?) -> String {
        guard let i, i < row.count else { return "" }
        let u = row[i].unicodeScalars
        func ends(_ c: Unicode.Scalar) -> Bool { c == "\r" || c == "\n" }
        guard let a = u.firstIndex(where: { !ends($0) }), let b = u.lastIndex(where: { !ends($0) }) else { return "" }
        return String(u[a...b])
    }

    /// A note or a custom field's value as the export has it (it may hold a
    /// secret, spaces and all); "" when there is nothing but space.
    private static func kept(_ row: [String], _ i: Int?) -> String {
        guard let i, i < row.count, !Sites.trim(row[i]).isEmpty else { return "" }
        return row[i]
    }

    /// Keeper's headerless CSV: folder, title, login, password, url, notes,
    /// then pairs of custom field name and value. The code is the custom
    /// field named `TFC:Keeper` or `$oneTimeCode`, holding an otpauth URI.
    static func keeperRow(_ row: [String]) -> ImportRow {
        func cell(_ i: Int) -> String {
            i < row.count ? Sites.trim(row[i]) : ""
        }
        var notes = kept(row, 5)
        var otp = ""
        // 0 folder, 1 title, 2 login, 3 password, 4 url, 5 notes, 6 shared
        // folder, then pairs of custom field name and value.
        var i = 7
        while i + 1 < row.count {
            let name = cell(i)
            let value = kept(row, i + 1)
            let known = Sites.lower(name)
            if known == "tfc:keeper" || known == "$onetimecode" {
                if otp.isEmpty { otp = value }
            } else if !name.isEmpty, !value.isEmpty {
                notes = notes.isEmpty ? "\(name): \(value)" : "\(notes)\n\(name): \(value)"
            }
            i += 2
        }
        // Title is Keeper's own label, url is the site; plan() folds a label
        // with no site into the notes, as it does for every other export.
        return ImportRow(title: cell(1), url: cell(4), username: cell(2), password: password(row, 3), notes: notes, otp: otp)
    }

    /// Whether rows with no recognised header look like a Keeper export:
    /// every row has at least the six fixed columns, and some row carries a
    /// title with a password or a site. Keeps a truly unknown CSV from being
    /// misread.
    static func keeperShaped(_ rows: [[String]]) -> Bool {
        !rows.isEmpty && rows.allSatisfy { $0.count >= 6 } && rows.contains { row in
            !Sites.trim(row[1]).isEmpty && (!kept(row, 3).isEmpty || row[4].unicodeScalars.contains("."))
        }
    }

    /// What makes two logins the same for an import: root domain (what the
    /// list groups by and Get matches on, so beta.example.com is
    /// example.com), username and password. Without a password (a note, or a code alone), the notes and
    /// code too, so two different notes are both kept (the spaces round a
    /// note aside: earlier versions imported it without them). As bytes: two
    /// Swift strings are equal when they only look the same, but a composed é
    /// and an e with an accent are two passwords, as a site takes them. The
    /// username is compared the same way but for capitals (`Sites.lower`).
    private static func key(_ e: Entry) -> Data {
        let base = "\(EntryList.rootKey(e.host))\u{0}\(Sites.lower(e.username))\u{0}\(e.password)"
        guard e.password.isEmpty else { return Data(base.utf8) }
        return Data("\(base)\u{0}\(Sites.trim(e.notes))\u{0}\(e.totp.map(secret) ?? "")".utf8)
    }

    /// A code's setup key: the core keeps a new one in one form; one kept
    /// before is as it was typed.
    private static func secret(_ t: Totp) -> String {
        (try? totpFromSecret(secret: t.secret, issuer: "", account: ""))?.secret ?? t.secret
    }

    /// Whether both give the same numbers; not known, so no, of one device's
    /// piece of a code and of a fixed value.
    private static func sameCode(_ a: Totp, _ b: Totp) -> Bool {
        func period(_ t: Totp) -> UInt32 { t.period == 0 ? 30 : t.period }
        func digits(_ t: Totp) -> UInt8 { min(max(t.digits, 6), 8) }
        return a.piece == 0 && b.piece == 0 && !a.fixed && !b.fixed && a.algorithm == b.algorithm
            && digits(a) == digits(b) && period(a) == period(b) && secret(a) == secret(b)
    }

    /// Whether `part`'s lines are in `notes`, one after another, whatever the
    /// spaces at a line's ends. As bytes, as `key`.
    private static func has(_ notes: String, _ part: String) -> Bool {
        func lines(_ s: String) -> Data {
            let each = s.unicodeScalars.split(separator: "\n", omittingEmptySubsequences: false).map { Sites.trim(String($0)) }
            return Data("\n\(each.joined(separator: "\n"))\n".utf8)
        }
        let p = Sites.trim(part)
        return p.isEmpty || lines(notes).range(of: lines(p)) != nil
    }

    private static func live(_ e: Entry) -> Bool { e.file == nil && !e.deleted }

    private static func keys(_ entries: [Entry]) -> Set<Data> { Set(entries.filter(live).map(key)) }

    /// An `otpauth://totp/` URI, or a bare base32 setup key (some exports
    /// carry only the secret). nil for anything else, e.g. HOTP.
    static func oneTimeCode(_ s: String, title: String, username: String) -> Totp? {
        if Sites.lower(s).utf8.starts(with: "otpauth://".utf8) { return try? parseOtpauth(uri: s) }
        return try? totpFromSecret(secret: s, issuer: title, account: username)
    }

    /// `entries` without those already in `existing`.
    static func notIn(_ existing: [Entry], _ entries: [Entry]) -> [Entry] {
        let have = keys(existing)
        return entries.filter { !have.contains(key($0)) }
    }

    /// Rows as new entries, minus duplicates of `existing` and of each other.
    static func plan(_ rows: [ImportRow], existing: [Entry], now: UInt64 = VaultOps.now()) -> Plan {
        let inVault = Dictionary(grouping: existing.filter(live), by: key)
        // Each login's place among the entries.
        var inFile: [Data: Int] = [:]
        var plan = Plan(entries: [], duplicates: 0, unusable: 0)

        for row in rows {
            let title = Sites.trim(row.title)
            let otp = Sites.trim(row.otp)
            var site = Sites.clean(row.url)
            // The row's own URL is its login page; a site read from the
            // title has none.
            let page = site.isEmpty ? "" : row.url
            if site.isEmpty, !title.isEmpty, !title.unicodeScalars.contains(" ") { site = Sites.clean(title) }

            // What the notes are put together from.
            var said: [String] = []
            if site.isEmpty { said.append(title) }
            if !Sites.trim(row.notes).isEmpty { said.append(row.notes) }
            // The first one-time-code setup that reads becomes the login's
            // code; any other (a second code, or one that does not parse)
            // is kept in the notes so nothing is lost.
            var totp: Totp?
            var setup = ""
            for line in otp.unicodeScalars.split(whereSeparator: { $0 == "\r" || $0 == "\n" }).map({ Sites.trim(String($0)) })
            where !line.isEmpty {
                if totp == nil, let t = oneTimeCode(line, title: title, username: row.username) { totp = t; setup = line } else { said.append(line) }
            }
            let notes = said.filter { !$0.isEmpty }.joined(separator: "\n")

            guard !site.isEmpty || !Sites.trim(row.username).isEmpty || !row.password.isEmpty || !notes.isEmpty || totp != nil else { plan.unusable += 1; continue }
            let entry = newEntry(site: site, username: row.username, password: row.password, notes: notes,
                                 quick: !site.isEmpty, totp: totp, loginPage: page, now: now)
            let k = key(entry)
            if let held = inVault[k] {
                plan.duplicates += 1
                // One of them has each of these notes, and one the code; or the notes its setup text.
                func there(_ part: String) -> Bool { held.contains { has($0.notes, part) } }
                let code = totp.map { t in held.contains { $0.totp.map { sameCode($0, t) } ?? false } || there(setup) } ?? true
                if !code || !said.allSatisfy(there) { plan.other += 1 }
                continue
            }
            if let at = inFile[k] {
                plan.repeated += 1
                if merge(into: &plan.entries[at], said, totp, setup: setup) { plan.added += 1 }
                continue
            }
            inFile[k] = plan.entries.count
            plan.entries.append(entry)
        }
        return plan
    }

    /// Adds what a row that repeats `first` says and it does not have: notes,
    /// and its code. A code beside another goes to the notes, as a second one
    /// in a row does. Whether there was anything.
    private static func merge(into first: inout Entry, _ said: [String], _ totp: Totp?, setup: String) -> Bool {
        var said = said, added = false
        if let totp {
            if let mine = first.totp {
                if !sameCode(mine, totp) { said.append(setup) }
            } else {
                first.totp = totp
                added = true
            }
        }
        for part in said where !has(first.notes, part) {
            first.notes = first.notes.isEmpty ? part : "\(first.notes)\n\(part)"
            added = true
        }
        return added
    }

    /// What `EntryList.new` was.
    static func newEntry(site: String, username: String, password: String, notes: String = "",
                         quick: Bool = true, totp: Totp? = nil, loginPage: String = "", now: UInt64 = VaultOps.now()) -> Entry {
        let host = Sites.site(site)
        return Entry(id: VaultOps.newId(), host: host, username: Sites.trim(username),
                     password: password, notes: notes, quick: quick, createdAt: now, updatedAt: now, deleted: false, totp: totp,
                     loginUrl: EntryList.loginPage(loginPage, site: host))
    }
}

/// One-time codes from another authenticator (docs/APP-UI.md "Importing
/// one-time codes"): reading a scan, and where each code goes. The core's
/// (`code_import.rs`).
enum CodeImport {
    /// One scanned QR: a Google transfer QR (one of several) or a single
    /// `otpauth://` link. Throws `CodeScanError`.
    static func read(_ text: String) throws -> ImportedCodes {
        try RustCore.codes ? readScannedCode(text: text) : CodeImportBefore.read(text)
    }

    /// The `fresh` ones that are not `held` yet: a QR may be scanned twice.
    static func notHeld(_ held: [Totp], _ fresh: [Totp]) -> [Totp] {
        RustCore.codes ? codesNotHeld(held: held, fresh: fresh).map { fresh[Int($0)] } : CodeImportBefore.notHeld(held, fresh)
    }

    /// A starting site for a new login: the host the issuer names, or empty.
    /// With `guess`, for a form where the user can correct it, a bare name
    /// gets ".com".
    static func site(_ issuer: String, guess: Bool = false) -> String {
        RustCore.codes ? codeSite(issuer: issuer, guess: guess) : CodeImportBefore.site(issuer, guess: guess)
    }

    /// The logins to offer for code `i`, which the user places: those that fit
    /// and would take it, so not one that has a code, gets one by itself, or
    /// was picked for another code (`choice`).
    static func offered(_ entries: [Entry], _ plan: [CodePlacement], choice: [Int: String], _ i: Int) -> [String] {
        guard plan.indices.contains(i), case .place(let fits) = plan[i] else { return [] }
        var full = Set(entries.filter { $0.totp != nil }.map(\.id))
        for (k, place) in plan.enumerated() {
            switch place {
            case .attach(let id): full.insert(id)
            case .place: if k != i, let id = choice[k] { full.insert(id) }
            default: break
            }
        }
        return fits.filter { !full.contains($0) }
    }

    /// What Import does with each code. `choice`: for the codes the user
    /// placed by hand, code index -> a login id, or "" for a new login.
    static func actions(_ entries: [Entry], _ codes: [Totp], choice: [Int: String]) -> [CodeAction] {
        guard RustCore.codes else { return CodeImportBefore.actions(entries, codes, choice: choice) }
        let chosen = Dictionary(uniqueKeysWithValues: choice.map { (UInt32($0.key), $0.value) })
        return codeImportActions(entries: entries, codes: codes, chosen: chosen)
    }
}

/// The same as it was written here, for `RustCore.codes` off.
enum CodeImportBefore {
    private static func key(_ t: Totp) -> String {
        "\(t.issuer.lowercased())\u{0}\(t.account.lowercased())\u{0}\(t.secret.uppercased())"
    }

    static func read(_ text: String) throws -> ImportedCodes {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if isCodeTransfer(text: trimmed) {
            guard let batch = try? parseCodeTransfer(uri: trimmed) else { throw CodeScanError.Transfer }
            return batch
        }
        guard trimmed.lowercased().hasPrefix("otpauth://") else { throw CodeScanError.NoCode }
        guard let t = try? parseOtpauth(uri: trimmed) else { throw CodeScanError.Link }
        return ImportedCodes(codes: [t], skipped: [], batchIndex: 0, batchSize: 1, batchId: 0)
    }

    static func notHeld(_ held: [Totp], _ fresh: [Totp]) -> [Totp] {
        var seen = Set(held.map(key))
        return fresh.filter { seen.insert(key($0)).inserted }
    }

    static func site(_ issuer: String, guess: Bool = false) -> String {
        let s = issuer.lowercased().filter { !$0.isWhitespace }
        return s.contains(".") ? s : (guess && !s.isEmpty ? Sites.fullSite(s) : "")
    }

    static func actions(_ entries: [Entry], _ codes: [Totp], choice: [Int: String]) -> [CodeAction] {
        let plan = planCodeImport(entries: entries, codes: codes)
        // A login gets one code: those the plan attaches come first, then the user's in their order.
        var free = Set(entries.filter { $0.totp == nil && !$0.deleted }.map(\.id))
        for case .attach(let id) in plan { free.remove(id) }
        return codes.enumerated().map { i, code in
            switch plan[i] {
            case .alreadyThere: return .nothing
            case .attach(let id): return .attach(entryId: id)
            case .newLogin: return .newLogin(site: site(code.issuer))
            case .place:
                // Unresolved placements default to a new login, so nothing is lost.
                if let id = choice[i], free.remove(id) != nil { return .attach(entryId: id) }
                return .newLogin(site: site(code.issuer))
            }
        }
    }
}
