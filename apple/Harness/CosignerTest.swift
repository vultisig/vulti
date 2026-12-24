import Foundation

// Co-signers (docs/SPEC.md 6.35, Cosigner.swift): a watch is added by the
// Mac and the phone with no key change, then helps the Pixel unlock and
// show a 2FA code with nothing done on it; it answers nothing when it is
// not near or not in front, nor for another vault; a device that does not
// know it refuses its answer; after a key change it comes back from parts
// sealed to it, which no owner device can open.
//
//   VultiHarness --cosigner
enum CosignerTest {
    /// The watch's conditions, set by the test.
    final class Conditions: CosignConditions, @unchecked Sendable {
        var front = true
        var near: String? = "uwb"
        var foreground: Bool { front }
        func near(_ ch: SecureChannel, asker: UInt8) async -> String? { near }
    }

    /// A pinned session between owner device `owner` (as host) and the
    /// co-signer, as automatic sync opens one; the co-signer serves it.
    static func session(owner: Device, watch: Device, store: CosignerStore, vaultKey: Data, conditions: Conditions)
        async throws -> (ch: SecureChannel, server: HostServer) {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        let state = store.find(vaultKey: vaultKey)!
        let ownerId = state.owners.first { Pin.same($0.value, owner.pin) }!.key
        let offer = try server.offer(.sync, identity: owner.identity, allowedPeers: [watch.pin], admits: { _ in true })
        let qr = server.shareQRText(offer)
        let bare = (try? splitQr(text: qr))?.qr ?? qr
        Task {
            let info = try readOffer(qr: bare)
            let r = try SessionResponder(qr: bare, identity: watch.identity, allowedPeers: Array(state.owners.values))
            let ch = try await HostConnector.connect(locator: FixedHosts(hosts: [("o", ep(p))]), sid: info.sessionId,
                                                     response: r.response(), complete: { try r.complete(finishMessage: $0) })
            await CosignerServe.run(ch, vaultKey: vaultKey, asker: ownerId, store: store, conditions: conditions)
        }
        let ch = try await withTimeout(10) { try await offer.accept() }
        return (ch, server)
    }

