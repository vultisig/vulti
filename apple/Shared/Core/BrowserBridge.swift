// Mac: the browser extension's native-messaging requests, relayed by the
// bundled helper (vulti-native-host) over a Unix domain socket. Frames on
// the socket are the same as Chrome's: a 4-byte length in native byte
// order, then UTF-8 JSON, at most 1 MiB. Requests and replies are those
// of crates/vulti-host (docs/SPEC.md 8.4):
//   {"type":"status"}                                  -> {"ok":true}
//     two vaults on the device (docs/APP-PROTOCOL.md "Homes"): "homes":[{"home":N,"colour":C,"mark":M,"active":Bool}],
//     the active one first. Everything here is the ACTIVE vault's only (the one in front in the app):
//     every row of "credentials", "logins" and "cards" carries "mark":M, the mark of the vault that
//     served it, and nothing else about vaults; `used`, `code-ask`, `edit` and `add-code` echo it as
//     "mark":M, and when it is not the active vault's the answer is {"ok":false,"error":"gone"} and
//     nothing is done. `save` names no vault: it goes to the active one, settled when the request arrives
//   {"type":"front","mark":M}                          -> a fresh `status`
//     makes that vault the active one. Only while no vault is open: {"ok":false,"error":"open"} then.
//     No vault with that mark here: {"ok":false,"error":"gone"}
//   {"type":"query","host":H}                          -> {"ok":true,"credentials":[{username,password,totp?,recent?,codeElsewhere?,ownerCode?}]}
//     totp: {"code","remaining","next"?,"period"?}, the current one-time code and its seconds,
//     and the code after it with how long each lasts
//     left; the secret itself never leaves the app
//     codeElsewhere: true when the code needs two devices (its piece goes on at `used`)
//     ownerCode: true for a member's shared login whose code the owner keeps (see code-ask)
//     recent: true for a login in Recent; those come first
//   {"type":"find","query":Q}                          -> {"ok":true,"logins":[{site,username,password,shared?}]}
//     the popup's search field: the locked home's Get for anything typed
//     ("github", "bank.com"), one user check. Logins only, never codes; the
//     popup shows them with Copy and never fills them into the page
//   {"type":"save","host":H,"username":U,"password":P} -> {"ok":true,"locked":Bool}
//     optional "url": the page it was saved on, for the form's Login page
//   {"type":"generate","style":{words,digits,special,max}?} -> {"ok":true,"password":P,"style":{words,digits,special}}
//     a new password in the style the app's generator keeps (no user check:
//     nothing of the vault goes out)
//   {"type":"used","host":H,"username":U,"on"?:P}      -> {"ok":true,"codeId"?:I,"added"?:true}
//     on: the page's host when the login (found by search) is saved for
//     another site H: P joins its alternate sites (SPEC.md 6.32), "added".
//     A query's credential carries "site" when H is one of its alternate sites
//     codeId: the login's code needs two devices and was asked of the
//     vault's other devices (Send code there); code-ask-status with I tells
//     a login the extension got and filled: noted for Recent, as a Copy
//     from a locked Get is (docs/APP-UI.md "Locked home")
//   {"type":"edit","host":H,"username":U,"new_username":N,"password":P}
//                                                      -> {"ok":true,"locked":Bool}
//     the login on H named U gets N and P (notes and code kept), after one
//     user check; unlocked it changes, locked it is a locked Edit.
//     Optional "new_host":S moves the login to site S (unlocked only; the
//     reply then carries "site":S, so the extension knows it was taken)
//   {"type":"add-code","host":H,"username":U,"images":["<b64 PNG>",...],"text":T}
//                                                      -> {"ok":true,"locked":Bool,"username":U}
//     Save 2FA code: the page's QR codes as pictures (or `text`, a setup
//     key or otpauth:// link typed in); the first setup code read goes on
//     H's login (U, or the only one) after one user check, like an edit.
//     Unlocked the app opens the login; locked it is a locked Edit.
//     {"ok":false,"error":"no-code"} when none reads;
//     {"ok":false,"error":"pick","usernames":[...]} when H has several and U is empty
//   {"type":"cards","host":H}                          -> {"ok":true,"cards":[{title,holder,number,expiry,cvv}]}
//     Fill a card (SPEC.md 6.24): the open vault's cards after one user
//     check ("Fill a card on H"); never the PIN. Locked: {"ok":false,"error":"locked"}
//   {"type":"agent-fill","host":H}                     -> {"ok":true,"fill":{rotation,form,username,current,new,code?}|null}
//     only while an agent rotation is armed for H's site (AgentRotation.swift);
//     the helper does not start the app for it
//   {"type":"agent-filled","rotation":R,"filled":{username,current_password,new_password_fields,code,reason?,after_submit?:{left_form,error_shown,asks_code}}}
//                                                      -> {"ok":true}
//   {"type":"code-ask","host":H,"username":U}          -> {"ok":true,"id":I}
//     a member asks the owner's devices for the code of a login the last
//     query gave with ownerCode (SPEC.md 6.30); {"ok":false,"error"} otherwise
//   {"type":"code-ask-status","id":I}                  -> {"ok":true,"state":"asking"|"given"|"declined"|"ended","code"?,"remaining"?,"next"?}
//     code and its whole seconds left once given, while it lasts; ended:
//     no answer in 2 minutes, or the code ran out. The helper does not start the app for it
//   errors                                             -> {"ok":false,"error":"..."}
#if os(macOS)
import CoreImage
import Darwin
import Foundation
import Security

