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
    /// Rows repeating an earlier row of the same file, imported once.
    let repeated: Int
    /// Rows with no site, password, notes or code.
    let unusable: Int
    /// Items Vulti does not store (passkeys, cards, ...): from an app
    /// exchange only.
    var unsupported = 0
    /// Not one row of the file has a password: the sheet says so (the
    /// column may have a name Vulti does not know).
    let noPasswords: Bool

    private let core: LoginImport

    /// How many logins the sheet lists.
    static let most = 200

    init(_ core: LoginImport) {
        let c = core.counts()
        count = Int(c.new)
        listed = core.listed(most: UInt32(Self.most))
        duplicates = Int(c.duplicates)
        repeated = Int(c.repeated)
        unusable = Int(c.unusable)
        noPasswords = c.noPasswords
        self.core = core
    }

    /// The new entries but for those already in `existing` (logins that
    /// reached the vault since the sheet opened). Throws after `wipe`.
    func toSave(_ existing: [Entry]) throws -> [Entry] { try core.toSave(existing: existing) }

    /// The new entries, with their passwords; none after `wipe`.
    var entries: [Entry] { (try? toSave([])) ?? [] }

    /// The logins are saved, or will not be.
    func wipe() { core.wipe() }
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
        let rows = rows.map { LoginImportRow(title: $0.title, url: $0.url, username: $0.username, password: $0.password, notes: $0.notes, otp: $0.otp) }
        return ImportPlan(planImportRows(rows: rows, existing: existing, now: now))
    }

    /// `entries` without those an import takes for one of `existing`.
    static func notIn(_ existing: [Entry], _ entries: [Entry]) -> [Entry] {
        importNotIn(existing: existing, entries: entries).map { entries[Int($0)] }
    }
}
