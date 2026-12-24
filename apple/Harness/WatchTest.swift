import CryptoKit
import Foundation

// A watch as a co-signer over its phone's link (docs/APP-PROTOCOL.md "A
// watch and its phone", CosignWatch.swift, CosignPhone.swift), with memory
// in place of WatchConnectivity and made-up radios: the iPhone adds it with
// the Mac, it helps the iPhone unlock and show a 2FA code while near, and
// answers nothing when it is not. The Mac helps over the link an unlock left open,
// for a phone that proves its vault is open, or after a scan; a phone alone
// with its printed code adds the watch with no other device.
//
//   VultiHarness --watch
enum WatchTest {
    /// Messages to the other side, in order, a little later. Small ones, so
    /// that every session is cut into many.
    final class MemoryLink: MessageLink, @unchecked Sendable {
        let maxMessage = 1500
        weak var to: WatchLink?
        private let lock = NSLock()
        private var _up = true
        private var _count = 0
        private var _lose = 0
        private var _slow = 0.0
        /// Each data message takes this much longer to arrive.
        var slow: Double { get { lock.withLock { _slow } } set { lock.withLock { _slow = newValue } } }
        private var _hold = false
        /// While set, a stream's data waits; offers still go.
        var hold: Bool { get { lock.withLock { _hold } } set { lock.withLock { _hold = newValue } } }
        /// The next offers that go missing, with nothing said of it.
        var lose: Int { get { lock.withLock { _lose } } set { lock.withLock { _lose = newValue } } }
        var up: Bool { get { lock.withLock { _up } } set { lock.withLock { _up = newValue } } }
        var count: Int { lock.withLock { _count } }
        func send(_ message: Data) async throws {
            guard up, let to, message.count <= maxMessage else { throw ProtocolError.closed }
            try? await Task.sleep(nanoseconds: 200_000)
            if message.first == 4, slow > 0 { try? await Task.sleep(nanoseconds: UInt64(slow * 1_000_000_000)) }
            while hold, message.first == 4 { try? await Task.sleep(nanoseconds: 5_000_000) }
            guard lock.withLock({ () -> Bool in _count += 1; if _lose > 0, message.first == 1 { _lose -= 1; return false }; return true }) else { return }
            to.received(message)
        }
    }

    /// Two devices in one room: their distance, and which radios work.
    final class Room: @unchecked Sendable {
        private let lock = NSLock()
        private var _metres = 0.5
        private var _checks = 0
        private var onAir: Set<Data> = []
        private var tokens: Set<Data> = []
        var metres: Double { get { lock.withLock { _metres } } set { lock.withLock { _metres = newValue } } }
        var checks: Int { lock.withLock { _checks } }
        func made(_ t: Data) { lock.withLock { tokens.insert(t); _checks += 1 } }
        func known(_ t: Data) -> Bool { lock.withLock { tokens.contains(t) } }
        func say(_ t: Data) { lock.withLock { _ = onAir.insert(t) } }
        func heard(_ t: Data) -> Bool { lock.withLock { onAir.contains(t) && _metres <= 3 } }
    }

    final class Radio: NearRadio, @unchecked Sendable {
        let room: Room
        var uwb = true, ble = true
        init(_ room: Room) { self.room = room }
        struct Ranging: NearRanging {
            let token = Wire.random(32)
            let room: Room
            func comes(within metres: Double, of peer: Data, for seconds: Double) async -> Bool {
                try? await Task.sleep(nanoseconds: 100_000_000)
                return room.known(peer) && room.metres <= metres
            }
        }
        func ranging() async -> NearRanging? {
            guard uwb else { return nil }
            let r = Ranging(room: room)
            room.made(r.token)
            return r
        }
        func hears(_ token: Data, within seconds: Double) async -> Bool {
            let end = Date().addingTimeInterval(min(seconds, 0.6))
            while Date() < end {
                if ble, room.heard(token) { return true }
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            return false
        }
        func advertise(_ token: Data, for seconds: Double) async -> Bool {
            guard ble else { return false }
            room.say(token)
            return true
        }
    }

