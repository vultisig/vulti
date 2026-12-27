// A member asking for a code (docs/APP-PROTOCOL.md "A member asking for a
// code", SPEC.md 6.30). A member never holds a one-time code's secret or a
// piece of it; it asks the owner's devices for the current code of a shared
// login whose package says the owner keeps one, and an owner device answers.
//
// Member side: `ask` makes {"id","host","username","agent"?}, open for 2
// minutes or until answered. It goes in `share_hello` ("asks") on every
// session with an owner device that starts meanwhile, and as `code_ask` on
// those already open. The first `code_give` / `code_declined` answers it;
// `code_ask_end` then goes on the other owner sessions. The code is kept in
// memory only, until it runs out.
//
// Owner side: an ask from a current member, for a shared login with a code,
// within the limits (one open per member and login, 10 per member an hour)
// waits here (`asks`) until Send code (`give` / `sendPiece`) or Decline,
// or 2 minutes. The device that made the code sends `code_give` on the
// member session that holds the ask and `code_ask_done` to the vault's own
// devices, and records `code_given` in the activity log.
//
//   code_ask       {"t":"code_ask","id","host","username","agent"?}
//   code_give      {"t":"code_give","id","code","until","next"?,"period"}
//   code_declined  {"t":"code_declined","id"}
//   code_ask_end   {"t":"code_ask_end","id"}
//   code_ask_done  {"t":"code_ask_done","id","code","until","next"?,"period"} or {"t","id","declined":true}
//   code_piece     ... "ask":{"id","member","agent"?}   (a locked device's Send code: CodePieces)
//   code_ask_fwd   {"t":"code_ask_fwd","id","host","username","agent"?,"member","left"}
//                  (an ask taken here, passed on to the vault's other devices,
//                  so whichever is picked up next shows it)
import CryptoKit
import Foundation

final class CodeAsks: @unchecked Sendable {
    static let shared = CodeAsks(pieces: .shared)
    /// How long an ask is open.
    static let lifetime: TimeInterval = 120
    /// While an ask waits, the owner devices with no session are dialed this
    /// often: one just unlocked or opened shows it.
    static let redial: TimeInterval = 10
    /// Asks taken per member in an hour.
    static let perHour = 10
    /// How long a login found with `ownerCode` may be asked for from the browser.
    static let askableFor: TimeInterval = 600

    let pieces: CodePieces
    private let lock = NSLock()

    init(pieces: CodePieces) {
        self.pieces = pieces
        pieces.onAsk(piece: { [weak self] p, ref in self?.pieceArrived(p, ref) },
                     done: { [weak self] m in self?.doneArrived(m) },
                     forwarded: { [weak self] m in self?.forwardArrived(m) })
    }

    /// Whether a login is shared with a code, for an ask another device of
    /// the vault passed on (unlocked: the vault's shared logins; locked: the
    /// roster copy's "codeLogins"). Unset: none is taken.
    private var forwardedAllowed: (@Sendable (_ host: String, _ username: String, _ mark: String?) -> Bool)?
    /// `mark`: the vault the passed-on ask is of (nil: not said).
    func allowForwarded(_ f: (@Sendable (_ host: String, _ username: String, _ mark: String?) -> Bool)?) {
        lock.withLock { forwardedAllowed = f }
    }

    private struct Peer {
        let send: @Sendable (JSON) -> Void
        let isOpen: @Sendable () -> Bool
    }

    // MARK: observers

    private var observers: [UUID: @Sendable () -> Void] = [:]

    /// Called (on any thread) whenever an ask here changes: a member's own
    /// asks, or the owner's waiting ones. Returns the token for `unwatch`.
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

    private func later(_ seconds: TimeInterval, _ f: @escaping @Sendable () -> Void) {
        DispatchQueue.global().asyncAfter(deadline: .now() + seconds, execute: f)
    }

    // MARK: - member side

    /// What became of an ask this member made.
    enum State: Equatable, Sendable {
        case asking
        case given
        case declined
        /// No answer within 2 minutes.
        case noAnswer
        /// The code (and `next`'s) ran out.
        case expired
    }

    /// An ask's state now, with the code and its whole seconds left once
    /// given, and while that is the current one, the next period's code.
    struct Status: Equatable, Sendable {
        let state: State
        let code: String?
        let remaining: Int?
        let host: String
        let username: String
        var next: String? = nil
    }

