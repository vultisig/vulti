import CryptoKit
import Foundation
import Security

// MARK: - Secrets

protocol SecretStore: Sendable {
    func get(_ account: String) -> Data?
    func set(_ account: String, _ data: Data) throws
    /// Store `data` only if nothing is stored under `account`; throws if
    /// something is, or if the keychain cannot be written (locked device).
    func add(_ account: String, _ data: Data) throws
    func delete(_ account: String)
}

struct StorageError: Error, LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

/// Keychain generic passwords: this-device-only, never synchronised.
///
/// The data-protection keychain needs a signed app with an application
/// identifier; an ad-hoc-signed Mac build gets errSecMissingEntitlement
/// (-34018). In that case (macOS only) items go to the login keychain, which
/// ignores the accessibility class. `usedLegacyKeychain` records that.
final class KeychainStore: SecretStore, @unchecked Sendable {
    let service: String
    /// Keychain access group (iOS: shared with the AutoFill extension).
    /// nil = the app's default group.
    let accessGroup: String?
    private(set) var usedLegacyKeychain = false

    init(service: String, accessGroup: String? = nil) {
        self.service = service
        self.accessGroup = accessGroup
    }

    private func base(_ account: String, dataProtection: Bool) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrSynchronizable as String: kCFBooleanFalse!,
        ]
        if let accessGroup, dataProtection { q[kSecAttrAccessGroup as String] = accessGroup }
        #if os(macOS)
        if dataProtection { q[kSecUseDataProtectionKeychain as String] = true }
        #endif
        return q
    }

    private var modes: [Bool] {
        #if os(macOS)
        return [true, false]
        #else
        return [true]
        #endif
    }

    func get(_ account: String) -> Data? {
        for dp in modes {
            var q = base(account, dataProtection: dp)
            q[kSecReturnData as String] = true
            q[kSecMatchLimit as String] = kSecMatchLimitOne
            var out: CFTypeRef?
            if SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data { return d }
        }
        return nil
    }

    func set(_ account: String, _ data: Data) throws {
        delete(account)
        var last: OSStatus = errSecSuccess
        for dp in modes {
            var q = base(account, dataProtection: dp)
            q[kSecValueData as String] = data
            q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            last = SecItemAdd(q as CFDictionary, nil)
            if last == errSecSuccess {
                if !dp { usedLegacyKeychain = true; Log.net("keychain: using login keychain for \(account)") }
                return
            }
            if last != errSecMissingEntitlement { break }
        }
        throw StorageError(message: "Keychain write failed (\(last))")
    }

    func add(_ account: String, _ data: Data) throws {
        var last: OSStatus = errSecSuccess
        for dp in modes {
            var q = base(account, dataProtection: dp)
            q[kSecValueData as String] = data
            q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            last = SecItemAdd(q as CFDictionary, nil)
            if last == errSecSuccess {
                if !dp { usedLegacyKeychain = true; Log.net("keychain: using login keychain for \(account)") }
                return
            }
            if last != errSecMissingEntitlement { break }
        }
        throw StorageError(message: "Keychain add failed (\(last))")
    }

    func delete(_ account: String) {
        for dp in modes { SecItemDelete(base(account, dataProtection: dp) as CFDictionary) }
    }
}

final class MemorySecrets: SecretStore, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]
    func get(_ account: String) -> Data? { lock.lock(); defer { lock.unlock() }; return items[account] }
    func set(_ account: String, _ data: Data) throws { lock.lock(); items[account] = data; lock.unlock() }
    func add(_ account: String, _ data: Data) throws {
        lock.lock(); defer { lock.unlock() }
        guard items[account] == nil else { throw StorageError(message: "already stored") }
        items[account] = data
    }
    func delete(_ account: String) { lock.lock(); items[account] = nil; lock.unlock() }
}

// MARK: - Identity key

/// Secure Enclave P-256 signing key, no per-use biometric gate (approval is
/// asked by the app before answering a session), with the software ML-DSA
/// seed kept beside it (docs/PQ-HYBRID.md 4).
final class EnclaveIdentity: IdentityKeyProvider, @unchecked Sendable {
    let key: SecureEnclave.P256.Signing.PrivateKey
    let pq: Data?
    init(_ key: SecureEnclave.P256.Signing.PrivateKey, pq: Data?) { self.key = key; self.pq = pq }
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    func sign(message: Data) throws -> Data {
        do { return try key.signature(for: message).derRepresentation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }
    func pqSeed() throws -> Data {
        guard let pq else { throw VultiError.DeviceKey(reason: "no ML-DSA key") }
        return pq
    }
}

/// Software P-256 key. Used by the tests, and as a visible fallback when the
/// Secure Enclave is unavailable. A fresh one gets its own ML-DSA seed.
final class SoftwareIdentity: IdentityKeyProvider, @unchecked Sendable {
    let key: P256.Signing.PrivateKey
    let pq: Data?
    init(_ key: P256.Signing.PrivateKey = P256.Signing.PrivateKey(), pq: Data? = newPqIdentitySeed()) {
        self.key = key
        self.pq = pq
    }
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    func sign(message: Data) throws -> Data {
        do { return try key.signature(for: message).derRepresentation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }
    func pqSeed() throws -> Data {
        guard let pq else { throw VultiError.DeviceKey(reason: "no ML-DSA key") }
        return pq
    }
}

enum IdentityLoader {
    static let enclaveAccount = "identity.enclave"
    static let softwareAccount = "identity.software"
    /// The ML-DSA seed (32 bytes) of the identity, a software key under the
    /// same keychain policy as the P-256 key (docs/PQ-HYBRID.md 4).
    static let pqAccount = "identity.pq"

    /// The identity as stored, never made or changed: the AutoFill code
    /// sheet, from the copy the app keeps in the shared keychain (`share`).
    /// Nil without a whole identity (key and ML-DSA seed).
    static func load(_ secrets: SecretStore) -> IdentityKeyProvider? {
        guard let pq = secrets.get(pqAccount), pq.count == 32 else { return nil }
        if let blob = secrets.get(enclaveAccount),
           let key = try? SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: blob) {
            return EnclaveIdentity(key, pq: pq)
        }
        if let raw = secrets.get(softwareAccount),
           let key = try? P256.Signing.PrivateKey(rawRepresentation: raw) {
            return SoftwareIdentity(key, pq: pq)
        }
        return nil
    }

