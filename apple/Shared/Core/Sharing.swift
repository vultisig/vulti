// Sharing with other people (docs/APP-PROTOCOL.md "Sharing"): the owner's
// state and packages, and a member device's membership and shared files.
// The `share` session is in ShareSession.swift, the Mac's shared folder in
// SharedFolder.swift.
import CryptoKit
import Foundation

enum ShareOps {
    /// A delivered save (`Vault.sealEntry`) is at most this long.
    static let maxSave = 65536
    /// A member sends at most this many saves in one `share_hello`.
    static let maxSaves = 256

    /// The vault's state; a vault that has never shared has none, which
    /// means nothing shared and nobody to share with.
    static func state(_ c: VaultContents) -> SharedState {
        c.shared ?? SharedState(all: false, ids: [], members: [], createdAt: 0, updatedAt: 0)
    }

    /// The record that stores `state`, which must come from `state(_:)`
    /// with its `base` kept: `sharedEntry` records what differs from it as
    /// changed at `updatedAt`, so that a change made on another of the
    /// owner's devices at the same time is merged, not lost. One that was
    /// never saved is created now.
    static func record(_ state: SharedState) throws -> Entry {
        var s = state
        let now = VaultOps.now()
        if s.createdAt == 0 {
            s.createdAt = now
            s.updatedAt = now
        } else {
            s.updatedAt = max(now, s.updatedAt + 1)
        }
        return try sharedEntry(state: s)
    }

    /// Whether the owner removed this member (`memberRemoved`): only then is
    /// it told so. One not known here may be new, with this device yet to
    /// hear of it.
    static func removed(_ c: VaultContents, member id: String) -> Bool {
        !id.isEmpty && memberRemoved(state: state(c), memberId: id)
    }

    /// What `member` gets (`memberShare`): its own choice if it has one,
    /// else the default. nil: the default.
    static func state(_ c: VaultContents, member: String?) -> SharedState {
        member.map { memberShare(state: state(c), memberId: $0) } ?? state(c)
    }

    /// What `member` gets, or with nil what the default gives: always `sharedLogins`.
    static func logins(_ c: VaultContents, member: String? = nil) -> [Entry] {
        sharedLogins(state: state(c, member: member), entries: c.entries)
    }

    /// The ids of what `member` (nil: the default) is given: its
    /// `sharedLogins` and its shared secret keys, which reach bots as ask
    /// first (`sharedIds`). What the apps mark as shared.
    static func ids(_ c: VaultContents, member: String? = nil) -> Set<String> {
        Set(sharedIds(state: state(c, member: member), entries: c.entries))
    }

    /// The breach check's replies (the app's `HealthModel` keeps them while
    /// unlocked): the health lines a bot on Ask first gets count breaches too.
    nonisolated(unsafe) static var breachRanges: [String: String] = [:]

    /// What member `member`'s package carries (`memberLogins`): every login
    /// whole, but for a bot on Ask first (SPEC.md 6.33), whose logins not
    /// Always available go cut down, with their health lines.
    static func forMember(_ c: VaultContents, member: String) -> MemberLogins {
        memberLogins(state: state(c), entries: c.entries, memberId: member, now: VaultOps.now(), ranges: breachRanges)
    }

    /// What a bot on Ask first is told beyond `digest`: which of its logins
    /// are ask first, and their health lines. Empty for anyone else. A
    /// session with the member sends a new package when this changes too.
    static func askDigest(_ c: VaultContents, member m: SharedMember) -> String {
        guard m.agent, m.ask else { return "" }
        var h = SHA256()
        for a in forMember(c, member: m.id).askFirst {
            var parts = [a.id, a.host, a.username, a.ownerCode ? "1" : "0"]
            if let x = a.health {
                parts += x.why + [String(x.reused), String(x.group), x.weak, String(x.changed)]
            }
            for p in parts { h.update(data: Data(p.utf8)); h.update(data: Data([0])) }
            h.update(data: Data([1]))
        }
        return ":" + Wire.hex(Data(h.finalize()))
    }

