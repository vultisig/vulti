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
// at its time, at lock, or when either side ends it.
#if os(macOS)
import Foundation
import Security

/// The longest line an agent may add to a login's notes.
let agentNoteLineMax = 500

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
    var json: JSON { ["username": username, "current_password": current, "new_password_fields": new, "code": code] }
}

actor AgentRotations {
    enum State: String, Sendable { case started, armed, filled, committed, aborted }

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
        var open: Bool { state == .started || state == .armed || state == .filled }
    }

    struct Grant: Sendable {
        let ids: Set<String>
        let until: Date
        /// The unlock it was given in: a lock (or another vault) ends it.
        let session: ObjectIdentifier
    }

    static let armSeconds: TimeInterval = 120
    static let maxMinutes = 120

    private let session: @Sendable () async -> VaultSession?
    private let approve: @Sendable (AgentAsk) async -> AgentChoice?
    private let clock: @Sendable () -> Date
    /// Told when the grant starts or ends (the app's banner).
    private let changed: @Sendable (Grant?) -> Void
    private(set) var grant: Grant?
    private var rotations: [String: Rotation] = [:]

    init(session: @escaping @Sendable () async -> VaultSession?,
         approve: @escaping @Sendable (AgentAsk) async -> AgentChoice?,
         clock: @escaping @Sendable () -> Date = { Date() },
         changed: @escaping @Sendable (Grant?) -> Void = { _ in }) {
        self.session = session
        self.approve = approve
        self.clock = clock
        self.changed = changed
    }

    // MARK: grant

    /// Asks the user, in the app, which logins the agent may change.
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
                      session: ObjectIdentifier(s))
        grant = g
        changed(g)
        return (all.filter { g.ids.contains($0.id) }, g.until)
    }

    /// Ends the grant. Open rotations stay pending saves.
    func end() {
        guard grant != nil || !rotations.isEmpty else { return }
        grant = nil
        rotations = [:]
        changed(nil)
    }

    /// The session, while the grant holds.
    private func granted() async throws -> (VaultSession, Grant) {
        guard let g = grant else { throw AgentFailure("No access yet: call vulti_request_access first.") }
        guard clock() < g.until else { end(); throw AgentFailure("Access ended: its time ran out. Ask again.") }
        guard let s = await session(), ObjectIdentifier(s) == g.session else {
            end()
            throw AgentFailure(Self.lockedText)
        }
        return (s, g)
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
    func retire(loginId: String) async throws -> JSON {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard var e = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }) else {
            throw AgentFailure("No such login.")
        }
        guard e.retiredAt == 0 else { return ["login_id": loginId, "retired": true] }
        if rotations.values.contains(where: { $0.entryId == loginId && $0.open }) {
            throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        }
        let t = max(UInt64(clock().timeIntervalSince1970), e.updatedAt + 1)
        e.retiredAt = t
        e.updatedAt = t
        try await s.save(e)
        return ["login_id": loginId, "retired": true]
    }

    // MARK: rotation

    func start(loginId: String, style: AgentPasswordStyle) async throws -> Rotation {
        let (s, g) = try await granted()
        guard g.ids.contains(loginId) else { throw AgentFailure("That login is not one the user allowed.") }
        guard let entry = await s.contents.entries.first(where: { $0.id == loginId && !$0.deleted }),
              !entry.host.isEmpty, !entry.password.isEmpty else { throw AgentFailure("No such login.") }
        for (id, r) in rotations where r.entryId == loginId && r.open {
            // A form was filled: the site may have the new password already.
            guard r.state != .filled else {
                throw AgentFailure("Rotation \(id) for this login has filled a form: commit or abort it first.")
            }
            try await settle(id, .reject, in: s)
        }
        let password = try style.generate()
        var proposal = EntryList.new(site: entry.host, username: entry.username, password: password, quick: entry.quick)
        proposal.host = entry.host
        proposal.username = entry.username
        let contents = try await s.propose(proposal)
        guard let pending = contents.pending.first(where: { $0.password == password && $0.matches.contains(entry.id) }) else {
            throw AgentFailure("Vulti could not hold the new password; nothing was changed.")
        }
        let r = Rotation(id: Wire.hex(Wire.random(8)), entryId: entry.id, host: entry.host, username: entry.username,
                         current: entry.password, new: password, record: pending.record)
        rotations[r.id] = r
        return r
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
        guard form == "login" || form == "change" else { throw AgentFailure("form is \"login\" or \"change\".") }
        r.form = form
        r.state = .armed
        r.armedUntil = clock().addingTimeInterval(Self.armSeconds)
        r.report = nil
        rotations[id] = r
        return r
    }

    /// From the extension: a page on `host` has a password form. The armed
    /// rotation for that site, if any; it is disarmed by this.
    func fill(host: String) async -> AgentFill? {
        guard let (s, _) = try? await granted(), let site = try? normalizeHost(host: host) else { return nil }
        let now = clock()
        guard var r = rotations.values.first(where: {
            $0.state == .armed && ($0.armedUntil ?? .distantPast) > now && (try? normalizeHost(host: $0.host)) == site
        }) else { return nil }
        r.state = .filled
        r.armedUntil = nil
        rotations[r.id] = r
        var code: String?
        if r.form == "login", let totp = await s.contents.entries.first(where: { $0.id == r.entryId })?.totp {
            code = try? totpCode(totp: totp, unixSeconds: UInt64(now.timeIntervalSince1970)).code
        }
        return AgentFill(rotation: r.id, form: r.form, username: r.username,
                         current: r.current, new: r.new, code: code)
    }

    /// From the extension: what it filled.
    func filled(_ id: String, _ report: AgentFillReport) {
        guard var r = rotations[id], r.state == .filled else { return }
        r.report = report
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
        try await settle(id, .update(entryId: r.entryId), in: s)
        return try rotation(id)
    }

    func abort(_ id: String) async throws -> Rotation {
        let (s, _) = try await granted()
        let r = try rotation(id)
        guard r.open else { throw AgentFailure("That rotation is \(r.state.rawValue).") }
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
                throw AgentFailure("The new password was already saved in Vulti; it stays.")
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
        if let start = changePasswordUrl(host: host) { out["start_url"] = start }
        return out
    }
}
#endif