    /// iPhone: a copy of the identity in the keychain the extensions share,
    /// so the AutoFill code sheet can send a code piece to the vault's other
    /// devices itself while the app is asleep (`ExtensionPiece`). A Secure
    /// Enclave key's blob works only on this device. Kept the same as the
    /// app's at each launch; gone when the app's is.
    static func share(_ from: SecretStore, to: SecretStore) {
        for a in [enclaveAccount, softwareAccount, pqAccount] {
            let v = from.get(a)
            guard v != to.get(a) else { continue }
            if let v { try? to.set(a, v) } else { to.delete(a) }
        }
    }

    static func loadOrCreate(_ secrets: SecretStore) -> (IdentityKeyProvider, KeyStorage) {
        if let blob = secrets.get(enclaveAccount),
           let key = try? SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: blob) {
            return (EnclaveIdentity(key, pq: pqSeed(secrets)), .secureEnclave)
        }
        if let raw = secrets.get(softwareAccount),
           let key = try? P256.Signing.PrivateKey(rawRepresentation: raw) {
            return (SoftwareIdentity(key, pq: pqSeed(secrets)), .software)
        }
        if SecureEnclave.isAvailable {
            do {
                guard let ac = SecAccessControlCreateWithFlags(
                    nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, .privateKeyUsage, nil) else {
                    throw StorageError(message: "access control")
                }
                let key = try SecureEnclave.P256.Signing.PrivateKey(accessControl: ac)
                // Prove it signs before relying on it.
                _ = try key.signature(for: Data("vulti".utf8))
                let pq = newSeed(secrets)
                try secrets.set(enclaveAccount, key.dataRepresentation)
                Log.net("identity: Secure Enclave key created")
                return (EnclaveIdentity(key, pq: pq), .secureEnclave)
            } catch {
                Log.net("identity: Secure Enclave unavailable (\(error)); using software key")
            }
        } else {
            Log.net("identity: no Secure Enclave; using software key")
        }
        let key = P256.Signing.PrivateKey()
        let pq = newSeed(secrets)
        try? secrets.set(softwareAccount, key.rawRepresentation)
        return (SoftwareIdentity(key, pq: pq), .software)
    }

    /// The ML-DSA seed of an existing identity, made now only where none is
    /// stored: a read that fails (a locked device) must never replace a
    /// seed peers have pinned. Nil if the keychain cannot be read or written
    /// now; every handshake then fails (`pqSeed()` throws) until the next
    /// launch.
    static func pqSeed(_ secrets: SecretStore) -> Data? {
        if let seed = secrets.get(pqAccount), seed.count == 32 { return seed }
        let seed = newPqIdentitySeed()
        do { try secrets.add(pqAccount, seed) } catch {
            Log.net("identity: ML-DSA seed not added (\(error))")
            return secrets.get(pqAccount).flatMap { $0.count == 32 ? $0 : nil }
        }
        Log.net("identity: ML-DSA seed created")
        return seed
    }

    /// A new identity's seed: no pin can name the new key, so any seed left
    /// behind by an earlier identity is replaced.
    static func newSeed(_ secrets: SecretStore) -> Data? {
        let seed = newPqIdentitySeed()
        do { try secrets.set(pqAccount, seed) } catch {
            Log.net("identity: ML-DSA seed not stored (\(error))")
            return nil
        }
        return seed
    }
}

// MARK: - Vault state

/// A device identity as it is pinned (docs/PQ-HYBRID.md 4): the P-256 key
/// (X9.63, 65 bytes), then the ML-DSA-65 key (1952 bytes). The P-256 half
/// names the device.
enum Pin {
    /// Length of the P-256 half, which names the device.
    static let ecLength = 65
    /// Length of a whole identity, both halves.
    static let fullLength = 65 + 1952

    /// A stored identity this build accepts: both halves.
    static func valid(_ identity: Data) -> Bool { identity.count == fullLength }

    /// No two of `identities` name the same device.
    static func distinct<S: Collection>(_ identities: S) -> Bool where S.Element == Data {
        Set(identities.map { Data($0.prefix(ecLength)) }).count == identities.count
    }

    /// The same device: the P-256 halves match. Use this, not `==`, to
    /// compare a pin with a peer's identity or another pin.
    static func same(_ a: Data?, _ b: Data?) -> Bool {
        guard let a, let b, a.count >= ecLength, b.count >= ecLength else { return false }
        return a.prefix(ecLength) == b.prefix(ecLength)
    }
}

extension Dictionary where Key == UInt8, Value == Data {
    /// A roster's device id for `identity`, if it is one of the vault's devices.
    func id(of identity: Data?) -> UInt8? { first { Pin.same($0.value, identity) }?.key }

    /// Whether `identity` is one of the roster's devices.
    func holds(_ identity: Data?) -> Bool { id(of: identity) != nil }

    /// The same ids, each the same device.
    func sameDevices(_ other: [UInt8: Data]) -> Bool {
        Set(keys) == Set(other.keys) && allSatisfy { Pin.same($0.value, other[$0.key]) }
    }
}

/// Names the other devices sent (`unlock_request` / `partial`), by id.
/// Kept inside the vault's slot.
final class NameBook: @unchecked Sendable {
    private let lock = NSLock()
    private var names: [UInt8: String]
    init(_ names: [UInt8: String] = [:]) { self.names = names }
    var all: [UInt8: String] { lock.withLock { names } }
    subscript(id: UInt8) -> String? { lock.withLock { names[id] } }
    /// True if the name is new or different.
    func set(_ name: String, for id: UInt8) -> Bool {
        lock.withLock {
            if names[id] == name { return false }
            names[id] = name
            return true
        }
    }
}