/// What `used` did beside noting the login for Recent.
struct UsedReply: Sendable {
    /// The id of the code's piece sent with the ask to send the code back.
    var codeId: String?
    /// The row was of a vault that is not the active one: nothing was done.
    var gone = false
    /// The page's site joined the login's alternate sites.
    var addedSite = false
}

/// The popup's Generate options (APP-UI.md, the popup's Generate): the
/// number of words, Numbers and Special character are the forms' kept
/// options, changed for them too; `max` is the longest the site allows,
/// for that one password.
struct BrowserGenStyle: Sendable, Equatable {
    var words: Int?
    var digits: Bool?
    var special: Bool?
    var max: Int?
}

/// A generated password and the options it was made with.
struct BrowserGenerated: Sendable, Equatable {
    let password: String
    let words: Int
    let digits: Bool
    let special: Bool
}

/// The rows of an answer with the mark of the vault that served them: the
/// active one (docs/APP-PROTOCOL.md "Homes", "Outside the app"). nil: not said.
struct Served<T: Sendable>: Sendable {
    let rows: [T]
    var mark: String?

    init(_ rows: [T], mark: String? = nil) {
        self.rows = rows
        self.mark = mark
    }

    /// Each row's JSON with `"mark"`, when there is one.
    func json(_ make: (T) -> JSON) -> [JSON] {
        rows.map { var out = make($0); if let mark { out["mark"] = mark }; return out }
    }
}

/// One of the device's vaults, for `status`.
struct BrowserVault: Sendable, Equatable {
    let home: Int
    let colour: String
    let mark: String
    let active: Bool

    var json: JSON { ["home": home, "colour": colour, "mark": mark, "active": active] }
}

/// What a request does about the vault a row is of: the mark the row
/// carried, echoed. The active vault when it names none or names that one;
/// nil (the answer is "gone") when it names any other.
enum ActiveVault {
    static let gone = BrowserFailure("gone")
    /// `front` while something holds the home in front.
    static let busy = BrowserFailure("busy")

    static func resolve(_ homes: Homes, echo mark: String?) -> Home? {
        let h = homes.front
        return serves(h.mark, echo: mark) ? h : nil
    }

    /// The vault with mark `active` serves a request that echoes `mark`.
    static func serves(_ active: String?, echo mark: String?) -> Bool {
        guard let mark, !mark.isEmpty else { return true }
        return mark == active
    }
}

