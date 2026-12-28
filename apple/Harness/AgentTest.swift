// The agent's password rotation (docs/SPEC.md 6.22): access only as the user
// allows it, no password ever in what the agent gets, the new password held
// as a pending save from the start, one fill per arm and only on the
// login's site, commit and abort, expiry, and a lock that pauses access. Then the MCP protocol,
// and (with --mcp-helper) the real vulti-mcp helper relaying to the app.
import Foundation

enum AgentTest {
    final class World: @unchecked Sendable {
        var session: VaultSession?
        var asks: [AgentAsk] = []
        var answer: AgentChoice?
        var now = Date()
    }

    static func agent(_ w: World) -> AgentRotations {
        AgentRotations(session: { w.session }, approve: { ask in w.asks.append(ask); return w.answer }, clock: { w.now })
    }

    static func failure(_ f: () async throws -> Void) async -> String? {
        do { try await f(); return nil } catch let e as AgentFailure { return e.message } catch { return "\(error)" }
    }

    static func run() async throws {
        print("-- agent password rotation")
        let session = try VaultSession.open(stored: try phone.load("main")!, unlocked: try BackupTest.unlockedAlone(phone), store: nil)
        let day: UInt64 = 86_400
        let now = VaultOps.now()
        let code = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "weak.example", account: "me")
        // With an alternate site: the vendor's account pages are on another domain.
        let weak = EntryList.addingAltSite(EntryList.new(site: "weak.example", username: "me", password: "Summer2024!", totp: code, now: now - 400 * day),
                                           "https://account.weak-id.example/password")!
        let fine = EntryList.new(site: "fine.example", username: "me", password: try generatePassword(style: defaultPasswordStyle()))
        let note = EntryList.new(site: "", username: "", password: "", notes: "a note")
        try await session.saveAll([weak, fine, note])

        let w = World()
        w.session = session
        let agent = agent(w)

        check(await failure { _ = try await agent.logins() }?.contains("vulti_request_access") == true,
              "nothing before the user allows it")
        let refused = await failure { _ = try await agent.requestAccess(reason: "Rotate weak passwords") }
        let ask = w.asks.first
        check(refused == "The user did not allow it." && w.asks.count == 1, "the user is asked, and can say no")
        check(ask?.reason == "Rotate weak passwords" && ask?.logins.contains { $0.id == weak.id } == true
              && ask?.logins.contains { $0.id == fine.id } == true && ask?.logins.contains { $0.id == note.id } == false,
              "the sheet lists logins with a password, not notes")
        check(ask?.suggested.contains(weak.id) == true && ask?.suggested.contains(fine.id) == false,
              "weak, reused and old logins are picked to start with")

        w.answer = AgentChoice(ids: [weak.id], minutes: 30)
        let (allowed, until) = try await agent.requestAccess(reason: "Rotate weak passwords")
        check(allowed.map(\.id) == [weak.id] && until > w.now.addingTimeInterval(29 * 60), "the agent gets what the user picked, for 30 minutes")
        let listed = String(decoding: try Wire.json(["logins": try await agent.logins().map(\.json)]), as: UTF8.self)
        check(!listed.contains("Summer2024!") && !listed.contains("password\"") && listed.contains("\"weak\":true"),
              "the list has no password in it: \(listed.prefix(160))")
        check(await failure { _ = try await agent.start(loginId: fine.id, style: AgentPasswordStyle()) } == "That login is not one the user allowed.",
              "a login the user did not pick is refused")

        // Start: the new password is a pending save at once.
        var style = AgentPasswordStyle(kind: .characters, length: 16, symbols: false)
        var r = try await agent.start(loginId: weak.id, style: style)
        var c = await session.contents
        let pending = c.pending.first { $0.record == r.record }
        check(pending?.matches == [weak.id] && pending?.password == r.new, "start: the new password waits as a pending save for that login")
        check(pending?.agentChange == true, "start: the pending save is flagged as an agent's, on every device")
        check(r.new.count == 16 && r.new.allSatisfy { $0.isLetter || $0.isNumber } && r.new != weak.password,
              "16 characters, no symbols, as asked")
        check(c.entries.first { $0.id == weak.id }?.password == "Summer2024!", "the login keeps its password until commit")

        // Fill: only when armed, once, and only on the login's site.
        check(await agent.fill(host: "weak.example") == nil, "nothing is filled before arm")
        _ = try await agent.arm(r.id, form: "login")
        let evil = await agent.fill(host: "evil.example"), lookalike = await agent.fill(host: "weak.example.evil.com")
        check(evil == nil && lookalike == nil, "another site gets nothing")
        let f = await agent.fill(host: "login.weak.example")
        check(f?.current == "Summer2024!" && f?.new == r.new && f?.username == "me" && f?.form == "login"
              && f?.code?.count == 6, "the login's site gets the username, both passwords and the one-time code")
        check(await agent.fill(host: "weak.example") == nil, "once per arm")
        // A step where no password went in (a field still drawing in, a
        // username-first step) leaves it armed for the next step.
        await agent.filled(r.id, AgentFillReport(username: true, current: false, new: 0, code: false))
        let step = try await agent.status(r.id)
        check(step.state == .armed && step.report?.username == true, "no password in: still armed for the next step")
        check(await agent.fill(host: "weak.example")?.current == "Summer2024!", "the next step gets the fill")
        await agent.filled(r.id, AgentFillReport(username: true, current: true, new: 0, code: true))
        check(await agent.fill(host: "weak.example") == nil, "a password in spends the arm")
        let st = try await agent.status(r.id)
        check(st.state == .filled && st.report?.username == true && st.json["filled"] != nil, "status says what was filled")
        check(await failure { _ = try await agent.start(loginId: weak.id, style: style) }?.contains("commit or abort") == true,
              "no new password over one a form may already have taken")

