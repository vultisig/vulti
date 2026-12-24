// Homes (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"): a device keeps
// everything it has for a vault in a home, `homes/<n>` under each root the
// app has (its own directory, and the App Group container the extensions
// read), and has one or two (a device with one may have it under either
// number: a home keeps its folder for as long as it is there). Each home
// has its own `VaultStore`, so its
// own slots, decoy, quick store and inbox; nothing reads another home's
// folder through a store. Kept once, at the roots: `front` (the home in
// front) and what the device has for all its vaults (its keys, its name).
import Foundation
import os

/// Whether a home's folder is still the one its objects were made for.
/// Delete vault removes a home (`Homes.remove`), and a later (+) may make
/// a home under the same number: a store, a quick tier or a session made
/// before that still names `homes/<n>`. Every path of a home's files goes
/// through its gate (`SharedContainer.dir`, `VaultStore.dir`, `BlobStore.dir`,
/// `QuickTier.save`), so whatever is left running reads nothing and writes
/// nowhere. It holds across processes: an extension's view of the homes is
/// told by the folder itself (its file number changes when it is removed
/// or replaced). A home's folder is never renamed: the other home keeps
/// its number when one is removed, so no path ever comes to name another
/// vault's files.
/// Sort Label's folded groups, kept on this device for each vault: under
/// `list.collapsedLabels.<mark>`. `list.collapsedLabels` is the one key an
/// earlier version kept for its one vault: it is read, and becomes that
/// vault's own, only while the device has one vault.
enum FoldedLabels {
    static let oldKey = "list.collapsedLabels"

    static func get(mark: String?, only: Bool, defaults: UserDefaults = .standard) -> String {
        guard let mark else { return only ? defaults.string(forKey: oldKey) ?? "" : "" }
        if let own = defaults.string(forKey: oldKey + "." + mark) { return own }
        guard only, let old = defaults.string(forKey: oldKey) else { return "" }
        defaults.set(old, forKey: oldKey + "." + mark)
        return old
    }

    /// Delete vault: its folded groups go, and with them the one key from
    /// before, which the vault that is left must not take as its own.
    static func clear(mark: String?, defaults: UserDefaults = .standard) {
        if let mark { defaults.removeObject(forKey: oldKey + "." + mark) }
        defaults.removeObject(forKey: oldKey)
    }

    static func set(_ value: String, mark: String?, defaults: UserDefaults = .standard) {
        defaults.set(value, forKey: mark.map { oldKey + "." + $0 } ?? oldKey)
    }
}

/// A user check outside the app's own screens (an AutoFill or share sheet,
/// the Mac's AutoFill, the SSH agent) holds the home in front while it is
/// up: the app brings no other home forward meanwhile (`AppModel.frontBusy`).
/// Those run in other processes, so the hold is a file: `homes/holds/<id>`
/// at the App Group root, plain and empty, removed when the check ends. One
/// older than `life` is from a process that died, and counts for nothing.
enum FrontHolds {
    static let life: TimeInterval = 120
    /// A check that is still up says so this often (`FrontHoldingAuthenticator`).
    nonisolated(unsafe) static var beat: TimeInterval = 30
    private static func dir(_ root: URL) -> URL { Homes.homesDir(root).appendingPathComponent("holds", isDirectory: true) }

    /// nil: no hold is kept (the root has no homes yet: nothing is made in it).
    static func begin(_ root: URL) -> URL? {
        let fm = FileManager.default
        guard fm.fileExists(atPath: Homes.homesDir(root).path) else { return nil }
        try? fm.createDirectory(at: dir(root), withIntermediateDirectories: false)
        let u = dir(root).appendingPathComponent(UUID().uuidString)
        return (try? Data().write(to: u)) != nil ? u : nil
    }

    static func end(_ hold: URL?) { if let hold { try? FileManager.default.removeItem(at: hold) } }

    static func any(_ root: URL, now: Date = Date()) -> Bool {
        let fm = FileManager.default
        var held = false
        for u in (try? fm.contentsOfDirectory(at: dir(root), includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            let at = (try? u.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate
            // (One dated ahead of now, by a clock that was set back since, is as stale as an old one.)
            if let at, now.timeIntervalSince(at) < life, at.timeIntervalSince(now) < 5 { held = true } else { try? fm.removeItem(at: u) }
        }
        return held
    }
}

/// An authenticator whose check holds the home in front (`FrontHolds`).
struct FrontHoldingAuthenticator: Authenticator {
    let inner: any Authenticator
    /// The App Group root.
    let root: URL

    func authenticate(reason: String) async throws -> AuthGrant {
        let hold = FrontHolds.begin(root)
        // A check longer than a hold's life is not aged out: the hold is dated again while it is up.
        let beat = Task.detached {
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(FrontHolds.beat * 1_000_000_000))
                guard !Task.isCancelled, let hold else { return }
                try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: hold.path)
            }
        }
        defer { beat.cancel(); FrontHolds.end(hold) }
        return try await inner.authenticate(reason: reason)
    }
}

final class HomeGate: @unchecked Sendable {
    private let folder: URL
    private let made: UInt64?
    private let lock = NSLock()
    private var retired = false

    init(folder: URL) {
        self.folder = folder
        made = Self.fileNumber(folder)
    }

    private static func fileNumber(_ u: URL) -> UInt64? {
        var st = stat()
        return stat(u.path, &st) == 0 ? UInt64(st.st_ino) : nil
    }

    /// The home was removed in this process.
    func retire() { lock.withLock { retired = true } }

    var gone: Bool {
        if lock.withLock({ retired }) { return true }
        return Self.fileNumber(folder) != made
    }

    /// Where the paths of a home that is gone point: nothing can be made there.
    static let nowhere = URL(fileURLWithPath: "/dev/null/vulti-home-removed", isDirectory: true)
}

/// The home each piece left by the AutoFill extension came from, for the
/// code that comes back (`CodePieces.keepFor`): by its vault's mark, never
/// its number, which Delete vault gives to the other home.
final class CodesFrom: @unchecked Sendable {
    private let lock = NSLock()
    private var marks: [String: (mark: String?, at: Date)] = [:]

