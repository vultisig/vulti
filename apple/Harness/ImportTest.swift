// Password import (a CSV, and credential exchange from Passwords > Export to
// app), the login page, and the logins CSV export.
import AuthenticationServices
import Foundation

enum ImportTest {
    /// The core's importer (`password_import.rs`) beside the one that was
    /// written in Swift: the same plan for every file. With both rules off,
    /// that the app's is the one there was.
    static func before() throws {
        print("== import: the core's rule and the Swift one")
        // All but the id, which is random. As bytes: Swift strings are equal when they only look the same.
        func says(_ e: Entry) -> [[UInt8]] {
            var e = e
            e.id = ""
            return [e.host, e.username, e.password, e.notes, e.loginUrl ?? "-", e.totp?.secret ?? "-", "\(e)"].map { Array($0.utf8) }
        }
        func says(_ p: ImportPlan) -> [[[UInt8]]] {
            [[Array("\(p.count) \(p.duplicates) \(p.repeated) \(p.unusable) \(p.noPasswords) \(p.added) \(p.other)".utf8)]]
                + p.listed.map { [Array($0.host.utf8), Array($0.username.utf8)] } + p.entries.map(says)
        }
        func answer(_ f: () throws -> ImportPlan) -> [[[UInt8]]] {
            do { return says(try f()) } catch { return [[Array("\(error)".utf8)]] }
        }
        func core(_ csv: Data, _ existing: [Entry]) throws -> ImportPlan {
            do { return ImportPlan(try planPasswordImport(data: csv, existing: existing, now: 5)) } catch let e as LoginImportError {
                switch e {
                case .NotText: throw ImportError.notText
                case .NoColumns: throw ImportError.noColumns
                case .Empty: throw ImportError.empty
                case .TooLarge: throw ImportError.tooLarge
                }
            }
        }
        let headers = [
            "Title,URL,Username,Password,Notes,OTPAuth", "name,url,username,password,note", "url,username,password,httpRealm,formActionOrigin",
            "folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp",
            "username,username2,username3,title,password,note,url,category,otpUrl", "Name,Url,MatchUrl,Login,Pwd,Note,Folder",
            "url,url,username,email,password,pwd,notes", "a,b,c,d,e,f", "url,username", "", "\u{FEFF}Web Site,User Name,Password,Comments",
        ]
        let cells = [
            "", "", " ", "https://www.bank.com/login?x=1", "https://a.bank.com", "bank.com", "shop.example", "Router admin", "me", " ME ", "\u{3C2}", "\u{3A3}",
            "\u{1C5}", "\u{1C6}", "caf\u{E9}", "cafe\u{301}", "pw", " pw ", "\"p\"\"w,\"", "\"line\none\"", "\"pw\r\n\"", "GEZDGNBVGY3TQOJQ", "gezd gnbv gy3t qojq",
            "otpauth://totp/Bank:me?secret=GEZDGNBV", "otpauth://hotp/x?secret=GEZDGNBV", "\"GEZDGNBV\nnot a key!\"", "TFC:Keeper", "\"open", "a\"b", "\u{200B}",
        ]
        var random = Seeded(state: 1)
        var differ = 0, planned = 0
        for i in 0..<4_000 {
            let header = headers[i % headers.count], n = max(6, header.split(separator: ",").count)
            var csv = header + (header.isEmpty ? "" : "\n")
            for _ in 0..<Int.random(in: 0..<6, using: &random) {
                csv += (0..<Int.random(in: n - 1...n + 2, using: &random)).map { _ in cells.randomElement(using: &random)! }.joined(separator: ",")
                csv += ["\n", "\r\n", "\r"].randomElement(using: &random)!
            }
            let data = Data(csv.utf8) + (i % 50 == 0 ? Data([0xFF]) : Data())
            let first = (try? PasswordImportBefore.plan(data, existing: [], now: 5))?.entries ?? []
            planned += first.count
            let existing = Array(first.prefix(i % 3))
            let was = answer({ ImportPlan(try PasswordImportBefore.plan(data, existing: existing, now: 5)) })
            if was != answer({ try PasswordImport.plan(data, existing: existing, now: 5) }) { differ += 1 }
            // Read by the site rule there was, a few files have other sites (SitesTest.swift).
            guard RustCore.sites else { continue }
            if was != answer({ try core(data, existing) })
                || importNotIn(existing: existing, entries: first).map({ first[Int($0)].id }) != PasswordImportBefore.notIn(existing, first).map(\.id) { differ += 1 }
            let row = ImportRow(title: cells.randomElement(using: &random)!, url: cells.randomElement(using: &random)!, username: cells.randomElement(using: &random)!,
                                password: cells.randomElement(using: &random)!, notes: cells.randomElement(using: &random)!, otp: cells.randomElement(using: &random)!)
            let sent = LoginImportRow(title: row.title, url: row.url, username: row.username, password: row.password, notes: row.notes, otp: row.otp)
            let both = (says(ImportPlan(planImportRows(rows: [sent, sent], existing: existing, now: 5))),
                        says(ImportPlan(PasswordImportBefore.plan([row, row], existing: existing, now: 5))))
            if both.0 != both.1 { differ += 1 }
            let made = newLogin(site: row.url, username: row.username, password: row.password, notes: row.notes, quick: i % 2 == 0, totp: nil, loginPage: row.url, now: 5)
            let old = PasswordImportBefore.newEntry(site: row.url, username: row.username, password: row.password, notes: row.notes, quick: i % 2 == 0,
                                                    loginPage: row.url, now: 5)
            if says(made) != says(old) || made.id.count != 32 { differ += 1 }
        }
        check(differ == 0 && planned > 2_000, "4,000 files and rows: the same plan from \(RustCore.sites ? "both" : "the app and the Swift") (\(differ) differ, \(planned) logins)")
        // Logins that repeat, in the file and in the vault, with other notes and codes.
        let notes = ["", "", "a", " a ", "b", "\"a\nb\"", "\" a \r\nb\n\"", "\"b\na\"", "\"a\n\nb\"", "ab"]
        let setups = ["", "", "GEZDGNBVGY3TQOJQ", "gezd gnbv gy3t qojq", "KRSXG5CTMVRXEZLU", "otpauth://totp/B:me?secret=GEZDGNBVGY3TQOJQ&digits=8",
                      "\"KRSXG5CTMVRXEZLU\nnot a key!\"", "a"]
        func file() -> Data {
            var csv = "title,url,username,password,notes,otp\n"
            for _ in 0..<Int.random(in: 1...6, using: &random) {
                csv += [["T", "U"], ["a.com", ""], ["me"], ["pw", "pw", ""], notes, setups].map { $0.randomElement(using: &random)! }.joined(separator: ",") + "\n"
            }
            return Data(csv.utf8)
        }
        var added = 0, other = 0, apart = 0
        for i in 0..<2_000 {
            let existing = Array(try PasswordImportBefore.plan(file(), existing: [], now: 5).entries.prefix(i % 4)), csv = file()
            let was = ImportPlan(try PasswordImportBefore.plan(csv, existing: existing, now: 5))
            if says(was) != answer({ try core(csv, existing) }) { apart += 1 }
            added += was.added
            other += was.other
        }
        check(apart == 0 && added > 400 && other > 400, "repeated logins are put together alike (\(apart) differ, \(added) added to, \(other) known otherwise)")
        check(UInt64(PasswordImport.maxBytes) == maxPasswordImport(), "one size limit")
    }

