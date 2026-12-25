// The keychain, this device's identity key, and how a device's identity is
// pinned. On its own so the watch app can have it without the vault's
// storage (Storage.swift).
import CryptoKit
import Foundation
import Security

// MARK: - Secrets

/// A keychain read that tells "not there" from "could not be read".
enum SecretRead {
    case found(Data)
    /// The store answered: nothing under this account.
    case missing
    /// The store could not answer (a locked device: errSecInteractionNotAllowed).
    case unavailable(OSStatus)
}

protocol SecretStore: Sendable {
    func get(_ account: String) -> Data?
    /// As `get`, telling a missing item from a read that failed.
    func read(_ account: String) -> SecretRead
    /// When the item was stored, if known.
    func createdAt(_ account: String) -> Date?
    func set(_ account: String, _ data: Data) throws
    /// Store `data` only if nothing is stored under `account`; throws if
    /// something is, or if the keychain cannot be written (locked device).
    func add(_ account: String, _ data: Data) throws
    func delete(_ account: String)
}

extension SecretStore {
    func read(_ account: String) -> SecretRead { get(account).map { .found($0) } ?? .missing }
    func createdAt(_ account: String) -> Date? { nil }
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
        if case .found(let d) = read(account) { return d }
        return nil
    }

    func read(_ account: String) -> SecretRead {
        var failed: OSStatus?
        for dp in modes {
            var q = base(account, dataProtection: dp)
            q[kSecReturnData as String] = true
            q[kSecMatchLimit as String] = kSecMatchLimitOne
            var out: CFTypeRef?
            let status = SecItemCopyMatching(q as CFDictionary, &out)
            if status == errSecSuccess, let d = out as? Data { return .found(d) }
            // Not found, or (Mac) a keychain this build cannot use: the
            // next mode may have it. Anything else is a read that failed.
            if status != errSecItemNotFound && status != errSecMissingEntitlement && failed == nil { failed = status }
        }
        return failed.map { .unavailable($0) } ?? .missing
    }

    func createdAt(_ account: String) -> Date? {
        for dp in modes {
            var q = base(account, dataProtection: dp)
            q[kSecReturnAttributes as String] = true
            q[kSecMatchLimit as String] = kSecMatchLimitOne
            var out: CFTypeRef?
            if SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess,
               let attrs = out as? [String: Any], let d = attrs[kSecAttrCreationDate as String] as? Date { return d }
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

enum KeyStorage: String, Sendable {
    case secureEnclave = "Secure Enclave" // shown
    case software = "Software" // shown
}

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

/// What the identity loader found (`IdentityLoader.loadOrCreate`).
enum IdentityLoad {
    /// The identity as stored, or one made now on a device with no vault.
    case ready(IdentityKeyProvider, KeyStorage)
    /// The keychain could not be read (a locked device, status `status`):
    /// nothing was made or changed. Try again once it is unlocked.
    case unavailable(OSStatus)
    /// The keychain answered and part of the identity is not there, on a
    /// device that holds a vault: nothing was made, since its peers pinned
    /// the identity that is gone (`IdentityLoader.create` makes a new one
    /// when the user asks). `missing`: the accounts not found.
    case lost(missing: [String])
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
    /// app's at each launch; gone when the app's is. A read that fails (a
    /// locked device) changes nothing.
    static func share(_ from: SecretStore, to: SecretStore) {
        for a in [enclaveAccount, softwareAccount, pqAccount] {
            switch from.read(a) {
            case .unavailable: continue
            case .found(let v):
                guard v != to.get(a) else { continue }
                try? to.set(a, v)
            case .missing:
                if case .found = to.read(a) { to.delete(a) }
            }
        }
    }

    /// This device's identity at launch. Never makes or changes anything
    /// unless the keychain answered for every part:
    /// - a read that fails (a locked device) gives `.unavailable`;
    /// - with `vaultHere` (this device holds a vault or a membership, whose
    ///   peers pinned its identity) a missing part gives `.lost`, never a
    ///   new key or seed;
    /// - with no vault, the missing parts are made; a seed already stored
    ///   is kept, never replaced.
    /// The 2026-12-20 incident: a launch on a locked Mac read nothing, took
    /// that for no identity, and deleted the ML-DSA seed while trying to
    /// replace it; the next launch made a new one that no peer had pinned.
    static func loadOrCreate(_ secrets: SecretStore, vaultHere: Bool) -> IdentityLoad {
        let enclave = secrets.read(enclaveAccount)
        let software = secrets.read(softwareAccount)
        let pq = secrets.read(pqAccount)
        for r in [enclave, software, pq] { if case .unavailable(let s) = r { return .unavailable(s) } }
        let seed: Data? = { if case .found(let d) = pq, d.count == 32 { return d }; return nil }()
        if case .found(let blob) = enclave,
           let key = try? SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: blob) {
            guard let seed = seed ?? (vaultHere ? nil : addSeed(secrets)) else { return seedLost(secrets, vaultHere) }
            return .ready(EnclaveIdentity(key, pq: seed), .secureEnclave)
        }
        if case .found(let raw) = software,
           let key = try? P256.Signing.PrivateKey(rawRepresentation: raw) {
            guard let seed = seed ?? (vaultHere ? nil : addSeed(secrets)) else { return seedLost(secrets, vaultHere) }
            return .ready(SoftwareIdentity(key, pq: seed), .software)
        }
        if vaultHere {
            Log.net("identity: LOST: no identity key in the keychain on a device with a vault; nothing made")
            return .lost(missing: seed == nil ? [enclaveAccount, softwareAccount, pqAccount] : [enclaveAccount, softwareAccount])
        }
        return make(secrets)
    }

    private static func seedLost(_ secrets: SecretStore, _ vaultHere: Bool) -> IdentityLoad {
        if vaultHere {
            Log.net("identity: LOST: no ML-DSA seed in the keychain on a device with a vault; nothing made")
            return .lost(missing: [pqAccount])
        }
        // No vault, and the seed could not be added: the keychain refused a write.
        return .unavailable(errSecNotAvailable)
    }

    /// When the user asks for a new key after `.lost` (the device is then
    /// added again with Add device): the missing parts are made, what is
    /// stored is kept.
    static func create(_ secrets: SecretStore) -> IdentityLoad {
        loadOrCreate(secrets, vaultHere: false)
    }

    /// A new identity key. Keeps a stored ML-DSA seed rather than replacing
    /// it; adds, never deletes. `.unavailable` if the keychain refuses the
    /// write.
    private static func make(_ secrets: SecretStore) -> IdentityLoad {
        guard let seed = existingSeed(secrets) ?? addSeed(secrets) else { return .unavailable(errSecNotAvailable) }
        if SecureEnclave.isAvailable {
            do {
                guard let ac = SecAccessControlCreateWithFlags(
                    nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, .privateKeyUsage, nil) else {
                    throw StorageError(message: "access control")
                }
                let key = try SecureEnclave.P256.Signing.PrivateKey(accessControl: ac)
                // Prove it signs before relying on it.
                _ = try key.signature(for: Data("vulti".utf8))
                try secrets.add(enclaveAccount, key.dataRepresentation)
                Log.net("identity: Secure Enclave key created")
                return .ready(EnclaveIdentity(key, pq: seed), .secureEnclave)
            } catch {
                Log.net("identity: Secure Enclave unavailable (\(error)); using software key")
            }
        } else {
            Log.net("identity: no Secure Enclave; using software key")
        }
        let key = P256.Signing.PrivateKey()
        do { try secrets.add(softwareAccount, key.rawRepresentation) } catch {
            // Never run on a key that is not kept: it would be gone at the next launch.
            Log.net("identity: software key not stored (\(error)); nothing made")
            return .unavailable(errSecNotAvailable)
        }
        Log.net("identity: software key created")
        return .ready(SoftwareIdentity(key, pq: seed), .software)
    }

    private static func existingSeed(_ secrets: SecretStore) -> Data? {
        if case .found(let d) = secrets.read(pqAccount), d.count == 32 { return d }
        return nil
    }

    /// A new ML-DSA seed, added only where none is stored: never replaces
    /// one (`add`, not `set`, which deletes first). Nil if the keychain
    /// refuses the write.
    static func addSeed(_ secrets: SecretStore) -> Data? {
        let seed = newPqIdentitySeed()
        do { try secrets.add(pqAccount, seed) } catch {
            Log.net("identity: ML-DSA seed not added (\(error))")
            return existingSeed(secrets)
        }
        Log.net("identity: ML-DSA seed created")
        return seed
    }

    /// When the identity now stored was made: the newest keychain creation
    /// date of its parts (the key in use and the ML-DSA seed). Nil if not
    /// known.
    static func createdAt(_ secrets: SecretStore) -> Date? {
        [enclaveAccount, softwareAccount, pqAccount].compactMap { secrets.createdAt($0) }.max()
    }
}

/// The identity check at launch: this device's own identity against its
/// own entry in the roster it keeps (the main vault's, and a membership's).
/// A mismatch means its key changed after the other devices pinned it, and
/// every pairing with them fails as UnknownDevice; the app says so.
enum IdentityCheck {
    enum Result: Equatable {
        /// Matches, or there is no roster to compare with.
        case ok
        /// The P-256 key is not the one the roster holds for this device.
        case keyChanged
        /// The same P-256 key, another ML-DSA key.
        case pqChanged
    }

    static func compare(own: Data, pinned: Data?) -> Result {
        // Not `RustCore.roster`: the watch app has this file without it.
        #if VULTI_RUST
        switch checkOwnIdentity(own: own, pinned: pinned.map { [$0] } ?? []) {
        case .same: return .ok
        case .keyChanged: return .keyChanged
        case .pqChanged: return .pqChanged
        }
        #else
        return compareBefore(own: own, pinned: pinned)
        #endif
    }

    static func compareBefore(own: Data, pinned: Data?) -> Result {
        guard let pinned else { return .ok }
        if !Pin.same(own, pinned) { return .keyChanged }
        return own == pinned ? .ok : .pqChanged
    }

    /// The line the app shows for a mismatch, nil for none.
    static func message(_ r: Result, changedAt: Date?) -> String? {
        guard r != .ok else { return nil }
        let when = changedAt?.formatted(date: .abbreviated, time: .shortened)
        // Only its ML-DSA key: Unlock refreshes it from another device. A new P-256 key is Add device's.
        if r == .pqChanged {
            return when.map { tr("This device's key changed on {0}, so your other devices no longer recognise it. Unlock here and scan the code with another device to refresh it.", $0) }
                ?? tr("This device's key changed, so your other devices no longer recognise it. Unlock here and scan the code with another device to refresh it.")
        }
        return when.map { tr("This device's key changed on {0}, so your other devices no longer recognise it. Add it again with Add device.", $0) }
            ?? tr("This device's key changed, so your other devices no longer recognise it. Add it again with Add device.")
    }

    /// The line for an identity that is gone (`IdentityLoad.lost`).
    static var lostMessage: String { tr("This device's key is missing, so your other devices can't reach it. Make a new key, then add this device again with Add device.") }

    /// The launch line (one, at every launch): this device's identity
    /// fingerprints, when its keychain items were made, and its roster's
    /// fingerprints, each marked "me" for its own entry, with the check's
    /// result. Read it on each device to see which keys changed, and when:
    /// `log show --predicate 'subsystem == "org.vulti.net" AND eventMessage BEGINSWITH "identity check"'`.
    static func log(_ loaded: IdentityLoad, roster: (device: UInt8, roster: [UInt8: Data])?, createdAt: Date?) {
        var own: Data?
        var line = "identity check: "
        switch loaded {
        case .ready(let id, let kind):
            own = try? ownIdentity(identity: id)
            line += "own \(own.map(fingerprint) ?? "unreadable") (\(kind.rawValue))"
        case .lost(let missing): line += "own LOST (not in the keychain: \(missing.joined(separator: ", ")))"
        case .unavailable(let s): line += "own unreadable (keychain \(s))"
        }
        line += ", key stored \(createdAt.map { ISO8601DateFormatter().string(from: $0) } ?? "unknown")"
        if let roster {
            let entries = roster.roster.keys.sorted().map { id -> String in
                "\(id)\(id == roster.device ? " (me)" : "")=[\(fingerprint(roster.roster[id]!))]"
            }
            line += "; roster: " + entries.joined(separator: " ")
            if let own { line += "; check: \(compare(own: own, pinned: roster.roster[roster.device]))" }
        } else {
            line += "; no main vault roster"
        }
        Log.net(line)
    }

    /// Short fingerprints for the log: the first 8 bytes of SHA-256 of
    /// each half of a pin (never secret material).
    static func fingerprint(_ pin: Data) -> String {
        func fp(_ d: Data) -> String { SHA256.hash(data: d).prefix(8).map { String(format: "%02x", $0) }.joined() }
        let ec = pin.prefix(Pin.ecLength)
        let pq = pin.dropFirst(Pin.ecLength)
        return "p256=\(fp(ec)) mldsa=\(pq.isEmpty ? "none" : fp(pq))"
    }
}

// MARK: - Pins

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

// MARK: - Names

enum DeviceNames {
    /// Used when a device has not sent its name (matches Android).
    static let fallback = shown("Other device")
    /// `name` for the screen: the fallback in the device's language (kept, sent and compared in English).
    static func display(_ name: String) -> String { name == fallback ? tr("Other device") : name }

    /// Trims a received name; nil if empty. Capped so a peer cannot flood the UI.
    static func clean(_ s: String?) -> String? {
        // Not `RustCore.joins`: the watch app has this file without it.
        #if VULTI_RUST
        return s.flatMap { deviceName(sent: $0) }
        #else
        return cleanBefore(s)
        #endif
    }

    static func cleanBefore(_ s: String?) -> String? {
        guard let t = s?.trimmingCharacters(in: .whitespacesAndNewlines), !t.isEmpty else { return nil }
        return String(t.prefix(64))
    }
}

// MARK: - A co-signer's keychain

/// Keychain items a device keeps only while it has a passcode, and reads
/// only while unlocked (`kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly`):
/// where a co-signer's shares are, and the watch's identity
/// (docs/SPEC.md 6.35). Removing the passcode deletes them. A write updates
/// the item in place, so one refused by a device that has just locked leaves
/// what was there.
final class PasscodeKeychain: SecretStore, @unchecked Sendable {
    let service: String
    init(service: String) { self.service = service }

    private func base(_ account: String) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrSynchronizable as String: kCFBooleanFalse!,
        ]
        #if os(macOS)
        q[kSecUseDataProtectionKeychain as String] = true
        #endif
        return q
    }

    func get(_ account: String) -> Data? {
        if case .found(let d) = read(account) { return d }
        return nil
    }

    func read(_ account: String) -> SecretRead {
        var q = base(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &out)
        if status == errSecSuccess, let d = out as? Data { return .found(d) }
        return status == errSecItemNotFound ? .missing : .unavailable(status)
    }

    func set(_ account: String, _ data: Data) throws {
        let status = SecItemUpdate(base(account) as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if status == errSecSuccess { return }
        guard status == errSecItemNotFound else { throw StorageError(message: "Keychain write failed (\(status))") }
        try add(account, data)
    }

    func add(_ account: String, _ data: Data) throws {
        var q = base(account)
        q[kSecValueData as String] = data
        q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly
        let status = SecItemAdd(q as CFDictionary, nil)
        guard status == errSecSuccess else { throw StorageError(message: "Keychain add failed (\(status))") }
    }

    func delete(_ account: String) { SecItemDelete(base(account) as CFDictionary) }
}