    /// What `member` is given now, as its `synced` records it: a member
    /// holding this is up to date. nil: the default's.
    static func digest(_ c: VaultContents, member: String? = nil) -> String {
        sharedDigest(state: state(c, member: member), entries: c.entries)
    }

    /// The blobs of the files `member` is given: the only ones an owner
    /// device may ever give it ("Files for a member"). nil: the default's.
    static func blobs(_ c: VaultContents, member: String? = nil) -> [String] {
        sharedBlobs(state: state(c, member: member), entries: c.entries)
    }

    /// Everything given to anyone: the default and every member's own choice.
    static func anyLogins(_ c: VaultContents) -> [Entry] {
        var seen = Set<String>(), out: [Entry] = []
        for m in [nil] + state(c).members.filter(\.own).map({ Optional($0.id) }) {
            for e in logins(c, member: m) where seen.insert(e.id).inserted { out.append(e) }
        }
        return out
    }

    /// The kinds a whole-kind switch is kept for in `kinds` (`login`'s is `all`).
    static let otherKinds = ["note", "card", "identity", "wifi", "secret", "ssh", "file"]

    /// The switch of `kind` (one of `shareKinds()`).
    static func isOn(_ state: SharedState, kind: String) -> Bool {
        kind == "login" ? state.all : state.kinds.contains(kind)
    }

    /// Switches a whole kind. `ids` is never touched, so the entries chosen
    /// one by one are shared again once the switch goes off.
    static func switched(_ state: SharedState, kind: String, on: Bool) -> SharedState {
        var s = state
        if kind == "login" {
            s.all = on
        } else {
            s.kinds.removeAll { $0 == kind }
            if on { s.kinds.append(kind) }
        }
        return s
    }

    /// Everything: on exactly when every kind's switch is on.
    static func everything(_ state: SharedState) -> Bool {
        state.all && otherKinds.allSatisfy(state.kinds.contains)
    }

    /// Everything on or off. Strings in `kinds` this version does not know stay.
    static func everything(_ state: SharedState, on: Bool) -> SharedState {
        var s = state
        s.all = on
        if on {
            s.kinds += otherKinds.filter { !s.kinds.contains($0) }
        } else {
            s.kinds.removeAll(where: otherKinds.contains)
        }
        return s
    }

    /// The Sharing pane's rows, in the order of `shareKinds()`: each kind
    /// with the vault's entries of it that can be shared (`shareableKinds`,
    /// given the entries whole), A to Z by title, and how many of them
    /// members get now (`sharedLogins`).
    static func rows(_ c: VaultContents, shareable: [String: String]? = nil, shared: Set<String>? = nil) -> [ShareKindRow] {
        let kinds = shareable ?? shareableKinds(entries: c.entries)
        let got = shared ?? ids(c)
        var byKind: [String: [Entry]] = [:]
        for e in c.entries { if let k = kinds[e.id] { byKind[k, default: []].append(e) } }
        return shareKinds().map { k in
            let entries = (byKind[k.kind] ?? []).sorted {
                let order = EntryList.title($0).localizedCaseInsensitiveCompare(EntryList.title($1))
                return order != .orderedSame ? order == .orderedAscending : $0.username < $1.username
            }
            return ShareKindRow(kind: k, entries: entries, shared: entries.filter { got.contains($0.id) }.count)
        }
    }

    /// Marks entry `id` as shared, or unmarks it. Ids are never pruned.
    static func marked(_ state: SharedState, id: String, on: Bool) -> SharedState {
        var s = state
        s.ids.removeAll { $0 == id }
        if on { s.ids.append(id) }
        return s
    }

    /// Adds `m`. A phone with the same identity key, or a Mac account with
    /// the same user id, is replaced.
    static func adding(_ state: SharedState, _ m: SharedMember) -> SharedState {
        var s = state
        s.members.removeAll { old in
            old.kind == m.kind && (m.kind == "mac" ? old.uid == m.uid : Pin.same(old.identity, m.identity))
        }
        s.members.append(m)
        return s
    }