    private struct Mine {
        let id: String
        let host: String
        let username: String
        let agent: String?
        let at: Date
        /// The mark of the vault whose shared login it asks about (the
        /// membership's, docs/APP-PROTOCOL.md "Sessions and asks, by vault").
        /// A device can be a member of two vaults, one in each home: the
        /// ask goes to that vault's owner only and only its answer counts.
        /// nil: not said (a device with one membership).
        var mark: String? = nil
        var answered: Bool = false
        var declined = false
        var code: String?
        var until: Date?
        var next: String?
        var period: TimeInterval = 30

        var json: JSON {
            var j: JSON = ["id": id, "host": host, "username": username]
            if let agent { j["agent"] = agent }
            return j
        }
    }

    private var mine: [String: Mine] = [:]
    private var memberSessions: [UUID: (peer: Peer, mark: String?)] = [:]
    private var dialHook: (@Sendable () -> Void)?
    private var waitHook: (@Sendable () -> Void)?
    private var askable: [String: Date] = [:]

    private static func key(_ host: String, _ username: String, _ mark: String?) -> String {
        (mark ?? "") + "\u{0}" + host + "\u{0}" + username
    }

    /// An ask of the vault `ask` and a session with an owner of the vault
    /// `session` are of the same vault. One that names none (a device with
    /// one membership, an older caller) goes with any.
    private static func same(_ ask: String?, _ session: String?) -> Bool {
        guard let ask, !ask.isEmpty, let session, !session.isEmpty else { return true }
        return ask == session
    }

    /// What the app does when an ask is made, or a locked device sends its
    /// piece for one: dial every device it knows at once.
    func onAsk(_ f: (@Sendable () -> Void)?) { lock.withLock { dialHook = f } }

    /// What the app does while an ask of ours waits, every `redial` seconds
    /// and when a session stopped answering: look for the owner's devices
    /// it has no session with, if it is looking for devices at all.
    func onWait(_ f: (@Sendable () -> Void)?) { lock.withLock { waitHook = f } }

    /// A session with an owner device stopped answering while an ask waits: that device is looked for again.
    func lookAgain() { lock.withLock { waitHook }?() }

    /// `lookAgain` every `redial` seconds until ask `id` is answered or ends.
    private func keepLooking(_ id: String) {
        later(Self.redial) { [weak self] in
            guard let self, self.anyOpen([id]) else { return }
            self.lookAgain()
            self.keepLooking(id)
        }
    }

    /// A Get here found `username` on `host` with `ownerCode` (the browser
    /// extension's query): it may be asked for (`code-ask`).
    /// `mark`: the vault the shared login is of.
    func noteAskable(host: String, username: String, mark: String? = nil) {
        guard let h = Sites.lookupHost(host) else { return }
        let now = Date()
        lock.withLock {
            askable = askable.filter { now.timeIntervalSince($0.value) < Self.askableFor }
            askable[Self.key(h, username, mark)] = now
        }
    }

    func isAskable(host: String, username: String, mark: String? = nil) -> Bool {
        guard let h = Sites.lookupHost(host) else { return false }
        return lock.withLock { askable[Self.key(h, username, mark)].map { Date().timeIntervalSince($0) < Self.askableFor } ?? false }
    }

    /// The vault ask `id` is of; nil: no such ask, or it names none.
    func mark(of id: String) -> String? { lock.withLock { mine[id]?.mark } }

    /// Asks the owner's devices for the code of the shared login `username`
    /// on `host`. An ask for the same login that is still open is the one
    /// returned. Returns its id.
    /// `mark`: the vault the shared login is of: the ask goes over the
    /// sessions with that vault's owner only.
    @discardableResult func ask(host: String, username: String, agent: String? = nil, mark: String? = nil) -> String {
        let h = Sites.lookupHost(host) ?? host
        let now = Date()
        let (id, isNew, open): (String, Bool, [Peer]) = lock.withLock {
            if let m = mine.values.first(where: { $0.host == h && $0.username == username && $0.mark == mark && !$0.answered
                && now.timeIntervalSince($0.at) < Self.lifetime }) {
                return (m.id, false, [])
            }
            mine = mine.filter { now.timeIntervalSince($0.value.at) < 3600 }
            let m = Mine(id: UUID().uuidString, host: h, username: username, agent: agent, at: now, mark: mark)
            mine[m.id] = m
            return (m.id, true, memberSessions.values.filter { Self.same(mark, $0.mark) && $0.peer.isOpen() }.map(\.peer))
        }
        guard isNew else { return id }
        if let m = lock.withLock({ mine[id] }) {
            var msg = m.json
            msg["t"] = "code_ask"
            for s in open { s.send(msg) }
        }
        lock.withLock { dialHook }?()
        keepLooking(id)
        later(Self.lifetime + 0.5) { [weak self] in self?.changed() }
        changed()
        return id
    }

