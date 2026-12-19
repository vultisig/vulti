// What Vulti lists with the system (SPEC 6.13): the site, credential id,
// user handle and user name of each passkey in the main vault's quick
// tier, never its key; and the site and user name of each quick login
// with a one-time code, never the code or its secret. That is what makes
// iOS and macOS offer Vulti when a site asks for a passkey, and on a
// one-time-code field, where the system offers only what is listed.
// Passwords stay unlisted: the quick store itself is blind.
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
        var list: [any ASCredentialIdentity] = passkeyIdentities(entries: entries).map(identity)
        if #available(iOS 18.0, macOS 15.0, *) {
            list += codeLogins(entries).map {
                ASOneTimeCodeCredentialIdentity(serviceIdentifier: ASCredentialServiceIdentifier(identifier: $0.host, type: .domain),
                                                label: $0.username.isEmpty ? $0.host : $0.username, recordIdentifier: nil)
            }
        }
        let count = list.count
        ASCredentialIdentityStore.shared.replaceCredentialIdentities(list) { ok, error in
            let line = ok ? "listed with the system: \(count)" : "passkey list not updated: \(error.map { "\($0)" } ?? "store off")"
            Log.net(line)
            AutoFillTrace.note(line)
        }
    }

    /// The quick logins a one-time-code field lists: a site, a code
    /// (whole or this device's piece; not a card's CVV), each site and name once.
    static func codeLogins(_ entries: [Entry]) -> [(host: String, username: String)] {
        var seen = Set<String>()
        return entries
            .filter { $0.quick && !$0.deleted && !$0.host.isEmpty && ($0.totp.map { !$0.isOwnerMarker && !$0.fixed } ?? false) }
            .map { (host: Sites.clean($0.host), username: $0.username) }
            .filter { !$0.host.isEmpty && seen.insert("\($0.host)\n\($0.username)").inserted }
            .sorted { ($0.host, $0.username) < ($1.host, $1.username) }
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