        // An arm runs out after two minutes.
        _ = try await agent.arm(r.id, form: "change")
        w.now = w.now.addingTimeInterval(AgentRotations.armSeconds + 1)
        check(await agent.fill(host: "weak.example") == nil, "an arm runs out")
        check(try await agent.status(r.id).state == .started, "and the rotation is back to started")
        // A site's longest length: the same style when it fits, fewer words, then plain characters.
        let three = PasswordStyle(words: 3, digits: true, special: true)
        let sixteen = try (0..<40).map { _ in try AgentPasswordStyle.fitted(three, max: 16) }
        check(sixteen.allSatisfy { $0.count <= 16 && $0.count >= 8 }, "a password made for a site's longest length fits it")
        check(try AgentPasswordStyle.fitted(three, max: 8).count == 8, "too short for words: that many characters")
        check(try AgentPasswordStyle.fitted(three, max: nil).count >= 13, "no limit: the style as it is")
        // The login's alternate site is its site too; a site that only looks like it is not.
        _ = try await agent.arm(r.id, form: "change")
        check(await agent.fill(host: "weak-id.example.evil.com") == nil, "a lookalike of the alternate site gets nothing")
        check((try await agent.status(r.id)).json["other_sites_asked"] as? [String] == ["weak-id.example.evil.com"], "the status names the other site that asked while armed")
        // Nothing filled: the reason is kept; after a fill, what the page did once sent.
        if let f = await agent.fill(host: "weak.example") {
            await agent.filled(f.rotation, AgentFillReport(reason: "sign_up_form"))
            check(((try await agent.status(r.id)).json["filled"] as? JSON)?["reason"] as? String == "sign_up_form", "the status says why nothing was filled")
        } else { check(false, "armed for its own site") }
        if let f = await agent.fill(host: "weak.example") {
            // (Only the current password, so the change form still counts as not filled for the checks below.)
            await agent.filled(f.rotation, AgentFillReport(current: true))
            await agent.filled(f.rotation, AgentFillReport(current: true, after: AgentAfterSubmit(leftForm: true)))
            let after = ((try await agent.status(r.id)).json["filled"] as? JSON)?["after_submit"] as? JSON
            check(after?["left_form"] as? Bool == true && after?["error_shown"] as? Bool == false, "the status says what the page did after the form was sent")
        } else { check(false, "armed again after a fill of nothing") }
        _ = try await agent.arm(r.id, form: "change")
        let onAlt = await agent.fill(host: "account.weak-id.example")
        check(onAlt?.current == "Summer2024!" && onAlt?.new == r.new, "the login's alternate site gets the fill")
        _ = try await agent.arm(r.id, form: "change")
        check(await agent.fill(host: "weak.example")?.code == nil, "a change form gets no code")

        // Commit is refused until the change form had the new password.
        let early = await failure { _ = try await agent.commit(r.id) }
        check(early?.hasPrefix("The site's change form was never filled") == true, "commit refused before the change form had the new password")
        await agent.filled(r.id, AgentFillReport(username: false, current: true, new: 2, code: false))
        // A sign-in afterwards (to check the new password) keeps that.
        _ = try await agent.arm(r.id, form: "login")
        _ = await agent.fill(host: "weak.example")
        await agent.filled(r.id, AgentFillReport(username: true, current: true, new: 0, code: false))
        // Commit: the password changes and the old one goes into history.
        r = try await agent.commit(r.id)
        c = await session.contents
        let committed = c.entries.first { $0.id == weak.id }
        check(r.state == .committed && committed?.password == r.new && committed?.totp != nil
              && committed?.passwordHistory.contains { $0.password == "Summer2024!" } == true,
              "commit: the new password, the code kept, the old one in history")
        check(!c.pending.contains { $0.record == r.record }, "and the pending save is gone")
        check(await failure { _ = try await agent.abort(r.id) } == "That rotation is committed.", "a committed rotation stays committed")
        let afterFirst = r.new

        // Starting again before any fill drops the earlier new password; abort keeps the login.
        style = AgentPasswordStyle()
        let a = try await agent.start(loginId: weak.id, style: style)
        let b = try await agent.start(loginId: weak.id, style: style)
        c = await session.contents
        check(!c.pending.contains { $0.record == a.record } && c.pending.contains { $0.record == b.record },
              "starting again replaces a new password no form got")
        _ = try await agent.abort(b.id)
        c = await session.contents
        check(c.entries.first { $0.id == weak.id }?.password == afterFirst && !c.pending.contains { $0.record == b.record },
              "abort: the login keeps its password, the new one is dropped")

        // Settled by the user meanwhile.
        let u = try await agent.start(loginId: weak.id, style: style)
        if let p = await session.contents.pending.first(where: { $0.record == u.record }) {
            try await session.resolve(p, .update(entryId: weak.id))
        }
        check(try await agent.commit(u.id).state == .committed, "commit holds when the user already kept the new password")
        // Kept by the user, then aborted: the agent is told plainly.
        let k = try await agent.start(loginId: weak.id, style: style)
        if let p = await session.contents.pending.first(where: { $0.record == k.record }) {
            try await session.resolve(p, .update(entryId: weak.id))
        }
        let keptAbort = await failure { _ = try await agent.abort(k.id) }
        let keptState = try? await agent.status(k.id).state
        check(keptAbort?.hasPrefix("Not aborted cleanly: the user kept this new password") == true
              && keptState == .aborted, "abort after the user kept it: said plainly, and ended")

        // A new password kept in Vulti that never reached the site: a rotation
        // from the previous one signs in and changes with that.
        c = await session.contents
        let wrongNow = c.entries.first { $0.id == weak.id }?.password
        let previousPw = c.entries.first { $0.id == weak.id }?.passwordHistory.first?.password
        let rep = try await agent.start(loginId: weak.id, style: style, index: 1)
        _ = try await agent.arm(rep.id, form: "login")
        let repLogin = await agent.fill(host: "weak.example")
        check(previousPw != nil && repLogin?.current == previousPw && repLogin?.new == rep.new,
              "password_index 1: the sign-in gets the password before the login's")
        await agent.filled(rep.id, AgentFillReport(username: true, current: true, new: 0, code: false))
        _ = try await agent.arm(rep.id, form: "change")
        let repChange = await agent.fill(host: "weak.example")
        check(repChange?.current == previousPw, "password_index 1: so does the change form's current password")
        // The extension found no box for the new password.
        await agent.filled(rep.id, AgentFillReport(username: false, current: false, new: 0, code: false))
        _ = try await agent.abort(rep.id)
        c = await session.contents
        check(!c.pending.contains { $0.record == rep.record }, "abort before the change form: the new password is dropped")
        check(c.entries.first { $0.id == weak.id }?.password == wrongNow, "password_index 1, aborted: the vault is as it was")
        let rep2 = try await agent.start(loginId: weak.id, style: style, index: 1)
        _ = try await agent.arm(rep2.id, form: "change")
        _ = await agent.fill(host: "weak.example")
        await agent.filled(rep2.id, AgentFillReport(username: false, current: true, new: 2, code: false))
        _ = try await agent.commit(rep2.id)
        c = await session.contents
        check(c.entries.first { $0.id == weak.id }?.password == rep2.new, "password_index 1, committed: the login has the new password")
        check(await failure { _ = try await agent.start(loginId: weak.id, style: style, index: 5) } == "password_index is 0 to 4.", "password_index past 4 is refused")
        // Aborted after the change form had it: kept in Review, flagged.
        let filledAbort = try await agent.start(loginId: weak.id, style: style)
        _ = try await agent.arm(filledAbort.id, form: "change")
        _ = await agent.fill(host: "weak.example")
        await agent.filled(filledAbort.id, AgentFillReport(username: false, current: true, new: 2, code: false))
        let ab = try await agent.abort(filledAbort.id)
        c = await session.contents
        check(ab.state == .aborted && ab.json["kept_for_review"] != nil
              && c.pending.contains { $0.record == filledAbort.record && $0.agentChange }
              && c.entries.first { $0.id == weak.id }?.password == rep2.new,
              "abort after the change form: ended, the new password kept in Review, the login unchanged")
        check(ab.json["new_password"] as? String == "kept in Review for the user", "an abort says what became of the new password")