    func note(_ ids: [String], home: Home) {
        let mark = home.mark
        lock.withLock {
            let now = Date()
            marks = marks.filter { now.timeIntervalSince($0.value.at) < CodePieces.keepFor }
            for id in ids { marks[id] = (mark, now) }
        }
    }

    /// The home piece `id` came from, if it is still here; nil for an id
    /// that was never noted and for one whose vault was deleted since.
    func home(of id: String, in homes: Homes) -> Home? {
        guard let e = lock.withLock({ marks[id] }), let mark = e.mark else { return nil }
        return homes.home(mark: mark)
    }

    func clear() { lock.withLock { marks = [:] } }
}

/// A home's colour: the only label it has. Chosen on this device, kept in
/// plain beside the home, never sent anywhere.
enum HomeColour: String, CaseIterable, Sendable {
    case gold, teal, blue, violet, magenta, red, green, grey

    /// The colour's name for a person, in their language.
    var name: String {
        switch self {
        case .gold: tr("Gold")
        case .teal: tr("Teal")
        case .blue: tr("Blue")
        case .violet: tr("Violet")
        case .magenta: tr("Magenta")
        case .red: tr("Red")
        case .green: tr("Green")
        case .grey: tr("Grey")
        }
    }
}

/// One home: its number (0 or 1) and its store.
final class Home: @unchecked Sendable, Identifiable {
    let number: Int
    let store: VaultStore
    var id: Int { number }
    /// The home's files the extensions read too.
    var main: SharedContainer { store.main }

    init(number: Int, store: VaultStore) {
        self.number = number
        self.store = store
    }

    /// The mark of this home's vault (`ShareOps.mark`), from its public
    /// bytes; nil: no vault here. Needs no key.
    var mark: String? { main.mainMark }
}

/// The device's homes. Built before anything else reads storage: it moves
/// what an earlier version kept at the roots into `homes/0`, and finishes
/// an add or a delete that was cut short.
final class Homes: @unchecked Sendable {
    /// The app's own directory.
    let dir: URL
    /// The App Group container; `dir` again where there is none.
    let sharedDir: URL
    let secrets: SecretStore
    let quickSecrets: SecretStore
    private let lock = NSLock()
    /// One writer in any home's `slots/` at a time (`VaultStore.level`
    /// levels every home's files).
    private let io = NSLock()
    private var homes: [Home] = []
    /// The app only: false for an extension, which reads the App Group
    /// container alone and never adds or removes a home.
    let owns: Bool

    static let max = 2

    /// The app's homes.
    init(dir: URL, secrets: SecretStore, shared: URL? = nil, quickSecrets: SecretStore? = nil) {
        self.dir = dir
        self.sharedDir = shared ?? dir
        self.secrets = secrets
        self.quickSecrets = quickSecrets ?? secrets
        owns = true
        Self.settle(roots: roots)
        load()
        // The SSH agent's list is the device's, by home: the keys of a vault that is no longer here go.
        // (Only where it is known: a home that is not there, or one with no public bytes' file, holds no vault;
        // a mark that could not be read says nothing.)
        let fm = FileManager.default
        let none = Set((0..<Self.max).filter { n in
            !all.contains { $0.number == n } || !fm.fileExists(atPath: Self.folder(sharedDir, n).appendingPathComponent("vault.bin").path)
        })
        SshKeyList.prune(dir, marks: Dictionary(uniqueKeysWithValues: all.compactMap { h in h.mark.map { (h.number, $0) } }), none: none)
    }

    /// An extension's view of the homes: the App Group container alone.
    /// It never moves a root in and never makes a folder: only the app
    /// does (an older app may still be running over the root as it was).
    /// A root the app has not moved in yet is `needsApp`: the extension
    /// reads nothing and says "Open Vulti first".
    init(shared: URL, secrets: SecretStore) {
        dir = shared
        sharedDir = shared
        self.secrets = secrets
        quickSecrets = secrets
        owns = false
        // (Under the lock: a move the app is in the middle of has ended.)
        var unmoved = false
        Self.withRootLock(shared) { unmoved = Self.awaitsMove(shared) }
        needsApp = unmoved
        if unmoved { Self.sawUnmoved.withLock { $0 = true } }
        load()
    }

    /// An extension found its root not moved in: what it says in place of "No vault".
    private static let sawUnmoved = OSAllocatedUnfairLock(initialState: false)
    static func noVaultText(_ none: String) -> String { sawUnmoved.withLock { $0 } ? openFirstMessage : none }

    /// An extension only: the App Group root still holds what an earlier
    /// version kept there and the app has not moved it in (`homes/moved`
    /// is missing). Nothing is read; the user opens Vulti first.
    private(set) var needsApp = false
    static var openFirstMessage: String { tr("Open Vulti first") }
    /// A vault's share is saved in its home and its public bytes are not yet: the next unlock writes them.
    static var saveUnfinished: String { tr("Vulti could not finish saving this vault here. Unlock it to finish.") }

    /// `root` has per-home paths from before homes and no `homes/moved`.
    static func awaitsMove(_ root: URL) -> Bool {
        let fm = FileManager.default
        guard !fm.fileExists(atPath: movedURL(root).path) else { return false }
        return perHome.contains { fm.fileExists(atPath: root.appendingPathComponent($0).path) }
    }

    private var roots: [URL] { dir == sharedDir ? [dir] : [dir, sharedDir] }

    /// The home holds logins shared with this device (its `member/` has
    /// anything): Delete vault removes them with the home, and says so.
    func holdsShared(_ h: Home) -> Bool { !Self.memberContent(sharedDir, h.number).isEmpty }
    private static func memberContent(_ root: URL, _ n: Int) -> [String] {
        (try? FileManager.default.contentsOfDirectory(atPath: folder(root, n).appendingPathComponent("member").path)) ?? []
    }

    /// A user check outside the app's own screens is up (`FrontHolds`).
    /// A device with one home has nothing to bring forward, and asks no hold.
    var heldOutside: Bool { count > 1 && FrontHolds.any(sharedDir) }

    static func homesDir(_ root: URL) -> URL { root.appendingPathComponent("homes", isDirectory: true) }
    static func folder(_ root: URL, _ n: Int) -> URL { homesDir(root).appendingPathComponent("\(n)", isDirectory: true) }

    // MARK: the list

