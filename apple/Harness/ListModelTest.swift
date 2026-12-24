// The vault list: the core's (`list_model.rs`), which `HeldList` answers
// with, beside the one that was written in Swift (`ListBefore`), whichever is
// built in. Both list every ordinary vault alike; where they were made to
// differ (docs/APP-UI.md "The list") both answers are here.
import Foundation

enum ListModelTest {
    private static let titles = ["Bank", "zoo", "Élan", "Иван", "Ωmega", "한국", "10", "🫨", "tax return"]
    private static let files = ["bank", "apple", "zoo", "taxes", "passport"]
    private static let hosts = ["bank.com", "www.bank.com", "login.bank.com", "bbc.co.uk", "apple.com", "Apple.com", "10.0.0.1", "localhost",
                                "acme.okta.com", "foreflight.com", "", "zoo.example"]
    private static let users = ["", "Bob", "bob", " bob", "amy@mail.example", "élan"]
    private static let folders = ["", "Taxes", "Taxes/2024", "taxes", "Photos/Trips"]

    private static func entry(_ i: Int, _ r: inout Seeded) -> Entry {
        let at = UInt64.random(in: 1...5, using: &r)
        var e = Entry(id: String(format: "e%02d", i), host: "", username: "", password: "", notes: ["", "a note", "Bank papers"].randomElement(using: &r)!,
                      quick: false, createdAt: at, updatedAt: at + UInt64.random(in: 0...2, using: &r), deleted: false)
        switch Int.random(in: 0..<6, using: &r) {
        case 0:
            e.file = FileRef(label: files.randomElement(using: &r)!, name: "\(files.randomElement(using: &r)!).pdf", mime: "", size: 10, blob: "b", key: "k",
                             folder: folders.randomElement(using: &r)!)
        case 1:
            let kind = ["card", "identity", "wifi", "note", "secret", "ssh"].randomElement(using: &r)!
            let title = kind == "note" ? files.randomElement(using: &r)! : Bool.random(using: &r) ? "" : titles.randomElement(using: &r)!
            e.item = Item(kind: kind, title: title, fields: kind == "wifi" ? ["ssid": "Home 5G", "password": "secret"] : [:],
                          folder: kind == "note" ? folders.randomElement(using: &r)! : "")
        default:
            e.host = hosts.randomElement(using: &r)!
            e.username = users.randomElement(using: &r)!
            e.password = "p"
            e.label = ["", "work", "other", "Kids", "Boat"].randomElement(using: &r)!
            if Int.random(in: 0..<6, using: &r) == 0 { e.retiredAt = at }
            let way: (String, String)? = [nil, nil, nil, ("sms", "+1 555 0100"), ("email", "Me@mail.example"), ("app", "Phone")].randomElement(using: &r)!
            if let way { e.secondFactor = SecondFactor(method: way.0, detail: way.1) }
        }
        return e
    }