    /// `agent`: it joined with vulti-agent (`share_hello`'s `"agent":true`):
    /// a bot, starting on Ask first (SPEC.md 6.33).
    static func newMember(name: String, kind: String, key: Data, identity: Data, uid: UInt32, agent: Bool = false) -> SharedMember {
        var m = SharedMember(id: VaultOps.newId(), name: name, kind: kind, key: key, identity: identity, uid: uid,
                             addedAt: VaultOps.now())
        if agent { m.agent = true; m.ask = true }
        return m
    }

    /// A bot's Logins: Ask first or Always available.
    static func askFirst(_ state: SharedState, member: String, _ on: Bool) -> SharedState {
        var s = state
        if let i = s.members.firstIndex(where: { $0.id == member && $0.agent }) { s.members[i].ask = on }
        return s
    }

    /// Under Ask first, login `id` Always available for the bot, or not.
    static func alwaysAvailable(_ state: SharedState, member: String, id: String, _ on: Bool) -> SharedState {
        var s = state
        guard let i = s.members.firstIndex(where: { $0.id == member && $0.agent }) else { return s }
        s.members[i].openIds.removeAll { $0 == id }
        if on { s.members[i].openIds.append(id) }
        return s
    }

    /// The vault mark: the first 8 bytes of SHA-256(`Vault.toBytes()`), as
    /// 16 lowercase hex characters. Inbox items start with the same bytes.
    static func mark(_ vaultBytes: Data) -> String { Wire.hex(SharedContainer.inboxMark(vaultBytes)) }

    /// A P256 public key in X9.63 form, as a member's device key must be.
    static func isDeviceKey(_ key: Data) -> Bool {
        (try? P256.KeyAgreement.PublicKey(x963Representation: key)) != nil
    }

    /// The sealed package for `member`.
    static func package(_ c: VaultContents, vault: Vault, roster: [UInt8: Data], member: SharedMember,
                        from: String, seq: UInt64, version: UInt64 = 0, noteKeys: [Data] = []) throws -> Data {
        let given = forMember(c, member: member.id)
        return try sealSharePackage(memberKey: member.key, package: SharePackage(
            vault: try vault.toBytes(), roster: roster, from: from, member: member.id, seq: seq,
            logins: given.logins, version: version, noteKeys: noteKeys, askFirst: given.askFirst))
    }

    /// This device's quick key (public half), set once the app has it: an
    /// owner's packages carry it, so a member's locked saves say what they
    /// are to this device while it is locked.
    nonisolated(unsafe) static var ownNoteKey: Data?

    /// The keys a package carries: this device's and the vault's other devices'.
    static func noteKeys(main: SharedContainer?) -> [Data] {
        var keys = ownNoteKey.map { [$0] } ?? []
        for k in main?.peerKeys() ?? [] where !keys.contains(k) { keys.append(k) }
        return Array(keys.prefix(8))
    }
}

/// One kind in the Sharing pane (docs/APP-UI.md "Settings, Sharing").
struct ShareKindRow: Identifiable {
    let kind: ShareKind
    /// The vault's entries of this kind that can be shared, A to Z.
    let entries: [Entry]
    /// How many of them members get now.
    let shared: Int
    var id: String { kind.kind }
    /// "<n> of <m> shared", or "None yet" with none of the kind.
    var count: String { entries.isEmpty ? tr("None yet") : tr("{0} of {1} shared", shared, entries.count) }
}

enum ShareError: Error, LocalizedError, Equatable {
    /// A device of the vault being shared scanned its own share code.
    case ownVault
    /// The owner chose Don't.
    case denied
    /// The owner no longer shares with this device.
    case removed
    /// Host: a member of another vault scanned (it was sent `share_denied`).
    case otherVault