    var all: [Home] { lock.withLock { homes } }
    var count: Int { lock.withLock { homes.count } }
    func home(_ n: Int) -> Home? { lock.withLock { homes.first { $0.number == n } } }
    /// The home that is not `h`, if there are two.
    func other(than h: Home) -> Home? { lock.withLock { homes.first { $0.number != h.number } } }

    /// Every home, the one in front first: the order anything outside the
    /// app lists them in.
    var frontFirst: [Home] {
        let f = front.number
        return all.sorted { a, b in (a.number == f ? 0 : 1, a.number) < (b.number == f ? 0 : 1, b.number) }
    }

    /// Every home with a vault saved in it (its public bytes are there).
    var withVault: [Home] { all.filter { $0.main.vaultBytes() != nil } }

    /// The home whose vault has `mark`.
    func home(mark: String?) -> Home? {
        guard let mark, !mark.isEmpty else { return nil }
        return all.first { $0.mark == mark }
    }

    /// The home a message from `peer` is for (docs/APP-PROTOCOL.md
    /// "Sessions and asks, by vault"): the one whose vault has `mark`;
    /// without a mark (an older build) the one whose roster has the sender
    /// (one of that vault's own devices), then one that knows it as a
    /// member, the lower number first within each.
    func home(mark: String?, peer: Data?) -> Home? {
        if let mark, !mark.isEmpty { return home(mark: mark) }
        guard let peer else { return all.first }
        return all.first { $0.main.mainRoster()?.roster.id(of: peer) != nil } ?? all.first { $0.main.knows(peer) }
    }