/// What the app does for each request.
protocol BrowserActions: Sendable {
    /// The device's vaults, the active one first: for `status`. Empty with one.
    func homes() async -> [BrowserVault]
    /// `front`: the vault with `mark` becomes the active one. nil: done.
    /// "open" while a vault is open; "gone" when no vault here has that mark.
    func front(mark: String) async -> BrowserFailure?
    /// `query`, `find` and `cards` in the active vault, with its mark.
    func queryActive(host: String) async -> Result<Served<Credential>, BrowserFailure>
    func findActive(query: String) async -> Result<Served<FoundLogin>, BrowserFailure>
    func cardsActive(host: String) async -> Result<Served<BrowserCard>, BrowserFailure>
    /// The requests about a row: `mark` is the one the row carried (nil:
    /// none). Not the active vault's: "gone", and nothing is done.
    func used(host: String, username: String, on: String?, mark: String?) async -> UsedReply
    func edit(host: String, before: String, username: String, password: String, site: String?, mark: String?) async -> Result<Bool, BrowserFailure>
    func addCode(_ code: Totp, host: String, username: String, mark: String?) async -> Result<AddedCode, BrowserFailure>
    func codeAsk(host: String, username: String, mark: String?) async -> Result<String, BrowserFailure>
    /// The Get flow for `host`. Empty when there is no login.
    func query(host: String) async -> Result<[Credential], BrowserFailure>
    /// The popup's search: the locked home's Get for `query`, logins only,
    /// one user check. Empty when none is found.
    func find(query: String) async -> Result<[FoundLogin], BrowserFailure>
    /// The Add flow prefilled; `locked` says it was a locked save.
    /// `url`: the page the browser saved on (empty: not given).
    func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure>
    /// A login the extension got and filled: noted for Recent. The id of
    /// its code's piece when one went to the vault's other devices with the
    /// ask to send the code back (`pieceCodeStatus`); nil otherwise.
    /// `on`: the page it was filled on, when the login is saved for another
    /// site (`host`): that page's site joins its alternate sites (SPEC.md 6.32).
    func used(host: String, username: String, on: String?) async -> UsedReply
    /// A new password, as the forms' Generate makes it. Nil: none.
    /// `style`: the popup's options; nil, or a member left out, is the forms' kept one.
    func generate(style: BrowserGenStyle?) async -> BrowserGenerated?
    /// The login on `host` named `before` gets `username` and `password`,
    /// after one user check; `locked` says it was a locked Edit.
    /// `site`: the login's new site, when the Edit form changed it; nil keeps it.
    func edit(host: String, before: String, username: String, password: String, site: String?) async -> Result<Bool, BrowserFailure>
    /// Save 2FA code: `code` read from the page goes to "Add code to"
    /// (locked: after the next unlock). `locked` says it waits.
    func addCode(_ code: Totp, host: String, username: String) async -> Result<AddedCode, BrowserFailure>
    /// Fill a card: the open vault's cards after one user check. Locked:
    /// a failure ("locked"); no device holds a whole card then.
    func cards(host: String) async -> Result<[BrowserCard], BrowserFailure>
    /// The agent's armed fill for `host`'s site, if any (AgentRotations.fill).
    func agentFill(host: String) async -> AgentFill?
    /// What the extension filled for that rotation.
    func agentFilled(rotation: String, report: AgentFillReport) async
    /// A member's Ask for code (SPEC.md 6.30): the ask's id, or a failure
    /// when `username` on `host` is not a shared login whose code the owner keeps.
    func codeAsk(host: String, username: String) async -> Result<String, BrowserFailure>
    /// What became of that ask. Nil: no such ask.
    func codeAskStatus(id: String) async -> CodeAsks.Status?
    /// The same, for the active vault only: an ask of the other vault's is "gone".
    func codeAskStatusActive(id: String) async -> Result<CodeAsks.Status?, BrowserFailure>
    func locked() async -> Bool?
}

extension BrowserActions {
    func homes() async -> [BrowserVault] { [] }
    func front(mark: String) async -> BrowserFailure? { BrowserFailure("unrecognised request") }
    func queryActive(host: String) async -> Result<Served<Credential>, BrowserFailure> {
        await query(host: host).map { Served($0) }
    }
    func findActive(query: String) async -> Result<Served<FoundLogin>, BrowserFailure> {
        await find(query: query).map { Served($0) }
    }
    func cardsActive(host: String) async -> Result<Served<BrowserCard>, BrowserFailure> {
        await cards(host: host).map { Served($0) }
    }
    func used(host: String, username: String, on: String?, mark: String?) async -> UsedReply {
        await used(host: host, username: username, on: on)
    }
    func edit(host: String, before: String, username: String, password: String, site: String?, mark: String?) async -> Result<Bool, BrowserFailure> {
        await edit(host: host, before: before, username: username, password: password, site: site)
    }
    func addCode(_ code: Totp, host: String, username: String, mark: String?) async -> Result<AddedCode, BrowserFailure> {
        await addCode(code, host: host, username: username)
    }
    func codeAsk(host: String, username: String, mark: String?) async -> Result<String, BrowserFailure> {
        await codeAsk(host: host, username: username)
    }
    func find(query: String) async -> Result<[FoundLogin], BrowserFailure> { .failure(BrowserFailure("unrecognised request")) }
    func addCode(_ code: Totp, host: String, username: String) async -> Result<AddedCode, BrowserFailure> {
        .failure(BrowserFailure("unrecognised request"))
    }
    func used(host: String, username: String, on: String?) async -> UsedReply { UsedReply() }
    func pieceCodeStatus(id: String) async -> CodePieces.BackState? { CodePieces.shared.backState(id) }
    func generate(style: BrowserGenStyle?) async -> BrowserGenerated? { nil }
    func edit(host: String, before: String, username: String, password: String, site: String?) async -> Result<Bool, BrowserFailure> {
        .failure(BrowserFailure("unrecognised request"))
    }
    func cards(host: String) async -> Result<[BrowserCard], BrowserFailure> { .failure(BrowserFailure("locked")) }
    func agentFill(host: String) async -> AgentFill? { nil }
    func agentFilled(rotation: String, report: AgentFillReport) async {}
    func codeAsk(host: String, username: String) async -> Result<String, BrowserFailure> {
        guard CodeAsks.shared.isAskable(host: host, username: username) else {
            return .failure(BrowserFailure("not a login whose code the owner keeps"))
        }
        return .success(CodeAsks.shared.ask(host: host, username: username))
    }
    func codeAskStatus(id: String) async -> CodeAsks.Status? { CodeAsks.shared.status(id) }
    func codeAskStatusActive(id: String) async -> Result<CodeAsks.Status?, BrowserFailure> { .success(await codeAskStatus(id: id)) }
    /// Whether the vault is locked on this device, for `status`; nil: not told.
    func locked() async -> Bool? { nil }
}

