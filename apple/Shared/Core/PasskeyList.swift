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
        let passkeys: [any ASCredentialIdentity] = passkeyIdentities(entries: entries).map(identity)
        let logins = codeLogins(entries)
        Task {
            var list = passkeys
            if #available(iOS 18.0, macOS 15.0, *) {
                list += codeLabels(logins, picked: await codePicks()).map(codeIdentity)
            }
            let count = list.count
            ASCredentialIdentityStore.shared.replaceCredentialIdentities(list) { ok, error in
                let line = ok ? "listed with the system: \(count)" : "passkey list not updated: \(error.map { "\($0)" } ?? "store off")"
                Log.net(line)
                AutoFillTrace.note(line)
            }
        }
    }

    @available(iOS 18.0, macOS 15.0, *)
    private static func codeIdentity(_ c: (host: String, label: String)) -> ASOneTimeCodeCredentialIdentity {
        ASOneTimeCodeCredentialIdentity(serviceIdentifier: ASCredentialServiceIdentifier(identifier: c.host, type: .domain),
                                        label: c.label, recordIdentifier: nil)
    }

    /// What a code field's suggestion names, one per site: the system
    /// shows a single "code for <label>" above the keyboard, and with
    /// several logins on a site it would name whichever it lists first,
    /// often the wrong one. A site's only code login: its username. Several:
    /// the one last signed in with there (`picked`, by site), else the site
    /// itself. Picking the suggestion opens Vulti's sheet, which lists all
    /// of the site's logins either way.
    static func codeLabels(_ logins: [(host: String, username: String)], picked: [String: String]) -> [(host: String, label: String)] {
        var bySite: [String: [String]] = [:]
        for l in logins { bySite[l.host, default: []].append(l.username.isEmpty ? l.host : l.username) }
        return bySite.keys.sorted().map { host in
            let labels = bySite[host] ?? []
            if labels.count == 1 { return (host, labels[0]) }
            if let p = picked[host], labels.contains(p) { return (host, p) }
            return (host, host)
        }
    }

    /// The label listed now for each site that has one code suggestion:
    /// the list itself remembers which login was last signed in with.
    @available(iOS 18.0, macOS 15.0, *)
    private static func codePicks() async -> [String: String] {
        let had = await ASCredentialIdentityStore.shared.credentialIdentities(forService: nil, credentialIdentityTypes: .oneTimeCode)
            .compactMap { $0 as? ASOneTimeCodeCredentialIdentity }
        var bySite: [String: [String]] = [:]
        for i in had { bySite[i.serviceIdentifier.identifier, default: []].append(i.label) }
        return bySite.compactMapValues { $0.count == 1 ? $0[0] : nil }
    }

    /// A login with a code was just filled on `site` (its password, by the
    /// AutoFill sheet): the site's code suggestion now names it, so the
    /// code field that follows offers the same login. Awaited before the
    /// request completes, since the system may end the extension then.
    /// Nothing is listed for a site that had no suggestion.
    static func pickCode(site: String, username: String) async {
        guard enabled, #available(iOS 18.0, macOS 15.0, *) else { return }
        let host = Sites.clean(site)
        guard !host.isEmpty else { return }
        let label = username.isEmpty ? host : username
        let store = ASCredentialIdentityStore.shared
        let had = await store.credentialIdentities(forService: ASCredentialServiceIdentifier(identifier: host, type: .domain),
                                                   credentialIdentityTypes: .oneTimeCode)
            .compactMap { $0 as? ASOneTimeCodeCredentialIdentity }.filter { $0.serviceIdentifier.identifier == host }
        guard !had.isEmpty, !(had.count == 1 && had[0].label == label) else { return }
        try? await store.removeCredentialIdentities(had)
        try? await store.saveCredentialIdentities([codeIdentity((host, label))])
    }

    /// The quick logins a one-time-code field lists: a site, a code
    /// (whole or this device's piece; not a card's CVV), each site and name once.
    static func codeLogins(_ entries: [Entry]) -> [(host: String, username: String)] {
        var seen = Set<Data>()
        return entries
            .filter { $0.quick && !$0.deleted && !$0.host.isEmpty && ($0.totp.map { !$0.isOwnerMarker && !$0.fixed } ?? false) }
            .map { (host: Sites.clean($0.host), username: $0.username) }
            .filter { !$0.host.isEmpty && seen.insert(Sites.loginKey($0.host, $0.username)).inserted }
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
