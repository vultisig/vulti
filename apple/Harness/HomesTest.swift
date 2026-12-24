// Homes (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"): a device in two
// vaults. Two devices of their own, each with two homes; "alpha" in their
// first homes and "beta" in their second.
import Foundation
import Network

enum HomesTest {
    /// Every file under `dir`, by path, with its bytes.
    static func files(_ dir: URL) -> [String: Data] {
        var out: [String: Data] = [:]
        let fm = FileManager.default
        for rel in fm.enumerator(atPath: dir.path)?.allObjects as? [String] ?? [] {
            var isDir: ObjCBool = false
            let path = dir.appendingPathComponent(rel).path
            guard fm.fileExists(atPath: path, isDirectory: &isDir), !isDir.boolValue, let d = fm.contents(atPath: path) else { continue }
            out["/" + rel] = d
        }
        return out
    }

    static func exists(_ u: URL) -> Bool { FileManager.default.fileExists(atPath: u.path) }

    static func run() async throws {
        try await moveIn()
        try moveCutShort()
        try moveKilled()
        try await twoRoots()
        try await round3()
        try await round4()
        try await asksByVault()
        try await twoHomes()
    }

    /// The app's own root and the App Group root, apart (as on a phone and
    /// a Mac): `Homes(dir:shared:)` for the app, `Homes(shared:)` for an
    /// extension.
    static func twoRoots() async throws {
        print("-- homes: two roots (the app's own and the App Group's)")
        let fm = FileManager.default
        func roots(_ name: String) throws -> (URL, URL) {
            let a = tmp.appendingPathComponent("roots-\(name)-app"), g = tmp.appendingPathComponent("roots-\(name)-group")
            try fm.createDirectory(at: a, withIntermediateDirectories: true)
            try fm.createDirectory(at: g, withIntermediateDirectories: true)
            return (a, g)
        }
        func put(_ text: String, _ u: URL) throws {
            try fm.createDirectory(at: u.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data(text.utf8).write(to: u)
        }
        func text(_ u: URL) -> String? { (try? Data(contentsOf: u)).map { String(decoding: $0, as: UTF8.self) } }
        /// Home `n` as one that holds a vault: a slot file in the app's root, public bytes and a locked save in the group's.
        func vault(_ name: String, _ a: URL, _ g: URL, _ n: Int) throws {
            try put("share of \(name)", Homes.folder(a, n).appendingPathComponent("slots/slot-\(name)"))
            try put("vault \(name)", Homes.folder(g, n).appendingPathComponent("vault.bin"))
            try put("save of \(name)", Homes.folder(g, n).appendingPathComponent("inbox/save-\(name)"))
            try put("quick of \(name)", Homes.folder(g, n).appendingPathComponent("quick.bin"))
        }

        // [P3] An extension that starts before the app has moved the group root in, and one that starts mid-move.
        let (a1, g1) = try roots("ext")
        try put("share", a1.appendingPathComponent("slots/aa"))
        try put("old vault", g1.appendingPathComponent("vault.bin"))
        try put("old save", g1.appendingPathComponent("inbox/s1"))
        try put("old quick", g1.appendingPathComponent("quick.bin"))
        let before = files(g1)
        let ext = Homes(shared: g1, secrets: MemorySecrets())
        let made = Box<Bool>()
        check(ext.needsApp && files(g1).filter { $0.key != "/homes.lock" } == before && !exists(Homes.homesDir(g1))
              && ActiveQuick(ext, tier: { _ in made.value = true; return nil }) == nil && made.value != true,
              "[P3] an extension that starts before the app moves nothing in the App Group root, makes no folder there and reads nothing (Open Vulti first)")
        // Mid-move: the app has moved one name and not the others; no marker yet.
        try fm.createDirectory(at: Homes.folder(g1, 0), withIntermediateDirectories: true)
        try fm.moveItem(at: g1.appendingPathComponent("vault.bin"), to: Homes.folder(g1, 0).appendingPathComponent("vault.bin"))
        let mid = files(g1)
        let extMid = Homes(shared: g1, secrets: MemorySecrets())
        check(extMid.needsApp && files(g1) == mid && ActiveQuick(extMid, tier: { _ in made.value = true; return nil }) == nil && made.value != true,
              "[P3] an extension that starts in the middle of the app's move moves nothing and reads nothing")
        let app1 = Homes(dir: a1, secrets: MemorySecrets(), shared: g1)
        check(exists(Homes.movedURL(a1)) && exists(Homes.movedURL(g1)) && text(Homes.folder(g1, 0).appendingPathComponent("inbox/s1")) == "old save"
              && text(Homes.folder(g1, 0).appendingPathComponent("vault.bin")) == "old vault" && text(Homes.folder(a1, 0).appendingPathComponent("slots/aa")) == "share"
              && !exists(g1.appendingPathComponent("inbox")) && !exists(g1.appendingPathComponent("quick.bin")) && !app1.storageUnread,
              "the app moves both roots in and marks each (homes/moved)")
        let extAfter = Homes(shared: g1, secrets: MemorySecrets())
        check(!extAfter.needsApp && extAfter.count == 1 && extAfter.front.main.vaultBytes() == Data("old vault".utf8),
              "after that an extension reads the home")

        // [P3] What the move left at a root (a name the home already had) is never moved into a later homes/0.
        let (a2, g2) = try roots("left")
        try vault("first", a2, g2, 0)
        try put("left behind quick", g2.appendingPathComponent("quick.bin"))
        try put("left behind save", g2.appendingPathComponent("inbox/save-first"))
        let h2 = Homes(dir: a2, secrets: MemorySecrets(), shared: g2)
        check(text(g2.appendingPathComponent("quick.bin")) == "left behind quick" && text(Homes.folder(g2, 0).appendingPathComponent("quick.bin")) == "quick of first"
              && exists(Homes.movedURL(g2)),
              "a file whose name the home already has stays at the root, and the move is marked done")
        let second = try h2.addNew()
        try vault("second", a2, g2, second.number)
        h2.keep(second)
        let secondFiles = files(Homes.folder(g2, 1))
        h2.remove(h2.home(0)!)
        check(!exists(g2.appendingPathComponent("quick.bin")) && !exists(g2.appendingPathComponent("inbox")) && !exists(Homes.folder(g2, 0))
              && files(Homes.folder(g2, 1)) == secondFiles && h2.count == 1 && h2.front.number == 1,
              "[P3] Delete vault of the vault that was in homes/0 removes what that vault left at the root; the other home is untouched")
        // (+) makes homes/0 again, for a third vault.
        let third = try h2.addNew()
        try vault("third", a2, g2, third.number)
        h2.keep(third)
        // An older build of an extension, or anything else, leaves a per-home name at the root again.
        try put("stray quick", g2.appendingPathComponent("quick.bin"))
        try put("stray save", g2.appendingPathComponent("inbox/stray-save"))
        let thirdFiles = files(Homes.folder(g2, 0))
        let h2again = Homes(dir: a2, secrets: MemorySecrets(), shared: g2)
        check(third.number == 0 && files(Homes.folder(g2, 0)) == thirdFiles && text(Homes.folder(g2, 0).appendingPathComponent("quick.bin")) == "quick of third"
              && files(Homes.folder(g2, 1)) == secondFiles && h2again.count == 2,
              "[P3] a later start moves nothing from the root into the homes/0 that now holds another vault (\(files(Homes.folder(g2, 0)).count) files there, \(thirdFiles.count) before)")

        // [P2] A removal that fails at the App Group root: the other home's files are never the price.
        let (a3, g3) = try roots("fail")
        _ = Homes(dir: a3, secrets: MemorySecrets(), shared: g3)
        try vault("one", a3, g3, 0)
        let h3 = Homes(dir: a3, secrets: MemorySecrets(), shared: g3)
        let other3 = try h3.addNew()
        try vault("two", a3, g3, other3.number)
        h3.keep(other3)
        let twoApp = files(Homes.folder(a3, 1)), twoGroup = files(Homes.folder(g3, 1))
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: Homes.homesDir(g3).path)
        h3.remove(h3.home(0)!)
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: Homes.homesDir(g3).path)
        check(exists(Homes.folder(g3, 0)) && !exists(Homes.folder(a3, 0)) && exists(Homes.homesDir(a3).appendingPathComponent("removing"))
              && h3.count == 1 && h3.front.number == 1,
              "[P2] the removed home's folder could not be removed at the App Group root: the note stays, and the other home is the one home, still homes/1")
        check(files(Homes.folder(a3, 1)) == twoApp && files(Homes.folder(g3, 1)) == twoGroup,
              "[P2] the other vault's files at both roots are byte for byte unchanged")
        let h3again = Homes(dir: a3, secrets: MemorySecrets(), shared: g3)
        check(!exists(Homes.folder(g3, 0)) && !exists(Homes.homesDir(a3).appendingPathComponent("removing"))
              && files(Homes.folder(a3, 1)) == twoApp && files(Homes.folder(g3, 1)) == twoGroup
              && h3again.count == 1 && h3again.front.number == 1 && h3again.front.main.vaultBytes() == Data("vault two".utf8),
              "[P2] the next start finishes the removal and leaves the other vault's files at both roots as they were")
        // A folder at the App Group root with none in the app's own root (what a failed rename of an
        // earlier build could leave): it holds a vault's public bytes and a locked save, and is never removed at a start.
        let (a4, g4) = try roots("orphan")
        _ = Homes(dir: a4, secrets: MemorySecrets(), shared: g4)
        try vault("kept", a4, g4, 0)
        try put("vault lone", Homes.folder(g4, 1).appendingPathComponent("vault.bin"))
        try put("save lone", Homes.folder(g4, 1).appendingPathComponent("inbox/save-lone"))
        let lone = files(Homes.folder(g4, 1))
        let h4 = Homes(dir: a4, secrets: MemorySecrets(), shared: g4)
        check(files(Homes.folder(g4, 1)) == lone && h4.count == 1 && h4.front.number == 0,
              "[P2] a start never removes a folder at the App Group root that holds a vault's public bytes or a locked save, though the app's root has none (\(files(Homes.folder(g4, 1)).count) of \(lone.count) files left)")
        try put("x", Homes.folder(g4, 1).appendingPathComponent("empty-marker"))
        try fm.removeItem(at: Homes.folder(g4, 1).appendingPathComponent("vault.bin"))
        try fm.removeItem(at: Homes.folder(g4, 1).appendingPathComponent("inbox/save-lone"))
        _ = Homes(dir: a4, secrets: MemorySecrets(), shared: g4)
        check(!exists(Homes.folder(g4, 1)), "one that holds neither is cleared away")

