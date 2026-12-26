// Ask first (SPEC.md 6.33, docs/APP-PROTOCOL.md "A member asking for
// logins"): a bot member knows which logins it may ask for, and gets their
// passwords only for a time the owner allows. This is the owner side; bots
// are vulti-agent, so the Apple apps have no member side.
//
// An unlocked owner device takes a bot's asks from its member sessions
// (`share_hello`'s `login_asks`, `login_ask`), within the limits (a current
// member with `agent` and `ask`, ids it has ask first, 1 to 50, one open
// per member, 10 per member an hour, 10 minutes). A locked device takes them
// too ("while locked", below), shows only that a bot asks, and answers after
// a user check from what the vault left it. Allow seals the ticked logins to the bot's key
// (`sealLoginGrant`) and sends `login_grant` on the member's session that
// brought the ask (an ask still open comes again on the member's next
// session, which gets the same grant); `login_ask_done` goes to the vault's
// own devices. End access sends `login_end` to the member, kept and sent
// again on each session it opens until the grant's end, and to the vault's
// own devices, each of which does the same.
//
//   login_ask       {"t":"login_ask","id","logins":[id],"purpose":"use"|"change","reason","agent"}
//   login_grant     {"t":"login_grant","id","grant":"<b64 sealed LoginGrant>","codes"?:[{"id","until","period","codes":[code]}],"now"?}
//   login_declined  {"t":"login_declined","id"}
//
// Each of the three may carry "mark", the mark of the vault it is about
// (docs/APP-PROTOCOL.md "Sessions and asks, by vault"): an ask naming
// another vault than its session's is dropped, the answers name the ask's.
//   login_ask_end   {"t":"login_ask_end","id"}
//   login_end       {"t":"login_end","id"}                  (to the member)
//                   {"t":"login_end","id","member","until"} (to own devices)
//   login_used      {"t":"login_used","used":[{"id","at"}]}, or "login_used" in share_hello
//   login_ask_done  {"t":"login_ask_done","id","member","until","logins":[id],"purpose"}
//                   or {"t":"login_ask_done","id","member","declined":true}   (to own devices)
import Foundation

final class LoginAsks: @unchecked Sendable {
    static let shared = LoginAsks(pieces: .shared)
    /// How long an ask is open.
    static let lifetime: TimeInterval = 600
    /// Asks taken per member in an hour.
    static let perHour = 10
    /// Logins in one ask, at most.
    static let maxLogins = 50
    /// The reason, at most this many characters.
    static let maxReason = 200
    /// For, in minutes: 1 day (the default), 1 week, 1 month (30 days) or 1 year (365 days).
    static let choices = [1_440, 10_080, 43_200, 525_600]
    static let defaultMinutes = 1_440
    /// The longest grant.
    static let longest = TimeInterval(525_600 * 60)
    /// How long after an Allow a change grant answers the bot's 2FA code
    /// asks with no prompt; then the owner is asked.
    static let changeCodes: TimeInterval = 8 * 3600
    /// How far ahead the 2FA codes sent with an Allow reach: the sign-in it
    /// was for, and no later one.
    static let codesAhead: UInt64 = 300
    /// At most this many codes for one login with an Allow.
    static let maxCodesAhead = 20
    /// The most a `device_bots` seals: with its base64 it fits a frame.
    static let maxLockedBots = Wire.maxFrame / 2
    /// How long what Review opened on a locked device stays up: then the
    /// ask is closed up again, behind a new user check.
    static let reviewed: TimeInterval = 120
    /// Uses in one report, at most.
    static let maxUsed = 200

    let pieces: CodePieces
    private let lock = NSLock()

    init(pieces: CodePieces) { self.pieces = pieces }

    // MARK: what the owner device knows

    /// A bot on Ask first, as the unlocked vault has it now; nil (from
    /// `member`) for anyone else, or while locked.
    struct Member: Sendable {
        let id: String
        let name: String
        let key: Data
        let askFirst: [AskFirstLogin]
    }

    /// Member `id` of the unlocked vault `c`, if it is a bot. On Always
    /// available it still asks for its secret keys: its ask-first list says.
    static func member(_ c: VaultContents, id: String) -> Member? {
        guard let m = ShareOps.state(c).members.first(where: { $0.id == id }), m.agent else { return nil }
        return Member(id: m.id, name: m.name, key: m.key, askFirst: ShareOps.forMember(c, member: m.id).askFirst)
    }

    /// The unlocked vault, while there is one (the app sets it at unlock and
    /// clears it at lock): a change grant's code asks are answered from it.
    private var vault: (@Sendable () -> VaultContents?)?
    func useVault(_ f: (@Sendable () -> VaultContents?)?) { lock.withLock { vault = f } }

    struct Login: Identifiable, Equatable, Sendable {
        let id: String
        let host: String
        let username: String
        let health: AskHealth?
        /// A secret key (`kind` "secret"): its title and type; no host or username.
        var kind = ""
        var title = ""
        var keyType = ""
        /// It has a 2FA code the owner keeps.
        var ownerCode = false
        var isKey: Bool { kind == Self.secretKind }
        static let secretKind = "secret"
        /// The row: a login's site and username, or a key's title and type. The site is whole:
        /// accounts.google.com and admin.google.com are two logins.
        var rowTitle: String { isKey ? say(LoginAsks.keyName(title)) : Sites.withoutWww(host) }
        var rowDetail: String { isKey ? (keyType.isEmpty ? tr("Secret key") : say(keyType)) : [username, ownerCode ? "2FA" : ""].filter { !$0.isEmpty }.joined(separator: " · ") }
    }

    /// An ask waiting on this device.
    struct Pending: Identifiable, Equatable, Sendable {
        let id: String
        let memberId: String
        /// The member's name, as the owner named it ("<name> wants 3 logins").
        let member: String
        /// "use" or "change".
        let purpose: String
        /// The bot's own words.
        let reason: String
        let logins: [Login]
        let at: Date
        /// The mark of the vault it is of (its session's); nil: not said.
        var mark: String? = nil
        var change: Bool { purpose == "change" }
    }