    /// What the sheet and the save take from a plan, by the rule built in.
    static func held() throws {
        let csv = Data(("url,username,password\n" + (0..<250).map { "https://s\($0).com,me,pw\($0)\n" }.joined()).utf8)
        let plan = try PasswordImport.plan(csv, existing: [])
        check(plan.count == 250 && plan.listed.count == 200 && plan.listed[7].host == "s7.com" && plan.listed[7].username == "me", "import: the sheet lists the first 200")
        let all = try plan.toSave([])
        let left = try plan.toSave(Array(all.prefix(3)))
        check(all.count == 250 && all[249].password == "pw249" && left.map(\.id) == all.dropFirst(3).map(\.id),
              "import: a login that reached the vault meanwhile is not saved again")
        plan.wipe()
        check(plan.count == 250 && plan.listed.count == 200 && ((try? plan.toSave([])) == nil) == RustCore.imports, "import: a plan let go of has no passwords")
    }

    private struct Seeded: RandomNumberGenerator {
        var state: UInt64
        mutating func next() -> UInt64 {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return z ^ (z >> 31)
        }
    }

    /// Placing imported one-time codes: the core's rule and the Swift one.
    static func codes() throws {
        func code(_ issuer: String, _ account: String, _ secret: String = "JBSWY3DPEHPK3PXP") -> Totp {
            Totp(secret: secret, issuer: issuer, account: account, digits: 6, period: 30, algorithm: .sha1)
        }
        let jo = EntryList.new(site: "github.com", username: "jo", password: "p"), al = EntryList.new(site: "github.com", username: "al", password: "p")
        var has = EntryList.new(site: "bank.com", username: "jo", password: "p")
        has.totp = code("Bank", "jo", "GEZDGNBVGY3TQOJQ")
        let codes = [code("GitHub", "jo"), code("GitHub", "", "MZXW6YTBOI"), code("Acme Bank", "x"), has.totp!, code("login.x.com", "")]
        for choice in [[:], [1: al.id], [1: ""], [1: "gone"], [1: has.id], [2: al.id]] as [[Int: String]] {
            let chosen = Dictionary(uniqueKeysWithValues: choice.map { (UInt32($0.key), $0.value) })
            let now = codeImportActions(entries: [jo, al, has], codes: codes, chosen: chosen)
            check(now == CodeImportBefore.actions([jo, al, has], codes, choice: choice) && now[0] == .attach(entryId: jo.id)
                  && now[2] == .newLogin(site: "") && now[4] == .newLogin(site: "login.x.com") && now[3] == .nothing, "codes: placed alike by the core's rule and the Swift one")
        }
        // One code a login: jo's own first, wherever it stands, then those placed by hand.
        let three = [code("GitHub", "", "MZXW6YTBOI"), code("GitHub", ""), code("GitHub", "jo", "KRSXG5CTMVRXEZLU")]
        for (codes, choice, want) in [
            (Array(three.prefix(2)), [0: jo.id, 1: jo.id], [jo.id, nil]),
            (Array(three.prefix(2)), [0: jo.id, 1: al.id], [jo.id, al.id]),
            (three, [0: jo.id, 1: al.id], [nil, al.id, jo.id]),
        ] as [([Totp], [Int: String], [String?])] {
            let chosen = Dictionary(uniqueKeysWithValues: choice.map { (UInt32($0.key), $0.value) })
            let placed: [CodeAction] = want.map { id in id.map { CodeAction.attach(entryId: $0) } ?? CodeAction.newLogin(site: "") }
            check(codeImportActions(entries: [jo, al], codes: codes, chosen: chosen) == placed
                  && CodeImportBefore.actions([jo, al], codes, choice: choice) == placed, "codes: a login gets one code")
        }
        // Offered for a code the user places: only logins that would take it.
        let plan = planCodeImport(entries: [jo, al], codes: three)
        check(CodeImport.offered([jo, al], plan, choice: [:], 0) == [al.id] && CodeImport.offered([jo, al], plan, choice: [1: al.id], 0) == []
              && CodeImport.offered([jo, al], plan, choice: [:], 2) == [], "codes: a login another code goes to is not offered")
        var full = al
        full.totp = three[2]
        check(CodeImport.offered([jo, full], Array(plan.prefix(2)), choice: [:], 0) == [jo.id], "codes: a login with a code is not offered")
        check(CodeImport.site("GitHub") == "" && CodeImport.site("GitHub", guess: true) == "github.com", "codes: a site is guessed only for a form")
        let again = [code("github", "JO"), code("GitHub", "jo", "MZXW6YTBOI"), code("github", "jo", "mzxw6ytboi")]
        check(codesNotHeld(held: codes, fresh: again) == [1] && CodeImportBefore.notHeld(codes, again) == [again[1]], "codes: a second scan adds none")
        let one = "otpauth://totp/A:b?secret=JBSWY3DPEHPK3PXP"
        check(try readScannedCode(text: " \(one)\n") == CodeImportBefore.read(one), "codes: a link read alike")
        for text in ["hello", "otpauth://totp/x", "otpauth-migration://offline?data=%"] {
            func failure(_ read: (String) throws -> ImportedCodes) -> CodeScanError? { do { _ = try read(text); return nil } catch { return error as? CodeScanError } }
            check(failure { try readScannedCode(text: $0) } != nil && failure { try readScannedCode(text: $0) } == failure(CodeImportBefore.read),
                  "codes: what does not read is said alike")
        }
        // Where they differ: names that only look the same are two (é composed or not).
        let two = [code("\u{e9}", "a"), code("e\u{301}", "a")]
        check(codesNotHeld(held: [], fresh: two) == [0, 1] && CodeImportBefore.notHeld([], two).count == 1, "codes: é written two ways is two issuers")
    }

