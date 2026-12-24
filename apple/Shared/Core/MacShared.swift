// What the Mac app shares with its AutoFill extension, as on the iPhone:
// the main vault's files (quick store, public vault, inbox) in the App
// Group container, and the quick device key in a shared keychain group.
// Both ids come from Info.plist ($(AppIdentifierPrefix)org.vulti.shared).
//
// `migrate` moves them across once from ~/Library/Application Support/Vulti
// and the app's own keychain items. The quick key is moved, never
// replaced: vault slots are derived with it.
#if os(macOS)
import Foundation

/// The Mac app's id until December 2026, before it became org.vulti.app
/// like the others.
enum EarlierMacApp {
    static let bundleId = "org.vulti.mac"
    static let carriedKey = "settingsCarried"

    /// Once: the settings kept under the earlier id (`old`) into `new`,
    /// where `new` has none of its own. True if any were there to carry.
    @discardableResult static func carrySettings(_ old: [String: Any]?, to new: UserDefaults) -> Bool {
        guard !new.bool(forKey: carriedKey) else { return false }
        new.set(true, forKey: carriedKey)
        guard let old, !old.isEmpty else { return false }
        for (k, v) in old where new.object(forKey: k) == nil { new.set(v, forKey: k) }
        return true
    }
}

enum MacShared {
    /// The app's own keychain service. It, `keychainService` and the groups
    /// keep the names from before the app's id changed: under others this
    /// Mac could not find its identity or its vault, and would have to be
    /// added again.
    static let appService = "org.vulti.mac"
    static let keychainService = "org.vulti.shared"

    /// "<team>.org.vulti.shared", or nil in a build without it.
    static var appGroup: String? { Bundle.main.object(forInfoDictionaryKey: "VultiAppGroup") as? String }
    static var keychainGroup: String? {
        Bundle.main.object(forInfoDictionaryKey: "VultiSharedKeychainGroup") as? String
    }

    /// The App Group container, or nil if this build is not entitled to it.
    static func container() -> SharedContainer? {
        guard let id = appGroup,
              let url = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: id) else { return nil }
        return SharedContainer(dir: url)
    }

    /// The shared keychain store for the quick device key.
    static func quickSecrets() -> KeychainStore? {
        keychainGroup.map { KeychainStore(service: keychainService, accessGroup: $0) }
    }

    /// App only, before the store is used: moves the main vault's files from
    /// `appDir` into `shared`, and the quick key from `oldSecrets` into
    /// `newSecrets`. Anything already at the new place is kept. Returns
    /// false if the key could not be put where the extension can read it
    /// (the app then keeps using the old item).
    @discardableResult
    static func migrate(appDir: URL, to shared: SharedContainer, oldSecrets: SecretStore,
                        newSecrets: KeychainStore) -> Bool {
        let fm = FileManager.default
        try? fm.createDirectory(at: shared.dir, withIntermediateDirectories: true)
        let old = SharedContainer(dir: appDir)
        for (from, to) in [(old.quickURL, shared.quickURL), (old.vaultURL, shared.vaultURL), (old.inboxURL, shared.inboxURL)]
            where fm.fileExists(atPath: from.path) && !fm.fileExists(atPath: to.path) {
            do { try fm.moveItem(at: from, to: to) } catch { Log.net("shared: could not move \(from.lastPathComponent): \(error)") }
        }

        for account in [QuickKeyLoader.enclaveAccount, QuickKeyLoader.softwareAccount] {
            guard newSecrets.get(account) == nil, let data = oldSecrets.get(account) else { continue }
            do {
                try newSecrets.set(account, data)
            } catch {
                Log.net("shared: quick key not moved: \(error)")
                return false
            }
            // A login-keychain fallback is invisible to the extension: keep
            // the old item and say so.
            if newSecrets.usedLegacyKeychain {
                newSecrets.delete(account)
                Log.net("shared: no keychain group entitlement; quick key stays app-only")
                return false
            }
            guard newSecrets.get(account) == data else { return false }
            oldSecrets.delete(account)
            Log.net("shared: quick key moved to the shared keychain group")
        }
        return true
    }
}
#endif