    static func run() async throws {
        let mac = Device("Cosign Mac"), phone = Device("Cosign Phone"), pixel = Device("Cosign Pixel"), watch = Device("Cosign Watch")
        let vault = "cosign"
        try await setUp(vault, host: mac, guests: [phone, pixel])
        let watchStore = CosignerStore(secrets: MemorySecrets())
        // Each device unlocks once, as in use: that writes the roster kept beside its main vault.
        try await unlock(host: mac, guest: pixel, vault: vault).lock()

        // A login with a 2FA code, saved by an unlocked pair.
        let pair = try await unlock(host: mac, guest: phone, vault: vault)
        var login = Entry(id: UUID().uuidString, host: "bank.com", username: "al", password: "pw1", notes: "", quick: true,
                          createdAt: VaultOps.now(), updatedAt: VaultOps.now(), deleted: false)
        login.totp = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Bank", account: "al")
        try await pair.host.save(login)
        let entries = await pair.host.session.contents.entries
        let unlocked = pair.host.session.unlocked
        let decoy = await pair.host.session.contents.decoy.flatMap { try? Vault.fromBytes(bytes: $0.vault) }
        pair.lock()

        // Adding: the Mac's unlock QR for the phone, then its co-signer QR for the watch.
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        let loc = FixedHosts(hosts: [("Cosign Mac", ep(p))])
        let qr1 = OneShot<String>(), qr2 = OneShot<String>()
        let macStored = try mac.find(vault).vault!
        let host = Task {
            try await CosignHost.run(server: server, identity: mac.identity, stored: macStored, name: mac.name,
                                     decoy: decoy, entries: entries, unlocked: unlocked, kept: [],
                                     showOtherQR: { qr1.resolve($0) }, showQR: { qr2.resolve($0) })
        }
        let other = Task { () -> CosignerEntry in
            let s = try splitQr(text: try await qr1.wait())
            let st = try phone.find(s.vaultName).vault!
            let a = try await UnlockGuest.answer(qr: s.qr, identity: phone.identity, stored: st, name: phone.name,
                                                 locator: loc, approve: { _ in true }, rename: nil,
                                                 cosign: { _ in true })
            guard case .cosignerAdded(let e) = a else { throw ProtocolError.unexpected("not a co-signer") }
            return e
        }
        let joined = Task {
            let text = try await qr2.wait()
            check((try? splitQr(text: text))?.vaultName ?? "" != "cosign", "cosigner: the co-signer's code names no vault")
            return try await CosignJoin.run(qr: text, identity: watch.identity, name: watch.name, store: watchStore, connect: {
                try await HostConnector.connect(locator: loc, sid: $0, response: $1, complete: $2)
            })
        }
        let added = try await withTimeout(30) { try await host.value }
        let survivorEntry = try await withTimeout(10) { try await other.value }
        let state = try await withTimeout(10) { try await joined.value }
        server.stop()
        check(added.entry.id == 6 && state.id == 6 && survivorEntry == added.entry, "cosigner: the watch is co-signer 6 on all three")
        check(added.entry.name == watch.name && Pin.same(added.entry.pin, watch.pin), "cosigner: its name and pin are kept")
        check(state.epoch == macStored.share.epoch(), "cosigner: no key change")
        check(state.share.members() == Data([1, 2, 3]), "cosigner: it is no member")
        let realChallenge = try macStored.vault.unlockChallenge()
        check(state.challenges.count == 2 && state.challenges.contains(realChallenge),
              "cosigner: it answers the vault's and the decoy's challenges")
        check(state.pieces.count == 1 && state.pieces.values.first?.issuer == "" && state.pieces.values.first?.account == "",
              "cosigner: one code piece, naming no site")
        let still = await thrown { try await unlock(host: mac, guest: phone, vault: vault).lock() }
        check(still == nil, "cosigner: the Mac and the phone still unlock together")
        // The Mac and the phone keep it (the app does so at the end); the Pixel hears of it.
        for d in [mac, phone] {
            if let m = CosignerBook.merge(d.store.main.keptCosigners(), [added.entry]) { d.store.main.keepCosigners(m) }
        }
        check(pixel.store.main.hearCosign(mac.store.main.cosignFields()) && pixel.store.main.keptCosigners() == [added.entry]
              && pixel.store.main.cosignerPins() == [added.entry.pin],
              "cosigner: the Pixel hears of it from the Mac")
        check(!pixel.store.main.hearCosign(phone.store.main.cosignFields()), "cosigner: the same news twice changes nothing")

        // The Pixel, locked, unlocks with the watch: nothing done on the watch.
        let cond = Conditions()
        let pixelStored = try pixel.find(vault).vault!
        let (ch, s1) = try await session(owner: pixel, watch: watch, store: watchStore, vaultKey: pixelStored.vaultPublicKey,
                                         conditions: cond)
        defer { s1.stop() }
        let got = await CosignAsk.unlock([(6, ch)], stored: pixelStored, home: pixel.store.main.mainMark)
        check(got?.cosigner == 6 && got?.near == "uwb", "cosigner: the Pixel unlocks with the watch")
        // [R6] The ask names the home, not what is opened in it: the decoy's unlock says the real vault's
        // mark, as the vault's own does, so the co-signer cannot tell the two apart by it.
        if let decoy = try pixel.find("not the name").vault, let home = pixel.store.main.mainMark,
           let dc = try? decoy.vault.unlockChallenge(), let rc = try? pixelStored.vault.unlockChallenge() {
            let decoyMark = ShareOps.mark(try decoy.vault.toBytes())
            let forDecoy = CosignAsk.unlockAsk(id: "d", challenge: dc, stored: decoy, home: home)
            let forReal = CosignAsk.unlockAsk(id: "r", challenge: rc, stored: pixelStored, home: home)
            check(decoy.isDecoy && decoyMark != home && forDecoy["mark"] as? String == home && forReal["mark"] as? String == home,
                  "[R6] cosign_unlock for a decoy unlock carries the home's real vault's mark (\(forDecoy["mark"] as? String == decoyMark ? "the decoy's" : "the home's"))")
            check(CosignAsk.unlockAsk(id: "n", challenge: dc, stored: decoy, home: nil)["mark"] as? String == decoyMark,
                  "[R6] only a home with no vault's public bytes says the opened vault's own")
        } else { check(false, "[R6] the Pixel has a decoy vault and its home's mark") }

        // Not near, or not in front: no answer, and the QR after 3 s.
        cond.near = nil
        check(await CosignAsk.unlock([(6, ch)], stored: pixelStored, home: pixel.store.main.mainMark, wait: 2) == nil, "cosigner: not near, no answer")
        cond.near = "ble"; cond.front = false
        check(await CosignAsk.unlock([(6, ch)], stored: pixelStored, home: pixel.store.main.mainMark, wait: 2) == nil, "cosigner: not in front, no answer")
        cond.front = true

        // Another vault's challenge: refused.
        let stranger = Device("Cosign Stranger"), other2 = Device("Cosign Other"), other3 = Device("Cosign Third")
        try await setUp("elsewhere", host: stranger, guests: [other2, other3])
        var strangerStored = try stranger.find("elsewhere").vault!
        strangerStored.share = try shareWithCosigner(share: strangerStored.share, id: 6)
        check(await CosignAsk.unlock([(6, ch)], stored: strangerStored, home: stranger.store.main.mainMark, wait: 2) == nil,
              "cosigner: it answers no other vault's challenge")

        // A 2FA code: the Pixel's piece and the watch's.
        let mine = try unlocked.codePieces(entries: entries, me: pixelStored.deviceId).first { $0.host == "bank.com" }!.totp!
        let code = await CosignAsk.code([(6, ch)], entry: entries.first { $0.host == "bank.com" }!.id, mine: mine)
        check(code?.totp.secret == login.totp?.secret, "cosigner: the Pixel shows the whole code with the watch's piece")

        // After a key change (Add device): parts sealed to the watch bring it back.
        let lost = Device("Cosign New")
        _ = try await addDevice(host: mac, typed: vault, survivor: phone, newPhone: lost)
        let macNew = try mac.find(vault).vault!, phoneNew = try phone.find(vault).vault!
        check(macNew.share.epoch() > state.epoch, "cosigner: Add device changed the keys")
        let seeds: [UInt8: Data] = [6: newEnrollSeed()]
        let parts = [macNew.deviceId, phoneNew.deviceId]
        let a = CosignAfterKeyChange.parts(newShare: macNew.share, participants: parts, seeds: seeds, cosigners: [added.entry])
        let b = CosignAfterKeyChange.parts(newShare: phoneNew.share, participants: parts, seeds: seeds, cosigners: [added.entry])
        let waiting = CosignAfterKeyChange.waiting(newShare: macNew.share, mine: a, theirs: b,
                                                   owners: macNew.roster.filter { macNew.deviceIds.contains($0.key) },
                                                   names: macNew.names.all)
        check(waiting[6]?.parts.count == 2, "cosigner: both parts wait for the watch")
        mac.store.main.keepCosignWaiting(waiting)
        check(pixel.store.main.hearCosign(mac.store.main.cosignFields()) && pixel.store.main.keptCosignWaiting()[6] != nil,
              "cosigner: the parts are gossiped to the Pixel")
        // The Pixel was left out of Add device; the phone, which took part, meets the watch and hands them over.
        let w = waiting[6]!
        let (ch2, s2) = try await session(owner: phone, watch: watch, store: watchStore, vaultKey: phoneNew.vaultPublicKey,
                                          conditions: cond)
        defer { s2.stop() }
        let enroll = CosignEnrollMessage(id: 6, publicShares: w.publicShares, parts: w.parts,
                                         challenges: state.challenges, owners: w.owners, names: w.names, vaultKey: w.vaultKey)
        try ch2.send(enroll.json)
        let saved = try await withTimeout(10) { try await ch2.next { $0.t == "cosign_saved" || $0.t == "cosign_refused" } }
        check(saved.t == "cosign_saved" && watchStore.find(vaultKey: phoneNew.vaultPublicKey)?.epoch == macNew.share.epoch(),
              "cosigner: the watch takes its new share with no question")
        check(watchStore.find(vaultKey: phoneNew.vaultPublicKey)?.pieces.count == 1, "cosigner: its pieces stay")
        let again = await CosignAsk.unlock([(6, ch2)], stored: phoneNew, home: phone.store.main.mainMark)
        check(again != nil, "cosigner: after the key change it helps unlock again")
        // An old enroll (same epoch) is refused.
        try ch2.send(enroll.json)
        let refused = try await withTimeout(10) { try await ch2.next { $0.t == "cosign_saved" || $0.t == "cosign_refused" } }
        check(refused.t == "cosign_refused", "cosigner: the same key change is not taken twice, and the session stays")
        // No owner device can open a part.
        check((try? openEnrollPart(key: SoftwareDeviceKey(raw: Wire.random(32)), ownKey: Data(), sealed: w.parts[0])) == nil,
              "cosigner: another key opens no part")
    }
}