/// Two-device vaults (docs/SPEC.md 6.21): "the emergency key is not
/// checked yet", with the epoch of the share it was set at. Shared by every
/// copy of a `StoredVault`, like `NameBook`, so the open vault's own saves
/// keep what a check decided. Kept in the vault's slot; never in the decoy.
final class KeyCheckFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var _epoch: UInt32?
    init(_ epoch: UInt32? = nil) { _epoch = epoch }
    var epoch: UInt32? {
        get { lock.withLock { _epoch } }
        set { lock.withLock { _epoch = newValue } }
    }
}

/// One-device vaults (docs/SPEC.md 6.27, "Reminders"): when the last
/// backup was saved, and what the vault held then (its newest change and
/// its number of entries), to tell whether it changed since. Shared by
/// every copy of a `StoredVault`, like `KeyCheckFlag`. Kept in the slot.
final class BackupMark: @unchecked Sendable {
    struct Mark: Equatable { var at: UInt64; var newest: UInt64; var count: Int }
    private let lock = NSLock()
    private var _mark: Mark?
    init(_ mark: Mark? = nil) { _mark = mark }
    var mark: Mark? {
        get { lock.withLock { _mark } }
        set { lock.withLock { _mark = newValue } }
    }

    static let remindAfter: UInt64 = 7 * 24 * 3600

    /// What `entries` stands at: its newest change and its size.
    static func state(_ entries: [Entry]) -> (newest: UInt64, count: Int) {
        (entries.map(\.updatedAt).max() ?? 0, entries.count)
    }

    /// The list asks for a backup: the vault changed since the last one
    /// and that is more than 7 days old, or there is none and the vault
    /// holds something.
    func due(_ entries: [Entry], now: UInt64) -> Bool {
        let s = Self.state(entries)
        guard let m = mark else { return !entries.isEmpty }
        return (s.newest, s.count) != (m.newest, m.count) && now >= m.at + Self.remindAfter
    }

    static func parse(_ j: Any?) -> Mark? {
        guard let j = j as? [String: Any], let at = (j["at"] as? NSNumber)?.uint64Value,
              let newest = (j["newest"] as? NSNumber)?.uint64Value, let count = (j["count"] as? NSNumber)?.intValue
        else { return nil }
        return Mark(at: at, newest: newest, count: count)
    }

    func json() -> [String: Any]? {
        mark.map { ["at": Int($0.at), "newest": Int($0.newest), "count": $0.count] }
    }
}

/// The key share a key change (Export emergency key, Add device) replaced,
/// kept until every device in `pending` is known to hold the new one: a run
/// cut short can leave this device a key change ahead of them, and it then
/// unlocks with them from this share (`Unlock.swift`). One only: a new key
/// change replaces it. Shared by every copy of a `StoredVault`, like
/// `KeyCheckFlag`, so a copy saved later neither brings it back nor drops it.
/// Kept in the vault's slot and its decoy vault's (which holds the same share).
final class PrevShare: @unchecked Sendable {
    struct Kept: @unchecked Sendable {
        var share: KeyShare
        /// The devices not yet known to hold the share that replaced it.
        var pending: Set<UInt8>
    }
    private let lock = NSLock()
    private var _kept: Kept?
    init(_ kept: Kept? = nil) { _kept = kept }
    var kept: Kept? {
        get { lock.withLock { _kept } }
        set { lock.withLock { _kept = newValue } }
    }

    /// `ids` hold the new share (nil: every device does). With none left
    /// pending the share goes. True if anything changed.
    func confirm(_ ids: Set<UInt8>?) -> Bool {
        lock.withLock {
            guard var k = _kept else { return false }
            guard let ids else { _kept = nil; return true }
            guard !k.pending.isDisjoint(with: ids) else { return false }
            k.pending.subtract(ids)
            _kept = k.pending.isEmpty ? nil : k
            return true
        }
    }

    /// The slot's `prev`. One that does not read is no previous share.
    static func parse(_ j: Any?) -> Kept? {
        guard let j = j as? JSON, let bytes = try? j.bytes("share"),
              let share = try? KeyShare.fromBytes(bytes: bytes), let ids = j["pending"] as? [NSNumber] else { return nil }
        let pending = Set(ids.map(\.uint8Value))
        return pending.isEmpty ? nil : Kept(share: share, pending: pending)
    }

    func json() throws -> [String: Any]? {
        guard let k = kept else { return nil }
        return ["share": Wire.b64(try k.share.toBytes()), "pending": k.pending.sorted().map { Int($0) }]
    }
}

/// Everything a device keeps for one vault. It all lives in the vault's
/// slot (`VaultStore`), found only by the vault's name.
struct StoredVault: @unchecked Sendable {
    /// As `normalizeVaultName` returns it. Not stored anywhere in the clear.
    var name: String
    /// Where this vault is stored on this device; needed to save it again.
    var slot: VaultSlot
    var deviceId: UInt8
    var roster: [UInt8: Data]
    var vault: Vault
    var share: KeyShare
    var log: VaultLog
    var names = NameBook()
    /// The other devices' Tailscale addresses, from unlocks.
    var addrs = AddressBook()
    /// The other devices' tailcat addresses (docs/APP-PROTOCOL.md "Over tailcat").
    var tcs = TailcatBook()
    /// For the real vault: the slot of its decoy vault on this device.
    var decoySlot: VaultSlot?
    /// This is the decoy vault: what opened because the typed name is not
    /// the vault's. Held in memory only; nothing stored says so.
    var isDecoy = false
    /// Two-device vaults: the emergency key made at setup or export has not
    /// been read back yet (`keyNotChecked`).
    var keyCheck = KeyCheckFlag()
    /// One-device vaults (docs/SPEC.md 6.27): the same for the picture key
    /// (id 5); `keyCheck` is the QR code's (id 4).
    var spareCheck = KeyCheckFlag()
    /// One-device vaults: the last backup (docs/SPEC.md 6.27, "Reminders").
    var backup = BackupMark()
    /// The share the last key change replaced, while a device may still be
    /// on it (`PrevShare`).
    var prev = PrevShare()