    /// The asks still open, for `share_hello` (`"asks"`). Empty: none.
    /// `mark`: the vault whose owner the hello goes to: only its asks.
    func openAsks(mark: String? = nil, now: Date = Date()) -> [JSON] {
        lock.withLock {
            mine.values.filter { Self.same($0.mark, mark) && !$0.answered && now.timeIntervalSince($0.at) < Self.lifetime }
                .sorted { $0.at < $1.at }.map(\.json)
        }
    }

    /// An ask of ours to the owner of the vault `mark` waits for an answer.
    func isAsking(mark: String?) -> Bool { !openAsks(mark: mark).isEmpty }

    /// Whether any of `ids` is still an open ask here (a member keeps a
    /// session open while the host holds one).
    func anyOpen(_ ids: [String], now: Date = Date()) -> Bool {
        lock.withLock { ids.contains { id in mine[id].map { !$0.answered && now.timeIntervalSince($0.at) < Self.lifetime } ?? false } }
    }

    /// An ask of ours made at or after `since` still waits: it went on every
    /// session open then, so one a locked owner device holds stays open for it.
    func anyOpen(madeSince since: Date, mark: String? = nil, now: Date = Date()) -> Bool {
        lock.withLock {
            mine.values.contains { Self.same($0.mark, mark) && $0.at >= since && !$0.answered && now.timeIntervalSince($0.at) < Self.lifetime }
        }
    }

    func status(_ id: String, now: Date = Date()) -> Status? {
        guard let m = lock.withLock({ mine[id] }) else { return nil }
        func s(_ st: State, _ code: String? = nil, _ left: Int? = nil, next: String? = nil) -> Status {
            Status(state: st, code: code, remaining: left, host: m.host, username: m.username, next: next)
        }
        if m.declined { return s(.declined) }
        if let code = m.code, let until = m.until {
            if now < until { return s(.given, code, max(1, Int(until.timeIntervalSince(now).rounded(.up))), next: m.next) }
            if let next = m.next, now < until.addingTimeInterval(m.period) {
                return s(.given, next, max(1, Int(until.addingTimeInterval(m.period).timeIntervalSince(now).rounded(.up))))
            }
            return s(.expired)
        }
        return now.timeIntervalSince(m.at) < Self.lifetime ? s(.asking) : s(.noAnswer)
    }

    /// The newest ask for `username` on `host`, if any (the app's Get card).
    func latest(host: String, username: String, mark: String? = nil) -> String? {
        let h = Sites.lookupHost(host) ?? host
        return lock.withLock {
            mine.values.filter { $0.host == h && $0.username == username && $0.mark == mark }.max { $0.at < $1.at }?.id
        }
    }

    /// A session with one of the owner's devices (`asMember`): new asks go
    /// over it as `code_ask` while it is open.
    /// `mark`: the mark of that owner's vault (the membership's).
    func registerMember(mark: String? = nil, send: @escaping @Sendable (JSON) -> Void, isOpen: @escaping @Sendable () -> Bool) -> UUID {
        let id = UUID()
        lock.withLock { memberSessions[id] = (Peer(send: send, isOpen: isOpen), mark) }
        return id
    }

    func unregisterMember(_ id: UUID) { _ = lock.withLock { memberSessions.removeValue(forKey: id) } }

