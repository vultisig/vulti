import CryptoKit
import Foundation
import Security

// MARK: - Secrets

protocol SecretStore: Sendable {
    func get(_ account: String) -> Data?
    func set(_ account: String, _ data: Data) throws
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

    func delete(_ account: String) {
        for dp in modes { SecItemDelete(base(account, dataProtection: dp) as CFDictionary) }
    }
}

final class MemorySecrets: SecretStore, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]
    func get(_ account: String) -> Data? { lock.lock(); defer { lock.unlock() }; return items[account] }
    func set(_ account: String, _ data: Data) throws { lock.lock(); items[account] = data; lock.unlock() }
    func delete(_ account: String) { lock.lock(); items[account] = nil; lock.unlock() }
}

// MARK: - Identity key

enum IdentityKind: Sendable { case secureEnclave, software }

/// Secure Enclave P-256 signing key, no per-use biometric gate (approval is
/// asked by the app before answering a session).
final class EnclaveIdentity: IdentityKeyProvider, @unchecked Sendable {
    let key: SecureEnclave.P256.Signing.PrivateKey
    init(_ key: SecureEnclave.P256.Signing.PrivateKey) { self.key = key }
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    func sign(message: Data) throws -> Data {
        do { return try key.signature(for: message).derRepresentation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }
}

/// Software P-256 key. Used by the tests, and as a visible fallback when the
/// Secure Enclave is unavailable.
final class SoftwareIdentity: IdentityKeyProvider, @unchecked Sendable {
    let key: P256.Signing.PrivateKey
    init(_ key: P256.Signing.PrivateKey = P256.Signing.PrivateKey()) { self.key = key }
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    func sign(message: Data) throws -> Data {
        do { return try key.signature(for: message).derRepresentation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }
}

enum IdentityLoader {
    static let enclaveAccount = "identity.enclave"
    static let softwareAccount = "identity.software"

    static func loadOrCreate(_ secrets: SecretStore) -> (IdentityKeyProvider, IdentityKind) {
        if let blob = secrets.get(enclaveAccount),
           let key = try? SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: blob) {
            return (EnclaveIdentity(key), .secureEnclave)
        }
        if let raw = secrets.get(softwareAccount),
           let key = try? P256.Signing.PrivateKey(rawRepresentation: raw) {
            return (SoftwareIdentity(key), .software)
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
                try secrets.set(enclaveAccount, key.dataRepresentation)
                Log.net("identity: Secure Enclave key created")
                return (EnclaveIdentity(key), .secureEnclave)
            } catch {
                Log.net("identity: Secure Enclave unavailable (\(error)); using software key")
            }
        } else {
            Log.net("identity: no Secure Enclave; using software key")
        }
        let key = P256.Signing.PrivateKey()
        try? secrets.set(softwareAccount, key.rawRepresentation)
        return (SoftwareIdentity(key), .software)
    }

    static func wipe(_ secrets: SecretStore) {
        secrets.delete(enclaveAccount)
        secrets.delete(softwareAccount)
    }
}

// MARK: - Vault state

/// Everything a device keeps after setup.
struct StoredVault: @unchecked Sendable {
    var deviceId: UInt8
    var roster: [UInt8: Data]
    var vault: Vault
    var share: KeyShare
    var log: VaultLog

    var vaultPublicKey: Data { share.vaultPublicKey() }
    func fingerprint() throws -> String { try rosterFingerprint(devices: roster, vaultPublicKey: vaultPublicKey) }
    /// Identity keys of the other two devices, for pinning.
    func peers(except me: UInt8) -> [Data] { roster.filter { $0.key != me }.sorted { $0.key < $1.key }.map(\.value) }
}

/// Key share in the keychain; roster, vault, log and device names as plain
/// files (not secret). The quick store (opaque ciphertext) is a file too,
/// possibly in a shared container (`quickURL`), and its device key is in
/// `quickSecrets`.
final class VaultStore: @unchecked Sendable {
    static let shareAccount = "keyshare"
    let dir: URL
    let secrets: SecretStore
    let quickURL: URL
    let quickSecrets: SecretStore
    /// iPhone: the App Group files shared with the AutoFill extension.
    let shared: SharedContainer?

    init(dir: URL, secrets: SecretStore, shared: SharedContainer? = nil, quickSecrets: SecretStore? = nil) {
        self.dir = dir
        self.secrets = secrets
        self.shared = shared
        self.quickURL = shared?.quickURL ?? dir.appendingPathComponent("quick.bin")
        self.quickSecrets = quickSecrets ?? secrets
    }

    static func appSupport() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("Vulti", isDirectory: true)
    }

    private var rosterURL: URL { dir.appendingPathComponent("roster.json") }
    private var vaultURL: URL { dir.appendingPathComponent("vault.json") }
    private var logURL: URL { dir.appendingPathComponent("log.json") }
    private var namesURL: URL { dir.appendingPathComponent("names.json") }

    func load() throws -> StoredVault? {
        guard let shareBytes = secrets.get(Self.shareAccount),
              let rosterData = try? Data(contentsOf: rosterURL),
              let vaultData = try? Data(contentsOf: vaultURL) else { return nil }
        let share = try KeyShare.fromBytes(bytes: shareBytes)
        let roster = try Wire.parseIdMap(try JSONSerialization.jsonObject(with: rosterData), field: "roster")
        let vault = try Vault.fromBytes(bytes: vaultData)
        let log = (try? Data(contentsOf: logURL)).flatMap { try? VaultLog.fromBytes(bytes: $0) } ?? VaultLog()
        return StoredVault(deviceId: share.deviceId(), roster: roster, vault: vault, share: share, log: log)
    }

    func save(_ v: StoredVault) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try JSONSerialization.data(withJSONObject: Wire.idMap(v.roster), options: [.sortedKeys])
            .write(to: rosterURL, options: .atomic)
        try v.vault.toBytes().write(to: vaultURL, options: .atomic)
        try saveLog(v.log)
        try secrets.set(Self.shareAccount, try v.share.toBytes())
        try? shared?.publish(v.vault)
    }

    func saveLog(_ log: VaultLog) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try log.toBytes().write(to: logURL, options: .atomic)
    }

    /// Names the other devices sent (`unlock_request` / `partial`), by id.
    func loadNames() -> [UInt8: String] {
        guard let d = try? Data(contentsOf: namesURL),
              let raw = try? JSONSerialization.jsonObject(with: d) as? [String: String] else { return [:] }
        return Dictionary(uniqueKeysWithValues: raw.compactMap { k, v in UInt8(k).map { ($0, v) } })
    }

    func saveName(_ name: String, for id: UInt8) {
        var all = loadNames()
        guard all[id] != name else { return }
        all[id] = name
        let raw = Dictionary(uniqueKeysWithValues: all.map { (String($0.key), $0.value) })
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? JSONSerialization.data(withJSONObject: raw, options: [.sortedKeys]).write(to: namesURL, options: .atomic)
    }

    /// Delete vault: removes this device's key share, identity key, quick
    /// key, quick store and all files. The other devices keep the vault.
    func wipe() {
        secrets.delete(Self.shareAccount)
        IdentityLoader.wipe(secrets)
        QuickKeyLoader.wipe(quickSecrets)
        try? FileManager.default.removeItem(at: quickURL)
        shared?.wipe()
        try? FileManager.default.removeItem(at: dir)
    }
}