    final class Seen: @unchecked Sendable {
        private let lock = NSLock()
        private var _events: [CosignerServe.Event] = []
        private var _front = true
        private var _asked: [String] = []
        func add(_ e: CosignerServe.Event) { lock.withLock { _events.append(e) } }
        func asked(_ s: String) { lock.withLock { _asked.append(s) } }
        var events: [CosignerServe.Event] { lock.withLock { _events } }
        var questions: [String] { lock.withLock { _asked } }
        var front: Bool { get { lock.withLock { _front } } set { lock.withLock { _front = newValue } } }
    }

    static func run() async throws {
        let mac = Device("Watch Mac"), phone = Device("Watch Phone"), pixel = Device("Watch Pixel"), watch = Device("Apple Watch")
        let vault = "wrist"
        try await setUp(vault, host: mac, guests: [phone, pixel])

        let pair = try await unlock(host: mac, guest: phone, vault: vault)
        var login = Entry(id: UUID().uuidString, host: "bank.com", username: "al", password: "pw1", notes: "", quick: true,
                          createdAt: VaultOps.now(), updatedAt: VaultOps.now(), deleted: false)
        login.totp = try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: "Bank", account: "al")
        try await pair.host.save(login)
        let entries = await pair.host.session.contents.entries
        let unlocked = pair.host.session.unlocked
        let decoyVault = await pair.host.session.contents.decoy.flatMap { try? Vault.fromBytes(bytes: $0.vault) }
        pair.lock()

        // The link, the two radios in one room, and both engines.
        let toWatch = MemoryLink(), toPhone = MemoryLink()
        let phoneLink = WatchLink(toWatch), watchLink = WatchLink(toPhone)
        toWatch.to = watchLink; toPhone.to = phoneLink
        let room = Room(), phoneRadio = Radio(room), watchRadio = Radio(room), seen = Seen()
        let joined = OneShot<String>()
        let watchStore = CosignerStore(secrets: MemorySecrets())
        let wrist = CosignWatch(link: watchLink, identity: { watch.identity }, store: watchStore, radio: watchRadio,
                                hooks: CosignWatch.Hooks(ask: { host in seen.asked(host); return "Al's watch" },
                                                         joined: { joined.resolve($0.map { "\($0)" } ?? "") },
                                                         changed: {}, event: { seen.add($0) },
                                                         foreground: { seen.front }))
        let link = try CosignPhone(link: phoneLink, identity: phone.identity, main: phone.store.main, radio: phoneRadio, name: phone.name)
        link.setActive(true)
        watchLink.here()
        try await Task.sleep(nanoseconds: 200_000_000)
        check(link.connected == nil && seen.questions.isEmpty, "watch: with no co-signer the phone offers it nothing")

        // Adding: the iPhone hosts, the Mac scans, the watch gets the offer over the link.
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        link.host(server)
        let qr1 = OneShot<String>()
        let phoneStored = try phone.find(vault).vault!
        let host = Task {
            try await CosignHost.run(server: server, identity: phone.identity, stored: phoneStored, name: phone.name,
                                     decoy: decoyVault, entries: entries, unlocked: unlocked, kept: [],
                                     showOtherQR: { qr1.resolve($0) }, showQR: { link.sendOffer($0) })
        }
        let other = Task { () -> CosignerEntry in
            let s = try splitQr(text: try await qr1.wait())
            let a = try await UnlockGuest.answer(qr: s.qr, identity: mac.identity, stored: try mac.find(vault).vault!, name: mac.name,
                                                 locator: FixedHosts(hosts: [("phone", ep(p))]), approve: { _ in true }, rename: nil,
                                                 cosign: { _ in true })
            guard case .cosignerAdded(let e) = a else { throw ProtocolError.unexpected("not a co-signer") }
            return e
        }
        let added = try await withTimeout(30) { try await host.value }.entry
        let onMac = try await withTimeout(10) { try await other.value }
        let joinError = try await withTimeout(10) { try await joined.wait() }
        check(joinError == "", "watch: joined over the phone's link")
        check(seen.questions == [phone.name], "watch: it asks once, naming the phone")
        check(added == onMac && added.name == "Al's watch" && added.pin == watch.pin, "watch: the phone and the Mac keep the same co-signer")
        let state = watchStore.find(vaultKey: phoneStored.vaultPublicKey)
        check(state?.id == 6 && state?.partPublic == added.key, "watch: parts are sealed to the watch's own key")
        check(toWatch.count > 5 && toPhone.count > 5, "watch: sessions are cut into messages the link takes")
        link.host(nil)
        server.stop()
        phone.store.main.keepCosigners([added])

