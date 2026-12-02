// Password import (a CSV, and credential exchange from Passwords > Export to
// app), the login page, and the logins CSV export.
import AuthenticationServices
import Foundation

enum ImportTest {
    static func run(_ second: SetupHost.Result) async throws {
        print("-- password import")
        let csv = "\u{FEFF}Title,URL,Username,Password,Notes,OTPAuth\r\n"
            + "Bank,https://www.Bank.example/login,alice,\"p,w\"\"1\",\"line one\nline two\",\r\n"
            + "Mail,https://mail.example,bob,  spaced  ,,otpauth://totp/Mail:bob?secret=GEZDGNBVGY3TQOJQ\r\n"
            + "Wi-Fi at home,,,hunter2,,\r\n"
            + "Dup,https://mail.example/inbox,BOB,  spaced  ,,\r\n"
            + ",,,,,\r\n"
            + "Known,https://hidden.example,h,hidden-pw,,\r\n"
        let rows = PasswordImport.parseCSV(csv)
        check(rows.count == 7 && rows[1][3] == "p,w\"1" && rows[1][4] == "line one\nline two",
              "CSV: quoted commas, quotes and line breaks")
        let existing = [EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw")]
        let plan = try PasswordImport.plan(Data(csv.utf8), existing: existing, now: 1000)
        check(plan.entries.map(\.host) == ["bank.example", "mail.example", ""] && plan.duplicates == 1 && plan.repeated == 1 && plan.unusable == 1,
              "Apple Passwords export: 3 new, 1 already in Vulti, 1 repeated in the file, 1 empty (\(plan.entries.map(\.host)), \(plan.duplicates), \(plan.repeated), \(plan.unusable))")
        check(plan.entries[1].password == "  spaced  " && plan.entries[1].notes.isEmpty
              && plan.entries[1].totp?.secret == "GEZDGNBVGY3TQOJQ" && plan.entries[1].totp?.account == "bob"
              && plan.entries[2].notes == "Wi-Fi at home" && !plan.entries[2].quick && plan.entries[0].quick && plan.entries[0].totp == nil
              && plan.entries.allSatisfy { $0.createdAt == 1000 }, "passwords keep spaces; OTP becomes the code; title goes to notes")
        let roots = try PasswordImport.plan(Data("url,username,password\nhttps://login.dup.com/x,me,pw\nhttps://www.sub.com,a,1\nhttps://app.sub.com,a,1\nhttps://other.com,me,pw\n".utf8),
                                            existing: [EntryList.new(site: "dup.com", username: "me", password: "pw")], now: 1000)
        check(roots.duplicates == 1 && roots.repeated == 1 && roots.entries.map(\.host) == ["sub.com", "other.com"],
              "a subdomain is its root domain: login.dup.com is already in Vulti, www.sub.com and app.sub.com are one login")
        check(PasswordImport.oneTimeCode("otpauth://hotp/x?secret=GEZDGNBVGY3TQOJQ", title: "", username: "") == nil
              && PasswordImport.oneTimeCode("gezd gnbv gy3t qojq", title: "Bank", username: "me")?.issuer == "Bank"
              && PasswordImport.oneTimeCode("not a key!", title: "", username: "") == nil,
              "import: an otpauth URI or a bare setup key becomes a code; HOTP and junk do not")
        let chrome = try PasswordImport.plan(Data("name,url,username,password,note\nGH,https://github.com/,me,pw,\n".utf8), existing: [])
        check(chrome.entries.map(\.host) == ["github.com"], "Chrome's column names work too")
        check(plan.entries.map(\.loginUrl) == ["https://www.bank.example/login", nil, nil] && chrome.entries[0].loginUrl == nil,
              "import: a row's URL with a page is the login page; the site alone is not (\(plan.entries.map(\.loginUrl)))")
        check((try? PasswordImport.plan(Data("a,b\n1,2\n".utf8), existing: [])) == nil, "a CSV without login columns is refused")

        let s = try VaultSession.open(stored: second.stored, unlocked: second.unlocked, store: nil)
        let before = await s.contents.entries.count
        let summary = try await s.summary()
        try await s.saveAll(plan.entries)
        let hosts = await s.contents.entries.map(\.host)
        check(hosts.count == before + 3 && hosts.contains("bank.example") && hosts.contains("mail.example"),
              "an import saves every entry in one batch")
        check(try await s.summary() != summary, "the batch changes the log")

        // The login page (SPEC 6.20): in the vault, through an edit, in the
        // CSV export, and never in the quick store.
        check(EntryList.loginPage("https://u:p@Accounts.Example.com/signin?next=1#top", site: "example.com") == "https://accounts.example.com/signin"
              && EntryList.loginPage("https://example.com/", site: "example.com") == nil
              && EntryList.loginPage("ftp://example.com/x", site: "example.com") == nil
              && EntryList.loginPage("javascript:alert(1)", site: "example.com") == nil,
              "login page: scheme, host and path only; https or http only; the site alone is nothing")
        var bank = await s.contents.entries.first { $0.host == "bank.example" }!
        check(bank.loginUrl == "https://www.bank.example/login", "the login page round trips through the vault")
        try await s.save(EntryList.edited(bank, site: bank.host, username: bank.username, password: "changed", notes: bank.notes,
                                          quick: bank.quick))
        bank = await s.contents.entries.first { $0.id == bank.id }!
        check(bank.password == "changed" && bank.loginUrl == "https://www.bank.example/login",
              "an edit that does not touch the login page keeps it")
        check(openSiteUrl(host: bank.host, loginUrl: bank.loginUrl) == "https://www.bank.example/login"
              && openSiteUrl(host: "mail.example", loginUrl: nil) == "https://mail.example/"
              && openSiteUrl(host: "mail.example", loginUrl: "javascript:alert(1)") == "https://mail.example/",
              "Open site opens the login page, or https://<site>/ without one")
        let exported = PasswordImport.parseCSV(loginsCsv(entries: await s.contents.entries))
        check(exported.first { $0[0] == "bank.example" }?[1] == "https://www.bank.example/login"
              && exported.first { $0[0] == "mail.example" }?[1] == "https://mail.example",
              "CSV export: the URL column is the login page when there is one")
        let pageStore = try QuickStore.rebuild(key: mac.key.provider(AuthGrant(context: nil)), entries: [bank], decoys: 0)
        let pageFound = try pageStore.find(key: mac.key.provider(AuthGrant(context: nil)), query: "www.bank.example")
        let pageBytes = try pageStore.toBytes()
        check(pageFound.map(\.password) == ["changed"] && pageFound.map(\.site) == ["bank.example"]
              && pageBytes.range(of: Data("/login".utf8)) == nil,
              "the quick store is built without the login page: Get returns the site, username and password only")
        try await s.save(EntryList.edited(bank, site: bank.host, username: bank.username, password: bank.password, notes: bank.notes,
                                          quick: bank.quick, loginPage: ""))
        check(await s.contents.entries.first { $0.id == bank.id }?.loginUrl == nil, "clearing the field removes the login page")

        // Credential exchange (Passwords > Export to app): items to entries.
        if #available(macOS 26.1, *) {
            func field(_ v: String, _ t: ASImportableEditableField.FieldType = .string) -> ASImportableEditableField {
                ASImportableEditableField(id: nil, fieldType: t, value: v)
            }
            func item(_ title: String, _ url: String?, _ creds: [ASImportableCredential]) -> ASImportableItem {
                ASImportableItem(id: Data(title.utf8), title: title,
                                 scope: url.map { ASImportableCredentialScope(urls: [URL(string: $0)!]) }, credentials: creds)
            }
            let totp = ASImportableCredential.TOTP(secret: Data("12345678901234567890".utf8), period: 30, digits: 6,
                                                   userName: "alice", algorithm: .sha1, issuer: "Bank")
            let items = [
                item("Bank", "https://www.bank.example/login", [
                    .basicAuthentication(.init(userName: field("alice"), password: field("s3cret", .concealedString))),
                    .totp(totp), .note(.init(content: field("pin is elsewhere"))),
                ]),
                item("Passkey only", "https://keys.example", []),
                item("Door code", nil, [.note(.init(content: field("4711")))]),
                item("Known", "https://hidden.example", [
                    .basicAuthentication(.init(userName: field("h"), password: field("hidden-pw"))),
                ]),
            ]
            let data = ASExportedCredentialData(
                accounts: [ASImportableAccount(id: Data([1]), userName: "", email: "", collections: [], items: items)],
                formatVersion: .v1, exporterRelyingPartyIdentifier: "com.apple.Passwords", exporterDisplayName: "Passwords",
                timestamp: Date())
            let plan = CredentialExchange.plan(data, existing: [EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw")])
            check(plan.entries.map(\.host) == ["bank.example", ""] && plan.duplicates == 1 && plan.unsupported == 1,
                  "exchange: a login, a note, one already in Vulti, one passkey-only item skipped (\(plan.entries.map(\.host)))")
            let bank = plan.entries[0]
            check(bank.username == "alice" && bank.password == "s3cret" && bank.notes == "pin is elsewhere"
                  && bank.totp?.secret == "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ" && bank.totp?.issuer == "Bank" && bank.totp?.account == "alice"
                  && OneTimeCode.now(bank.totp, at: Date(timeIntervalSince1970: 59)) == "287082",
                  "exchange: password and note kept, the one-time code becomes the login's code (\(bank.notes))")
            check(plan.entries[1].notes == "Door code\n4711" && !plan.entries[1].quick, "exchange: a note becomes a note")
            check(CredentialExchange.base32(Data("foobar".utf8)) == "MZXW6YTBOI", "base32 matches RFC 4648")
            let act = NSUserActivity(activityType: "ASCredentialExchangeActivity")
            let tok = UUID()
            act.userInfo = ["ASCredentialImportToken": tok]
            check(CredentialExchange.token(act) == tok && CredentialExchange.token(NSUserActivity(activityType: "other")) == nil,
                  "the exchange token is read from its launch activity only")
        }
    }
}
