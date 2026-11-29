// Passkeys are the one thing Vulti lists with the system (SPEC 6.13): the
// site, credential id, user handle and user name of each passkey in the
// main vault's quick tier, never its key. That is what makes iOS and macOS
// offer Vulti when a site asks for a passkey. Passwords and codes stay
// unlisted: the quick store itself is blind.
import AuthenticationServices
import Foundation

enum PasskeyList {
    /// Off in the test harness, which has no provider extension.
    nonisolated(unsafe) static var enabled = true

    static func identity(_ i: PasskeyIdentity) -> ASPasskeyCredentialIdentity {
        ASPasskeyCredentialIdentity(relyingPartyIdentifier: i.rpId, userName: i.userName,
                                    credentialID: i.credentialId, userHandle: i.userHandle, recordIdentifier: nil)
    }

    /// After a rebuild from the unlocked main vault: the whole list becomes
    /// that vault's quick passkeys (an empty vault clears it).
    static func replace(with entries: [Entry]) {
        guard enabled else { return }
        let list = passkeyIdentities(entries: entries).map(identity)
        ASCredentialIdentityStore.shared.replaceCredentialIdentities(list) { ok, error in
            if !ok { Log.net("passkey list not updated: \(error.map { "\($0)" } ?? "store off")") }
        }
    }

    /// A passkey just made while locked: listed at once, before any unlock.
    /// `then` runs on the main queue once the store has it (or refused it):
    /// the extension completes the registration only then, since the system
    /// may end the extension as soon as the request is completed.
    static func add(_ pk: Passkey, then: @escaping @Sendable () -> Void = {}) {
        guard enabled else { DispatchQueue.main.async(execute: then); return }
        let i = identity(PasskeyIdentity(rpId: pk.rpId, credentialId: pk.credentialId, userHandle: pk.userHandle, userName: pk.userName))
        ASCredentialIdentityStore.shared.saveCredentialIdentities([i]) { ok, error in
            if !ok { Log.net("passkey not listed: \(error.map { "\($0)" } ?? "store off")") }
            DispatchQueue.main.async(execute: then)
        }
    }

    /// This device has no main vault any more.
    static func clear() {
        guard enabled else { return }
        ASCredentialIdentityStore.shared.removeAllCredentialIdentities { _, _ in }
    }
}

/// What a site's passkey registration asks for.
struct PasskeySave: Sendable {
    var rpId: String
    var userName: String
    var userHandle: Data
    var clientDataHash: Data
    /// Passkeys the site says the account already has (iOS 18 / macOS 15).
    var excluded: [Data]
}

/// What a site's passkey sign-in asks for.
struct PasskeySignIn: Sendable {
    var rpId: String
    /// The site's allow list; empty: any passkey for the site.
    var allow: [Data]
    var clientDataHash: Data
}

/// The system's answers, built from the core's.
enum PasskeyAnswer {
    static func registration(_ pk: Passkey, clientDataHash: Data) throws -> ASPasskeyRegistrationCredential {
        let r = try passkeyRegister(passkey: pk, clientDataHash: clientDataHash)
        return ASPasskeyRegistrationCredential(relyingParty: pk.rpId, clientDataHash: clientDataHash,
                                               credentialID: r.credentialId, attestationObject: r.attestationObject)
    }

    static func assertion(_ pk: Passkey, clientDataHash: Data) throws -> ASPasskeyAssertionCredential {
        let a = try passkeyAssert(passkey: pk, clientDataHash: clientDataHash)
        return ASPasskeyAssertionCredential(userHandle: a.userHandle, relyingParty: pk.rpId, signature: a.signature,
                                            clientDataHash: clientDataHash, authenticatorData: a.authenticatorData,
                                            credentialID: a.credentialId)
    }
}

/// How the extensions' "Save a passkey" sheet ended.
enum PasskeySaveOutcome {
    case saved(Passkey)
    /// The site says the account already has one of this device's passkeys.
    case exists
    case cancelled
}