    static func run(_ second: SetupHost.Result) async throws {
        print("-- password import")
        try before()
        try held()
        try codes()
        let csv = "\u{FEFF}Title,URL,Username,Password,Notes,OTPAuth\r\n"
            + "Bank,https://www.Bank.example/login,alice,\"p,w\"\"1\",\"line one\nline two\",\r\n"
            + "Mail,https://mail.example,bob,  spaced  ,,otpauth://totp/Mail:bob?secret=GEZDGNBVGY3TQOJQ\r\n"
            + "Wi-Fi at home,,,hunter2,,\r\n"
            + "Dup,https://mail.example/inbox,BOB,  spaced  ,,\r\n"
            + ",,,,,\r\n"
            + "Known,https://hidden.example,h,hidden-pw,,\r\n"
        let existing = [EntryList.new(site: "hidden.example", username: "h", password: "hidden-pw")]
        let plan = try PasswordImport.plan(Data(csv.utf8), existing: existing, now: 1000)
        check(plan.entries.map(\.host) == ["bank.example", "mail.example", ""] && plan.duplicates == 1 && plan.repeated == 1 && plan.unusable == 1,
              "Apple Passwords export: 3 new, 1 already in Vulti, 1 repeated in the file, 1 empty (\(plan.entries.map(\.host)), \(plan.duplicates), \(plan.repeated), \(plan.unusable))")
        check(plan.entries[0].password == "p,w\"1" && plan.entries[0].notes == "line one\nline two",
              "CSV: quoted commas, quotes and line breaks")
        check(plan.entries[1].password == "  spaced  " && plan.entries[1].notes.isEmpty
              && plan.entries[1].totp?.secret == "GEZDGNBVGY3TQOJQ" && plan.entries[1].totp?.account == "bob"
              && plan.entries[2].notes == "Wi-Fi at home" && !plan.entries[2].quick && plan.entries[0].quick && plan.entries[0].totp == nil
              && plan.entries.allSatisfy { $0.createdAt == 1000 }, "passwords keep spaces; OTP becomes the code; title goes to notes")
        let roots = try PasswordImport.plan(Data("url,username,password\nhttps://login.dup.com/x,me,pw\nhttps://www.sub.com,a,1\nhttps://app.sub.com,a,1\nhttps://other.com,me,pw\n".utf8),
                                            existing: [EntryList.new(site: "dup.com", username: "me", password: "pw")], now: 1000)
        check(roots.duplicates == 1 && roots.repeated == 1 && roots.entries.map(\.host) == ["sub.com", "other.com"],
              "a subdomain is its root domain: login.dup.com is already in Vulti, www.sub.com and app.sub.com are one login")
        let marked = try PasswordImport.plan(Data("url,username,password\nhttps://www.\u{301}a.b,me,pw\nhttps://\u{301}a.b,me,pw\n".utf8), existing: [])
        check(marked.entries.count == 1 && marked.repeated == 1, "import: www. is no part of a site, whatever follows it")
        // Two sites that only look the same are two sites, whichever was asked for first.
        for (a, b) in [("J\u{30C}.example", "\u{1F0}.example"), ("\u{1F0}.test", "J\u{30C}.test")] {
            let alike = try PasswordImport.plan(Data("url,username,password\nhttps://\(a),me,pw\nhttps://\(b),me,pw\n".utf8), existing: [])
            check(alike.entries.count == 2 && alike.repeated == 0 && Array(Sites.shown(Sites.site(a)).utf8) != Array(Sites.shown(Sites.site(b)).utf8),
                  "import: two sites that only look the same are two logins (\(alike.entries.count))")
        }
        func code(_ s: String) throws -> Entry? {
            try PasswordImport.plan(Data("title,url,username,password,otp\nBank,https://a.com,me,pw,\(s)\n".utf8), existing: []).entries.first
        }
        check(try code("otpauth://hotp/x?secret=GEZDGNBVGY3TQOJQ")?.totp == nil
              && code("otpauth://hotp/x?secret=GEZDGNBVGY3TQOJQ")?.notes == "otpauth://hotp/x?secret=GEZDGNBVGY3TQOJQ"
              && code("gezd gnbv gy3t qojq")?.totp?.issuer == "Bank" && code("not a key!")?.totp == nil && code("not a key!")?.notes == "not a key!",
              "import: an otpauth URI or a bare setup key becomes a code; HOTP and junk do not")
        let chrome = try PasswordImport.plan(Data("name,url,username,password,note\nGH,https://github.com/,me,pw,\n".utf8), existing: [])
        check(chrome.entries.map(\.host) == ["github.com"], "Chrome's column names work too")
        check(plan.entries.map(\.loginUrl) == ["https://www.bank.example/login", nil, nil] && chrome.entries[0].loginUrl == nil,
              "import: a row's URL with a page is the login page; the site alone is not (\(plan.entries.map(\.loginUrl)))")
        check((try? PasswordImport.plan(Data("a,b\n1,2\n".utf8), existing: [])) == nil, "a CSV without login columns is refused")

        // Dashlane: otpSecret/otpUrl is the code; username2/username3 fold into the notes.
        let dash = try PasswordImport.plan(Data((
            "username,username2,username3,title,password,note,url,category,otpUrl\r\n"
            + "alice,alice@alt.example,07000,Bank,pw,my note,https://bank.example,Finance,otpauth://totp/Bank:alice?secret=GEZDGNBVGY3TQOJQ\r\n").utf8), existing: [])
        check(dash.entries.map(\.host) == ["bank.example"] && dash.entries[0].username == "alice"
              && dash.entries[0].notes == "my note\nalice@alt.example\n07000"
              && dash.entries[0].totp?.secret == "GEZDGNBVGY3TQOJQ" && dash.entries[0].totp?.account == "alice",
              "Dashlane: code from otpUrl, secondary logins kept in notes (\(dash.entries.first?.notes ?? "-"))")
        let dashSecret = try PasswordImport.plan(Data("username,title,password,url,otpSecret\nbob,Mail,pw,https://mail.example,GEZDGNBVGY3TQOJQ\n".utf8), existing: [])
        check(dashSecret.entries.first?.totp?.secret == "GEZDGNBVGY3TQOJQ", "Dashlane: the older otpSecret column (a bare secret) also becomes the code")

        // RoboForm: Name/Url/Login/Pwd/Note.
        let robo = try PasswordImport.plan(Data("Name,Url,MatchUrl,Login,Pwd,Note,Folder\r\nGitHub,https://github.com,,octo,s3cret,a note,/Work\r\n".utf8), existing: [])
        check(robo.entries.map(\.host) == ["github.com"] && robo.entries[0].username == "octo"
              && robo.entries[0].password == "s3cret" && robo.entries[0].notes == "a note",
              "RoboForm: Name, Url, Login, Pwd and Note are read")

        // Keeper: no header row; fixed columns then custom name/value pairs, the code in TFC:Keeper.
        let keeper = try PasswordImport.plan(Data((
            "Personal,Bank,alice,s3cret,https://bank.example,my note,,TFC:Keeper,otpauth://totp/Bank:alice?secret=GEZDGNBVGY3TQOJQ,Account Number,12345\r\n"
            + "Social,Example,bob,pw,https://example.com,,\r\n").utf8), existing: [])
        check(keeper.entries.map(\.host) == ["bank.example", "example.com"]
              && keeper.entries[0].username == "alice" && keeper.entries[0].password == "s3cret"
              && keeper.entries[0].totp?.secret == "GEZDGNBVGY3TQOJQ" && keeper.entries[0].notes == "my note\nAccount Number: 12345",
              "Keeper: headerless columns, the code from TFC:Keeper, a custom field kept in notes (\(keeper.entries.first?.notes ?? "-"))")
        check((try? PasswordImport.plan(Data("a,b,c\n1,2,3\n".utf8), existing: [])) == nil,
              "a short headerless CSV is not taken for Keeper")

        // Spaces at the ends of a password, a note or a custom field's value are part of it, in every layout.
        let spaced = try PasswordImport.plan(Data((
            "Personal,Bank, alice ,  s3 cret\t ,https://bank.example,\"  my note\n\",,Door PIN,  12 34 \r\n"
            + "Social,Example,bob,\" \",https://example.com,,\r\n").utf8), existing: [])
        check(spaced.entries.map(\.password) == ["  s3 cret\t ", " "] && spaced.entries[0].username == "alice"
              && spaced.entries[0].notes == "  my note\n\nDoor PIN:   12 34 ", "Keeper: a password, a note and a custom field keep their spaces")
        for header in ["Title,URL,Username,Password,Notes,OTPAuth", "name,url,username,password,note,x", "Name,Url,Login,Pwd,Note,Folder",
                       "name,login_uri,login_username,login_password,notes,x", "title,website,username,password,notes,x"] {
            let p = try PasswordImport.plan(Data("\(header)\nBank,https://bank.example, me ,  pw ,\"  a note \",\n".utf8), existing: [])
            check(p.entries.map { [$0.username, $0.password, $0.notes] } == [["me", "  pw ", "  a note "]],
                  "a password and a note keep their spaces (\(header))")
        }
        let trimmedNote = EntryList.new(site: "", username: "", password: "", notes: "keep this", quick: false)
        let again = try PasswordImport.plan(Data("url,username,password,notes\n,,,\" keep this\n\"\n".utf8), existing: [trimmedNote])
        check(again.duplicates == 1 && again.entries.isEmpty, "a note imported before without its outer spaces is the same note")
        // A code alone, kept by an earlier version as it was typed, is the same code (the core keeps new ones in one form).
        let alone = Data("url,username,password,totp\nhttps://a.example,me,,gezd gnbv gy3t qojq\n".utf8)
        var typed = try PasswordImport.plan(alone, existing: []).entries
        typed[0].totp?.secret = "gezd gnbv gy3t qojq"
        let same = try PasswordImport.plan(alone, existing: typed)
        check(same.duplicates == 1 && same.entries.isEmpty, "a code kept as it was typed is the same code")

        // Text is read and compared the same on every platform: the same
        // cases as the desktop's PasswordImportTest.textRules.
        func made(_ rows: String, _ header: String = "url,username,password,notes,otpauth", existing: [Entry] = []) throws -> ImportPlan {
            try PasswordImport.plan(Data("\(header)\n\(rows)".utf8), existing: existing)
        }
        func bytes(_ s: String?) -> [UInt8] { Array((s ?? "-").utf8) }
        let twoPasswords = "https://a.com,me,caf\u{E9},,\nhttps://a.com,me,cafe\u{301},,\n"
        let two = try made(twoPasswords)
        check(two.entries.count == 2 && two.repeated == 0, "two passwords that only look the same are two passwords")
        check(try made(twoPasswords, existing: [two.entries[0]]).entries.count == 1, "and against the vault too")
        let sigma = try made("https://a.com,\u{39D}\u{399}\u{39A}\u{39F}\u{3A3},pw,,\nhttps://a.com,\u{3BD}\u{3B9}\u{3BA}\u{3BF}\u{3C3},pw,,\n")
        check(sigma.entries.count == 1 && sigma.repeated == 1, "a username is the same but for capitals, a Greek final sigma too")
        let twice = "a.com,me,pw,one,\na.com,me,pw,two,GEZDGNBVGY3TQOJQ\na.com,me,pw,one,KRSXG5CTMVRXEZLU\n"
        let put = try made(twice)
        check(put.entries.map(\.notes) == ["one\ntwo\nKRSXG5CTMVRXEZLU"] && put.entries.first?.totp?.secret == "GEZDGNBVGY3TQOJQ"
              && [put.repeated, put.added, put.other] == [2, 2, 0], "a later row's other note and code are kept, a second code as its setup text")
        let left = try made(twice, existing: [EntryList.new(site: "a.com", username: "me", password: "pw", notes: "one")])
        check([left.count, left.duplicates, left.other] == [0, 3, 2], "a login in the vault is left as it is, and the rows that say more are counted")
        let names = ",jo,,,\n,JO,,,\n, \u{200B},,,\n"
        let jo = try made(names), known = try made(names, existing: jo.entries)
        check(jo.entries.map(\.username) == ["jo"] && [jo.repeated, jo.unusable] == [1, 1], "a username alone is a login")
        check([known.count, known.duplicates, known.unusable] == [0, 2, 1], "and is known the next time")
        for kept in ["\u{B}", "\u{C}", "\u{85}", "\u{2028}", "\u{2029}", "\u{A0}", "\u{200B}", "\t"] {
            check(try bytes(made("https://a.com,me,\"\(kept)pw\(kept)\",,\n").entries.first?.password) == bytes("\(kept)pw\(kept)"),
                  "only line breaks go from a password's ends")
        }
        check(try made("https://a.com,me,\"pw\r\n\",,\n").entries.first?.password == "pw", "line breaks at a password's ends go")
        for name in ["\"password\n\"", "password\u{200B}", "\u{A0}Password ", "\u{FEFF}password"] {
            check(try made("https://a.com,me,pw\n", "url,username,\(name)").entries.first?.password == "pw", "a column's name with anything invisible round it")
        }
        check(try made("https://a.com,me,pw\n", "\u{FEFF}\u{FEFF}url,username,password").entries.first?.host == "a.com", "two byte-order marks")
        check(try made("https://a.com,me,pw,,\"GEZDGNBVGY3TQOJQ\u{2028}not a key!\"\n").entries.first?.totp == nil, "code setups are split at line breaks only")
        check(try made("https://a.com/\u{301}x,me,pw,,\n").entries.first?.host == "a.com", "a mark does not hide a slash")
        check(try made("https://a.com:\u{BD},me,pw,,\n").entries.first?.host == "a.com:\u{BD}", "a port is digits")
        func said(_ s: String) throws -> Bool { try PasswordImport.plan(Data(s.utf8), existing: []).noPasswords }
        check(try said("url,username,passwort\nhttps://a.com,me,pw\n") && said("url,username,password\nhttps://a.com,me,\n")
              && !said("url,username,password\nhttps://a.com,me,\nhttps://b.com,me,pw\n"), "no password in any row is said")

        // One-time codes from authenticator apps (decoding is shared Rust core).
        let ga = "otpauth-migration://offline?data=CjUKCkhlbGxvId6tvu8SF0dpdEh1YjpvY3RvQGV4YW1wbGUuY29tGgZHaXRIdWIgASgBMAI4AAopChQxMjM0NTY3ODkwMTIzNDU2Nzg5MBIHQmFuazpqbxoAIAIoAjACOAAKLQoOY291bnRlci1zZWNyZXQSCk9sZCBWUE46bWUaB09sZCBWUE4gASgBMAE4BxABGAIgACiSIQ%3D%3D"
        check(isCodeTransfer(text: ga) && !isCodeTransfer(text: "otpauth://totp/x"), "a Google transfer code is recognised")
        let codes = try parseCodeTransfer(uri: ga)
        check(codes.codes.count == 2 && codes.batchSize == 2 && codes.batchIndex == 0 && codes.batchId == 4242
              && codes.codes[0].issuer == "GitHub" && codes.codes[0].secret == "JBSWY3DPEHPK3PXP"
              && codes.skipped.count == 1 && codes.skipped[0].reason == .counter,
              "a transfer code decodes to its TOTP codes, HOTP skipped")
        let aegis = try parseCodeExport(data: Data(
            #"{"version":1,"header":{"slots":null,"params":null},"db":{"version":3,"entries":[{"type":"totp","name":"octo@example.com","issuer":"GitHub","info":{"secret":"JBSWY3DPEHPK3PXP","algo":"SHA1","digits":6,"period":30}}]}}"#.utf8))
        check(aegis.codes.first?.issuer == "GitHub", "an Aegis plain export reads")
        check((try? parseCodeExport(data: Data(#"{"services":[],"reference":"x"}"#.utf8))) == nil, "an encrypted 2FAS export is refused")
        let gh = EntryList.new(site: "github.com", username: "octo@example.com", password: "p")
        let placed = planCodeImport(entries: [gh], codes: codes.codes)
        check(placed.count == 2 && placed[0] == .attach(entryId: gh.id) && placed[1] == .newLogin(site: ""),
              "the GitHub code attaches to its login; the Bank code, with no login, makes a new one")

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
        let exported = loginsCsv(entries: await s.contents.entries)
        check(exported.contains("\"bank.example\",\"https://www.bank.example/login\",") && exported.contains("\"mail.example\",\"https://mail.example\","),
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