    static func run() {
        print("-- the list, by the core and by the Swift there was")
        var r = Seeded(state: 3)
        var differ: [String] = []
        for n in 0..<2_000 {
            let v = (0..<Int.random(in: 0..<30, using: &r)).map { entry($0, &r) }
            let list = HeldList(v), index = EntryIndex(entries: v, words: [:])
            let query = ["", "", " ", "bank", "BANK.C", "é", "555 01", "5550100", "10", "a", "home", "zz", "papers"].randomElement(using: &r)!
            let sort = EntrySort.allCases.randomElement(using: &r)!, filter = EntryFilter.allCases.filter { $0 != .files && $0 != .notes }.randomElement(using: &r)!
            let factor = filter == .codes ? (ListBefore.shownWays(v) + [nil]).randomElement(using: &r)! : nil
            let some = Set(v.filter { _ in Bool.random(using: &r) }.map(\.id))
            let shared = Int.random(in: 0..<3, using: &r) == 0
            // What is shared is never retired.
            let only: Set<String>? = shared ? some.filter { id in v.first { $0.id == id }!.retiredAt == 0 } : Bool.random(using: &r) ? some : nil
            let used = Dictionary(uniqueKeysWithValues: v.shuffled(using: &r).prefix(7).map { ($0.id, UInt64.random(in: 0..<9, using: &r)) })
            func told(_ what: String, _ a: some Equatable, _ b: some Equatable) {
                if "\(a)" != "\(b)" { differ.append("\(what) \(n) \"\(query)\" \(sort) \(filter)") }
            }
            let old = ListBefore.view(list, query: query, sort: sort, filter: filter, factor: factor, only: only, shared: shared, used: used)
            let new = list.byCore(query: query, sort: sort, filter: filter, factor: factor, only: only, shared: shared, used: used)
            told("rows", old.visible.map(\.id), new.visible.map(\.id))
            told("flat", old.flat.map(\.id), new.flat.map(\.id))
            told("recent", old.recent.map(\.id), new.recent.map(\.id))
            told("sections", rows(old), rows(new))
            told("the rest", [old.long, old.hasFiles, old.retired, old.recentIds == new.recentIds], [new.long, new.hasFiles, new.retired, true])
            told("letters", old.letters, new.letters)
            told("kinds", old.kinds.map { "\($0.kind) \($0.count)" }, new.kinds.map { "\($0.kind) \($0.count)" })
            for few in [3, 50] {
                told("groups", old.groups(first: few).map { [$0.name] + $0.entries.map(\.id) }, new.groups(first: few).map { [$0.name] + $0.entries.map(\.id) })
            }
            told("ways", ListBefore.ways(list, only: only).map { "\($0.way) \($0.count)" }, list.waysByCore(only: only).map { "\($0.way) \($0.count)" })
            let site = EntryList.rootKey(hosts.randomElement(using: &r)!)
            told("site \(site)", ListBefore.siteLogins(list.listed, site: site, used: used).map(\.id), numbers(index.site(host: site, used: used)).map { v[$0].id })

            let extra = folders.filter { _ in Int.random(in: 0..<4, using: &r) == 0 }.filter { !$0.isEmpty }
            let all = FolderPaths(index.folders(extra: extra))
            told("folders", ListBefore.folders(v, extra: extra) == all, true)
            told("folder order", all.sorted(by: ListBefore.before), foldersInOrder(paths: Array(all)))
            told("files found", ListBefore.search(v, query).map(\.id), numbers(index.filesFound(query: query)).map { v[$0].id })
            for f in folders {
                told("inside \(f)", ListBefore.subfolders(of: f, in: all), foldersInside(folder: f, paths: Array(all)))
                told("files in \(f)", ListBefore.files(in: f, v).map(\.id), numbers(index.filesIn(folder: f)).map { v[$0].id })
                told("count in \(f)", ListBefore.count(in: f, v), Int(index.countIn(folder: f)))
                told("moved \(f)", ListBefore.movedFiles(v, from: f, to: "Old/" + f).map { $0.id + FileTree.folder($0)! },
                     index.moved(from: f, to: "Old/" + f).map { v[Int($0.row)].id + $0.folder })
                told("path \(f)", ListBefore.moved("Taxes/2024", from: f, to: "x"), folderMoved(path: "Taxes/2024", from: f, to: "x"))
                told("named \(f)", ListBefore.named("a/" + f, in: "Taxes", taken: all, renaming: nil) ?? "-",
                     folderNamed(parent: "Taxes", name: "a/" + f, taken: Array(all), same: nil) ?? "-")
            }
        }
        check(differ.isEmpty, "2,000 vaults listed alike by both (\(differ.count) differ: \(differ.prefix(5)))")
        check([0, 999, 1000, 999_499, 999_500, 3_950_000, 1_249_999, 5_000_000_000].allSatisfy { ListBefore.fileSize($0) == coreFileSize($0) }
              && ["a.pdf", "a", "a.", "a.tar.gz"].allSatisfy { ListBefore.fileType($0) == fileType(name: $0) }, "files are called alike")

        // Where they were made to differ: the Swift's answer, then the core's.
        for (title, was, now) in [("\u{85}bank", "#", "B"), ("\u{FEFF}bank", "#", "B"), ("\u{1C}bank", "#", "B"), ("\u{200B}bank", "B", "B"), ("\u{1E9E}", "S", "S")] {
            let a = ListBefore.letter(title), b = titleLetter(title: title)
            check(a == was && b == now, "a title of \(title.unicodeScalars.map { String($0.value, radix: 16) }) is under \(now), was under \(was)")
        }
        func order(_ names: [String]) -> ([String], [String]) { (names.sorted(by: ListBefore.before), foldersInOrder(paths: names)) }
        let numbers = order(["Year 9", "Year 10"]), accents = order(["Zoo", "École", "Eve"])
        check(numbers.0 == ["Year 9", "Year 10"] && accents.0 == ["École", "Eve", "Zoo"], "folders as the Mac's Finder sorts them, before")
        check(numbers.1 == ["Year 10", "Year 9"] && accents.1 == ["Eve", "Zoo", "École"], "folders by their letters now, on every device alike")
        check(HeldList([]).view().visible.isEmpty && HeldList([]).view().sections.isEmpty, "an empty vault is an empty list")
    }

