// The quick tier's device key (`DeviceKeyProvider`) and the user checks
// that gate it. Production: a Secure Enclave P-256 key-agreement key whose
// access control requires user presence (biometry or device passcode) on
// every use. A key operation runs either under a fresh, just-evaluated
// LAContext (Get, locked Add) or under the one context of an unlocked
// session (quick-store rebuilds), so the user is asked once per action.
import CryptoKit
import Foundation
import LocalAuthentication
import Security

/// A completed user check. Passing it to the key lets the key's
/// operations run without asking again. `invalidate()` ends it.
final class AuthGrant: @unchecked Sendable {
    let context: LAContext?
    init(context: LAContext?) { self.context = context }
    func invalidate() { context?.invalidate() }
}

protocol Authenticator: Sendable {
    /// Asks for biometrics / device passcode now. Throws if cancelled.
    func authenticate(reason: String) async throws -> AuthGrant
}

struct AuthCancelled: Error, LocalizedError {
    var errorDescription: String? { tr("Cancelled") }
}

/// Biometrics or device passcode (LAPolicy.deviceOwnerAuthentication).
struct DeviceOwnerAuthenticator: Authenticator {
    func authenticate(reason: String) async throws -> AuthGrant {
        let ctx = LAContext()
        do {
            guard try await ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) else {
                throw AuthCancelled()
            }
        } catch let e as LAError {
            Log.net("auth: \(e.code.rawValue)")
            throw AuthCancelled()
        }
        // From here the context only authorises; if it ever stops being
        // valid, key operations fail rather than prompting once per site.
        ctx.interactionNotAllowed = true
        return AuthGrant(context: ctx)
    }
}

/// An authenticator that says whether a user check is up now. The app
/// uses one for everything it asks: while a check is on screen the home in
/// front does not change (docs/APP-PROTOCOL.md "Homes": a flow belongs to
/// the home that was in front when it started).
final class CountingAuthenticator: Authenticator, @unchecked Sendable {
    private let inner: any Authenticator
    private let lock = NSLock()
    private var count = 0

    init(_ inner: any Authenticator) { self.inner = inner }

    /// A check is on screen.
    var inProgress: Bool { lock.withLock { count > 0 } }

    func authenticate(reason: String) async throws -> AuthGrant {
        lock.withLock { count += 1 }
        defer { lock.withLock { count -= 1 } }
        return try await inner.authenticate(reason: reason)
    }
}

protocol QuickKey: Sendable {
    var storage: KeyStorage { get }
    /// The public half (X9.63). Reading it is not a key operation and
    /// needs no user check. Members give it to the owner (sharing).
    func publicKey() throws -> Data
    /// The `DeviceKeyProvider` for operations covered by `grant`.
    func provider(_ grant: AuthGrant) -> DeviceKeyProvider
}

/// Secure Enclave key-agreement key; only its encrypted handle
/// (`dataRepresentation`) is stored, in the keychain.
final class EnclaveQuickKey: QuickKey, @unchecked Sendable {
    let blob: Data
    init(blob: Data) { self.blob = blob }
    var storage: KeyStorage { .secureEnclave }

    func publicKey() throws -> Data {
        do { return try SecureEnclave.P256.KeyAgreement.PrivateKey(dataRepresentation: blob).publicKey.x963Representation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }

    func provider(_ grant: AuthGrant) -> DeviceKeyProvider { Provider(blob: blob, context: grant.context) }

    private final class Provider: DeviceKeyProvider, @unchecked Sendable {
        let blob: Data
        let context: LAContext?
        init(blob: Data, context: LAContext?) { self.blob = blob; self.context = context }
        func ecdh(peerPublicKey: Data) throws -> Data {
            do {
                let key = try SecureEnclave.P256.KeyAgreement.PrivateKey(dataRepresentation: blob,
                                                                         authenticationContext: context)
                let peer = try P256.KeyAgreement.PublicKey(x963Representation: peerPublicKey)
                return try key.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) }
            } catch {
                throw VultiError.DeviceKey(reason: "\(error)")
            }
        }
    }
}

/// Software key-agreement key (tests, and the visible fallback where the
/// Secure Enclave key cannot be created). The user check is then enforced
/// by the app only.
final class SoftwareQuickKey: QuickKey, @unchecked Sendable {
    let key: P256.KeyAgreement.PrivateKey
    private let lock = NSLock()
    private var _uses = 0
    init(_ key: P256.KeyAgreement.PrivateKey = P256.KeyAgreement.PrivateKey()) { self.key = key }
    var storage: KeyStorage { .software }
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    /// Key operations so far (tests).
    var uses: Int { lock.lock(); defer { lock.unlock() }; return _uses }

    func provider(_ grant: AuthGrant) -> DeviceKeyProvider { Provider(owner: self) }

    fileprivate func ecdh(_ peerPublicKey: Data) throws -> Data {
        lock.lock(); _uses += 1; lock.unlock()
        do {
            let peer = try P256.KeyAgreement.PublicKey(x963Representation: peerPublicKey)
            return try key.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) }
        } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }

    private final class Provider: DeviceKeyProvider, @unchecked Sendable {
        let owner: SoftwareQuickKey
        init(owner: SoftwareQuickKey) { self.owner = owner }
        func ecdh(peerPublicKey: Data) throws -> Data { try owner.ecdh(peerPublicKey) }
    }
}

enum QuickKeyLoader {
    static let enclaveAccount = "quickkey.enclave"
    static let softwareAccount = "quickkey.software"

    /// Loads the device key, or creates one when `create` is set (the app;
    /// the AutoFill extension only loads). A keychain that cannot be read
    /// now (a locked device) gives nil and makes nothing: the stored key
    /// must never be replaced (the identity incident of 2026-12-20).
    static func load(_ secrets: SecretStore, create: Bool) -> QuickKey? {
        let enclave = secrets.read(enclaveAccount)
        if case .found(let blob) = enclave { return EnclaveQuickKey(blob: blob) }
        let software = secrets.read(softwareAccount)
        if case .found(let raw) = software,
           let key = try? P256.KeyAgreement.PrivateKey(rawRepresentation: raw) {
            return SoftwareQuickKey(key)
        }
        guard create else { return nil }
        for r in [enclave, software] {
            if case .unavailable(let s) = r { Log.net("quick key: keychain unavailable (\(s)); nothing made"); return nil }
        }
        if SecureEnclave.isAvailable {
            do {
                var error: Unmanaged<CFError>?
                guard let ac = SecAccessControlCreateWithFlags(
                    nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, [.privateKeyUsage, .userPresence], &error) else {
                    throw error!.takeRetainedValue() as Error
                }
                let key = try SecureEnclave.P256.KeyAgreement.PrivateKey(accessControl: ac)
                try secrets.add(enclaveAccount, key.dataRepresentation)
                Log.net("quick key: Secure Enclave key created")
                return EnclaveQuickKey(blob: key.dataRepresentation)
            } catch {
                Log.net("quick key: Secure Enclave unavailable (\(error)); using software key")
            }
        } else {
            Log.net("quick key: no Secure Enclave; using software key")
        }
        let key = P256.KeyAgreement.PrivateKey()
        do { try secrets.add(softwareAccount, key.rawRepresentation) } catch {
            Log.net("quick key: software key not stored (\(error)); nothing made")
            return nil
        }
        return SoftwareQuickKey(key)
    }
}
