// Password health (docs/APP-UI.md "Password health"): the core's analysis
// through the bindings, the breach check with an injected fetch (never the
// network), and the app's model: nothing while locked, nothing sent unless
// switched on, quiet failures, everything gone at lock.
import CryptoKit
import Foundation
import Network

enum HealthTest {
    /// A fetch that answers from a table and records what it was asked.
    final class FakeRange: @unchecked Sendable {
        private let lock = NSLock()
        private var asked: [String] = []
        var replies: [String: String] = [:]
        var failing: Set<String> = []
        var calls: [String] { lock.lock(); defer { lock.unlock() }; return asked }
        func reset() { lock.lock(); asked = []; lock.unlock() }
        var fetch: BreachCheck.Fetch {
            { [self] prefix in
                lock.withLock { asked.append(prefix) }
                if failing.contains(prefix) { throw URLError(.notConnectedToInternet) }
                return replies[prefix] ?? "0000000000000000000000000000000000A:0\r\n"
            }
        }
    }

    static func login(_ host: String, _ password: String, updated: UInt64, code: Totp? = nil) -> Entry {
        var e = EntryList.new(site: host, username: "me", password: password, now: updated)
        e.totp = code
        return e
    }

    @MainActor
    static func run() async throws {
        print("-- password health")
        let now = UInt64(Date().timeIntervalSince1970)
        let day: UInt64 = 86_400
        let strong = try generatePassword(style: defaultPasswordStyle())
        let code = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "code.example", account: "me")
        let reusedA = login("a.example", "hT8@qL2!zR5w", updated: now)
        let reusedB = login("b.example", "hT8@qL2!zR5w", updated: now - 400 * day)
        let weak = login("weak.example", "Summer2024!", updated: now - 10 * day)
        let fine = login("fine.example", strong, updated: now, code: code)
        let note = EntryList.new(site: "", username: "", password: "", notes: "a note", now: now)
        let codeAlone = login("otp.example", "", updated: now, code: code)
        let entries = [reusedA, reusedB, weak, fine, note, codeAlone]

        let r = passwordHealth(entries: entries, now: now, ranges: [:])
        check(r.checked == 4, "health looks at logins only: not a note or a code saved alone (\(r.checked))")
        check(Set(r.logins.map(\.id)) == [reusedA.id, reusedB.id, weak.id], "a generated password with a code has nothing wrong")
        check(r.reused == 2 && r.logins.first { $0.id == reusedA.id }?.reused == 2, "reused: the same password on two logins")
        let w = r.logins.first { $0.id == weak.id }
        check(r.weak == 1 && w?.weak?.contains("guessing it takes") == true, "weak: Summer2024! (\(w?.weak ?? "-"))")
        check(r.old == 1 && r.logins.first { $0.id == reusedB.id }?.old == true, "old: unchanged for over \(healthOldAfterDays()) days")
        check(r.noTotp == 3 && r.atRisk == 3, "no one-time code: 3; a missing code alone is not counted at risk")
        check(changePasswordUrl(host: "login.bank.com") == "https://login.bank.com/" && changePasswordUrl(host: "") == nil
              && changePasswordUrl(host: "evil.com/x") == nil, "Change password on site opens https://<host>/ only")

        // The breach check: five hex characters out, suffixes matched here.
        // SHA-1("Summer2024!") starts with the prefix the core names.
        let prefixes = breachPrefixes(entries: entries)
        check(prefixes.count == 3 && prefixes.allSatisfy(BreachCheck.isPrefix), "one five-hex prefix per distinct password")
        let fake = FakeRange()
        let weakPrefix = breachPrefixes(entries: [weak])[0]
        let full = Insecure.SHA1.hash(data: Data(weak.password.utf8)).map { String(format: "%02X", $0) }.joined()
        fake.replies[weakPrefix] = "0018A45C4D1DEF81644B54AB7F969B88D65:0\r\n\(full.dropFirst(5)):1234\r\n"
        let strongPrefix = breachPrefixes(entries: [fine])[0]
        fake.failing = [strongPrefix]
        let got = await BreachCheck.ranges(prefixes + ["NOTHEX", "5BAA61"], fetch: fake.fetch)
        check(Set(fake.calls) == Set(prefixes), "only the five-character prefixes are asked for, each once (\(fake.calls))")
        check(got[strongPrefix] == nil && got.count == 2, "a failed fetch is left out quietly")
        let r2 = passwordHealth(entries: entries, now: now, ranges: got)
        check(r2.breached == 1 && r2.logins.first { $0.id == weak.id }?.breaches == 1234, "breached: the suffix found in its range")

        try await replies()