        // A late report: a new password into a reset page's boxes under a
        // "login" arm still counts, so abort keeps it.
        let reset = try await agent.start(loginId: weak.id, style: style)
        _ = try await agent.arm(reset.id, form: "login")
        _ = await agent.fill(host: "weak.example")
        _ = try await agent.arm(reset.id, form: "login")
        await agent.filled(reset.id, AgentFillReport(username: false, current: false, new: 2, code: false))
        let resetAbort = try await agent.abort(reset.id)
        check(resetAbort.keptForReview, "a new password in any box, reported late: abort keeps it in Review")

        // The agent lists and settles pending saves.
        let agentPending = try await agent.pendingList()
        let mine = agentPending.filter { ($0["agent_change"] as? Bool) == true && ($0["login_id"] as? String) == weak.id }
        check(mine.count == 2 && mine.allSatisfy { ($0["source"] as? String)?.hasPrefix("rotation ") == true && $0["password"] == nil },
              "list_pending: the two kept agent passwords, their rotations, no passwords")
        let keepFlagged = await failure { _ = try await agent.settlePending(filledAbort.record, keep: true, siteTookIt: false) }
        check(keepFlagged?.hasPrefix("An agent's new password: keep it only once") == true, "settle: an agent's password is kept only with site_took_it")
        _ = try await agent.settlePending(reset.record, keep: false, siteTookIt: false)
        _ = try await agent.settlePending(filledAbort.record, keep: true, siteTookIt: true)
        c = await session.contents
        check(c.entries.first { $0.id == weak.id }?.password == filledAbort.new && !c.pending.contains { $0.record == reset.record },
              "settle: kept with site_took_it, the other discarded")
        let open = try await agent.start(loginId: weak.id, style: style)
        let openSettle = await failure { _ = try await agent.settlePending(open.record, keep: false, siteTookIt: false) }
        check(openSettle?.contains("commit or abort the rotation") == true, "settle: an open rotation's is its own to settle")
        _ = try await agent.abort(open.id)

        // A sign-in check: the earlier password or the pending one, nothing to keep.
        let chk = try await agent.checkSignin(loginId: weak.id, index: 1, pending: false)
        let chkFill = await agent.fill(host: "weak.example")
        c = await session.contents
        check(chkFill?.form == "login" && chkFill?.current == c.entries.first { $0.id == weak.id }?.passwordHistory.first?.password
              && chkFill?.new == "", "check_signin: one sign-in fill with the earlier password, no new one")
        await agent.filled(chk.id, AgentFillReport(username: true, current: true, new: 0, code: false))
        let chkDone = try await agent.status(chk.id)
        check(chkDone.state == .done && chkDone.json["kind"] as? String == "sign-in check", "check_signin: done once a password went in")
        await agent.filled(chk.id, AgentFillReport(username: true, current: true, after: AgentAfterSubmit(errorShown: true)))
        check(((try await agent.status(chk.id)).json["filled"] as? JSON)?["after_submit"] as? JSON != nil,
              "check_signin: what the page did after the form was sent is kept")
        check(await failure { _ = try await agent.commit(chk.id) } == "That rotation is done.", "check_signin: nothing to commit")
        check(await failure { _ = try await agent.checkSignin(loginId: weak.id, index: 0, pending: true) } == "This login has no pending new password.",
              "check_signin pending: refused with none")
        let p2 = try await agent.start(loginId: weak.id, style: style)
        check(await failure { _ = try await agent.checkSignin(loginId: weak.id, index: 0, pending: false) }?.contains("A rotation of this login is open") == true,
              "check_signin: refused while a rotation is open")
        _ = try await agent.abort(p2.id)
        // The abort dropped it (never filled): pending none again.
        check(try await agent.pendingList().isEmpty, "list_pending: empty once settled")

        // Secrets out of a login into secret keys, inside the app.
        _ = try await agent.note(loginId: weak.id, add: "seed: alpha beta gamma", replace: nil, was: nil)
        _ = try await agent.note(loginId: weak.id, add: "api key: K-123", replace: nil, was: nil)
        check(await failure { _ = try await agent.moveSecret(loginId: fine.id, type: "Private key", from: "notes", part: nil, title: nil, retire: false) }
              == "That login is not one the user allowed.", "move: only a login the user allowed")
        check(await failure { _ = try await agent.moveSecret(loginId: weak.id, type: "Password", from: "notes", part: nil, title: nil, retire: false) }?
              .hasPrefix("type is one of") == true, "move: a type Vulti knows")
        check(await failure { _ = try await agent.moveSecret(loginId: weak.id, type: "Private key", from: "notes", part: "not there", title: nil, retire: false) }?
              .contains("part is not in") == true, "move: part must be in the field")
        let moved = try await agent.moveSecret(loginId: weak.id, type: "Private key", from: "notes", part: "seed: alpha beta gamma",
                                               title: "Wallet seed (weak.example)", retire: false)
        var c2 = await session.contents
        let seed = c2.entries.first { $0.id == moved["entry_id"] as? String }
        check(seed?.item?.kind == "secret" && seed?.item?.fields["type"] == "Private key" && seed?.item?.title == "Wallet seed (weak.example)"
              && seed?.item?.fields["secret"] == "seed: alpha beta gamma" && moved["secret"] == nil && moved["notes"] == nil,
              "move: a secret key of the type, with the part, and no value in the answer")
        check(c2.entries.first { $0.id == weak.id }?.notes == "api key: K-123", "move: the part leaves the login's notes")
        let rest = try await agent.moveSecret(loginId: weak.id, type: "API key", from: "notes", part: nil, title: nil, retire: false)
        c2 = await session.contents
        let login = c2.entries.first { $0.id == weak.id }
        check(c2.entries.first { $0.id == rest["entry_id"] as? String }?.item?.title == "weak.example · me"
              && login?.notes == "" && login?.retiredAt == 0 && rest["retired"] as? Bool == false && rest["notes_left"] as? Bool == false,
              "move: all of it by default, titled by site and username")
        let addedNote = try await agent.addSecret(type: "Secure note", title: "Thornode API keys", text: "infura: x")
        c2 = await session.contents
        check(c2.entries.first { $0.id == addedNote["entry_id"] as? String }?.item?.kind == "note", "add_secret: a secure note")
        check(await failure { _ = try await agent.addSecret(type: "API key", title: " ", text: "x") } == "It needs a title.", "add_secret: needs a title")