    /// `homes/<n>` is a home: its folder is there with what a home has (its
    /// `slots` or the (+) marker in the app's own root; `home.json` or the
    /// vault's public bytes where the extensions read). A bare folder, as
    /// a late write of a removed home could leave, is not one.
    static func isHome(dir: URL, shared: URL, _ n: Int) -> Bool {
        let fm = FileManager.default
        let own = folder(dir, n), seen = folder(shared, n)
        guard fm.fileExists(atPath: own.path) else { return false }
        // One being removed (the note names it, and it holds the note's id) that could
        // not be removed whole yet: not a home; the next start tries again.
        if let text = try? String(contentsOf: removingURL(dir), encoding: .utf8) {
            let parts = text.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: " ").map(String.init)
            let held = [own, seen].compactMap { try? String(contentsOf: $0.appendingPathComponent("removing"), encoding: .utf8) }
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            if parts.count == 2, Int(parts[0]) == n, held.contains(parts[1]) { return false }
        }
        return fm.fileExists(atPath: own.appendingPathComponent("slots").path)
            || fm.fileExists(atPath: own.appendingPathComponent("new").path)
            || fm.fileExists(atPath: seen.appendingPathComponent("home.json").path)
            || fm.fileExists(atPath: seen.appendingPathComponent("vault.bin").path)
    }

    /// The homes that are there, by number. A device always has one: with
    /// none it is `homes/0`.
    private func load() {
        var list: [Home] = []
        if !needsApp {
            for n in 0..<Self.max where Self.isHome(dir: dir, shared: sharedDir, n) { list.append(make(n)) }
        }
        if list.isEmpty { list.append(make(0)) }
        lock.withLock { homes = list }
        wire()
    }

    private func make(_ n: Int) -> Home {
        let fm = FileManager.default
        if owns { for r in roots { try? fm.createDirectory(at: Self.folder(r, n), withIntermediateDirectories: true) } }
        let store = VaultStore(dir: Self.folder(dir, n), secrets: secrets,
                               shared: SharedContainer(dir: Self.folder(sharedDir, n), root: sharedDir,
                                                       gate: HomeGate(folder: Self.folder(sharedDir, n))),
                               quickSecrets: quickSecrets, io: io, deviceDir: dir)
        return Home(number: n, store: store)
    }

    /// Each store levels the files of every home in one pass, so file
    /// times do not say which home was used.
    private func wire() {
        for h in all {
            h.store.levelWith = { [weak self, weak h] in
                (self?.all ?? []).filter { $0 !== h }.map(\.store)
            }
        }
    }

    // MARK: the home in front

    private var frontURL: URL { sharedDir.appendingPathComponent("front") }

    /// The home in front (`front`: `0` or `1`; missing, or naming a home
    /// that is not there: the one there is, the lower number of two).
    var front: Home {
        let n = (try? String(contentsOf: frontURL, encoding: .utf8))
            .flatMap { Int($0.trimmingCharacters(in: .whitespacesAndNewlines)) } ?? 0
        return lock.withLock { homes.first { $0.number == n } ?? homes[0] }
    }

    /// Written when the user brings a home to the front and when a home is
    /// removed. The caller locks an open vault first.
    func bringToFront(_ h: Home) {
        try? Data("\(h.number)".utf8).write(to: frontURL, options: .atomic)
    }

    // MARK: colour

    private static func homeJSON(_ root: URL, _ n: Int) -> URL { folder(root, n).appendingPathComponent("home.json") }

    /// The colour name as stored; nil: missing or unreadable.
    private func storedColour(_ n: Int) -> String? {
        guard let d = try? Data(contentsOf: Self.homeJSON(sharedDir, n)), let j = try? Wire.parse(d) else { return nil }
        return j["colour"] as? String
    }

    /// The colour a home is shown in: its own; missing or unreadable, gold
    /// for home 0 and teal for home 1; a name this version does not know,
    /// gold (teal when the other home is gold), kept as it is.
    func colour(of h: Home) -> HomeColour {
        Self.shownColour(storedColour(h.number), home: h.number, other: other(than: h).map { storedColour($0.number) } ?? nil)
    }

    static func shownColour(_ stored: String?, home n: Int, other: String?) -> HomeColour {
        guard let stored else { return n == 0 ? .gold : .teal }
        if let c = HomeColour(rawValue: stored) { return c }
        return other == HomeColour.gold.rawValue ? .teal : .gold
    }

    /// Two homes never have the same colour: false, and nothing written,
    /// when the other home has `c`.
    @discardableResult func setColour(_ c: HomeColour, of h: Home) -> Bool {
        if let o = other(than: h), colour(of: o) == c { return false }
        Self.writeColour(c.rawValue, root: sharedDir, h.number)
        return true
    }

    private static func writeColour(_ name: String, root: URL, _ n: Int) {
        guard let d = try? Wire.json(["v": 1, "colour": name]) else { return }
        try? FileManager.default.createDirectory(at: folder(root, n), withIntermediateDirectories: true)
        try? d.write(to: homeJSON(root, n), options: .atomic)
    }

    // MARK: adding the second home

    private static func newURL(_ root: URL, _ n: Int) -> URL { folder(root, n).appendingPathComponent("new") }

    /// (+): makes the home this device does not have (`homes/1`, or
    /// `homes/0` when the vault here is in `homes/1`), empty, with its
    /// `slots/` and fillers and the first colour the other does not have,
    /// marked new. It is kept only when a vault is saved in it (`keep`);
    /// anything else removes it (`discardNew`).
    func addNew() throws -> Home {
        guard !storageUnread else { throw StorageError(message: Self.unreadMessage) }
        guard owns, count == 1, let first = all.first, let n = (0..<Self.max).first(where: { $0 != first.number }) else {
            throw StorageError(message: shown("This device already has two vaults"))
        }
        let fm = FileManager.default
        // (A bare folder left there is not a home: nothing of it is kept.)
        // A removal of the home that had this number is over from here,
        // done or not: its note never reaches the home made now.
        // What it left that cannot be removed is never built on: no home is made.
        guard io.withLock({ Self.remade(roots: roots, n, anyway: false) }) else {
            throw StorageError(message: shown("Vulti could not clear the old vault. Restart Vulti and try again."))
        }
        try fm.createDirectory(at: Self.folder(dir, n), withIntermediateDirectories: true)
        try Data().write(to: Self.newURL(dir, n))
        let taken = colour(of: first)
        let colour = HomeColour.allCases.first { $0 != taken } ?? .teal
        Self.writeColour(colour.rawValue, root: sharedDir, n)
        let h = make(n)
        try h.store.prepareSlots()
        // The fillers' names, in the marker: a start that finds any other
        // file in `slots` knows a vault was saved here (`newHoldsVault`).
        let fillers = (try? fm.contentsOfDirectory(atPath: Self.folder(dir, n).appendingPathComponent("slots").path)) ?? []
        try Data(fillers.sorted().joined(separator: "\n").utf8).write(to: Self.newURL(dir, n), options: .atomic)
        lock.withLock { homes = (homes + [h]).sorted { $0.number < $1.number } }
        wire()
        return h
    }

    /// `h` was made by (+) and holds no vault yet.
    func isNew(_ h: Home) -> Bool { FileManager.default.fileExists(atPath: Self.newURL(dir, h.number).path) }

    /// A vault was saved in the new home: it stays, and comes to the front.
    func keep(_ h: Home) {
        guard isNew(h) else { return }
        try? FileManager.default.removeItem(at: Self.newURL(dir, h.number))
        bringToFront(h)
    }

    /// Whether the home (+) made holds a vault: the rule a start uses
    /// (`newHoldsVault`), so a share that was saved is never thrown away
    /// because its public bytes were not written yet.
    func newHoldsVault(_ h: Home) -> Bool { Self.newHoldsVault(roots: roots, h.number) }

    /// Cancel or a failure in the new home: its folder goes. Never one
    /// that holds a vault (`newHoldsVault`).
    /// Under the lock every save of a vault writes under (`VaultStore.save`):
    /// a save that is writing the slot now has ended before this looks, and
    /// one that comes after finds the home gone (its gate) and writes nothing.
    func discardNew() {
        guard owns, let h = all.first(where: { isNew($0) }), count == 2 else { return }
        let dropped: Bool = io.withLock {
            guard !newHoldsVault(h) else { return false }
            h.main.gate?.retire()
            for r in roots where Self.memberContent(r, h.number).isEmpty { try? FileManager.default.removeItem(at: Self.folder(r, h.number)) }
            return true
        }
        guard dropped else { return }
        lock.withLock { homes.removeAll { $0 === h } }
        if let first = all.first { bringToFront(first) }
        wire()
    }

    // MARK: deleting a home

    /// The note of a removal under way, in the app's own root:
    /// `homes/removing`, plain, `<n> <hex id>`. The folder being removed
    /// holds the same id in `homes/<n>/removing` at every root.
    private static func removingURL(_ root: URL) -> URL { homesDir(root).appendingPathComponent("removing") }
    private static func doomedURL(_ root: URL, _ n: Int) -> URL { folder(root, n).appendingPathComponent("removing") }

    /// The note: the home's number and the id its folders hold. nil: none,
    /// or one this version does not read (a number alone, from before the
    /// id): that one is dropped, and nothing is removed for it.
    private static func removalNote(_ first: URL) -> (n: Int, id: String)? {
        guard let text = try? String(contentsOf: removingURL(first), encoding: .utf8) else { return nil }
        let parts = text.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: " ").map(String.init)
        guard parts.count == 2, let n = Int(parts[0]), (0..<max).contains(n), (1...64).contains(parts[1].count),
              parts[1].allSatisfy({ $0.isHexDigit }) else {
            try? FileManager.default.removeItem(at: removingURL(first))
            return nil
        }
        return (n, parts[1])
    }

    /// A home is being made under number `n` ((+), or `homes/0` made again
    /// after the only home was deleted): whatever was left under that
    /// number goes, and with it the note of a removal of that number and
    /// the folders' marks, so nothing a later start does can take the home
    /// made here. False: a folder could not be removed; with `anyway` the
    /// note and the marks are cleared all the same (the home is made
    /// whatever is left), without it they stay and no home is to be made.
    /// Under `io`.
    private static func remade(roots: [URL], _ n: Int, anyway: Bool) -> Bool {
        let fm = FileManager.default
        var clear = true
        for r in roots {
            withRootLock(r) {
                let f = folder(r, n)
                guard fm.fileExists(atPath: f.path) else { return }
                // A folder that was spared for the logins shared with this device (`discardNew`, `settle`)
                // and is no removal's (it holds no id): its `member/` stays where it is, for the home made
                // under that number; the rest of it goes.
                if !anyway, !fm.fileExists(atPath: doomedURL(r, n).path), !memberContent(r, n).isEmpty {
                    for name in (try? fm.contentsOfDirectory(atPath: f.path)) ?? [] where name != "member" {
                        if (try? fm.removeItem(at: f.appendingPathComponent(name))) == nil { clear = false }
                    }
                    return
                }
                if !removeFolder(f) { clear = false }
            }
        }
        guard clear || anyway else { return false }
        // What could not be removed is emptied, so nothing of the deleted vault (its public
        // bytes, its quick store) is read in the home made over it.
        if !clear {
            for r in roots { emptyFiles(folder(r, n)) }
        }
        if let first = roots.first, let note = removalNote(first), note.n == n { try? fm.removeItem(at: removingURL(first)) }
        for r in roots { try? fm.removeItem(at: doomedURL(r, n)) }
        return clear
    }

    /// Every file under `u` that could not be deleted is made empty (its mark, `removing`, apart).
    private static func emptyFiles(_ u: URL) {
        let fm = FileManager.default
        for rel in fm.enumerator(atPath: u.path)?.allObjects as? [String] ?? [] where rel != "removing" {
            let f = u.appendingPathComponent(rel)
            var isDir: ObjCBool = false
            if fm.fileExists(atPath: f.path, isDirectory: &isDir), !isDir.boolValue { try? Data().write(to: f) }
        }
    }

    /// Removes a home's folder, its mark (`removing`) last: a removal that
    /// stops half way leaves a folder that still says it is to be removed.
    private static func removeFolder(_ u: URL) -> Bool {
        let fm = FileManager.default
        var ok = true
        for name in (try? fm.contentsOfDirectory(atPath: u.path)) ?? [] where name != "removing" {
            do { try fm.removeItem(at: u.appendingPathComponent(name)) } catch {
                Log.net("homes: a removed home's path is still there: \(error)")
                ok = false
            }
        }
        guard ok else { return false }
        do { try fm.removeItem(at: u) } catch {
            Log.net("homes: a removed home's folder is still there: \(error)")
            return false
        }
        return true
    }

    /// Delete vault, from the vault or its decoy: `h`'s folder goes at
    /// every root, with both slots, every file and its blobs. The other
    /// home, if any, stays where it is, under its own number, and comes to
    /// the front; with none, `homes/0` is made, empty, with `no-vault` and
    /// fresh fillers. No folder is renamed: a path made for one home never
    /// comes to name the other's files.
    /// False: something of the home is still on the disk, and the person is told.
    @discardableResult func remove(_ h: Home) -> Bool {
        guard owns, all.contains(where: { $0 === h }) else { return true }
        // Every object made for that home is stale from here: whatever
        // still runs with one writes nowhere (`HomeGate`).
        h.main.gate?.retire()
        let n = h.number
        io.withLock {
            // What is being done, so a start finishes it (`settle`): the
            // folders are marked with an id first, then the note names it.
            var bytes = [UInt8](repeating: 0, count: 16)
            for i in bytes.indices { bytes[i] = UInt8.random(in: 0...255) }
            let id = bytes.map { String(format: "%02x", $0) }.joined()
            for r in roots where FileManager.default.fileExists(atPath: Self.folder(r, n).path) {
                if (try? Data(id.utf8).write(to: Self.doomedURL(r, n), options: .atomic)) == nil {
                    // It cannot be marked: removed now, as the user just confirmed. What is still
                    // there after that keeps the note (`finishRemoval` clears it with no root left).
                    Self.withRootLock(r) {
                        if !Self.removeFolder(Self.folder(r, n)) { Self.emptyFiles(Self.folder(r, n)) }
                    }
                }
            }
            // With no room even for the note (a full disk) it is removed without one, now.
            let noted = (try? Data("\(n) \(id)".utf8).write(to: Self.removingURL(dir), options: .atomic)) != nil
            Self.finishRemoval(roots: roots, noted ? nil : (n, id))
        }
        let whole = !roots.contains { FileManager.default.fileExists(atPath: Self.folder($0, n).path) }
        lock.withLock { homes.removeAll { $0 === h } }
        if all.isEmpty {
            // `homes/0` again, for whatever vault comes next: the removal's note never reaches it.
            _ = io.withLock { Self.remade(roots: roots, 0, anyway: true) }
            let fresh = make(0)
            lock.withLock { homes = [fresh] }
            fresh.store.makeEmpty()
        }
        if let first = all.first { bringToFront(first) }
        wire()
        return whole
    }

    /// Under the note `homes/removing` in the app's own root (`<n> <id>`):
    /// removes that home at every root, each under its lock, and only a
    /// folder that holds that id (`homes/<n>/removing`): one made since
    /// under the same number holds none and is never touched. The note
    /// stays until every root is done, so a start tries again; it is
    /// cleared whenever a home is made under that number (`remade`). With
    /// home 0 go the paths an earlier version left at the root that never
    /// moved in (`moveIn`): they were that vault's. Not a locked save that
    /// came to the root's `inbox` after the move (an older extension still
    /// running): that one is never deleted unread (`rescueLateSaves`).
    /// `known`: the removal itself, when its note could not be written.
    private static func finishRemoval(roots: [URL], _ known: (Int, String)? = nil) {
        let fm = FileManager.default
        guard let first = roots.first, let (n, id) = known ?? removalNote(first) else { return }
        var done = true
        for r in roots {
            withRootLock(r) {
                let there = fm.fileExists(atPath: folder(r, n).path)
                let marked = (try? String(contentsOf: doomedURL(r, n), encoding: .utf8))?
                    .trimmingCharacters(in: .whitespacesAndNewlines) == id
                // A folder under that number that does not hold the id: nothing of this root is removed, and
                // the note stays (it is cleared when a home is made under that number: `remade`).
                // (An empty one is no home and holds nothing: what a removal leaves when only the folder itself would not go.)
                let bare = there && !marked && (try? fm.contentsOfDirectory(atPath: folder(r, n).path))?.isEmpty == true
                if there && !marked && !bare { done = false; return }
                if there, !removeFolder(folder(r, n)) { done = false }
                var gone: [URL] = []
                if n == 0 {
                    // Moved in or not, they were that vault's; and nothing moves in after this.
                    let late = lateSaves(r)
                    gone += (perHome + [asideName]).filter { $0 != "inbox" || late.isEmpty }.map { r.appendingPathComponent($0) }
                    if !late.isEmpty {
                        let keep = Set(late.map(\.lastPathComponent))
                        let inbox = r.appendingPathComponent("inbox")
                        gone += ((try? fm.contentsOfDirectory(atPath: inbox.path)) ?? []).filter { !keep.contains($0) }
                            .map { inbox.appendingPathComponent($0) }
                    }
                    if !fm.fileExists(atPath: movedURL(r).path) { try? Data().write(to: movedURL(r)) }
                    // The vault the root's paths were is deleted: what turns up there from now on is no home's.
                    try? Data().write(to: rootGoneURL(r))
                }
                for u in gone where fm.fileExists(atPath: u.path) {
                    do { try fm.removeItem(at: u) } catch {
                        Log.net("homes: a removed home's path is still there: \(error)")
                        done = false
                    }
                }
            }
        }
        if done { try? fm.removeItem(at: removingURL(first)) }
    }

    /// The items of a root's `inbox` written after the move in was marked
    /// done (`homes/moved`): locked saves an older extension process, still
    /// running after the update, went on queueing at the root.
    private static func lateSaves(_ root: URL) -> [URL] {
        let fm = FileManager.default
        guard let marked = (try? fm.attributesOfItem(atPath: movedURL(root).path))?[.modificationDate] as? Date else { return [] }
        let inbox = root.appendingPathComponent("inbox")
        return ((try? fm.contentsOfDirectory(at: inbox, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []).filter {
            ((try? $0.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate).map { $0 > marked } ?? false
        }
    }

    /// `homes/moved-gone`, plain and empty, beside `homes/moved`: the vault
    /// that was moved in from the root was deleted since. A save that turns
    /// up at the root after that was sealed for that vault, and is no
    /// home's: it stays where it is.
    static func rootGoneURL(_ root: URL) -> URL { homesDir(root).appendingPathComponent("moved-gone") }

    /// At a start, the app only: those late saves are moved into the inbox
    /// of `homes/0`, where the vault that extension knew was moved, never
    /// left unread there and never deleted. Not once that vault was deleted
    /// (`rootGoneURL`), and not into another home: they are sealed for that
    /// vault. One whose name is taken in the inbox stays where it is.
    private static func rescueLateSaves(_ root: URL) {
        let fm = FileManager.default
        guard !fm.fileExists(atPath: rootGoneURL(root).path), fm.fileExists(atPath: folder(root, 0).path) else { return }
        let late = lateSaves(root)
        guard !late.isEmpty else { return }
        let inbox = folder(root, 0).appendingPathComponent("inbox")
        try? fm.createDirectory(at: inbox, withIntermediateDirectories: true)
        for u in late {
            let to = inbox.appendingPathComponent(u.lastPathComponent)
            if !fm.fileExists(atPath: to.path) { try? fm.moveItem(at: u, to: to) }
        }
        if ((try? fm.contentsOfDirectory(atPath: root.appendingPathComponent("inbox").path)) ?? ["x"]).isEmpty {
            try? fm.removeItem(at: root.appendingPathComponent("inbox"))
        }
    }

    // MARK: at start

    /// Before anything reads storage: a removal cut short, the move into
    /// `homes/0` at every root (once), and a new home never finished.
    private static func settle(roots: [URL]) {
        let fm = FileManager.default
        finishRemoval(roots: roots)
        for r in roots { withRootLock(r) { moveIn(r); rescueLateSaves(r) } }
        guard let first = roots.first else { return }
        for n in 0..<max where fm.fileExists(atPath: newURL(first, n).path) {
            if newHoldsVault(roots: roots, n) {
                // The vault was saved there and the app stopped before `keep`:
                // the home stays. `front` is left as it is.
                try? fm.removeItem(at: newURL(first, n))
            } else {
                // (Never a folder that holds logins shared with this device.)
                for r in roots where memberContent(r, n).isEmpty { try? fm.removeItem(at: folder(r, n)) }
            }
        }
        // A folder at another root with none in the app's own (an add cut
        // short before its marker, a late write of a removed home) is not
        // a home (`isHome`). It goes only when it holds nothing a vault
        // would miss: no public bytes, no locked save, and nothing shared
        // with this device (`member/`: a device that is only a member has
        // its shared logins and its saves for their owner there).
        for r in roots.dropFirst() {
            for n in 0..<max where fm.fileExists(atPath: folder(r, n).path) && !fm.fileExists(atPath: folder(first, n).path) {
                let inbox = (try? fm.contentsOfDirectory(atPath: folder(r, n).appendingPathComponent("inbox").path)) ?? []
                let member = memberContent(r, n)
                if !holdsVault(r, n), inbox.isEmpty, member.isEmpty { withRootLock(r) { try? fm.removeItem(at: folder(r, n)) } }
            }
        }
    }

    /// Everything an earlier version kept at a root for its one vault
    /// (docs/APP-PROTOCOL.md "Where a home is"). What the device keeps once
    /// is not here and stays: its name, the sockets, the SSH agent's key
    /// list, the reminder's switch.
    static let perHome: [String] = [
        // The app's own directory.
        "slots", "no-vault", "blobs",
        // The home's files (the App Group container where there is one).
        "quick.bin", "quick-decoy.bin", "quick-memo.bin", "ssh-root.bin", "vault.bin", "inbox", "activity.bin", "uses.bin",
        "member", "codes-in.json", "codes-out.json", "roster.json", "device.bin", "device.json", "pending.bin",
        "updated.json", "news.json", "main.log", "inbox.log", "activity-peers.json", "done.json", "peers.json",
        "relay.json", "news-uses.json", "membership.json", "package.bin", "blobs.keep", "lost-kept.json",
    ]

    /// Home `n` at `root` holds a vault, told without a key: its vault's
    /// public bytes are there (`vault.bin`, written by `VaultStore.save`
    /// right after the slot, when a real vault is first saved in a home).
    static func holdsVault(_ root: URL, _ n: Int) -> Bool {
        let u = folder(root, n).appendingPathComponent("vault.bin")
        return ((try? FileManager.default.attributesOfItem(atPath: u.path)[.size] as? NSNumber)?.intValue ?? 0) > 0
    }

    /// A home 1 still marked new holds a vault (a stop between the save
    /// and `keep`), told without a key: its public bytes are there
    /// (`holdsVault`), or its `slots` has a file that is not one of the
    /// fillers `addNew` listed in the marker (the slot was written and the
    /// app stopped before `vault.bin`). A marker with no list (empty or
    /// unreadable): a `vault.bin`, even an empty one, beside any file in
    /// `slots`.
    static func newHoldsVault(roots: [URL], _ n: Int) -> Bool {
        let fm = FileManager.default
        if roots.contains(where: { holdsVault($0, n) }) { return true }
        guard let first = roots.first else { return false }
        let slots = (try? fm.contentsOfDirectory(atPath: folder(first, n).appendingPathComponent("slots").path)) ?? []
        let listed = (try? String(contentsOf: newURL(first, n), encoding: .utf8))?
            .split(separator: "\n").map(String.init).filter { !$0.isEmpty } ?? []
        if !listed.isEmpty { return slots.contains { !listed.contains($0) } }
        return !slots.isEmpty && roots.contains { fm.fileExists(atPath: folder($0, n).appendingPathComponent("vault.bin").path) }
    }

    /// `root` still has a `slots` directory from before homes with a file
    /// in it (or one that cannot be listed): a move in that did not finish.
    /// It may hold the only copy of a key share, so until it is moved the
    /// device is not one with no vault, whatever `homes/0` looks like.
    static func unmoved(_ root: URL) -> Bool {
        let fm = FileManager.default
        let slots = root.appendingPathComponent("slots", isDirectory: true)
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: slots.path, isDirectory: &isDir) else { return false }
        guard isDir.boolValue else { return true }
        guard let e = fm.enumerator(at: slots, includingPropertiesForKeys: [.isDirectoryKey]) else { return true }
        for case let u as URL in e where (try? u.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) != true { return true }
        return (try? fm.contentsOfDirectory(atPath: slots.path)) == nil
    }

    static let unreadMessage = shown("Vulti could not read its storage. Unlock this device and open Vulti again.")

    /// The app's own root still holds slots that could not be moved into
    /// `homes/0`: the app says so (`unreadMessage`) and offers no Add
    /// vault, Scan, Unlock or Get. Nothing makes fillers or `no-vault` in a
    /// home meanwhile (`VaultStore`).
    var storageUnread: Bool { owns && Self.unmoved(dir) }

    /// Tries the move in again (the device was unlocked since): true when
    /// nothing is left unread.
    @discardableResult func moveInAgain() -> Bool {
        guard owns else { return true }
        for r in roots { Self.withRootLock(r) { Self.moveIn(r) } }
        return !storageUnread
    }

    /// `homes/moved` at a root, plain and empty: the move in has run there
    /// and never runs again.
    static func movedURL(_ root: URL) -> URL { homesDir(root).appendingPathComponent("moved") }

    /// Where the user's "Set aside" puts a root `slots` that could not be
    /// moved in (`setAside`).
    static let asideName = "slots.aside"

    /// The way out of "could not read its storage" once the move has run
    /// (`homes/moved` is there) and the root's `slots` still holds a file:
    /// one whose name `homes/0` also has, so it was left where it was. The
    /// root's `slots` is renamed `slots.aside` (a number added if that is
    /// taken): nothing is deleted, nothing reads it again, and it goes with
    /// the vault of `homes/0` when that is deleted. False: the move has not
    /// run to its end (a locked device: unlock and open Vulti again), or
    /// the rename failed.
    @discardableResult func setAside() -> Bool {
        guard owns, storageUnread else { return !storageUnread }
        var ok = false
        Self.withRootLock(dir) {
            let fm = FileManager.default
            guard fm.fileExists(atPath: Self.movedURL(dir).path) else { return }
            var to = dir.appendingPathComponent(Self.asideName)
            var n = 1
            while fm.fileExists(atPath: to.path) { n += 1; to = dir.appendingPathComponent("\(Self.asideName).\(n)") }
            ok = (try? fm.moveItem(at: dir.appendingPathComponent("slots"), to: to)) != nil
        }
        return ok && !storageUnread
    }

    /// Whether "Set aside" can be offered: the move has run and left slots.
    var canSetAside: Bool { storageUnread && FileManager.default.fileExists(atPath: Self.movedURL(dir).path) }

    /// Moving in, once: while `homes/moved` is missing at `root`, `homes/0`
    /// is made and every per-home path moves into it, then `home.json`
    /// (gold). Nothing that could be the only copy is ever deleted. For
    /// each per-home name at the root:
    /// - `homes/0` has no such name: it is moved in.
    /// - both are directories: each child of the root's is moved into the
    ///   home's when no child of that name is there, directories within
    ///   them the same way; a child whose name is in both stays at the
    ///   root. The root's directory is removed only once it is empty.
    /// - anything else (a plain file in both, a file against a
    ///   directory): the root's copy stays where it is.
    /// When every move was made or left for a name in both, `homes/moved`
    /// is written, and from then on nothing at the root is moved or read: a
    /// vault deleted later can never get the old paths back as another's.
    /// A move that fails (a locked device, a protected file) writes no
    /// marker and leaves its path for the next start. A root `slots` that
    /// still holds a file is `unmoved` either way.
    /// Only the app moves in, never an extension (`awaitsMove`).
    static func moveIn(_ root: URL) {
        let fm = FileManager.default
        guard !fm.fileExists(atPath: movedURL(root).path) else { return }
        let first = !fm.fileExists(atPath: homesDir(root).path)
        let home0 = folder(root, 0)
        var failed = false
        for name in perHome {
            let from = root.appendingPathComponent(name), to = home0.appendingPathComponent(name)
            guard fm.fileExists(atPath: from.path) else { continue }
            // (Made only for something to move: a device whose one vault is in `homes/1` gets no empty `homes/0`.)
            try? fm.createDirectory(at: home0, withIntermediateDirectories: true)
            guard fm.fileExists(atPath: home0.path) else { failed = true; break }
            if !merge(from, into: to) { failed = true }
        }
        if first {
            try? fm.createDirectory(at: home0, withIntermediateDirectories: true)
            if fm.fileExists(atPath: home0.path), !fm.fileExists(atPath: homeJSON(root, 0).path) {
                writeColour(HomeColour.gold.rawValue, root: root, 0)
            }
        }
        guard !failed, fm.fileExists(atPath: homesDir(root).path) else { return }
        do { try Data().write(to: movedURL(root)) } catch { Log.net("homes: the move in could not be marked done: \(error)") }
    }

    /// `from` (at the root) into `to` (in the home), deleting nothing but
    /// a directory that has become empty (`moveIn`). False: a move failed
    /// (not: it was left because the home has that name).
    private static func merge(_ from: URL, into to: URL) -> Bool {
        let fm = FileManager.default
        var fromDir: ObjCBool = false, toDir: ObjCBool = false
        guard fm.fileExists(atPath: from.path, isDirectory: &fromDir) else { return true }
        guard fm.fileExists(atPath: to.path, isDirectory: &toDir) else {
            do { try fm.moveItem(at: from, to: to); return true } catch {
                Log.net("homes: a path could not be moved in: \(error)")
                return false
            }
        }
        // A plain file in conflict, or a file against a directory: the root's stays.
        guard fromDir.boolValue, toDir.boolValue else { return true }
        guard let children = try? fm.contentsOfDirectory(atPath: from.path) else { return false }
        var ok = true
        for c in children where !merge(from.appendingPathComponent(c), into: to.appendingPathComponent(c)) { ok = false }
        // Only when empty: `rmdir` refuses anything else.
        if (try? fm.contentsOfDirectory(atPath: from.path))?.isEmpty == true { _ = rmdir(from.path) }
        return ok
    }

    /// One mover at a root at a time, across the app and its extensions.
    private static func withRootLock(_ root: URL, _ f: () -> Void) {
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let fd = open(root.appendingPathComponent("homes.lock").path, O_CREAT | O_RDWR, 0o600)
        guard fd >= 0 else { f(); return }
        defer { close(fd) }
        flock(fd, LOCK_EX)
        defer { flock(fd, LOCK_UN) }
        f()
    }

    // MARK: a scanned code (docs/APP-PROTOCOL.md "Finding the vault")

    /// The home a scanned code's vault `name` is in, among `all` (the home
    /// in front first), and what the name opens there: 1. a home whose
    /// real slot holds a vault under that name (two vaults may have one
    /// name: then the first whose vault has the identity the code shows,
    /// else the first); 2. else the first whose
    /// roster copy has the identity the code shows (`shown`); 3. else the
    /// first (its decoy, or nothing). Choosing the home is only a lookup:
    /// the session checks the pin and the vault as always. `key` must be
    /// covered by a user check.
    static func findScanned(name: String, key: DeviceKeyProvider, among all: [Home], shown: Data) throws -> (VaultStore.Found, Home) {
        var found: [(Home, VaultStore.Found)] = []
        for h in all { found.append((h, try h.store.find(name: name, key: key))) }
        let real = found.filter { $0.1.vault.map { !$0.isDecoy } ?? false }
        if let hit = real.first(where: { $0.1.vault?.roster.id(of: shown) != nil }) ?? real.first { return (hit.1, hit.0) }
        guard let first = found.first else { throw StorageError(message: "No home") }
        let pick = found.first { $0.0.main.mainRoster()?.roster.id(of: shown) != nil } ?? first
        return (pick.1, pick.0)
    }

    /// A setup or Add device code scanned outside (+), which `findScanned`
    /// put in home `at` with `found`: refused "Already set up" unless the
    /// name opens that home's own vault (then Add device is a rejoin). A
    /// home holds one vault: a code of another vault is for (+).
    static func refusesAdd(in at: Home, found: VaultStore.Found) -> Bool {
        at.store.hasVault && (found.vault.map { $0.isDecoy } ?? true)
    }

    // MARK: every home

    /// The saves made while locked that have not joined their vault, over
    /// every home (the daily reminder's one number).
    func unsyncedCount() -> Int { all.reduce(0) { $0 + $1.store.unsyncedCount() } }
}

extension SharedContainer {
    /// The files of every home on this device, this one's among them, by
    /// number; only this one when it is not in a home.
    var homes: [SharedContainer] {
        guard let root else { return [self] }
        return (0..<Homes.max).map { Homes.folder(root, $0) }
            .filter { FileManager.default.fileExists(atPath: $0.path) }
            .map { SharedContainer(dir: $0, root: root) }
    }

    /// These are the files of the active vault: the home in front (`front`
    /// at the root), or a container that is not in a home.
    var isFront: Bool {
        guard let root else { return true }
        let n = (try? String(contentsOf: root.appendingPathComponent("front"), encoding: .utf8))
            .flatMap { Int($0.trimmingCharacters(in: .whitespacesAndNewlines)) } ?? 0
        // The homes as `Homes` counts them where the extensions read (`isHome`): a bare folder is none.
        let all = homes.map(\.homeNumber)
        let valid = all.filter { Homes.isHome(dir: root, shared: root, $0) }
        let there = valid.isEmpty ? all : valid
        return homeNumber == (there.contains(n) ? n : there.first ?? 0)
    }

    /// Another home of this device holds the vault with these public bytes.
    func heldElsewhere(_ vaultBytes: Data) -> Bool {
        homes.contains { $0.dir != dir && $0.vaultBytes() == vaultBytes }
    }

    /// Some home of this device, this one too, holds that vault.
    func heldHere(_ vaultBytes: Data) -> Bool { homes.contains { $0.vaultBytes() == vaultBytes } }

    /// The marks of every home's vault.
    var heldMarks: [String] { homes.compactMap(\.mainMark) }

    /// The vaults this device holds in its other homes that `host` is a
    /// device of, by mark (`share_hello`'s `holds_also`).
    func heldAlso(_ host: Data) -> [String] {
        homes.filter { $0.dir != dir && $0.mainRoster()?.roster.id(of: host) != nil }.compactMap(\.mainMark)
    }

    /// `peer` (an identity key) is one of this home's vault's devices, or a
    /// member kept beside it. Needs no key.
    func knows(_ peer: Data) -> Bool {
        if let r = mainRoster(), r.roster.id(of: peer) != nil { return true }
        return keptMembers().contains { Pin.same($0.identity, peer) }
    }
}
