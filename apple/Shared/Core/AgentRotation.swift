// The agent's password rotation (docs/SPEC.md 6.22): an AI agent with a
// browser, through the vulti-mcp helper (an MCP server), changes passwords
// on sites while the vault is unlocked, and Vulti keeps the new ones.
//
// What the agent never gets: a password. It sees which logins it may change
// (site, username, what is wrong with them) and asks for a fill; the
// passwords go from the app to the Vulti extension, which puts them into
// the page only when the page's host is the login's site.
//
// Flow, for each login:
//   start   the app makes a new password and seals it as a proposal (a
//           locked save: `VaultSession.propose`). It is a pending save from
//           then on, kept in the log and synced to the other devices, so a
//           password the site took is never lost, whatever happens to the
//           agent.
//   arm     the next sign-in or change-password form on the login's site
//           (within two minutes, once) gets filled by the extension.
//   commit  the pending save resolves as Update: the login's password
//           becomes the new one, the old goes into its password history.
//   abort   it resolves as Reject.
// A rotation left open stays a pending save; the user settles it in the app.
//
// Everything needs a grant: the user, in the app, while it is unlocked,
// picked which logins the agent may change and for how long. A grant ends
// at its time, or when either side ends it. A lock pauses it: while locked
// the agent is told so, and the next unlock of the same vault carries it on
// (open rotations, tied to the unlock they began in, are dropped and stay
// pending saves). While a grant holds, the app does not lock for idle time.
#if os(macOS)
import Foundation
import Security

/// The longest line an agent may add to a login's notes.
let agentNoteLineMax = 500
/// The longest secure note an agent may add.
let agentNoteMax = 20_000

/// A login as the agent sees it: no password.
struct AgentLogin: Sendable, Equatable {
    let id: String
    let site: String
    let username: String
    /// Days since the password last changed.
    let ageDays: Int
    let weak: Bool
    let reused: Bool
    let old: Bool
    let changeUrl: String?
    /// Its 2FA when not a code Vulti holds (SPEC.md 6.28).
    var secondFactor: SecondFactor? = nil
    /// Its label (SPEC.md 6.29), "" when not labelled.
    var label: String = ""
    /// Its notes, for the agent to read before it adds to them (`addNote`).
    var notes: String = ""

    var json: JSON {
        var out: JSON = ["login_id": id, "site": site, "username": username, "password_age_days": ageDays,
                         "weak": weak, "reused": reused, "old": old]
        if let changeUrl { out["start_url"] = changeUrl }
        if let f = secondFactor { out["second_factor"] = f.method; out["second_factor_detail"] = f.detail }
        out["label"] = label
        out["notes"] = notes
        return out
    }

    var problems: Int { (weak ? 1 : 0) + (reused ? 1 : 0) + (old ? 1 : 0) }

    /// Worst first: most problems, then weak before reused before old, then the oldest password.
    static func weakestFirst(_ a: AgentLogin, _ b: AgentLogin) -> Bool {
        func key(_ l: AgentLogin) -> (Int, Int, Int, Int, Int) {
            (-l.problems, l.weak ? 0 : 1, l.reused ? 0 : 1, l.old ? 0 : 1, -l.ageDays)
        }
        let (ka, kb) = (key(a), key(b))
        if ka != kb { return ka < kb }
        return (a.site, a.username, a.id) < (b.site, b.username, b.id)
    }
}

/// What the app shows the user when the agent asks for access.
struct AgentAsk: Sendable, Identifiable {
    let id = UUID()
    let reason: String
    let logins: [AgentLogin]
    /// Preselected: weak, reused or old.
    let suggested: Set<String>
}

/// The user's answer: these logins, for this long.
struct AgentChoice: Sendable, Equatable {
    let ids: Set<String>
    let minutes: Int
}

struct AgentFailure: Error, Equatable {
    let message: String
    init(_ message: String) { self.message = message }
}

/// The password the agent asks for. Words: the app's own style. Characters:
/// for sites that limit length or want every kind of character.
struct AgentPasswordStyle: Sendable, Equatable {
    enum Kind: String, Sendable { case words, characters }
    var kind: Kind = .words
    /// Words: 3...10. Characters: 12...64.
    var length: Int?
    var symbols = true

    func generate() throws -> String {
        switch kind {
        case .words:
            var style = defaultPasswordStyle()
            if let length { style.words = UInt8(min(max(length, 3), 10)) }
            style.special = symbols
            return try generatePassword(style: style)
        case .characters:
            return try Self.characters(min(max(length ?? 20, 12), 64), symbols: symbols)
        }
    }

    /// A password in `style` no longer than `max` (a site's limit): as
    /// asked, then with fewer words, then random characters of that length.
    static func fitted(_ style: PasswordStyle, max: Int?) throws -> String {
        guard let max else { return try generatePassword(style: style) }
        let limit = Swift.min(Swift.max(max, 8), 64)
        var s = style
        while true {
            for _ in 0..<200 {
                let p = try generatePassword(style: s)
                if p.count <= limit { return p }
            }
            if s.words <= 2 { break }
            s.words -= 1
        }
        return try characters(limit, symbols: style.special)
    }

    static let lower = Array("abcdefghijkmnopqrstuvwxyz")
    static let upper = Array("ABCDEFGHJKLMNPQRSTUVWXYZ")
    static let digits = Array("23456789")
    static let special = Array("!@#$%^&*-_=+?")

    /// Random characters, at least one of each kind asked for.
    static func characters(_ n: Int, symbols: Bool) throws -> String {
        let sets = symbols ? [lower, upper, digits, special] : [lower, upper, digits]
        let all = sets.flatMap { $0 }
        while true {
            let chars = try (0..<n).map { _ in all[try uniform(all.count)] }
            if sets.allSatisfy({ set in chars.contains { set.contains($0) } }) { return String(chars) }
        }
    }