        // A site that moved, a username fixed: old and new back, nothing secret.
        check(await failure { _ = try await agent.setSite(loginId: fine.id, url: "x.com") } == "That login is not one the user allowed.",
              "set_site: only a login the user allowed")
        check(await failure { _ = try await agent.setSite(loginId: weak.id, url: "not a site") }?.hasPrefix("url is not a site") == true,
              "set_site: a site")
        let pwBefore = await session.contents.entries.first { $0.id == weak.id }?.password
        let moved1 = try await agent.setSite(loginId: weak.id, url: "https://login.weak-new.example/signin?x=1")
        var c3 = await session.contents
        let m = c3.entries.first { $0.id == weak.id }
        check(moved1["old"] as? String == "https://weak.example/" && moved1["new"] as? String == "https://login.weak-new.example/signin"
              && m?.host == "login.weak-new.example" && m?.loginUrl == "https://login.weak-new.example/signin" && m?.password == pwBefore,
              "set_site: the new host and login page, old and new as full addresses; the password stays")
        let forum = try await agent.setSite(loginId: weak.id, url: "https://forum.weak-new.example/index.php?action=login&sid=9f8e7d6c5b")
        check(forum["new"] as? String == "https://forum.weak-new.example/index.php?action=login",
              "set_site: a query that names the page stays, a session id does not")
        let named = try await agent.setUsername(loginId: weak.id, username: " me@hotmail.com ")
        c3 = await session.contents
        check(named["old"] as? String == "me" && named["new"] as? String == "me@hotmail.com"
              && c3.entries.first { $0.id == weak.id }?.username == "me@hotmail.com", "set_username: old and new")
        _ = try await agent.setSite(loginId: weak.id, url: "weak.example")
        _ = try await agent.setUsername(loginId: weak.id, username: "me")
        c3 = await session.contents
        check(c3.entries.first { $0.id == weak.id }.map { $0.host == "weak.example" && $0.loginUrl == nil && $0.username == "me" } == true,
              "set_site: just a domain leaves no login page")

        // A setup key in the notes becomes the login's code; a wallet saved
        // as a login becomes a secret key; a password saved as the username
        // leaves it.
        let twofa = EntryList.new(site: "twofa.example", username: "jo", password: "pw-twofa-1", notes: "recovery: ask support\n2FA: JBSW Y3DP EHPK 3PXP")
        let wallet = EntryList.new(site: "wallet.example", username: "", password: "wallet-pass-9", notes: "words in the safe")
        let pwUser = EntryList.new(site: "pwuser.example", username: "Tiger!", password: "pw-user-2")
        try await session.saveAll([twofa, wallet, pwUser])
        w.answer = AgentChoice(ids: [weak.id, twofa.id, wallet.id, pwUser.id], minutes: 30)
        _ = try await agent.requestAccess(reason: "Clean up")
        check(await failure { _ = try await agent.moveSecret(loginId: twofa.id, type: "Code", from: "notes", part: "recovery: ask support", title: nil, retire: false) }?
              .hasPrefix("That is not a 2FA setup key") == true, "move to code: only a setup key")
        check(await failure { _ = try await agent.moveSecret(loginId: weak.id, type: "Code", from: "notes", part: nil, title: nil, retire: false) } != nil,
              "move to code: not over a code the login has")
        let coded = try await agent.moveSecret(loginId: twofa.id, type: "Code", from: "notes", part: "JBSW Y3DP EHPK 3PXP", title: nil, retire: false)
        var c4 = await session.contents
        let t = c4.entries.first { $0.id == twofa.id }
        check(t?.totp != nil && t.map { (try? totpCode(totp: $0.totp!, unixSeconds: 59).code) == (try? totpCode(totp: code, unixSeconds: 59).code) } == true
              && t?.notes == "recovery: ask support\n2FA:" && coded["entry_id"] == nil && t?.retiredAt == 0,
              "move to code: the login fills that code, the key leaves its notes: \(t?.notes ?? "-")")
        let converted = try await agent.convert(loginId: wallet.id, type: "Private key", title: nil)
        c4 = await session.contents
        let key = c4.entries.first { $0.id == converted["entry_id"] as? String }
        check(key?.item?.kind == "secret" && key?.item?.fields["secret"] == "wallet-pass-9" && key?.item?.fields["type"] == "Private key"
              && key?.item?.title == "wallet.example" && key?.notes == "Site: wallet.example\n\nwords in the safe"
              && c4.entries.first { $0.id == wallet.id }?.retiredAt != 0 && converted["secret"] == nil,
              "convert: the password becomes a private key with the site and notes; the login is retired")
        let cleared = try await agent.moveSecret(loginId: pwUser.id, type: "Secure note", from: "username", part: nil, title: nil, retire: false)
        c4 = await session.contents
        let pu = c4.entries.first { $0.id == pwUser.id }
        check(pu?.username == "" && pu?.retiredAt == 0 && pu?.password == "pw-user-2" && cleared["username_cleared"] as? Bool == true
              && c4.entries.first { $0.id == cleared["entry_id"] as? String }?.notes == "Tiger!",
              "move from the username without retire: a secure note, the username cleared")
        // An entry made by mistake is retired by its id; any other is not.
        let undo = try await agent.retireMade(entryId: cleared["entry_id"] as? String ?? "")
        c4 = await session.contents
        check(undo["retired"] as? Bool == true && c4.entries.first { $0.id == cleared["entry_id"] as? String }?.retiredAt != 0,
              "retire entry_id: an entry the agent made is retired")
        check(await failure { _ = try await agent.retireMade(entryId: pwUser.id) }?.hasPrefix("Only an entry you made") == true,
              "retire entry_id: refused for one it did not make")
        w.answer = AgentChoice(ids: [weak.id], minutes: 30)

        // A rotation its agent left with no change form filled: dropped after 15 minutes.
        let abandoned = try await agent.start(loginId: weak.id, style: style)
        w.now = w.now.addingTimeInterval(AgentRotations.abandonSeconds + 1)
        _ = try await agent.logins()
        let abandonedGone = await !session.contents.pending.contains { $0.record == abandoned.record }
        let abandonedState = try? await agent.status(abandoned.id).state
        check(abandonedGone && abandonedState == .aborted,
              "a rotation left 15 minutes with no change form filled is dropped")
        w.answer = AgentChoice(ids: [weak.id, twofa.id], minutes: 30)
        _ = try await agent.requestAccess(reason: "more")
        w.answer = AgentChoice(ids: [weak.id], minutes: 30)

        // End: a rotation with no change form filled is dropped; one whose
        // new password went into a change form stays a pending save.
        let left = try await agent.start(loginId: weak.id, style: style)
        let changed = try await agent.start(loginId: twofa.id, style: style)
        _ = try await agent.arm(changed.id, form: "change")
        _ = await agent.fill(host: "twofa.example")
        await agent.filled(changed.id, AgentFillReport(username: false, current: true, new: 2, code: false))
        await agent.end()
        let pendingNow = await session.contents.pending
        let endedGrant = await agent.grant
        check(!pendingNow.contains { $0.record == left.record } && pendingNow.contains { $0.record == changed.record } && endedGrant == nil,
              "end: an unfilled rotation is dropped, a change-filled one stays a pending save")