    /// A bot's ask for logins on a locked device: that there is one, and no
    /// more. Who asks and for what is shown only after a user check
    /// (`QuickTier.lockedBots`, then `reviewed`).
    struct LockedAsk: Identifiable, Equatable, Sendable {
        let id: String
        let memberId: String
        /// The entry ids it asks for, as it said them.
        let ids: [String]
        let purpose: String
        let reason: String
        let at: Date
        var mark: String? = nil

        /// The ask as the prompt shows it, with `bots` opened; nil: the bot
        /// is not one of them, or has none of these logins here. No code
        /// goes with an Allow made while locked: the device holds a piece of
        /// each, never a whole one (SPEC.md 6.23).
        func reviewed(_ bots: [LockedBot]) -> Pending? {
            guard let bot = bots.first(where: { $0.id == memberId }) else { return nil }
            let byId = Dictionary(bot.logins.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
            let logins = ids.compactMap { byId[$0] }.map { Login(id: $0.id, host: $0.host, username: $0.username, health: nil) }
            return logins.isEmpty ? nil : Pending(id: id, memberId: memberId, member: bot.name, purpose: purpose, reason: reason,
                                                  logins: logins, at: at, mark: mark)
        }

        /// How many of the logins and keys asked for need an unlock: secret
        /// keys, and logins not in quick access.
        func needUnlock(_ bots: [LockedBot]) -> Int { ids.count - (reviewed(bots)?.logins.count ?? 0) }
    }

    /// A grant running (allowed here or on another device of the vault).
    struct Grant: Identifiable, Equatable, Sendable {
        let id: String
        let memberId: String
        let purpose: String
        let ids: [String]
        let until: Date
        /// How many of `ids` are secret keys.
        var keys = 0
        /// The mark of the vault it is of; nil: not said.
        var mark: String? = nil
        /// When it was allowed.
        var at = Date.distantPast
        var change: Bool { purpose == "change" }
    }

    /// What goes in the activity log: kind, site, the member's name, count.
    /// `login_allowed` carries the minutes in `site`.
    struct Activity: Equatable, Sendable {
        let kind: String
        var site = ""
        let name: String
        var count = 0
        /// The mark of the vault it happened in; nil: not said.
        var mark: String? = nil
        /// When, if it was before now.
        var at: Date? = nil
    }

    private struct Peer {
        let send: @Sendable (JSON) -> Void
        let isOpen: @Sendable () -> Bool
    }

    private var pending: [String: Pending] = [:]
    /// The asks waiting on a locked device; `holders` has their sessions too.
    private var lockedOnes: [String: LockedAsk] = [:]
    private var grants: [String: Grant] = [:]
    /// Member sessions on this device, and which member each is with.
    private var sessions: [UUID: (peer: Peer, member: String)] = [:]
    /// The sessions each waiting ask came over.
    private var holders: [String: Set<UUID>] = [:]
    private var taken: [String: [Date]] = [:]
    /// When each ask was first taken: one that comes again after a lock keeps its
    /// time, counts once toward the hour and is logged once.
    private var firstTaken: [String: Date] = [:]
    /// Asks answered or dropped here: not taken again.
    private var finished: [String: Date] = [:]
    /// The answer to each ask answered here, sent again when the member
    /// asks again (its session ended before it went), while the ask could
    /// still be open there.
    private var answers: [String: (member: String, msg: JSON, until: Date)] = [:]
    /// Grants ended, by id: `login_end` goes on each session the member
    /// opens until the grant's end.
    private var ended: [String: (member: String, until: Date)] = [:]
    /// Messages to the vault's own devices, sent again on each session that
    /// opens until `until`.
    private var own: [String: (m: JSON, at: Date, until: Date)] = [:]
    /// Uses recorded: once per member and login an hour.
    private var usedSeen: [String: Date] = [:]
    private var recorder: (@Sendable (Activity) -> Void)?

    /// Where the activity log is written (the app: the session's note).
    func onActivity(_ f: (@Sendable (Activity) -> Void)?) { lock.withLock { recorder = f } }

    private func record(_ a: Activity) { lock.withLock { recorder }?(a) }

    // MARK: observers

    private var observers: [UUID: @Sendable () -> Void] = [:]

    /// Called (on any thread) whenever the asks or grants here change.
    @discardableResult func watch(_ f: @escaping @Sendable () -> Void) -> UUID {
        let id = UUID()
        lock.withLock { observers[id] = f }
        return id
    }

    func unwatch(_ id: UUID) { _ = lock.withLock { observers.removeValue(forKey: id) } }

    private func changed() {
        let all = lock.withLock { Array(observers.values) }
        all.forEach { $0() }
    }

    private func later(_ seconds: TimeInterval) {
        DispatchQueue.global().asyncAfter(deadline: .now() + seconds) { [weak self] in self?.changed() }
    }

    // MARK: reading

    /// The asks waiting here, oldest first.
    func asks(now: Date = Date()) -> [Pending] {
        lock.withLock {
            prune(now)
            return pending.values.sorted { $0.at < $1.at }
        }
    }

    /// The grants running for `member`, the latest end first. `mark`: of
    /// that vault only (a grant that names none counts for any).
    func grants(member: String, mark: String? = nil, now: Date = Date()) -> [Grant] {
        lock.withLock {
            prune(now)
            return grants.values.filter { $0.memberId == member && (mark == nil || $0.mark == nil || $0.mark == mark) }
                .sorted { $0.until > $1.until }
        }
    }

