// The quick tier as the extensions use it: AutoFill lookups, one-time codes,
// passkeys, and the Get rate limit.
import CryptoKit
import Foundation

enum FillTest {
    /// The login a request from the browser changes (the desktop's `browserEditFindsWhatFillFound`).
    static func browserLogins() {
        print("-- browser: the login Edit and Save 2FA code change")
        func login(_ site: String, _ id: String, retired: UInt64 = 0) -> Entry {
            var e = EntryList.new(site: site, username: "me", password: id)
            e.id = id; e.retiredAt = retired
            return e
        }
        var key = EntryList.new(site: "bank.com", username: "me", password: "")
        key.id = "passkey"
        key.passkey = Passkey(rpId: "bank.com", credentialId: Data([2]), userHandle: Data([1]), userName: "me", privateKey: Data([3]))
        var note = Items.new(kind: "note", title: "bank", fields: [:], notes: "n")
        note.host = "bank.com"; note.username = "me"
        let all = [key, note, login("bank.com", "old", retired: 5), login("bank.com", "main"), login("login.bank.com", "sub"), login("other.com", "other")]
        func on(_ page: String, _ name: String? = "me") -> [String] { BrowserLogins.on(page, username: name, all).map(\.id) }
        check(on("bank.com") == ["main", "sub"], "not the passkey, the note or the retired login with that username (\(on("bank.com")))")
        check(on("login.bank.com") == ["sub", "main"] && on("www.bank.com") == ["main", "sub"], "the login saved for this very host first, then the site's others")
        check(on("bank.com", nil) == ["main", "sub"] && on("bank.com", "nobody").isEmpty && on("").isEmpty, "any username, or none")
        if RustCore.sites {
            // An earlier version stored what was typed, dots and all: the login is bank.com's, a page there is not.
            var typed = login("bank.com", "typed")
            typed.host = "bank.com.."
            check(BrowserLogins.on("www.bank.com", username: "me", [typed]).count == 1 && BrowserLogins.on("bank.com..", username: "me", [typed]).isEmpty,
                  "a login stored with trailing dots is found on its site's pages, by the core's rule")
        }
        check(BrowserLogins.moved(to: "bank.com", from: "bank.com") == nil && BrowserLogins.moved(to: "https://Bank.com/x", from: "bank.com") == nil,
              "Site left as it was: the login stays")
        check(BrowserLogins.moved(to: "login.bank.com", from: "bank.com") == "login.bank.com" && BrowserLogins.moved(to: "new.com", from: "bank.com") == "new.com",
              "another site, or another host of the same one: the login moves, as the answer says")
    }