    var errorDescription: String? {
        switch self {
        case .ownVault: return tr("This is your own vault")
        case .denied: return tr("Not shared")
        case .removed: return tr("No longer shared")
        case .otherVault: return tr("Not shared")
        }
    }
}

/// What a member device keeps about the vault shared with it, beside the
/// main vault's files (never in a slot).
struct Membership: Equatable, Sendable {
    var member: String
    var from: String
    var seq: UInt64
    /// This device's own public key, as given to the owner.
    var key: Data
    /// The owner's devices' identity keys: a phone member reaches only them.
    var roster: [UInt8: Data]
    /// Mac: the owner's account (the package file's owner).
    var owner: UInt32?
    var mark: String
    /// The `version` (the owner's vault log version) of the package it
    /// holds; 0 from an older owner app.
    var version: UInt64 = 0
    /// The owner's devices' tailcat addresses, by device id, as they sent
    /// them (the share code's, and each one's first message): a member dials
    /// them from any network (docs/APP-PROTOCOL.md "A member, while locked").
    var tcs: [UInt8: String] = [:]
    /// When each of `tcs` was first used by its device (`tcs_at`).
    var tcsAt: [UInt8: Int64] = [:]

    /// A package of `version` and `seq` holds newer content than this one:
    /// version first, then seq.
    func isOlder(than version: UInt64, _ seq: UInt64) -> Bool {
        version > self.version || (version == self.version && seq > self.seq)
    }

    func json() throws -> Data {
        var j: JSON = ["v": 1, "member": member, "from": from, "seq": seq, "key": Wire.b64(key),
                       "roster": Wire.idMap(roster), "mark": mark]
        if let owner { j["owner"] = owner }
        if version > 0 { j["version"] = version }
        for (k, v) in Tailcat.fields(tcs, at: tcsAt) { j[k] = v }
        return try Wire.json(j)
    }

    static func parse(_ data: Data) -> Membership? {
        guard let j = try? Wire.parse(data), (j["v"] as? NSNumber)?.intValue == 1,
              let member = j["member"] as? String, let from = j["from"] as? String,
              let seq = (j["seq"] as? NSNumber)?.uint64Value, let key = try? j.bytes("key"),
              let roster = try? Wire.parseIdMap(j["roster"], field: "roster"), let mark = j["mark"] as? String
        else { return nil }
        return Membership(member: member, from: from, seq: seq, key: key, roster: roster,
                          owner: (j["owner"] as? NSNumber)?.uint32Value, mark: mark,
                          version: (j["version"] as? NSNumber)?.uint64Value ?? 0,
                          tcs: Tailcat.addresses(j["tcs"]).filter { roster[$0.key] != nil },
                          tcsAt: Tailcat.stamps(j["tcs_at"]))
    }
}

extension SharedContainer {
    var membershipURL: URL { dir.appendingPathComponent("membership.json") }
    /// The last package taken, still sealed to this device's key: what the
    /// unlocked vault opens to list the shared sites.
    var packageURL: URL { dir.appendingPathComponent("package.bin") }

    func package() -> Data? { try? Data(contentsOf: packageURL) }

    /// This device is a member exactly when it has a membership.
    func membership() -> Membership? { (try? Data(contentsOf: membershipURL)).flatMap(Membership.parse) }