/// A card for the extension to fill (SPEC.md 6.24): never its PIN.
struct BrowserCard: Equatable, Sendable {
    let title: String
    let holder: String
    let number: String
    let expiry: String
    let cvv: String

    var json: [String: Any] { ["title": title, "holder": holder, "number": number, "expiry": expiry, "cvv": cvv] }

    /// The live card items of an open vault that have a number.
    static func of(_ entries: [Entry]) -> [BrowserCard] {
        entries.compactMap { e in
            guard !e.deleted, let i = e.item, i.kind == "card" else { return nil }
            let number = (i.fields["number"] ?? "").filter(\.isNumber)
            guard !number.isEmpty else { return nil }
            return BrowserCard(title: Items.title(i), holder: i.fields["cardholder"] ?? "", number: number,
                               expiry: i.fields["expiry"] ?? "", cvv: i.fields["cvv"] ?? "")
        }
    }
}

struct BrowserFailure: Error, Equatable {
    let message: String
    init(_ message: String) { self.message = message }
}

enum BrowserRequests {
    /// Each piece of a code swapped for the vault's whole code of the same
    /// login (its site and username), when this device has the vault open.
    static func wholeCodes(_ found: [Credential], host: String, entries: [Entry]) -> [Credential] {
        let site = Sites.lookupHost(host) ?? host
        return found.map { c in
            guard let t = c.totp, t.isPiece, !t.fixed else { return c }
            let own = c.home.isEmpty ? site : c.home
            let whole = entries.first {
                $0.isLive && $0.username == c.username && Sites.lookupHost($0.host) == own
            }?.totp
            guard let whole, !whole.isPiece, !whole.secret.isEmpty else { return c }
            var out = c
            out.totp = whole
            return out
        }
    }

    /// One login for the extension: with its current one-time code, if it has one.
    /// A login the popup's search found: its site, username and password; never a code.
    static func found(_ f: FoundLogin) -> JSON {
        var out: JSON = ["site": f.site, "username": f.username, "password": f.password]
        if f.shared { out["shared"] = true }
        return out
    }

    /// A code for the extension: `{"code","remaining"}`, and the code after
    /// it too with how long each lasts (not a card's CVV): the popup shows it
    /// when this one runs out, with no second check.
    static func codeNow(_ totp: Totp, _ code: TotpCode, now: Date) -> JSON {
        var t: JSON = ["code": code.code, "remaining": Int(code.secondsRemaining)]
        let then = UInt64(now.timeIntervalSince1970) + UInt64(code.secondsRemaining)
        if !totp.fixed, let next = try? totpCode(totp: totp, unixSeconds: then), next.code != code.code {
            t["next"] = next.code
            t["period"] = Int(totp.period)
        }
        return t
    }

    static func credential(_ c: Credential, now: Date = Date()) -> JSON {
        var out: JSON = ["username": c.username, "password": c.password]
        if c.recent { out["recent"] = true }
        // The page's site is one of this login's alternate sites: the site it is saved for.
        if !c.home.isEmpty { out["site"] = c.home }
        if let totp = c.totp, totp.isOwnerMarker {
            // A member's shared login: the owner keeps its code (Ask for code, SPEC.md 6.30).
            out["ownerCode"] = true
        } else if let totp = c.totp, totp.isPiece {
            // Needs two devices (SPEC.md 6.23): the Get sent this piece on;
            // the popup says the code is ready on the other device.
            out["codeElsewhere"] = true
        } else if let totp = c.totp, let code = try? totpCode(totp: totp, unixSeconds: UInt64(now.timeIntervalSince1970)) {
            out["totp"] = Self.codeNow(totp, code, now: now)
        }
        return out
    }

    /// `code-ask-status`'s answer.
    static func status(_ st: CodeAsks.Status) -> JSON {
        var out: JSON = ["ok": true]
        switch st.state {
        case .asking: out["state"] = "asking"
        case .given:
            out["state"] = "given"
            if let c = st.code { out["code"] = c }
            if let r = st.remaining { out["remaining"] = r }
            if let n = st.next { out["next"] = n }
        case .declined: out["state"] = "declined"
        case .noAnswer, .expired: out["state"] = "ended"
        }
        return out
    }

    /// `status`'s answer; `front`'s too, once done.
    static func status(_ actions: BrowserActions) async -> JSON {
        // "locked": the popup, open while the vault unlocks, sees it and carries on.
        var out: JSON = ["ok": true]
        if let locked = await actions.locked() { out["locked"] = locked }
        // Two vaults on this device: each with its colour and mark, the active one first.
        let homes = await actions.homes()
        if homes.count > 1 { out["homes"] = homes.map(\.json) }
        return out
    }