    /// `code_give` / `code_declined` on a member session. The first answer
    /// to an open ask counts; `code_ask_end` then goes on the other owner
    /// sessions. False: not one of these messages.
    @discardableResult func memberReceived(_ m: JSON, from session: UUID? = nil, now: Date = Date()) -> Bool {
        guard m.t == "code_give" || m.t == "code_declined" else { return false }
        guard let id = m["id"] as? String else { return true }
        // An answer over a session with another vault's owner is not this ask's: dropped.
        let other: Bool = lock.withLock {
            guard let session, let s = memberSessions[session], let ask = mine[id] else { return false }
            return !Self.same(ask.mark, s.mark)
        }
        if other { return true }
        var update = Mine?.none
        if m.t == "code_give" {
            guard let code = m["code"] as? String, Self.isCode(code),
                  let until = (m["until"] as? NSNumber)?.doubleValue else { return true }
            let next = (m["next"] as? String).flatMap { Self.isCode($0) ? $0 : nil }
            let period = (m["period"] as? NSNumber)?.doubleValue ?? 30
            update = lock.withLock { mine[id] }
            update?.code = code
            update?.until = Date(timeIntervalSince1970: min(until, now.timeIntervalSince1970 + 3600))
            update?.next = next
            update?.period = min(max(period, 1), 3600)
        } else {
            update = lock.withLock { mine[id] }
            update?.declined = true
        }
        guard var u = update else { return true }
        u.answered = true
        let others: [Peer]? = lock.withLock {
            guard let cur = mine[id], !cur.answered, now.timeIntervalSince(cur.at) < Self.lifetime else { return nil }
            mine[id] = u
            return memberSessions.filter { $0.key != session && Self.same(u.mark, $0.value.mark) && $0.value.peer.isOpen() }.map(\.value.peer)
        }
        guard let others else { return true }
        for s in others { s.send(["t": "code_ask_end", "id": id]) }
        changed()
        return true
    }

    static func isCode(_ s: String) -> Bool { (6...8).contains(s.count) && s.allSatisfy { $0.isASCII && $0.isNumber } }

    // MARK: - owner side

    /// An ask waiting on this owner device.
    struct Pending: Identifiable, Equatable, Sendable {
        let id: String
        let memberId: String
        /// The member's name ("<member> asks for the 2FA code").
        let member: String
        let agent: String?
        let host: String
        let username: String
        let at: Date
        /// Another device's piece for it (a locked device's Send code there):
        /// "Send <member> the 2FA code?", and Send code joins it with this one's.
        var theirs: Totp?
        var pieceId: String?
        /// This device sent its piece: it waits for another device.
        var pieceSent = false
        /// The mark of the vault it is of (docs/APP-PROTOCOL.md "Sessions
        /// and asks, by vault"): the session's it came over, or the one
        /// the device that passed it on named. nil: not said (one vault).
        /// It is shown for, and answered from, that vault's home.
        var mark: String? = nil
    }

    private var pending: [String: Pending] = [:]
    /// Member sessions on this device: which member, and the asks each holds.
    private var ownerSessions: [UUID: (peer: Peer, member: String)] = [:]
    private var holders: [String: Set<UUID>] = [:]
    /// When each member's asks were taken (`perHour`).
    private var taken: [String: [Date]] = [:]
    /// Asks answered or dropped here: the same id is not taken again.
    private var finished: [String: Date] = [:]
    /// The answer given for each ask answered (the member's id, and the
    /// message), sent again when that member asks again for the same login:
    /// its session may have ended before the answer went. A code only while
    /// it is good. The member is empty when the answer came before the
    /// member's own ask: whoever brings the id, for that login, then is that
    /// member. `ask` nil: the ask itself never came here.
    private var answers: [String: (member: String, ask: Pending?, msg: JSON)] = [:]
    private var recorder: (@Sendable (_ site: String, _ member: String, _ mark: String?) -> Void)?

    /// A code given with no prompt (a bot's change grant running, SPEC.md
    /// 6.33): the whole code for (member id, host, username), or nil to ask
    /// the owner as usual.
    private var autoAnswer: (@Sendable (_ member: String, _ host: String, _ username: String) -> Totp?)?
    func answerAutomatically(_ f: (@Sendable (_ member: String, _ host: String, _ username: String) -> Totp?)?) {
        lock.withLock { autoAnswer = f }
    }

    /// Where `code_given` goes in the activity log (site, the member's
    /// name, and the mark of the vault the ask was of).
    func onGiven(_ f: (@Sendable (_ site: String, _ member: String, _ mark: String?) -> Void)?) { lock.withLock { recorder = f } }

    /// The asks waiting here, oldest first.
    func asks(now: Date = Date()) -> [Pending] {
        lock.withLock {
            prune(now)
            return pending.values.sorted { $0.at < $1.at }
        }
    }

    /// Under `lock`.
    private func prune(_ now: Date) {
        for (id, p) in pending where now.timeIntervalSince(p.at) >= Self.lifetime {
            pending[id] = nil
            holders[id] = nil
            finished[id] = now
        }
        finished = finished.filter { now.timeIntervalSince($0.value) < Self.lifetime * 2 }
        answers = answers.filter { finished[$0.key] != nil }
        taken = taken.mapValues { $0.filter { now.timeIntervalSince($0) < 3600 } }.filter { !$0.value.isEmpty }
    }