    static func run() async throws {
        browserLogins()
        print("-- AutoFill: lookups, one-time codes, passkeys")
        // AutoFill lookup: exact site first; similar sites (same name) only as a
        // fallback, under one user check.
        do {
            let auth = CountingAuth()
            let tier = QuickTier(url: tmp.appendingPathComponent("fill-quick.bin"), key: SoftwareQuickKey(), auth: auth)
            try await tier.rebuild(entries: [
                EntryList.new(site: "northbank.com.au", username: "aj", password: "nbk"),
                EntryList.new(site: "github.com", username: "me", password: "gh"),
                EntryList.new(site: "github.io", username: "pages", password: "ghio"),
            ], session: SessionGrant(AuthGrant(context: nil)))
            let before = auth.count
            let nbk = try await tier.fill(site: "https://banking.northbank.com.au/nbk/banking/handler")
            check(nbk?.exact.map(\.username) == ["aj"] && nbk?.similar.isEmpty == true && auth.count == before + 1,
                  "fill: banking.northbank.com.au finds the login saved for northbank.com.au, one check")
            let net = try await tier.fill(site: "northbank.net")
            check(net?.exact.isEmpty == true && net?.similar.map(\.site) == ["northbank.com.au"] && auth.count == before + 2,
                  "fill: another northbank site gets it only as a similar site, with its site shown")
            let gh = try await tier.fill(site: "gist.github.com")
            check(gh?.exact.map(\.username) == ["me"] && gh?.similar.isEmpty == true, "fill: an exact match hides similar sites")
            let none = try await tier.fill(site: "example.org")
            check(none?.exact.isEmpty == true && none?.similar.isEmpty == true, "fill: nothing for an unknown site")
            check(try await tier.find(site: "northbank")?.map(\.site) == ["northbank.com.au"], "a typed bare name finds the site")
            check(Sites.siteName("northbank.com.au") == "northbank" && Sites.siteName("10.0.0.1") == nil
                  && Sites.siteName("[::1]") == nil, "site names, none for IP addresses")
        }

        // AutoFill of one-time codes: only logins with a code, a standalone code
        // counts as a quick site, and the filled code is the current RFC 6238 one.
        do {
            let auth = CountingAuth()
            let tier = QuickTier(url: tmp.appendingPathComponent("otp-quick.bin"), key: SoftwareQuickKey(), auth: auth)
            // Fill has a code only for one kept on one device ("Code on one
            // device"); a piece needs a second device (SPEC.md 6.23).
            var rfc = try totpFromSecret(secret: "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", issuer: "Northbank", account: "aj@example.com")
            rfc.alone = true
            var piece = rfc
            piece.alone = false
            piece.piece = 1
            let entries = [
                EntryList.new(site: "northbank.com.au", username: "aj", password: "nbk", totp: rfc),
                EntryList.new(site: "northbank.com.au", username: "joint", password: "nbk2"),
                EntryList.new(site: "github.com", username: "", password: "", totp: rfc),
                EntryList.new(site: "pieces.example", username: "pp", password: "pw", totp: piece),
            ]
            check(QuickTier.quickSites(entries) == 3, "a site with only a one-time code is a quick site")
            try await tier.rebuild(entries: entries, session: SessionGrant(AuthGrant(context: nil)))
            let nbk = try await tier.fill(site: "banking.northbank.com.au")?.withCodes
            check(nbk?.exact.map(\.username) == ["aj"], "code fill: only the login with a code is offered")
            let gh = try await tier.fill(site: "github.com")?.withCodes
            check(gh?.exact.count == 1 && gh.map { FillLabel.title($0.exact[0], codes: true) } == "aj@example.com",
                  "code fill: a standalone code is found and named by its account")
            let at59 = Date(timeIntervalSince1970: 59)
            check(OneTimeCode.now(nbk?.exact.first?.totp, at: at59) == "287082", "the filled code is the RFC 6238 code (6 digits)")
            check(OneTimeCode.now(nil) == nil, "no code for a login without one")
            let pp = try await tier.fill(site: "pieces.example")
            check(pp?.exact.first?.totp?.isPiece == true && pp?.withCodes.exact.count == 1 && OneTimeCode.now(piece) == nil,
                  "code fill: a piece of a code is offered for a code field, and fills nothing (the code shows on another device)")
        }

        // The identity the app copies for the AutoFill code sheet (`IdentityLoader.share`):
        // the same key loads from the copy; never made there; gone when the app's is.
        do {
            let app = MemorySecrets(), ext = MemorySecrets()
            check(IdentityLoader.load(ext) == nil, "code sheet: no identity until the app shares one, and none is made")
            guard case .ready(let id, _) = IdentityLoader.loadOrCreate(app, vaultHere: false) else {
                check(false, "code sheet: an identity is made"); return
            }
            IdentityLoader.share(app, to: ext)
            check((try? IdentityLoader.load(ext)?.publicKey()) == (try? id.publicKey()),
                  "code sheet: the shared copy is this device's identity")
            for a in [IdentityLoader.enclaveAccount, IdentityLoader.softwareAccount, IdentityLoader.pqAccount] { app.delete(a) }
            IdentityLoader.share(app, to: ext)
            check(IdentityLoader.load(ext) == nil, "code sheet: the copy goes when the app's identity does")
        }

        // Passkeys in the extensions (SPEC 6.13): saved while locked, signed in
        // with one check, never seen by password fill.
        do {
            final class Proposed: @unchecked Sendable { var entries: [Entry] = [] }
            let auth = CountingAuth()
            let tier = QuickTier(url: tmp.appendingPathComponent("passkey-quick.bin"), key: SoftwareQuickKey(), auth: auth)
            try await tier.rebuild(entries: [EntryList.new(site: "example.com", username: "jo", password: "pw")],
                                   session: SessionGrant(AuthGrant(context: nil)))
            let proposed = Proposed()
            var before = auth.count
            let pk = try await tier.createPasskey(rpId: "Login.Example.com", userName: "jo", userHandle: Data("u1".utf8),
                                                  excluded: []) { proposed.entries.append($0) }
            let made = proposed.entries.first
            check(auth.count == before + 1 && proposed.entries.count == 1 && made?.passkey == pk && made?.password == ""
                  && made?.host == "login.example.com" && made?.username == "jo" && made?.quick == true,
                  "save a passkey: one check, proposed as its own entry with no password")
            check(QuickTier.quickSites([made!]) == 1, "a passkey alone is a quick site")

            let cdh = Data(SHA256.hash(data: Data("{\"type\":\"webauthn.create\"}".utf8)))
            let reg = try PasskeyAnswer.registration(pk, clientDataHash: cdh)
            check(reg.relyingParty == "login.example.com" && reg.credentialID == pk.credentialId && reg.clientDataHash == cdh
                  && !reg.attestationObject.isEmpty, "the registration answer names the site and the new passkey")

            before = auth.count
            let found = try await tier.passkeys(rpId: "login.example.com", allow: [])
            check(found == [pk] && auth.count == before + 1, "sign in: one check finds the passkey for its site")
            check(try await tier.passkeys(rpId: "example.com", allow: []).isEmpty, "never for another rpId, even in the same slot")
            check(try await tier.passkeys(rpId: "login.example.com", allow: [Data([1, 2])]).isEmpty, "the site's allow list is honoured")

            // Alternate sites (SPEC.md 6.32).
            let hot = EntryList.new(site: "live.com", username: "aj@hotmail.com", password: "pw")
            check(EntryList.addingAltSite(hot, "https://login.microsoftonline.com/x")?.altHosts == ["microsoftonline.com"]
                  && EntryList.addingAltSite(hot, "account.live.com") == nil && EntryList.addingAltSite(hot, "not a site") == nil,
                  "alternate site: added as its site; never the login's own, never what is no site")
            var hot2 = EntryList.addingAltSite(hot, "login.microsoftonline.com")!
            check(EntryList.addingAltSite(hot2, "microsoftonline.com") == nil && hot2.updatedAt > hot.updatedAt,
                  "alternate site: once only, and the login is newer for it")
            hot2.quick = true
            check(EntryList.altSites(typed: " Microsoft.com, https://login.microsoftonline.com/a live.com ,,", host: "live.com")
                  == ["microsoft.com", "microsoftonline.com"] && EntryList.altSitesText(hot2) == "microsoftonline.com",
                  "alternate sites as Edit types and shows them")
            check(QuickTier.order([hot2]) != QuickTier.order([{ var h = hot2; h.altHosts = []; return h }()]),
                  "alternate site: a change of them is a new quick store")
            let altTier = QuickTier(url: tmp.appendingPathComponent("alt-quick.bin"), key: SoftwareQuickKey(), auth: auth)
            try await altTier.rebuild(entries: [hot2], session: SessionGrant(AuthGrant(context: nil)))
            let onAlt = try await altTier.fill(site: "login.microsoftonline.com")
            check(onAlt?.exact.map(\.site) == ["live.com"] && onAlt?.exact.first?.username == "aj@hotmail.com",
                  "alternate site: AutoFill on it finds the login, named by the site it is saved for")
            let gotAlt: [Credential] = try await altTier.get(site: "login.microsoftonline.com") ?? []
            check(gotAlt.map(\.home) == ["live.com"] && gotAlt.first.map { BrowserRequests.credential($0)["site"] as? String } == "live.com",
                  "alternate site: the browser's Get carries the login's own site")
            check((try await altTier.fill(site: "microsoftonline.com.evil.example"))?.exact.isEmpty == true,
                  "alternate site: no other site gets it")

            // "Vulti…" on a sign-in that takes either: both under one check.
            before = auth.count
            let both = try await tier.signIn(rpId: "login.example.com", allow: [], site: "login.example.com")
            check(both.passkeys == [pk] && both.logins.map(\.username) == ["jo"] && auth.count == before + 1,
                  "sign in, no passkey picked: one check finds the passkey and the page's saved logins")
            check(both.onlyLogin == nil, "a passkey and a password: the person picks, nothing at once")
            let alone = try await tier.signIn(rpId: "login.example.com", allow: [], site: "other.example.org")
            check(alone.passkeys == [pk] && alone.logins.map(\.username) == ["jo"],
                  "a page on another domain: the logins of the site its passkey is for, none of a third site")
            let none = try await tier.signIn(rpId: "example.com", allow: [], site: "example.com")
            check(none.passkeys.isEmpty && none.onlyLogin?.username == "jo", "no passkey for that rpId: the one saved login")

            let getHash = Data(SHA256.hash(data: Data("{\"type\":\"webauthn.get\"}".utf8)))
            let a = try PasskeyAnswer.assertion(found[0], clientDataHash: getHash)
            let spki = try passkeyRegister(passkey: pk, clientDataHash: cdh).publicKeySpki
            let pub = try P256.Signing.PublicKey(derRepresentation: spki)
            let sig = try P256.Signing.ECDSASignature(derRepresentation: a.signature)
            check(pub.isValidSignature(sig, for: a.authenticatorData + getHash) && a.userHandle == Data("u1".utf8)
                  && a.relyingParty == "login.example.com" && a.credentialID == pk.credentialId,
                  "the sign-in signature verifies with CryptoKit against the registered key")

            let fill = try await tier.fill(site: "login.example.com")
            check(fill?.exact.map(\.password) == ["pw"], "password fill never shows the passkey as a login")
            let got = try await tier.get(site: "example.com") ?? []
            check(got.map(\.password) == ["pw"] && got.allSatisfy { $0.passkey == nil }, "Get never hands out a passkey")

            let again = await thrown {
                _ = try await tier.createPasskey(rpId: "login.example.com", userName: "jo", userHandle: Data("u1".utf8),
                                                 excluded: [pk.credentialId]) { proposed.entries.append($0) }
            }
            check(again is PasskeyExists && proposed.entries.count == 1, "the site already has this passkey: nothing new is made")
            check(passkeyIdentities(entries: [made!]).map(\.rpId) == ["login.example.com"]
                  && PasskeyList.identity(passkeyIdentities(entries: [made!])[0]).relyingPartyIdentifier == "login.example.com",
                  "the passkey is what gets listed with the system")
        }

        print("-- One-time codes listed with the system")
        do {
            func t(_ secret: String, piece: UInt8 = 0, fixed: Bool = false) -> Totp {
                Totp(secret: secret, issuer: "", account: "", digits: 6, period: 30, algorithm: .sha1,
                     piece: piece, alone: false, fixed: fixed)
            }
            func e(_ host: String, _ user: String, _ totp: Totp?, quick: Bool = true, deleted: Bool = false) -> Entry {
                var x = Entry(id: UUID().uuidString, host: host, username: user, password: "pw", notes: "", quick: quick,
                              createdAt: 1, updatedAt: 1, deleted: deleted)
                x.totp = totp
                return x
            }
            let listed = PasskeyList.codeLogins([
                e("https://x.com/login", "aj", t("JBSWY3DPEHPK3PXP")),
                e("x.com", "aj", t("PIECE", piece: 2)),
                e("bank.com", "jo", t("JBSWY3DPEHPK3PXP", piece: 1)),
                e("plain.com", "jo", nil),
                e("shared.com", "jo", t("")),
                e("card.com", "jo", t("123", fixed: true)),
                e("away.com", "jo", t("JBSWY3DPEHPK3PXP"), quick: false),
                e("gone.com", "jo", t("JBSWY3DPEHPK3PXP"), deleted: true),
            ])
            check(listed.map { "\($0.host) \($0.username)" } == ["bank.com jo", "x.com aj"],
                  "codes listed: quick live logins with a code or a piece, each site and name once; no owner marker, CVV, away or deleted")
            // One suggestion per site: the system names a single login above the keyboard.
            let logins = [(host: "one.com", username: "solo"), (host: "two.com", username: "ann"), (host: "two.com", username: "bob"),
                          (host: "three.com", username: "cy"), (host: "three.com", username: ""), (host: "four.com", username: "")]
            func names(_ picked: [String: String]) -> [String] {
                PasskeyList.codeLabels(logins, picked: picked).map { "\($0.host)=\($0.label)" }
            }
            check(names([:]) == ["four.com=four.com", "one.com=solo", "three.com=three.com", "two.com=two.com"],
                  "code suggestion: a site's only login is named; with several, the site itself, never a guess")
            check(names(["two.com": "bob", "three.com": "gone", "one.com": "other"])
                  == ["four.com=four.com", "one.com=solo", "three.com=three.com", "two.com=bob"],
                  "code suggestion: with several, the one last signed in with; a pick no longer among them is dropped")
        }

        print("-- Get rate limit")
        // GetThrottle.swift: 5 misses then one every 10 minutes; 30 finds then
        // one every 2 minutes; the boot clock, so a restart refills nothing.
        final class FakeClock: @unchecked Sendable { var t = 1000.0 }
        let clock = FakeClock()
        let secrets = MemorySecrets()
        let limit = GetThrottle(secrets: secrets, clock: { clock.t })
        func refused() -> Int? { do { try limit.check(); return nil } catch { return (error as? GetThrottled)?.seconds } }
        for _ in 0..<5 { try limit.check(); limit.record(found: false) }
        check(refused() == 600, "after 5 lookups that found nothing, Get is refused for 10 minutes")
        limit.record(found: true)
        check(refused() != nil, "a find does not give the misses back")
        clock.t += 599
        check((1...2).contains(refused() ?? 0), "the wait counts down")
        clock.t += 1
        check(refused() == nil, "after 10 minutes one more lookup may run")
        limit.record(found: false)
        clock.t = 5 // the boot clock starts again: a restart
        check(refused() == 600, "a restart refills nothing: the wait starts again")
        check((try? GetThrottle(secrets: secrets, clock: { clock.t }).check()) == nil, "the app and its extension count together")
        clock.t += 86_400
        for _ in 0..<30 { try limit.check(); limit.record(found: true) }
        check(refused() == 120, "after 30 finds, Get is refused for 2 minutes")
        check(GetThrottled(seconds: 30).errorDescription == "Too many tries. Wait a minute."
              && GetThrottled(seconds: 541).errorDescription == "Too many tries. Wait 10 minutes.", "the refusal says how long")

        // The core's rule and the Swift there was: the same state and wait, whatever is kept.
        var state: GetLimit?, now = 100.0, same = true
        for i in 0..<2000 {
            now += [0, 1, 119.5, 600, 5000, -300][i * 7 % 6]
            let t = getTurn(stored: state, now: now), b = GetThrottleBefore.turn(state, now)
            same = same && t == b && getRefused(stored: state, now: now) == GetThrottleBefore.refused(state, now)
                && getUsed(stored: state, now: now, found: i % 3 == 0) == GetThrottleBefore.used(state, now, i % 3 == 0)
            state = i % 5 == 0 ? getRefused(stored: state, now: now) ?? t.state : getUsed(stored: state, now: now, found: i % 3 == 0)
        }
        check(same, "the core's rule and the Swift one refuse alike")

        // Through the quick tier: refused before the user check.
        let auth = CountingAuth()
        let tier = QuickTier(url: tmp.appendingPathComponent("limit-quick.bin"), key: SoftwareQuickKey(), auth: auth,
                             throttle: GetThrottle(secrets: MemorySecrets(), clock: { 0 }))
        for i in 0..<5 { _ = try await tier.find(site: "nothing\(i).example") }
        let asked = auth.count
        let stopped = await thrown { _ = try await tier.find(site: "nothing6.example") } is GetThrottled
        check(stopped && auth.count == asked, "the sixth miss in a row is refused without asking for Face ID")
    }
}