    /// `fromBrowser`: the helper that carries this request was started by a
    /// browser (`PeerCheck.startedByBrowser`). An agent's fill is answered
    /// only then: it is the one request that returns passwords with no user
    /// check, and any program can start the helper and speak through it.
    static func handle(_ req: JSON, _ actions: BrowserActions, fromBrowser: Bool = false) async -> JSON {
        func fail(_ s: String) -> JSON { ["ok": false, "error": s] }
        // The mark the row carried (`used`, `code-ask`, `edit`, `add-code`): the vault that served it.
        let mark = (req["mark"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        // (`front` was first written with "t"; the extension sends both.)
        let type = (req["type"] as? String) ?? (req["t"] as? String)
        // With two vaults a request about a row that names no vault is no vault's:
        // a row always carried its mark. With one, an older extension's has none.
        if let type, ["used", "code-ask", "edit", "add-code"].contains(type), mark == nil, await actions.homes().count > 1 {
            return fail(ActiveVault.gone.message)
        }
        switch type {
        case "status":
            return await status(actions)
        case "front":
            guard let mark else { return fail(ActiveVault.gone.message) }
            if let e = await actions.front(mark: mark) { return fail(e.message) }
            return await status(actions)
        case "query":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            switch await actions.queryActive(host: host) {
            case .success(let creds):
                return ["ok": true, "credentials": creds.json { Self.credential($0) }]
            case .failure(let e):
                return fail(e.message)
            }
        case "find":
            guard let query = (req["query"] as? String)?.trimmingCharacters(in: .whitespaces), !query.isEmpty else {
                return fail("missing query")
            }
            switch await actions.findActive(query: query) {
            case .success(let found): return ["ok": true, "logins": found.json { Self.found($0) }]
            case .failure(let e): return fail(e.message)
            }
        case "save":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            guard let password = req["password"] as? String, !password.isEmpty else { return fail("empty password") }
            let username = req["username"] as? String ?? ""
            switch await actions.save(host: host, username: username, password: password, url: req["url"] as? String ?? "") {
            case .success(let locked): return ["ok": true, "locked": locked]
            case .failure(let e): return fail(e.message)
            }
        case "edit":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            guard let password = req["password"] as? String, !password.isEmpty else { return fail("empty password") }
            let before = req["username"] as? String ?? ""
            let username = req["new_username"] as? String ?? before
            let site = (req["new_host"] as? String).map { $0.trimmingCharacters(in: .whitespaces) }.flatMap { $0.isEmpty ? nil : $0 }
            switch await actions.edit(host: host, before: before, username: username, password: password, site: site, mark: mark) {
            case .success(let locked):
                var out: JSON = ["ok": true, "locked": locked]
                if let site { out["site"] = Sites.clean(site) }
                return out
            case .failure(let e): return fail(e.message)
            }
        case "add-code":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            let images = ((req["images"] as? [Any]) ?? []).prefix(8).compactMap { ($0 as? String).flatMap { Data(base64Encoded: $0) } }
            guard let code = SetupCode.find(images: images, text: req["text"] as? String ?? "", host: host) else {
                return fail("no-code")
            }
            switch await actions.addCode(code, host: host, username: req["username"] as? String ?? "", mark: mark) {
            case .success(.saved(let username, let locked)):
                var out: JSON = ["ok": true, "locked": locked, "username": username]
                // Saved in the open vault: its code now, for the popup to show (the
                // page's setup asks for one). The extension sent the setup itself.
                let now = Date()
                if !locked, let c = try? totpCode(totp: code, unixSeconds: UInt64(now.timeIntervalSince1970)) {
                    out["totp"] = codeNow(code, c, now: now)
                }
                return out
            case .success(.pick(let usernames)): return ["ok": false, "error": "pick", "usernames": usernames]
            case .failure(let e): return fail(e.message)
            }
        case "cards":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            switch await actions.cardsActive(host: host) {
            case .success(let cards): return ["ok": true, "cards": cards.json { $0.json }]
            case .failure(let e): return fail(e.message)
            }
        case "generate":
            let o = req["style"] as? JSON
            let style = o.map { BrowserGenStyle(words: $0["words"] as? Int, digits: $0["digits"] as? Bool, special: $0["special"] as? Bool, max: $0["max"] as? Int) }
            guard let g = await actions.generate(style: style) else { return fail("unrecognised request") }
            return ["ok": true, "password": g.password, "style": ["words": g.words, "digits": g.digits, "special": g.special] as JSON]
        case "used":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            // "codeId": the code was asked of the vault's other devices; code-ask-status tells when it comes.
            let on = (req["on"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let r = await actions.used(host: host, username: req["username"] as? String ?? "", on: on, mark: mark)
            if r.gone { return fail(ActiveVault.gone.message) }
            var out: JSON = ["ok": true]
            if let id = r.codeId { out["codeId"] = id }
            // "added": the page's site is now one of the login's alternate sites (at the next unlock, when locked).
            if r.addedSite { out["added"] = true }
            return out
        case "code-ask":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            guard let username = req["username"] as? String else { return fail("missing username") }
            switch await actions.codeAsk(host: host, username: username, mark: mark) {
            case .success(let id): return ["ok": true, "id": id]
            case .failure(let e): return fail(e.message)
            }
        case "code-ask-status":
            guard let id = req["id"] as? String, !id.isEmpty else { return fail("missing id") }
            switch await actions.codeAskStatusActive(id: id) {
            case .failure(let e): return fail(e.message)
            case .success(let st?): return Self.status(st)
            case .success(nil): break
            }
            // This device's own ask: the code of a login whose code needs two devices (SPEC.md 6.23).
            guard let own = await actions.pieceCodeStatus(id: id) else { return fail("unknown ask") }
            var out: JSON = ["ok": true]
            switch own {
            case .asking: out["state"] = "asking"
            case .given(let code, let remaining, let next):
                out["state"] = "given"; out["code"] = code; out["remaining"] = remaining
                if let next { out["next"] = next }
            case .declined: out["state"] = "declined"
            case .ended: out["state"] = "ended"
            }
            return out
        case "agent-fill":
            guard let host = req["host"] as? String, !host.isEmpty else { return fail("missing host") }
            // Not asked of the rotation at all: asking disarms it.
            guard fromBrowser else {
                Log.net("browser: agent fill asked by a helper no browser started")
                return ["ok": true, "fill": NSNull()]
            }
            let fill = await actions.agentFill(host: host)
            return ["ok": true, "fill": fill?.json ?? NSNull()]
        case "agent-filled":
            guard let rotation = req["rotation"] as? String else { return fail("missing rotation") }
            let f = req["filled"] as? JSON ?? [:]
            let report = AgentFillReport(username: f["username"] as? Bool ?? false,
                                         current: f["current_password"] as? Bool ?? false,
                                         new: (f["new_password_fields"] as? NSNumber)?.intValue ?? 0,
                                         code: f["code"] as? Bool ?? false,
                                         reason: (f["reason"] as? String).flatMap { AgentFillReport.reasons.contains($0) ? $0 : nil },
                                         after: (f["after_submit"] as? JSON).map {
                                             AgentAfterSubmit(leftForm: $0["left_form"] as? Bool ?? false, errorShown: $0["error_shown"] as? Bool ?? false,
                                                              asksCode: $0["asks_code"] as? Bool ?? false)
                                         })
            await actions.agentFilled(rotation: rotation, report: report)
            return ["ok": true]
        default:
            return fail("unrecognised request")
        }
    }
}

/// Save 2FA code: a site's two-factor setup, from pictures of its QR code
/// or from its setup key typed in.
enum SetupCode {
    /// `text` when given (an otpauth:// link, or a base32 setup key, named
    /// after `host`), else the first QR in `images` holding an otpauth://
    /// link. Nil: none.
    static func find(images: [Data], text: String, host: String) -> Totp? {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if !t.isEmpty { return parse(t, host: host) }
        for image in images {
            for s in qrTexts(image) where s.lowercased().hasPrefix("otpauth://") {
                if let code = try? parseOtpauth(uri: s) { return code }
            }
        }
        return nil
    }

    static func parse(_ t: String, host: String) -> Totp? {
        if t.lowercased().hasPrefix("otpauth://") { return try? parseOtpauth(uri: t) }
        let key = t.filter { !$0.isWhitespace && $0 != "-" }.uppercased()
        guard key.count >= 16, key.count <= 256 else { return nil }
        return try? totpFromSecret(secret: key, issuer: Sites.lookupHost(host) ?? host, account: "")
    }

    /// The text of every QR code in a picture (the system's reader).
    static func qrTexts(_ image: Data) -> [String] {
        guard image.count <= 4 << 20, let ci = CIImage(data: image),
              let reader = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                      options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else { return [] }
        return reader.features(in: ci).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
    }
}

enum NativeFrame {
    static let max = 1 << 20

    static func read(_ fd: Int32) -> Data? {
        guard let header = readExact(fd, 4) else { return nil }
        let n = header.withUnsafeBytes { Int(UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self))) }
        guard n <= max else { return nil }
        return n == 0 ? Data() : readExact(fd, n)
    }

    @discardableResult static func write(_ fd: Int32, _ body: Data) -> Bool {
        guard body.count <= max else { return false }
        var n = UInt32(body.count).littleEndian
        var out = Data(bytes: &n, count: 4)
        out.append(body)
        return writeAll(fd, out)
    }

    static func readExact(_ fd: Int32, _ count: Int) -> Data? {
        var buf = [UInt8](repeating: 0, count: count)
        var got = 0
        while got < count {
            let r = buf.withUnsafeMutableBytes { Darwin.read(fd, $0.baseAddress! + got, count - got) }
            if r > 0 { got += r; continue }
            if r < 0 && errno == EINTR { continue }
            return nil
        }
        return Data(buf)
    }

    static func writeAll(_ fd: Int32, _ data: Data) -> Bool {
        data.withUnsafeBytes { raw -> Bool in
            var sent = 0
            while sent < raw.count {
                let r = Darwin.write(fd, raw.baseAddress! + sent, raw.count - sent)
                if r > 0 { sent += r; continue }
                if r < 0 && errno == EINTR { continue }
                return false
            }
            return true
        }
    }
}

/// Which processes may talk to the app: only the bundled helper, as far as
/// macOS lets us check: the peer's code (found by its audit token) must be
/// validly signed, live at `executable`, and, when the app itself is signed
/// by a team, satisfy "same team, identifier `identifier`".
struct PeerCheck: Sendable {
    let executable: URL
    let identifier: String
    let teamId: String?

    static func forBundledHelper(_ executable: URL, identifier: String) -> PeerCheck {
        PeerCheck(executable: executable, identifier: identifier, teamId: ownTeamId())
    }

    /// Whether the code macOS found at `path` is the helper at `executable`.
    /// A bare program is found at its own path; one inside a bundle (the
    /// Safari extension's .appex) is found at the bundle, whose main
    /// program must then be `executable`.
    static func same(_ path: URL, _ executable: URL) -> Bool {
        let at = { (u: URL) in u.resolvingSymlinksInPath().standardizedFileURL.path }
        if at(path) == at(executable) { return true }
        guard let main = Bundle(url: path)?.executableURL else { return false }
        return at(main) == at(executable)
    }

    func allows(_ fd: Int32) -> Bool {
        var token = audit_token_t()
        var len = socklen_t(MemoryLayout<audit_token_t>.size)
        guard getsockopt(fd, SOL_LOCAL, LOCAL_PEERTOKEN, &token, &len) == 0 else { return false }
        let tokenData = Data(bytes: &token, count: Int(len))
        var code: SecCode?
        guard SecCodeCopyGuestWithAttributes(nil, [kSecGuestAttributeAudit: tokenData] as CFDictionary, [], &code)
                == errSecSuccess, let code else { return false }
        var requirement: SecRequirement?
        if let teamId {
            let text = "anchor apple generic and identifier \"\(identifier)\" and certificate leaf[subject.OU] = \"\(teamId)\""
            guard SecRequirementCreateWithString(text as CFString, [], &requirement) == errSecSuccess else { return false }
        }
        guard SecCodeCheckValidity(code, [], requirement) == errSecSuccess else {
            Log.net("browser: peer fails its code check")
            return false
        }
        var staticCode: SecStaticCode?
        var url: CFURL?
        guard SecCodeCopyStaticCode(code, [], &staticCode) == errSecSuccess, let staticCode,
              SecCodeCopyPath(staticCode, [], &url) == errSecSuccess, let path = url as URL? else { return false }
        let ok = Self.same(path, executable)
        if !ok { Log.net("browser: peer is not the bundled helper (\(path.lastPathComponent))") }
        return ok
    }

    /// The teams that sign the browsers the app registers with
    /// (BrowserService.browsers): Google, Brave and Mozilla.
    static let browserTeams = ["EQHXZ8M8AV", "KL8N8XSYF4", "43AQ936H96"]

    /// Whether the helper on `fd` was started by one of those browsers: its
    /// parent process is validly signed by one of their teams. A browser
    /// starts the helper only for the Vulti extension (the manifest's
    /// allowed origins), so this tells the extension's helper from one that
    /// another program started. A helper whose parent has gone has launchd
    /// for a parent: not a browser.
    func startedByBrowser(_ fd: Int32) -> Bool {
        var token = audit_token_t()
        var len = socklen_t(MemoryLayout<audit_token_t>.size)
        guard getsockopt(fd, SOL_LOCAL, LOCAL_PEERTOKEN, &token, &len) == 0 else { return false }
        var info = proc_bsdinfo()
        let size = Int32(MemoryLayout<proc_bsdinfo>.size)
        // The token's sixth word is the pid (audit_token_to_pid, without linking libbsm).
        guard proc_pidinfo(pid_t(bitPattern: token.val.5), PROC_PIDTBSDINFO, 0, &info, size) == size else { return false }
        let parent = pid_t(info.pbi_ppid)
        guard parent > 1 else { return false }
        var code: SecCode?
        guard SecCodeCopyGuestWithAttributes(nil, [kSecGuestAttributePid: parent] as CFDictionary, [], &code)
                == errSecSuccess, let code else { return false }
        let teams = Self.browserTeams.map { "certificate leaf[subject.OU] = \"\($0)\"" }.joined(separator: " or ")
        var requirement: SecRequirement?
        guard SecRequirementCreateWithString("anchor apple generic and (\(teams))" as CFString, [], &requirement)
                == errSecSuccess else { return false }
        return SecCodeCheckValidity(code, [], requirement) == errSecSuccess
    }

    /// The team that signed this process, nil for an ad-hoc build.
    static func ownTeamId() -> String? {
        var me: SecCode?
        var staticMe: SecStaticCode?
        var info: CFDictionary?
        guard SecCodeCopySelf([], &me) == errSecSuccess, let me,
              SecCodeCopyStaticCode(me, [], &staticMe) == errSecSuccess, let staticMe,
              SecCodeCopySigningInformation(staticMe, SecCSFlags(rawValue: kSecCSSigningInformation), &info) == errSecSuccess,
              let dict = info as? [String: Any] else { return nil }
        return dict[kSecCodeInfoTeamIdentifier as String] as? String
    }
}

/// The app's end of the socket. One thread per connection; each request
/// is answered before the next is read.
final class BrowserBridge: @unchecked Sendable {
    let path: String
    private let check: PeerCheck
    /// One request in, its reply out; nil: answer with an empty frame (an
    /// MCP notification, which has no reply).
    /// The flag: the peer is a helper that a browser started.
    private let handler: @Sendable (JSON, Bool) async -> JSON?
    private let queue = DispatchQueue(label: "vulti.browser")
    private var fd: Int32 = -1
    private var source: DispatchSourceRead?

    init(path: String, check: PeerCheck, actions: BrowserActions) {
        self.path = path
        self.check = check
        self.handler = { await BrowserRequests.handle($0, actions, fromBrowser: $1) }
    }

    /// Any request handler: the agent's socket (AgentMCP).
    init(path: String, check: PeerCheck, handler: @escaping @Sendable (JSON) async -> JSON?) {
        self.path = path
        self.check = check
        self.handler = { req, _ in await handler(req) }
    }

    static func defaultPath() -> String {
        VaultStore.appSupport().appendingPathComponent("browser.sock").path
    }

    func start() throws {
        let dir = (path as NSString).deletingLastPathComponent
        if !dir.isEmpty {
            try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true,
                                                    attributes: [.posixPermissions: 0o700])
        }
        unlink(path)
        let s = socket(AF_UNIX, SOCK_STREAM, 0)
        guard s >= 0 else { throw StorageError(message: "socket: \(errno)") }
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else {
            close(s)
            throw StorageError(message: "socket path too long")
        }
        withUnsafeMutableBytes(of: &addr.sun_path) { raw in
            raw.copyBytes(from: bytes)
            raw[bytes.count] = 0
        }
        let size = socklen_t(MemoryLayout<sockaddr_un>.size)
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(s, $0, size) }
        }
        guard bound == 0 else { close(s); throw StorageError(message: "bind: \(errno)") }
        chmod(path, 0o600)
        guard listen(s, 8) == 0 else { close(s); throw StorageError(message: "listen: \(errno)") }
        fd = s
        let src = DispatchSource.makeReadSource(fileDescriptor: s, queue: queue)
        src.setEventHandler { [weak self] in self?.acceptOne() }
        src.setCancelHandler { close(s) }
        source = src
        src.resume()
        Log.net("browser: listening")
    }

    /// Stops listening and ends the connections open now, as quitting would.
    func stop() {
        source?.cancel()
        source = nil
        fd = -1
        unlink(path)
        clients.shutDownAll()
    }

    private let clients = Clients()

    private func acceptOne() {
        let c = accept(fd, nil, nil)
        guard c >= 0 else { return }
        var one: Int32 = 1
        setsockopt(c, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        guard check.allows(c) else { close(c); return }
        let handler = self.handler
        let fromBrowser = check.startedByBrowser(c)
        let clients = self.clients
        clients.insert(c)
        Thread.detachNewThread {
            defer { clients.remove(c); close(c) }
            while let body = NativeFrame.read(c) {
                let reply: JSON?
                if let req = try? Wire.parse(body) {
                    reply = Self.wait { await handler(req, fromBrowser) }
                } else {
                    reply = ["ok": false, "error": "unrecognised request"]
                }
                let out = try? reply.map { try Wire.json($0) } ?? Data()
                guard let out, NativeFrame.write(c, out) else { return }
            }
        }
    }

    /// Runs async work from a plain thread and waits for it.
    private static func wait(_ body: @escaping @Sendable () async -> JSON?) -> JSON? {
        let sem = DispatchSemaphore(value: 0)
        let box = ReplyBox()
        Task.detached {
            box.value = await body()
            sem.signal()
        }
        sem.wait()
        return box.value
    }
}

private final class ReplyBox: @unchecked Sendable {
    var value: JSON?
}

/// The bridge's open connections, so `stop` can end them.
private final class Clients: @unchecked Sendable {
    private let lock = NSLock()
    private var fds: Set<Int32> = []
    func insert(_ fd: Int32) { lock.lock(); fds.insert(fd); lock.unlock() }
    func remove(_ fd: Int32) { lock.lock(); fds.remove(fd); lock.unlock() }
    func shutDownAll() {
        lock.lock(); let all = fds; lock.unlock()
        for fd in all { shutdown(fd, SHUT_RDWR) }
    }
}
#endif
