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

    /// Only the active vault is listed (docs/APP-PROTOCOL.md "Homes",
    /// "Outside the app"): the one in front in the app. What the device's
    /// other vault would list waits in the keychain (`parking`), by its
    /// vault's mark, and is listed when that vault becomes the active one.
    nonisolated(unsafe) static var parking: SecretStore?

    private static func account(_ mark: String) -> String { "passkeys.\(mark)" }

    static func identity(_ i: PasskeyIdentity) -> ASPasskeyCredentialIdentity {
        ASPasskeyCredentialIdentity(relyingPartyIdentifier: i.rpId, userName: i.userName,
                                    credentialID: i.credentialId, userHandle: i.userHandle, recordIdentifier: nil)
    }

    /// A list as it waits in the keychain.
    static func parked(passkeys: [PasskeyIdentity], codes: [(host: String, label: String)]) -> Data? {
        try? Wire.json(["v": 1,
                        "passkeys": passkeys.map { ["rp": $0.rpId, "user": $0.userName, "id": Wire.b64($0.credentialId),
                                                    "handle": Wire.b64($0.userHandle)] as JSON },
                        "codes": codes.map { ["host": $0.host, "label": $0.label] as JSON }])
    }

    static func unparked(_ d: Data?) -> (passkeys: [PasskeyIdentity], codes: [(host: String, label: String)]) {
        guard let d, let j = try? Wire.parse(d) else { return ([], []) }
        let keys: [PasskeyIdentity] = ((j["passkeys"] as? [Any]) ?? []).compactMap { v in
            guard let o = v as? JSON, let rp = o["rp"] as? String, let user = o["user"] as? String,
                  let id = (o["id"] as? String).flatMap({ Data(base64Encoded: $0) }),
                  let handle = (o["handle"] as? String).flatMap({ Data(base64Encoded: $0) }) else { return nil }
            return PasskeyIdentity(rpId: rp, credentialId: id, userHandle: handle, userName: user)
        }
        let codes: [(host: String, label: String)] = ((j["codes"] as? [Any]) ?? []).compactMap { v in
            guard let o = v as? JSON, let h = o["host"] as? String, let l = o["label"] as? String else { return nil }
            return (h, l)
        }
        return (keys, codes)
    }

    private static func list(_ passkeys: [PasskeyIdentity], _ codes: [(host: String, label: String)]) {
        var list: [any ASCredentialIdentity] = passkeys.map { identity($0) }
        if #available(iOS 18.0, macOS 15.0, *) { list += codes.map { codeIdentity($0) } }
        let count = list.count
        if list.isEmpty {
            ASCredentialIdentityStore.shared.removeAllCredentialIdentities { _, _ in }
            return
        }
        ASCredentialIdentityStore.shared.replaceCredentialIdentities(list) { ok, error in
            let line = ok ? "listed with the system: \(count)" : "passkey list not updated: \(error.map { "\($0)" } ?? "store off")"
            Log.net(line)
            AutoFillTrace.note(line)
        }
    }

    /// Every change of the system's list runs after the one before it
    /// ended: a rebuild's list and a change of the active vault never
    /// cross, so what is parked for a vault is that vault's and what is
    /// listed is the active one's.
    private final class Line: @unchecked Sendable {
        private let lock = NSLock()
        private var last: Task<Void, Never>?
        /// The mark of the vault whose identities the system holds, as far as this process listed them.
        var listed: String??
        func then(_ work: @escaping @Sendable (Line) async -> Void) {
            lock.withLock {
                let before = last
                last = Task { await before?.value; await work(self) }
            }
        }
    }
    private static let line = Line()

    /// After a rebuild from the vault whose files are `main`: the active
    /// vault's quick passkeys and code logins become the whole list (an
    /// empty vault clears it); the other vault's wait, parked.
    static func replace(with entries: [Entry], main: SharedContainer) {
        // (A home removed since lists and parks nothing.)
        guard enabled, main.gate?.gone != true else { return }
        let passkeys = passkeyIdentities(entries: entries)
        let logins = codeLogins(entries)
        let parking = parking
        line.then { line in
            var picks: [String: String] = [:]
            if #available(iOS 18.0, macOS 15.0, *), main.isFront { picks = await codePicks() }
            // Asked now, after the wait: the vault that is active when the list is given.
            guard main.gate?.gone != true else { return }
            guard main.isFront else {
                if let mark = main.mainMark, let d = parked(passkeys: passkeys, codes: codeLabels(logins, picked: [:])) {
                    try? parking?.set(account(mark), d)
                }
                return
            }
            var codes: [(host: String, label: String)] = []
            if #available(iOS 18.0, macOS 15.0, *) { codes = codeLabels(logins, picked: picks) }
            list(passkeys, codes)
            line.listed = .some(main.mainMark)
            // Before iOS 18 / macOS 15 the system's list cannot be read back at a switch: a copy
            // of what was listed is kept for this vault, and is what comes back (`activate`).
            if !readsBack, let mark = main.mainMark, let d = parked(passkeys: passkeys, codes: []) {
                try? parking?.set(account(mark), d)
            }
        }
    }

    /// The system's list can be read back (iOS 18, macOS 15).
    static var readsBack: Bool {
        if #available(iOS 18.0, macOS 15.0, *) { return true }
        return false
    }

    /// At a switch: whether the list is replaced. Where the system's list
    /// cannot be read back, only when this vault's own is kept to put
    /// there: with none kept it stays as it is until that vault's next
    /// rebuild lists its own, and is never emptied.
    static func replacesAtSwitch(readsBack: Bool, kept: Data?) -> Bool { readsBack || kept != nil }

    /// The active vault changed: what is listed is parked for the vault
    /// that was active (`old`; nil: it is gone, nothing is kept), and the
    /// list becomes what waited for the one that is active now. What the
    /// system holds is parked for `old` only when it is `old`'s (this
    /// process listed it, or listed nothing yet).
    static func activate(_ main: SharedContainer, leaving old: SharedContainer?) {
        guard enabled else { return }
        let newMark = main.mainMark, oldMark = old?.mainMark, parking = parking
        line.then { line in
            // (Another change came first and this one is no longer the active vault: nothing to do.)
            guard main.isFront, main.gate?.gone != true else { return }
            let holdsOld = line.listed.map { $0 == oldMark } ?? true
            if let oldMark, oldMark != newMark, holdsOld, #available(iOS 18.0, macOS 15.0, *) {
                let had = await ASCredentialIdentityStore.shared
                    .credentialIdentities(forService: nil, credentialIdentityTypes: [.passkey, .oneTimeCode])
                let keys = had.compactMap { $0 as? ASPasskeyCredentialIdentity }.map {
                    PasskeyIdentity(rpId: $0.relyingPartyIdentifier, credentialId: $0.credentialID, userHandle: $0.userHandle, userName: $0.userName)
                }
                let codes = had.compactMap { $0 as? ASOneTimeCodeCredentialIdentity }.map { (host: $0.serviceIdentifier.identifier, label: $0.label) }
                if let d = parked(passkeys: keys, codes: codes) { try? parking?.set(account(oldMark), d) }
            }
            guard main.isFront else { return }
            let kept = newMark.flatMap { parking?.get(account($0)) }
            guard replacesAtSwitch(readsBack: readsBack, kept: kept) else { return }
            let waiting = unparked(kept)
            list(waiting.passkeys, waiting.codes)
            line.listed = .some(newMark)
            // (Where the list cannot be read back, the copy is this vault's until its next rebuild.)
            if readsBack, let newMark { parking?.delete(account(newMark)) }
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
    /// Made outside the app, so in the active vault: it joins the list.
    static func add(_ pk: Passkey, then: @escaping @Sendable () -> Void = {}) {
        guard enabled else { DispatchQueue.main.async(execute: then); return }
        let i = identity(PasskeyIdentity(rpId: pk.rpId, credentialId: pk.credentialId, userHandle: pk.userHandle, userName: pk.userName))
        ASCredentialIdentityStore.shared.saveCredentialIdentities([i]) { ok, error in
            if !ok { Log.net("passkey not listed: \(error.map { "\($0)" } ?? "store off")") }
            DispatchQueue.main.async(execute: then)
        }
    }

    /// The vault with `mark` is no longer on this device: what waited for
    /// it goes; if it was the active one (`active`), so does the list.
    static func clear(mark: String?, active: Bool) {
        guard enabled else { return }
        let parking = parking
        line.then { line in
            if let mark { parking?.delete(account(mark)) }
            if active {
                ASCredentialIdentityStore.shared.removeAllCredentialIdentities { _, _ in }
                line.listed = .some(nil)
            }
        }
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