        // Access given again without a login: its open change can't be filled or finished.
        w.answer = AgentChoice(ids: [weak.id, twofa.id, fine.id], minutes: 30)
        _ = try await agent.requestAccess(reason: "again")
        let outArmed = try await agent.start(loginId: twofa.id, style: style)
        let outFilled = try await agent.start(loginId: fine.id, style: style)
        let stays = try await agent.start(loginId: weak.id, style: style)
        _ = try await agent.arm(outFilled.id, form: "change")
        _ = await agent.fill(host: "fine.example")
        await agent.filled(outFilled.id, AgentFillReport(username: false, current: true, new: 2, code: false))
        _ = try await agent.arm(outArmed.id, form: "change")
        w.answer = AgentChoice(ids: [weak.id], minutes: 30)
        _ = try await agent.requestAccess(reason: "again")
        check(await agent.fill(host: "twofa.example") == nil, "asked again: a login left out is not filled")
        let outStatus = await failure { _ = try await agent.status(outArmed.id) }
        let outCommit = await failure { _ = try await agent.commit(outFilled.id) }
        let outAbort = await failure { _ = try await agent.abort(outFilled.id) }
        check(outStatus == "No such rotation." && outCommit == outStatus && outAbort == outStatus,
              "asked again: a change of a login left out can't be finished")
        let outPending = await session.contents.pending
        check(!outPending.contains { $0.record == outArmed.record } && outPending.contains { $0.record == outFilled.record },
              "asked again: its new password is dropped, or stays for the user once in a change form")
        _ = try await agent.arm(stays.id, form: "change")
        check(await agent.fill(host: "weak.example")?.new == stays.new, "asked again: a login still allowed goes on")
        _ = try await agent.abort(stays.id)

        // A password a page was given may be on the site before the
        // extension says so: however the change ends, it stays for the user.
        func given(_ id: String, _ host: String) async throws -> AgentRotations.Rotation {
            let r = try await agent.start(loginId: id, style: style)
            _ = try await agent.arm(r.id, form: "change")
            check(await agent.fill(host: host)?.new == r.new, "may be on the site: the page gets it (\(host))")
            return r
        }
        func held(_ r: AgentRotations.Rotation) async -> Bool {
            await session.contents.pending.contains { $0.record == r.record }
        }
        w.answer = AgentChoice(ids: [weak.id, twofa.id, fine.id], minutes: 30)
        _ = try await agent.requestAccess(reason: "again")
        let noWord = try await given(weak.id, "weak.example")
        let noWordEnd = try await agent.abort(noWord.id)
        check(await held(noWord) && noWordEnd.keptForReview, "may be on the site: aborted before the report, it stays")
        let rearmed = try await given(weak.id, "weak.example")
        _ = try await agent.arm(rearmed.id, form: "login")
        let overRearmed = await failure { _ = try await agent.start(loginId: weak.id, style: style) }
        check(await held(rearmed) && overRearmed?.contains("has filled a form") == true,
              "may be on the site: armed again with no report, a new change does not drop it")
        let checking = try await given(twofa.id, "twofa.example")
        await agent.filled(checking.id, AgentFillReport(username: false, current: true, new: 2, code: false))
        _ = try await agent.arm(checking.id, form: "login")
        let overChecking = await failure { _ = try await agent.start(loginId: twofa.id, style: style) }
        check(await held(checking) && overChecking?.contains("has filled a form") == true,
              "may be on the site: while its sign-in is checked, a new change does not drop it")
        let noBox = try await given(fine.id, "fine.example")
        await agent.filled(noBox.id, AgentFillReport(username: false, current: false, new: 0, code: false))
        _ = try await agent.abort(noBox.id)
        check(await !held(noBox), "the extension found no box for it: dropped")
        let leftOut = try await given(fine.id, "fine.example")
        w.answer = AgentChoice(ids: [weak.id, twofa.id], minutes: 30)
        _ = try await agent.requestAccess(reason: "again")
        check(await held(leftOut), "may be on the site: left out before the report, it stays")
        _ = try await agent.abort(rearmed.id)
        let atEnd = try await given(weak.id, "weak.example")
        await agent.end()
        let atEndHeld = await held(atEnd), checkingHeld = await held(checking)
        check(atEndHeld && checkingHeld, "may be on the site: access ended before the report, it stays")
        w.answer = AgentChoice(ids: [weak.id], minutes: 30)

        // Time and lock end access.
        _ = try await agent.requestAccess(reason: "again")
        w.now = w.now.addingTimeInterval(31 * 60)
        let ranOut = await failure { _ = try await agent.logins() }
        let expiredGrant = await agent.grant
        check(ranOut?.contains("time ran out") == true && expiredGrant == nil, "access ends at its time")
        // A lock pauses access; the next unlock of the same vault carries it on.
        _ = try await agent.requestAccess(reason: "again")
        let paused = try await agent.start(loginId: weak.id, style: style)
        w.session = nil
        check(await failure { _ = try await agent.logins() } == AgentRotations.lockedText, "locked: the agent is told so")
        check(await failure { _ = try await agent.requestAccess(reason: "x") } == AgentRotations.lockedText, "no asking while locked")
        let pausedGrant = await agent.grant
        check(pausedGrant != nil, "a lock pauses the grant, not ends it")
        let again = try VaultSession.open(stored: try phone.load("main")!, unlocked: try BackupTest.unlockedAlone(phone), store: nil)
        w.session = again
        // (A new unlock of the stored vault: without the logins saved above,
        // which this test keeps in memory only.)
        let carried = await failure { _ = try await agent.logins() }
        check(carried == nil, "the next unlock of the same vault carries it on")
        check(await failure { _ = try await agent.status(paused.id) } != nil, "a rotation begun before the lock is not carried on")
        w.session = session

        // A relaunch: the grant is kept in the app's keychain and carries on
        // at the next unlock of its vault; End clears it there too.
        let keptStore = MemorySecrets()
        let before = AgentRotations(session: { w.session }, approve: { _ in w.answer }, clock: { w.now }, keep: keptStore)
        _ = try await before.requestAccess(reason: "relaunch")
        w.session = nil
        let relaunched = AgentRotations(session: { w.session }, approve: { _ in nil }, clock: { w.now }, keep: keptStore)
        let keptGrant = await relaunched.grant
        check(keptGrant?.ids == [weak.id] && keptGrant?.session == nil, "a relaunch keeps the grant, waiting for an unlock")
        check(await failure { _ = try await relaunched.logins() } == AgentRotations.lockedText, "relaunched and locked: the agent is told so")
        w.session = session
        check(await failure { _ = try await relaunched.logins() } == nil, "the next unlock after a relaunch carries it on")
        await relaunched.end()
        check(keptStore.get(AgentRotations.keptAccount) == nil, "End clears the kept grant")
        w.now = w.now.addingTimeInterval(8 * 86_400)
        _ = try await before.requestAccess(reason: "old")
        w.now = w.now.addingTimeInterval(2 * 86_400)
        let staleGrant = await AgentRotations(session: { w.session }, approve: { _ in nil }, clock: { w.now }, keep: keptStore).grant
        check(staleGrant == nil, "a kept grant whose time ran out is not taken on")