    /// The hex SHA-256 of `host + "\0" + username`: how the roster copy
    /// names a shared login with a code ("codeLogins").
    static func loginHash(host: String, username: String) -> String {
        Wire.hex(Data(SHA256.hash(data: Data((host + "\u{0}" + username).utf8))))
    }

    /// The vault's shared logins with a code (`owner_code`), as a locked device keeps them.
    static func codeLogins(_ c: VaultContents) -> [String] {
        codeLogins(ShareOps.anyLogins(c).filter(\.ownerCode).map { ($0.host, $0.username) })
    }

    /// Each login's `loginHash`; and for a login on a subdomain with no
    /// other of that username on its site, one of `"*." + site`, by which an
    /// ask that names only the site is known (what a member's Get says).
    static func codeLogins(_ logins: [(host: String, username: String)]) -> [String] {
        var sites: [String: Set<String>] = [:], names: [String: (site: String, username: String)] = [:]
        for l in logins {
            guard let site = Sites.lookupHost(l.host) else { continue }
            let k = site + "\u{0}" + l.username
            sites[k, default: []].insert(l.host)
            names[k] = (site, l.username)
        }
        return logins.map { loginHash(host: $0.host, username: $0.username) }
            + names.compactMap { k, n in
                sites[k]!.count == 1 && !sites[k]!.contains(n.site) ? loginHash(host: "*." + n.site, username: n.username) : nil
            }
    }

    /// A locked device: whether the login an ask names is among `known`
    /// (`codeLogins`), as `codeSite` has it: that host's; for a bare site
    /// its only one; for a subdomain the whole site's.
    static func isKnown(_ known: Set<String>, host: String, username: String) -> Bool {
        let h = Sites.site(host)
        let site = Sites.lookupHost(h) ?? h
        return [host, h, h == site ? "*." + site : site].contains { known.contains(loginHash(host: $0, username: username)) }
    }

    /// Of `hosts`, the one an ask for the code on `asked` is for (`codeSite`): never another subdomain's.
    static func asked(_ asked: String, of hosts: [String]) -> Int? {
        codeSite(hosts: hosts.map(Sites.clean), asked: Sites.clean(asked)).map(Int.init)
    }

    /// Whether two asks with one id are for one login: one may name its site only.
    private static func sameHost(_ a: String, _ b: String) -> Bool { asked(a, of: [b]) != nil || asked(b, of: [a]) != nil }

    /// An unlocked vault: the login with a code that an ask for `username`
    /// on `host` is for, shared with `member` ("": with anyone, for an ask
    /// another device passed on). nil: none, or it could be several.
    static func login(_ c: VaultContents, host: String, username: String, member: String) -> Entry? {
        let l = (member.isEmpty ? ShareOps.anyLogins(c) : ShareOps.logins(c, member: member)).filter { $0.ownerCode && $0.username == username }
        guard let i = asked(host, of: l.map(\.host)) else { return nil }
        return c.entries.first { $0.id == l[i].id && $0.isLive }
    }

    /// An unlocked vault: whether `username` on `host` is shared with a code.
    static func sharedWithCode(_ c: VaultContents, host: String, username: String, member: String) -> Bool {
        login(c, host: host, username: username, member: member) != nil
    }

    /// A session with member `member` on this device (an owner device
    /// hosting it, locked or not). Returns its token.
    /// `mark`: the vault the session is of (its home's); an ask taken on
    /// it is passed on with that mark, to that vault's devices.
    func registerOwner(member: String, mark: String? = nil, send: @escaping @Sendable (JSON) -> Void,
                       isOpen: @escaping @Sendable () -> Bool) -> UUID {
        let id = UUID()
        lock.withLock { ownerSessions[id] = (Peer(send: send, isOpen: isOpen), member); sessionMarks[id] = mark }
        return id
    }

    private var sessionMarks: [UUID: String] = [:]

    func unregisterOwner(_ id: UUID) {
        lock.withLock {
            ownerSessions[id] = nil
            sessionMarks[id] = nil
            for k in holders.keys { holders[k]?.remove(id) }
        }
    }

    /// Whether the member session `session` holds an ask still waiting here
    /// (a locked host keeps it open until then).
    func holds(_ session: UUID, now: Date = Date()) -> Bool {
        lock.withLock {
            prune(now)
            return holders.contains { pending[$0.key] != nil && $0.value.contains(session) }
        }
    }

    /// An ask's host as it names it, subdomain included: the site has other
    /// logins on other ones. nil: not a site.
    private static func host(_ v: Any?) -> String? {
        guard let raw = v as? String, raw.count <= 2048, Sites.lookupHost(raw) != nil else { return nil }
        return Sites.clean(raw)
    }