    /// The flag holds: set at this share's epoch, and not the decoy vault.
    var keyNotChecked: Bool { !isDecoy && keyCheck.epoch == share.epoch() }
    /// One-device vaults: the picture key is not checked yet.
    var spareNotChecked: Bool { !isDecoy && spareCheck.epoch == share.epoch() }
    /// A one-device vault (docs/SPEC.md 6.27): this device, a code and a key.
    var isOneDevice: Bool { share.isOneDevice() }
    /// The ids of the vault's devices (docs/APP-PROTOCOL.md "Exporting"):
    /// the roster's ids that hold a share, without the emergency key.
    var deviceIds: [UInt8] {
        let members = Set(share.members())
        return roster.keys.filter { members.contains($0) && $0 != emergencyDeviceId() }.sorted()
    }
    /// A two-device vault (docs/SPEC.md 6.21), or one that has two devices
    /// again after a recovery.
    var isTwoDevice: Bool { deviceIds.count == 2 }

    var vaultPublicKey: Data { share.vaultPublicKey() }
    /// Identity keys of the other two devices, for pinning.
    func peers(except me: UInt8) -> [Data] { roster.filter { $0.key != me }.sorted { $0.key < $1.key }.map(\.value) }
}

/// A device's vaults (docs/APP-PROTOCOL.md "Vaults on a device"). Each
/// vault is one encrypted file in `slots/`, named by a tag that only the
/// device key and the vault's name give. Nothing lists the vaults or their
/// names, and decoy files hide how many there are.
///
/// One vault can be the main vault: `main` holds its public material, the
/// quick store (opaque ciphertext) and the inbox of locked saves. The quick
/// device key is in `quickSecrets`.
final class VaultStore: @unchecked Sendable {
    let dir: URL
    let secrets: SecretStore
    let quickSecrets: SecretStore
    /// The main vault's files. iPhone: the App Group container shared with
    /// the AutoFill extension.
    let main: SharedContainer
    var quickURL: URL { main.quickURL }
    /// What someone shared with this device, beside the main vault.
    var member: SharedContainer { main.member }
    /// The encrypted files of every vault on this device, by blob id.
    /// Always in the app's own directory, never the shared container.
    let blobs: BlobStore
    /// The blobs of the files someone shared with this device, apart from
    /// its own (`member/blobs/`, in the app's own directory too).
    var memberBlobs: BlobStore { blobs.member }

    init(dir: URL, secrets: SecretStore, shared: SharedContainer? = nil, quickSecrets: SecretStore? = nil) {
        self.dir = dir
        self.secrets = secrets
        self.blobs = BlobStore(dir: dir.appendingPathComponent("blobs", isDirectory: true))
        self.main = shared ?? SharedContainer(dir: dir)
        self.quickSecrets = quickSecrets ?? secrets
        removeOldDrops()
    }

    /// Drops were tried in December 2026, after 0.1.12, and removed: the files they left go.
    /// The main vault's were kept among the blobs, named in `drops/`.
    private func removeOldDrops() {
        let fm = FileManager.default
        let mine = main.dir.appendingPathComponent("drops", isDirectory: true)
        for name in (try? fm.contentsOfDirectory(atPath: mine.path)) ?? [] where name.hasSuffix(".json") {
            let id = String(name.dropLast(5))
            for ext in ["", ".list", ".part", ".held"] { try? fm.removeItem(at: blobs.dir.appendingPathComponent(id + ext)) }
        }
        for name in (try? fm.contentsOfDirectory(atPath: blobs.dir.path)) ?? [] where name.hasPrefix("drop-") && name.hasSuffix(".tmp") {
            try? fm.removeItem(at: blobs.dir.appendingPathComponent(name))
        }
        try? fm.removeItem(at: mine)
        try? fm.removeItem(at: main.member.dir.appendingPathComponent("drops", isDirectory: true))
    }