        // The app's model.
        let defaults = UserDefaults(suiteName: "vulti-harness-health-\(UUID().uuidString)")!
        fake.reset()
        let model = HealthModel(fetch: fake.fetch, defaults: defaults)
        check(!model.breachCheck, "the breach check is off by default")
        model.update(entries, unlocked: true)
        await model.settle()
        check(model.report.atRisk == 3 && fake.calls.isEmpty, "unlocked with the check off: health shows, nothing is sent")
        check(model.reuseGroups.map { Set($0.map(\.id)) } == [[reusedA.id, reusedB.id]]
              && model.sharesWith(reusedA.id).map(\.id) == [reusedB.id] && model.sharesWith(weak.id).isEmpty,
              "reused: one group per shared password, and each login names the others")
        check(model.health(of: weak.id)?.weak != nil && model.health(of: fine.id) == nil, "a login's health by its id")
        // Two passwords that only look the same are two, each with its own logins.
        let alike = [("a", "p\u{E9}8@qL2!zR5w"), ("b", "p\u{E9}8@qL2!zR5w"), ("c", "pe\u{301}8@qL2!zR5w"), ("d", "pe\u{301}8@qL2!zR5w")]
            .map { login("\($0.0).example", $0.1, updated: now) }
        model.update(alike, unlocked: true)
        check(model.reuseGroups.map(\.count) == [2, 2], "reused: passwords that only look the same are not one (\(model.reuseGroups.map(\.count)))")
        model.update([], unlocked: false)
        check(model.reuseGroups.isEmpty && model.sharesWith(reusedA.id).isEmpty, "locked: no groups")
        model.breachCheck = true
        model.update(entries, unlocked: false)
        await model.settle()
        check(fake.calls.isEmpty && model.report.checked == 0, "locked: nothing is analysed and nothing is sent, even with the check on")
        model.update(entries, unlocked: true)
        await model.settle()
        check(Set(fake.calls) == Set(prefixes) && model.report.breached == 1, "switched on and unlocked: each prefix is asked for once")
        check(model.health(of: weak.id)?.breaches == 1234, "the detail's flag: seen 1234 times")
        fake.reset()
        fake.failing = []
        model.update(entries + [login("new.example", "x7#Kp9!vQ2$m", updated: now)], unlocked: true)
        await model.settle()
        check(fake.calls.count == 2, "a change asks only for what is new, and again for what failed (\(fake.calls.count))")
        check(defaults.bool(forKey: HealthModel.breachKey), "the switch is a device setting")
        model.update([], unlocked: false)
        check(model.ranges.isEmpty && model.report.logins.isEmpty, "at lock the replies and the report are gone")
        model.breachCheck = false
        check(model.ranges.isEmpty, "switched off: nothing kept")
    }

    /// The real request, to a server on this computer (never the network):
    /// what it says, and which replies are refused.
    static func replies() async throws {
        let asked = Box<[String]>()
        asked.value = []
        let server = try NWListener(using: .tcp, on: .any)
        let max = BreachCheck.maxReply
        let ready = OneShot<Void>()
        server.stateUpdateHandler = { if case .ready = $0 { ready.resolve(()) } }
        server.newConnectionHandler = { c in
            c.start(queue: .global())
            c.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { d, _, _, _ in
                let head = String(decoding: d ?? Data(), as: UTF8.self)
                asked.value = (asked.value ?? []) + [head]
                func answer(_ status: String, _ extra: String, _ n: Int) {
                    c.send(content: Data("HTTP/1.1 \(status)\r\n\(extra)Connection: close\r\n\r\n".utf8) + Data(repeating: 65, count: n),
                           contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in })
                }
                switch head.split(separator: " ").dropFirst().first ?? "" {
                case "/full": answer("200 OK", "Content-Length: \(max)\r\n", max)
                case "/said": answer("200 OK", "Content-Length: \(max + 1)\r\n", max + 1)
                // No length said: it ends when the connection does.
                case "/long": answer("200 OK", "", max + 1)
                case "/away": answer("302 Found", "Location: http://localhost:\(server.port!.rawValue)/full\r\nContent-Length: 0\r\n", 0)
                default: answer("503 Busy", "Content-Length: 0\r\n", 0)
                }
            }
        }
        server.start(queue: .global())
        defer { server.cancel() }
        try await ready.wait()
        func get(_ path: String) async -> Int? {
            try? await BreachCheck.get(URL(string: "http://127.0.0.1:\(server.port!.rawValue)/\(path)")!).utf8.count
        }
        let full = await get("full")
        check(full == max, "breach check: a reply of 1 MiB is read (\(full ?? -1))")
        check(asked.value?.first?.lowercased().contains("add-padding: true") == true, "breach check: asks for a padded reply")
        for path in ["said", "long", "busy"] {
            let n = await get(path)
            check(n == nil, "breach check: refused: \(path) (\(n ?? -1))")
        }
        asked.value = []
        let away = await get("away")
        check(away == nil && asked.value?.count == 1, "breach check: a redirect is not followed (\(asked.value?.count ?? 0) requests)")
        check(!BreachCheck.isPrefix("ＡＢＣＤＥ"), "breach check: a prefix is plain hex")
    }
}