    /// 0..<bound from the system's random source, without bias.
    static func uniform(_ bound: Int) throws -> Int {
        let limit = UInt32.max - UInt32.max % UInt32(bound)
        while true {
            var x: UInt32 = 0
            guard SecRandomCopyBytes(kSecRandomDefault, 4, &x) == errSecSuccess else { throw AgentFailure("No randomness") }
            if x < limit { return Int(x % UInt32(bound)) }
        }
    }
}

/// What the extension gets for a page on the login's site.
struct AgentFill: Sendable, Equatable {
    let rotation: String
    /// "login" or "change".
    let form: String
    let username: String
    let current: String
    let new: String
    /// The login's one-time code now, for a sign-in form.
    let code: String?

    var json: JSON {
        var out: JSON = ["rotation": rotation, "form": form, "username": username, "current": current, "new": new]
        if let code { out["code"] = code }
        return out
    }
}

/// What the extension says it filled (counts of fields, nothing typed).
struct AgentFillReport: Sendable, Equatable {
    var username = false
    var current = false
    var new = 0
    var code = false
    /// Why nothing was filled, one of `reasons`; nil when something was.
    var reason: String?
    /// What the page did after the filled form was sent, as the extension saw it.
    var after: AgentAfterSubmit?
    var json: JSON {
        var out: JSON = ["username": username, "current_password": current, "new_password_fields": new, "code": code]
        if let reason { out["reason"] = reason }
        if let after { out["after_submit"] = after.json }
        return out
    }

    /// no_fields: no sign-in or password box to type in. sign_up_form: the
    /// form makes an account. page_moved: the page left the site before the
    /// fill. other_site_frame: the form is in a frame from another site.
    /// box_refused: the box would not keep the value.
    static let reasons: Set<String> = ["no_fields", "sign_up_form", "page_moved", "other_site_frame", "box_refused"]
}

/// The page after the filled form was sent: structure only, no text.
struct AgentAfterSubmit: Sendable, Equatable {
    /// The password box is gone (another page, or the form closed).
    var leftForm = false
    /// The form is still there, or back, with an error marked in it.
    var errorShown = false
    /// The page now asks for a one-time code.
    var asksCode = false
    var json: JSON { ["left_form": leftForm, "error_shown": errorShown, "asks_code": asksCode] }
}