    /// The grants the unlocked vault's sharing record has
    /// (`SharedMember.grants`): one allowed before a restart or on another
    /// device runs here, one ended there ends here (and the member hears
    /// it). Returns those ended here while the vault was locked, for the
    /// caller to end there (`VaultSession.endGrant`).
    /// `mark`: the vault `c` is of; its grants are that vault's.
    func adopt(_ c: VaultContents, mark: String? = nil, now: Date = Date()) -> [String] {
        let all = ShareOps.state(c).members.filter(\.agent).flatMap { m in m.grants.map { (m.id, $0) } }
        guard !all.isEmpty else { return [] }
        var late: [String] = [], ends: [(id: String, member: String, until: Date)] = []
        var new: [Date] = []
        var gone = false
        lock.withLock {
            prune(now)
            for (member, g) in all {
                let until = Date(timeIntervalSince1970: TimeInterval(g.until))
                guard until > now else { continue }
                if g.ended {
                    if grants[g.id] != nil { gone = true }
                    if ended[g.id] == nil { ends.append((g.id, member, until)) }
                } else if ended[g.id] != nil {
                    late.append(g.id)
                } else if grants[g.id] == nil {
                    grants[g.id] = Grant(id: g.id, memberId: member, purpose: g.purpose, ids: g.ids, until: until,
                                         keys: Int(g.keys), mark: mark, at: Date(timeIntervalSince1970: TimeInterval(g.at)))
                    new.append(until)
                }
            }
        }
        for e in ends { endHere(e.id, member: e.member, until: e.until, mark: mark, now: now) }
        for u in new { later(u.timeIntervalSince(now) + 0.5) }
        if gone || !new.isEmpty { changed() }
        return late
    }

    /// A change grant for `member`, in the first `changeCodes` after its
    /// Allow, covers login `id` now.
    func changing(member: String, login id: String, now: Date = Date()) -> Bool {
        lock.withLock { grants.values.contains { $0.memberId == member && $0.change && $0.until > now && now < $0.at.addingTimeInterval(Self.changeCodes) && $0.ids.contains(id) } }
    }

    /// Change: a code ask from a bot for one of the logins of a change grant
    /// running, answered at once from the unlocked vault (nil: not one, or
    /// locked; the owner is asked as usual).
    func codeForChange(member: String, host: String, username: String, now: Date = Date()) -> Totp? {
        guard let c = lock.withLock({ vault })?() else { return nil }
        let l = c.entries.filter {
            $0.isLive && $0.username == username && $0.totp.map { !$0.isPiece && !$0.fixed } == true
                && changing(member: member, login: $0.id, now: now)
        }
        return CodeAsks.asked(host, of: l.map(\.host)).flatMap { l[$0].totp }
    }

    /// Under `lock`.
    private func prune(_ now: Date) {
        for (id, p) in pending where now.timeIntervalSince(p.at) >= Self.lifetime {
            pending[id] = nil
            holders[id] = nil
            finished[id] = now
        }
        for (id, p) in lockedOnes where now.timeIntervalSince(p.at) >= Self.lifetime {
            lockedOnes[id] = nil
            holders[id] = nil
            finished[id] = now
        }
        grants = grants.filter { $0.value.until > now }
        ended = ended.filter { $0.value.until > now }
        answers = answers.filter { $0.value.until > now }
        own = own.filter { $0.value.until > now }
        finished = finished.filter { now.timeIntervalSince($0.value) < Self.lifetime * 2 }
        firstTaken = firstTaken.filter { now.timeIntervalSince($0.value) < Self.lifetime * 2 }
        taken = taken.mapValues { $0.filter { now.timeIntervalSince($0) < 3600 } }.filter { !$0.value.isEmpty }
        usedSeen = usedSeen.filter { now.timeIntervalSince($0.value) < 3600 }
    }

    // MARK: member sessions

    /// A session with member `member` on this device. The ends of its grants
    /// that still run go over it at once. Returns its token.
    /// `mark`: the vault the session is of (its home's); the answer to an
    /// ask taken on it goes to that vault's own devices with that mark.
    /// `answers`: a mark the session's room answers besides (the open
    /// decoy's, while the home's decoy is open: a bot that is a member of
    /// the decoy names that one, as its sync does).
    func registerOwner(member: String, mark: String? = nil, answers: (@Sendable (String) -> Bool)? = nil,
                       send: @escaping @Sendable (JSON) -> Void,
                       isOpen: @escaping @Sendable () -> Bool, now: Date = Date()) -> UUID {
        let id = UUID()
        let ends: [String] = lock.withLock {
            prune(now)
            sessions[id] = (Peer(send: send, isOpen: isOpen), member)
            sessionMarks[id] = mark
            sessionAnswers[id] = answers
            return ended.filter { $0.value.member == member }.map(\.key).sorted()
        }
        for e in ends { send(["t": "login_end", "id": e]) }
        return id
    }

    private var sessionMarks: [UUID: String] = [:]
    private var sessionAnswers: [UUID: @Sendable (String) -> Bool] = [:]

    func unregisterOwner(_ id: UUID) {
        lock.withLock { sessionMarks[id] = nil; sessionAnswers[id] = nil }
        lock.withLock {
            sessions[id] = nil
            for k in holders.keys { holders[k]?.remove(id) }
        }
    }

    private func peers(holding id: String) -> [Peer] {
        lock.withLock { (holders[id] ?? []).compactMap { sessions[$0]?.peer }.filter { $0.isOpen() } }
    }

    private func peers(member: String) -> [Peer] {
        lock.withLock { sessions.values.filter { $0.member == member }.map(\.peer).filter { $0.isOpen() } }
    }

    // MARK: taking asks