    func saveMembership(_ m: Membership) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try m.json().write(to: membershipURL, options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    /// An owner device's tailcat address, as it sent it to this member
    /// (automatic sync, or the share code). Only for a device in the roster.
    func rememberMemberTc(_ tc: String?, at: Int64 = 0, identity: Data) {
        guard var m = membership(), let id = m.roster.id(of: identity) else { return }
        let book = TailcatBook(m.tcs, at: m.tcsAt)
        guard book.set(tc, for: id, at: at) else { return }
        m.tcs = book.all
        m.tcsAt = book.stamps
        do { try saveMembership(m) } catch { Log.net("share: tcs: \(error)") }
    }

    /// Owner devices' tailcat addresses as another owner device sent them
    /// (its `tcs` and `tcs_at`), so this member dials each from any
    /// network: one replaces a known address only when newer.
    func learnMemberTcs(_ tcs: [UInt8: String], at: [UInt8: Int64] = [:]) {
        guard var m = membership() else { return }
        let book = TailcatBook(m.tcs, at: m.tcsAt)
        let roster = m.roster
        guard book.hear(tcs, at: at, keep: { roster[$0] != nil }) else { return }
        m.tcs = book.all
        m.tcsAt = book.stamps
        do { try saveMembership(m) } catch { Log.net("share: tcs: \(error)") }
    }

    /// The locked saves queued for the published vault, oldest first, each
    /// without its 8-byte vault prefix: what a member delivers.
    func queuedSaves(limit: Int = ShareOps.maxSaves) -> [(url: URL, save: Data)] {
        inboxItems(limit: limit).map { ($0.url, Data($0.item.dropFirst(8))) }
    }

    /// Written when a package was accepted where the shared files' blobs
    /// cannot be reached (the AutoFill extension): the blob ids that package
    /// names, for the app to drop the others (`MemberOps.prune`).
    var keepBlobsURL: URL { dir.appendingPathComponent("blobs.keep") }

    /// Leaving: the membership, the published vault, the quick store, the
    /// shared files (`blobs`: this device's `member/blobs/`) and the inbox
    /// go. The device is back to having no vault of theirs; its own vault
    /// and its own blob store are untouched.
    func leave(blobs: BlobStore?) {
        wipe()
        try? FileManager.default.removeItem(at: membershipURL)
        try? FileManager.default.removeItem(at: packageURL)
        try? FileManager.default.removeItem(at: pendingURL)
        try? FileManager.default.removeItem(at: updatedURL)
        try? FileManager.default.removeItem(at: keepBlobsURL)
        blobs?.keepOnly([])
    }
}

/// A member device taking a package (docs/APP-PROTOCOL.md "The package").
enum MemberOps {
    struct Accepted: @unchecked Sendable {
        let entries: [Entry]
        let membership: Membership
        let vault: Vault
        /// The package as it came, kept to list the shared sites later.
        let sealed: Data
        /// The owner's devices' quick keys: each locked save gets a note sealed to them.
        var noteKeys: [Data] = []
    }

    /// Step 1: nil when the device keeps what it has (a package for
    /// another member id, or not newer than the stored one).
    static func check(_ p: SharePackage, sealed: Data, current: Membership?, ownKey: Data,
                      owner: UInt32?) throws -> Accepted? {
        if let current {
            guard p.member == current.member, current.isOlder(than: p.version, p.seq) else { return nil }
        }
        let vault = try Vault.fromBytes(bytes: p.vault)
        // The addresses already learned stay, for owner devices whose key did not change.
        let tcs = (current?.tcs ?? [:]).filter { Pin.same(current?.roster[$0.key], p.roster[$0.key]) }
        let m = Membership(member: p.member, from: p.from, seq: p.seq, key: ownKey, roster: p.roster,
                           owner: owner ?? current?.owner, mark: ShareOps.mark(p.vault), version: p.version, tcs: tcs,
                           tcsAt: (current?.tcsAt ?? [:]).filter { tcs[$0.key] != nil })
        return Accepted(entries: p.logins, membership: m, vault: vault, sealed: sealed, noteKeys: p.noteKeys)
    }