    /// Asks from member `member` (`share_hello`'s `asks`, or one
    /// `code_ask`): each taken that is for a login `allowed` says is shared
    /// with a code, within the limits; the rest are dropped with no answer,
    /// one already given included: the share may have ended since.
    /// Returns the ids taken (or already waiting, now held by `session` too).
    @discardableResult
    func take(_ asks: Any?, member: String, name: String, session: UUID?,
              allowed: (_ host: String, _ username: String) -> Bool, now: Date = Date()) -> [String] {
        guard let list = asks as? [Any], !member.isEmpty else { return [] }
        var ids: [String] = []
        var new = false
        var fresh: [(id: String, host: String, username: String)] = []
        // The vault the asks are of: the session's.
        let mark = lock.withLock { session.flatMap { sessionMarks[$0] } }
        for v in list.prefix(Self.perHour) {
            guard let o = v as? JSON, let id = o["id"] as? String, (1...64).contains(id.count),
                  let host = Self.host(o["host"]),
                  let username = o["username"] as? String, username.count <= 512 else { continue }
            guard allowed(host, username) else { continue }
            let agent = DeviceNames.clean(o["agent"] as? String)
            let already: Bool = lock.withLock {
                prune(now)
                guard var p = pending[id] else { return false }
                // Passed on by another device (or its piece came): now from the member itself too.
                if p.memberId.isEmpty, Self.sameHost(p.host, host), p.username == username {
                    p = Pending(id: p.id, memberId: member, member: name, agent: p.agent, host: p.host, username: p.username,
                                at: p.at, theirs: p.theirs, pieceId: p.pieceId, pieceSent: p.pieceSent, mark: p.mark ?? mark)
                    pending[id] = p
                }
                guard p.memberId == member else { return true }
                if let session { holders[id, default: []].insert(session) }
                ids.append(id)
                return true
            }
            if already { continue }
            // Answered while the member was away: the answer again, on this session.
            let again: (Peer, JSON)? = lock.withLock {
                guard finished[id] != nil, let session, let a = answers[id], a.member.isEmpty || a.member == member,
                      a.ask.map({ Self.sameHost($0.host, host) && $0.username == username }) ?? true,
                      Self.stillGood(a.msg, now: now), let peer = ownerSessions[session]?.peer else { return nil }
                answers[id] = (member, a.ask, a.msg)
                return (peer, a.msg)
            }
            if let again { again.0.send(again.1); continue }
            let ok: Bool = lock.withLock {
                if finished[id] != nil { return false }
                if pending.values.contains(where: { $0.memberId == member && $0.host == host && $0.username == username }) { return false }
                if (taken[member]?.count ?? 0) >= Self.perHour { return false }
                taken[member, default: []].append(now)
                pending[id] = Pending(id: id, memberId: member, member: name, agent: agent, host: host,
                                      username: username, at: now, mark: mark)
                if let session { holders[id, default: []].insert(session) }
                return true
            }
            if ok {
                ids.append(id); new = true
                fresh.append((id, host, username))
                // Every other device of the owner's shows it too, now or when it next connects.
                var fwd: JSON = ["t": "code_ask_fwd", "id": id, "host": host, "username": username, "member": name,
                                 "left": Int(Self.lifetime)]
                if let agent { fwd["agent"] = agent }
                if let mark { fwd["mark"] = mark }
                pieces.broadcastAsk(fwd, id: id)
                lock.withLock { dialHook }?()
            }
        }
        if new {
            later(Self.lifetime + 0.5) { [weak self] in self?.changed() }
            changed()
        }
        // A bot changing these passwords with the owner's leave: its code goes at once.
        if let auto = lock.withLock({ autoAnswer }) {
            for f in fresh { if let t = auto(member, f.host, f.username) { giveCode(f.id, totp: t, now: now) } }
        }
        return ids
    }

    /// `code_ask` or `code_ask_end` on member session `session`. False: not
    /// one of these messages.
    @discardableResult
    func ownerReceived(_ m: JSON, session: UUID, member: String, name: String,
                       allowed: (_ host: String, _ username: String) -> Bool) -> Bool {
        switch m.t {
        case "code_ask":
            take([m], member: member, name: name, session: session, allowed: allowed)
        case "code_ask_end":
            guard let id = m["id"] as? String else { return true }
            let p: Pending? = lock.withLock {
                guard let p = pending[id], p.memberId == member else { return nil }
                return drop(id)
            }
            if let p {
                settle(p)
                // Answered on another device, or given up: it leaves the vault's other devices too.
                pieces.broadcastDone(["t": "code_ask_done", "id": id], id: id)
                changed()
            }
        default:
            return false
        }
        return true
    }