        // A session, and the radios tried once.
        watchLink.here()
        check(await eventually { link.connected == 6 && wrist.connected }, "watch: the phone and the watch app open a pinned session")
        check(await eventually { room.checks >= 2 }, "watch: the first session tries the radios")

        // Unlock with the watch.
        let started = Date()
        let got = await link.unlock(phoneStored)
        check(got?.cosigner == added && got?.near == "uwb", "watch: the phone unlocks with the watch, near by UWB")
        check(Date().timeIntervalSince(started) < Cosign.wait, "watch: inside three seconds")
        check(got.map { (try? $0.unlocked.codePieces(entries: entries, me: phoneStored.deviceId))?.isEmpty == false } == true,
              "watch: the vault it opened is this one")
        check(await eventually { seen.events == [.unlocked(asker: phoneStored.deviceId)] }, "watch: its screen says it helped")

        // The decoy vault: asked the same way, so nobody at the phone sees a difference.
        let decoyStored = try phone.find("not the name").vault!
        check(decoyStored.isDecoy, "watch: another name opens the decoy vault")
        check(link.candidates(decoyStored) == [added], "watch: it is asked for the decoy vault too")
        check(await link.unlock(decoyStored) != nil, "watch: and opens it")

        // Far: no answer. With UWB on both, Bluetooth does not stand in for it.
        room.metres = 3.2
        check(await link.unlock(phoneStored) == nil && seen.events.last == .refused(asker: phoneStored.deviceId, reason: "far"),
              "watch: at 3.2 m it does not answer")
        room.metres = 0.5
        watchRadio.uwb = false
        check(await link.unlock(phoneStored)?.near == "ble", "watch: without UWB it hears the phone's Bluetooth token")
        room.metres = 9
        check(await link.unlock(phoneStored) == nil, "watch: a Bluetooth token too far off does not count")
        room.metres = 0.5; phoneRadio.ble = false
        check(await link.unlock(phoneStored) == nil, "watch: with no radio at all it is far, whatever the link says")
        phoneRadio.ble = true; watchRadio.uwb = true
        seen.front = false
        check(await link.unlock(phoneStored) == nil && seen.events.last == .refused(asker: phoneStored.deviceId, reason: "locked"),
              "watch: not showing Vulti, no answer")
        seen.front = true

        // A 2FA code from a locked Get, which gives a piece and no entry id.
        link.sendPieces(unlocked, entries: entries, me: phoneStored.deviceId)
        let mine = try unlocked.codePieces(entries: entries, me: phoneStored.deviceId).first { $0.host == "bank.com" }!.totp!
        check(link.canGive(mine) == "Al's watch", "watch: the phone knows which code to ask for by its own piece")
        let code = await link.code(mine)
        check(code?.totp.secret == login.totp?.secret && code?.cosigner == "Al's watch", "watch: the whole code, with the watch's piece")
        check(link.canGive(login.totp!) == nil, "watch: a whole code is not asked for")

        // The link drops and comes back.
        toWatch.up = false; toPhone.up = false
        link.setActive(false); wrist.close()
        check(await link.unlock(phoneStored) == nil, "watch: out of reach, no answer")
        toWatch.up = true; toPhone.up = true
        link.setActive(true)
        check(await eventually { link.connected == 6 }, "watch: back in reach, a session again")
        check(await link.unlock(phoneStored) != nil, "watch: and it helps again")

        // An offer that is lost, or answered too late: another follows, with nothing done.
        link.setActive(false); wrist.close()
        link.offerWait = 0.3
        toWatch.lose = 1
        link.setActive(true)
        check(await eventually { toWatch.lose == 0 && link.connected == 6 }, "watch: a lost offer is made again by itself")
        // Long enough again for a busy Mac to answer an offer in.
        link.offerWait = 8
        wrist.close()
        check(await eventually { link.connected == 6 && wrist.connected }, "watch: a session that ends while both are in front opens again")

