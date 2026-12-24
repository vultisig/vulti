// Importing logins from a password-manager CSV export: Apple Passwords
// (Title, URL, Username, Password, Notes, OTPAuth), Safari, Chrome and
// most others that name their columns the same way. Parsing and planning
// are pure; the plan's entries are saved in one batch.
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

/// What the import sheet shows before anything is saved.
struct ImportPlan: Sendable {
    /// New entries, ready to save.
    var entries: [Entry]
    /// Rows already in the vault (same site, username and password).
    var duplicates: Int
    /// Rows repeating an earlier row of the same file, imported once.
    var repeated: Int = 0
    /// Rows with no site, password or notes.
    var unusable: Int
    /// Items Vulti does not store (passkeys, cards, ...): from an app
    /// exchange only.
    var unsupported: Int = 0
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

enum PasswordImport {
    /// RFC 4180 CSV: quoted fields may hold commas, quotes ("") and line
    /// breaks; CRLF or LF line ends; a leading BOM is ignored.
    static func parseCSV(_ text: String) -> [[String]] {
        var rows: [[String]] = []
        var row: [String] = []
        var field = ""
        var quoted = false
        var chars = Array(text.unicodeScalars)
        if chars.first == "\u{FEFF}" { chars.removeFirst() }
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
            let clean = header.map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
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
    static func plan(_ data: Data, existing: [Entry], now: UInt64 = VaultOps.now()) throws -> ImportPlan {
        guard let text = String(data: data, encoding: .utf8) else { throw ImportError.notText }
        let rows = parseCSV(text)
        guard let header = rows.first else { throw ImportError.empty }
        let cols = Columns(header)
        let imports: [ImportRow]
        if cols.usable {
            imports = rows.dropFirst().map { row -> ImportRow in
                func cell(_ i: Int?) -> String {
                    guard let i, i < row.count else { return "" }
                    return row[i].trimmingCharacters(in: .whitespacesAndNewlines)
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
        let plan = plan(imports, existing: existing, now: now)
        guard !plan.entries.isEmpty || plan.duplicates + plan.repeated > 0 else { throw ImportError.empty }
        return plan
    }

    /// A password as the export has it: its spaces are part of it, and only
    /// line ends at its ends go.
    private static func password(_ row: [String], _ i: Int?) -> String {
        guard let i, i < row.count else { return "" }
        return row[i].trimmingCharacters(in: CharacterSet(charactersIn: "\r\n"))
    }

    /// A note or a custom field's value as the export has it (it may hold a
    /// secret, spaces and all); "" when there is nothing but space.
    private static func kept(_ row: [String], _ i: Int?) -> String {
        guard let i, i < row.count, !row[i].trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return "" }
        return row[i]
    }

    /// Keeper's headerless CSV: folder, title, login, password, url, notes,
    /// then pairs of custom field name and value. The code is the custom
    /// field named `TFC:Keeper` or `$oneTimeCode`, holding an otpauth URI.
    static func keeperRow(_ row: [String]) -> ImportRow {
        func cell(_ i: Int) -> String {
            i < row.count ? row[i].trimmingCharacters(in: .whitespacesAndNewlines) : ""
        }
        var notes = kept(row, 5)
        var otp = ""
        // 0 folder, 1 title, 2 login, 3 password, 4 url, 5 notes, 6 shared
        // folder, then pairs of custom field name and value.
        var i = 7
        while i + 1 < row.count {
            let name = cell(i)
            let value = kept(row, i + 1)
            if name.lowercased() == "tfc:keeper" || name.lowercased() == "$onetimecode" {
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
            let title = row[1].trimmingCharacters(in: .whitespaces)
            return !title.isEmpty && (!kept(row, 3).isEmpty || row[4].contains("."))
        }
    }

    /// What makes two logins the same for an import: root domain (what the
    /// list groups by and Get matches on, so beta.example.com is
    /// example.com), username and password. Without a password (a note, or a code alone), the notes and
    /// code too, so two different notes are both kept (the spaces round a
    /// note aside: earlier versions imported it without them).
    private static func key(_ e: Entry) -> String {
        let base = "\(EntryList.rootKey(e.host))\u{0}\(e.username.lowercased())\u{0}\(e.password)"
        return e.password.isEmpty ? "\(base)\u{0}\(e.notes.trimmingCharacters(in: .whitespacesAndNewlines))\u{0}\(e.totp?.secret ?? "")" : base
    }

    private static func keys(_ entries: [Entry]) -> Set<String> {
        Set(entries.filter { $0.file == nil && !$0.deleted }.map(key))
    }

    /// An `otpauth://totp/` URI, or a bare base32 setup key (some exports
    /// carry only the secret). nil for anything else, e.g. HOTP.
    static func oneTimeCode(_ s: String, title: String, username: String) -> Totp? {
        if s.lowercased().hasPrefix("otpauth://") { return try? parseOtpauth(uri: s) }
        return try? totpFromSecret(secret: s, issuer: title, account: username)
    }

    /// `entries` without those already in `existing`.
    static func notIn(_ existing: [Entry], _ entries: [Entry]) -> [Entry] {
        let have = keys(existing)
        return entries.filter { !have.contains(key($0)) }
    }

    /// Rows as new entries, minus duplicates of `existing` and of each other.
    static func plan(_ rows: [ImportRow], existing: [Entry], now: UInt64 = VaultOps.now()) -> ImportPlan {
        let inVault = keys(existing)
        var inFile = Set<String>()
        var plan = ImportPlan(entries: [], duplicates: 0, unusable: 0)

        for row in rows {
            let title = row.title.trimmingCharacters(in: .whitespacesAndNewlines)
            let otp = row.otp.trimmingCharacters(in: .whitespacesAndNewlines)
            var site = Sites.clean(row.url)
            // The row's own URL is its login page; a site read from the
            // title has none.
            let page = site.isEmpty ? "" : row.url
            if site.isEmpty, !title.isEmpty, !title.contains(" ") { site = Sites.clean(title) }

            var notes = row.notes.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : row.notes
            if site.isEmpty && !title.isEmpty { notes = notes.isEmpty ? title : "\(title)\n\(notes)" }
            // The first one-time-code setup that reads becomes the login's
            // code; any other (a second code, or one that does not parse)
            // is kept in the notes so nothing is lost.
            var totp: Totp?
            var leftover: [String] = []
            for line in otp.split(whereSeparator: \.isNewline).map({ $0.trimmingCharacters(in: .whitespaces) })
            where !line.isEmpty {
                if totp == nil, let t = oneTimeCode(line, title: title, username: row.username) { totp = t } else { leftover.append(line) }
            }
            for line in leftover { notes = notes.isEmpty ? line : "\(notes)\n\(line)" }

            guard !site.isEmpty || !row.password.isEmpty || !notes.isEmpty || totp != nil else { plan.unusable += 1; continue }
            let entry = EntryList.new(site: site, username: row.username, password: row.password, notes: notes,
                                      quick: !site.isEmpty, totp: totp, loginPage: page, now: now)
            let k = key(entry)
            if inVault.contains(k) { plan.duplicates += 1; continue }
            guard inFile.insert(k).inserted else { plan.repeated += 1; continue }
            plan.entries.append(entry)
        }
        return plan
    }
}