    /// Step 3, after the quick store was rebuilt from `entries` under the
    /// same approval: publish the vault (Add seals with it), keep the
    /// package and store the membership, all in the `member` folder. Then
    /// every blob in `member/blobs/` (`blobs`) that no file in the package
    /// names goes ("Files for a member"); where that folder cannot be
    /// reached (nil: the AutoFill extension, which has only the shared
    /// container), the ids to keep are left for the app (`prune`).
    static func commit(_ a: Accepted, member: SharedContainer, blobs: BlobStore?) throws {
        try member.publish(a.vault)
        try a.sealed.write(to: member.packageURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        try member.saveMembership(a.membership)
        // The owner's devices, as the member's peers: its locked saves seal their note to each.
        member.setPeerKeys(a.noteKeys)
        let named = Set(a.entries.compactMap { $0.file?.blob })
        if let blobs {
            blobs.keepOnly(named)
            try? FileManager.default.removeItem(at: member.keepBlobsURL)
        } else if let keep = try? JSONSerialization.data(withJSONObject: named.sorted()) {
            try? keep.write(to: member.keepBlobsURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        }
    }

    /// The app, for a package the AutoFill extension accepted: the blobs
    /// that package does not name go now.
    static func prune(member: SharedContainer, blobs: BlobStore) {
        guard let data = try? Data(contentsOf: member.keepBlobsURL) else { return }
        if let keep = (try? JSONSerialization.jsonObject(with: data)) as? [String] { blobs.keepOnly(Set(keep)) }
        try? FileManager.default.removeItem(at: member.keepBlobsURL)
    }

    /// The whole of it, for a quick tier the caller holds.
    static func accept(_ a: Accepted, member: SharedContainer, quick: QuickTier, grant: AuthGrant,
                       blobs: BlobStore?) async throws {
        try await quick.rebuildShared(entries: a.entries, grant: grant)
        try commit(a, member: member, blobs: blobs)
    }

    /// What is in the last package taken, for the unlocked vault's "with
    /// me" list: names only. One per site, then the shared notes by title,
    /// then the cards, IDs, Wi-Fi networks and SSH keys by title, then the
    /// files by label. Opening it is one key operation.
    static func sites(member: SharedContainer, key: DeviceKeyProvider) throws -> [String]? {
        guard let m = member.membership(), let sealed = member.package() else { return nil }
        let p = try openSharePackage(key: key, ownKey: m.key, sealed: sealed)
        let live = p.logins.filter { !$0.deleted }
        let hosts = live.filter { $0.file == nil && $0.item == nil && !$0.host.isEmpty }
            .map { (try? normalizeHost(host: $0.host)) ?? $0.host.lowercased() }
        func items(_ kind: String) -> [String] {
            live.compactMap { e in e.item.flatMap { $0.kind == kind ? Items.title($0) : nil } }.sorted(by: byName)
        }
        let others = ["card", "identity", "wifi", "ssh"].flatMap(items)
        let files = live.compactMap { $0.file?.label }.sorted(by: byName)
        return Array(Set(hosts)).sorted() + items("note") + others + files
    }

    private static func byName(_ a: String, _ b: String) -> Bool {
        a.localizedCaseInsensitiveCompare(b) == .orderedAscending
    }
}

/// A member opening a file someone shared with it (docs/APP-PROTOCOL.md
/// "Files for a member"). A phone holds the blob in `member/blobs/`; an
/// account on the owner's computer reads it in place in the shared folder.
struct MemberFiles: Sendable {
    let member: SharedContainer
    /// This device's `member/blobs/`.
    let blobs: BlobStore
    /// Mac: the shared folder, for an account the owner's account shares with.
    var folder: SharedFolder? = nil

    /// The blob is here, as far as can be told without reading it.
    func has(_ ref: FileRef) -> Bool {
        if let m = member.membership(), let owner = m.owner, let folder {
            return folder.hasBlob(ref.blob, mark: m.mark, owner: owner)
        }
        return blobs.has(ref.blob)
    }

    /// The file, decrypted. `FileError.notHere` with no copy of its blob,
    /// or one that is not the blob the file names.
    func open(_ ref: FileRef) throws -> Data {
        MemberOps.prune(member: member, blobs: blobs)
        let blob: Data?
        if let m = member.membership(), let owner = m.owner, let folder {
            blob = folder.blob(ref.blob, mark: m.mark, owner: owner)
        } else {
            blob = blobs.read(ref.blob)
        }
        guard let blob, let data = try? openFile(file: ref, blob: blob) else { throw FileError.notHere }
        return data
    }
}