    /// Text the bot wrote, for the prompt: no control characters, at most `max`.
    static func clean(_ s: String?, max: Int) -> String {
        let kept = (s ?? "").filter { c in !c.isNewline && !c.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) } }
        return String(kept.prefix(max)).trimmingCharacters(in: .whitespaces)
    }

    /// Asks from a member (`share_hello`'s `login_asks`, or one
    /// `login_ask`). `member`: the bot as the unlocked vault has it (nil:
    /// locked, or not a bot on Ask first; nothing is taken). Each is kept
    /// with only the ids that member has ask first; none left, or over the
    /// limits: dropped with no answer. Returns the ids taken (or already
    /// waiting, now held by `session` too).
    @discardableResult
    func take(_ asks: Any?, member: Member?, session: UUID?, now: Date = Date()) -> [String] {
        guard let member, let list = asks as? [Any] else { return [] }
        let askable = Dictionary(member.askFirst.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        var out: [String] = []
        var new = false
        // The vault the asks are of: the session's.
        let (mark, roomAnswers) = lock.withLock { (session.flatMap { sessionMarks[$0] }, session.flatMap { sessionAnswers[$0] }) }
        for v in list.prefix(4) {
            // An ask that names another vault than its session's is not this one's.
            // (The session's room also answers its open decoy's mark: a bot that is a member of the decoy says that one.)
            if let said = (v as? JSON)?["mark"] as? String, !said.isEmpty, let mark, said != mark, roomAnswers?(said) != true { continue }
            guard let o = v as? JSON, let id = o["id"] as? String, (1...64).contains(id.count),
                  let raw = o["logins"] as? [Any], !raw.isEmpty, raw.count <= Self.maxLogins,
                  let purpose = o["purpose"] as? String, purpose == "use" || purpose == "change" else { continue }
            var seen = Set<String>()
            let logins: [Login] = raw.compactMap { $0 as? String }.filter { seen.insert($0).inserted }.compactMap { lid in
                askable[lid].map { Login(id: $0.id, host: $0.host, username: $0.username, health: $0.health,
                                         kind: $0.kind, title: $0.title, keyType: $0.keyType, ownerCode: $0.ownerCode) }
            }
            let reason = Self.clean(o["reason"] as? String, max: Self.maxReason)
            enum Step { case held, again(Peer, JSON), drop, taken(first: Bool) }
            let step: Step = lock.withLock {
                prune(now)
                if let p = pending[id] {
                    guard p.memberId == member.id else { return .drop }
                    if let session { holders[id, default: []].insert(session) }
                    return .held
                }
                if finished[id] != nil {
                    // Answered while the member was away: the answer again, on this session.
                    guard let session, let a = answers[id], a.member == member.id,
                          let peer = sessions[session]?.peer else { return .drop }
                    return .again(peer, Self.sentAt(a.msg, now))
                }
                let before = firstTaken[id]
                guard !logins.isEmpty, before.map({ now.timeIntervalSince($0) < Self.lifetime })
                        ?? ((taken[member.id]?.count ?? 0) < Self.perHour) else { return .drop }
                // One open ask per member: a new one replaces it.
                for (old, p) in pending where p.memberId == member.id {
                    pending[old] = nil
                    holders[old] = nil
                    finished[old] = now
                }
                if before == nil {
                    taken[member.id, default: []].append(now)
                    firstTaken[id] = now
                }
                pending[id] = Pending(id: id, memberId: member.id, member: member.name, purpose: purpose, reason: reason,
                                      logins: logins, at: before ?? now, mark: mark)
                if let session { holders[id, default: []].insert(session) }
                return .taken(first: before == nil)
            }
            switch step {
            case .held: out.append(id)
            case .again(let peer, let msg): peer.send(msg)
            case .drop: continue
            case .taken(let first):
                out.append(id)
                new = true
                pieces.noteMark(id: id, mark: mark)
                if first { record(Activity(kind: "login_ask", name: member.name, count: logins.count, mark: mark)) }
            }
        }
        if new {
            later(Self.lifetime + 0.5)
            changed()
        }
        return out
    }

    /// `login_ask`, `login_ask_end` or `login_used` on member session
    /// `session`. `member` reads the bot as the unlocked vault has it now.
    /// False: not one of these messages.
    @discardableResult
    func ownerReceived(_ m: JSON, session: UUID, memberId: String, member: () -> Member?, now: Date = Date()) -> Bool {
        switch m.t {
        case "login_ask":
            take([m], member: member(), session: session, now: now)
        case "login_ask_end":
            guard let id = m["id"] as? String else { return true }
            let gone: Bool = lock.withLock {
                guard pending[id]?.memberId == memberId || lockedOnes[id]?.memberId == memberId else { return false }
                pending[id] = nil
                lockedOnes[id] = nil
                holders[id] = nil
                finished[id] = now
                return true
            }
            if gone { changed() }
        case "login_used":
            used(m["used"], member: member(), mark: lock.withLock { sessionMarks[session] }, now: now)
        default:
            return false
        }
        return true
    }

    /// A bot's uses of granted logins (`login_used`): `login_used` in the
    /// activity log (site, the member's name), once per login an hour, for
    /// logins it has ask first only.
    func used(_ list: Any?, member: Member?, mark: String? = nil, now: Date = Date()) {
        guard let member, let list = list as? [Any] else { return }
        // A login by its site; a secret key by its title.
        let hosts = Dictionary(member.askFirst.map { ($0.id, $0.kind == Login.secretKind ? Self.keyName($0.title) : $0.host) },
                               uniquingKeysWith: { a, _ in a })
        var sites: [String] = []
        lock.withLock {
            prune(now)
            for v in list.suffix(Self.maxUsed) {
                guard let o = v as? JSON, let id = o["id"] as? String, let host = hosts[id] else { continue }
                let key = member.id + "\u{0}" + id
                guard usedSeen[key] == nil else { continue }
                usedSeen[key] = now
                sites.append(host)
            }
        }
        for s in sites { record(Activity(kind: "login_used", site: s, name: member.name, mark: mark)) }
    }

    // MARK: answers

    private func drop(_ id: String, now: Date) -> Pending? {
        let p = pending.removeValue(forKey: id)
        lockedOnes[id] = nil
        holders[id] = nil
        finished[id] = now
        return p
    }

    /// Allow: the ticked logins (`ids`, of those asked) read from `entries`
    /// (the unlocked vault), sealed to `memberKey` until `minutes` from now.
    /// The 2FA codes of the next `codesAhead` go with it, for those whose
    /// row said they have one. No box ticked is Decline. Returns the grant (nil: declined, or the
    /// ask is gone). Throws if sealing fails (the ask stays).
    @discardableResult
    func allow(_ id: String, ids: Set<String>, minutes: Int, entries: [Entry], memberKey: Data, now: Date = Date()) throws -> Grant? {
        guard let p = lock.withLock({ prune(now); return pending[id] }) else { return nil }
        let byId = Dictionary(entries.filter(\.isLive).map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        // A login's password and notes, or a secret key's fields (`grantItem`).
        let chosen = p.logins.filter { ids.contains($0.id) }.compactMap { byId[$0.id].flatMap { grantItem(entry: $0) } }
        guard !chosen.isEmpty else { decline(id, now: now); return nil }
        let mins = Self.choices.contains(minutes) ? minutes : Self.defaultMinutes
        let until = now.addingTimeInterval(TimeInterval(mins * 60))
        let untilSecs = UInt64(until.timeIntervalSince1970)
        let grant = LoginGrant(id: id, member: p.memberId, until: untilSecs, purpose: p.purpose,
                               logins: chosen)
        let sealed = try sealLoginGrant(memberKey: memberKey, grant: grant)
        var msg: JSON = ["t": "login_grant", "id": id, "grant": Wire.b64(sealed)]
        if let mark = p.mark { msg["mark"] = mark }
        let granted = Set(chosen.map(\.id))
        // Only the codes the prompt named, of logins that still have one.
        let coded = p.logins.filter { l in
            l.ownerCode && granted.contains(l.id) && byId[l.id]?.totp.map { !$0.isPiece && !$0.fixed } == true
        }.map(\.id)
        let ahead = coded.compactMap { lid in
            byId[lid]?.totp.flatMap { Self.ahead($0, login: lid, now: UInt64(now.timeIntervalSince1970)) }
        }
        if !ahead.isEmpty { msg["codes"] = ahead }
        for s in peers(holding: id) { s.send(Self.sentAt(msg, now)) }
        let g = Grant(id: id, memberId: p.memberId, purpose: p.purpose, ids: chosen.map(\.id), until: until,
                      keys: chosen.filter { $0.kind == Login.secretKind }.count, mark: p.mark, at: now)
        var done: JSON = ["t": "login_ask_done", "id": id, "member": p.memberId, "at": Int(now.timeIntervalSince1970), "until": Int(untilSecs),
                          "logins": g.ids, "keys": g.keys, "purpose": p.purpose]
        if let mark = p.mark { done["mark"] = mark }
        lock.withLock {
            _ = drop(id, now: now)
            answers[id] = (p.memberId, msg, p.at.addingTimeInterval(Self.lifetime))
            grants[id] = g
            own[id] = (done, now, max(until, now.addingTimeInterval(Self.lifetime)))
        }
        pieces.broadcast(done)
        for a in ahead {
            guard let lid = a["id"] as? String, let host = byId[lid]?.host else { continue }
            record(Activity(kind: "code_given", site: host, name: p.member, mark: p.mark))
        }
        record(Activity(kind: "login_allowed", site: String(mins), name: p.member, count: g.ids.count, mark: p.mark))
        later(until.timeIntervalSince(now) + 0.5)
        changed()
        return g
    }

    /// Login `login`'s codes from `now` on, for `codesAhead`, as a
    /// `login_grant` carries them; nil: no code (a bad secret).
    static func ahead(_ t: Totp, login: String, now: UInt64) -> JSON? {
        guard let first = try? totpCode(totp: t, unixSeconds: now) else { return nil }
        let period = max(UInt64(first.period), 1)
        let until = now + UInt64(first.secondsRemaining)
        let last = now + codesAhead
        var codes = [first.code]
        var at = until
        while codes.count < 2 || (at < last && codes.count < maxCodesAhead) {
            guard let c = try? totpCode(totp: t, unixSeconds: at) else { return nil }
            codes.append(c.code)
            at += period
        }
        return ["id": login, "until": Int(until), "period": Int(period), "codes": codes]
    }

    /// `msg` as it goes out at `now`: a grant with codes says this device's
    /// time, on every send, as the bot's clock may be wrong.
    private static func sentAt(_ msg: JSON, _ now: Date) -> JSON {
        guard msg["codes"] != nil else { return msg }
        var m = msg
        m["now"] = Int(now.timeIntervalSince1970)
        return m
    }

    /// Decline: `login_declined` to the member, `login_ask_done` declined to
    /// the vault's own devices.
    func decline(_ id: String, now: Date = Date()) {
        guard let p = lock.withLock({ pending[id] }) else { return }
        var msg: JSON = ["t": "login_declined", "id": id]
        if let mark = p.mark { msg["mark"] = mark }
        for s in peers(holding: id) { s.send(msg) }
        var done: JSON = ["t": "login_ask_done", "id": id, "member": p.memberId, "declined": true]
        if let mark = p.mark { done["mark"] = mark }
        lock.withLock {
            _ = drop(id, now: now)
            answers[id] = (p.memberId, msg, p.at.addingTimeInterval(Self.lifetime))
            own[id] = (done, now, p.at.addingTimeInterval(Self.lifetime))
        }
        pieces.broadcast(done)
        record(Activity(kind: "login_declined", name: p.member, mark: p.mark))
        changed()
    }

    /// End access: `login_end` to the member, now and on each session it
    /// opens before the grant's end, and to the vault's own devices.
    /// `name`: the member's name, for the activity log.
    func end(_ id: String, name: String, now: Date = Date()) {
        guard let g = lock.withLock({ grants[id] }) else { return }
        endHere(id, member: g.memberId, until: g.until, mark: g.mark, now: now)
        record(Activity(kind: "login_ended", name: name, mark: g.mark))
        changed()
    }

    /// Ends grant `id` here and tells the member and the vault's own devices.
    private func endHere(_ id: String, member: String, until: Date, mark: String?, now: Date) {
        var toOwn: JSON = ["t": "login_end", "id": id, "member": member, "until": Int(until.timeIntervalSince1970)]
        if let mark { toOwn["mark"] = mark }
        lock.withLock {
            grants[id] = nil
            ended[id] = (member, until)
            own["end:" + id] = (toOwn, now, until)
        }
        for s in peers(member: member) { s.send(["t": "login_end", "id": id]) }
        pieces.broadcast(toOwn)
    }

    // MARK: while locked (SPEC.md 6.33)

    /// The asks waiting on this locked device for the vault with `mark`, oldest first.
    func lockedAsks(mark: String?, now: Date = Date()) -> [LockedAsk] {
        lock.withLock {
            prune(now)
            return lockedOnes.values.filter { $0.mark == mark }.sorted { $0.at < $1.at }
        }
    }

    /// A member's session holds one: its `share_held` waits.
    func holdsLocked(_ session: UUID, now: Date = Date()) -> Bool {
        lock.withLock {
            prune(now)
            return lockedOnes.keys.contains { holders[$0]?.contains(session) == true }
        }
    }

    /// Asks from the member a locked device kept, with the limits of
    /// `take`. Only from a bot, and only when the vault left what an answer
    /// needs (`ready`). The bot is not told: its owner hears the same words
    /// whether a device holds the ask or none does.
    func takeLocked(_ asks: Any?, member: KeptMember, session: UUID, ready: Bool, now: Date = Date()) {
        guard member.bot, let list = asks as? [Any] else { return }
        let mark = lock.withLock { sessionMarks[session] }
        var new = false
        for v in list.prefix(4) {
            guard let o = v as? JSON, let id = o["id"] as? String, (1...64).contains(id.count),
                  let raw = o["logins"] as? [Any], !raw.isEmpty, raw.count <= Self.maxLogins,
                  let purpose = o["purpose"] as? String, purpose == "use" || purpose == "change" else { continue }
            if let said = o["mark"] as? String, !said.isEmpty, said != mark { continue }
            var seen = Set<String>()
            let ids = raw.compactMap { $0 as? String }.filter { (1...128).contains($0.count) && seen.insert($0).inserted }
            let reason = Self.clean(o["reason"] as? String, max: Self.maxReason)
            let again: (Peer, JSON)? = lock.withLock {
                prune(now)
                if let p = lockedOnes[id] {
                    if p.memberId == member.id { holders[id, default: []].insert(session) }
                    return nil
                }
                if finished[id] != nil {
                    guard let a = answers[id], a.member == member.id, let peer = sessions[session]?.peer else { return nil }
                    return (peer, Self.sentAt(a.msg, now))
                }
                let before = firstTaken[id]
                guard ready, !ids.isEmpty, before.map({ now.timeIntervalSince($0) < Self.lifetime })
                        ?? ((taken[member.id]?.count ?? 0) < Self.perHour) else { return nil }
                for (old, p) in lockedOnes where p.memberId == member.id {
                    lockedOnes[old] = nil
                    holders[old] = nil
                    finished[old] = now
                }
                if before == nil {
                    taken[member.id, default: []].append(now)
                    firstTaken[id] = now
                }
                lockedOnes[id] = LockedAsk(id: id, memberId: member.id, ids: ids, purpose: purpose, reason: reason, at: before ?? now, mark: mark)
                holders[id, default: []].insert(session)
                new = true
                return nil
            }
            if let again { again.0.send(again.1) }
        }
        if new {
            later(Self.lifetime + 0.5)
            changed()
        }
    }

    /// Allow, while locked, after one user check opened `bots`
    /// (`QuickTier.lockedBots`): `ids` of the ask's logins for `minutes`, as
    /// `allow` does, but from what the vault left in `main` for its bots,
    /// and with no 2FA codes. The vault's sharing record gets the grant at
    /// this device's next unlock (`SharedContainer.lockedGrants`). Nil: the
    /// ask is no longer open, the bot is no longer a member, or none of
    /// `ids` is there.
    @discardableResult
    func allowLocked(_ id: String, bots: [LockedBot], ids: Set<String>, minutes: Int, main: SharedContainer, now: Date = Date()) throws -> Grant? {
        guard let p = lock.withLock({ prune(now); return lockedOnes[id] }), let bot = bots.first(where: { $0.id == p.memberId }),
              // Still a member, with the key its logins were kept for.
              main.keptMembers().contains(where: { $0.id == bot.id && $0.key == bot.key }) else { return nil }
        let asked = Set(p.ids)
        let chosen = bot.logins.filter { asked.contains($0.id) && ids.contains($0.id) }
        guard !chosen.isEmpty else { return nil }
        let mins = Self.choices.contains(minutes) ? minutes : Self.defaultMinutes
        let until = now.addingTimeInterval(TimeInterval(mins * 60))
        let untilSecs = UInt64(until.timeIntervalSince1970)
        let sealed = try sealLoginGrant(memberKey: bot.key, grant: LoginGrant(id: id, member: bot.id, until: untilSecs, purpose: p.purpose, logins: chosen))
        var msg: JSON = ["t": "login_grant", "id": id, "grant": Wire.b64(sealed)]
        let g = Grant(id: id, memberId: bot.id, purpose: p.purpose, ids: chosen.map(\.id), until: until, mark: p.mark, at: now)
        var done: JSON = ["t": "login_ask_done", "id": id, "member": bot.id, "at": Int(now.timeIntervalSince1970), "until": Int(untilSecs),
                          "logins": g.ids, "keys": 0, "purpose": p.purpose]
        if let mark = p.mark { msg["mark"] = mark; done["mark"] = mark }
        // Kept before it goes, so End access is there whatever happens next.
        main.keepLockedGrant(g)
        answerLocked(id, member: bot.id, msg, done, asked: p.at, until: max(until, now.addingTimeInterval(Self.lifetime)), grant: g, now: now)
        later(until.timeIntervalSince(now) + 0.5)
        return g
    }

    /// Decline, while locked.
    func declineLocked(_ id: String, now: Date = Date()) {
        guard let p = lock.withLock({ lockedOnes[id] }) else { return }
        var msg: JSON = ["t": "login_declined", "id": id]
        var done: JSON = ["t": "login_ask_done", "id": id, "member": p.memberId, "declined": true]
        if let mark = p.mark { msg["mark"] = mark; done["mark"] = mark }
        answerLocked(id, member: p.memberId, msg, done, asked: p.at, until: p.at.addingTimeInterval(Self.lifetime), grant: nil, now: now)
    }

    private func answerLocked(_ id: String, member: String, _ msg: JSON, _ done: JSON, asked: Date, until: Date, grant: Grant?, now: Date) {
        for s in peers(holding: id) { s.send(msg) }
        lock.withLock {
            _ = drop(id, now: now)
            answers[id] = (member, msg, asked.addingTimeInterval(Self.lifetime))
            if let grant { grants[id] = grant }
            own[id] = (done, now, until)
        }
        pieces.broadcast(done)
        changed()
    }

    /// A grant given while locked went into the vault: in the activity log, at the time it was given.
    func recordAllowed(_ g: Grant, name: String) {
        record(Activity(kind: "login_allowed", site: String(Int(g.until.timeIntervalSince(g.at) / 60)), name: name, count: g.ids.count, mark: g.mark, at: g.at))
    }

    /// The vault with `mark` is open: its asks are the open vault's to
    /// answer now. The bot says them again on its next session.
    func unlocked(mark: String?) {
        let had: Bool = lock.withLock {
            let ids = lockedOnes.values.filter { $0.mark == mark }.map(\.id)
            for id in ids {
                lockedOnes[id] = nil
                holders[id] = nil
            }
            return !ids.isEmpty
        }
        if had { changed() }
    }

    /// Lock: the asks waiting here leave, and come back on the bot's next
    /// session, to the locked home (`takeLocked`) or the vault open again
    /// (`take`); grants and ends stay, to be passed on.
    func locked() {
        let had: Bool = lock.withLock {
            let had = !pending.isEmpty
            // Not finished: the member says the same ask again on its next session, and the
            // vault, open again, takes it then (`firstTaken`).
            pending = [:]
            holders = [:]
            return had
        }
        lock.withLock { vault = nil }
        if had { changed() }
    }

    // MARK: the vault's own devices

    /// Messages of these that came over a session or link with another of
    /// the owner's devices (`login_ask_done`, `login_end`). False: not one.
    @discardableResult func handleOwn(_ m: JSON, now: Date = Date()) -> Bool {
        switch m.t {
        case "login_ask_done":
            guard let id = m["id"] as? String, (1...64).contains(id.count) else { return true }
            let member = m["member"] as? String ?? ""
            let until = Date(timeIntervalSince1970: (m["until"] as? NSNumber)?.doubleValue ?? 0)
            let ids = ((m["logins"] as? [Any]) ?? []).prefix(Self.maxLogins).compactMap { $0 as? String }
            let purpose = m["purpose"] as? String == "change" ? "change" : "use"
            let mark = Self.mark(m)
            lock.withLock {
                let asker = pending[id]?.memberId ?? lockedOnes[id]?.memberId
                _ = drop(id, now: now)
                guard m["declined"] as? Bool != true, !member.isEmpty, asker.map({ $0 == member }) ?? true,
                      until > now, until < now.addingTimeInterval(Self.longest + 60), !ids.isEmpty,
                      ended[id] == nil else { return }
                let keys = min(max((m["keys"] as? NSNumber)?.intValue ?? 0, 0), ids.count)
                grants[id] = Grant(id: id, memberId: member, purpose: purpose, ids: ids, until: until, keys: keys, mark: mark,
                                   at: (m["at"] as? NSNumber).map { min(Date(timeIntervalSince1970: $0.doubleValue), now) } ?? now)
            }
            changed()
        case "login_end":
            guard let id = m["id"] as? String, (1...64).contains(id.count) else { return true }
            let (known, g): (Bool, Grant?) = lock.withLock { (ended[id] != nil, grants[id]) }
            guard !known else { return true }
            let member = g?.memberId ?? (m["member"] as? String ?? "")
            let until = g?.until ?? Date(timeIntervalSince1970: min((m["until"] as? NSNumber)?.doubleValue ?? 0,
                                                                     now.addingTimeInterval(Self.longest).timeIntervalSince1970))
            guard !member.isEmpty, until > now else {
                _ = lock.withLock { grants.removeValue(forKey: id) }
                changed()
                return true
            }
            endHere(id, member: member, until: until, mark: g?.mark ?? Self.mark(m), now: now)
            changed()
        default:
            return false
        }
        return true
    }

    /// The vault a message of the owner's own devices names (`CodePieces.handle`
    /// puts its session's there when it names none).
    private static func mark(_ m: JSON) -> String? {
        (m["mark"] as? String).flatMap { $0.isEmpty || $0.count > 64 ? nil : $0 }
    }

    /// What a session with another of the owner's devices gets when it
    /// opens: the answers and ends still within their time. Each names its
    /// vault when that is known; the session of another vault leaves it out.
    func ownMessages(now: Date = Date()) -> [JSON] {
        lock.withLock {
            prune(now)
            return own.values.sorted { $0.at < $1.at }.map(\.m)
        }
    }

    // MARK: text

    /// "1 login", "3 logins".
    static func logins(_ n: Int) -> String { trn(n, "{0} logins") }

    /// "1 password", "3 passwords".
    static func passwords(_ n: Int) -> String { trn(n, "{0} passwords") }

    /// "1 secret key", "3 secret keys".
    static func keys(_ n: Int) -> String { trn(n, "{0} secret keys") }

    /// How many of `list` are logins, and how many secret keys.
    private static func counts(_ list: [Login]) -> (logins: Int, keys: Int) {
        let k = list.filter(\.isKey).count
        return (list.count - k, k)
    }

    private static let unnamedKey = shown("a secret key")

    /// A secret key as the activity log keeps it: its title, else "a secret
    /// key" in English (`activityText` shows it).
    static func keyName(_ title: String) -> String {
        let t = title.trimmingCharacters(in: .whitespaces)
        return t.isEmpty ? unnamedKey : t
    }

    /// The prompt's title: "<name> wants 3 logins", "<name> wants 1 secret
    /// key", "<name> wants 2 logins and 1 secret key".
    static func title(_ a: Pending) -> String {
        let (n, k) = counts(a.logins)
        return k == 0 ? trn(n, "{1} wants {0} logins", a.member) : n == 0 ? trn(k, "{1} wants {0} secret keys", a.member)
            : tr("{0} wants {1} and {2}", a.member, logins(n), keys(k))
    }

    /// On a locked device, before the user check: that a bot asks, and no more.
    static var lockedTitle: String { tr("A bot is asking for logins") }
    static var lockedLine: String { tr("Review to see which bot and what it wants. The vault stays locked.") }
    /// The user check of Review.
    static var reviewReason: String { tr("See what a bot is asking for") }
    /// After it: nothing it asks for is in quick access.
    static var needsUnlock: String { tr("What it asks for isn't in quick access. Unlock to answer.") }
    /// Under a locked device's rows: `n` more asked for that only an unlock gives. Nil: none.
    static func needUnlockLine(_ n: Int) -> String? { n <= 0 ? nil : trn(n, "Unlock to answer for {0} more.") }

    /// Under the rows: Allow with `ticked` covers 2FA codes too
    /// (`codesAhead`; a change, `changeCodes`). Nil: none of them has one.
    static func codesLine(_ a: Pending, ticked: Set<String>) -> String? {
        guard a.logins.contains(where: { $0.ownerCode && ticked.contains($0.id) }) else { return nil }
        return a.change ? tr("Includes 2FA codes for the next 8 hours.") : tr("Includes 2FA codes for the next 5 minutes.")
    }

    /// The user check of Allow: "Let <name> use 3 logins".
    static func allowReason(_ member: String, _ list: [Login]) -> String {
        let (n, k) = counts(list)
        return k == 0 ? trn(n, "Let {1} use {0} logins", member) : n == 0 ? trn(k, "Let {1} use {0} secret keys", member)
            : tr("Let {0} use {1} and {2}", member, logins(n), keys(k))
    }

    /// A grant running, on the bot's page: "Using 3 logins until 15:40", or
    /// until its date when that is not today.
    static func line(_ g: Grant) -> String {
        let end = Calendar.current.isDateInToday(g.until) ? g.until.formatted(date: .omitted, time: .shortened)
            : g.until.formatted(date: .abbreviated, time: .omitted)
        let k = g.keys, n = g.ids.count - k
        return k == 0 ? trn(n, "Using {0} logins until {1}", end) : n == 0 ? trn(k, "Using {0} secret keys until {1}", end)
            : tr("Using {0} and {1} until {2}", logins(n), keys(k), end)
    }

    /// The choices' words, in order.
    static var choiceNames: [String] { [tr("1 day"), tr("1 week"), tr("1 month"), tr("1 year")] }

    /// "1 day", "1 week", "1 month", "1 year" (older activity: "15 min", "8 h").
    static func duration(_ minutes: Int) -> String {
        if let i = choices.firstIndex(of: minutes) { return choiceNames[i] }
        return minutes < 60 ? tr("{0} min", minutes) : tr("{0} h", minutes / 60)
    }

    /// The activity line of a `login_*` event (docs/APP-UI.md "Activity");
    /// nil for any other kind.
    static func activityText(_ e: ActivityEvent) -> String? {
        let n = Int(e.count)
        let line: String
        switch e.kind {
        case "login_ask": line = trn(n, "{1} asked for {0} logins", e.name)
        case "login_allowed": line = trn(n, "{0} logins allowed for {1} for {2}", e.name, duration(Int(e.site) ?? defaultMinutes))
        case "login_declined": line = tr("Declined {0}'s ask", e.name)
        case "login_ended": line = tr("Ended {0}'s access", e.name)
        case "login_used": line = e.site == unnamedKey ? tr("{0} used a secret key", e.name) : tr("{0} used {1}", e.name, e.site)
        default: return nil
        }
        return e.inDecoy ? tr("In the decoy vault: {0}", line) : line
    }

    /// A health line's words ("Reused", "Weak. Too short", "Breached",
    /// "Changed 2 years ago").
    static func healthText(_ h: AskHealth, now: Date = Date()) -> String {
        var parts: [String] = []
        for w in h.why {
            switch w {
            case "breached": parts.append(tr("Breached"))
            case "reused": parts.append(h.reused > 0 ? trn(h.reused + 1, "Reused on {0} logins") : tr("Reused"))
            case "weak": parts.append(h.weak.isEmpty ? tr("Weak") : tr("Weak. {0}", say(h.weak)))
            case "old":
                if h.changed > 0 {
                    let at = Date(timeIntervalSince1970: TimeInterval(h.changed))
                    parts.append(tr("Changed {0}", min(at, now).formatted(.relative(presentation: .named))))
                } else {
                    parts.append(tr("Old"))
                }
            default: continue
            }
        }
        return parts.joined(separator: " · ")
    }
}
