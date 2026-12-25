import Foundation

// Refreshing a device's key (Refresh.swift): the 2026-12-20 incident
// replayed. A device keeps its P-256 key and gets a new ML-DSA key, so every
// pinned unlock with it fails. It unlocks as ever and shows its code; a
// device of the vault scans it, says "<name> will refresh its key", and at
// Continue the unlock runs; once the shares opened the vault both write the
// new pin. Then plain unlocks work again.
//
//   VultiHarness --refresh
enum RefreshTest {
    struct Run {
        var host: Result<UnlockOutcome, Error>
        var guest: Result<UnlockGuest.Answer, Error>
        /// What the guest's "<name> will refresh its key" named (nil: not asked).
        var asked: String?
        var hostSaved: StoredVault? { if case .success(let o) = host { return o.refreshed } else { return nil } }
        var guestSaved: StoredVault? { if case .success(.unlocked(let o)) = guest { return o.refreshed } else { return nil } }
        var bothUnlocked: Bool {
            if case .success = host, case .success(.unlocked) = guest { return true } else { return false }
        }
    }

    /// `host` unlocks and shows its code, `guest` scans it, both as the apps
    /// do; `proceed` is the guest user's answer to the refresh step.
    static func unlock(host: Device, guest: Device, vault: String, proceed: Bool = true) async throws -> Run {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [(host.name, ep(p))])
        let shown = OneShot<String>()
        let asked = Box<String>()
        guard let hostStored = try host.find(vault).vault else { throw VaultNameError.missing }
        let h = Task {
            try await UnlockHost.run(server: server, identity: host.identity, stored: hostStored, name: host.name,
                                     refresh: host.store, showQR: { shown.resolve($0) })
        }
        let scanned = try splitQr(text: try await shown.wait())
        guard let guestStored = try guest.find(scanned.vaultName).vault else { h.cancel(); throw VaultNameError.missing }
        let g = Task {
            try await UnlockGuest.answer(qr: scanned.qr, identity: guest.identity, stored: guestStored, name: guest.name,
                                         locator: loc, approve: { _ in true }, rename: nil,
                                         refresh: UnlockGuest.Refresh(store: guest.store, refreshing: { name in
                                             asked.value = name
                                             return proceed
                                         }))
        }
        func result<T: Sendable>(_ t: Task<T, Error>) async -> Result<T, Error> {
            do { return .success(try await withTimeout(30) { try await t.value }) } catch { return .failure(error) }
        }
        let gr = await result(g)
        if case .failure = gr { h.cancel() }
        let hr = await result(h)
        if case .success(let o) = hr { o.channel.close() }
        if case .success(.unlocked(let o)) = gr { o.channel.close() }
        return Run(host: hr, guest: gr, asked: asked.value)
    }

    static func roster(_ d: Device, _ vault: String) throws -> [UInt8: Data] { try d.find(vault).vault!.roster }
    static func pin(_ d: Device, _ vault: String, _ id: UInt8) -> Data? { try? d.find(vault).vault?.roster[id] }

    /// The core's rules beside the ones that were written in Swift.
    static func before() {
        func pin(_ ec: UInt8, _ pq: UInt8, _ length: Int = Pin.fullLength) -> Data {
            Data((0..<length).map { $0 == 0 ? 4 : $0 < Pin.ecLength ? ec : pq })
        }
        let pins = [pin(1, 1), pin(1, 2), pin(2, 1), pin(3, 3), pin(1, 1, 65), pin(1, 1, 64), Data()]
        var same = true
        for a in pins {
            for b in pins where !(a.count < 65 && a == b) {
                same = same && String(describing: checkOwnIdentity(own: a, pinned: [b])) == {
                    switch IdentityCheck.compareBefore(own: a, pinned: b) { case .ok: "same"; case .keyChanged: "keyChanged"; case .pqChanged: "pqChanged" }
                }()
                same = same && pinRefreshed(kept: a, pin: b) == (Pin.valid(b) && a != b && Pin.same(a, b))
            }
        }
        check(same, "refresh: the core's rules and the Swift ones")
        let roster: [UInt8: Data] = [1: pin(1, 1), 3: pin(3, 3)]
        check(pinToRefresh(roster: roster, id: 1, pin: pin(1, 9)) && !pinToRefresh(roster: roster, id: 1, pin: pin(1, 1))
              && !pinToRefresh(roster: roster, id: 2, pin: pin(1, 9)) && !pinToRefresh(roster: roster, id: 1, pin: pin(3, 9)),
              "refresh: only that device's ML-DSA key")
        var compressed = pin(1, 9)
        compressed[0] = 2
        check(!pinRefreshed(kept: pin(1, 1), pin: compressed), "refresh: a key that is no uncompressed point is refused")
    }

    static func run() async throws {
        before()
        let mac = Device("Refresh Mac"), phone = Device("Refresh Phone"), pixel = Device("Refresh Pixel")
        let vault = "refresh"
        try await setUp(vault, host: mac, guests: [phone, pixel])
        let macId = try mac.find(vault).vault!.deviceId
        let oldMacPin = mac.pin

        // The incident: the Mac keeps its P-256 key, its ML-DSA seed is new.
        mac.identity = SoftwareIdentity(mac.identity.key, pq: newPqIdentitySeed())
        check(Pin.same(mac.pin, oldMacPin) && mac.pin != oldMacPin, "refresh: the Mac's ML-DSA key changed, its P-256 key did not")
        let broken = try await unlockErrors(host: mac, guest: pixel, vault: vault)
        check(broken.host != nil || broken.guest != nil, "refresh: before it, the Mac and the Pixel cannot unlock together")

        // An unchanged pair: the same code, nothing asked, nothing written.
        let plain = try await unlock(host: pixel, guest: phone, vault: vault)
        check(plain.bothUnlocked && plain.asked == nil && plain.hostSaved == nil && plain.guestSaved == nil,
              "refresh: an unchanged device unlocks as ever, nothing asked or written")

        // Cancel on "<Mac> will refresh its key": nothing changes.
        let no = try await unlock(host: mac, guest: pixel, vault: vault, proceed: false)
        check(no.asked == mac.name, "refresh: the Pixel says the Mac will refresh its key")
        check(!no.bothUnlocked && pin(pixel, vault, macId) == oldMacPin && pin(mac, vault, macId) == oldMacPin,
              "refresh: Cancel saves nothing")

        // Continue: both unlock, both rosters hold the Mac's new key.
        let r = try await unlock(host: mac, guest: pixel, vault: vault)
        check(r.bothUnlocked, "refresh: the Mac unlocks with the Pixel after Continue")
        check(r.guestSaved?.roster[macId] == mac.pin && pin(pixel, vault, macId) == mac.pin,
              "refresh: the Pixel saved the Mac's new key")
        check(r.hostSaved?.roster[macId] == mac.pin && pin(mac, vault, macId) == mac.pin,
              "refresh: the Mac saved its own new key")
        check(pixel.store.main.mainRoster()?.roster[macId] == mac.pin, "refresh: the roster beside the main vault follows")
        let pair = try await VultiHarness.unlock(host: pixel, guest: mac, vault: vault)
        pair.lock()
        check(true, "refresh: a pinned unlock of the Pixel and the Mac works again")

        // The other way round: the changed device scans; the good host takes it once its share opens the vault.
        let other = try await unlock(host: phone, guest: mac, vault: vault)
        check(other.bothUnlocked && other.asked == nil && pin(phone, vault, macId) == mac.pin,
              "refresh: the phone, hosting, pins the Mac's new key when the Mac scans")
        let pair2 = try await VultiHarness.unlock(host: phone, guest: mac, vault: vault)
        pair2.lock()
        check(true, "refresh: a pinned unlock of the phone and the Mac works again")

        // A device with a new P-256 key is not refreshed: that is Add device.
        let kept = mac.identity
        mac.identity = SoftwareIdentity()
        let k = try await unlock(host: mac, guest: pixel, vault: vault)
        check(!k.bothUnlocked && k.asked == nil && pin(pixel, vault, macId) == kept.pinData,
              "refresh: a new P-256 key is refused, nothing asked or saved")
        mac.identity = kept

        // A stranger at a host that refreshes is refused in the handshake: `error`, never `finish`.
        do {
            let server = try HostServer(bonjourName: nil, loopbackOnly: true)
            let p = try await server.start()
            let shown = OneShot<String>()
            guard let hostStored = try mac.find(vault).vault else { throw VaultNameError.missing }
            let host = Task { try await UnlockHost.run(server: server, identity: mac.identity, stored: hostStored, name: mac.name,
                                                       refresh: mac.store, showQR: { shown.resolve($0) }) }
            let q = try splitQr(text: try await shown.wait()).qr
            let responder = try SessionResponder(qr: q, identity: SoftwareIdentity(), allowedPeers: nil)
            var refused: Error?
            do {
                _ = try await HostConnector.connect(locator: FixedHosts(hosts: [("m", ep(p))]), sid: try readOffer(qr: q).sessionId,
                                                    response: responder.response(),
                                                    complete: { try responder.complete(finishMessage: $0) }, timeout: 3)
            } catch { refused = error }
            check(refused as? ProtocolError == .remote("unknown device"), "refresh: a stranger gets error \"unknown device\"")
            var hostError: Error?
            do { _ = try await host.value } catch { hostError = error }
            check(hostError.map(FailureText.describe) == "Not one of your devices", "refresh: the host refuses the stranger")
            server.stop()
        }

        // The rules on their own.
        let roster = try roster(pixel, vault)
        let phoneId = try phone.find(vault).vault!.deviceId
        check((try? Repin.entry(roster, id: macId, pin: phone.pin)) == nil, "repin: never another device's key")
        check((try? Repin.entry(roster, id: macId, pin: SoftwareIdentity().pinData)) == nil, "repin: never a new P-256 key")
        check(Repin.changed(roster, id: phoneId, pin: phone.pin) == false, "repin: an unchanged pin is not a change")
        print("refresh: ok")
    }
}

extension SoftwareIdentity {
    var pinData: Data { try! ownIdentity(identity: self) }
}