        // The watch app leaves the screen while a session is opening: the phone has it
        // already (it sent `finish`), the watch not yet. The phone is told all the same,
        // so it is not left with a session the watch does not have, and offers again.
        link.offerWait = 3
        wrist.close()
        check(await eventually { link.connected == nil }, "watch: the phone hears that the watch's session ended")
        toWatch.slow = 0.7
        check(await eventually { link.connected == 6 }, "watch: the phone has its next session")
        let half = !wrist.connected
        wrist.close()
        toWatch.slow = 0
        check(half, "watch: (the watch was still opening it)")
        check(await eventually { link.connected == 6 && wrist.connected },
              "watch: a watch app that leaves the screen while a session opens leaves the phone no half-open session: one opens again")
        link.offerWait = 0.3

        // Another vault's owner is not answered.
        let stranger = Device("Watch Stranger")
        let sLink = MemoryLink(), sPhone = WatchLink(sLink)
        sLink.to = watchLink
        let sServer = try HostServer(bonjourName: nil, loopbackOnly: true)
        let sOffer = try sServer.offer(.sync, identity: stranger.identity, allowedPeers: [watch.pin])
        let before = toPhone.count
        sPhone.offer(sOffer.qr, from: "Stranger")
        try await Task.sleep(nanoseconds: 300_000_000)
        check(toPhone.count == before, "watch: an offer from a device that is no owner gets nothing")

        try await overLink(vault, mac: mac, phone: phone)
        try await phoneWatchCode()

        // Stop being a co-signer while a session is opening: the phone has it, the watch has not read its last message yet.
        let helping = watchStore.find(vaultKey: phoneStored.vaultPublicKey)!
        link.setActive(false); wrist.close()
        check(await eventually { link.connected == nil && !wrist.connected }, "watch: no session")
        toWatch.hold = true
        link.setActive(true)
        check(await eventually { link.connected == 6 } && !wrist.connected, "watch: the phone has the session before the watch does")
        wrist.stop(vaultKey: phoneStored.vaultPublicKey)
        toWatch.hold = false
        check(await eventually { CosignerBook.live(phone.store.main.keptCosigners()).isEmpty }, "watch: stopped while a session was opening, the phone still hears")
        // As it was, for the ordinary case, once that session has ended: while it is open the phone offers no other.
        check(await eventually { link.connected == nil }, "watch: and that session ends")
        try watchStore.save(helping)
        phone.store.main.keepCosigners([added])
        watchLink.here()

        // Stop being a co-signer.
        check(await eventually { link.connected == 6 && wrist.connected }, "watch: still connected")
        wrist.stop(vaultKey: phoneStored.vaultPublicKey)
        check(watchStore.all().isEmpty, "watch: stopping deletes the share")
        check(await eventually { CosignerBook.live(phone.store.main.keptCosigners()).isEmpty }, "watch: and the phone stops asking it")
    }

    /// A watch joining `phone` over its link: what it keeps, once joined.
    private static func wristFor(_ phone: Device, _ watch: Device) throws -> (link: CosignPhone, wrist: CosignWatch, store: CosignerStore) {
        let toWatch = MemoryLink(), toPhone = MemoryLink(), room = Room()
        let phoneLink = WatchLink(toWatch), watchLink = WatchLink(toPhone)
        toWatch.to = watchLink; toPhone.to = phoneLink
        links += [toWatch, toPhone, phoneLink, watchLink]
        let store = CosignerStore(secrets: MemorySecrets())
        let wrist = CosignWatch(link: watchLink, identity: { watch.identity }, store: store, radio: Radio(room),
                                hooks: CosignWatch.Hooks(ask: { _ in watch.name }, joined: { _ in }, changed: { watchLink.here() }, event: { _ in },
                                                         foreground: { true }))
        let link = try CosignPhone(link: phoneLink, identity: phone.identity, main: phone.store.main, radio: Radio(room), name: phone.name)
        link.setActive(true)
        return (link, wrist, store)
    }
    nonisolated(unsafe) private static var links: [AnyObject] = []

