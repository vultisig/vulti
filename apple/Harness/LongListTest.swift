// Long lists (docs/APP-UI.md "Long lists"): letter sections, site rows,
// Recent, and Recent kept in the vault's own slot on this device.
import Foundation

enum LongListTest {
    static func login(_ id: String, _ host: String, _ user: String) -> Entry {
        Entry(id: id, host: host, username: user, password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
    }

    static func file(_ id: String, _ label: String, _ folder: String) -> Entry {
        Entry(id: id, host: "", username: "", password: "", notes: "", quick: false, createdAt: 1, updatedAt: 1, deleted: false,
              file: FileRef(label: label, name: label + ".pdf", mime: "application/pdf", size: 1, blob: "", key: "", folder: folder))
    }

    /// The file explorer's folders (docs/APP-UI.md "Files").
    static func fileTree() {
        print("-- file folders")
        let fs = [file("1", "Lease", ""), file("2", "Return", "Taxes/2025"), file("3", "Receipt", "Taxes"),
                  file("4", "Old", "Taxes/2024")]
        let all = FileTree.folders(fs, extra: ["Photos"])
        check(all == ["Taxes", "Taxes/2025", "Taxes/2024", "Photos"], "folders: those files sit in, their parents, empty ones (\(all.sorted()))")
        check(FileTree.subfolders(of: "", in: all) == ["Photos", "Taxes"]
              && FileTree.subfolders(of: "Taxes", in: all) == ["Taxes/2024", "Taxes/2025"], "subfolders by name, one level")
        // Alike but for case: a small letter first (the same names as the desktop's LongListTest).
        let alike = ["ab", "aB", "Ab", "AB", "taxes", "Taxes", "TAXES"]
        check(FileTree.subfolders(of: "", in: Set(alike)) == alike, "folders alike but for case: a small letter first")
        check(FileTree.files(in: "", fs).map(\.id) == ["1"] && FileTree.files(in: "Taxes", fs).map(\.id) == ["3"],
              "files right inside a folder only")
        check(FileTree.count(in: "Taxes", fs) == 3 && FileTree.count(in: "Photos", fs) == 0, "a folder counts files at any depth")
        let renamed = FileTree.movedFiles(fs, from: "Taxes", to: "Tax")
        check(Set(renamed.map { $0.file!.folder }) == ["Tax", "Tax/2025", "Tax/2024"] && renamed.count == 3,
              "rename carries what is inside")
        let up = FileTree.movedFiles(fs, from: "Taxes/2025", to: FileTree.parent("Taxes/2025"))
        check(up.map(\.id) == ["2"] && up[0].file!.folder == "Taxes", "delete moves the files up one level")
        let top = FileTree.movedFiles(fs, from: "Taxes", to: "")
        check(Set(top.map { $0.file!.folder }) == ["", "2025", "2024"], "delete at the top keeps its subfolders")
        check(FileTree.moved("Taxes2", from: "Taxes", to: "X") == "Taxes2", "a folder that only starts with the name is not moved")
        check(FileTree.join("Taxes", " 2026 ") == "Taxes/2026" && FileTree.join("", "/") == "", "names come out clean")
        check(FileTree.search(fs, "2025").map(\.id) == ["2"], "search looks at folders too")

        // Names that only look the same (K and the Kelvin sign, Å and the Ångström sign, Ω and the
        // Ohm sign, ι and the Greek prosgegrammeni): two folders each, as on the other platforms.
        for (a, b) in [("K", "\u{212A}"), ("\u{C5}", "\u{212B}"), ("\u{3A9}", "\u{2126}"), ("\u{3B9}", "\u{1FBE}")] {
            func bytes(_ s: [String]) -> [[UInt8]] { s.map { Array($0.utf8) } }
            let two = [file("a", "One", a + "/x"), file("b", "Two", b)]
            let all = FileTree.folders(two, extra: [b + "/new"])
            check(Set(bytes(Array(all))) == Set(bytes([a, a + "/x", b, b + "/new"]))
                  && bytes(FileTree.subfolders(of: "", in: all)) == bytes([a, b]),
                  "\(a): both folders are listed, always in the same order")
            check(bytes(FileTree.subfolders(of: a, in: all)) == bytes([a + "/x"]) && bytes(FileTree.subfolders(of: b, in: all)) == bytes([b + "/new"]),
                  "\(a): each holds its own folders")
            check(FileTree.files(in: a, two).isEmpty && FileTree.files(in: b, two).map(\.id) == ["b"]
                  && FileTree.count(in: a, two) == 1 && FileTree.count(in: b, two) == 1, "\(a): and its own files")
            check(FileTree.movedFiles(two, from: a, to: "Z").map(\.id) == ["a"], "\(a): renaming one leaves the other")
            let same = FileTree.movedFiles(two, from: b, to: a)
            check(same.map(\.id) == ["b"] && bytes([same.first?.file?.folder ?? ""]) == bytes([a]), "\(a): one can take the other's name")
        }
        check(FileTree.parent("a/\u{301}b") == "a" && FileTree.name("a/\u{301}b") == "\u{301}b", "a name starting with an accent is still a name")

        print("-- notes in folders")
        let note = Items.new(kind: "note", title: "Tax plan", fields: [:], notes: "file in **April**", folder: " Taxes ")
        let card = Items.new(kind: "card", title: "Visa", fields: [:], notes: "", folder: "Taxes")
        check(note.item?.folder == "Taxes" && card.item?.folder == "", "only a note takes a folder, cleaned")
        let both = fs + [note, card]
        check(FileTree.files(in: "Taxes", both).map(\.id) == ["3", note.id] && FileTree.count(in: "Taxes", both) == 4,
              "a note sits in its folder beside the files, by label")
        check(FileTree.movedFiles([note], from: "Taxes", to: "Tax").first?.item?.folder == "Tax", "rename carries notes too")
        check(FileTree.search(both, "april").map(\.id) == [note.id], "a note is found by its text")
        check(Items.edited(note, title: "Tax plan", fields: [:], notes: "new").item?.folder == "Taxes", "an edit keeps the folder")
    }

    static func run() async throws {
        fileTree()
        print("-- long lists")
        check(EntryList.letter("éclair.fr") == "E" && EntryList.letter("Zoo") == "Z" && EntryList.letter("1password.com") == "#"
              && EntryList.letter("  ") == "#" && EntryList.letter("ßtore") == "S" || EntryList.letter("ßtore") == "#",
              "letters fold accents and case; anything else is #")
        let a1 = login("a1", "apple.com", "zoe"), a2 = login("a2", "Apple.com", "amy"), b = login("b", "bank.com", "me")
        let n = login("n", "9gag.com", "x"), e = login("e", "éclair.fr", "y")
        let file = Entry(id: "f", host: "", username: "", password: "", notes: "", quick: false, createdAt: 1, updatedAt: 1, deleted: false,
                         file: FileRef(label: "bank.com", name: "a.pdf", mime: "application/pdf", size: 1, blob: "", key: ""))
        let byName = EntryList.visible([a1, a2, b, n, e, file], query: "", sort: .name)
        let secs = EntryList.sections(byName)
        check(secs.map(\.letter) == ["#", "A", "B", "E"], "sections: # first, then A to Z (\(secs.map(\.letter)))")
        if case .site(let host, let logins)? = secs[1].rows.first {
            check(secs[1].rows.count == 1 && host.lowercased() == "apple.com" && logins.map(\.id) == ["a2", "a1"],
                  "two logins of one site are one row, by username")
        } else { check(false, "two logins of one site are one row, by username") }
        check(secs[2].rows.count == 2 && secs[2].rows.allSatisfy { if case .entry = $0 { true } else { false } },
              "a file titled like a site is not grouped with it")
        check(secs[3].rows.map(\.id) == ["e"], "é is under E")
        let ties = [login("t2", "Same.com", "bob"), login("t1", "same.com", "bob"), login("t3", "same.com", "Amy")]
        check(EntryList.visible(ties, query: "", sort: .name).map(\.id) == ["t3", "t1", "t2"],
              "name order: title, then user name, then id, all without case")
        let big = (0..<3000).map { login("b\($0)", "site\($0 % 1200).com", "user\($0)") }
        let t0 = Date()
        _ = EntryList.sections(EntryList.visible(big, query: "", sort: .name))
        let ms = Date().timeIntervalSince(t0) * 1000
        check(ms < 150, "3000 logins sort and section in \(Int(ms)) ms")
        let t1 = Date()
        let found = EntryList.visible(big, query: "site", sort: .name)
        let searchMs = Date().timeIntervalSince(t1) * 1000
        check(found.count == 3000 && searchMs < 150, "a search matching all 3000 logins in \(Int(searchMs)) ms")
        check(EntryList.flatFirst == 50 && EntryList.moreTitle(2950) == "Show 100 more of 2950" && EntryList.moreTitle(30) == "Show 30 more",
              "a flat list draws 50 rows, then Show more adds 100 at a time")

        var used: [String: UInt64] = [:]
        for (i, id) in ["a1", "b", "n", "e", "f", "a2"].enumerated() { used = EntryList.noting(used, id, at: UInt64(10 + i)) }
        check(HeldList([a1, a2, b, n, e, file]).view(shared: true, used: used).recent.map(\.id) == ["a2", "f", "e", "n", "b"], "Recent: newest first, at most 5")
        check(HeldList([a1, a2, b, n, e, file]).view(used: used).recent.map(\.id) == ["a2", "e", "n", "b", "a1"],
              "Recent keeps to the side open")
        for i in 0..<30 { used = EntryList.noting(used, "x\(i)", at: UInt64(100 + i)) }
        check(used.count == EntryList.recentKept && used["x29"] == 129 && used["a1"] == nil, "at most 20 kept, the newest")

        // Kept in the vault's own slot, written at lock, read at unlock.
        let m = Device("List Mac"), p = Device("List Phone")
        let vault = "long list"
        _ = try await setUp(vault, host: m, guests: [p], devices: 2)
        let s = try m.load(vault)!
        let before = m.slotFiles
        _ = m.store.noteUsed("a1", in: s, at: 5)
        _ = m.store.noteUsed("b", in: s, at: 6)
        let fresh = { VaultStore(dir: m.dir, secrets: MemorySecrets()) }
        let other = fresh()
        check(other.recent(try other.find(name: vault, key: m.key.provider(AuthGrant(context: nil))).vault!) == [:],
              "an open is not written at once")
        m.store.saveRecent(s)
        let again = fresh()
        let s2 = try again.find(name: vault, key: m.key.provider(AuthGrant(context: nil))).vault!
        check(again.recent(s2) == ["a1": 5, "b": 6], "written at lock, read back with the vault")
        check(m.slotFiles == before, "no file of its own: the slot files are the same")
        try again.save(s2)
        let third = fresh()
        check(third.recent(try third.find(name: vault, key: m.key.provider(AuthGrant(context: nil))).vault!) == ["a1": 5, "b": 6],
              "a save keeps it")
        let d = try m.find("not this vault").vault
        check(d.map { m.store.recent($0) } == [:], "the decoy vault has none of it")
    }
}

/// How long an unlock with a link takes on a long vault (`--bench [n]`).
enum BenchTest {
    static func run(_ n: Int) async throws {
        print("-- unlock of \(n) logins")
        let m = Device("Bench Mac"), p = Device("Bench Phone")
        _ = try await setUp("bench", host: m, guests: [p], devices: 2)
        func ms(_ t: Date) -> Int { Int(Date().timeIntervalSince(t) * 1000) }
        func both(_ pair: Pair, _ seconds: Double) async -> Bool {
            await eventually(seconds) {
                await pair.host.session.reconciled && pair.host.state.contents.entries.count >= n
                    && pair.guest.state.contents.entries.count >= n
            }
        }
        var pair = try await unlock(host: m, guest: p, vault: "bench")
        var t = Date()
        try await pair.host.saveAll((0..<n).map { LongListTest.login("b\($0)", "site\($0 % (n * 4 / 5)).com", "user\($0)") })
        print("   saved on the host in \(ms(t)) ms")
        t = Date()
        check(await both(pair, 300), "the first sync of \(n) logins reached the guest in \(ms(t)) ms")
        _ = await eventually(300) { !pair.host.state.quickBuilding && !pair.guest.state.quickBuilding }
        pair.lock()
        for round in 1...2 {
            t = Date()
            pair = try await unlock(host: m, guest: p, vault: "bench")
            let opened = ms(t)
            // Checked before waiting for anything: the list each device shows at once.
            let early = [pair.hostState.value, pair.guestState.value].map { $0?.contents.entries.count ?? -1 }
            let first = [pair.host.state.contents.entries.count, pair.guest.state.contents.entries.count]
            check(first == [n, n], "unlock \(round): each device lists its \(n) logins at once (\(first), reported \(early))")
            let ok = await both(pair, 300)
            let shown = ms(t)
            check(ok && shown < 3000, "unlock \(round): linked in \(opened) ms, both lists shown in \(shown) ms")
            pair.lock()
        }
    }
}