    /// A code answer still in its period (a decline always is).
    private static func stillGood(_ m: JSON, now: Date) -> Bool {
        guard m.t == "code_give" else { return true }
        return ((m["until"] as? NSNumber)?.doubleValue ?? 0) > now.timeIntervalSince1970
    }

    /// Under `lock`: ask `id`'s answer `msg`, sent when its member asks
    /// again, or asks here for the first time (`p` nil: the ask never came).
    private func keepAnswer(_ id: String, _ p: Pending?, _ msg: JSON) {
        // The first answer stands: `code_ask_done` comes again on each new session.
        // And which login a code is for is not known here without the ask: only a decline is kept then.
        if p == nil, answers[id] != nil || msg.t == "code_give" { return }
        answers[id] = (p?.memberId ?? "", p, msg)
    }

    /// Under `lock`: the ask leaves this device.
    private func drop(_ id: String) -> Pending? {
        let p = pending.removeValue(forKey: id)
        holders[id] = nil
        finished[id] = Date()
        return p
    }

    /// A piece that came for an ask is used or set aside: acknowledged.
    private func settle(_ p: Pending) {
        if let pid = p.pieceId { pieces.settled(pid) }
    }

    private func holderPeers(_ id: String) -> [Peer] {
        lock.withLock { (holders[id] ?? []).compactMap { ownerSessions[$0]?.peer }.filter { $0.isOpen() } }
    }

    /// What Send code gives for `t` now: the current code, the end of its
    /// period, and always the next period's code, so the member (or its
    /// agent) picks the one that will still be good when it is typed in.
    static func answer(_ t: Totp, now: Date = Date()) -> JSON? {
        let secs = UInt64(max(0, now.timeIntervalSince1970))
        guard !t.isPiece, !t.secret.isEmpty, let c = try? totpCode(totp: t, unixSeconds: secs) else { return nil }
        let until = secs + UInt64(c.secondsRemaining)
        var j: JSON = ["code": c.code, "until": Int(until), "period": Int(t.period)]
        if let n = try? totpCode(totp: t, unixSeconds: until) { j["next"] = n.code }
        return j
    }

    /// What Send code gave: the current code, the next, and the seconds the
    /// current one had left (the owner's sheet shows them).
    struct Given: Equatable, Sendable {
        let code: String
        let next: String?
        let left: Int
    }

    /// Send code with the whole code `t` (an unlocked device's, one kept on
    /// one device, or two pieces joined): `code_give` to the member on the
    /// session holding the ask, `code_ask_done` to the vault's own devices,
    /// and `code_given` in the activity log. False: the ask is gone, or no code.
    @discardableResult func give(_ id: String, totp t: Totp, now: Date = Date()) -> Bool {
        giveCode(id, totp: t, now: now) != nil
    }

    /// `give`, returning what was sent (nil: nothing went).
    @discardableResult func giveCode(_ id: String, totp t: Totp, now: Date = Date()) -> Given? {
        guard let a = Self.answer(t, now: now) else { return nil }
        let p: Pending? = lock.withLock { prune(now); return pending[id] }
        guard let p else { return nil }
        let to = holderPeers(id)
        var give = a
        give["t"] = "code_give"
        give["id"] = id
        for s in to { s.send(give) }
        lock.withLock { keepAnswer(id, p, give) }
        var done = a
        done["t"] = "code_ask_done"
        done["id"] = id
        pieces.broadcastDone(done, id: id)
        _ = lock.withLock { drop(id) }
        settle(p)
        lock.withLock { recorder }?(p.host, p.member, p.mark)
        changed()
        guard let code = a["code"] as? String, let until = a["until"] as? Int else { return nil }
        return Given(code: code, next: a["next"] as? String, left: max(0, until - Int(now.timeIntervalSince1970)))
    }

    /// A locked device's Send code: its own piece goes to the vault's other
    /// devices with the ask. False: no session took it (or the ask is gone).
    @discardableResult func sendPiece(_ id: String, piece: Totp) -> Bool {
        guard let p = lock.withLock({ pending[id] }) else { return false }
        let sent = pieces.send(piece, host: p.host, username: p.username,
                               ask: CodePieces.AskRef(id: id, member: p.member, agent: p.agent))
        lock.withLock { pending[id]?.pieceSent = true }
        // The devices with no session now are dialed: the ask waits only `lifetime`.
        lock.withLock { dialHook }?()
        changed()
        return sent
    }