actor AgentRotations {
    enum State: String, Sendable { case started, armed, filled, committed, aborted, done }

    struct Rotation: Sendable {
        let id: String
        let entryId: String
        let host: String
        let username: String
        let current: String
        let new: String
        /// The pending save's record (`PendingSave.record`).
        let record: String
        var state: State = .started
        var form = "change"
        var armedUntil: Date?
        var report: AgentFillReport?
        /// Hosts of pages that asked for a fill while this was armed and
        /// were not this login's site (a sign-in the site keeps elsewhere).
        var askedFrom: [String] = []
        var startedAt = Date.distantPast
        var open: Bool { state == .started || state == .armed || state == .filled }
        /// Its new password went into a site's change form: the site may
        /// have it now. Until then the site still has the old one. Kept
        /// across later arms (a sign-in to check the new password).
        var changeFilled = false
        /// The extension was given its new password for a change form and has
        /// not said yet what it filled.
        var awaitingReport = false
        /// Armed again with no word about such a fill: what became of it is
        /// never known.
        var unreported = false
        /// Its new password is, or may be, in a site's change form: the site
        /// may have it, so it is never dropped, only settled.
        var siteMayHave: Bool { changeFilled || awaitingReport || unreported }
        /// Aborted after its change form had the new password: the pending
        /// save stays in Review for the user (the site may have it).
        var keptForReview = false
        /// A sign-in check (vulti_check_signin): one login fill with a
        /// password Vulti holds, no new password, nothing to commit. Done
        /// once a password went in.
        var check = false
        /// Holds the login: no other change to it while open.
        var holds: Bool { open && !check }
    }

    struct Grant: Sendable {
        let ids: Set<String>
        let until: Date
        /// The vault it was given for (its public key): another vault
        /// unlocked ends it.
        let vault: Data
        /// The unlock it is working in; a lock pauses it, and the next
        /// unlock of the same vault takes it on. nil: kept from before the
        /// app last quit, waiting for that unlock.
        var session: ObjectIdentifier?
    }

    /// Where the grant is kept so a relaunch (an update) does not end it:
    /// the app's own keychain, which only this app reads or writes.
    static let keptAccount = "agent-grant"

    private struct Kept: Codable {
        let ids: [String]
        let until: Double
        let vault: Data
        /// Entries this grant's agent made (vulti_move_secret, vulti_convert).
        var made: [String]? = nil
    }

    static let armSeconds: TimeInterval = 120
    static let maxMinutes = 10080

    private let session: @Sendable () async -> VaultSession?
    private let approve: @Sendable (AgentAsk) async -> AgentChoice?
    private let clock: @Sendable () -> Date
    /// Told when the grant starts or ends (the app's banner).
    private let changed: @Sendable (Grant?) -> Void
    private let keep: SecretStore?
    private(set) var grant: Grant?
    private var rotations: [String: Rotation] = [:]
    /// Entries this grant's agent made: it may retire them (a mistake).
    private var made: Set<String> = []

    init(session: @escaping @Sendable () async -> VaultSession?,
         approve: @escaping @Sendable (AgentAsk) async -> AgentChoice?,
         clock: @escaping @Sendable () -> Date = { Date() },
         keep: SecretStore? = nil,
         changed: @escaping @Sendable (Grant?) -> Void = { _ in }) {
        self.session = session
        self.approve = approve
        self.clock = clock
        self.changed = changed
        self.keep = keep
        // A grant from before a relaunch carries on at the next unlock of its vault.
        if let data = keep?.get(Self.keptAccount), let k = try? JSONDecoder().decode(Kept.self, from: data) {
            let until = Date(timeIntervalSince1970: k.until)
            if clock() < until, !k.ids.isEmpty {
                let g = Grant(ids: Set(k.ids), until: until, vault: k.vault, session: nil)
                grant = g
                made = Set(k.made ?? [])
                changed(g)
            } else {
                keep?.delete(Self.keptAccount)
            }
        }
    }

    private func store(_ g: Grant?) {
        guard let keep else { return }
        guard let g else { keep.delete(Self.keptAccount); return }
        let k = Kept(ids: g.ids.sorted(), until: g.until.timeIntervalSince1970, vault: g.vault, made: made.sorted())
        if let data = try? JSONEncoder().encode(k) { try? keep.set(Self.keptAccount, data) }
    }

    // MARK: grant

    /// Asks the user, in the app, which logins the agent may change. The
    /// answer replaces the grant before it: a rotation of a login it leaves
    /// out ends, as at `end`.
    func requestAccess(reason: String) async throws -> (logins: [AgentLogin], until: Date) {
        guard let s = await session() else { throw AgentFailure(Self.lockedText) }
        let all = Self.logins(await s.contents.entries, now: clock())
        guard !all.isEmpty else { throw AgentFailure("This vault has no logins with a password.") }
        let suggested = Set(all.filter { $0.weak || $0.reused || $0.old }.map(\.id))
        let ask = AgentAsk(reason: String(reason.prefix(500)), logins: all, suggested: suggested)
        guard let choice = await approve(ask), !choice.ids.isEmpty else {
            throw AgentFailure("The user did not allow it.")
        }
        // The vault may have locked while the user looked.
        guard let now = await session(), now === s else { throw AgentFailure(Self.lockedText) }
        let minutes = min(max(choice.minutes, 1), Self.maxMinutes)
        let g = Grant(ids: choice.ids.intersection(all.map(\.id)), until: clock().addingTimeInterval(Double(minutes * 60)),
                      vault: s.stored.vaultPublicKey, session: ObjectIdentifier(s))
        grant = g
        made = []
        let out = rotations.filter { !g.ids.contains($0.value.entryId) }
        for id in out.keys { rotations[id] = nil }
        store(g)
        await dropNew(Array(out.values), in: s)
        changed(g)
        return (all.filter { g.ids.contains($0.id) }, g.until)
    }

    /// Ends the grant. An open rotation whose new password never went into
    /// a change form is discarded (the site still has the old one); one
    /// that did stays a pending save for the user.
    func end() async {
        guard grant != nil || !rotations.isEmpty else { return }
        await dropUnfilled(in: await session())
        grant = nil
        rotations = [:]
        made = []
        store(nil)
        changed(nil)
    }

    /// The session, while the grant holds.
    private func granted() async throws -> (VaultSession, Grant) {
        guard var g = grant else { throw AgentFailure("No access yet: call vulti_request_access first.") }
        guard clock() < g.until else { await end(); throw AgentFailure("Access ended: its time ran out. Ask again.") }
        // Locked: the grant waits for the next unlock.
        guard let s = await session() else { throw AgentFailure(Self.lockedText) }
        guard grant != nil else { throw AgentFailure("No access yet: call vulti_request_access first.") }
        if ObjectIdentifier(s) != g.session {
            guard s.stored.vaultPublicKey == g.vault else {
                await end()
                throw AgentFailure("Access ended: another vault is open. Ask again.")
            }
            // Unlocked again: rotations begun before the lock end; those
            // that filled a change form stay pending saves for the user.
            g.session = ObjectIdentifier(s)
            grant = g
            await dropUnfilled(in: s)
            rotations = [:]
        }
        // A rotation left with no change form filled (its agent stopped):
        // its new password goes, so no one keeps it by mistake.
        await dropUnfilled(in: s, startedBefore: clock().addingTimeInterval(-Self.abandonSeconds))
        return (s, g)
    }

    /// An open rotation with no change form filled for this long is dropped.
    static let abandonSeconds: TimeInterval = 15 * 60

    /// Discards the new password of each open rotation (begun before
    /// `startedBefore`) that never went into a change form.
    private func dropUnfilled(in s: VaultSession?, startedBefore: Date = .distantFuture) async {
        guard let s else { return }
        // Ended before their passwords go (each drop waits, and a page may
        // ask meanwhile): none can be given to a page in between.
        let gone = rotations.values.filter { $0.open && !$0.siteMayHave && $0.startedAt < startedBefore }
        for r in gone {
            rotations[r.id]?.state = .aborted
            rotations[r.id]?.armedUntil = nil
        }
        await dropNew(gone, in: s)
    }

    /// Discards the new passwords that never went into a change form; one
    /// that did stays a pending save.
    private func dropNew(_ from: [Rotation], in s: VaultSession) async {
        for r in from where r.holds && !r.siteMayHave {
            if let p = await s.contents.pending.first(where: { $0.record == r.record }) { try? await s.resolve(p, .reject) }
        }
    }

    static let lockedText = "Vulti is locked. The user needs to unlock it (with a second device) first."

    func logins() async throws -> [AgentLogin] {
        let (s, g) = try await granted()
        return Self.logins(await s.contents.entries, now: clock()).filter { g.ids.contains($0.id) }
    }

    /// Logins with a site and a password: not files, items, notes, codes alone or passkeys.
    static func logins(_ entries: [Entry], now: Date) -> [AgentLogin] {
        let live = entries.filter { $0.isLive && $0.file == nil && $0.item == nil && $0.passkey == nil
            && !$0.host.isEmpty && !$0.password.isEmpty }
        let t = UInt64(now.timeIntervalSince1970)
        let health = Dictionary(passwordHealth(entries: live, now: t, ranges: [:]).logins.map { ($0.id, $0) },
                                uniquingKeysWith: { a, _ in a })
        return live.map { e in
            let h = health[e.id]
            return AgentLogin(id: e.id, site: e.host, username: e.username,
                              ageDays: Int((t > e.updatedAt ? t - e.updatedAt : 0) / 86_400),
                              weak: h?.weak != nil, reused: (h?.reused ?? 0) > 1, old: h?.old ?? false,
                              changeUrl: e.loginUrl ?? changePasswordUrl(host: e.host), secondFactor: e.secondFactor, label: e.label,
                              notes: e.notes)
        }.sorted { ($0.site, $0.username, $0.id) < ($1.site, $1.username, $1.id) }
    }

    /// The 2FA a site uses when it is not a code Vulti holds (SPEC.md 6.28):
    /// set on an allowed login; an empty method clears it.
    func setSecondFactor(loginId: String, method: String, detail: String) async throws -> JSON {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard var e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }) else {
            throw AgentFailure("No such login.")
        }
        if method.isEmpty {
            e.secondFactor = nil
        } else {
            guard secondFactorMethods().contains(method) else {
                throw AgentFailure("second_factor is one of " + secondFactorMethods().joined(separator: ", "))
            }
            e.secondFactor = SecondFactor(method: method, detail: detail.trimmingCharacters(in: .whitespaces))
        }
        e.updatedAt = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
        try await s.save(e)
        var out: JSON = ["login_id": loginId]
        if let f = e.secondFactor { out["second_factor"] = f.method; out["second_factor_detail"] = f.detail }
        return out
    }

    /// Label an allowed login (SPEC.md 6.29): a built-in label or one of the
    /// user's own (`cleanLabel`), or "" to clear it.
    func setLabel(loginId: String, label: String) async throws -> JSON {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard let label = cleanLabel(text: label) else {
            throw AgentFailure("label is one of " + loginLabels().joined(separator: ", ") + ", one of the user's own (24 characters at most), or empty to clear it")
        }
        guard var e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }) else {
            throw AgentFailure("No such login.")
        }
        if e.label != label {
            e.label = label
            e.updatedAt = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
            try await s.save(e)
        }
        return ["login_id": loginId, "label": label]
    }

    /// A note on an allowed login. `add`: one line added under its notes
    /// (spaces for newlines, at most `agentNoteLineMax`). `replace`: all of
    /// the notes, only with `was` the notes as vulti_list_logins gave them,
    /// so nothing the agent has not read is lost.
    func note(loginId: String, add: String?, replace: String?, was: String?) async throws -> JSON {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard (add == nil) != (replace == nil) else { throw AgentFailure("Give add (a line to append) or replace, not both.") }
        guard var e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }) else {
            throw AgentFailure("No such login.")
        }
        let notes: String
        if let add {
            let line = add.split(whereSeparator: \.isWhitespace).joined(separator: " ")
            guard !line.isEmpty else { throw AgentFailure("Empty note.") }
            guard line.count <= agentNoteLineMax else { throw AgentFailure("A note line is \(agentNoteLineMax) characters at most.") }
            notes = withNoteLine(notes: e.notes, line: line)
        } else {
            guard let was, was == e.notes else {
                throw AgentFailure("Read the notes with vulti_list_logins first and pass them, unchanged, as was: replace is only for notes you have read.")
            }
            notes = replace ?? ""
        }
        if notes != e.notes {
            e.notes = notes
            e.updatedAt = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
            try await s.save(e)
        }
        return ["login_id": loginId, "notes": notes]
    }

    /// Retire an allowed login that is no longer used (SPEC.md 6.28): set
    /// aside on every device, not deleted; the user can Restore it.
    /// What an agent's secret becomes: a secret key of one of its types
    /// (SPEC.md 6.16), or a secure note.
    static let secretTypes = (Items.kind("secret")?.types ?? []) + ["Secure note"]

    /// A new secret key or secure note: the entry for `text` titled `title`.
    static func secretEntry(type: String, title: String, text: String, now: UInt64) throws -> Entry {
        guard secretTypes.contains(type) else {
            throw AgentFailure("type is one of: \(secretTypes.joined(separator: ", ")).")
        }
        if type == "Secure note" { return Items.new(kind: "note", title: title, fields: [:], notes: text, now: now) }
        return Items.new(kind: "secret", title: title, fields: ["type": type, "secret": text], notes: "", now: now)
    }

    /// A new secret key or secure note (SPEC.md 6.22). Not part of the
    /// grant: the agent cannot read or change it afterwards.
    func addSecret(type: String, title: String, text: String) async throws -> JSON {
        let (s, _) = try await granted()
        let title = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { throw AgentFailure("It needs a title.") }
        guard title.count <= 200 else { throw AgentFailure("A title is 200 characters at most.") }
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw AgentFailure("Empty note.") }
        guard text.count <= agentNoteMax else { throw AgentFailure("A note is \(agentNoteMax) characters at most.") }
        let entry = try Self.secretEntry(type: type, title: title, text: text, now: UInt64(clock().timeIntervalSince1970))
        try await s.save(entry)
        return ["entry_id": entry.id, "title": title, "type": type]
    }

    /// Moves what a login the user allowed holds in its notes (or its
    /// username) into a new secret key (or secure note), all of it or
    /// `part`, then takes it out of the login's notes, or retires the login.
    /// The secret goes from the login to the new entry inside the app: the
    /// agent passes no value (`part` is text it already read with
    /// vulti_list_logins).
    func moveSecret(loginId: String, type: String, from: String, part: String?, title: String?, retire: Bool) async throws -> JSON {
        let (s, g) = try await granted()
        guard Self.secretTypes.contains(type) || type == "Code" else {
            throw AgentFailure("type is one of: \((Self.secretTypes + ["Code"]).joined(separator: ", ")).")
        }
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard var e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }) else {
            throw AgentFailure("No such login.")
        }
        guard e.item == nil, e.file == nil else { throw AgentFailure("That is not a login.") }
        guard from == "notes" || from == "username" else { throw AgentFailure("from is notes or username.") }
        if rotations.values.contains(where: { $0.entryId == loginId && $0.holds }) {
            throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        }
        let field = from == "notes" ? e.notes : e.username
        let moved: String
        if let part, !part.isEmpty {
            guard field.contains(part) else {
                throw AgentFailure("part is not in the login's \(from): pass text exactly as vulti_list_logins gave it.")
            }
            moved = part
        } else {
            moved = field
        }
        guard !moved.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw AgentFailure("Nothing to move: the \(from) is empty.") }
        let now = UInt64(clock().timeIntervalSince1970)
        // A 2FA setup key in the notes becomes the login's own code, which
        // Vulti then fills.
        if type == "Code" {
            guard from == "notes" else { throw AgentFailure("A code is moved from the notes.") }
            guard !retire else { throw AgentFailure("A code stays with its login: retire is not taken with Code.") }
            guard e.totp == nil else { throw AgentFailure("The login has a code already: nothing was moved.") }
            guard let code = Self.setupKey(moved, issuer: Sites.lookupHost(e.host) ?? e.host, account: e.username) else {
                throw AgentFailure("That is not a 2FA setup key (base32, 16 characters or more, or an otpauth:// address): nothing was moved.")
            }
            e.totp = code
            e.notes = Self.notes(e.notes, without: moved)
            e.updatedAt = max(now, e.updatedAt + 1)
            try await s.save(e)
            return ["login_id": loginId, "type": type, "moved_characters": moved.count, "notes_left": !e.notes.isEmpty]
        }
        // Default title: the login's site, and its username when the secret
        // was not in the username.
        let name = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let fallback = [e.host, from == "notes" ? e.username : ""].filter { !$0.isEmpty }.joined(separator: " · ")
        let noteTitle = !name.isEmpty ? String(name.prefix(200)) : fallback.isEmpty ? "Moved from a login" : fallback
        let note = try Self.secretEntry(type: type, title: noteTitle, text: moved, now: now)
        try await s.save(note)
        made.insert(note.id)
        store(grant)
        let t = max(now, e.updatedAt + 1)
        var changed = false
        if from == "notes" {
            let left = Self.notes(field, without: moved)
            if left != e.notes { e.notes = left; changed = true }
        } else if !retire {
            // A password saved as the username: it leaves the username,
            // which is then empty until the user puts the real one in.
            let left = moved == field ? "" : field.replacingOccurrences(of: moved, with: "").trimmingCharacters(in: .whitespaces)
            if left != e.username { e.username = left; changed = true }
        }
        if retire, e.retiredAt == 0 { e.retiredAt = t; changed = true }
        if changed {
            e.updatedAt = t
            try await s.save(e)
        }
        return ["entry_id": note.id, "title": noteTitle, "type": type, "moved_characters": moved.count,
                "notes_left": from == "notes" ? !e.notes.isEmpty : true, "retired": e.retiredAt != 0,
                "username_cleared": from == "username" && !retire]
    }

    /// `notes` without `moved`, and without the blank lines it leaves.
    static func notes(_ notes: String, without moved: String) -> String {
        var left = moved == notes ? "" : notes.replacingOccurrences(of: moved, with: "")
        while left.contains("\n\n\n") { left = left.replacingOccurrences(of: "\n\n\n", with: "\n\n") }
        return left.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// A 2FA setup key as an agent found it in a login's notes: an
    /// otpauth:// address, or a base32 key of 16 characters or more
    /// (spaces, dashes and padding taken out). Nil for anything else, so a
    /// password or a word never becomes a code.
    static func setupKey(_ text: String, issuer: String, account: String) -> Totp? {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.lowercased().hasPrefix("otpauth://") { return try? parseOtpauth(uri: t) }
        let key = t.uppercased().filter { $0 != " " && $0 != "-" }.trimmingCharacters(in: CharacterSet(charactersIn: "="))
        guard key.count >= 16, key.allSatisfy({ ("A"..."Z").contains($0) || ("2"..."7").contains($0) }) else { return nil }
        return try? totpFromSecret(secret: key, issuer: issuer, account: account)
    }

    /// A login that is not a web account (a wallet's or a network's
    /// password) as a secret key or secure note (SPEC.md 6.22): its
    /// password, username, site and notes go into the new entry, inside
    /// Vulti, and the login is retired.
    func convert(loginId: String, type: String, title: String?) async throws -> JSON {
        guard Self.secretTypes.contains(type) else {
            throw AgentFailure("type is one of: \(Self.secretTypes.joined(separator: ", ")).")
        }
        let (s, e0) = try await allowedLogin(loginId)
        var e = e0
        guard !e.password.isEmpty else { throw AgentFailure("The login has no password to convert.") }
        let name = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let fallback = !e.label.isEmpty ? e.label : [e.host, e.username].filter { !$0.isEmpty }.joined(separator: " · ")
        let entryTitle = !name.isEmpty ? String(name.prefix(200)) : fallback.isEmpty ? "Converted login" : fallback
        let about = [e.username.isEmpty ? nil : "Username: \(e.username)", e.host.isEmpty ? nil : "Site: \(e.host)"]
            .compactMap { $0 }.joined(separator: "\n")
        let rest = [about, e.notes].filter { !$0.isEmpty }.joined(separator: "\n\n")
        let now = UInt64(clock().timeIntervalSince1970)
        let made = type == "Secure note"
            ? Items.new(kind: "note", title: entryTitle, fields: [:],
                        notes: ["Password: \(e.password)", rest].filter { !$0.isEmpty }.joined(separator: "\n\n"), now: now)
            : Items.new(kind: "secret", title: entryTitle, fields: ["type": type, "secret": e.password], notes: rest, now: now)
        try await s.save(made)
        self.made.insert(made.id)
        store(grant)
        let t = max(now, e.updatedAt + 1)
        e.retiredAt = t
        e.updatedAt = t
        try await s.save(e)
        return ["entry_id": made.id, "title": entryTitle, "type": type, "login_id": loginId, "retired": true]
    }

    /// An allowed login's site, for a site that moved (SPEC.md 6.22): the
    /// address as the Edit form takes it, its host the new site and a page
    /// with a path its login page. Returns the old and new site.
    func setSite(loginId: String, url: String) async throws -> JSON {
        let (s, e0) = try await allowedLogin(loginId)
        var e = e0
        let host = Sites.site(url)
        guard !host.isEmpty, !host.contains(" "), host.contains(".") || host == "localhost" else {
            throw AgentFailure("url is not a site: give an address like https://login.example.com/ or example.com.")
        }
        let old = e.loginUrl ?? "https://\(e.host)/"
        e.host = host
        e.loginUrl = normalizeLoginUrl(address: url, site: host)
        e.altHosts.removeAll { $0 == host }
        if e.host != e0.host || e.loginUrl != e0.loginUrl {
            e.updatedAt = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
            try await s.save(e)
        }
        return ["login_id": loginId, "old": old, "new": e.loginUrl ?? "https://\(host)/"]
    }

    /// An allowed login's username: a truncated, mistyped or placeholder one
    /// fixed. Returns the old and new username.
    func setUsername(loginId: String, username: String) async throws -> JSON {
        let (s, e0) = try await allowedLogin(loginId)
        var e = e0
        let u = username.trimmingCharacters(in: .whitespacesAndNewlines)
        guard u.count <= 500, !u.contains("\n") else { throw AgentFailure("A username is one line, 500 characters at most.") }
        e.username = u
        if u != e0.username {
            e.updatedAt = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
            try await s.save(e)
        }
        return ["login_id": loginId, "old": e0.username, "new": u]
    }

    /// A live login the grant allows, with no rotation open (it would save
    /// the old site and username back).
    private func allowedLogin(_ loginId: String) async throws -> (VaultSession, Entry) {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard let e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }),
              e.item == nil, e.file == nil else { throw AgentFailure("No such login.") }
        if rotations.values.contains(where: { $0.entryId == loginId && $0.holds }) {
            throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        }
        return (s, e)
    }

    func retire(loginId: String) async throws -> JSON {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard var e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }) else {
            throw AgentFailure("No such login.")
        }
        guard e.retiredAt == 0 else { return ["login_id": loginId, "retired": true] }
        if rotations.values.contains(where: { $0.entryId == loginId && $0.holds }) {
            throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        }
        let t = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
        e.retiredAt = t
        e.updatedAt = t
        try await s.save(e)
        return ["login_id": loginId, "retired": true]
    }

    // MARK: rotation

    /// `index`: which password the site still has, 0 the login's, 1 the one
    /// before it (as when a new one was kept in Vulti but never reached the
    /// site), up to 4. The fills use that one as the current password.
    func start(loginId: String, style: AgentPasswordStyle, index: Int = 0) async throws -> Rotation {
        guard (0...4).contains(index) else { throw AgentFailure("password_index is 0 to 4.") }
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard let entry = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }),
              !entry.host.isEmpty, !entry.password.isEmpty else { throw AgentFailure("No such login.") }
        let all = [entry.password] + entry.passwordHistory.map(\.password)
        guard index < all.count, !all[index].isEmpty else { throw AgentFailure("This login has no password at that index in its history.") }
        let current = all[index]
        for (id, r) in rotations where r.entryId == loginId && r.open && r.check { rotations[id]?.state = .aborted }
        let earlier = rotations.values.filter { $0.entryId == loginId && $0.holds }
        for r in earlier {
            // A form was filled, now or before a later arm: the site may
            // have the new password already.
            guard r.state != .filled, !r.siteMayHave else {
                throw AgentFailure("Rotation \(r.id) for this login has filled a form: commit or abort it first.")
            }
            // Not armed while it is dropped: no page gets its password now.
            rotations[r.id]?.state = .started
            rotations[r.id]?.armedUntil = nil
        }
        for r in earlier { try await settle(r.id, .reject, in: s) }
        let password = try style.generate()
        var proposal = EntryList.new(site: entry.host, username: entry.username, password: password, quick: entry.quick)
        proposal.host = entry.host
        proposal.username = entry.username
        // Flagged on every device: the site has not taken it yet.
        proposal.agentChange = true
        let contents = try await s.propose(proposal)
        guard let pending = contents.pending.first(where: { $0.password == password && $0.matches.contains(entry.id) }) else {
            throw AgentFailure("Vulti could not hold the new password; nothing was changed.")
        }
        var r = Rotation(id: Wire.hex(Wire.random(8)), entryId: entry.id, host: entry.host, username: entry.username,
                         current: current, new: password, record: pending.record)
        r.startedAt = clock()
        rotations[r.id] = r
        return r
    }

    // MARK: sign-in checks and pending saves

    /// One sign-in fill on the login's site in the next two minutes, with a
    /// password Vulti holds: `index` 0 the login's, 1 the one before it, up
    /// to 4; or `pending`, the newest pending save's for it. No new
    /// password, nothing to commit: it tells which one the site takes.
    func checkSignin(loginId: String, index: Int, pending: Bool) async throws -> Rotation {
        guard (0...4).contains(index) else { throw AgentFailure("password_index is 0 to 4.") }
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        let contents = await s.contents
        guard let entry = contents.entries.first(where: { $0.id == loginId && !$0.deleted }),
              !entry.host.isEmpty, entry.item == nil, entry.file == nil else { throw AgentFailure("No such login.") }
        if rotations.values.contains(where: { $0.entryId == loginId && $0.holds }) {
            throw AgentFailure("A rotation of this login is open: use its own vulti_arm_fill.")
        }
        let password: String
        if pending {
            let saves = contents.pending.filter { $0.matches.contains(loginId) && !$0.retire && !$0.password.isEmpty }
            guard let p = saves.max(by: { $0.savedAt < $1.savedAt }) else {
                throw AgentFailure("This login has no pending new password.")
            }
            password = p.password
        } else {
            let all = [entry.password] + entry.passwordHistory.map(\.password)
            guard index < all.count, !all[index].isEmpty else {
                throw AgentFailure("This login has no password at that index in its history.")
            }
            password = all[index]
        }
        for (id, r) in rotations where r.entryId == loginId && r.open && r.check { rotations[id]?.state = .aborted }
        var r = Rotation(id: Wire.hex(Wire.random(8)), entryId: entry.id, host: entry.host, username: entry.username,
                         current: password, new: "", record: "")
        r.check = true
        r.form = "login"
        r.state = .armed
        r.startedAt = clock()
        r.armedUntil = clock().addingTimeInterval(Self.armSeconds)
        rotations[r.id] = r
        return r
    }

    /// The pending saves for logins the user allowed (no passwords).
    func pendingList() async throws -> [JSON] {
        let (s, g) = try await granted()
        return await s.contents.pending.compactMap { p -> JSON? in
            guard let login = p.matches.first(where: g.ids.contains) else { return nil }
            let rot = rotations.values.first { $0.record == p.record }
            let source: String
            if let rot { source = "rotation \(rot.id) (\(rot.state.rawValue))" }
            else if p.agentChange { source = "an agent's rotation (ended)" }
            else if p.retire { source = "a retire" }
            else if p.editOf != nil { source = "an edit" }
            else { source = "a sign-in or sign-up in the browser" }
            return ["pending_id": p.record, "login_id": login, "site": p.host, "username": p.username,
                    "agent_change": p.agentChange, "source": source, "saved_at": p.savedAt,
                    "kind": p.retire ? "retire" : p.editOf != nil ? "edit" : "password"]
        }
    }

    /// Keeps or discards a pending save for a login the user allowed. An
    /// agent's new password is kept only with `siteTookIt` (the site showed
    /// it took it); an open rotation's is settled by commit or abort.
    func settlePending(_ pendingId: String, keep: Bool, siteTookIt: Bool) async throws -> JSON {
        let (s, g) = try await granted()
        guard let p = await s.contents.pending.first(where: { $0.record == pendingId }) else {
            throw AgentFailure("No such pending save.")
        }
        guard let login = p.matches.first(where: g.ids.contains) else {
            throw AgentFailure("That pending save is not for a login the user allowed.")
        }
        if let r = rotations.values.first(where: { $0.record == pendingId && $0.open }) {
            throw AgentFailure("That is rotation \(r.id)'s new password: commit or abort the rotation.")
        }
        if keep && p.agentChange && !siteTookIt {
            throw AgentFailure("An agent's new password: keep it only once the site showed it took it (site_took_it: true); otherwise discard it.")
        }
        try await s.resolve(p, keep ? .update(entryId: login) : .reject)
        return ["pending_id": pendingId, "login_id": login, "settled": keep ? "kept" : "discarded"]
    }

    /// Retires an entry this grant's agent made (a secret key or note made
    /// by mistake). Nothing is deleted; the user can restore it.
    func retireMade(entryId: String) async throws -> JSON {
        let (s, _) = try await granted()
        guard made.contains(entryId) else {
            throw AgentFailure("Only an entry you made in this access (vulti_move_secret, vulti_convert) can be retired this way.")
        }
        guard var e = await s.contents.entries.first(where: { $0.id == entryId && !$0.deleted }) else {
            throw AgentFailure("No such entry.")
        }
        guard e.retiredAt == 0 else { return ["entry_id": entryId, "retired": true] }
        let t = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
        e.retiredAt = t
        e.updatedAt = t
        try await s.save(e)
        return ["entry_id": entryId, "retired": true]
    }

    private func rotation(_ id: String) throws -> Rotation {
        guard let r = rotations[id] else { throw AgentFailure("No such rotation.") }
        return r
    }

    /// The next form on the login's site gets filled, once, within two minutes.
    func arm(_ id: String, form: String) async throws -> Rotation {
        _ = try await granted()
        var r = try rotation(id)
        guard r.open else { throw AgentFailure("That rotation is \(r.state.rawValue).") }
        guard !r.check else { throw AgentFailure("That is a sign-in check: call vulti_check_signin again.") }
        guard form == "login" || form == "change" else { throw AgentFailure("form is \"login\" or \"change\".") }
        r.form = form
        r.state = .armed
        r.armedUntil = clock().addingTimeInterval(Self.armSeconds)
        r.report = nil
        r.askedFrom = []
        r.unreported = r.unreported || r.awaitingReport
        r.awaitingReport = false
        rotations[id] = r
        return r
    }

    /// From the extension: a page on `host` has a password form. The armed
    /// rotation for that site, if any; it is disarmed by this. The login's
    /// alternate sites count as its site (SPEC.md 6.32: a vendor's sign-in
    /// or account pages on another domain): the user's list, read now,
    /// which no agent tool can change.
    func fill(host: String) async -> AgentFill? {
        guard let (s, _) = try? await granted(), let site = try? normalizeHost(host: host) else { return nil }
        let entries = await s.contents.entries
        let now = clock()
        func onSite(_ r: Rotation) -> Bool {
            if (try? normalizeHost(host: r.host)) == site { return true }
            let alt = entries.first(where: { $0.id == r.entryId && !$0.deleted })?.altHosts ?? []
            return alt.contains { (try? normalizeHost(host: $0)) == site }
        }
        guard var r = rotations.values.first(where: {
            $0.state == .armed && ($0.armedUntil ?? .distantPast) > now && onSite($0)
        }) else {
            // Armed, and a page of another site asked: told in the status,
            // so the agent learns the sign-in is on a site not on the login's list.
            for var other in rotations.values where other.state == .armed && (other.armedUntil ?? .distantPast) > now {
                if !other.askedFrom.contains(host), other.askedFrom.count < 3 {
                    other.askedFrom.append(host)
                    rotations[other.id] = other
                }
            }
            return nil
        }
        // The arm stays until the extension says a password went in
        // (`filled`): a step with no usable password field yet (one still
        // drawing in, a username-first sign-in) does not spend it.
        r.state = .filled
        r.awaitingReport = r.form == "change" && !r.check
        rotations[r.id] = r
        var code: String?
        if r.form == "login", let totp = entries.first(where: { $0.id == r.entryId })?.totp {
            code = try? totpCode(totp: totp, unixSeconds: UInt64(now.timeIntervalSince1970)).code
        }
        return AgentFill(rotation: r.id, form: r.form, username: r.username,
                         current: r.current, new: r.new, code: code)
    }

    /// From the extension: what it filled.
    func filled(_ id: String, _ report: AgentFillReport) {
        guard var r = rotations[id] else { return }
        // A sign-in check is done once a password went in; what the page did
        // after it was sent comes later, and is kept.
        if r.check, r.state == .done, report.after != nil {
            r.report = report
            rotations[id] = r
            return
        }
        guard r.open else { return }
        // A new password went into a box (a change form, or a reset page's
        // new-password boxes), whenever the report comes: the site may have it.
        if report.new > 0 && !r.check { r.changeFilled = true }
        guard r.state == .filled else { rotations[id] = r; return }
        r.report = report
        // (What the page did after a fill is a later word on one already reported.)
        if report.after == nil { r.awaitingReport = false }
        if r.check, report.current {
            r.state = .done
            r.armedUntil = nil
            rotations[id] = r
            return
        }
        // No password went in: armed again for the rest of its two minutes,
        // for the sign-in's next step.
        if !report.current, report.new == 0, let until = r.armedUntil, until > clock() {
            r.state = .armed
        } else {
            r.armedUntil = nil
        }
        rotations[id] = r
    }

    func status(_ id: String) async throws -> Rotation {
        _ = try await granted()
        var r = try rotation(id)
        if r.state == .armed, let until = r.armedUntil, until <= clock() {
            r.state = .started
            r.armedUntil = nil
            rotations[id] = r
        }
        return r
    }

    func commit(_ id: String) async throws -> Rotation {
        let (s, _) = try await granted()
        let r = try rotation(id)
        guard r.open else { throw AgentFailure("That rotation is \(r.state.rawValue).") }
        guard !r.check else { throw AgentFailure("A sign-in check has nothing to commit.") }
        // Kept only once the site's change form had it, unless the user kept it already.
        let kept = await s.contents.entries.first { $0.id == r.entryId }?.password == r.new
        guard r.changeFilled || kept else { throw AgentFailure("The site's change form was never filled with this new password, so the site still has the old one. Arm a \"change\" fill and fill the change form first, or abort.") }
        try await settle(id, .update(entryId: r.entryId), in: s)
        return try rotation(id)
    }

    func abort(_ id: String) async throws -> Rotation {
        let (s, _) = try await granted()
        let r = try rotation(id)
        guard r.open else { throw AgentFailure("That rotation is \(r.state.rawValue).") }
        if r.check {
            rotations[id]?.state = .aborted
            rotations[id]?.armedUntil = nil
            return try rotation(id)
        }
        // Not armed from here on: no page gets a password that is about to be dropped.
        if !r.siteMayHave {
            rotations[id]?.state = .started
            rotations[id]?.armedUntil = nil
        }
        // A change form had it, or may have: the site may have it, so it is not dropped.
        if r.siteMayHave, await s.contents.pending.contains(where: { $0.record == r.record }) {
            var kept = r
            kept.state = .aborted
            kept.armedUntil = nil
            kept.keptForReview = true
            rotations[id] = kept
            return kept
        }
        try await settle(id, .reject, in: s)
        return try rotation(id)
    }

    /// Resolves the rotation's pending save. Already settled (by the user,
    /// or on another device): commit holds if the login now has the new
    /// password, abort if it does not.
    private func settle(_ id: String, _ how: SaveResolution, in s: VaultSession) async throws {
        guard var r = rotations[id] else { return }
        let commit = how != .reject
        if let p = await s.contents.pending.first(where: { $0.record == r.record }) {
            try await s.resolve(p, how)
        } else {
            let now = await s.contents.entries.first { $0.id == r.entryId }?.password
            if commit && now != r.new {
                throw AgentFailure("The new password was already settled in Vulti, and not kept. Nothing changed.")
            }
            if !commit && now == r.new {
                // The user pressed Update on it in Review: the rotation ends
                // as aborted, but Vulti now holds a password the site may not have.
                r.state = .aborted
                r.armedUntil = nil
                rotations[id] = r
                throw AgentFailure("Not aborted cleanly: the user kept this new password in Vulti before you finished, so Vulti now holds it while the site may still have the old one. Tell the user which login, so they can sign in with the old password and set this one, or put the old one back in Vulti.")
            }
        }
        r.state = commit ? .committed : .aborted
        r.armedUntil = nil
        rotations[id] = r
    }
}

extension AgentRotations.Rotation {
    var json: JSON {
        var out: JSON = ["rotation_id": id, "login_id": entryId, "site": host, "username": username,
                         "state": state.rawValue, "form": form]
        if let report { out["filled"] = report.json }
        if check { out["kind"] = "sign-in check" }
        if state == .aborted && !check {
            out["new_password"] = keptForReview ? "kept in Review for the user" : "dropped"
        }
        if !askedFrom.isEmpty { out["other_sites_asked"] = askedFrom }
        if keptForReview { out["kept_for_review"] = "The site's change form had this new password, so the site may have it: Vulti keeps it in Review for the user to settle (Discard, or The site took it). Tell the user which login." }
        if let start = changePasswordUrl(host: host) { out["start_url"] = start }
        return out
    }
}
#endif