    private static func rows(_ r: ListRows) -> [String] {
        r.sections.map { s in
            s.letter + s.rows.map { row in
                switch row {
                case .entry(let e): " \(e.id)"
                case .site(let host, let logins): " \(host)(\(logins.map(\.id).joined(separator: ",")))"
                }
            }.joined()
        }
    }
    private static func numbers(_ d: Data) -> [Int] {
        stride(from: 0, to: d.count, by: 4).map { i in (0..<4).reduce(0) { $0 | Int(d[d.startIndex + i + $1]) << (8 * $1) } }
    }

    // MARK: `--list-time`

    /// What a change of the vault and a key press cost, core and Swift:
    /// medians of nine, on a real vault (build with -O and the release core).
    static func time() throws {
        func median(_ f: () -> Void) -> Double {
            for _ in 0..<3 { f() }
            return (0..<9).map { _ in
                let t = DispatchTime.now().uptimeNanoseconds
                f()
                return Double(DispatchTime.now().uptimeNanoseconds - t) / 1e6
            }.sorted()[4]
        }
        var r = Seeded(state: 5)
        let ids: [UInt8] = [1, 2, 3]
        let setup = try ids.map { try SetupSession(deviceId: $0, context: Data(repeating: 7, count: 32)) }
        let dealings = try setup.map { try $0.dealing() }
        let shares = try ids.map { me in
            try setup[Int(me) - 1].finalize(dealings: dealings, sharesForMe: Dictionary(uniqueKeysWithValues: try zip(ids, setup).map { ($0, try $1.shareFor(recipient: me)) }))
        }
        for n in [1_000, 10_000] {
            let vault = try Vault.create(share: shares[0])
            let c = try vault.unlockChallenge()
            let unlocked = try vault.unlock(publicShares: shares[0].publicShares(), partials: [try shares[0].partialUnlock(challenge: c), try shares[1].partialUnlock(challenge: c)])
            let log = VaultLog()
            for i in 0..<n {
                let at = UInt64.random(in: 1..<100_000, using: &r)
                var e = Entry(id: String(format: "%016llx%016llx", r.next(), r.next()), host: "", username: "", password: "", notes: "", quick: false,
                              createdAt: at, updatedAt: 100_000, deleted: false)
                switch i % 12 {
                case 0: e.file = FileRef(label: "\(files.randomElement(using: &r)!) \(i)", name: "\(i).pdf", mime: "", size: 10, blob: "b\(i)", key: "k", folder: folders.randomElement(using: &r)!)
                case 1: e.item = Item(kind: ["card", "note", "wifi"].randomElement(using: &r)!, title: "\(titles.randomElement(using: &r)!) \(i)", fields: [:], folder: "")
                default:
                    e.host = "site\(Int.random(in: 0..<n, using: &r)).com"
                    e.username = "user\(Int.random(in: 0..<(n / 4), using: &r))@mail.example"
                    e.password = "p"
                    e.label = ["", "work", "home"].randomElement(using: &r)!
                }
                _ = log.add(sealed: try unlocked.sealEntry(vault: vault, entry: e))
            }
            let contents = try unlocked.reconcile(vault: vault, log: log, now: 200_000)
            precondition(contents.entries.count > n * 9 / 10)
            let list = HeldList(contents)
            func line(_ what: String, _ core: () -> Void, _ swift: () -> Void) {
                print(String(format: "time %d entries, %@: core %.2f ms, Swift %.2f ms", n, what, median(core), median(swift)))
            }
            func new(_ l: HeldList, _ q: String, _ s: EntrySort) { _ = l.byCore(query: q, sort: s, filter: .all, factor: nil, only: nil, shared: false, used: [:]) }
            func old(_ l: HeldList, _ q: String, _ s: EntrySort) { _ = ListBefore.view(l, query: q, sort: s, filter: .all, factor: nil, only: nil, shared: false, used: [:]) }
            line("a change: the index and the first list", { new(HeldList(contents), "", .name) }, { old(HeldList(contents), "", .name) })
            // Another search before each, so the core does not answer with the last one's rows.
            for (q, s) in [("", .name), ("s", .name), ("si", .name), ("site12", .name), ("zz", .name), ("", .newest), ("", .label), ("", .username)] as [(String, EntrySort)] {
                line("\"\(q)\" by \(s.rawValue)", { new(list, "\u{1}", s); new(list, q, s) }, { old(list, q, s) })
            }
            let word = "site12.com"
            line("\"\(word)\" letter by letter, all ten", { for i in 1...word.count { new(list, String(word.prefix(i)), .name) } },
                 { for i in 1...word.count { old(list, String(word.prefix(i)), .name) } })
        }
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
}
