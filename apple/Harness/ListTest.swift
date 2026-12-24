// The list without a device: sort, search, filters, edits, file rows,
// site cleaning; and the framing limit.
import Foundation
import CoreImage
#if os(macOS)
import AppKit
#endif

enum ListTest {
    static func run() async throws {
        print("-- list")
        secrecy()
        let e1 = Entry(id: "1", host: "b.com", username: "zed", password: "x", notes: "", quick: true, createdAt: 10, updatedAt: 50, deleted: false)
        let e2 = Entry(id: "2", host: "A.com", username: "amy", password: "x", notes: "gym", quick: true, createdAt: 30, updatedAt: 20, deleted: false)
        let e3 = Entry(id: "3", host: "c.org", username: "bob", password: "x", notes: "", quick: true, createdAt: 20, updatedAt: 40, deleted: false)
        check(EntryList.visible([e1, e2, e3], query: "", sort: .name).map(\.id) == ["2", "1", "3"], "sort Name")
        // The detail's date line (docs/APP-UI.md "Entry detail").
        let now = Date()
        let t = UInt64(now.timeIntervalSince1970)
        check(Dates.lastUsed(t - 60, now: now).hasPrefix("today ") || Calendar.current.component(.minute, from: now) == 0,
              "last used today")
        check(Dates.lastUsed(t - 86_400, now: now).hasPrefix("yesterday "), "last used yesterday")
        check(!Dates.lastUsed(t - 3 * 86_400, now: now).hasPrefix("yesterday"), "last used days ago: the day")
        check(Dates.addedAndUsed(t, nil, now: now).hasPrefix("Added ") && !Dates.addedAndUsed(t, nil, now: now).contains("Last used"),
              "never used: Added only")
        check(Dates.addedAndUsed(0, t - 86_400, now: now).hasPrefix("Last used yesterday"), "used, no added date")
        check(EntryList.visible([e1, e2, e3], query: "", sort: .newest).map(\.id) == ["2", "3", "1"], "sort Newest")
        check(EntryList.visible([e1, e2, e3], query: "", sort: .changed).map(\.id) == ["1", "3", "2"], "sort Recently changed")
        check(EntryList.visible([e1, e2, e3], query: "gym", sort: .name).isEmpty, "search leaves a login's notes out")
        // The same cases as the desktop's CoreUnitTest.
        for (typed, site) in [("::1", "::1"), ("http://[::1]:8080/x", "[::1]"), ("[2001:db8::10]", "[2001:db8::10]"), ("2001:DB8::10", "2001:db8::10"),
                              ("https://me@[fe80::1]:443", "[fe80::1]"), ("10.0.0.1:8080", "10.0.0.1"), ("a.com:80", "a.com"), ("localhost:3000", "localhost")] {
            check(Sites.clean(typed) == site && Sites.clean(site) == site, "a site's address, IPv6 too (\(typed): \(Sites.clean(typed)))")
        }
        func paged(_ page: String?) -> Entry {
            Entry(id: "p", host: "bank.example", username: "me", password: "pw", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false, loginUrl: page)
        }
        let token = paged("https://login.bank.example/signin?session=S3CR3T&action=login#S3CR3T")
        check(EntryList.shownPage(token) == "https://login.bank.example/signin?action=login" && EntryList.agentPage(token) == EntryList.shownPage(token),
              "a session's token in a stored login page is not shown, nor given to an agent")
        for page in ["https://evil.example/S3CR3T", "javascript:S3CR3T", nil] {
            check(AgentRotations.logins([paged(page)], now: Date(timeIntervalSince1970: 1_000)).first?.changeUrl == "https://bank.example/",
                  "an agent starts on the login's own site (\(page ?? "no page"))")
        }
        check(Items.lastFour("4111 1111 1111 1111") == "1111" && Items.lastFour("4321") == "" && Items.lastFour("12345678") == "5678",
              "a card is told by its last four digits, never by a whole number")
        // Which labels are one is the core's to say: the same cases as the
        // Android engine test's (Units.kt).
        func groups(_ labels: String...) -> [[String]] {
            let rows = labels.enumerated().map { i, l in
                Entry(id: "\(i)", host: "s\(i).com", username: "me", password: "p", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false, label: l)
            }
            check(EntryList.visible(rows, query: "", sort: .label).count == rows.count, "sort Label: every login is in the list")
            return EntryList.labelGroups(rows).map { g in [g.label] + g.entries.map(\.id) }
        }
        check(groups("\u{130}x", "i\u{307}x") == [["\u{130}x", "0", "1"]], "labels: one the core joins")
        check(groups("\u{3BF}\u{3B4}\u{3BF}\u{3C2}", "\u{39F}\u{394}\u{39F}\u{3A3}") == [["\u{3BF}\u{3B4}\u{3BF}\u{3C2}", "0", "1"]], "labels: Greek capitals are the same label")
        check(groups("\u{131}", "i").count == 2, "labels: a dotless i is another label")
        check(groups("caf\u{E9}", "cafe\u{301}").count == 2, "labels: two that only look the same are two, as in the core")
        // A Greek word in capitals is found in small letters and the other
        // way round, by its last letter too.
        let odos = Items.new(kind: "note", title: "\u{39F}\u{394}\u{39F}\u{3A3}", fields: [:], notes: "")
        check(["\u{39F}\u{394}\u{39F}\u{3A3}", "\u{3BF}\u{3B4}\u{3BF}\u{3C2}", "\u{3BF}\u{3B4}\u{3BF}\u{3C3}"].allSatisfy { EntryList.visible([odos], query: $0, sort: .name).count == 1 },
              "search: Greek capitals, final sigma or not")
        check(EntryList.visible([e1, e2, e3], query: " \n", sort: .name).count == 3, "search: only white space is no search")
        check([0, 999, 1000, 999_499, 999_500, 1_250_000, 1_249_999, 9_960_000].map(EntryList.fileSize)
              == ["0 B", "999 B", "1 KB", "999 KB", "1.0 MB", "1.3 MB", "1.2 MB", "10.0 MB"], "file sizes, halves up")
        check(EntryList.byRecent([e1, e2], used: ["2": .max]).map(\.id) == ["2", "1"]
              && EntryList.siteLogins([e1, e3], site: "b.com", used: ["1": 1 << 63]).map(\.id) == ["1"], "a last use of any size is only a time")
        check(EntryList.visible([e1, e2, e3], query: "bo", sort: .name).map(\.id) == ["3"], "search matches username")
        // 2FA by kind (docs/APP-UI.md "The list"): Vulti code, each address, each number, Other, None.
        var tf1 = e1; tf1.totp = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "b.com", account: "zed")
        var tf2 = e2; tf2.secondFactor = SecondFactor(method: "sms", detail: "+1 555 0100")
        var tf3 = e3; tf3.secondFactor = SecondFactor(method: "sms", detail: "+15550100")
        var tf4 = e1; tf4.id = "4"; tf4.host = "d.com"; tf4.secondFactor = SecondFactor(method: "email", detail: " Me@Mail.example")
        var tf5 = e1; tf5.id = "5"; tf5.host = "e.com"; tf5.secondFactor = SecondFactor(method: "app", detail: "Authy")
        var tf6 = e1; tf6.id = "6"; tf6.host = "f.com"
        let twoFA = [tf1, tf2, tf3, tf4, tf5, tf6]
        let ways = TwoFactor.shown(twoFA)
        check(ways.map(\.label) == ["Vulti code", "Email · me@mail.example", "Number · +1 555 0100", "Other", "None"],
              "2FA by kind: one number however spaced (\(ways.map(\.label)))")
        func ids(_ t: TwoFactor) -> [String] { EntryList.visible(twoFA, query: "", sort: .name, filter: .codes, factor: t).map(\.id).sorted() }
        check(ids(ways[0]) == ["1"] && ids(ways[1]) == ["4"] && ids(ways[2]) == ["2", "3"] && ids(ways[3]) == ["5"] && ids(ways[4]) == ["6"],
              "each kind lists its logins")
        check(EntryList.visible(twoFA, query: "", sort: .name, filter: .codes).map(\.id).sorted() == ["1", "2", "3", "4", "5"],
              "2FA: a code or another second factor")
        check(EntryList.visible(twoFA, query: "555-0100", sort: .name).map(\.id).sorted() == ["2", "3"]
              && EntryList.visible(twoFA, query: "me@mail", sort: .name).map(\.id) == ["4"], "search finds a 2FA number or address")
        let paper = Entry(id: "f", host: "", username: "", password: "", notes: "renew in May", quick: false, createdAt: 1, updatedAt: 1, deleted: false,
                          file: FileRef(label: "Passport", name: "scan.pdf", mime: "", size: 1, blob: String(repeating: "0", count: 64), key: "k"))
        check(EntryList.visible([paper], query: "renew", sort: .name).isEmpty && EntryList.visible([paper], query: "scan", sort: .name).count == 1,
              "search matches a file by its label and name, not its notes")
        // Retired (SPEC.md 6.28): out of every sort and filter but sort Retired, which lists only them, newest retired first.
        var r1 = e1; r1.retiredAt = 100
        var r3 = e3; r3.retiredAt = 200
        let withRetired = [r1, e2, r3]
        check(EntrySort.allCases.filter { $0 != .retired }.allSatisfy { EntryList.visible(withRetired, query: "", sort: $0).map(\.id) == ["2"] }
              && EntryFilter.allCases.allSatisfy { EntryList.visible(withRetired, query: "", sort: .name, filter: $0).allSatisfy { $0.retiredAt == 0 } },
              "a retired login is in no sort or filter but Retired")
        check(EntryList.visible(withRetired, query: "", sort: .retired).map(\.id) == ["3", "1"]
              && EntryList.visible(withRetired, query: "bo", sort: .retired, filter: .files).map(\.id) == ["3"],
              "sort Retired: only retired logins, newest retired first, searchable, whatever the filter")
        check(EntrySort.shown([e1, e2], current: .name) == [.name, .newest, .changed, .label, .username]
              && EntrySort.shown(withRetired, current: .name).last == .retired
              && EntrySort.shown([e1], current: .retired).last == .retired,
              "sort Retired is offered while there is a retired login")
        var rb = Entry(id: "rb", host: "b.com", username: "old", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        rb.retiredAt = 5
        check(EntryList.siteLogins([e1, rb], site: "b.com").map(\.id) == ["1"]
              && EntryList.sections(EntryList.visible([e1, rb], query: "", sort: .name)).flatMap(\.rows).count == 1,
              "a site page and the letter sections leave a retired login out")
        check(EntryList.retiredTag(0).hasPrefix("retired "), "a retired row's tag")
        // Sort Username: one group a username whatever its case or spaces, A to Z, No username last.
        let ua = Entry(id: "ua", host: "z.com", username: "Me@Mail.example", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let ub = Entry(id: "ub", host: "a.com", username: " me@mail.example", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let uc = Entry(id: "uc", host: "c.com", username: "0400 111 222", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let un = Entry(id: "un", host: "b.com", username: "", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let byUser = EntryList.visible([ua, un, uc, ub], query: "", sort: .username)
        let ug = EntryList.usernameGroups(byUser)
        check(byUser.map(\.id) == ["uc", "ub", "ua", "un"]
              && ug.map(\.name) == ["0400 111 222", "me@mail.example", EntryList.noUsername]
              && ug[1].entries.map(\.id) == ["ub", "ua"],
              "sort Username: A to Z, one group whatever the case, Name order inside, No username last (\(ug.map(\.name)))")
        // Sort Label (SPEC.md 6.29): menu order, No label last (files and items too), Name order inside.
        var lw = e1; lw.label = "work"
        var lf1 = e2; lf1.label = "finance"
        var lf2 = e3; lf2.label = "finance"
        let unl = Entry(id: "4", host: "d.com", username: "", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let byLabel = EntryList.visible([unl, lw, lf2, lf1], query: "", sort: .label)
        check(byLabel.map(\.id) == ["2", "3", "1", "4"], "sort Label: menu order, Name inside, No label last")
        check(EntryList.labelGroups(byLabel).map(\.label) == ["finance", "work", ""], "label groups: only those with rows")
        // Rows out of label order (a Recent row first) still make one group a label.
        check(EntryList.labelGroups([unl] + byLabel.filter { $0.id != unl.id }).map(\.label) == ["finance", "work", ""],
              "label groups: one a label, whatever the row order")
        // The user's own labels: after the built-ins, A to Z, before Other; one group whatever the case.
        var lp1 = e1; lp1.label = "Pets"
        var lp2 = e3; lp2.label = "pets"
        var lo = e2; lo.label = "other"
        var lb = unl; lb.label = "Boat"
        check(EntryList.labelGroups([lo, lp1, lb, lp2]).map(\.label) == ["Boat", "Pets", "other"]
              && EntryList.labelGroups([lo, lp1, lb, lp2]).first { $0.label == "Pets" }?.entries.count == 2,
              "label groups: own labels A to Z before Other, one group whatever the case")
        check(EntryList.visible([lo, lp1, lb, lp2], query: "", sort: .label).map { $0.label.lowercased() } == ["boat", "pets", "pets", "other"],
              "sort Label: own labels in place")
        check(cleanLabel(text: " Home ") == "home" && cleanLabel(text: "Pet   care") == "Pet care"
              && cleanLabel(text: String(repeating: "x", count: 25)) == nil, "labels cleaned")
        check(loginLabelName(label: "") == "No label" && loginLabelName(label: "finance") == "Finance", "label names")
        check(EntryList.edited(lf1, site: "a.com", username: "amy", password: "x", notes: "", quick: true).label == "finance"
              && EntryList.edited(lf1, site: "a.com", username: "amy", password: "x", notes: "", quick: true, label: "").label == "",
              "edit keeps the label unless it changes it")
        let edited = EntryList.edited(e2, site: "https://Www.A.com/x", username: " amy ", password: "y", notes: "", quick: false)
        check(edited.id == "2" && edited.createdAt == 30 && edited.host == "www.a.com" && edited.username == "amy" && !edited.quick,
              "edit keeps id and date added, cleans the site")
        let n = EntryList.new(site: "x.com", username: "u", password: "p", now: 99)
        check(n.quick && n.createdAt == 99, "new entries are quick and dated now")
        check(Sites.clean("HTTPS://user@Login.Bank.com:8443/a?b") == "login.bank.com" && Sites.lookupHost("www.bank.co.uk") == "bank.co.uk",
              "site cleaning and lookup host")
        // An imported "https://www.bank.com/login" is kept as bank.com, and
        // one already stored as www.bank.com files under B with it.
        check(EntryList.new(site: "https://WWW.Bank.com/login", username: "u", password: "p").host == "bank.com"
              && Sites.site("www.com") == "www.com" && Sites.site("wwwbank.com") == "wwwbank.com",
              "a new login is kept without a leading www.")
        // By code point, as Kotlin (the same cases as the desktop's CoreUnitTest): a mark after a dot does not hide it.
        for (typed, site) in [("www.\u{301}a.b", "\u{301}a.b"), ("https://WWW.\u{200D}.example/x", "\u{200D}.example"),
                              ("www.a.\u{301}b", "a.\u{301}b"), ("www.\u{301}com", "www.\u{301}com")] {
            check(Array(Sites.site(typed).utf8) == Array(site.utf8), "a leading www. goes whatever follows it (\(site.debugDescription))")
        }
        check(Sites.siteName("bank.\u{301}x.com") == "bank" && Sites.rootName("bank.\u{301}x.\u{301}y") == "bank"
              && !Sites.isBareName("bank.\u{301}com") && Sites.siteName("10.0.0.1") == nil && Sites.siteName("") == nil,
              "a site's parts end at its dots, whatever follows them")
        // Two usernames that only look the same are two logins: neither hides the other.
        let composed = "caf\u{E9}", decomposed = "cafe\u{301}"
        let codes = [composed, decomposed].map {
            EntryList.new(site: "bank.com", username: $0, password: "p", totp: Totp(secret: "GEZDGNBVGY3TQOJQ", issuer: "", account: "", digits: 6, period: 30, algorithm: .sha1))
        }
        check(PasskeyList.codeLogins(codes).count == 2 && PasskeyList.codeLogins(codes + codes).count == 2,
              "code suggestions: two usernames that only look the same are two logins (\(PasskeyList.codeLogins(codes).count))")
        check(NewsList.login("bank.com", composed) != NewsList.login("bank.com", decomposed)
              && NewsList.login("www.bank.com", composed) == NewsList.login("bank.com", composed),
              "news: a login used elsewhere is not taken for one that only looks the same")
        let w1 = Entry(id: "w1", host: "www.bank.com", username: "amy", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let w2 = Entry(id: "w2", host: "bank.com", username: "bob", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let wSecs = EntryList.sections(EntryList.visible([w1, w2, e1], query: "", sort: .name))
        check(EntryList.title(w1) == "bank.com" && wSecs.map(\.letter) == ["B"]
              && wSecs[0].rows.contains { if case .site(let h, let l) = $0 { return h == "bank.com" && l.count == 2 } else { return false } },
              "a stored www. site is named, sorted and grouped without it")
        let beta = Entry(id: "beta", host: "beta.foreflight.com", username: "amy", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let ff = Entry(id: "ff", host: "foreflight.com", username: "bob", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let uk = Entry(id: "uk", host: "login.bbc.co.uk", username: "cy", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let rSecs = EntryList.sections(EntryList.visible([beta, ff, uk], query: "", sort: .name))
        check(EntryList.title(beta) == "foreflight.com" && EntryList.title(uk) == "bbc.co.uk" && rSecs.map(\.letter) == ["B", "F"]
              && rSecs[1].rows.contains { if case .site(let h, let l) = $0 { return h == "foreflight.com" && l.count == 2 } else { return false } },
              "a subdomain is named, sorted and grouped by its registrable domain (beta.foreflight.com under F)")
        check(EntryList.visible([beta, ff, uk], query: "foreflight", sort: .name).map(\.id) == ["beta", "ff"]
              && Sites.shown("localhost") == "localhost" && Sites.shown("10.0.0.1") == "10.0.0.1"
              && EntryList.new(site: "https://beta.foreflight.com/x", username: "u", password: "p").host == "beta.foreflight.com"
              && EntryList.rootKey("beta.foreflight.com") == EntryList.rootKey("foreflight.com"),
              "found by its root name; what is stored keeps the whole site, an import's duplicates go by the root")
        let three = [beta, ff, uk]
        check(EntryList.visible(three, query: "foreflight.com", sort: .name).map(\.id) == ["beta", "ff"]
              && EntryList.visible(three, query: "beta", sort: .name).isEmpty
              && EntryList.visible(three, query: "com", sort: .name).isEmpty
              && EntryList.visible(three, query: "login", sort: .name).isEmpty
              && EntryList.visible(three, query: "bbc", sort: .name).map(\.id) == ["uk"],
              "search goes by the root name: not a subdomain or the suffix; a dotted query by the root domain")
        check(EntryList.pendingTitle(2) == "2 saved logins to review", "pending banner text")
        let f1 = Entry(id: "4", host: "", username: "", password: "", notes: "scan", quick: false, createdAt: 40, updatedAt: 60, deleted: false,
                       file: FileRef(label: "Birth certificate", name: "cert-2019.PDF", mime: "application/pdf", size: 1_200_000, blob: "", key: ""))
        check(EntryList.visible([e1, e2, e3, f1], query: "", sort: .name).map(\.id) == ["2", "1", "4", "3"], "sort Name uses a file's label")
        check(EntryList.visible([e1, e2, e3, f1], query: "", sort: .name, filter: .files).map(\.id) == ["4"]
              && EntryList.visible([e1, e2, e3, f1], query: "", sort: .name, filter: .passwords).map(\.id) == ["2", "1", "3"], "filter Passwords / Files")
        check(EntryList.visible([e1, e2, e3, f1], query: "birth", sort: .name).map(\.id) == ["4"]
              && EntryList.visible([e1, e2, e3, f1], query: "2019.pdf", sort: .name).map(\.id) == ["4"], "search matches a file's label and file name")
        check(EntryList.fileSummary(f1.file!) == "PDF · 1.2 MB" && EntryList.title(f1) == "Birth certificate" && EntryList.title(e1) == "b.com",
              "a file's row: label, then type and size (\(EntryList.fileSummary(f1.file!)))")
        check(VaultFiles.defaultLabel("passport.pdf") == "passport" && VaultFiles.defaultLabel("notes") == "notes" && VaultFiles.defaultLabel(".env") == ".env",
              "the label starts as the file name without its extension")
        check(VaultFiles.safeName("../../etc/passwd") == "passwd" && VaultFiles.safeName("a/..") == "file" && VaultFiles.safeName("") == "file"
              && VaultFiles.safeName("scan.pdf") == "scan.pdf", "a file name from an entry cannot leave the preview directory")
        check(EntryList.edited(f1, site: "", username: "", password: "", notes: "", quick: false).file == f1.file
              && VaultFiles.edited(f1, label: "  ", notes: "n").file?.label == "Birth certificate", "an edit keeps the file; an empty label is not taken")

        // Framing limits.
        check((try? Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x01]))) == nil, "frames over 1 MiB are rejected")
        check(try Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x00])).n == 1 << 20, "a 1 MiB frame is accepted")
        // Raw sealed frames: the mark in the first byte, the length in the other three.
        let rawHeader = try Wire.bodyLength(Data([Wire.rawMark, 0x10, 0x00, 0x00]))
        check(rawHeader.raw && rawHeader.n == 1 << 20, "a raw frame's header says its length")
        check((try? Wire.bodyLength(Data([Wire.rawMark, 0x10, 0x00, 0x01]))) == nil, "raw frames over 1 MiB are rejected")
        check((try? Wire.bodyLength(Data([0x02, 0x00, 0x00, 0x01]))) == nil, "no other first byte is a frame")
        let piece = Data((0..<1000).map { UInt8($0 % 251) })
        let back = try Wire.parseRawPlain(try Wire.rawPlain(["t": "blob", "seq": 3, "data": piece, "small": Data([1, 2])]))
        let (backData, backSmall, backSeq) = (try back.bytes("data"), try back.bytes("small"), try back.int("seq"))
        check(back.t == "blob" && backData == piece && backSmall == Data([1, 2]) && backSeq == 3 && back[Wire.attachedKey] == nil,
              "a raw frame carries its bytes beside the JSON")
        check((try Wire.parseRawPlain(try Wire.rawPlain(["t": "ping"]))).t == "ping", "a raw frame with no bytes")
        check((try? Wire.parseRawPlain(Data([0, 0, 0, 9, 0x7b, 0x7d]))) == nil, "a raw frame shorter than it says is rejected")
        let named = try Wire.json(["t": "x", Wire.attachedKey: "t"])
        var forged = Data([0, 0, 0, UInt8(named.count)]); forged.append(named)
        check((try? Wire.parseRawPlain(forged)) == nil, "an attachment cannot replace a field")
        check((Wire.plainJSON(["t": "blob", "data": piece])["data"] as? String) == Wire.b64(piece), "the JSON form carries bytes as base64")
        // Packed summaries and deltas: bytes for hex on the wire, the JSON form again on arrival.
        let ids = (1...3).map { String(repeating: String(format: "%02x", $0), count: 32) }
        let summary = try Wire.json(["records": [ids[0], ids[1]], "retired": [ids[2]]])
        let sent = Wire.packed(["t": "summary", "summary": summary])
        let onWire = try sent.bytes("summary")
        check(onWire.first == 0xb1 && onWire.count == 1 + 4 + 64 + 4 + 32, "a packed summary is its ids as bytes (\(onWire.count))")
        let came = try Wire.unpacked(try Wire.parseRawPlain(try Wire.rawPlain(sent)))
        let cameSummary = try Wire.parse(try came.bytes("summary"))
        check((cameSummary["records"] as? [String]) == [ids[0], ids[1]] && (cameSummary["retired"] as? [String]) == [ids[2]],
              "and arrives as the summary it was")
        let delta = try Wire.json(["records": ["0a0b0c"], "retired": [ids[0]: "b:" + ids[1]],
                                   "batches": [ids[1]: ["ids": [ids[0]], "ec": "01", "pq": "0203"]]])
        let sentDelta = try Wire.packed(["t": "delta", "delta": delta]).bytes("delta")
        let cameDelta = try Wire.parse(try Wire.unpacked(["t": "delta", "delta": sentDelta]).bytes("delta"))
        let wasDelta = try Wire.parse(delta)
        check(sentDelta.first == 0xb2 && sentDelta.count < delta.count / 2
              && NSDictionary(dictionary: cameDelta) == NSDictionary(dictionary: wasDelta), "a packed delta arrives as the delta it was")
        let odd = try Wire.json(["records": ["xyz"], "retired": [String]()])
        let oddSent = try Wire.packed(["t": "summary", "summary": odd]).bytes("summary")
        check(oddSent == odd, "what cannot be packed goes as it is")
        check((try? Wire.unpacked(["t": "summary", "summary": Data([0xb1, 0, 0])])) == nil, "a malformed packed summary is refused")
        let plainCame = try Wire.unpacked(["t": "summary", "summary": summary]).bytes("summary")
        check(plainCame == summary, "the JSON form is left as it came")
        try await recentUses()
    }

    /// Logins copied from a locked Get (docs/APP-UI.md "Locked home"):
    /// sealed with no key, read at the next unlock into Recent, which then
    /// orders a site's logins in the quick store and on its site page.
    static func recentUses() async throws {
        let mk = { (id: String, host: String, user: String) in
            Entry(id: id, host: host, username: user, password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        }
        let a = mk("a", "www.bank.com", "amy"), b = mk("b", "bank.com", "bob"), c = mk("c", "bank.com", "cy"), o = mk("o", "other.org", "amy")
        let all = [a, b, c, o]
        check(EntryList.byRecent(all, used: ["c": 5, "o": 9]).map(\.id) == ["o", "c", "a", "b"], "byRecent: newest first, the rest in order")
        check(EntryList.siteLogins(all, site: "bank.com", used: ["c": 5]).map(\.id) == ["c", "a", "b"], "site page: Recent first, then by username")
        check(QuickTier.order(EntryList.byRecent(all, used: ["o": 9])) == QuickTier.order(all)
              && QuickTier.order(EntryList.byRecent(all, used: ["c": 5])) != QuickTier.order(all),
              "the store's order changes only when a site's logins move")
        check(QuickTier.order(all, recent: ["c"]) != QuickTier.order(all), "a login put in Recent is a new store")
        check(EntryList.recentFirst(all, EntryList.recent(all, used: ["c": 5, "o": 9])).map(\.id) == ["o", "c", "a", "b"]
              && EntryList.recentFirst(all, []).map(\.id) == ["a", "b", "c", "o"],
              "a flat list: Recent first, newest first, then the rest in order")
        check(QuickTier.recentFirst([(1, false), (2, true), (3, false), (4, true)].map { Credential(username: "\($0.0)", password: "x", recent: $0.1) }, \.recent)
                .map(\.username) == ["2", "4", "1", "3"], "Get results: Recent first, a stable order otherwise")
        #if os(macOS)
        check(BrowserRequests.credential(Credential(username: "u", password: "p", recent: true))["recent"] as? Bool == true
              && BrowserRequests.credential(Credential(username: "u", password: "p"))["recent"] == nil,
              "the browser gets which logins are in Recent")
        let whole = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Gh", account: "u")
        var piece = whole
        piece.piece = 2
        let asPiece = BrowserRequests.credential(Credential(username: "u", password: "p", totp: piece))
        var alone = whole
        alone.alone = true
        let kept = BrowserRequests.credential(Credential(username: "u", password: "p", totp: alone))
        check(asPiece["totp"] == nil && asPiece["codeElsewhere"] as? Bool == true
              && (kept["totp"] as? JSON)?["code"] != nil && kept["codeElsewhere"] == nil,
              "the browser gets no code for one that needs two devices, only that it is ready on the other device (SPEC.md 6.23)")
        let at = Date(timeIntervalSince1970: 59)
        let both = BrowserRequests.credential(Credential(username: "u", password: "p", totp: alone), now: at)["totp"] as? JSON
        check(both?["code"] as? String == (try? totpCode(totp: alone, unixSeconds: 59))?.code && both?["remaining"] as? Int == 1
              && both?["next"] as? String == (try? totpCode(totp: alone, unixSeconds: 60))?.code && both?["next"] as? String != both?["code"] as? String
              && both?["period"] as? Int == 30,
              "the browser gets the code after this one too, for when it runs out")
        // Save 2FA code: a page's QR, as a picture, read by the system's reader.
        func qrPNG(_ text: String) -> Data {
            let f = CIFilter(name: "CIQRCodeGenerator")!
            f.setValue(Data(text.utf8), forKey: "inputMessage")
            let big = f.outputImage!.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
            let padded = big.composited(over: CIImage(color: .white).cropped(to: big.extent.insetBy(dx: -40, dy: -40)))
            return CIContext().pngRepresentation(of: padded, format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())!
        }
        let setup = "otpauth://totp/X:samrivera?secret=JBSWY3DPEHPK3PXP&issuer=X"
        let fromQR = SetupCode.find(images: [qrPNG("https://example.com/not-a-code"), qrPNG(setup)], text: "", host: "x.com")
        let typed = SetupCode.find(images: [], text: "jbsw y3dp ehpk 3pxp", host: "x.com")
        check(fromQR?.secret == "JBSWY3DPEHPK3PXP" && fromQR?.issuer == "X" && fromQR?.account == "samrivera"
              && typed?.secret == "JBSWY3DPEHPK3PXP" && typed?.issuer == "x.com"
              && SetupCode.find(images: [qrPNG("https://example.com")], text: "", host: "x.com") == nil
              && SetupCode.find(images: [], text: "hello", host: "x.com") == nil,
              "Save 2FA code: the page's QR holding a setup link is read; a setup key typed in is named after the site")
        #endif
        do {
            let d = tmp.appendingPathComponent("ranked")
            try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
            let tier = QuickTier(url: d.appendingPathComponent("quick.bin"), key: SoftwareQuickKey(), auth: CountingAuth())
            try await tier.rebuild(entries: [b, c, o], session: SessionGrant(AuthGrant(context: nil)), recent: ["c"])
            let got = try await tier.get(site: "bank.com") ?? []
            check(got.map(\.username) == ["cy", "bob"] && got.map(\.recent) == [true, false],
                  "a locked Get lists the logins in Recent first, marked")
            let found = try await tier.find(site: "bank") ?? []
            check(found.first?.username == "cy" && found.first?.recent == true, "a typed Get lists Recent first too")
        }
        // Get held: only what the decoy vault shows, from its own store.
        do {
            let auth = CountingAuth()
            let dir = tmp.appendingPathComponent("decoy-get", isDirectory: true)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let tier = QuickTier(url: dir.appendingPathComponent("quick.bin"), key: SoftwareQuickKey(), auth: auth)
            let shown = EntryList.new(site: "shown.com", username: "jo", password: "s")
            let hidden = EntryList.new(site: "hidden.com", username: "jo", password: "h")
            try await tier.rebuild(entries: [shown, hidden], session: SessionGrant(AuthGrant(context: nil)), memo: QuickKeyMemo(),
                                   decoyIds: [shown.id])
            let inDecoy = try await tier.findDecoy(site: "shown.com")?.map(\.site)
            let notInDecoy = try await tier.findDecoy(site: "hidden.com")
            let everything = try await tier.findWithFiles(site: "hidden.com")?.map(\.site)
            check(inDecoy == ["shown.com"] && notInDecoy?.isEmpty == true && everything == ["hidden.com"],
                  "a decoy Get finds only what the decoy shows; Get finds everything")
            await tier.erase()
            check(!FileManager.default.fileExists(atPath: dir.appendingPathComponent("quick-decoy.bin").path),
                  "the decoy's store goes with the quick store")
        }

        let dir = tmp.appendingPathComponent("uses")
        let main = SharedContainer(dir: dir)
        let key = SoftwareQuickKey(), auth = CountingAuth()
        let quick = QuickTier(url: dir.appendingPathComponent("quick.bin"), key: key, auth: auth, activity: main)
        let own = try key.publicKey()
        for i in 0..<25 {
            try main.addUse(try sealUnsyncedNote(deviceKey: own, note: UnsyncedNote(site: "bank.com", username: "filler\(i)", kind: "used", at: 1)))
        }
        check(main.useNotes().count == SharedContainer.usesKept, "only the newest uses are kept")
        main.keepUses([])
        check(!FileManager.default.fileExists(atPath: main.usesURL.path), "no uses: no file")
        for (u, at) in [("cy", UInt64(100)), ("amy", 200), ("cy", 300), ("nobody", 400)] {
            try main.addUse(try sealUnsyncedNote(deviceKey: own, note: UnsyncedNote(site: "bank.com", username: u, kind: "used", at: at)))
        }
        let before = auth.count
        let used = await quick.takeUses(entries: all, session: SessionGrant())
        check(used == ["c": 300, "a": 200], "uses map to the vault's logins of that site and username, the latest of each")
        check(auth.count == before + 1 && !FileManager.default.fileExists(atPath: main.usesURL.path), "one approval; the uses are emptied")
    }

    /// Nothing that holds a secret prints it; a copied secret is marked for clipboard managers.
    static func secrecy() {
        let p = "hunter2-secret"
        let e = Entry(id: "1", host: "b.com", username: "zed", password: p, notes: p, quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let t = Totp(secret: p, issuer: "", account: "", digits: 6, period: 30, algorithm: .sha1)
        let held: [(String, Any)] = [
            ("Entry", e), ("Totp", t), ("ListRow", ListRow.entry(e)), ("ImportRow", ImportRow(password: p)),
            ("EmergencyForm", EmergencyForm.qr(passphrase: p)), ("array", [e]), ("optional", Optional(e) as Any),
            ("AgentFill", AgentFill(rotation: "r", form: "f", username: "u", current: p, new: p, code: p)),
        ]
        for (name, v) in held {
            var dumped = ""
            dump(v, to: &dumped)
            check(!"\(v)".contains(p) && !String(reflecting: v).contains(p) && !dumped.contains(p), "secrets: \(name) prints none")
        }
        #if os(macOS)
        let pb = NSPasteboard.withUniqueName()
        defer { pb.releaseGlobally() }
        Clipboard.put(p, secret: true, on: pb)
        check(pb.string(forType: .string) == p && pb.types?.contains(Clipboard.concealed) == true && pb.types?.contains(Clipboard.transient) == true,
              "clipboard: a secret is there, marked concealed")
        Clipboard.put("zed", secret: false, on: pb)
        check(pb.string(forType: .string) == "zed" && pb.types?.contains(Clipboard.concealed) == false, "clipboard: a username is not marked")
        #endif
    }
}