    /// Both unlocked by one scan, the link still open: the Mac gives its part with nothing done on it.
    private static func overLink(_ vault: String, mac: Device, phone: Device) async throws {
        let pair = try await unlock(host: phone, guest: mac, vault: vault)
        defer { pair.lock() }
        let stored = pair.host.session.stored, unlocked = pair.host.session.unlocked
        check(await eventually { pair.host.openLinks.count == 1 }, "watch: an unlock leaves a link open")
        let before = mac.store.main.keptCosigners()
        let second = Device("Second Watch")
        let (link, wrist, store) = try wristFor(phone, second)
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        _ = try await server.start()
        link.host(server)
        let entries = await pair.host.session.contents.entries
        let added = try await withTimeout(20) {
            try await CosignHost.run(server: server, identity: phone.identity, stored: stored, name: phone.name, decoy: nil, entries: entries,
                                     unlocked: unlocked, kept: phone.store.main.keptCosigners() + before, links: pair.host.openLinks,
                                     showOtherQR: { _ in check(false, "watch: no scan over an open link") }, showQR: { link.sendOffer($0) })
        }.entry
        check(store.find(vaultKey: stored.vaultPublicKey)?.id == added.id, "watch: added over the open link, with nothing scanned or pressed on the Mac")
        check(await eventually { mac.store.main.keptCosigners().contains(added) }, "watch: and the Mac keeps it")
        check(pair.host.openLinks.count == 1, "watch: the link stays open")

        // Removed on the phone: the Mac hears of it over the link, and at the next one.
        phone.store.main.keepCosigners(CosignerBook.adding(added, to: phone.store.main.keptCosigners()))
        phone.store.main.keepCosigners(CosignerBook.removing(added.id, from: phone.store.main.keptCosigners()))
        pair.host.cosignersChanged()
        func live(_ d: Device) -> Bool { CosignerBook.live(d.store.main.keptCosigners()).contains { $0.id == added.id } }
        check(await eventually { !live(mac) }, "watch: a removal reaches the Mac over the link")
        let news = CosignNews(main: phone.store.main, unlocked: unlocked)
        let mine = CosignNews(main: mac.store.main, unlocked: pair.guest.session.unlocked)
        var forged = CosignerEntry(id: 12, pin: second.pin, key: added.key, name: "Thief", at: Int64(VaultOps.now()) + 9)
        forged.epoch = added.epoch
        let list = try Wire.json(["cosigners": [forged.json]])
        check(!mine.hear(["t": "cosigners", "list": Wire.b64(list), "proof": Wire.b64(Data(repeating: 0, count: 32))])
              && !mine.hear(["t": "cosigners", "list": Wire.b64(list), "proof": news.message()!["proof"]!])
              && !mac.store.main.keptCosigners().contains { $0.id == 12 },
              "watch: a device that is not unlocked cannot add a co-signer to the Mac's list")

        // The Mac's side alone: a phone whose vault is not open gets nothing.
        let macStored = pair.guest.session.stored, kept = Box<Int>()
        func help() -> CosignLinkHelp? { CosignLinkHelp(stored: macStored, unlocked: pair.guest.session.unlocked, host: stored.deviceId) { _ in kept.value = 1 } }
        let key = P256.KeyAgreement.PrivateKey().publicKey.x963Representation, seed = newEnrollSeed()
        func ask(_ h: CosignLinkHelp, proof: (Data) -> Data) throws -> JSON? {
            let ready = h.answer(["t": "cosign_request", "run": "r", "id": 9, "seed": Wire.b64(seed)])
            return h.answer(["t": "cosign_key", "run": "r", "key": Wire.b64(key), "pin": Wire.b64(second.pin), "name": "x",
                             "proof": Wire.b64(proof(try ready!.bytes("nonce")))])
        }
        func good(_ nonce: Data) -> Data {
            unlocked.cosignProof(request: CosignLinkHelp.request(nonce: nonce, id: 9, host: stored.deviceId, seed: seed, key: key, pin: second.pin))
        }
        let h = help()!
        let first = Box<Data>()
        check(try ask(h, proof: { first.value = good($0); return first.value! })?.t == "cosign_part", "watch: with the proof, a part")
        check(h.answer(["t": "cosign_key", "run": "r", "key": Wire.b64(key), "pin": Wire.b64(second.pin), "proof": Wire.b64(first.value!)])?.t == "cosign_none",
              "watch: one part for one request")
        check(try ask(help()!, proof: { _ in first.value! })?.t == "cosign_none", "watch: an old proof is refused")
        check(try ask(help()!, proof: { _ in Data(repeating: 0, count: 32) })?.t == "cosign_none", "watch: a phone that is not unlocked gets no part")
        check(kept.value == nil, "watch: and nothing is kept")
        _ = wrist
    }

