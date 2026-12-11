// Sharing chosen logins with other people (docs/APP-PROTOCOL.md "Sharing"):
// the owner's state and packages, and a member device's membership.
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

    /// What members get: always `sharedLogins`.
    static func logins(_ c: VaultContents) -> [Entry] { sharedLogins(state: state(c), entries: c.entries) }

    /// What is shared now, as a member's `synced` records it: a member
    /// holding this is up to date.
    static func digest(_ c: VaultContents) -> String { sharedDigest(state: state(c), entries: c.entries) }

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

    static func newMember(name: String, kind: String, key: Data, identity: Data, uid: UInt32) -> SharedMember {
        SharedMember(id: VaultOps.newId(), name: name, kind: kind, key: key, identity: identity, uid: uid,
                     addedAt: VaultOps.now())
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
        try sealSharePackage(memberKey: member.key, package: SharePackage(
            vault: try vault.toBytes(), roster: roster, from: from, member: member.id, seq: seq,
            logins: logins(c), version: version, noteKeys: noteKeys))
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
        case .ownVault: return "This is your own vault"
        case .denied: return "Not shared"
        case .removed: return "No longer shared"
        case .otherVault: return "Not shared"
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

    /// Leaving: the membership, the published vault, the quick store and
    /// the inbox go. The device is back to having no vault.
    func leave() {
        wipe()
        try? FileManager.default.removeItem(at: membershipURL)
        try? FileManager.default.removeItem(at: packageURL)
        try? FileManager.default.removeItem(at: pendingURL)
        try? FileManager.default.removeItem(at: updatedURL)
        // And the files dropped between this device and the owner.
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("drops", isDirectory: true))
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
    /// package and store the membership, all in the `member` folder.
    static func commit(_ a: Accepted, member: SharedContainer) throws {
        try member.publish(a.vault)
        try a.sealed.write(to: member.packageURL, options: [.atomic, .completeFileProtectionUnlessOpen])
        try member.saveMembership(a.membership)
        // The owner's devices, as the member's peers: its locked saves seal their note to each.
        member.setPeerKeys(a.noteKeys)
    }

    /// The whole of it, for a quick tier the caller holds.
    static func accept(_ a: Accepted, member: SharedContainer, quick: QuickTier, grant: AuthGrant) async throws {
        try await quick.rebuildShared(entries: a.entries, grant: grant)
        try commit(a, member: member)
    }

    /// The sites in the last package taken, for the unlocked vault's "with
    /// me" list: names only, one per site, then the shared notes by title.
    /// Opening it is one key operation.
    static func sites(member: SharedContainer, key: DeviceKeyProvider) throws -> [String]? {
        guard let m = member.membership(), let sealed = member.package() else { return nil }
        let p = try openSharePackage(key: key, ownKey: m.key, sealed: sealed)
        let hosts = p.logins.filter { !$0.deleted && $0.file == nil && !$0.host.isEmpty }
            .map { (try? normalizeHost(host: $0.host)) ?? $0.host.lowercased() }
        let notes = p.logins.compactMap { e in e.item.flatMap { !e.deleted && $0.kind == "note" ? Items.title($0) : nil } }
        return Array(Set(hosts)).sorted() + notes.sorted()
    }
}