        // [P5] (+): the key share was saved in the new home and its public bytes could not be written.
        let giver = Device("Homes P5 Giver"), giverPeer = Device("Homes P5 Peer")
        try await setUp("epsilon", host: giver, guests: [giverPeer], devices: 2)
        let stored = try giver.load("epsilon")!
        let (a5, g5) = try roots("half")
        _ = Homes(dir: a5, secrets: MemorySecrets(), shared: g5)
        try vault("mine", a5, g5, 0)
        let h5 = Homes(dir: a5, secrets: MemorySecrets(), shared: g5)
        let new5 = try h5.addNew()
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: Homes.folder(g5, 1).path)
        let saveError = await thrown { try new5.store.save(stored) }
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: Homes.folder(g5, 1).path)
        check(!new5.store.hasVault && new5.main.vaultBytes() == nil && h5.newHoldsVault(new5),
              "[P5] the share is in the new home's slot and the vault's public bytes are not there (the save: \(saveError.map { "\($0)" } ?? "no error"))")
        h5.discardNew()
        check(h5.count == 2 && exists(Homes.folder(a5, 1).appendingPathComponent("slots")) && h5.newHoldsVault(new5),
              "[P5] such a home is not thrown away as an unfinished one: its slot holds the only copy of the share (\(h5.count) homes)")
        let storedMark = ShareOps.mark(try stored.vault.toBytes())
        check(new5.store.publishIfMissing(stored) && new5.store.hasVault && new5.mark == storedMark,
              "[P5] the public bytes are written at the next try, and the home has its vault")
        let h5again = Homes(dir: a5, secrets: MemorySecrets(), shared: g5)
        check(h5again.count == 2 && !h5again.isNew(h5again.home(1)!), "and a start keeps it")
    }

    /// Files for every name an earlier version could have at a root, the
    /// app's own and the App Group's, each with bytes of its own.
    private static func oldDevice(_ name: String) throws -> (URL, URL) {
        let fm = FileManager.default
        let app = tmp.appendingPathComponent("\(name)-app"), group = tmp.appendingPathComponent("\(name)-group")
        for (root, names) in [(app, Homes.perHome.prefix(3)), (group, Homes.perHome.dropFirst(3))] {
            try fm.createDirectory(at: root, withIntermediateDirectories: true)
            for n in names {
                let u = root.appendingPathComponent(n)
                if ["slots", "blobs", "inbox", "member"].contains(n) {
                    try fm.createDirectory(at: u.appendingPathComponent("deep"), withIntermediateDirectories: true)
                    for f in ["one", "two", "deep/three"] { try Data("\(n) \(f)".utf8).write(to: u.appendingPathComponent(f)) }
                } else {
                    try Data("bytes of \(n)".utf8).write(to: u)
                }
            }
            try Data("the device's own".utf8).write(to: root.appendingPathComponent("device-name"))
        }
        return (app, group)
    }

    /// The files a start leaves, but for the lock and the colour's file (a
    /// home with none is shown in its default colour).
    private static func afterStart(_ root: URL) -> [String: Data] {
        files(root).filter { !["/homes.lock", "/homes/0/home.json"].contains($0.key) }
    }

    /// The move of a device of the earlier version, cut after every one of
    /// its steps: the next start ends where one that ran through does.
    static func moveCutShort() throws {
        print("-- homes: the move into homes/0, cut after every step")
        let fm = FileManager.default
        let (wholeApp, wholeGroup) = try oldDevice("cut-none")
        let before = [files(wholeApp), files(wholeGroup)]
        _ = Homes(dir: wholeApp, secrets: MemorySecrets(), shared: wholeGroup)
        let whole = [afterStart(wholeApp), afterStart(wholeGroup)]
        check(zip(before, whole).allSatisfy { b, w in
            b.allSatisfy { w[($0.key == "/device-name" ? "" : "/homes/0") + $0.key] == $0.value } && w.count == b.count + 1
        }, "a move that runs through leaves every file in homes/0, byte for byte, and homes/moved (\(before[0].count) and \(before[1].count) files)")

        // The steps of `Homes.moveIn` at one root, in its order.
        func steps(_ root: URL) -> [() throws -> Void] {
            let zero = Homes.folder(root, 0)
            var out: [() throws -> Void] = [
                { try fm.createDirectory(at: Homes.homesDir(root), withIntermediateDirectories: false) },
                { try fm.createDirectory(at: zero, withIntermediateDirectories: false) },
            ]
            for n in Homes.perHome where exists(root.appendingPathComponent(n)) {
                out.append { try fm.moveItem(at: root.appendingPathComponent(n), to: zero.appendingPathComponent(n)) }
            }
            out.append { try Wire.json(["v": 1, "colour": "gold"]).write(to: zero.appendingPathComponent("home.json")) }
            out.append { try Data().write(to: Homes.movedURL(root)) }
            return out
        }
        let count = steps(wholeApp).count + steps(wholeGroup).count + Homes.perHome.count
        for cut in 0...count {
            let (app, group) = try oldDevice("cut-\(cut)")
            let all = steps(app) + steps(group)
            if cut == 0 { check(all.count == count, "every name moves in a step of its own (\(count) steps over the two roots)") }
            for s in all.prefix(cut) { try s() }
            // An extension that starts first moves nothing and removes nothing.
            let left = files(group)
            _ = Homes(shared: group, secrets: MemorySecrets())
            let untouched = files(group).filter { $0.key != "/homes.lock" } == left.filter { $0.key != "/homes.lock" }
            let h = Homes(dir: app, secrets: MemorySecrets(), shared: group)
            let now = [afterStart(app), afterStart(group)]
            let fine = untouched && now == whole && !h.storageUnread && h.count == 1 && h.front.number == 0 && h.colour(of: h.front) == .gold
            _ = Homes(dir: app, secrets: MemorySecrets(), shared: group)
            let stays = [afterStart(app), afterStart(group)] == whole
            if !fine || !stays || cut == count {
                check(fine && stays, "cut after any of the \(count) steps, the next start ends as one that ran through, and the start after it changes nothing (step \(cut))")
            }
            try fm.removeItem(at: app)
            try fm.removeItem(at: group)
        }
    }

    /// `VultiHarness --move-in <app> <group>`: one start, in a process of its own that `moveKilled` kills.
    static func moveChild(_ app: String, _ group: String) {
        _ = Homes(dir: URL(fileURLWithPath: app), secrets: MemorySecrets(), shared: URL(fileURLWithPath: group))
    }

    /// The real move, killed while it runs: thousands of files join the
    /// folders `homes/0` already has, so each is a step of its own.
    static func moveKilled() throws {
        print("-- homes: the move into homes/0, its process killed")
        let fm = FileManager.default
        let many = 1500
        var midway = 0
        for (i, at) in [("slots", 0.01), ("slots", 0.5), ("blobs", 0.1), ("blobs", 0.6), ("inbox", 0.2), ("inbox", 0.7)].enumerated() {
            let (app, group) = try oldDevice("killed-\(i)")
            let roots = ["slots": app, "blobs": app, "inbox": group]
            for (n, root) in roots {
                for f in 0..<many { try Data("\(n) \(f)".utf8).write(to: root.appendingPathComponent("\(n)/f\(f)")) }
                try fm.createDirectory(at: Homes.folder(root, 0).appendingPathComponent(n), withIntermediateDirectories: true)
            }
            let before = [files(app), files(group)]
            let watched = roots[at.0]!.appendingPathComponent(at.0).path
            let child = Process()
            child.executableURL = Bundle.main.executableURL
            child.arguments = ["--move-in", app.path, group.path]
            try child.run()
            while child.isRunning, let left = try? fm.contentsOfDirectory(atPath: watched).count, Double(left) > Double(many) * (1 - at.1) {}
            kill(child.processIdentifier, SIGKILL)
            child.waitUntilExit()
            let cut = !exists(Homes.movedURL(group))
            if cut && [app, group].contains(where: { files($0).keys.contains { $0.hasPrefix("/homes/0/") } }) { midway += 1 }
            let h = Homes(dir: app, secrets: MemorySecrets(), shared: group)
            let now = [afterStart(app), afterStart(group)]
            let fine = zip(before, now).allSatisfy { b, a in
                b.allSatisfy { a[($0.key == "/device-name" ? "" : "/homes/0") + $0.key] == $0.value } && a.count == b.count + 1
            }
            check(fine && !h.storageUnread && h.count == 1 && h.front.number == 0,
                  "killed \(cut ? "in the middle" : "after its end") (\(at.0)): the next start has every file in homes/0, byte for byte")
            try fm.removeItem(at: app)
            try fm.removeItem(at: group)
        }
        check(midway > 0, "the kill came in the middle of the move in \(midway) of 6 runs")
    }

    /// What an earlier version kept at the root moves into `homes/0`, once,
    /// and a move cut short is finished.
    static func moveIn() async throws {
        print("-- homes: the move into homes/0")
        let fm = FileManager.default
        // A device of the earlier version: everything at its root.
        let old = Device("Homes Old"), peer = Device("Homes Old Peer")
        try await setUp("legacy", host: old, guests: [peer], devices: 2)
        try await old.quick.lockedAdd(EntryList.new(site: "old.example", username: "o", password: "old-pw"), main: old.store.main)
        let before = files(old.dir)
        let saves = old.store.main.inboxEntries().count
        // What the device keeps once stays at the root.
        try Data("Old Mac".utf8).write(to: old.dir.appendingPathComponent("device-name"))
        check(before.keys.contains { $0.hasPrefix("/slots/") } && before["/vault.bin"] != nil && saves == 1,
              "before: slots, vault.bin and a locked save at the root (\(before.keys.sorted().map { $0.count > 24 ? String($0.prefix(24)) : $0 }), \(saves) saves)")
        let homes = Homes(dir: old.dir, secrets: MemorySecrets())
        let after = files(old.dir)
        check(homes.count == 1 && homes.front.number == 0 && !exists(old.dir.appendingPathComponent("slots"))
              && !exists(old.dir.appendingPathComponent("vault.bin")) && !exists(old.dir.appendingPathComponent("inbox")),
              "one home, in front, and nothing per-home left at the root")
        check(before.allSatisfy { after["/homes/0" + $0.key] == $0.value },
              "every file is in homes/0 under the same name, byte for byte (\(before.count) files)")
        check(exists(old.dir.appendingPathComponent("device-name")) && !exists(Homes.folder(old.dir, 0).appendingPathComponent("device-name")),
              "the device's name stays at the root")
        check(homes.colour(of: homes.front) == .gold && after["/homes/0/home.json"] != nil, "home 0 is gold (home.json)")
        let moved = Device("Homes Old", home: homes.front, like: old)
        check(try moved.load("legacy")?.deviceId == 1 && moved.store.hasVault && moved.store.main.inboxEntries().count == 1,
              "the vault opens from its home by its name, with its locked save")
        check(exists(Homes.movedURL(old.dir)) && (try? Data(contentsOf: Homes.movedURL(old.dir)))?.isEmpty == true,
              "the move that ran to its end is marked: homes/moved, plain and empty")
        // A move cut short (it wrote no marker): a per-home name still at the root beside homes/0.
        try fm.removeItem(at: Homes.movedURL(old.dir))
        let stray = old.dir.appendingPathComponent("inbox")
        try fm.createDirectory(at: stray, withIntermediateDirectories: true)
        try Data("late".utf8).write(to: stray.appendingPathComponent("late-save"))
        try Data("old".utf8).write(to: old.dir.appendingPathComponent("quick.bin"))
        let quickIn = try Data(contentsOf: Homes.folder(old.dir, 0).appendingPathComponent("quick.bin"))
        let again = Homes(dir: old.dir, secrets: MemorySecrets())
        check(again.count == 1 && !exists(stray) && exists(Homes.folder(old.dir, 0).appendingPathComponent("inbox/late-save")),
              "a move cut short is finished at the next start: a save left behind moves in, and the emptied folder goes")
        check((try? Data(contentsOf: old.dir.appendingPathComponent("quick.bin"))) == Data("old".utf8)
              && (try? Data(contentsOf: Homes.folder(old.dir, 0).appendingPathComponent("quick.bin"))) == quickIn && !again.storageUnread,
              "a plain file both the root and homes/0 have is left at the root, and the home's is untouched")
        // Once marked, the move never runs again: a per-home name that turns up at the root later is no home's.
        check(exists(Homes.movedURL(old.dir)), "that pass ended: marked again")
        try fm.createDirectory(at: stray, withIntermediateDirectories: true)
        try Data("later".utf8).write(to: stray.appendingPathComponent("later-save"))
        let third = Homes(dir: old.dir, secrets: MemorySecrets())
        // (All but a locked save queued at the root since, by an older extension still running: [P-H].)
        check(third.count == 1 && !exists(stray.appendingPathComponent("later-save"))
              && exists(Homes.folder(old.dir, 0).appendingPathComponent("inbox/later-save"))
              && (try? Data(contentsOf: old.dir.appendingPathComponent("quick.bin"))) == Data("old".utf8)
              && (try? Data(contentsOf: Homes.folder(old.dir, 0).appendingPathComponent("quick.bin"))) == quickIn,
              "after the marker nothing at the root is moved in again, but a locked save queued there since")

        // The first move of `slots` failed, and homes/0 got fillers since: the real slots are still at the root.
        let late = Device("Homes Late"), latePeer = Device("Homes Late Peer")
        try await setUp("lately", host: late, guests: [latePeer], devices: 2)
        let rootSlots = late.dir.appendingPathComponent("slots")
        let real = Set(try fm.contentsOfDirectory(atPath: rootSlots.path))
        let realFiles = files(rootSlots)
        let lateHome = Homes.folder(late.dir, 0)
        try fm.createDirectory(at: lateHome.appendingPathComponent("slots"), withIntermediateDirectories: true)
        try Data("filler".utf8).write(to: lateHome.appendingPathComponent("slots/filler-1"))
        try Data("filler".utf8).write(to: lateHome.appendingPathComponent("slots/filler-2"))
        try Data().write(to: lateHome.appendingPathComponent("no-vault"))
        check(Homes.unmoved(late.dir) && !real.isEmpty, "before: real slots at the root beside a homes/0/slots of fillers")
        let lateHomes = Homes(dir: late.dir, secrets: MemorySecrets())
        let inHome = Set((try? fm.contentsOfDirectory(atPath: lateHome.appendingPathComponent("slots").path)) ?? [])
        check(inHome == real.union(["filler-1", "filler-2"]) && !exists(rootSlots) && !lateHomes.storageUnread
              && realFiles.allSatisfy { files(lateHome.appendingPathComponent("slots"))[$0.key] == $0.value },
              "the real slot files are moved in beside the fillers, byte for byte; the emptied root folder goes")
        let lateIn = Device("Homes Late", home: lateHomes.front, like: late)
        check(try lateIn.load("lately")?.deviceId == 1 && lateIn.store.hasVault, "and the vault opens from its home")

        // A slot name both have: the root's copy stays, and the device is not taken for one with no vault.
        let clash = tmp.appendingPathComponent("homes-clash")
        try fm.createDirectory(at: clash.appendingPathComponent("slots"), withIntermediateDirectories: true)
        try Data("share".utf8).write(to: clash.appendingPathComponent("slots/aa"))
        try Data("other".utf8).write(to: clash.appendingPathComponent("slots/bb"))
        try fm.createDirectory(at: Homes.folder(clash, 0).appendingPathComponent("slots"), withIntermediateDirectories: true)
        try Data("filler".utf8).write(to: Homes.folder(clash, 0).appendingPathComponent("slots/aa"))
        let clashHomes = Homes(dir: clash, secrets: MemorySecrets())
        check((try? Data(contentsOf: clash.appendingPathComponent("slots/aa"))) == Data("share".utf8)
              && (try? Data(contentsOf: Homes.folder(clash, 0).appendingPathComponent("slots/aa"))) == Data("filler".utf8)
              && (try? Data(contentsOf: Homes.folder(clash, 0).appendingPathComponent("slots/bb"))) == Data("other".utf8)
              && !exists(clash.appendingPathComponent("slots/bb")),
              "a slot file whose name both have stays at the root; the others move in")
        let noAdd = await thrown { _ = try clashHomes.addNew() } != nil
        check(clashHomes.storageUnread && !clashHomes.front.store.hasNoVault && noAdd,
              "slots left at the root: storage is unread, the device is not one with no vault, and no vault can be added")
        // The way out that loses nothing: the root's slots are set aside, kept, and never read again.
        check(clashHomes.canSetAside && clashHomes.setAside() && !clashHomes.storageUnread
              && (try? Data(contentsOf: clash.appendingPathComponent("slots.aside/aa"))) == Data("share".utf8)
              && !exists(clash.appendingPathComponent("slots"))
              && (try? Data(contentsOf: Homes.folder(clash, 0).appendingPathComponent("slots/aa"))) == Data("filler".utf8),
              "Set aside renames the root's slots to slots.aside with its file, and storage reads again")
        let asideAgain = Homes(dir: clash, secrets: MemorySecrets())
        check(!asideAgain.storageUnread && exists(clash.appendingPathComponent("slots.aside/aa")), "and a start leaves what was set aside alone")

        // A move that fails (homes/0 cannot be written): the slots wait at the root, and nothing makes fillers meanwhile.
        let stuck = tmp.appendingPathComponent("homes-stuck")
        try fm.createDirectory(at: stuck.appendingPathComponent("slots"), withIntermediateDirectories: true)
        try Data("share".utf8).write(to: stuck.appendingPathComponent("slots/aa"))
        try fm.createDirectory(at: Homes.folder(stuck, 0), withIntermediateDirectories: true)
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: Homes.folder(stuck, 0).path)
        let stuckHomes = Homes(dir: stuck, secrets: MemorySecrets())
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: Homes.folder(stuck, 0).path)
        check(stuckHomes.storageUnread && exists(stuck.appendingPathComponent("slots/aa")) && !exists(Homes.folder(stuck, 0).appendingPathComponent("slots")),
              "a move that fails leaves the slots at the root")
        check(!exists(Homes.movedURL(stuck)) && !stuckHomes.canSetAside,
              "a move that failed is not marked done, and Set aside is not offered for it")
        stuckHomes.front.store.makeEmpty()
        let noFillers = await thrown { try stuckHomes.front.store.prepareSlots() } != nil
        check(noFillers
              && !exists(Homes.folder(stuck, 0).appendingPathComponent("slots")) && !exists(Homes.folder(stuck, 0).appendingPathComponent("no-vault"))
              && !stuckHomes.front.store.hasNoVault,
              "meanwhile no fillers and no `no-vault` are made in homes/0")
        check(stuckHomes.moveInAgain() && !stuckHomes.storageUnread
              && (try? Data(contentsOf: Homes.folder(stuck, 0).appendingPathComponent("slots/aa"))) == Data("share".utf8)
              && !exists(stuck.appendingPathComponent("slots")),
              "tried again once it can be written, the slots move in")
        // The App Group root moves in too, and only the app does it: an
        // extension that runs first moves nothing, reads nothing and says so.
        let ext = tmp.appendingPathComponent("homes-ext")
        try fm.createDirectory(at: ext, withIntermediateDirectories: true)
        try Data("q".utf8).write(to: ext.appendingPathComponent("quick.bin"))
        let seen = Homes(shared: ext, secrets: MemorySecrets())
        check(seen.needsApp && exists(ext.appendingPathComponent("quick.bin")) && !exists(Homes.homesDir(ext))
              && Homes.noVaultText("No vault on this device") == Homes.openFirstMessage,
              "an extension that runs before the app moves nothing in the shared root and says Open Vulti first")
        let asked = Box<Bool>()
        check(ActiveQuick(seen, tier: { _ in asked.value = true; return nil }) == nil && asked.value != true,
              "and no quick tier is made for it: nothing is read")
    }

    /// Asks by vault (APP-PROTOCOL.md "Sessions and asks, by vault"): a
    /// member's ask for a code and a bot's ask for logins are of the vault
    /// of the session they came over, say so, and stay on its sessions.
    static func asksByVault() async throws {
        print("-- homes: asks by vault")
        final class Sent: @unchecked Sendable {
            private let lock = NSLock()
            private var all: [JSON] = []
            func add(_ m: JSON) { lock.withLock { all.append(m) } }
            func of(_ t: String) -> [JSON] { lock.withLock { all.filter { $0["t"] as? String == t } } }
        }
        let alpha = "aaaaaaaaaaaaaaaa", beta = "bbbbbbbbbbbbbbbb"
        // This device's sessions with its other devices: one of each vault.
        let pieces = CodePieces()
        let toAlpha = Sent(), toBeta = Sent()
        _ = pieces.register(send: { toAlpha.add($0) }, isOpen: { true }, mark: alpha)
        _ = pieces.register(send: { toBeta.add($0) }, isOpen: { true }, mark: beta)

        // A member's ask for a code, taken on a session of beta's home.
        let codes = CodeAsks(pieces: pieces)
        let toMember = Sent()
        let given = Box<[String]>()
        given.value = []
        codes.onGiven { _, _, mark in given.value = (given.value ?? []) + [mark ?? "none"] }
        let ms = codes.registerOwner(member: "member-1", mark: beta, send: { toMember.add($0) }, isOpen: { true })
        codes.take([["id": "code-1", "host": "ask.example", "username": "otto"]], member: "member-1", name: "Mia", session: ms,
                   allowed: { _, _ in true })
        check(codes.asks().map(\.mark) == [beta], "a member's ask is of the vault of the session it came over")
        check(toBeta.of("code_ask_fwd").map { $0["mark"] as? String } == [beta] && toAlpha.of("code_ask_fwd").isEmpty,
              "it is passed on with that mark, to that vault's devices only")
        // The device it is passed on to: shown for that vault, and only if that vault shares the login with a code.
        let there = CodePieces(), thereCodes = CodeAsks(pieces: there)
        let asked = Box<[String]>()
        asked.value = []
        thereCodes.allowForwarded { _, _, mark in asked.value = (asked.value ?? []) + [mark ?? "none"]; return mark == beta }
        there.handle(toBeta.of("code_ask_fwd")[0], mark: nil, peer: nil) { _ in }
        there.handle(["t": "code_ask_fwd", "id": "code-2", "host": "ask.example", "username": "otto", "member": "Mia", "left": 100],
                     mark: alpha, peer: nil) { _ in }
        check(thereCodes.asks().map(\.id) == ["code-1"] && thereCodes.asks().first?.mark == beta && asked.value == [beta, alpha],
              "a passed-on ask is of the vault it names (its session's when it names none), and is checked against that vault")
        let totp = Totp(secret: "JBSWY3DPEHPK3PXP", issuer: "", account: "", digits: 6, period: 30, algorithm: .sha1,
                        piece: 0, alone: false, fixed: false)
        check(codes.give("code-1", totp: totp) && given.value == [beta] && toMember.of("code_give").count == 1
              && toBeta.of("code_ask_done").map { $0["mark"] as? String } == [beta] && toAlpha.of("code_ask_done").isEmpty,
              "the code goes to the member, code_given to that vault's log, code_ask_done to that vault's devices")

        // A bot's ask for logins.
        let logins = LoginAsks(pieces: pieces)
        let acts = Box<[String]>()
        acts.value = []
        logins.onActivity { a in acts.value = (acts.value ?? []) + ["\(a.kind):\(a.mark ?? "none")"] }
        let bot = Device("Homes Bot")
        let key = try bot.key.publicKey()
        let member = LoginAsks.Member(id: "bot-1", name: "Helper", key: key,
                                      askFirst: ["l-1", "l-2"].map { AskFirstLogin(id: $0, host: "\($0).example", username: "u", ownerCode: false, health: nil) })
        let toBot = Sent()
        let ls = logins.registerOwner(member: "bot-1", mark: beta, send: { toBot.add($0) }, isOpen: { true })
        check(logins.take([["id": "ask-x", "logins": ["l-1"], "purpose": "use", "mark": alpha]], member: member, session: ls).isEmpty,
              "login_ask naming another vault than its session's is dropped")
        logins.take([["id": "ask-1", "logins": ["l-1"], "purpose": "use", "mark": beta]], member: member, session: ls)
        check(logins.asks().map(\.mark) == [beta], "login_ask is of its session's vault")
        logins.decline("ask-1")
        check(toBot.of("login_declined").map { $0["mark"] as? String } == [beta]
              && toBeta.of("login_ask_done").map { $0["mark"] as? String } == [beta] && toAlpha.of("login_ask_done").isEmpty,
              "login_declined carries the mark; login_ask_done goes to that vault's devices only")
        logins.take([["id": "ask-2", "logins": ["l-2"], "purpose": "use"]], member: member, session: ls)
        var e2 = EntryList.new(site: "l-2.example", username: "u", password: "pw2")
        e2.id = "l-2"
        let grant = try logins.allow("ask-2", ids: ["l-2"], minutes: 15, entries: [e2], memberKey: key)
        check(grant?.mark == beta && toBot.of("login_grant").map { $0["mark"] as? String } == [beta]
              && toBeta.of("login_ask_done").count == 2 && toAlpha.of("login_ask_done").isEmpty,
              "login_grant carries the mark, and the grant is that vault's")
        check(logins.grants(member: "bot-1", mark: beta).count == 1 && logins.grants(member: "bot-1", mark: alpha).isEmpty
              && logins.grants(member: "bot-1").count == 1,
              "a grant is listed for its own vault only")
        check(logins.ownMessages().allSatisfy { $0["mark"] as? String == beta },
              "what a session of the owner's devices gets when it opens names the vault")
        logins.end("ask-2", name: "Helper")
        check(toBeta.of("login_end").map { $0["mark"] as? String } == [beta] && toAlpha.of("login_end").isEmpty
              && Set(acts.value ?? []) == ["login_ask:\(beta)", "login_declined:\(beta)", "login_allowed:\(beta)", "login_ended:\(beta)"],
              "login_end goes to that vault's devices, and every activity names the vault (\(acts.value ?? []))")
        // [P-G] A bot that is a member of the home's decoy names the decoy's mark: taken on a session whose room answers it.
        let ld = logins.registerOwner(member: "bot-1", mark: beta, answers: { $0 == "decoy-mark" }, send: { _ in }, isOpen: { true })
        let tookOther = logins.take([["id": "ask-o", "logins": ["l-1"], "purpose": "use", "mark": alpha]], member: member, session: ld)
        let tookDecoy = logins.take([["id": "ask-d", "logins": ["l-1"], "purpose": "use", "mark": "decoy-mark"]], member: member, session: ld)
        check(tookDecoy == ["ask-d"] && tookOther.isEmpty,
              "[P-G] login_ask naming the open decoy's mark is taken on a session whose room answers it; another vault's still is not (\(tookDecoy.count), \(tookOther.count))")
        logins.unregisterOwner(ld)
    }

    /// Round 4: a join that fails before `saved`, `unopened`, a removal whose
    /// folder cannot be marked or emptied, the SSH list's pruning, new homes
    /// with shared logins, the one rule for the home in front.
    static func round4() async throws {
        print("-- homes: round 4")
        let fm = FileManager.default
        func roots(_ name: String) throws -> (URL, URL) {
            let a = tmp.appendingPathComponent("r4-\(name)-app"), g = tmp.appendingPathComponent("r4-\(name)-group")
            try fm.createDirectory(at: a, withIntermediateDirectories: true)
            try fm.createDirectory(at: g, withIntermediateDirectories: true)
            return (a, g)
        }
        func put(_ text: String, _ u: URL) throws {
            try fm.createDirectory(at: u.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data(text.utf8).write(to: u)
        }
        func note(_ a: URL) -> URL { Homes.homesDir(a).appendingPathComponent("removing") }
        func open(_ a: URL, _ g: URL) -> Homes { Homes(dir: a, secrets: MemorySecrets(), shared: g) }
        func slotFiles(_ a: URL, _ n: Int) -> Int { ((try? fm.contentsOfDirectory(atPath: Homes.folder(a, n).appendingPathComponent("slots").path)) ?? []).count }
        let host = Device("Homes R4 Host"), peer = Device("Homes R4 Peer")
        try await setUp("theta", host: host, guests: [peer], devices: 2)
        let other = Device("Homes R4 Other"), otherPeer = Device("Homes R4 Other Peer")
        try await setUp("iota", host: other, guests: [otherPeer], devices: 2)
        let iota = try other.load("iota")!, iotaMark = ShareOps.mark(try iota.vault.toBytes())

        // [P4-2] Add device into a home (+) made: the join fails after its slot was written and before `saved` is sent.
        let (a1, g1) = try roots("join")
        let h1 = open(a1, g1)
        try h1.front.store.save(iota)
        let new1 = try h1.addNew()
        let fillers = slotFiles(a1, new1.number)
        let joiner = Device("Homes R4 New", home: new1)
        var saves = 0
        new1.store.beforeSave = { _ in
            saves += 1
            // (The vault's slot is written; its decoy's save fails.)
            if saves == 2 { throw CocoaError(.fileWriteNoPermission) }
        }
        let failed = try await addDeviceRun(host: host, typed: "theta", survivor: peer, newPhone: joiner)
        new1.store.beforeSave = nil
        check(saves == 2 && failed.newError != nil && failed.id == nil && !h1.newHoldsVault(new1) && !new1.store.hasVault
              && slotFiles(a1, new1.number) == fillers && !new1.store.isUnopened,
              "[P4-2] a join that fails before `saved` was sent removes its own slot: the home (+) made holds nothing (\(saves) saves, new device: \(failed.newError.map { "\($0)" } ?? "no error"), holds a vault: \(h1.newHoldsVault(new1)))")
        h1.discardNew()
        check(h1.count == 1 && !exists(Homes.folder(a1, 1)), "[P4-2] and it is discarded as an unfinished one")
        let hostHas = try host.find("theta").vault != nil, peerHas = try peer.find("theta").vault != nil
        check(hostHas && peerHas, "[P4-2] the vault's own devices still hold it")
        // The join that ends: the home is marked as never opened here, until its first unlock.
        let new1b = try h1.addNew()
        let joiner2 = Device("Homes R4 New", home: new1b, like: joiner)
        let added = try await addDeviceRun(host: host, typed: "theta", survivor: peer, newPhone: joiner2)
        check(added.id != nil && new1b.store.hasVault && new1b.store.isUnopened
              && exists(Homes.folder(a1, new1b.number).appendingPathComponent("unopened"))
              && (try? Data(contentsOf: Homes.folder(a1, new1b.number).appendingPathComponent("unopened")))?.isEmpty == true
              && !h1.home(0)!.store.isUnopened,
              "[P4-2] a (+) join that saved its share writes homes/<n>/unopened, plain and empty; the first home has none (\(added.newError.map { "\($0)" } ?? "joined"))")
        h1.keep(new1b)
        let again1 = open(a1, g1)
        check(again1.home(new1b.number)?.store.isUnopened == true, "[P4-2] it is still marked after a restart")
        // "Remove this vault": that home only, through the normal removal.
        let keptOwn = files(Homes.folder(a1, 0)), keptSeen = files(Homes.folder(g1, 0))
        again1.remove(again1.home(new1b.number)!)
        check(again1.count == 1 && again1.front.mark == iotaMark && files(Homes.folder(a1, 0)) == keptOwn && files(Homes.folder(g1, 0)) == keptSeen
              && !exists(Homes.folder(a1, 1)) && !exists(Homes.folder(g1, 1)),
              "[P4-2] removing the never-opened home leaves the other vault's files as they were")
        // (The first unlock clears the mark; a home that (+) did not make is never marked.)
        let lone = Device("Homes R4 Lone")
        lone.store.markUnopened()
        check(!lone.store.isUnopened, "[P4-2] a home (+) did not make is never marked unopened")

        // Its decoy opened, and nothing else: the mark goes too, or the button still there would say it was the decoy.
        let (aD, gD) = try roots("decoy-opened")
        let hD = open(aD, gD)
        try hD.front.store.save(iota)
        let newD = try hD.addNew()
        newD.store.markUnopened()
        let markedD = newD.store.isUnopened
        let ctxD = Wire.random(16)
        let setupD = try [UInt8(1), 2, 3].map { try SetupSession(deviceId: $0, context: ctxD) }
        let shareD = try setupD[0].finalize(dealings: try setupD.map { try $0.dealing() }, sharesForMe: Dictionary(uniqueKeysWithValues:
            try zip([UInt8(1), 2, 3], setupD).map { ($0.0, try $0.1.shareFor(recipient: 1)) }))
        let madeD = try createVaultUnlocked(share: shareD)
        let storedD = StoredVault(name: "not the name", slot: iota.slot, deviceId: 1, roster: iota.roster, vault: madeD.vault,
                                  share: shareD, log: VaultLog(), isDecoy: true)
        let openD = try await UnlockedDevice.start(stored: storedD, unlocked: madeD.unlocked, store: newD.store, outcome: nil,
                                                   quick: nil, grant: nil, onState: { _ in })
        check(markedD && storedD.isDecoy && !newD.store.isUnopened, "[P4-2] unlocking its decoy clears the never-opened mark as the vault does")
        openD.lock()

        // [P4-6] Delete vault where the folder at the App Group root can be neither marked nor emptied.
        let (a2, g2) = try roots("unmarked")
        let h2 = open(a2, g2)
        try h2.front.store.save(iota)
        let second2 = try h2.addNew()
        try second2.store.save(try host.load("theta")!)
        h2.keep(second2)
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: Homes.folder(g2, 0).path)
        check(!h2.remove(h2.home(0)!), "[P4-6] a removal that left files says so")
        _ = open(a2, g2)
        let leftBytes = (try? Data(contentsOf: Homes.folder(g2, 0).appendingPathComponent("vault.bin")))
        check(exists(note(a2)) && exists(Homes.folder(g2, 0)),
              "[P4-6] a removal whose folder could not be marked at a root keeps its note: a start does not clear it with that root not done")
        check(leftBytes?.isEmpty != false, "[P4-6] and what could not be deleted there is emptied: the deleted vault's public bytes are not readable (\(leftBytes?.count ?? -1) bytes)")
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: Homes.folder(g2, 0).path)
        // The note cannot be written (as on a full disk): the vault goes all the same.
        let (aNoNote, gNoNote) = try roots("unnoted")
        let hNoNote = open(aNoNote, gNoNote)
        try hNoNote.front.store.save(iota)
        let secondNoNote = try hNoNote.addNew()
        try secondNoNote.store.save(try host.load("theta")!)
        hNoNote.keep(secondNoNote)
        try fm.createDirectory(at: note(aNoNote).appendingPathComponent("x"), withIntermediateDirectories: true)
        check(hNoNote.remove(hNoNote.home(secondNoNote.number)!), "[P4-6] a removal that cannot be noted still removes the vault")
        let hNoNoteagain = open(aNoNote, gNoNote)
        check(hNoNoteagain.count == 1 && hNoNoteagain.front.store.hasVault && !exists(Homes.folder(aNoNote, secondNoNote.number)) && !exists(Homes.folder(gNoNote, secondNoNote.number)),
              "[P4-6] and it is not back after a restart; the other vault is there")
        // Only-home delete over a folder whose files cannot be deleted: the home made again holds none of the deleted vault.
        let (a3, g3) = try roots("emptied")
        let h3 = open(a3, g3)
        try h3.front.store.save(iota)
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: Homes.folder(g3, 0).path)
        h3.remove(h3.front)
        let freshHolds = h3.front.store.hasVault || h3.front.mark != nil
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: Homes.folder(g3, 0).path)
        let theta = try host.load("theta")!
        try h3.front.store.save(theta)
        let h3again = open(a3, g3)
        let thetaMark = ShareOps.mark(try theta.vault.toBytes())
        check(!freshHolds && h3again.count == 1 && h3again.front.mark == thetaMark,
              "[P4-6] the homes/0 made again over files that could not be deleted reads none of the deleted vault, and takes the next vault (held the old one: \(freshHolds))")

        // [P4-4] The SSH agent's list at a start: only what is known prunes.
        let (a4, g4) = try roots("ssh")
        let h4 = open(a4, g4)
        try h4.front.store.save(iota)
        let old = SshListedKey(blob: Data([1]), name: "from-before-marks", signer: sshSignerTwo(), keyId: Data([1]))
        var marked = SshListedKey(blob: Data([2]), name: "marked", signer: sshSignerTwo(), keyId: Data([2]))
        marked.home = 0; marked.mark = iotaMark
        var oldAtZero = old
        oldAtZero.home = 0
        SshKeyList.save([oldAtZero, marked], dir: a4)
        let bytes = Homes.folder(g4, 0).appendingPathComponent("vault.bin")
        try fm.setAttributes([.posixPermissions: 0o000], ofItemAtPath: bytes.path)
        let h4locked = open(a4, g4)
        let unread = h4locked.front.mark == nil
        try fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: bytes.path)
        check(unread && SshKeyList.load(a4).map(\.name) == ["from-before-marks", "marked"],
              "[P4-4] a start that cannot read the vault's public bytes takes no key from the SSH agent's list (\(SshKeyList.load(a4).count) of 2 left)")
        _ = open(a4, g4)
        check(SshKeyList.load(a4).count == 2, "[P4-4] nor does one that reads them and finds the keys' own vault")

        // [P4-7] A new home that never got a vault is not removed where it holds logins shared with this device.
        let (a5, g5) = try roots("new-member")
        let h5 = open(a5, g5)
        try h5.front.store.save(iota)
        let new5 = try h5.addNew()
        try put("shared logins", Homes.folder(g5, new5.number).appendingPathComponent("member/quick.bin"))
        h5.discardNew()
        check(h5.count == 1 && exists(Homes.folder(g5, 1).appendingPathComponent("member/quick.bin")),
              "[P4-7] Cancel of (+) leaves a folder that holds logins shared with this device")
        try put("", Homes.folder(a5, 1).appendingPathComponent("new"))
        _ = open(a5, g5)
        check(exists(Homes.folder(g5, 1).appendingPathComponent("member/quick.bin")), "[P4-7] and so does a start that finds a new home never finished")
        // [P5-3] And the next (+): the folder's shared logins stay where they are, for the home made under that number.
        try put("{}", Homes.folder(g5, 1).appendingPathComponent("home.json"))
        let h5b = open(a5, g5)
        let again5 = try h5b.addNew()
        check(again5.number == 1 && (try? String(contentsOf: Homes.folder(g5, 1).appendingPathComponent("member/quick.bin"), encoding: .utf8)) == "shared logins",
              "[P5-3] (+) over a folder spared for its shared logins leaves them there")
        h5b.discardNew()

        // [P5-1] A real unlock makes the home's public bytes the opened vault's when they are another's (stale).
        let (a7, g7) = try roots("stale")
        let h7 = open(a7, g7)
        try h7.front.store.save(iota)
        let s7 = h7.front.store
        try theta.vault.toBytes().write(to: s7.main.vaultURL)
        try put("old quick store", s7.main.quickURL)
        var asDecoy = iota
        asDecoy.isDecoy = true
        check(!s7.isVault(iota.vault) && !s7.takeOpened(asDecoy) && h7.front.mark == thetaMark, "[P5-1] before: the public bytes are not the vault's; a decoy's unlock leaves them")
        check(s7.takeOpened(iota) && s7.isVault(iota.vault) && h7.front.mark == iotaMark && !exists(s7.main.quickURL),
              "[P5-1] the real vault's unlock writes its own public bytes over stale ones, and what was kept for those goes (mark is the vault's: \(h7.front.mark == iotaMark))")
        // Never a vault the device's other home holds.
        let second7 = try h7.addNew()
        try second7.store.save(theta)
        h7.keep(second7)
        check(!s7.takeOpened(theta) && h7.home(0)?.mark == iotaMark, "[P5-1] never the vault the device's other home holds")

        // [P5-2] The join's failure comes after the app kept the home (a Cancel that came to rest once the
        // vault's slot was written): the home (+) made is emptied and discarded, and (+) is back.
        let (a8, g8) = try roots("kept-join")
        let h8 = open(a8, g8)
        try h8.front.store.save(iota)
        let new8 = try h8.addNew()
        let joiner8 = Device("Homes R5 New", home: new8)
        var saves8 = 0
        new8.store.beforeSave = { _ in
            saves8 += 1
            if saves8 == 2 { h8.keep(new8); throw CocoaError(.fileWriteNoPermission) }
        }
        let failed8 = try await addDeviceRun(host: host, typed: "theta", survivor: peer, newPhone: joiner8)
        new8.store.beforeSave = nil
        check(failed8.newError != nil && !h8.newHoldsVault(new8) && !new8.store.hasVault && !new8.store.isUnopened, "[P5-2] the failed join left nothing of the vault in the home")
        h8.discardNew()
        let again8 = try? h8.addNew()
        check(h8.count == 2 && again8 != nil && h8.isNew(again8!) && h8.home(0)?.mark == iotaMark,
              "[P5-2] a home (+) made that a failed join emptied after it was kept is discarded: (+) makes a new one (\(again8 == nil ? "(+) refused" : "made"))")
        // One rule for the home in front: a bare folder at the App Group root is no home, for the files as for `Homes`.
        let (a6, g6) = try roots("front-rule")
        let h6 = open(a6, g6)
        try h6.front.store.save(iota)
        let six = try h6.addNew()
        try six.store.save(theta)
        h6.keep(six)
        h6.remove(h6.home(0)!)
        try fm.createDirectory(at: Homes.folder(g6, 0), withIntermediateDirectories: true)
        try put("0", g6.appendingPathComponent("front"))
        let ext = Homes(shared: g6, secrets: MemorySecrets())
        check(ext.front.number == 1 && ext.front.main.isFront,
              "[P4-7] the files of the home `Homes` has in front say they are the front's, though `front` names a bare folder (\(ext.front.number), \(ext.front.main.isFront))")
        // Folded labels: Delete vault takes the key from before with it.
        let suite = "vulti-harness-\(UUID().uuidString)"
        let d = UserDefaults(suiteName: suite)!
        d.set("none,work", forKey: FoldedLabels.oldKey)
        FoldedLabels.set("a", mark: "gone-mark", defaults: d)
        FoldedLabels.clear(mark: "gone-mark", defaults: d)
        check(FoldedLabels.get(mark: "left-mark", only: true, defaults: d) == "" && FoldedLabels.get(mark: "gone-mark", only: true, defaults: d) == "",
              "[P4-7] after Delete vault the vault that is left does not take the folded labels kept before")
        d.removePersistentDomain(forName: suite)
        // [P4-3] Where the system's passkey list cannot be read back, a switch replaces it only with that vault's kept copy.
        check(!PasskeyList.replacesAtSwitch(readsBack: false, kept: nil) && PasskeyList.replacesAtSwitch(readsBack: false, kept: Data([1]))
              && PasskeyList.replacesAtSwitch(readsBack: true, kept: nil),
              "[P4-3] before iOS 18 / macOS 15 a switch never empties the list: it is replaced only when the vault's own copy is kept")
    }

    /// Round 3: the removal note and its id, Cancel against a save, folders
    /// with shared logins, saves an older extension queued at the root, the
    /// hold of a check outside the app, and what is kept by vault.
    static func round3() async throws {
        print("-- homes: the removal note, Cancel against a save, late saves, holds")
        let fm = FileManager.default
        func roots(_ name: String) throws -> (URL, URL) {
            let a = tmp.appendingPathComponent("r3-\(name)-app"), g = tmp.appendingPathComponent("r3-\(name)-group")
            try fm.createDirectory(at: a, withIntermediateDirectories: true)
            try fm.createDirectory(at: g, withIntermediateDirectories: true)
            return (a, g)
        }
        func put(_ text: String, _ u: URL) throws {
            try fm.createDirectory(at: u.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data(text.utf8).write(to: u)
        }
        func text(_ u: URL) -> String? { (try? Data(contentsOf: u)).map { String(decoding: $0, as: UTF8.self) } }
        func note(_ a: URL) -> URL { Homes.homesDir(a).appendingPathComponent("removing") }
        func open(_ a: URL, _ g: URL) -> Homes { Homes(dir: a, secrets: MemorySecrets(), shared: g) }
        // Two real vaults to save in the homes.
        let giver = Device("Homes R3 Giver"), giverPeer = Device("Homes R3 Peer")
        try await setUp("zeta", host: giver, guests: [giverPeer], devices: 2)
        let zeta = try giver.load("zeta")!, zetaMark = ShareOps.mark(try zeta.vault.toBytes())
        let giver2 = Device("Homes R3 Giver 2"), giverPeer2 = Device("Homes R3 Peer 2")
        try await setUp("eta", host: giver2, guests: [giverPeer2], devices: 2)
        let eta = try giver2.load("eta")!, etaMark = ShareOps.mark(try eta.vault.toBytes())

        // [P-A] The only vault is deleted and its folder cannot be removed at the App Group root;
        // a vault is set up in the homes/0 made again, in the same run; then the app starts again.
        let (a1, g1) = try roots("note-only")
        let h1 = open(a1, g1)
        try h1.front.store.save(zeta)
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: Homes.homesDir(g1).path)
        h1.remove(h1.front)
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: Homes.homesDir(g1).path)
        let made1 = h1.count == 1 && h1.front.number == 0 && !h1.front.store.hasVault && h1.front.mark == nil
        try h1.front.store.save(eta)
        let own1 = files(Homes.folder(a1, 0)), seen1 = files(Homes.folder(g1, 0))
        let h1again = open(a1, g1)
        check(made1 && !own1.isEmpty && files(Homes.folder(a1, 0)) == own1 && files(Homes.folder(g1, 0)) == seen1
              && h1again.count == 1 && h1again.front.store.hasVault && h1again.front.mark == etaMark,
              "[P-A] the only vault deleted with its folder left at the App Group root, a vault set up in the homes/0 made again: a restart leaves that vault whole (\(files(Homes.folder(a1, 0)).count) of \(own1.count) files, \(files(Homes.folder(g1, 0)).count) of \(seen1.count))")
        check(!exists(note(a1)) && !exists(Homes.folder(g1, 0).appendingPathComponent("removing")),
              "[P-A] the removal's note and the folder's mark went when homes/0 was made again")

        // [P-A] Two vaults; Delete of homes/0 leaves its folder at the App Group root (a path in it cannot be
        // removed); (+) makes homes/0 again and a vault is saved in it; then the app starts again.
        let (a2, g2) = try roots("note-plus")
        let h2 = open(a2, g2)
        try h2.front.store.save(zeta)
        let second = try h2.addNew()
        try second.store.save(eta)
        h2.keep(second)
        let stuck = Homes.folder(g2, 0).appendingPathComponent("held")
        try put("still written", stuck.appendingPathComponent("file"))
        try fm.setAttributes([.posixPermissions: 0o500], ofItemAtPath: stuck.path)
        h2.remove(h2.home(0)!)
        let left2 = exists(note(a2)) && exists(stuck) && h2.count == 1 && h2.front.number == 1
        let noteText = text(note(a2)) ?? "", markText = text(Homes.folder(g2, 0).appendingPathComponent("removing")) ?? "none"
        check(left2 && noteText == "0 \(markText)" && markText.count == 32 && markText.allSatisfy(\.isHexDigit),
              "[P-A] a removal that cannot finish keeps its note, `<n> <hex id>`, and the folder left holds that id in `removing`")
        let refused = await thrown { _ = try h2.addNew() }
        check(refused != nil && h2.count == 1 && exists(note(a2)),
              "[P-A] (+) makes no home over what a deleted vault left and could not be removed")
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: stuck.path)
        let third = try h2.addNew()
        try third.store.save(zeta)
        h2.keep(third)
        let own2 = files(Homes.folder(a2, 0)), seen2 = files(Homes.folder(g2, 0))
        let other2 = files(Homes.folder(a2, 1)), otherSeen2 = files(Homes.folder(g2, 1))
        let h2again = open(a2, g2)
        check(third.number == 0 && !own2.isEmpty && files(Homes.folder(a2, 0)) == own2 && files(Homes.folder(g2, 0)) == seen2
              && files(Homes.folder(a2, 1)) == other2 && files(Homes.folder(g2, 1)) == otherSeen2
              && h2again.count == 2 && h2again.home(0)?.mark == zetaMark && h2again.home(1)?.mark == etaMark,
              "[P-A] Delete that left its folder, then (+) and a vault saved under the same number: a restart leaves both vaults whole (\(files(Homes.folder(a2, 0)).count) of \(own2.count) files in homes/0)")
        check(!exists(note(a2)) && !exists(stuck), "[P-A] and nothing of the removal is left")
        // A removal cut short by a stop (the note and the folder's mark written, the folder still whole) is finished at the next start.
        let (a2c, g2c) = try roots("note-cut")
        let h2c = open(a2c, g2c)
        try h2c.front.store.save(zeta)
        let c1 = try h2c.addNew()
        try c1.store.save(eta)
        h2c.keep(c1)
        for r in [a2c, g2c] { try put("0123456789abcdef0123456789abcdef", Homes.folder(r, 0).appendingPathComponent("removing")) }
        try put("0 0123456789abcdef0123456789abcdef", note(a2c))
        let h2cAgain = open(a2c, g2c)
        check(h2cAgain.count == 1 && h2cAgain.front.number == 1 && h2cAgain.front.mark == etaMark
              && !exists(Homes.folder(a2c, 0)) && !exists(Homes.folder(g2c, 0)) && !exists(note(a2c)),
              "[P-A] a removal cut short is finished at the next start, at both roots: the folders that hold the note's id go, the other vault stays")

        // [P-B] Cancel of (+) against Add device's save.
        let (a3, g3) = try roots("discard")
        let h3 = open(a3, g3)
        try h3.front.store.save(zeta)
        let new3 = try h3.addNew()
        // Cancel lands after the save was started and before it wrote: the save writes nothing and fails, so no `saved` follows it.
        new3.store.beforeSave = { _ in h3.discardNew() }
        let lost = await thrown { try new3.store.saveSetup(eta, decoy: nil) }
        check(lost != nil && h3.count == 1 && !exists(Homes.folder(a3, 1)) && !exists(Homes.folder(g3, 1)),
              "[P-B] a save that lost to Cancel fails and leaves no folder (the save: \(lost.map { "\($0)" } ?? "no error"), homes/1 there: \(exists(Homes.folder(a3, 1))))")
        // Cancel and the save at once, many times: a save that succeeded (Add device then sends `saved`) is never of a home that was thrown away.
        var savedAndGone = 0, kept = 0
        for _ in 0..<40 {
            let n = try h3.addNew()
            let saving = Task.detached { () -> Bool in (try? n.store.saveSetup(eta, decoy: nil)) != nil }
            let cancel = Task.detached { h3.discardNew() }
            let saved = await saving.value
            await cancel.value
            let there = h3.count == 2 && n.store.hasVault && exists(Homes.folder(a3, n.number).appendingPathComponent("slots"))
            if saved && !there { savedAndGone += 1 }
            if saved { kept += 1 }
            // (Back to one home for the next round.)
            if h3.count == 2, let made = h3.home(n.number) { h3.remove(made) }
        }
        check(savedAndGone == 0 && h3.count == 1,
              "[P-B] Cancel against a save, 40 times at once: no save succeeded in a home that was thrown away (\(savedAndGone) did; \(kept) saves won)")
        // The save first, then Cancel: the vault is there, and the home is kept.
        let new3b = try h3.addNew()
        try new3b.store.saveSetup(eta, decoy: nil)
        h3.discardNew()
        check(h3.count == 2 && new3b.store.hasVault && new3b.mark == etaMark && open(a3, g3).count == 2,
              "[P-B] Cancel after the save keeps the home and its vault")

        // [P-F] A folder at the App Group root, none in the app's own, that holds only logins shared with this device.
        let (a4, g4) = try roots("member")
        try open(a4, g4).front.store.save(zeta)
        try put("shared logins", Homes.folder(g4, 1).appendingPathComponent("member/quick.bin"))
        try put("{}", Homes.folder(g4, 1).appendingPathComponent("member/membership.json"))
        let shared4 = files(Homes.folder(g4, 1))
        let h4 = open(a4, g4)
        check(files(Homes.folder(g4, 1)) == shared4 && h4.count == 1,
              "[P-F] a start never removes a folder that holds logins shared with this device (\(files(Homes.folder(g4, 1)).count) of \(shared4.count) files left)")
        // The Delete vault dialog's line: only for a home that holds any.
        check(!h4.holdsShared(h4.front), "Delete vault: a home with no shared logins gets no line about them")
        try put("shared logins", Homes.folder(g4, 0).appendingPathComponent("member/quick.bin"))
        check(h4.holdsShared(h4.front), "Delete vault: a home that holds logins shared with this device says they are removed too")

        // [P-H] An older extension still running after the update queues a locked save at the root.
        let (a5, g5) = try roots("late")
        try put("share", a5.appendingPathComponent("slots/aa"))
        try put("old vault", g5.appendingPathComponent("vault.bin"))
        try put("old save", g5.appendingPathComponent("inbox/s1"))
        _ = open(a5, g5)
        let moved5 = text(Homes.folder(g5, 0).appendingPathComponent("inbox/s1")) == "old save" && !exists(g5.appendingPathComponent("inbox"))
        try await Task.sleep(nanoseconds: 30_000_000)
        try put("late save", g5.appendingPathComponent("inbox/late-1"))
        let h5 = open(a5, g5)
        check(moved5 && text(Homes.folder(g5, 0).appendingPathComponent("inbox/late-1")) == "late save"
              && !exists(g5.appendingPathComponent("inbox/late-1")) && h5.count == 1,
              "[P-H] a locked save queued at the root after the move in is moved into the home's inbox at the next start")
        try put("later save", g5.appendingPathComponent("inbox/late-2"))
        h5.remove(h5.front)
        check(text(g5.appendingPathComponent("inbox/late-2")) == "later save" && !exists(g5.appendingPathComponent("vault.bin")),
              "[P-H] Delete vault does not delete a save queued at the root that nothing has read")
        let h5c = open(a5, g5)
        check(text(g5.appendingPathComponent("inbox/late-2")) == "later save" && files(Homes.folder(g5, 0).appendingPathComponent("inbox")).isEmpty
              && h5c.count == 1 && !h5c.front.store.hasVault,
              "[P-H] and it is no other vault's: the next start leaves it where it is, out of the home made since")

        // [P-E] A user check outside the app's screens holds the home in front, across processes (a file).
        let (a6, g6) = try roots("hold")
        let h6 = open(a6, g6)
        try h6.front.store.save(zeta)
        // (With two homes: a device with one has nothing to bring forward and asks no hold, [P4-1].)
        let (a6h, g6h) = try roots("hold-two")
        let hh = open(a6h, g6h)
        try hh.front.store.save(zeta)
        let hh1 = try hh.addNew()
        try hh1.store.save(eta)
        hh.keep(hh1)
        let inner = CoupleTest.HookAuth(), during = Box<Bool>()
        inner.before { during.value = hh.heldOutside }
        _ = try await FrontHoldingAuthenticator(inner: inner, root: g6h).authenticate(reason: "check")
        check(during.value == true && !hh.heldOutside,
              "[P-E] an extension's user check holds the home in front while it is up, and no longer once it ended")
        if let old = FrontHolds.begin(g6h) {
            try fm.setAttributes([.modificationDate: Date().addingTimeInterval(-FrontHolds.life - 5)], ofItemAtPath: old.path)
            check(!hh.heldOutside && !exists(old), "[P-E] a hold left by a process that died counts for nothing after its time")
        } else { check(false, "[P-E] a hold can be made") }
        // [P4-1] A hold nothing let go of (its process died in the check): a device with one vault is not held by it.
        guard let leaked = FrontHolds.begin(g6) else { check(false, "[P4-1] a hold can be made"); return }
        check(!h6.heldOutside, "[P4-1] a device with one vault asks no outside hold: a hold left behind keeps nothing waiting")
        FrontHolds.end(leaked)
        // With two: one dated ahead of now is stale; a check that is still up dates its hold again.
        if let ahead = FrontHolds.begin(g6h) {
            try fm.setAttributes([.modificationDate: Date().addingTimeInterval(3600)], ofItemAtPath: ahead.path)
            check(!hh.heldOutside && !exists(ahead), "[P4-1] a hold dated ahead of now counts for nothing")
        }
        let wasBeat = FrontHolds.beat
        FrontHolds.beat = 0.2
        let stillHeld = Box<Bool>()
        inner.before {
            // The check has been up longer than a hold lives: its hold was dated that long ago.
            let holds = (try? FileManager.default.contentsOfDirectory(at: Homes.homesDir(g6h).appendingPathComponent("holds"), includingPropertiesForKeys: nil)) ?? []
            for u in holds { try? FileManager.default.setAttributes([.modificationDate: Date().addingTimeInterval(-FrontHolds.life - 5)], ofItemAtPath: u.path) }
            try? await Task.sleep(nanoseconds: 700_000_000)
            stillHeld.value = hh.heldOutside
        }
        _ = try await FrontHoldingAuthenticator(inner: inner, root: g6h).authenticate(reason: "long check")
        inner.before(nil)
        FrontHolds.beat = wasBeat
        check(stillHeld.value == true && !hh.heldOutside, "[P4-1] a check longer than a hold's life still holds the front: its hold is dated again while it is up")

        // [P-G] The SSH agent's keys are their vault's: Delete vault cut short before the list was cleared.
        let key = SshListedKey(blob: Data([7, 7, 7]), name: "old-key", signer: sshSignerTwo(), keyId: Data([7]))
        SshKeyList.save([key], home: 0, mark: h6.front.mark, dir: a6)
        h6.remove(h6.front)
        let h6again = open(a6, g6)
        check(SshKeyList.load(a6).isEmpty, "[P-G] a start takes the keys of a vault that is no longer here from the SSH agent's list")
        SshKeyList.save([key], home: 0, mark: zetaMark, dir: a6)
        try h6again.front.store.save(eta)
        check(SshKeyList.load(a6, active: 0, mark: h6again.front.mark).isEmpty && h6again.front.mark == etaMark,
              "[P-G] a key listed for the vault that had homes/0 is never offered as the vault's that is there now")
        // Sort Label's folded groups, each vault's own.
        let suite = "vulti-harness-\(UUID().uuidString)"
        let d = UserDefaults(suiteName: suite)!
        d.set("none,work", forKey: FoldedLabels.oldKey)
        let first = FoldedLabels.get(mark: zetaMark, only: true, defaults: d)
        let other = FoldedLabels.get(mark: etaMark, only: false, defaults: d)
        FoldedLabels.set("home", mark: etaMark, defaults: d)
        check(first == "none,work" && other == "" && FoldedLabels.get(mark: zetaMark, only: false, defaults: d) == "none,work"
              && FoldedLabels.get(mark: etaMark, only: false, defaults: d) == "home",
              "[P-G] the folded labels are each vault's own; the one vault of an earlier version keeps what it had (\(first), \(other))")
        d.removePersistentDomain(forName: suite)
    }

    static func twoHomes() async throws {
        print("-- homes: two devices, each in two vaults")
        let fm = FileManager.default
        let aDir = tmp.appendingPathComponent("homes-a"), bDir = tmp.appendingPathComponent("homes-b")
        var aHomes = Homes(dir: aDir, secrets: MemorySecrets())
        let bHomes = Homes(dir: bDir, secrets: MemorySecrets())
        check(aHomes.count == 1 && aHomes.front.number == 0 && exists(Homes.folder(aDir, 0)), "a fresh device has one home, homes/0")
        var a0 = Device("Homes A", home: aHomes.front)
        let b0 = Device("Homes B", home: bHomes.front)
        try await setUp("alpha", host: a0, guests: [b0], devices: 2)
        check(a0.store.hasVault && b0.store.hasVault && aHomes.front.mark != nil && aHomes.front.mark == bHomes.front.mark,
              "the first vault is its home's vault on both (the same mark)")

        // (+): the second home, new until a vault is saved in it.
        let aNew = try aHomes.addNew(), bNew = try bHomes.addNew()
        check(aHomes.count == 2 && aHomes.isNew(aNew) && exists(Homes.folder(aDir, 1).appendingPathComponent("new"))
              && aHomes.front.number == 0 && aHomes.colour(of: aNew) == .teal,
              "(+) makes homes/1 with its `new` marker and the first free colour; the first home stays in front")
        check(await thrown { _ = try aHomes.addNew() } != nil, "a device has at most two homes")
        // Cancel: the new home goes.
        aHomes.discardNew()
        check(aHomes.count == 1 && !exists(Homes.folder(aDir, 1)), "Cancel removes the new home's folder")
        // Killed before a vault was saved: the next start removes it.
        _ = try aHomes.addNew()
        let restarted = Homes(dir: aDir, secrets: MemorySecrets())
        check(restarted.count == 1 && !exists(Homes.folder(aDir, 1)), "a new home with only its listed fillers is removed at the next start")
        // Stopped after the slot was written and before vault.bin: a file in slots that is no listed filler keeps the home.
        let half = try restarted.addNew()
        let halfSlots = Homes.folder(aDir, 1).appendingPathComponent("slots")
        let listed = Set((try String(contentsOf: Homes.folder(aDir, 1).appendingPathComponent("new"), encoding: .utf8)).split(separator: "\n").map(String.init))
        let fillersThere = Set(try fm.contentsOfDirectory(atPath: halfSlots.path))
        check(!listed.isEmpty && listed == fillersThere && !Homes.newHoldsVault(roots: [aDir], 1),
              "(+) lists its fillers' names in the `new` marker")
        try Data("a share".utf8).write(to: halfSlots.appendingPathComponent("real-slot"))
        check(!half.store.hasVault && !Homes.holdsVault(aDir, 1), "a slot file written, and no vault.bin yet")
        let halfKept = Homes(dir: aDir, secrets: MemorySecrets())
        check(halfKept.count == 2 && !exists(Homes.folder(aDir, 1).appendingPathComponent("new"))
              && (try? Data(contentsOf: halfSlots.appendingPathComponent("real-slot"))) == Data("a share".utf8) && halfKept.front.number == 0,
              "a start keeps a new home whose slots hold a file that is not a listed filler, though it has no vault.bin")
        // With no list in the marker: kept only with a vault.bin beside files in slots.
        try Data().write(to: Homes.folder(aDir, 1).appendingPathComponent("new"))
        check(!Homes.newHoldsVault(roots: [aDir], 1), "a marker with no list and no vault.bin: not kept")
        try Data().write(to: Homes.folder(aDir, 1).appendingPathComponent("vault.bin"))
        check(Homes.newHoldsVault(roots: [aDir], 1), "a marker with no list, a vault.bin and files in slots: kept")
        try fm.removeItem(at: Homes.folder(aDir, 1).appendingPathComponent("vault.bin"))
        let halfGone = Homes(dir: aDir, secrets: MemorySecrets())
        check(halfGone.count == 1 && !exists(Homes.folder(aDir, 1)), "and that start removes it")
        // The app as started again: its homes, and the first home's device over them.
        aHomes = halfGone
        a0 = Device("Homes A", home: aHomes.front, like: a0)
        check(try a0.load("alpha") != nil && aHomes.front.mark == bHomes.front.mark, "the first home is as it was")
        let a1Home = try aHomes.addNew()
        // The same device in both: one identity, one quick key. "beta" is hosted by B.
        let a1 = Device("Homes A", home: a1Home, like: a0), b1 = Device("Homes B", home: bNew, like: b0)
        try await setUp("beta", host: b1, guests: [a1], devices: 2)
        // Stopped between the save and `keep`: the next start keeps the home, and leaves `front` as it is.
        let newMark = aDir.appendingPathComponent("homes/1/new")
        let slotsBefore = files(Homes.folder(aDir, 1))
        check(exists(newMark) && Homes.holdsVault(aDir, 1), "the vault is saved in the new home before it is kept")
        let cut = Homes(dir: aDir, secrets: MemorySecrets())
        check(cut.count == 2 && !exists(newMark) && !cut.isNew(cut.home(1)!) && cut.front.number == 0
              && slotsBefore.allSatisfy { $0.key == "/new" || files(Homes.folder(aDir, 1))[$0.key] == $0.value }
              && (try? Device("Homes A", home: cut.home(1)!, like: a0).load("beta")) != nil,
              "a start that finds `new` beside a saved vault keeps the home with every file; the vault opens")
        try Data().write(to: newMark)
        aHomes.keep(a1Home); bHomes.keep(bNew)
        check(!aHomes.isNew(a1Home) && aHomes.front.number == 1 && bHomes.front.number == 1
              && (try? String(contentsOf: aDir.appendingPathComponent("front"), encoding: .utf8)) == "1",
              "a vault saved in the new home keeps it and brings it to the front (`front` is 1)")
        check(a1.store.hasVault && a1Home.mark != nil && a1Home.mark != aHomes.home(0)?.mark && a1Home.mark == bNew.mark,
              "each home has its own vault: two marks on each device")
        check(aHomes.home(mark: a1Home.mark)?.number == 1 && aHomes.home(mark: aHomes.home(0)?.mark)?.number == 0
              && aHomes.home(mark: "nope") == nil, "a mark finds its home")
        check(try a0.load("beta") == nil && a1.load("alpha") == nil && a0.load("alpha") != nil && a1.load("beta") != nil,
              "a vault is found by its name in its own home only")

        // Each home has its own decoy: a wrong name opens that home's, never the other's.
        let d0 = try a0.find("wrong name").vault, d1 = try a1.find("wrong name").vault
        check(d0?.isDecoy == true && d1?.isDecoy == true, "a wrong name opens a decoy in each home")
        check(try d0!.vault.toBytes() != d1!.vault.toBytes()
              && d0!.vault.toBytes() == a0.find("another wrong one").vault!.vault.toBytes()
              && d1!.vault.toBytes() == a1.find("another wrong one").vault!.vault.toBytes(),
              "each home's own decoy: the two differ, and every wrong name in a home opens that home's")
        check(try ShareOps.mark(d0!.vault.toBytes()) != a1Home.mark && ShareOps.mark(d1!.vault.toBytes()) != aHomes.home(0)?.mark,
              "a home's decoy is not the other home's vault")

        // Colours: never the same on both homes.
        check(aHomes.colour(of: aHomes.home(0)!) == .gold && !aHomes.setColour(.gold, of: a1Home) && aHomes.setColour(.violet, of: a1Home)
              && aHomes.colour(of: a1Home) == .violet,
              "the other home's colour is refused (\"In use\"); another is kept in home.json")
        check(Homes.shownColour("mauve", home: 1, other: "gold") == .teal && Homes.shownColour("mauve", home: 0, other: "teal") == .gold
              && Homes.shownColour(nil, home: 1, other: nil) == .teal,
              "an unknown colour name shows as gold (teal beside gold); a missing one as the home's default")

        // Unlocking one home's vault never touches the other home.
        try await a1.quick.lockedAdd(EntryList.new(site: "beta-save.example", username: "b", password: "beta-pw"), main: a1.store.main)
        let beforeA1 = files(a1.dir), beforeB1 = files(b1.dir)
        let u = try await unlock(host: a0, guest: b0, vault: "alpha")
        check(await settled(u), "alpha unlocks between the two first homes")
        try await u.host.save(EntryList.new(site: "alpha-login.example", username: "al", password: "alpha-pw"))
        check(await settled(u), "and an edit syncs")
        check(await eventually { (try? await a0.quick.get(site: "alpha-login.example"))?.count == 1 }, "its quick store has the new login")
        u.lock()
        check(files(a1.dir) == beforeA1 && files(b1.dir) == beforeB1,
              "the other home's files (slots, quick store, inbox) are byte for byte as they were, on both devices")
        check(try await a1.quick.get(site: "alpha-login.example") == [] && a1.store.main.inboxEntries().count == 1,
              "the other home's Get does not see it, and its inbox still holds its own save")
        check(aHomes.unsyncedCount() == a0.store.unsyncedCount() + a1.store.unsyncedCount() && a1.store.unsyncedCount() == 1,
              "the daily reminder's number is every home's unsynced saves together")

        // Outside the app: the active vault only (the home in front), one user check a lookup.
        let auth = CountingAuth()
        let secrets = MemorySecrets()
        func active() -> ActiveQuick {
            ActiveQuick(aHomes) { h in
                QuickTier(url: h.store.quickURL, sharedURL: h.store.member.quickURL, key: a0.key, auth: auth,
                          throttle: GetThrottle(secrets: secrets), activity: h.main)
            }!
        }
        let u2 = try await unlock(host: b1, guest: a1, vault: "beta")
        check(await settled(u2), "beta unlocks between the two second homes")
        try await u2.guest.save(EntryList.new(site: "both.example", username: "in-beta", password: "pw-b"))
        check(await settled(u2), "a login saved in beta")
        check(await eventually { (try? await a1.quick.get(site: "both.example"))?.count == 1 }, "beta's quick store has it")
        u2.lock()
        let u3 = try await unlock(host: a0, guest: b0, vault: "alpha")
        check(await settled(u3), "alpha unlocks again")
        try await u3.host.save(EntryList.new(site: "both.example", username: "in-alpha", password: "pw-a"))
        check(await settled(u3), "a login for the same site saved in alpha")
        check(await eventually { (try? await a0.quick.get(site: "both.example"))?.count == 1 }, "alpha's quick store has it")
        u3.lock()
        let frontNow = aHomes.front
        let inFront = active()
        let checksBefore = auth.count
        let found = try await inFront.find(site: "both.example") ?? []
        let mine = frontNow.number == 1 ? "in-beta" : "in-alpha"
        check(found.map(\.username) == [mine] && auth.count == checksBefore + 1 && inFront.mark == frontNow.mark
              && inFront.colour == aHomes.colour(of: frontNow),
              "a lookup outside the app lists the active vault's login only, under one user check, in its colour")
        let fill = try await inFront.fill(site: "both.example")
        check(fill?.exact.count == 1 && auth.count == checksBefore + 2, "the fill list is the active vault's alone")
        if let o = aHomes.other(than: frontNow) {
            aHomes.bringToFront(o)
            let after = try await active().find(site: "both.example") ?? []
            check(after.map(\.username) == [mine == "in-beta" ? "in-alpha" : "in-beta"], "after the other vault comes to the front, only its login")
            aHomes.bringToFront(frontNow)
        }

        // Sync by vault: B hosts for both homes behind one door; A's guest of
        // each home gets its own session, to that home's room.
        try await a0.quick.lockedAdd(EntryList.new(site: "alpha-save.example", username: "a", password: "alpha-save"), main: a0.store.main)
        try await a1.quick.lockedAdd(EntryList.new(site: "beta-later.example", username: "b2", password: "beta-later"), main: a1.store.main)
        let alphaSave = a0.store.main.inboxEntries().filter { !$0.meta.carried }.map(\.hash)
        let betaSave = a1.store.main.inboxEntries().filter { !$0.meta.carried }.map(\.hash)
        check(alphaSave.count == 1 && betaSave.count == 1, "a locked save waits in each home of A")
        let door = try SyncDoor(identity: b0.identity, advertise: false, loopbackOnly: true, tailcat: nil)
        func room(_ d: Device) throws -> LockedSyncHost {
            try LockedSyncHost(identity: d.identity, main: d.store.main, blobs: d.store.blobs, noteKey: try d.key.publicKey(),
                               name: d.name, advertise: false, loopbackOnly: true, pollInterval: 0.3, tailcat: nil, room: true)
        }
        let r0 = try room(b0), r1 = try room(b1)
        door.set(r0, home: 0); door.set(r1, home: 1)
        let at = ep(try await door.start())
        check(r0.roomMark == bHomes.home(0)?.mark && r1.roomMark == bHomes.home(1)?.mark && r0.roomMark != r1.roomMark,
              "each room is of its home's vault")
        check((SyncDoor.pick([r0, r1], mark: r1.roomMark, peer: a0.pin) as AnyObject?) === r1
              && (SyncDoor.pick([r0, r1], mark: r0.roomMark, peer: a0.pin) as AnyObject?) === r0
              && (SyncDoor.pick([r0, r1], mark: nil, peer: a0.pin) as AnyObject?) === r0
              && SyncDoor.pick([r0, r1], mark: "nope", peer: a0.pin) == nil
              && SyncDoor.pick([r0, r1], mark: nil, peer: Device("Homes Stranger").pin) == nil,
              "the door takes the home from the mark; with none, the first home that knows the sender; a stranger gets none")
        func guest(_ d: Device) -> AutoSyncGuest {
            let key = try! d.key.publicKey()
            return AutoSyncGuest(context: {
                AutoSyncContext(identity: d.identity, name: d.name, main: d.store.main, ownKey: key, unlocked: nil,
                                blobs: d.store.blobs, lockedSession: { _ in false }, pollInterval: 0.3)
            }, events: { _ in })
        }
        let g1 = guest(a1)
        await g1.connect(at)
        check(await eventually { Set(b1.store.main.inboxEntries().map(\.hash)).isSuperset(of: betaSave) },
              "beta's save reaches B's second home over the second home's session")
        check(r1.servedCount == 1 && r0.servedCount == 0 && b0.store.main.inboxEntries().allSatisfy { !betaSave.contains($0.hash) },
              "served by the room with that mark, and nothing of it is in the other home")
        let g0 = guest(a0)
        await g0.connect(at)
        check(await eventually { Set(b0.store.main.inboxEntries().map(\.hash)).isSuperset(of: alphaSave) },
              "alpha's save reaches B's first home over its own session")
        check(r0.servedCount == 1 && r1.servedCount == 1 && g0.openSessions <= 1 && g1.openSessions <= 1
              && b1.store.main.inboxEntries().allSatisfy { !alphaSave.contains($0.hash) }
              && b0.store.main.inboxEntries().allSatisfy { !betaSave.contains($0.hash) },
              "one session for each vault, each home's saves in its own inbox only")
        g0.closeAll(); g1.closeAll()
        door.stop()

        // An ask to scan reaches the home its mark names; one without a mark falls back.
        let pieces = CodePieces()
        let asks = Box<[(String, String?)]>()
        asks.value = []
        pieces.onScanAskOf({ a, mark, peer in
            asks.value = (asks.value ?? []) + [(a.id, bHomes.home(mark: mark, peer: peer).map { "\($0.number)" })]
        }, end: { _ in })
        let betaMark = bHomes.home(1)!.mark!, alphaMark = bHomes.home(0)!.mark!
        pieces.handle(["t": "scan_ask", "id": "to-beta", "for": "unlock", "by": "Homes A", "left": 60, "mark": betaMark],
                      mark: nil, peer: a0.pin) { _ in }
        pieces.handle(["t": "scan_ask", "id": "to-alpha", "for": "unlock", "by": "Homes A", "left": 60, "mark": alphaMark],
                      mark: nil, peer: a0.pin) { _ in }
        pieces.handle(["t": "scan_ask", "id": "no-mark", "for": "unlock", "by": "Homes A", "left": 60], mark: nil, peer: a0.pin) { _ in }
        pieces.handle(["t": "scan_ask", "id": "by-session", "for": "unlock", "by": "Homes A", "left": 60], mark: betaMark, peer: a0.pin) { _ in }
        let got = Dictionary(uniqueKeysWithValues: (asks.value ?? []).map { ($0.0, $0.1 ?? "none") })
        check(got == ["to-beta": "1", "to-alpha": "0", "no-mark": "0", "by-session": "1"],
              "scan_ask: with a mark, that vault's home; with none, the session's vault, else the first home that knows the sender (\(got))")
        let out = Box<[JSON]>()
        out.value = []
        let sender = CodePieces()
        _ = sender.register(send: { m in out.value = (out.value ?? []) + [m] }, isOpen: { true }, mark: betaMark)
        _ = sender.register(send: { m in out.value = (out.value ?? []) + [m] }, isOpen: { true }, mark: alphaMark)
        let ask = sender.askScan(for: "unlock", by: "Homes B", mark: betaMark)
        let sent = (out.value ?? []).filter { $0["t"] as? String == "scan_ask" }
        check(sent.count == 1 && sent.first?["mark"] as? String == betaMark && sent.first?["id"] as? String == ask,
              "scan_ask carries its vault's mark and goes on that vault's sessions only")
        sender.endScanAsk(ask)
        let ends = (out.value ?? []).filter { $0["t"] as? String == "scan_ask_end" }
        check(ends.count == 1 && ends.first?["mark"] as? String == betaMark, "and so does scan_ask_end")

        // A scanned code finds its home (APP-PROTOCOL.md "Finding the vault"), and Add device outside (+).
        let provider = a0.key.provider(AuthGrant(context: nil))
        let unknownHost = Device("Homes Stranger 2").pin
        check(aHomes.front.number == 1, "beta's home is in front")
        let (fA, hA) = try Homes.findScanned(name: "alpha", key: provider, among: aHomes.frontFirst, shown: b0.pin)
        check(hA.number == 0 && fA.vault.map { !$0.isDecoy } == true && !Homes.refusesAdd(in: hA, found: fA),
              "an Add device code for the vault of the home that is not in front: found there, a rejoin in that home")
        aHomes.bringToFront(aHomes.home(0)!)
        let (fB, hB) = try Homes.findScanned(name: "beta", key: provider, among: aHomes.frontFirst, shown: b0.pin)
        check(aHomes.front.number == 0 && hB.number == 1 && fB.vault.map { !$0.isDecoy } == true && !Homes.refusesAdd(in: hB, found: fB),
              "the same with home 0 in front and a code for home 1's vault")
        let (fC, hC) = try Homes.findScanned(name: "gamma", key: provider, among: aHomes.frontFirst, shown: unknownHost)
        check(hC.number == 0 && fC.vault.map { $0.isDecoy } != false && Homes.refusesAdd(in: hC, found: fC),
              "another vault's code on a device with two vaults: the home in front's decoy, refused (Already set up)")
        let (fD, hD) = try Homes.findScanned(name: "gamma", key: provider, among: aHomes.frontFirst, shown: b0.pin)
        check(hD.number == 0 && Homes.refusesAdd(in: hD, found: fD),
              "and so is a name that opens no vault here, even from a device both vaults know")
        aHomes.bringToFront(aHomes.home(1)!)

        // Two vaults of one name on a device: nothing refuses it (that would tell the vault's
        // name from the decoy's); the device that shows the code settles which one opens.
        let tDir = fm.temporaryDirectory.appendingPathComponent("homes-twin-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: tDir) }
        let tHomes = Homes(dir: tDir, secrets: MemorySecrets())
        let t0 = Device("Homes T", home: tHomes.front), hostC = Device("Homes C"), hostD = Device("Homes D")
        try await setUp("twin", host: hostC, guests: [t0], devices: 2)
        let t1Home = try tHomes.addNew()
        let t1 = Device("Homes T", home: t1Home, like: t0)
        try await setUp("twin", host: hostD, guests: [t1], devices: 2)
        tHomes.keep(t1Home)
        check(tHomes.count == 2 && tHomes.front === t1Home && t1Home.mark != nil && t1Home.mark != tHomes.home(0)?.mark,
              "from (+), a second vault under the first one's name is saved, with nothing said of the name")
        let tKey = t0.key.provider(AuthGrant(context: nil))
        func twin(_ shown: Data) throws -> Int? {
            let (f, h) = try Homes.findScanned(name: "twin", key: tKey, among: tHomes.frontFirst, shown: shown)
            return f.vault.map { !$0.isDecoy } == true ? h.number : nil
        }
        check(try twin(hostC.pin) == 0 && twin(hostD.pin) == 1,
              "two vaults of one name: the code opens the one the showing device is in, in front or not")
        check(try twin(unknownHost) == 1, "a device in neither: the one in front")

        // Delete vault on a device with two: that home goes whole; the other stays where it is, under its number, in front.
        // No folder is ever renamed: a path made for one home never comes to name the other's files.
        let keptMark = a1Home.mark, keptColour = aHomes.colour(of: a1Home)
        let keptFiles = files(a1.dir)
        aHomes.remove(aHomes.home(0)!)
        check(aHomes.count == 1 && aHomes.front.number == 1 && aHomes.front === a1Home && !exists(Homes.folder(aDir, 0))
              && (try? String(contentsOf: aDir.appendingPathComponent("front"), encoding: .utf8)) == "1"
              && !exists(Homes.homesDir(aDir).appendingPathComponent("removing")),
              "Delete vault removes its home; one home is left, still homes/1, in front")
        check(aHomes.front.mark == keptMark && aHomes.colour(of: aHomes.front) == keptColour && files(Homes.folder(aDir, 1)) == keptFiles,
              "the other vault's home keeps its number, every file and its colour")
        let oneAtOne = Homes(dir: aDir, secrets: MemorySecrets())
        check(oneAtOne.count == 1 && oneAtOne.front.number == 1 && oneAtOne.front.mark == keptMark && !exists(Homes.folder(aDir, 0)),
              "started again, the device's one home is homes/1: no homes/0 is made beside it")
        let again = try oneAtOne.addNew()
        check(again.number == 0 && oneAtOne.count == 2 && oneAtOne.front.number == 1, "(+) then makes the number that is free, homes/0")
        oneAtOne.discardNew()
        check(oneAtOne.count == 1 && !exists(Homes.folder(aDir, 0)) && oneAtOne.front.mark == keptMark, "and Cancel removes it again")
        let kept = Device("Homes A", home: aHomes.front, like: a0)
        check(try kept.load("beta") != nil && kept.load("alpha") == nil && kept.find("alpha").vault?.isDecoy == true,
              "the vault that stays opens by its name; the deleted one's name opens the decoy")
        // A delete cut short (the note written, the folder still there) is finished at the next start.
        let cDir = tmp.appendingPathComponent("homes-c")
        let cHomes = Homes(dir: cDir, secrets: MemorySecrets())
        let c1 = try cHomes.addNew()
        try Data("x".utf8).write(to: c1.store.dir.appendingPathComponent("marker"))
        cHomes.keep(c1)
        // (An old note, the number alone: dropped, and nothing is removed for it.)
        try Data("0".utf8).write(to: Homes.homesDir(cDir).appendingPathComponent("removing"))
        let cOld = Homes(dir: cDir, secrets: MemorySecrets())
        check(cOld.count == 2 && exists(Homes.folder(cDir, 0)) && exists(Homes.folder(cDir, 1).appendingPathComponent("marker"))
              && !exists(Homes.homesDir(cDir).appendingPathComponent("removing")),
              "[P-A] a removal note from before the id (a number alone) is dropped, and nothing is removed for it")
        try Data("0 00ff00ff00ff00ff".utf8).write(to: Homes.homesDir(cDir).appendingPathComponent("removing"))
        let cUnmarked = Homes(dir: cDir, secrets: MemorySecrets())
        check(cUnmarked.count == 2 && exists(Homes.folder(cDir, 0)) && exists(Homes.folder(cDir, 1).appendingPathComponent("marker")),
              "[P-A] a note whose id the folder under its number does not hold removes nothing")
        try Data("0 00ff00ff00ff00ff".utf8).write(to: Homes.homesDir(cDir).appendingPathComponent("removing"))
        try Data("00ff00ff00ff00ff".utf8).write(to: Homes.folder(cDir, 0).appendingPathComponent("removing"))
        let cAgain = Homes(dir: cDir, secrets: MemorySecrets())
        check(cAgain.count == 1 && cAgain.front.number == 1 && exists(Homes.folder(cDir, 1).appendingPathComponent("marker"))
              && !exists(Homes.folder(cDir, 0)) && !exists(Homes.homesDir(cDir).appendingPathComponent("removing")),
              "a delete cut short is finished at the next start: home 0 is gone, home 1 stays homes/1")
        // The only home deleted: made again, empty.
        aHomes.remove(aHomes.front)
        check(aHomes.count == 1 && !aHomes.front.store.hasVault && aHomes.front.mark == nil
              && exists(Homes.folder(aDir, 0).appendingPathComponent("slots")),
              "deleting the only vault leaves one empty home with its slots folder")
        let emptied = Device("Homes A", home: aHomes.front, like: a0)
        check(try emptied.load("beta") == nil, "and nothing opens there")
        _ = fm
    }
}