    /// Phone + watch + code (docs/SPEC.md 6.27, 6.35): the vault is made on
    /// the phone, the printed code makes the watch's share with it, and any
    /// two of the three open the vault.
    private static func phoneWatchCode() async throws {
        let phone = Device("Solo Watch Phone"), watch = Device("Solo Watch"), name = "phone watch code", pass = "copper lantern 42"
        let found = try phone.find(name)
        let alone = try SetupHost.prepareAlone(identity: phone.identity, name: name, slot: found.slot, decoySlot: found.decoySlot)
        let code = try EmergencyKeys.sealCode(alone.result.emergency!, spare: alone.result.sealedSpare, decoyEpoch: 0, passphrase: pass, name: name)
        try SetupHost.commit(alone, store: phone.store)
        try phone.store.setVault(try phone.load(name)!)
        let stored = try phone.load(name)!
        let (link, wrist, store) = try wristFor(phone, watch)
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        _ = try await server.start()
        link.host(server)
        let added = try await withTimeout(20) {
            try await CosignHost.run(server: server, identity: phone.identity, stored: stored, name: phone.name, decoy: alone.decoy, entries: [],
                                     unlocked: alone.result.unlocked, kept: [], key: alone.result.emergency,
                                     showOtherQR: { _ in check(false, "watch: no other device in a phone + watch + code vault") },
                                     showQR: { link.sendOffer($0) })
        }.entry
        link.host(nil)
        phone.store.main.keepCosigners([added])
        check(store.find(vaultKey: stored.vaultPublicKey)?.id == 6, "watch: phone + watch + code: the watch joins with the code's share, no other device")
        link.connect()
        check(await eventually { link.connected == 6 }, "watch: phone + watch + code: a session")
        let again = try phone.find(name).vault!
        check(again.isOneDevice && phone.store.vaultIsOneDevice, "watch: phone + watch + code: still a one-device vault")
        check(await link.unlock(again) != nil, "watch: phone + watch + code: the watch opens it")
        let decoy = try phone.find("not the name").vault!
        check(decoy.isDecoy && decoy.isOneDevice, "watch: phone + watch + code: another name opens the decoy, a one-device vault too")
        check(await link.unlock(decoy) != nil, "watch: phone + watch + code: with the watch, the same way")
        check(try EmergencyTest.recover(phone, code, typed: name, passphrase: pass).stored.isDecoy == false, "watch: phone + watch + code: and so does the code")

        // Remove: new code and key without the watch.
        let before = store.find(vaultKey: stored.vaultPublicKey)!.share
        let made = try OneDeviceKeys.reshare(again, key: alone.result.emergency!)
        try OneDeviceKeys.commit(again, share: made.share, store: phone.store)
        link.vaultDeleted()
        check(link.connected == 6, "watch: another vault deleted: the session stays")
        phone.store.main.keepCosigners(CosignerBook.removing(6, from: phone.store.main.keptCosigners()))
        link.vaultDeleted() // no co-signer left: ends as `removed` does
        let now = try phone.find(name).vault!
        check(now.share.epoch() == again.share.epoch() + 1 && link.connected == nil && link.candidates(now).isEmpty,
              "watch: Remove: the keys changed, its session is closed and it is asked no more")
        check(await link.unlock(now) == nil, "watch: Remove: it no longer opens the vault")
        // Even asked as if it still counted, what it holds is no use.
        let r = try now.vault.unlockChallenge()
        let stale = try? now.vault.unlock(publicShares: try shareWithCosigner(share: now.share, id: 6).publicShares(),
                                          partials: [try now.share.partialUnlock(challenge: r), try before.partialUnlock(challenge: r)])
        check(stale == nil, "watch: Remove: its old share opens nothing with this device's new one")
        check((try? EmergencyTest.recover(phone, code, typed: name, passphrase: pass)) == nil, "watch: Remove: the old code opens nothing either")
        // An older copy of its record, from another device, does not bring it back.
        phone.store.main.hearCosign(["cosigners": [added.json]])
        check(CosignerBook.live(phone.store.main.keptCosigners()).isEmpty, "watch: Remove: an older record does not bring it back")
        check(CosignerBook.live(CosignerBook.merge([added], phone.store.main.keptCosigners()) ?? [added]).isEmpty,
              "watch: Remove: another device hears of it")
        _ = wrist
    }
}