        // The extension's side of the browser socket.
        struct Forward: BrowserActions {
            let agent: AgentRotations
            func query(host: String) async -> Result<[Credential], BrowserFailure> { .success([]) }
            func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> { .success(true) }
            func agentFill(host: String) async -> AgentFill? { await agent.fill(host: host) }
            func agentFilled(rotation: String, report: AgentFillReport) async { await agent.filled(rotation, report) }
        }
        _ = try await agent.requestAccess(reason: "browser")
        let br = try await agent.start(loginId: weak.id, style: style)
        _ = try await agent.arm(br.id, form: "change")
        let stranger = await BrowserRequests.handle(["type": "agent-fill", "host": "weak.example"], Forward(agent: agent))
        check(stranger["ok"] as? Bool == true && stranger["fill"] is NSNull, "browser: no fill for a helper no browser started")
        check(try await agent.status(br.id).state == .armed, "browser: and the rotation stays armed")
        let none = await BrowserRequests.handle(["type": "agent-fill", "host": "other.example"], Forward(agent: agent), fromBrowser: true)
        check(none["ok"] as? Bool == true && none["fill"] is NSNull, "browser: no fill for another site")
        let got = await BrowserRequests.handle(["type": "agent-fill", "host": "weak.example"], Forward(agent: agent), fromBrowser: true)
        check((got["fill"] as? JSON)?["new"] as? String == br.new, "browser: the armed fill for the site")
        _ = await BrowserRequests.handle(["type": "agent-filled", "rotation": br.id,
                                          "filled": ["current_password": true, "new_password_fields": 2]], Forward(agent: agent))
        check(try await agent.status(br.id).report == AgentFillReport(username: false, current: true, new: 2, code: false),
              "browser: the fill report reaches the rotation")
        _ = try await agent.abort(br.id)

