// The agent's password rotation (docs/SPEC.md 6.22): access only as the user
// allows it, no password ever in what the agent gets, the new password held
// as a pending save from the start, one fill per arm and only on the
// login's site, commit and abort, expiry and lock. Then the MCP protocol,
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
        let weak = EntryList.new(site: "weak.example", username: "me", password: "Summer2024!", totp: code, now: now - 400 * day)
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
        await agent.filled(r.id, AgentFillReport(username: true, current: true, new: 0, code: true))
        let st = try await agent.status(r.id)
        check(st.state == .filled && st.report?.username == true && st.json["filled"] != nil, "status says what was filled")
        check(await failure { _ = try await agent.start(loginId: weak.id, style: style) }?.contains("commit or abort") == true,
              "no new password over one a form may already have taken")

        // An arm runs out after two minutes.
        _ = try await agent.arm(r.id, form: "change")
        w.now = w.now.addingTimeInterval(AgentRotations.armSeconds + 1)
        check(await agent.fill(host: "weak.example") == nil, "an arm runs out")
        check(try await agent.status(r.id).state == .started, "and the rotation is back to started")
        _ = try await agent.arm(r.id, form: "change")
        check(await agent.fill(host: "weak.example")?.code == nil, "a change form gets no code")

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

        // An open rotation survives the agent: it stays a pending save.
        let left = try await agent.start(loginId: weak.id, style: style)
        await agent.end()
        let leftPending = await session.contents.pending.contains { $0.record == left.record }
        let endedGrant = await agent.grant
        check(leftPending && endedGrant == nil, "end: open rotations stay pending saves for the user")

        // Time and lock end access.
        _ = try await agent.requestAccess(reason: "again")
        w.now = w.now.addingTimeInterval(31 * 60)
        let ranOut = await failure { _ = try await agent.logins() }
        let expiredGrant = await agent.grant
        check(ranOut?.contains("time ran out") == true && expiredGrant == nil, "access ends at its time")
        _ = try await agent.requestAccess(reason: "again")
        w.session = nil
        check(await failure { _ = try await agent.logins() } == AgentRotations.lockedText, "and at lock")
        check(await failure { _ = try await agent.requestAccess(reason: "x") } == AgentRotations.lockedText, "no asking while locked")
        w.session = session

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
        check(tools?.count == 12 && tools?.allSatisfy { $0["inputSchema"] != nil } == true, "mcp: twelve tools, each with a schema")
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
        check(remote.contains("curl -fsSL https://github.com/vultisig/vulti/releases/latest/download/vulti-agent-linux-x64.tar.gz | tar xz")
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
                                   check: PeerCheck(executable: helper, identifier: "com.vulti.mcp", teamId: signingTeam(of: helper))) {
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
    }
}