    /// Decline: `code_declined` to the member, `code_ask_done` with
    /// `"declined":true` to the vault's own devices.
    func decline(_ id: String) {
        let p: Pending? = lock.withLock { pending[id] }
        guard let p else { return }
        for s in holderPeers(id) { s.send(["t": "code_declined", "id": id]) }
        lock.withLock { keepAnswer(id, p, ["t": "code_declined", "id": id]) }
        pieces.broadcastDone(["t": "code_ask_done", "id": id, "declined": true], id: id)
        _ = lock.withLock { drop(id) }
        settle(p)
        changed()
    }

    /// Another device of the vault sent its piece for a member's ask: it
    /// waits here as "Send <member> the 2FA code?" (joined with the same ask
    /// from the member, if it came here too).
    private func pieceArrived(_ piece: CodePieces.Piece, _ ref: CodePieces.AskRef) {
        let now = Date()
        let ok: Bool = lock.withLock {
            prune(now)
            if finished[ref.id] != nil { return false }
            if var p = pending[ref.id] {
                guard Self.sameHost(p.host, piece.host), p.username == piece.username else { return false }
                p.theirs = piece.totp
                p.pieceId = piece.wireId
                if p.mark == nil { p.mark = piece.mark }
                pending[ref.id] = p
                return true
            }
            pending[ref.id] = Pending(id: ref.id, memberId: "", member: ref.member, agent: ref.agent, host: piece.host,
                                      username: piece.username, at: now, theirs: piece.totp, pieceId: piece.wireId,
                                      mark: piece.mark)
            return true
        }
        guard ok else {
            if let pid = piece.wireId { pieces.settled(pid) }
            return
        }
        later(Self.lifetime + 0.5) { [weak self] in self?.changed() }
        changed()
    }

    /// `code_ask_fwd` from another device of the vault: the member's ask
    /// waits here too ("<member> asks for the 2FA code"), for the time it has
    /// left; Send code here answers it through that device.
    private func forwardArrived(_ m: JSON, now: Date = Date()) {
        guard let id = m["id"] as? String, (1...64).contains(id.count),
              let host = Self.host(m["host"]),
              let username = m["username"] as? String, username.count <= 512,
              let name = DeviceNames.clean(m["member"] as? String) else { return }
        let left = min(Self.lifetime, max(0, (m["left"] as? NSNumber)?.doubleValue ?? 0))
        // Of the vault the passing device named (`CodePieces.handle` puts the session's there when it names none).
        let mark = (m["mark"] as? String).flatMap { $0.isEmpty || $0.count > 64 ? nil : $0 }
        guard left > 1, lock.withLock({ forwardedAllowed })?(host, username, mark) == true else { return }
        let agent = DeviceNames.clean(m["agent"] as? String)
        let ok: Bool = lock.withLock {
            prune(now)
            if finished[id] != nil || pending[id] != nil { return false }
            pending[id] = Pending(id: id, memberId: "", member: name, agent: agent, host: host, username: username,
                                  at: now.addingTimeInterval(left - Self.lifetime), mark: mark)
            return true
        }
        guard ok else { return }
        later(left + 0.5) { [weak self] in self?.changed() }
        changed()
    }

    /// `code_ask_done` from another device of the vault: the member gets the
    /// code (or the decline) from here if this device holds its session for
    /// the ask, and the ask leaves.
    private func doneArrived(_ m: JSON) {
        guard let id = m["id"] as? String else { return }
        let to = holderPeers(id)
        var answer: JSON?
        if m["declined"] as? Bool == true {
            answer = ["t": "code_declined", "id": id]
        } else if let code = m["code"] as? String, Self.isCode(code), let until = m["until"] as? NSNumber {
            var give: JSON = ["t": "code_give", "id": id, "code": code, "until": until.intValue]
            if let next = m["next"] as? String, Self.isCode(next) { give["next"] = next }
            if let period = m["period"] as? NSNumber { give["period"] = period.intValue }
            answer = give
        }
        if let answer { for s in to { s.send(answer) } }
        let p: Pending? = lock.withLock {
            let p = drop(id)
            if let answer { keepAnswer(id, p, answer) }
            return p
        }
        if let p { settle(p) }
        changed()
    }
}