        // MCP.
        func rpc(_ m: JSON) async -> JSON? { await AgentMCP.handle(m, agent) }
        let ini = await rpc(["jsonrpc": "2.0", "id": 1, "method": "initialize",
                             "params": ["protocolVersion": "2025-06-18", "capabilities": [:], "clientInfo": ["name": "t", "version": "1"]]])
        check(((ini?["result"] as? JSON)?["serverInfo"] as? JSON)?["name"] as? String == "vulti", "mcp: initialize")
        check(await rpc(["jsonrpc": "2.0", "method": "notifications/initialized"]) == nil, "mcp: a notification has no reply")
        let tools = ((await rpc(["jsonrpc": "2.0", "id": 2, "method": "tools/list"]))?["result"] as? JSON)?["tools"] as? [JSON]
        check(tools?.count == 20 && tools?.allSatisfy { $0["inputSchema"] != nil } == true, "mcp: twenty tools, each with a schema")
        // SPEC.md 6.28: the site's 2FA path on an allowed login, then in its listing.
        let factor = (await rpc(["jsonrpc": "2.0", "id": "f", "method": "tools/call",
                                 "params": ["name": "vulti_set_second_factor",
                                            "arguments": ["login_id": weak.id, "second_factor": "sms", "second_factor_detail": "+1 555 0100"]]]))?["result"] as? JSON
        check(factor?["isError"] as? Bool == false, "mcp: set_second_factor")
        let withFactor = try await agent.logins().first { $0.id == weak.id }
        check(withFactor?.secondFactor == SecondFactor(method: "sms", detail: "+1 555 0100"), "mcp: the login lists its second factor")
        let pigeon = (await rpc(["jsonrpc": "2.0", "id": "g", "method": "tools/call",
                                  "params": ["name": "vulti_set_second_factor", "arguments": ["login_id": weak.id, "second_factor": "pigeon"]]]))?["result"] as? JSON
        check(pigeon?["isError"] as? Bool == true, "mcp: an unknown second factor is refused")
        let list = (await rpc(["jsonrpc": "2.0", "id": "a", "method": "tools/call",
                               "params": ["name": "vulti_list_logins", "arguments": [:]]]))?["result"] as? JSON
        check(list?["isError"] as? Bool == false && ((list?["structuredContent"] as? JSON)?["logins"] as? [JSON])?.count == 1,
              "mcp: list_logins")
        // SPEC.md 6.29: a label on an allowed login, then the listing by label.
        func call(_ id: Any, _ name: String, _ args: JSON) async -> JSON? {
            (await rpc(["jsonrpc": "2.0", "id": id, "method": "tools/call", "params": ["name": name, "arguments": args]]))?["result"] as? JSON
        }
        func labelCount(_ r: JSON?) -> Int? { ((r?["structuredContent"] as? JSON)?["logins"] as? [JSON])?.count }
        check(labelCount(await call("l0", "vulti_list_logins", ["label": "none"])) == 1, "mcp: an unlabelled login lists under none")
        check(await call("l1", "vulti_set_label", ["login_id": weak.id, "label": "finance"])?["isError"] as? Bool == false, "mcp: set_label")
        let finance = labelCount(await call("l2", "vulti_list_logins", ["label": "finance"]))
        let unlabelled = labelCount(await call("l3", "vulti_list_logins", ["label": "none"]))
        check(finance == 1 && unlabelled == 0, "mcp: list_logins by label")
        check(await session.contents.entries.first { $0.id == weak.id }?.label == "finance", "mcp: the label is saved")
        check(await call("l4", "vulti_set_label", ["login_id": weak.id, "label": String(repeating: "p", count: 25)])?["isError"] as? Bool == true,
              "mcp: a label over 24 characters is refused")
        let ownSet = await call("l5", "vulti_set_label", ["login_id": weak.id, "label": "  Pet   care "])?["isError"] as? Bool == false
        let ownListed = labelCount(await call("l6", "vulti_list_logins", ["label": "pet care"])) == 1
        let ownSaved = await session.contents.entries.first { $0.id == weak.id }?.label
        check(ownSet && ownListed && ownSaved == "Pet care", "mcp: a label of the user's own, spaces tidied, listed whatever its case")
        let homeSet = await call("l7", "vulti_set_label", ["login_id": weak.id, "label": "Home"])?["isError"] as? Bool == false
        let homeSaved = await session.contents.entries.first { $0.id == weak.id }?.label
        check(homeSet && homeSaved == "home", "mcp: a built-in label by its name is saved as its key")
        _ = await call("l8", "vulti_set_label", ["login_id": weak.id, "label": "finance"])
        // Notes (SPEC.md 6.22): read in the listing, a line added under them; replace only with the notes read.
        let notesBefore = await session.contents.entries.first { $0.id == weak.id }?.notes ?? ""
        let listing = await call("n0", "vulti_list_logins", [:])
        let rows = ((listing?["structuredContent"] as? JSON)?["logins"] as? [JSON]) ?? []
        let row: JSON? = rows.first(where: { ($0["login_id"] as? String) == weak.id })
        let listedNotes = row?["notes"] as? String
        check(listedNotes == notesBefore, "mcp: the listing shows the notes")
        let added = await call("n1", "vulti_note", ["login_id": weak.id, "add": "2FA by\ntext"])?["isError"] as? Bool == false
        let noted = await session.contents.entries.first { $0.id == weak.id }
        check(added && noted?.notes == withNoteLine(notes: notesBefore, line: "2FA by text"), "mcp: a note line is added under the notes")
        let blind = await call("n2", "vulti_note", ["login_id": weak.id, "replace": "new"])?["isError"] as? Bool == true
        let stale = await call("n3", "vulti_note", ["login_id": weak.id, "replace": "new", "was": notesBefore])?["isError"] as? Bool == true
        check(blind && stale, "mcp: replace needs the notes as they are")
        let replaced = await call("n4", "vulti_note", ["login_id": weak.id, "replace": notesBefore, "was": noted?.notes ?? ""])?["isError"] as? Bool == false
        let back = await session.contents.entries.first { $0.id == weak.id }?.notes
        check(replaced && back == notesBefore, "mcp: replace with the notes read")
        let started = (await rpc(["jsonrpc": "2.0", "id": 3, "method": "tools/call",
                                  "params": ["name": "vulti_start_rotation",
                                             "arguments": ["login_id": weak.id, "kind": "characters", "length": 20]]]))?["result"] as? JSON
        let rid = (started?["structuredContent"] as? JSON)?["rotation_id"] as? String
        let text = ((started?["content"] as? [JSON])?.first?["text"] as? String) ?? ""
        check(rid != nil && !text.contains("Summer2024!") && !text.contains(afterFirst), "mcp: start_rotation, and no password in the result")
        let bad = (await rpc(["jsonrpc": "2.0", "id": 4, "method": "tools/call",
                              "params": ["name": "vulti_commit_rotation", "arguments": ["rotation_id": "nope"]]]))?["result"] as? JSON
        check(bad?["isError"] as? Bool == true, "mcp: a tool's failure is a tool error")
        let unknown = await rpc(["jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": ["name": "vulti_get_password"]])
        check((unknown?["error"] as? JSON)?["code"] as? Int == -32602, "mcp: there is no tool to read a password")
        // SPEC.md 6.28: a login no longer used is retired, not deleted; not while its rotation is open.
        func retire(_ id: Any) async -> JSON? {
            (await rpc(["jsonrpc": "2.0", "id": id, "method": "tools/call",
                        "params": ["name": "vulti_retire", "arguments": ["login_id": weak.id]]]))?["result"] as? JSON
        }
        check(await retire("r0")?["isError"] as? Bool == true, "mcp: retire waits for an open rotation")
        if let rid { _ = try await agent.abort(rid) }
        check(await retire("r1")?["isError"] as? Bool == false, "mcp: retire")
        check(try await agent.logins().contains { $0.id == weak.id } == false, "mcp: a retired login leaves the listing")
        let kept = await session.contents.entries.first { $0.id == weak.id }
        check(kept != nil && kept?.retiredAt != 0 && kept?.deleted == false, "mcp: retired, not deleted")
        await agent.end()
    }

    /// The Mac's Password health page: reused and weak in total, and the time to change them.
    /// A big vault: request_access and list_logins give counts and one page, worst first.
    static func listing() throws {
        print("-- agent: counts and the worst logins first, a page at a time")
        var logins: [AgentLogin] = []
        for i in 0..<130 {
            logins.append(AgentLogin(id: "id\(i)", site: i % 2 == 0 ? "s\(i).example" : "github\(i).com", username: "me",
                                     ageDays: i, weak: i % 3 == 0, reused: i % 5 == 0, old: i % 7 == 0, changeUrl: nil))
        }
        let first = try AgentMCP.listing(logins, [:])
        let counts = first["counts"] as? [String: Int]
        check(counts == ["allowed": 130, "weak": 44, "reused": 26, "old": 19,
                         "fine": logins.filter { $0.problems == 0 }.count], "counts of every allowed login (\(counts ?? [:]))")
        let page = (first["logins"] as? [JSON]) ?? []
        check(page.count == AgentMCP.page && first["next_offset"] as? Int == AgentMCP.page && first["matching"] as? Int == 130,
              "one page of \(AgentMCP.page), and where the next starts")
        // i = 105 is weak, reused and old, the oldest such; 0 too, but younger.
        check(page.first?["login_id"] as? String == "id105" && page.dropFirst().first?["login_id"] as? String == "id0",
              "worst first: all three problems, the oldest password first")
        let problems = page.map { l in ["weak", "reused", "old"].filter { l[$0] as? Bool == true }.count }
        check(problems == problems.sorted(by: >), "never fewer problems before more")
        let last = try AgentMCP.listing(logins, ["offset": 100, "limit": 50])
        check((last["logins"] as? [JSON])?.count == 30 && last["next_offset"] == nil, "the last page has no next_offset")
        let weakGit = try AgentMCP.listing(logins, ["site": "GitHub", "problem": "weak"])
        check(weakGit["matching"] as? Int == logins.filter { $0.site.hasPrefix("github") && $0.weak }.count
              && ((weakGit["logins"] as? [JSON]) ?? []).allSatisfy { ($0["site"] as? String)?.hasPrefix("github") == true && $0["weak"] as? Bool == true },
              "filter by site and problem")
        check((try? AgentMCP.listing(logins, ["problem": "bad"])) == nil, "an unknown problem is refused")
        check(((try AgentMCP.listing(logins + logins + logins, ["limit": 5000]))["logins"] as? [JSON])?.count == AgentMCP.maxPage, "at most \(AgentMCP.maxPage)")
    }

    static func plan() throws {
        print("-- password health: what to change, and how long")
        let now = VaultOps.now()
        let strong = try generatePassword(style: defaultPasswordStyle())
        let entries = [
            EntryList.new(site: "a.example", username: "me", password: "hT8@qL2!zR5w", now: now),
            EntryList.new(site: "b.example", username: "me", password: "hT8@qL2!zR5w", now: now),
            EntryList.new(site: "c.example", username: "me", password: "hT8@qL2!zR5w", now: now),
            EntryList.new(site: "d.example", username: "me", password: "Summer2024!", now: now),
            EntryList.new(site: "e.example", username: "me", password: "Summer2024!", now: now),
            EntryList.new(site: "f.example", username: "me", password: "password1", now: now),
            EntryList.new(site: "g.example", username: "me", password: strong, now: now),
        ]
        let r = passwordHealth(entries: entries, now: now, ranges: [:])
        let p = HealthPlan(r, passwords: Dictionary(uniqueKeysWithValues: entries.map { ($0.id, $0.password) }))
        check(p.reusedLogins == 5 && p.reusedPasswords == 2, "reused: 5 logins share 2 passwords (\(p.reusedLogins), \(p.reusedPasswords))")
        check(p.weak == 3 && p.toChange == 6, "weak: 3; to change: 6, a reused weak login counted once (\(p.weak), \(p.toChange))")
        check(p.byHand == "24 minutes" && p.withAgent == "12 minutes", "time: \(p.byHand) by hand, \(p.withAgent) with an agent")
        check(HealthPlan.duration(1) == "1 minute" && HealthPlan.duration(60) == "1 hour"
              && HealthPlan.duration(125) == "2 hours 5 min", "durations read naturally")
        let helper = "/Applications/Vulti.app/Contents/MacOS/vulti-mcp"
        check(AgentMCP.Setup.claudeCode.snippet(helper: helper) == "claude mcp add --scope user vulti -- \(helper)"
              && AgentMCP.Setup.claudeCode.snippet(helper: "/My Apps/vulti-mcp") == "claude mcp add --scope user vulti -- '/My Apps/vulti-mcp'",
              "setup: Claude Code's command, quoted when the path has a space")
        check(AgentMCP.Setup.codex.snippet(helper: helper) == "[mcp_servers.vulti]\ncommand = \"\(helper)\"", "setup: Codex's config.toml")
        let remote = AgentMCP.Setup.remote.prompt(helper: helper)
        check(remote.contains("curl -fsSLO https://github.com/vultisig/vulti/releases/latest/download/vulti-agent-linux-x64.tar.gz\n")
              && remote.contains("releases/latest/download/SHA256SUMS | sha256sum --check --ignore-missing && tar xzf vulti-agent-linux-x64.tar.gz\n")
              && remote.contains("vulti-agent-linux-arm64.tar.gz") && remote.contains("join 'CODE'")
              && remote.contains(#""args":["mcp"]"#) && !remote.contains(helper),
              "setup: a remote bot installs vulti-agent from the release, joins with the share code, runs its mcp")
        for s in AgentMCP.Setup.allCases where !s.isRemote {
            let p = s.prompt(helper: helper)
            check(p.hasPrefix("Install Vulti's MCP server, then change my weak and reused passwords.") && p.contains(s.snippet(helper: helper))
                  && p.contains("Vulti extension"), "setup: \(s.name)'s prompt installs, then asks for the change")
        }
        let json = try Wire.parse(Data(AgentMCP.Setup.json.snippet(helper: helper).utf8))
        check(((json["mcpServers"] as? JSON)?["vulti"] as? JSON)?["command"] as? String == helper, "setup: the mcpServers JSON most tools take")
        let none = HealthPlan(passwordHealth(entries: [entries[6]], now: now, ranges: [:]), passwords: [:])
        check(none.toChange == 0 && none.reusedLogins == 0 && none.weak == 0, "a strong unique password: nothing to change")
    }

    /// The real vulti-mcp helper: lines in, lines out, through a bridge served here.
    static func relay(helper path: String, dir: URL) async throws {
        print("-- agent MCP through \(URL(fileURLWithPath: path).lastPathComponent)")
        let helper = URL(fileURLWithPath: path)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        FileManager.default.changeCurrentDirectoryPath(dir.path)
        let socket = "a.sock"
        let w = World()
        let agent = agent(w)
        let bridge = BrowserBridge(path: socket,
                                   check: PeerCheck(executable: helper, identifier: "org.vulti.mcp", teamId: signingTeam(of: helper))) {
            await AgentMCP.handle($0, agent)
        }
        try bridge.start()
        defer { bridge.stop() }
        let p = Process()
        p.executableURL = helper
        p.environment = ["VULTI_AGENT_SOCKET": socket, "HOME": NSHomeDirectory()]
        p.currentDirectoryURL = dir
        let inPipe = Pipe(), outPipe = Pipe()
        p.standardInput = inPipe
        p.standardOutput = outPipe
        try p.run()
        let lines = [
            #"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"#,
            #"{"jsonrpc":"2.0","method":"notifications/initialized"}"#,
            #"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#,
            #"{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"vulti_list_logins","arguments":{}}}"#,
        ]
        inPipe.fileHandleForWriting.write(Data((lines.joined(separator: "\n") + "\n").utf8))
        try inPipe.fileHandleForWriting.close()
        let out = outPipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        let replies = String(decoding: out, as: UTF8.self).split(separator: "\n").compactMap { try? Wire.parse(Data($0.utf8)) }
        check(replies.map { "\($0["id"] ?? "-")" } == ["1", "2", "3"], "helper: one line per request, none for the notification")
        check(((replies.last?["result"] as? JSON)?["content"] as? [JSON])?.first?["text"] as? String
              == "No access yet: call vulti_request_access first.", "helper: tool calls reach the app")

        // The app relaunches (maybe updated, with new tools): the helper's
        // next connection tells the client to read the tool list again.
        let q = Process()
        q.executableURL = helper
        q.environment = ["VULTI_AGENT_SOCKET": socket, "HOME": NSHomeDirectory()]
        q.currentDirectoryURL = dir
        let qIn = Pipe(), qOut = Pipe()
        q.standardInput = qIn
        q.standardOutput = qOut
        try q.run()
        let box = ReplyText()
        qOut.fileHandleForReading.readabilityHandler = { h in box.add(String(decoding: h.availableData, as: UTF8.self)) }
        func send(_ line: String, wait lines: Int) {
            qIn.fileHandleForWriting.write(Data((line + "\n").utf8))
            let deadline = Date().addingTimeInterval(10)
            while box.text.filter({ $0 == "\n" }).count < lines && Date() < deadline { usleep(20_000) }
        }
        send(lines[0], wait: 1)
        bridge.stop()
        let again = BrowserBridge(path: socket,
                                  check: PeerCheck(executable: helper, identifier: "org.vulti.mcp", teamId: signingTeam(of: helper))) {
            await AgentMCP.handle($0, agent)
        }
        try again.start()
        defer { again.stop() }
        send(#"{"jsonrpc":"2.0","id":4,"method":"tools/list"}"#, wait: 2)
        send(#"{"jsonrpc":"2.0","id":5,"method":"tools/list"}"#, wait: 4)
        try qIn.fileHandleForWriting.close()
        q.waitUntilExit()
        qOut.fileHandleForReading.readabilityHandler = nil
        let seen = box.text.split(separator: "\n").compactMap { try? Wire.parse(Data($0.utf8)) }
        let marks = seen.map { ($0["id"].map { "\($0)" }) ?? ($0["method"] as? String ?? "-") }
        check(marks == ["1", "4", "5", "notifications/tools/list_changed"] && seen[1]["error"] != nil,
              "helper: after the app relaunches, the next reply comes with tools/list_changed (\(marks))")
    }
}

/// Text a helper wrote, gathered off its pipe.
private final class ReplyText: @unchecked Sendable {
    private let lock = NSLock()
    private var all = ""
    func add(_ s: String) { lock.lock(); all += s; lock.unlock() }
    var text: String { lock.lock(); defer { lock.unlock() }; return all }
}