    static func appSupport() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("Vulti", isDirectory: true)
    }

    /// The harness only: runs before every save of a vault into its slot
    /// (a save that fails, or one slower than another device waits).
    var beforeSave: ((StoredVault) throws -> Void)?

    private var slotsURL: URL { dir.appendingPathComponent("slots", isDirectory: true) }
    /// One writer in `slots/` at a time: `levelLocked` reads and rewrites
    /// every file, and must not put back a slot that was saved meanwhile.
    private let io = NSLock()
    /// Recent (docs/APP-UI.md "Long lists"): per slot tag, entry id to the
    /// time it was opened. Read with the slot, written with every save of
    /// it and by `saveRecent`; here so that a save from an older copy of
    /// the vault never puts back older ones. Under `io`.
    private var recents: [String: [String: UInt64]] = [:]

    /// Makes every slot file look equally recent. Fillers are written once
    /// and a vault's slot on every change, so times (and file ids, which
    /// count up) would single out the real vault's slot and its decoy
    /// vault's, and say when each was last used. So after any change, and at
    /// every unlock (real or decoy), each file is written again in a random
    /// order, and all get one creation and modification time. The quick
    /// store's times follow, so it does not show which kind of unlock was
    /// the last. What a second copy from another time shows is unchanged
    /// (docs/SPEC.md issue 20).
    func level() { io.withLock { levelLocked() } }

    private func levelLocked() {
        let fm = FileManager.default
        guard let files = try? fm.contentsOfDirectory(at: slotsURL, includingPropertiesForKeys: [.isRegularFileKey])
            .filter({ (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }) else { return }
        for f in files.shuffled() {
            if let d = try? Data(contentsOf: f) { try? d.write(to: f, options: .atomic) }
        }
        let now = Date()
        let same: [FileAttributeKey: Any] = [.creationDate: now, .modificationDate: now]
        for f in files + [slotsURL] { try? fm.setAttributes(same, ofItemAtPath: f.path) }
        // Times only: the quick store and the activity box have their own
        // writers (QuickTier, AutoFill), and a real unlock may rewrite the box.
        // A real unlock empties the uses (logins copied while locked), a
        // decoy unlock never: their times follow too. The same for the copy
        // of the main vault's log (written) and its inbox log (deleted), and
        // the other devices' activity boxes kept beside them.
        for u in [main.quickURL, main.decoyQuickURL, main.activityURL, main.usesURL, main.mainLogURL, main.inboxLogURL, main.peerActivityURL, main.newsNotesURL, main.relayURL]
        where fm.fileExists(atPath: u.path) {
            try? fm.setAttributes(same, ofItemAtPath: u.path)
        }
    }
    private func url(_ slot: VaultSlot) -> URL { slotsURL.appendingPathComponent(slot.tag()) }

    /// Something is stored in `slot` (a vault under that name).
    func holds(_ slot: VaultSlot) -> Bool { FileManager.default.fileExists(atPath: url(slot).path) }

    /// Creates `slots/` with its decoys the first time it is needed.
    private var noVaultURL: URL { dir.appendingPathComponent("no-vault") }

    /// This device is known to hold no vault: it never had one (no slots
    /// yet), or its main vault was deleted here. The locked home then shows
    /// only Scan and Add vault. Not a secret: a device that has a vault
    /// shows Get, and one with none says "No vault on this device" anyway.
    var hasNoVault: Bool {
        let fm = FileManager.default
        return fm.fileExists(atPath: noVaultURL.path) || !fm.fileExists(atPath: slotsURL.path)
    }

    private func markNoVault(_ none: Bool) {
        if none { try? Data().write(to: noVaultURL) } else { try? FileManager.default.removeItem(at: noVaultURL) }
    }

    private func prepare() throws {
        let fm = FileManager.default
        guard !fm.fileExists(atPath: slotsURL.path) else { return }
        // Filled next to its final place and moved in, so a half-made
        // directory (too few decoys) is never used.
        let tmp = dir.appendingPathComponent("slots.\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: tmp, withIntermediateDirectories: true)
        for _ in 0..<Int.random(in: 5...11) { try writeDecoy(in: tmp) }
        do { try fm.moveItem(at: tmp, to: slotsURL) } catch {
            try? fm.removeItem(at: tmp)
            if !fm.fileExists(atPath: slotsURL.path) { throw error }
        }
    }

    private func writeDecoy(in folder: URL) throws {
        let d = decoyVaultSlot()
        try d.blob.write(to: folder.appendingPathComponent(d.tag), options: .atomic)
    }

    /// The slot for a typed vault name. One device-key operation, so `key`
    /// must be covered by a user check.
    func slot(name: String, key: DeviceKeyProvider) throws -> VaultSlot {
        try VaultSlot.derive(key: key, name: name)
    }

    /// The vault stored in `slot`, or nil: no vault with that name here.
    func load(_ slot: VaultSlot, name: String) throws -> StoredVault? {
        guard let blob = try? Data(contentsOf: url(slot)) else { return nil }
        let j = try Wire.parse(try slot.open(blob: blob))
        let share = try KeyShare.fromBytes(bytes: try j.bytes("share"))
        let used = Self.recentOf(j)
        io.withLock { recents[slot.tag()] = used }
        let names = (j["names"] as? [String: String]) ?? [:]
        return StoredVault(
            name: try normalizeVaultName(name: name), slot: slot, deviceId: share.deviceId(),
            roster: try Wire.parseIdMap(j["roster"], field: "roster"),
            vault: try Vault.fromBytes(bytes: try j.bytes("vault")), share: share,
            log: try VaultLog.fromBytes(bytes: try j.bytes("log")),
            names: NameBook(Dictionary(uniqueKeysWithValues: names.compactMap { k, v in UInt8(k).map { ($0, v) } })),
            addrs: AddressBook.parse(j["addrs"]),
            tcs: TailcatBook.parse(j["tcs"], at: j["tcs_at"]),
            keyCheck: KeyCheckFlag((j["key_unchecked"] as? NSNumber).map { $0.uint32Value }),
            spareCheck: KeyCheckFlag((j["spare_unchecked"] as? NSNumber).map { $0.uint32Value }),
            backup: BackupMark(BackupMark.parse(j["backup"])),
            prev: PrevShare(PrevShare.parse(j["prev"])))
    }

    /// What a typed name opens on this device (docs/APP-PROTOCOL.md "The
    /// decoy vault"): the vault with that name, or else the decoy vault,
    /// or nothing on a device with no vault. Always two device-key
    /// operations, so `key` must be covered by a user check.
    func find(name: String, key: DeviceKeyProvider) throws -> Found {
        let slot = try slot(name: name, key: key)
        let decoySlot = try VaultSlot.decoy(key: key)
        if var real = try load(slot, name: name) {
            real.decoySlot = decoySlot
            return Found(slot: slot, decoySlot: decoySlot, vault: real)
        }
        if var decoy = try load(decoySlot, name: name) {
            decoy.isDecoy = true
            return Found(slot: slot, decoySlot: decoySlot, vault: decoy)
        }
        return Found(slot: slot, decoySlot: decoySlot, vault: nil)
    }

    struct Found: @unchecked Sendable {
        /// The (empty or real) slot for the name, and the decoy slot.
        let slot: VaultSlot
        let decoySlot: VaultSlot
        let vault: StoredVault?
    }

    /// The decoy vault of `real` as stored here, if it is `vault`.
    func loadDecoy(of real: StoredVault, vault: Data) throws -> StoredVault? {
        guard let slot = real.decoySlot, var d = try load(slot, name: real.name),
              try d.vault.toBytes() == vault else { return nil }
        d.isDecoy = true
        return d
    }

    /// A new, empty copy of `real`'s decoy vault (same share, roster and
    /// names). Not saved yet.
    func newDecoy(of real: StoredVault, vault: Vault) -> StoredVault? {
        guard let slot = real.decoySlot else { return nil }
        return StoredVault(name: real.name, slot: slot, deviceId: real.deviceId, roster: real.roster, vault: vault,
                           share: real.share, log: VaultLog(), names: real.names, addrs: real.addrs, tcs: real.tcs, isDecoy: true,
                           prev: PrevShare(real.prev.kept))
    }

    /// After setup: the vault, and its decoy vault with an empty log.
    func saveSetup(_ v: StoredVault, decoy: Vault?) throws {
        try save(v)
        if let decoy, let d = newDecoy(of: v, vault: decoy) { try save(d) }
    }

    /// Writes the whole vault into its slot.
    ///
    /// Never an older key share over a newer one: a copy of the vault from
    /// before a key change (an open vault holds one, and saves it with every
    /// edit and sync) keeps the share and roster the slot holds, with its
    /// previous share, its "key not checked" flags and its books of names
    /// and addresses; the rest of the copy (the log) is written as ever.
    /// A key change only counts up, so nothing ever needs the older share
    /// back in the slot.
    func save(_ v: StoredVault) throws {
        try beforeSave?(v)
        try prepare()
        try io.withLock {
            var v = v
            let newer = newerInSlot(than: v)
            if let newer {
                v.share = newer.share
                v.roster = newer.roster
            }
            var j: JSON = [
                "v": 1,
                "share": Wire.b64(try v.share.toBytes()),
                "vault": Wire.b64(try v.vault.toBytes()),
                "log": Wire.b64(try v.log.toBytes()),
                "roster": Wire.idMap(v.roster),
                "names": Dictionary(uniqueKeysWithValues: v.names.all.map { (String($0.key), $0.value) }),
                "addrs": v.addrs.json(),
                "tcs": v.tcs.json(),
            ]
            if let a = v.tcs.jsonAt() { j["tcs_at"] = a }
            if let b = v.backup.json() { j["backup"] = b }
            if let newer {
                // What goes with the share: as the key change wrote it.
                for k in ["names", "addrs", "tcs", "tcs_at", "key_unchecked", "spare_unchecked", "prev"] { j[k] = newer.slot[k] }
            } else {
                // Only at the share's own epoch: a later export or reshare clears it.
                if !v.isDecoy, let e = v.keyCheck.epoch, e == v.share.epoch() { j["key_unchecked"] = Int(e) }
                if !v.isDecoy, let e = v.spareCheck.epoch, e == v.share.epoch() { j["spare_unchecked"] = Int(e) }
                // Only an older share than the slot's own: never beside a copy of itself.
                if let k = v.prev.kept, k.share.epoch() < v.share.epoch(), let p = try v.prev.json() { j["prev"] = p }
            }
            if let used = recents[v.slot.tag()], !used.isEmpty { j["recent"] = used.mapValues { Int($0) } }
            let sealed = try v.slot.seal(plaintext: try Wire.json(j))
            try sealed.write(to: url(v.slot), options: .atomic)
            // Before the levelling: the copy of the log beside the main vault gets the slots' times.
            noteMain(v)
            levelLocked()
        }
        markNoVault(false)
    }

    /// What `v`'s slot holds, if that is this vault at a later key change
    /// than `v`'s share: `v` is a copy from before it. Under `io`.
    private func newerInSlot(than v: StoredVault) -> (share: KeyShare, roster: [UInt8: Data], slot: JSON)? {
        guard let blob = try? Data(contentsOf: url(v.slot)), let j = try? Wire.parse(try v.slot.open(blob: blob)),
              let share = try? KeyShare.fromBytes(bytes: try j.bytes("share")),
              share.epoch() > v.share.epoch(), share.vaultPublicKey() == v.vaultPublicKey,
              let roster = try? Wire.parseIdMap(j["roster"], field: "roster") else { return nil }
        return (share, roster, j)
    }

    /// Recent of `v`'s slot: entry id to when it was opened here.
    func recent(_ v: StoredVault) -> [String: UInt64] { io.withLock { recents[v.slot.tag()] ?? [:] } }

    /// `id` opened now in `v`: kept in memory; written with the vault's next
    /// save or `saveRecent`.
    /// Logins used while locked (`QuickTier.takeUses`: entry id to when)
    /// into `v`'s Recent, each where later than what it has. In memory, as
    /// `noteUsed`.
    func noteUsedAt(_ used: [String: UInt64], in v: StoredVault) -> [String: UInt64] {
        io.withLock {
            var u = recents[v.slot.tag()] ?? [:]
            for (id, at) in used where (u[id] ?? 0) < at { u = EntryList.noting(u, id, at: at) }
            recents[v.slot.tag()] = u
            return u
        }
    }

    func noteUsed(_ id: String, in v: StoredVault, at: UInt64 = VaultOps.now()) -> [String: UInt64] {
        io.withLock {
            let u = EntryList.noting(recents[v.slot.tag()] ?? [:], id, at: at)
            recents[v.slot.tag()] = u
            return u
        }
    }

    /// Writes `v`'s Recent into its slot file as it is on disk (nothing else
    /// changes), when the vault locks.
    func saveRecent(_ v: StoredVault) {
        io.withLock {
            let tag = v.slot.tag()
            guard let used = recents[tag], let blob = try? Data(contentsOf: url(v.slot)),
                  var j = try? Wire.parse(try v.slot.open(blob: blob)) else { return }
            let before = Self.recentOf(j)
            guard before != used else { return }
            j["recent"] = used.mapValues { Int($0) }
            guard let sealed = try? v.slot.seal(plaintext: try Wire.json(j)),
                  (try? sealed.write(to: url(v.slot), options: .atomic)) != nil else { return }
            levelLocked()
        }
    }

    private static func recentOf(_ j: JSON) -> [String: UInt64] {
        guard let r = j["recent"] as? [String: Any] else { return [:] }
        return r.compactMapValues { ($0 as? NSNumber)?.uint64Value }
    }

    /// The main vault's roster, kept beside its files for automatic sync
    /// while locked (docs/APP-PROTOCOL.md "Opening an automatic session"):
    /// written whenever the main vault is saved or becomes the main vault.
    /// And the plain copy of its log, so a locked device sends the other
    /// devices what they lack ("Records while locked").
    func noteMain(_ v: StoredVault) {
        guard !v.isDecoy, isMain(v.vault) else { return }
        do { try main.saveRoster(device: v.deviceId, roster: v.roster, tcs: v.tcs.all, tcsAt: v.tcs.stamps, seen: true) } catch { Log.net("storage: roster: \(error)") }
        do { main.keepLogCopy(try v.log.toBytes()) } catch { Log.net("storage: log copy: \(error)") }
    }

    /// The log changed. The slot is one blob, so this writes all of it.
    func saveLog(_ v: StoredVault) throws { try save(v) }

    func saveName(_ name: String, for id: UInt8, in v: StoredVault) {
        if v.names.set(name, for: id) { try? save(v) }
    }

    /// After an unlock: the name and Tailscale addresses device `id` sent.
    func remember(name: String, addrs: [String], tc: String? = nil, for id: UInt8, in v: StoredVault) {
        let a = v.names.set(name, for: id)
        let b = v.addrs.set(addrs, for: id)
        let c = v.tcs.set(tc, for: id)
        if a || b || c { try? save(v) }
        if c { rememberInDecoy(v) }
    }

    /// Tailcat addresses device(s) sent (`tc`, `tcs`): kept in the vault's
    /// slot, and in its decoy vault's slot, which keeps the same ones.
    func remember(tcs: [UInt8: String], in v: StoredVault) {
        let mine = v.deviceId
        guard v.tcs.merge(tcs.filter { $0.key != mine && v.roster[$0.key] != nil }) else { return }
        try? save(v)
        rememberInDecoy(v)
    }

    /// Device `id`'s own address in automatic sync (`at`: its `tc_at`; 0:
    /// an older app): the current one, whatever is known.
    func remember(tc: String?, at: Int64, for id: UInt8, in v: StoredVault) {
        guard id != v.deviceId, v.roster[id] != nil, v.tcs.set(tc, for: id, at: at) else { return }
        try? save(v)
        rememberInDecoy(v)
    }

    /// The other devices' addresses as a peer knows them (its `tcs` and
    /// `tcs_at` in automatic sync): each replaces the known one only when
    /// newer. This device's own is never kept.
    func hear(tcs: [UInt8: String], at: [UInt8: Int64], in v: StoredVault) {
        let mine = v.deviceId
        guard v.tcs.hear(tcs, at: at, keep: { $0 != mine && v.roster[$0] != nil }) else { return }
        try? save(v)
        rememberInDecoy(v)
    }

    /// At an unlock of the main vault: addresses learned while locked
    /// (kept beside the roster), where they are newer than the slot's.
    func takeLockedTailcats(_ v: StoredVault) {
        guard !v.isDecoy, isMain(v.vault), let r = main.mainRoster(), r.device == v.deviceId,
              r.roster.sameDevices(v.roster), !r.tcs.isEmpty else { return }
        hear(tcs: r.tcs, at: r.tcsAt, in: v)
    }

    private func rememberInDecoy(_ v: StoredVault) {
        guard !v.isDecoy, let slot = v.decoySlot, let decoy = try? load(slot, name: v.name),
              decoy.tcs.copy(from: v.tcs) else { return }
        try? save(decoy)
    }

    /// Delete vault: removes this vault from this device (and the main
    /// vault's files if it is the main vault), with its decoy vault. A filler takes each one's place, so
    /// the number of slots stays the same. The device's keys stay: other
    /// vaults use them. `blobs`: the vault's last `VaultContents.blobs`;
    /// its files go with it.
    func delete(_ v: StoredVault, blobs ids: [String] = []) {
        ids.forEach { blobs.delete($0) }
        // The main vault gone: the device's one vault, so none is left.
        if isMain(v.vault) { clearMain(); markNoVault(true) }
        io.withLock {
            for slot in [v.slot, v.decoySlot].compactMap({ $0 }) where FileManager.default.fileExists(atPath: url(slot).path) {
                try? FileManager.default.removeItem(at: url(slot))
                try? writeDecoy(in: slotsURL)
            }
            levelLocked()
        }
    }

    /// A key change (Add device, Export emergency key): the vault's new key
    /// share and roster, in its slot and its decoy vault's slot (which keeps
    /// a copy of both).
    /// `pending`: the devices not yet known to have saved their new share.
    /// With any, the share replaced here is kept beside the new one (`prev`,
    /// in both slots) until each has confirmed (`confirmed`), so this device
    /// still unlocks with one the run left on the old share. With none the
    /// old share is overwritten and gone from this device, with any earlier
    /// previous share: only one is ever kept.
    /// `keyUnchecked`: a two-device export; the new key is not checked yet
    /// (docs/APP-PROTOCOL.md "Exporting"). Otherwise any flag lapses with
    /// the old epoch.
    func reshared(_ v: StoredVault, share: KeyShare, roster: [UInt8: Data], keyUnchecked: Bool = false,
                  pending: Set<UInt8>) throws {
        guard !v.isDecoy else { return }
        let waiting = pending.subtracting([v.deviceId])
        let kept = waiting.isEmpty || share.epoch() <= v.share.epoch() ? nil : PrevShare.Kept(share: v.share, pending: waiting)
        // The replaced device's name goes with its key.
        let names = NameBook(v.names.all.filter { Pin.same(roster[$0.key], v.roster[$0.key]) })
        let addrs = AddressBook(v.addrs.all.filter { Pin.same(roster[$0.key], v.roster[$0.key]) })
        let tcs = v.tcs.filtered { Pin.same(roster[$0], v.roster[$0]) }
        var real = v
        real.share = share
        real.roster = roster
        real.names = names
        real.addrs = addrs
        real.tcs = tcs
        real.keyCheck = KeyCheckFlag(keyUnchecked ? share.epoch() : nil)
        real.spareCheck = KeyCheckFlag()
        // Every copy of `v` follows (the box is shared).
        real.prev.kept = kept
        try save(real)
        if let slot = v.decoySlot, var decoy = try? load(slot, name: v.name) {
            decoy.isDecoy = true
            decoy.prev.kept = kept
            decoy.share = share
            decoy.roster = roster
            decoy.names = names
            decoy.addrs = addrs
            decoy.tcs = tcs
            try save(decoy)
        }
    }

    /// Devices `ids` (nil: every device) hold the share of `epoch`: they
    /// saved it in the key change that made it, or just unlocked with this
    /// device at it. They leave the previous share's `pending`; with none
    /// left it is deleted, in the vault's slot and its decoy vault's.
    /// Nothing happens unless the slot's own share is of `epoch`. `v` may
    /// be the copy from before the key change (its slot is read again); in
    /// the decoy vault only the decoy's slot can be found.
    func confirmed(_ ids: Set<UInt8>?, epoch: UInt32, in v: StoredVault) {
        guard v.prev.kept != nil || v.share.epoch() != epoch else { return }
        var target = v
        if v.share.epoch() != epoch {
            guard let fresh = try? load(v.slot, name: v.name) else { return }
            target = fresh
            target.decoySlot = v.decoySlot
            target.isDecoy = v.isDecoy
        }
        guard target.share.epoch() == epoch else { return }
        let changed = target.prev.confirm(ids)
        // Copies of `v` still in memory follow.
        if target.prev !== v.prev { v.prev.kept = target.prev.kept }
        if changed { do { try save(target) } catch { Log.net("storage: previous share: \(error)") } }
        guard !v.isDecoy, let slot = v.decoySlot, var decoy = try? load(slot, name: v.name),
              decoy.share.epoch() == epoch, decoy.prev.confirm(ids) else { return }
        decoy.isDecoy = true
        do { try save(decoy) } catch { Log.net("storage: previous share: \(error)") }
    }

    /// Sets (at the share's epoch) or clears the "key not checked" flag.
    /// `reload`: the vault is not open here (after an export, which locks),
    /// so its slot is read again and only the flag changes; otherwise `v` is
    /// the open vault and is saved as it is. Nothing for the decoy vault.
    /// `spare`: the picture key of a one-device vault (id 5), not the QR code.
    /// A backup of `v` was saved, holding `entries`: the reminder waits for
    /// the next change, and 7 days. The decoy vault keeps its own, the same.
    func setBackedUp(_ v: StoredVault, entries: [Entry], at: UInt64) throws {
        var target = v
        if let fresh = try load(v.slot, name: v.name) {
            target = fresh
            target.decoySlot = v.decoySlot
            target.isDecoy = v.isDecoy
        }
        let s = BackupMark.state(entries)
        let m = BackupMark.Mark(at: at, newest: s.newest, count: s.count)
        v.backup.mark = m
        target.backup.mark = m
        try save(target)
    }

    func setKeyUnchecked(_ v: StoredVault, _ unchecked: Bool, reload: Bool, spare: Bool = false) throws {
        guard !v.isDecoy else { return }
        var target = v
        if reload, let fresh = try load(v.slot, name: v.name) {
            target = fresh
            target.decoySlot = v.decoySlot
        }
        let e: UInt32? = unchecked ? target.share.epoch() : nil
        if spare {
            v.spareCheck.epoch = e
            target.spareCheck.epoch = e
        } else {
            v.keyCheck.epoch = e
            target.keyCheck.epoch = e
        }
        try save(target)
    }

    /// Rename, step 1: the vault is also written into the slot of its new
    /// name. Nothing happens for the decoy vault (every name opens it) or
    /// when the new name is the vault's name.
    func copy(_ v: StoredVault, to newSlot: VaultSlot) throws {
        guard !v.isDecoy, newSlot.tag() != v.slot.tag() else { return }
        var moved = v
        moved.slot = newSlot
        try save(moved)
    }

    /// Rename, step 2: the old name's slot goes. The new slot took its
    /// place, so the number of slots is what it was.
    func dropOld(_ v: StoredVault, movedTo newSlot: VaultSlot) {
        guard !v.isDecoy, newSlot.tag() != v.slot.tag(),
              FileManager.default.fileExists(atPath: url(newSlot).path),
              FileManager.default.fileExists(atPath: url(v.slot).path) else { return }
        io.withLock {
            try? FileManager.default.removeItem(at: url(v.slot))
            levelLocked()
        }
    }

    /// Delete vault, pressed in the decoy vault: the real vault's slot
    /// cannot be found without its name, so every slot goes, with the main
    /// vault's files and all files. The device is left with no vault, as
    /// after any Delete vault.
    func deleteEverything() {
        clearMain()
        main.wipe()
        blobs.all.forEach { blobs.delete($0) }
        try? FileManager.default.removeItem(at: slotsURL)
        try? prepare()
        markNoVault(true)
    }

    // MARK: main vault

    var hasMain: Bool { main.vault() != nil }

    /// The main vault is on this device alone (docs/SPEC.md 6.27): its
    /// Unlock reads a key instead of showing a code. Needs no key.
    var mainIsOneDevice: Bool { main.mainRoster()?.roster.count == 1 }

    /// Saves made while locked that have not joined their vault yet: this
    /// device's own, and the ones for the owner of the shared logins. The
    /// one count of "unsynced" on this device; needs no key.
    func unsyncedCount() -> Int { main.unsyncedCount() + member.unsyncedCount() }
    func unsyncedRefs() -> Set<String> { Set(main.unsyncedRefs() + member.unsyncedRefs()) }

    func isMain(_ vault: Vault) -> Bool {
        guard let mine = try? vault.toBytes() else { return false }
        return main.vaultBytes() == mine
    }

    /// Get and Add now use `vault`. The quick store of the previous main
    /// vault goes; the caller rebuilds it from this one.
    func setMain(_ vault: Vault) throws {
        guard !isMain(vault) else { return }
        try? FileManager.default.removeItem(at: main.quickURL)
        try? FileManager.default.removeItem(at: main.decoyQuickURL)
        main.removeNotes()
        // The roster and packages were the previous main vault's.
        main.clearSyncFiles()
        try main.publish(vault)
        // A vault just set up holds nothing yet: the other devices send it what it lacks.
        main.keepEmptyLogCopy()
    }

    /// `setMain`, and the roster beside it.
    func setMain(_ v: StoredVault) throws {
        try setMain(v.vault)
        noteMain(v)
    }

    func clearMain() {
        try? FileManager.default.removeItem(at: main.quickURL)
        try? FileManager.default.removeItem(at: main.decoyQuickURL)
        try? FileManager.default.removeItem(at: main.vaultURL)
        main.clearSyncFiles()
        try? FileManager.default.removeItem(at: main.activityURL)
        try? FileManager.default.removeItem(at: main.usesURL)
    }
}
