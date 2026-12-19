// The quick tier as the extensions use it: AutoFill lookups, one-time codes,
// passkeys, and the Get rate limit.
import CryptoKit
import Foundation

enum FillTest {
    static func run() async throws {
        print("-- AutoFill: lookups, one-time codes, passkeys")
        // AutoFill lookup: exact site first; similar sites (same name) only as a
        // fallback, under one user check.
        do {
            let auth = CountingAuth()
            let tier = QuickTier(url: tmp.appendingPathComponent("fill-quick.bin"), key: SoftwareQuickKey(), auth: auth)
            try await tier.rebuild(entries: [
                EntryList.new(site: "westpac.com.au", username: "jp", password: "wbc"),
                EntryList.new(site: "github.com", username: "me", password: "gh"),
                EntryList.new(site: "github.io", username: "pages", password: "ghio"),
            ], session: SessionGrant(AuthGrant(context: nil)))
            let before = auth.count
            let wbc = try await tier.fill(site: "https://banking.westpac.com.au/wbc/banking/handler")
            check(wbc?.exact.map(\.username) == ["jp"] && wbc?.similar.isEmpty == true && auth.count == before + 1,
                  "fill: banking.westpac.com.au finds the login saved for westpac.com.au, one check")
            let net = try await tier.fill(site: "westpac.net")
            check(net?.exact.isEmpty == true && net?.similar.map(\.site) == ["westpac.com.au"] && auth.count == before + 2,
                  "fill: another westpac site gets it only as a similar site, with its site shown")
            let gh = try await tier.fill(site: "gist.github.com")
            check(gh?.exact.map(\.username) == ["me"] && gh?.similar.isEmpty == true, "fill: an exact match hides similar sites")
            let none = try await tier.fill(site: "example.org")
            check(none?.exact.isEmpty == true && none?.similar.isEmpty == true, "fill: nothing for an unknown site")
            check(try await tier.find(site: "westpac")?.map(\.site) == ["westpac.com.au"], "a typed bare name finds the site")
            check(Sites.siteName("westpac.com.au") == "westpac" && Sites.siteName("10.0.0.1") == nil
                  && Sites.siteName("[::1]") == nil, "site names, none for IP addresses")
        }

        // AutoFill of one-time codes: only logins with a code, a standalone code
        // counts as a quick site, and the filled code is the current RFC 6238 one.
        do {
            let auth = CountingAuth()
            let tier = QuickTier(url: tmp.appendingPathComponent("otp-quick.bin"), key: SoftwareQuickKey(), auth: auth)
            // Fill has a code only for one kept on one device ("Code on one
            // device"); a piece needs a second device (SPEC.md 6.23).
            var rfc = try totpFromSecret(secret: "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", issuer: "Westpac", account: "jp@example.com")
            rfc.alone = true
            var piece = rfc
            piece.alone = false
            piece.piece = 1
            let entries = [
                EntryList.new(site: "westpac.com.au", username: "jp", password: "wbc", totp: rfc),
                EntryList.new(site: "westpac.com.au", username: "joint", password: "wbc2"),
                EntryList.new(site: "github.com", username: "", password: "", totp: rfc),
                EntryList.new(site: "pieces.example", username: "pp", password: "pw", totp: piece),
            ]
            check(QuickTier.quickSites(entries) == 3, "a site with only a one-time code is a quick site")
            try await tier.rebuild(entries: entries, session: SessionGrant(AuthGrant(context: nil)))
            let wbc = try await tier.fill(site: "banking.westpac.com.au")?.withCodes
            check(wbc?.exact.map(\.username) == ["jp"], "code fill: only the login with a code is offered")
            let gh = try await tier.fill(site: "github.com")?.withCodes
            check(gh?.exact.count == 1 && gh.map { FillLabel.title($0.exact[0], codes: true) } == "jp@example.com",
                  "code fill: a standalone code is found and named by its account")
            let at59 = Date(timeIntervalSince1970: 59)
            check(OneTimeCode.now(wbc?.exact.first?.totp, at: at59) == "287082", "the filled code is the RFC 6238 code (6 digits)")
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
            let (id, _) = IdentityLoader.loadOrCreate(app)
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
                e("https://x.com/login", "jp", t("JBSWY3DPEHPK3PXP")),
                e("x.com", "jp", t("PIECE", piece: 2)),
                e("bank.com", "jo", t("JBSWY3DPEHPK3PXP", piece: 1)),
                e("plain.com", "jo", nil),
                e("shared.com", "jo", t("")),
                e("card.com", "jo", t("123", fixed: true)),
                e("away.com", "jo", t("JBSWY3DPEHPK3PXP"), quick: false),
                e("gone.com", "jo", t("JBSWY3DPEHPK3PXP"), deleted: true),
            ])
            check(listed.map { "\($0.host) \($0.username)" } == ["bank.com jo", "x.com jp"],
                  "codes listed: quick live logins with a code or a piece, each site and name once; no owner marker, CVV, away or deleted")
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
